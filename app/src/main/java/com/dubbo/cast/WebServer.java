package com.dubbo.cast;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 极简单线程池 HTTP 服务：设备描述、SCPD、SOAP 控制、GENA 事件订阅。
 * 不依赖任何第三方库，Android 4.4 可用。
 */
final class WebServer {

    /**
     * 声明本机能放的格式。
     * 注意：FLV 是**能播**的（B站直播实测正常），虽然 libstagefright.so 里搜不到 flv 字样，
     * 说明解复用在厂商自有库里实现。当初误判成不支持、把它从列表里去掉，是错的。
     * mkv / webm / wmv / avi 没有实测过，暂不声明，避免 App 推过来黑屏。
     */
    private static final String SINK =
            "http-get:*:video/mp4:*,http-get:*:video/x-flv:*,http-get:*:video/mpeg:*,"
                    + "http-get:*:video/mp2t:*,http-get:*:video/quicktime:*,http-get:*:video/3gpp:*,"
                    + "http-get:*:application/vnd.apple.mpegurl:*,http-get:*:application/x-mpegurl:*,"
                    + "http-get:*:audio/mpeg:*,http-get:*:audio/mp4:*,http-get:*:audio/aac:*,"
                    + "http-get:*:audio/x-wav:*,http-get:*:image/jpeg:*,http-get:*:image/png:*";

    private final String friendlyName;
    private final String udn;
    private int port;
    private ServerSocket server;
    private Thread acceptor;
    private volatile boolean running;

    private final Map<String, Sub> subs = new LinkedHashMap<String, Sub>();
    /** NOTIFY 串行发送，保证 SEQ 顺序，也不阻塞 SOAP 请求和主线程 */
    private static final int MAX_SUBS = 16;
    private final java.util.concurrent.ThreadPoolExecutor events = Background.pool("gena-notify", 1, MAX_SUBS);
    private final ExecutorService requests = Background.pool("cast-http", 4, 8);
    private final Map<Socket, Long> deadlines = new LinkedHashMap<>();

    private final class Sub implements Runnable {
        String sid;
        String callback;
        String service;
        long seq;
        long expires;
        boolean ready, pending;

        // subs 锁内调用。每个 SID 至多一个排队刷新，执行时再取最新状态。
        void enqueue() {
            if (!running || !ready || pending) return;
            pending = true;
            try {
                events.execute(this);
            } catch (RejectedExecutionException stopping) {
                pending = false;
            }
        }

        @Override public void run() {
            synchronized (subs) {
                pending = false;
                if (!active()) return;
            }
            sendSnapshot(this);
        }

        boolean active() {
            return running && subs.get(sid) == this && System.nanoTime() - expires < 0;
        }
    }

    WebServer(String friendlyName, String udn, int port) {
        this.friendlyName = friendlyName;
        this.udn = udn;
        this.port = port;
    }

    int getPort() {
        return port;
    }

    void start() throws IOException {
        // 端口被占用时向后找一个空闲端口
        IOException last = null;
        for (int p = port; p < port + 20; p++) {
            try {
                server = new ServerSocket();
                server.setReuseAddress(true);
                server.bind(new InetSocketAddress(p), 20);
                server.setSoTimeout(1000);
                port = server.getLocalPort();
                last = null;
                break;
            } catch (IOException e) {
                if (server != null) server.close();
                last = e;
            }
        }
        if (last != null) {
            throw last;
        }
        running = true;
        acceptor = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "http-accept");
        acceptor.start();
    }

    void stop() {
        running = false;
        try {
            if (server != null) {
                server.close();
            }
        } catch (IOException ignored) {
        }
        requests.shutdownNow();
        events.shutdownNow();
        synchronized (subs) { subs.clear(); }
        sweep();
    }

    private boolean track(Socket socket, int seconds) {
        synchronized (deadlines) {
            if (!running) return false;
            deadlines.put(socket, System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds));
            return true;
        }
    }

    private void close(Socket socket) {
        synchronized (deadlines) { deadlines.remove(socket); }
        try { socket.close(); } catch (IOException ignored) { }
    }

    // accept 最多阻塞一秒。总时限包含排队、慢速分段读取与阻塞写入。
    private void sweep() {
        long now = System.nanoTime();
        synchronized (deadlines) {
            Iterator<Map.Entry<Socket, Long>> it = deadlines.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<Socket, Long> e = it.next();
                if (!running || now - e.getValue() >= 0) {
                    it.remove();
                    try { e.getKey().close(); } catch (IOException ignored) { }
                }
            }
        }
        synchronized (subs) { expire(); }
    }

    private void acceptLoop() {
        while (running) {
            sweep();
            try {
                final Socket s = server.accept();
                if (!track(s, 10)) { close(s); break; }
                try {
                    requests.execute(() -> {
                        try {
                            s.setSoTimeout(4000);
                            handle(s);
                        } catch (Exception ignored) {
                        } finally {
                            close(s);
                        }
                    });
                } catch (RejectedExecutionException full) {
                    close(s);
                }
            } catch (SocketTimeoutException idle) {
                // 定期回收连接和过期订阅
            } catch (IOException e) {
                if (running) {
                    try {
                        Thread.sleep(200);
                    } catch (InterruptedException ignored) {
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------ 请求解析

    private void handle(Socket s) throws IOException {
        // 注意：必须全程用同一个缓冲流解析。之前用 BufferedReader 读头部、再用
        // 原始 InputStream 读 body，BufferedReader 会把 body 提前吞进自己的缓冲区，
        // 导致 readFully 卡住直到超时，连接被直接关闭——手机端看到的就是“电视没反应”。
        InputStream in = new BufferedInputStream(s.getInputStream());
        OutputStream out = s.getOutputStream();

        Map<String, String> h = new LinkedHashMap<>();
        Headers headers = new Headers(in);
        String[] parts;
        byte[] body;
        try {
            parts = headers.line().split(" ", 3);
            if (parts.length != 3) throw new IllegalArgumentException();
            for (int count = 0; ; count++) {
                String line = headers.line();
                if (line.isEmpty()) break;
                if (count >= 64) throw new HeaderLimit();
                int c = line.indexOf(':');
                if (c <= 0) throw new IllegalArgumentException();
                String key = line.substring(0, c).trim().toUpperCase(Locale.US);
                if ("TRANSFER-ENCODING".equals(key) || ("CONTENT-LENGTH".equals(key) && h.containsKey(key)))
                    throw new IllegalArgumentException();
                h.put(key, line.substring(c + 1).trim());
            }
            String size = h.get("CONTENT-LENGTH");
            if (size != null && !size.matches("[0-9]+")) throw new IllegalArgumentException();
            long len = size == null ? 0 : Long.parseLong(size);
            if (len > 256 * 1024) {
                write(out, 413, "Payload Too Large", null, "");
                return;
            }
            if ("100-CONTINUE".equalsIgnoreCase(h.get("EXPECT"))) {
                out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes("UTF-8"));
                out.flush();
            }
            body = new byte[(int) len];
            new java.io.DataInputStream(in).readFully(body);
        } catch (HeaderLimit limit) {
            write(out, 431, "Request Header Fields Too Large", null, "");
            return;
        } catch (IllegalArgumentException | java.io.EOFException malformed) {
            write(out, 400, "Bad Request", null, "");
            return;
        }
        if (!running || s.isClosed()) return;
        String method = parts[0].toUpperCase(Locale.US);
        String path = parts[1];
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);

        if ("GET".equals(method) || "HEAD".equals(method)) {
            serveGet(path, out, "HEAD".equals(method));
        } else if ("POST".equals(method)) {
            serveControl(path, h, new String(body, "UTF-8"), out);
        } else if ("SUBSCRIBE".equals(method)) {
            serveSubscribe(path, h, out);
        } else if ("UNSUBSCRIBE".equals(method)) {
            serveUnsubscribe(h, out);
        } else {
            write(out, 405, "Method Not Allowed", "text/plain", "no");
        }
    }

    // 只接受 HlsPlaylist.select 和 Relay 生成的固定格式，不回显来源文本的其他部分。
    private static final Pattern VARIANT = Pattern.compile(
            "(?:[1-9][0-9]{0,9}p|[?])@(?:0|[1-9][0-9]{0,15})k (?:fit|fallback)");
    private static final Pattern SEGMENT = Pattern.compile(
            "(?:stream|#[0-9]{1,10} (?:stream|AES)) bytes=[0-9]{1,19} total=[0-9]{1,19}ms");
    private static final Pattern SEQUENCE = Pattern.compile(
            "(?:\\A|\\n)(#EXT-X-MEDIA-SEQUENCE:[0-9]{1,20})(?=\\r?\\n|\\z)");

    private static String segmentStats(String log) {
        StringBuilder result = new StringBuilder();
        for (String line : log.split("\n")) {
            if (!SEGMENT.matcher(line).matches()) continue;
            if (result.length() != 0) result.append(" ;; ");
            result.append(line);
        }
        return result.toString();
    }

    private static String playlistStats() {
        Matcher m = SEQUENCE.matcher(Relay.lastPlText);
        return "playlists=" + Relay.playlistHits + " segments=" + Relay.segmentHits
                + (m.find() ? "\n" + m.group(1) : "");
    }

    private void serveGet(String path, OutputStream out, boolean headOnly) throws IOException {
        if ("/lastpl".equals(path)) {
            write(out, 200, "OK", "text/plain; charset=\"utf-8\"",
                    headOnly ? "" : playlistStats());
        } else if ("/desc.xml".equals(path)) {
            write(out, 200, "OK", "text/xml; charset=\"utf-8\"", headOnly ? "" : Xml.device(friendlyName, udn));
        } else if ("/AVTransport.xml".equals(path)) {
            write(out, 200, "OK", "text/xml; charset=\"utf-8\"", headOnly ? "" : Xml.avTransportScpd());
        } else if ("/RenderingControl.xml".equals(path)) {
            write(out, 200, "OK", "text/xml; charset=\"utf-8\"", headOnly ? "" : Xml.renderingScpd());
        } else if ("/ConnectionManager.xml".equals(path)) {
            write(out, 200, "OK", "text/xml; charset=\"utf-8\"", headOnly ? "" : Xml.connectionScpd());
        } else {
            String variant = Relay.lastVariant;
            String info = "LocalCast DMR\nname=" + friendlyName + "\nudn=" + udn + "\nstate="
                    + Renderer.I.getState() + "\nposition=" + fmt(Renderer.I.getPositionMs())
                    + "\nerror=" + !"".equals(Renderer.I.getLastError())
                    + "\nrelayError=" + !"".equals(Relay.lastError)
                    + "\nrelayport=" + Relay.portOf() + " starts=" + Relay.startCount
                    + "\nhits=pl:" + Relay.playlistHits + " seg:" + Relay.segmentHits
                    + " fail:" + Relay.failHits + " cancel:" + Relay.cancelHits
                    + "\navtSubscribers=" + hasAvtSubscribers()
                    + "\nvariant=" + (VARIANT.matcher(variant).matches() ? variant : "")
                    + "\nseglog=" + segmentStats(Relay.segLog)
                    + "\nbootrx=" + BootDiag.summary() + "\n";
            write(out, 200, "OK", "text/plain; charset=\"utf-8\"", headOnly ? "" : info);
        }
    }

    // ------------------------------------------------------------ SOAP

    private void serveControl(String path, Map<String, String> h, String body, OutputStream out)
            throws IOException {
        String service;
        if (path.startsWith("/control/AVTransport")) {
            service = Xml.AVT;
        } else if (path.startsWith("/control/RenderingControl")) {
            service = Xml.RCS;
        } else if (path.startsWith("/control/ConnectionManager")) {
            service = Xml.CMS;
        } else {
            write(out, 404, "Not Found", "text/plain", "no");
            return;
        }

        String action = "";
        String soapAction = h.get("SOAPACTION");
        if (soapAction != null) {
            int hash = soapAction.lastIndexOf('#');
            action = hash >= 0 ? soapAction.substring(hash + 1) : soapAction;
            action = action.replace("\"", "").trim();
        }
        if (action.isEmpty()) {
            action = firstTag(body);
        }

        String resp;
        try {
            resp = dispatch(service, action, body);
        } catch (Exception e) {
            resp = Xml.soapFault(501, "Action Failed");
        }
        write(out, 200, "OK", "text/xml; charset=\"utf-8\"", resp);
    }

    private String dispatch(String service, String action, String body) {
        Renderer r = Renderer.I;

        if (Xml.AVT.equals(service)) {
            if ("SetAVTransportURI".equals(action)) {
                String uri = Xml.unesc(extract(body, "CurrentURI"));
                String meta = Xml.unesc(extract(body, "CurrentURIMetaData"));
                r.setUri(uri, meta);
                notifyAvt();
                return Xml.soapOk(service, action);
            }
            if ("SetNextAVTransportURI".equals(action)) {
                // 连播：先把下一集排上，播完自动接（连续剧投屏靠它）
                String nextUri = Xml.unesc(extract(body, "NextURI"));
                String nextMeta = Xml.unesc(extract(body, "NextURIMetaData"));
                // 少数实现把这两个参数写成 CurrentURI，兼容一下
                if (nextUri.trim().isEmpty()) {
                    nextUri = Xml.unesc(extract(body, "CurrentURI"));
                    nextMeta = Xml.unesc(extract(body, "CurrentURIMetaData"));
                }
                r.setNext(nextUri, nextMeta);
                notifyAvt();
                return Xml.soapOk(service, action);
            }
            if ("Play".equals(action)) {
                r.play();
                notifyAvt();
                return Xml.soapOk(service, action);
            }
            if ("Pause".equals(action)) {
                r.pause();
                notifyAvt();
                return Xml.soapOk(service, action);
            }
            if ("Stop".equals(action)) {
                r.stop();
                notifyAvt();
                return Xml.soapOk(service, action);
            }
            if ("Seek".equals(action)) {
                String unit = extract(body, "Unit").toUpperCase(Locale.US);
                String target = extract(body, "Target");
                long ms = "TRACK_NR".equals(unit) ? 0 : parseTime(target);
                r.seek(ms);
                notifyAvt();
                return Xml.soapOk(service, action);
            }
            if ("Next".equals(action)) {
                r.playNext();
                notifyAvt();
                return Xml.soapOk(service, action);
            }
            if ("Previous".equals(action)) {
                // 单条投屏没有播放列表，重播当前这条就是最合理的「上一个」
                r.seek(0);
                notifyAvt();
                return Xml.soapOk(service, action);
            }
            if ("GetTransportInfo".equals(action)) {
                return Xml.soapOk(service, action,
                        "<CurrentTransportState>" + r.getState() + "</CurrentTransportState>"
                                + "<CurrentTransportStatus>OK</CurrentTransportStatus>"
                                + "<CurrentSpeed>1</CurrentSpeed>");
            }
            if ("GetPositionInfo".equals(action)) {
                String dur = fmt(r.getDurationMs());
                String pos = fmt(r.getPositionMs());
                return Xml.soapOk(service, action,
                        "<Track>1</Track>"
                                + "<TrackDuration>" + dur + "</TrackDuration>"
                                + "<TrackMetaData>" + Xml.esc(r.getMetadata()) + "</TrackMetaData>"
                                + "<TrackURI>" + Xml.esc(r.getUri()) + "</TrackURI>"
                                + "<RelTime>" + pos + "</RelTime>"
                                + "<AbsTime>" + pos + "</AbsTime>"
                                + "<RelCount>2147483647</RelCount>"
                                + "<AbsCount>2147483647</AbsCount>");
            }
            if ("GetMediaInfo".equals(action)) {
                return Xml.soapOk(service, action,
                        "<NrTracks>" + (r.getUri().isEmpty() ? 0 : 1) + "</NrTracks>"
                                + "<MediaDuration>" + fmt(r.getDurationMs()) + "</MediaDuration>"
                                + "<CurrentURI>" + Xml.esc(r.getUri()) + "</CurrentURI>"
                                + "<CurrentURIMetaData>" + Xml.esc(r.getMetadata()) + "</CurrentURIMetaData>"
                                + "<NextURI>" + Xml.esc(r.getNextUri()) + "</NextURI>"
                                + "<NextURIMetaData>" + Xml.esc(r.getNextMetadata()) + "</NextURIMetaData>"
                                + "<PlayMedium>NETWORK</PlayMedium>"
                                + "<RecordMedium>NOT_IMPLEMENTED</RecordMedium>"
                                + "<WriteStatus>NOT_IMPLEMENTED</WriteStatus>");
            }
            if ("GetDeviceCapabilities".equals(action)) {
                return Xml.soapOk(service, action,
                        "<PlayMedia>NETWORK</PlayMedia><RecMedia>NOT_IMPLEMENTED</RecMedia>"
                                + "<RecQualityModes>NOT_IMPLEMENTED</RecQualityModes>");
            }
            if ("GetTransportSettings".equals(action)) {
                return Xml.soapOk(service, action,
                        "<PlayMode>NORMAL</PlayMode><RecQualityMode>NOT_IMPLEMENTED</RecQualityMode>");
            }
            if ("GetCurrentTransportActions".equals(action)) {
                String s = r.getState();
                String actions;
                if (PlaybackState.PLAYING.equals(s)) {
                    actions = "Pause,Stop,Seek";
                } else if (PlaybackState.PAUSED_PLAYBACK.equals(s)) {
                    actions = "Play,Stop,Seek";
                } else if (PlaybackState.STOPPED.equals(s)) {
                    actions = "Play,Seek";
                } else {
                    actions = "";
                }
                return Xml.soapOk(service, action, "<Actions>" + actions + "</Actions>");
            }
            return Xml.soapFault(401, "Invalid Action");
        }

        if (Xml.RCS.equals(service)) {
            if ("GetVolume".equals(action)) {
                return Xml.soapOk(service, action, "<CurrentVolume>" + r.getVolume() + "</CurrentVolume>");
            }
            if ("SetVolume".equals(action)) {
                r.setVolume(intOf(extract(body, "DesiredVolume"), 50));
                notifyRcs();
                return Xml.soapOk(service, action);
            }
            if ("GetMute".equals(action)) {
                return Xml.soapOk(service, action, "<CurrentMute>" + (r.isMute() ? 1 : 0) + "</CurrentMute>");
            }
            if ("SetMute".equals(action)) {
                String v = extract(body, "DesiredMute").trim();
                r.setMute("1".equals(v) || "true".equalsIgnoreCase(v));
                notifyRcs();
                return Xml.soapOk(service, action);
            }
            if ("ListPresets".equals(action)) {
                return Xml.soapOk(service, action, "<CurrentPresetNameList>FactoryDefaults</CurrentPresetNameList>");
            }
            if ("SelectPreset".equals(action)) {
                return Xml.soapOk(service, action);
            }
            return Xml.soapFault(401, "Invalid Action");
        }

        if (Xml.CMS.equals(service)) {
            if ("GetProtocolInfo".equals(action)) {
                return Xml.soapOk(service, action, "<Source></Source><Sink>" + SINK + "</Sink>");
            }
            if ("GetCurrentConnectionIDs".equals(action)) {
                return Xml.soapOk(service, action, "<ConnectionIDs>0</ConnectionIDs>");
            }
            if ("GetCurrentConnectionInfo".equals(action)) {
                return Xml.soapOk(service, action,
                        "<RcsID>0</RcsID><AVTransportID>0</AVTransportID>"
                                + "<ProtocolInfo></ProtocolInfo>"
                                + "<PeerConnectionManager></PeerConnectionManager>"
                                + "<PeerConnectionID>-1</PeerConnectionID>"
                                + "<Direction>Input</Direction><Status>OK</Status>");
            }
            return Xml.soapFault(401, "Invalid Action");
        }

        return Xml.soapFault(401, "Invalid Service");
    }

    // ------------------------------------------------------------ GENA

    private void serveSubscribe(String path, Map<String, String> h, OutputStream out) throws IOException {
        String service;
        if (path.contains("AVTransport")) {
            service = "avt";
        } else if (path.contains("RenderingControl")) {
            service = "rcs";
        } else if (path.contains("ConnectionManager")) {
            service = "cms";
        } else {
            write(out, 404, "Not Found", "text/plain", "no");
            return;
        }

        String sid = h.get("SID");
        String callback = h.get("CALLBACK");
        String timeout = h.get("TIMEOUT");
        int seconds = 1800;
        if (timeout != null && timeout.regionMatches(true, 0, "Second-", 0, 7)) {
            seconds = Math.max(1, Math.min(seconds, intOf(timeout.substring(7), seconds)));
        }
        Sub sub = null;
        if (sid == null && callback != null) {
            int lt = callback.indexOf('<');
            int gt = callback.indexOf('>');
            String url = (lt >= 0 && gt > lt) ? callback.substring(lt + 1, gt) : callback.trim();
            try {
                java.net.URI uri = java.net.URI.create(url);
                if ("http".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
                        && uri.getUserInfo() == null && uri.getPort() <= 65535) {
                    sub = new Sub();
                    sub.sid = "uuid:" + UUID.randomUUID();
                    sub.callback = url;
                    sub.service = service;
                }
            } catch (IllegalArgumentException invalid) { /* 412 */ }
        }
        synchronized (subs) {
            expire();
            if (!running) return;
            if (sid != null && callback == null) {
                sub = subs.get(sid);
                if (sub != null && !service.equals(sub.service)) sub = null;
            } else if (sub != null) {
                if (subs.size() >= MAX_SUBS) sub = null;
                else subs.put(sub.sid, sub);
            }
            if (sub != null) sub.expires = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        }
        if (sub == null) {
            write(out, 412, "Precondition Failed", "text/plain", "no");
            return;
        }
        String extra = "SID: " + sub.sid + "\r\nTIMEOUT: Second-" + seconds + "\r\n"
                + "SERVER: Android/4.4 UPnP/1.0 LocalCast/1.0\r\n";
        try {
            write(out, 200, "OK", null, "", extra);
        } catch (IOException failure) {
            if (sid == null) synchronized (subs) { subs.remove(sub.sid); }
            throw failure;
        }
        if (sid == null) {
            synchronized (subs) {
                if (sub.active()) {
                    sub.ready = true;
                    sub.enqueue();
                }
            }
        }
    }

    private void expire() {
        Iterator<Sub> it = subs.values().iterator();
        while (it.hasNext()) {
            Sub sub = it.next();
            if (!sub.active()) {
                it.remove();
                events.remove(sub);
            }
        }
    }

    private void serveUnsubscribe(Map<String, String> h, OutputStream out) throws IOException {
        String sid = h.get("SID");
        if (sid != null) {
            synchronized (subs) {
                Sub removed = subs.remove(sid.trim());
                if (removed != null) events.remove(removed);
            }
        }
        write(out, 200, "OK", null, "");
    }

    private void sendSnapshot(Sub sub) {
        if ("avt".equals(sub.service)) {
            sendLastChange(sub, avtEventXml());
        } else if ("rcs".equals(sub.service)) {
            sendLastChange(sub, rcsEventXml());
        } else {
            sendProperty(sub, "SourceProtocolInfo", "");
            sendProperty(sub, "SinkProtocolInfo", SINK);
            sendProperty(sub, "CurrentConnectionIDs", "0");
        }
    }

    void notifyAvt() { refresh("avt"); }
    void notifyRcs() { refresh("rcs"); }

    private void refresh(String service) {
        synchronized (subs) {
            expire();
            for (Sub sub : subs.values()) {
                if (service.equals(sub.service)) sub.enqueue();
            }
        }
    }

    boolean hasAvtSubscribers() {
        synchronized (subs) {
            expire();
            for (Sub s : subs.values()) {
                if ("avt".equals(s.service)) {
                    return true;
                }
            }
        }
        return false;
    }

    private void sendLastChange(Sub sub, String eventXml) {
        String prop = "<e:propertyset xmlns:e=\"urn:schemas-upnp-org:event-1-0\">"
                + "<e:property><LastChange>" + Xml.esc(eventXml) + "</LastChange></e:property>"
                + "</e:propertyset>";
        sendProperty(sub, null, prop);
    }

    private void sendProperty(Sub sub, String name, String value) {
        if (name == null) {
            post(sub, value);
        } else {
            post(sub, "<e:propertyset xmlns:e=\"urn:schemas-upnp-org:event-1-0\">"
                    + "<e:property><" + name + ">" + Xml.esc(value) + "</" + name + "></e:property>"
                    + "</e:propertyset>");
        }
    }

    private void post(Sub sub, String body) {
        Socket s = new Socket();
        try {
            if (!track(s, 5)) return;
            java.net.URL u = new java.net.URL(sub.callback);
            s.connect(new InetSocketAddress(u.getHost(), u.getPort() > 0 ? u.getPort() : 80), 2000);
            long seq;
            synchronized (subs) {
                if (!sub.active()) return;
                seq = sub.seq;
                sub.seq = seq == 0xffffffffL ? 1 : seq + 1;
            }
            byte[] b = body.getBytes("UTF-8");
            String head = "NOTIFY " + (u.getFile().isEmpty() ? "/" : u.getFile()) + " HTTP/1.1\r\n"
                    + "HOST: " + u.getHost() + ":" + (u.getPort() > 0 ? u.getPort() : 80) + "\r\n"
                    + "CONTENT-TYPE: text/xml; charset=\"utf-8\"\r\n"
                    + "NT: upnp:event\r\n"
                    + "NTS: upnp:propchange\r\n"
                    + "SID: " + sub.sid + "\r\n"
                    + "SEQ: " + seq + "\r\n"
                    + "CONTENT-LENGTH: " + b.length + "\r\n"
                    + "CONNECTION: close\r\n\r\n";
            OutputStream o = s.getOutputStream();
            o.write(head.getBytes("UTF-8"));
            o.write(b);
            o.flush();
        } catch (Exception ignored) {
        } finally {
            close(s);
        }
    }

    private String avtEventXml() {
        Renderer r = Renderer.I;
        return "<Event xmlns=\"urn:schemas-upnp-org:metadata-1-0/AVT/\"><InstanceID val=\"0\">"
                + "<TransportState val=\"" + r.getState() + "\"/>"
                + "<TransportStatus val=\"OK\"/>"
                + "<CurrentTransportActions val=\"" + actionsFor(r.getState()) + "\"/>"
                + "<CurrentTrack val=\"1\"/>"
                + "<NumberOfTracks val=\"" + (r.getUri().isEmpty() ? 0 : 1) + "\"/>"
                + "<CurrentTrackDuration val=\"" + fmt(r.getDurationMs()) + "\"/>"
                + "<CurrentMediaDuration val=\"" + fmt(r.getDurationMs()) + "\"/>"
                + "<CurrentTrackURI val=\"" + Xml.esc(r.getUri()) + "\"/>"
                + "<AVTransportURI val=\"" + Xml.esc(r.getUri()) + "\"/>"
                + "<CurrentTrackMetaData val=\"" + Xml.esc(r.getMetadata()) + "\"/>"
                + "<AVTransportURIMetaData val=\"" + Xml.esc(r.getMetadata()) + "\"/>"
                + "<RelativeTimePosition val=\"" + fmt(r.getPositionMs()) + "\"/>"
                + "<AbsoluteTimePosition val=\"" + fmt(r.getPositionMs()) + "\"/>"
                + "</InstanceID></Event>";
    }

    private String rcsEventXml() {
        Renderer r = Renderer.I;
        return "<Event xmlns=\"urn:schemas-upnp-org:metadata-1-0/RCS/\"><InstanceID val=\"0\">"
                + "<Volume channel=\"Master\" val=\"" + r.getVolume() + "\"/>"
                + "<Mute channel=\"Master\" val=\"" + (r.isMute() ? 1 : 0) + "\"/>"
                + "<PresetNameList val=\"FactoryDefaults\"/>"
                + "</InstanceID></Event>";
    }

    private static String actionsFor(String state) {
        if (PlaybackState.PLAYING.equals(state)) {
            return "Pause,Stop,Seek";
        }
        if (PlaybackState.PAUSED_PLAYBACK.equals(state)) {
            return "Play,Stop,Seek";
        }
        if (PlaybackState.STOPPED.equals(state)) {
            return "Play,Seek";
        }
        return "";
    }

    // ------------------------------------------------------------ 工具

    private static void write(OutputStream out, int code, String reason, String contentType,
                              String body) throws IOException {
        write(out, code, reason, contentType, body, "");
    }

    private static void write(OutputStream out, int code, String reason, String contentType,
                              String body, String extraHeaders) throws IOException {
        byte[] b = body == null ? new byte[0] : body.getBytes("UTF-8");
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n");
        if (contentType != null) {
            sb.append("CONTENT-TYPE: ").append(contentType).append("\r\n");
        }
        sb.append("CONTENT-LENGTH: ").append(b.length).append("\r\n");
        sb.append("CONNECTION: close\r\n");
        sb.append("EXT:\r\n");
        if (extraHeaders != null) {
            sb.append(extraHeaders);
        }
        sb.append("\r\n");
        out.write(sb.toString().getBytes("UTF-8"));
        out.write(b);
        out.flush();
    }

    private static final class HeaderLimit extends IOException { }

    private static final class Headers {
        final InputStream in;
        int remaining = 32768;
        Headers(InputStream in) { this.in = in; }

        String line() throws IOException {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            boolean cr = false;
            for (;;) {
                if (--remaining < 0) throw new HeaderLimit();
                int c = in.read();
                if (c < 0) throw new java.io.EOFException();
                if (c == '\n') return bytes.toString("UTF-8");
                if (cr || c == 0) throw new IllegalArgumentException();
                cr = c == '\r';
                if (!cr) {
                    if (bytes.size() >= 8192) throw new HeaderLimit();
                    bytes.write(c);
                }
            }
        }
    }

    private static int intOf(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return def;
        }
    }

    private static String firstTag(String body) {
        Matcher m = Pattern.compile("<u:([A-Za-z]+)[\\s>]").matcher(body);
        if (m.find()) {
            return m.group(1);
        }
        return "";
    }

    /** 取 <Tag>value</Tag>，返回未转义前的原始文本 */
    private static String extract(String xml, String tag) {
        if (xml == null) {
            return "";
        }
        Matcher m = Pattern.compile("<" + tag + "[^>]*>(.*?)</" + tag + ">", Pattern.DOTALL).matcher(xml);
        if (m.find()) {
            return m.group(1);
        }
        return "";
    }

    /** "00:01:30" / "01:30" / "90.5" → 毫秒 */
    static long parseTime(String t) {
        if (t == null) {
            return 0;
        }
        String s = t.trim();
        if (s.isEmpty()) {
            return 0;
        }
        try {
            if (s.indexOf(':') < 0) {
                return (long) (Double.parseDouble(s) * 1000);
            }
            String[] p = s.split(":");
            long h = 0;
            long m;
            long sec;
            if (p.length == 3) {
                h = Long.parseLong(p[0].trim());
                m = Long.parseLong(p[1].trim());
                sec = (long) Double.parseDouble(p[2].trim());
            } else {
                m = Long.parseLong(p[0].trim());
                sec = (long) Double.parseDouble(p[1].trim());
            }
            return (h * 3600 + m * 60 + sec) * 1000;
        } catch (Exception e) {
            return 0;
        }
    }

    /** 毫秒 → H:MM:SS */
    static String fmt(long ms) {
        if (ms < 0) {
            ms = 0;
        }
        long total = ms / 1000;
        long h = total / 3600;
        long m = (total % 3600) / 60;
        long s = total % 60;
        return String.format(Locale.US, "%d:%02d:%02d", h, m, s);
    }
}

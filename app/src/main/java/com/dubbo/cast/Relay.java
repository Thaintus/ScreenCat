package com.dubbo.cast;

import android.content.Context;
import android.util.Base64;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Loopback bridge for API 19 MediaPlayer. Each instance owns one service lifetime. */
final class Relay {
    private static volatile Relay instance;
    private static File cacheDir;
    static volatile String lastError = "";
    static volatile int playlistHits;
    static volatile int segmentHits;
    static volatile int failHits;
    static volatile int cancelHits;
    static volatile String lastPath = "";
    static volatile String lastReq = "";
    static volatile int startCount;
    static volatile String lastVariant = "";
    static volatile String segLog = "";
    static volatile String lastPlText = "";

    private ServerSocket server;
    private volatile int port = -1;
    private volatile boolean running;
    private boolean stopped;
    private final Set<Socket> clients = new HashSet<>();
    private final RelayHttp http = new RelayHttp();
    private final RelaySegments segments = new RelaySegments(cacheDir,http);
    // Only inbound threads may wait on futures. No task waits on its own pool.
    private final ThreadPoolExecutor inbound = pool("relay-in",6,8);
    private final ThreadPoolExecutor fetch = pool("relay-fetch",3,6);
    private final ThreadPoolExecutor prefetch = pool("relay-prefetch",2,3);
    private final PlaylistCache playlists = new PlaylistCache();
    private final Map<String,Load> loads = new HashMap<>();
    private final LinkedHashMap<Integer,HlsPlaylist> sessions = new LinkedHashMap<>(8,0.75f,true);
    private final Map<String,Integer> latest = new HashMap<>();
    private int sessionSeq, sessionBytes;

    private Relay() { }

    private static ThreadPoolExecutor pool(String name,int workers,int backlog) {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(workers,workers,30,TimeUnit.SECONDS,
                new ArrayBlockingQueue<Runnable>(backlog),new java.util.concurrent.ThreadFactory() {
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r,name);
                        t.setDaemon(true);
                        return t;
                    }
                });
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    static synchronized void init(Context ctx) {
        if (ctx == null || cacheDir != null) return;
        File parent = ctx.getCacheDir();
        if (parent == null) return;
        File privateDir = new File(parent,"relay-aes");
        if (!privateDir.isDirectory() && !privateDir.mkdir()) return;
        cacheDir = privateDir;
        // First initialization after process death: only our own stale staging files.
        File[] files = privateDir.listFiles();
        if (files != null) for (File file : files) {
            String name = file.getName();
            if (name.startsWith("cast-aes-") && name.endsWith(".tmp")) file.delete();
        }
    }

    static synchronized Relay get() {
        if (instance == null) instance = new Relay();
        return instance;
    }

    static int portOf() {
        Relay r = instance;
        return r == null ? -1 : r.port;
    }

    static void shutdown() {
        Relay old;
        synchronized (Relay.class) {
            old = instance;
            instance = null;
            lastVariant = lastPlText = "";
        }
        if (old != null) old.stop();
    }

    private synchronized void stop() {
        stopped = true;
        running = false;
        close(server);
        for (Socket s : clients) close(s);
        clients.clear();
        for (Load load : loads.values().toArray(new Load[loads.size()])) load.cancel(true);
        inbound.shutdownNow();
        fetch.shutdownNow();
        prefetch.shutdownNow();
        sessions.clear();
        latest.clear();
        playlists.clear();
        segments.stop();
        http.stop();
    }

    private static void close(Closeable c) {
        if (c != null) try { c.close(); } catch (IOException ignored) { }
    }

    synchronized boolean start() {
        if (stopped) return false;
        if (running) return true;
        try {
            server = new ServerSocket();
            server.bind(new InetSocketAddress("127.0.0.1",0),20);
            port = server.getLocalPort();
            running = true;
            Thread t = new Thread(new Runnable() {
                public void run() { acceptLoop(); }
            },"relay-accept");
            t.setDaemon(true);
            t.start();
            startCount++;
            return true;
        } catch (Exception e) {
            running = false;
            close(server);
            port = -1;
            lastError = "relay start failed: " + e.getClass().getSimpleName();
            return false;
        }
    }

    String wrap(String remote) {
        if (remote == null) return null;
        String lower = remote.toLowerCase(Locale.US);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return remote;
        if (!running && !start()) return remote;
        lastVariant = "";
        lastError = "";
        warm(remote);
        return localUrl(port,remote);
    }

    static String localUrl(int port,String remote) {
        String name = shortName(remote);
        if (name.isEmpty()) name = "index";
        if (!name.contains(".")) name += ".m3u8";
        return "http://127.0.0.1:" + port + "/r/" + Base64.encodeToString(remote.getBytes(),
                Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING) + "/" + name;
    }

    private static String shortName(String url) {
        try {
            String p = new URL(url).getPath();
            return p.substring(p.lastIndexOf('/') + 1);
        } catch (Exception e) { return ""; }
    }

    private static boolean isPlaylist(String remote, String type) {
        String path = remote.split("[?#]",2)[0].toLowerCase(Locale.US);
        if (path.endsWith(".m3u8") || path.endsWith(".m3u")) return true;
        if (type == null) return false;
        String mime = type.toLowerCase(Locale.US);
        return mime.contains("mpegurl") || mime.contains("m3u8");
    }

    synchronized void warm(String uri) {
        if (!running || uri == null || (!isPlaylist(uri,null) && !latest.containsKey(uri))) return;
        try { request(uri,true); } catch (RejectedExecutionException ignored) { /* demand retries */ }
    }

    synchronized void refreshLive(String uri) {
        if (uri == null) return;
        playlists.remove(uri);
        Load stale = loads.remove(uri);
        if (stale != null) stale.cancel(true);
        warm(uri);
    }

    boolean isLiveUri(String uri) { return playlists.isLive(uri); }

    private final class Load extends FutureTask<HlsPlaylist> {
        final String uri;
        Load(HlsPlaylist playlist) {
            super(new java.util.concurrent.Callable<HlsPlaylist>() {
                public HlsPlaylist call() throws IOException {
                    playlist.load(http, port);
                    return playlist;
                }
            });
            uri = playlist.source;
        }
        @Override protected void set(HlsPlaylist p) {
            synchronized (Relay.this) {
                if (!stopped && loads.get(uri) == this && !isCancelled()) {
                    sessions.put(p.id,p);
                    latest.put(uri,p.id);
                    playlists.put(uri,p.text);
                    sessionBytes += p.weight;
                    // Retain a few older live windows for players still reading their last segments.
                    while (sessions.size() > 8 || sessionBytes > 6 * 1024 * 1024) {
                        HlsPlaylist old = sessions.remove(sessions.keySet().iterator().next());
                        sessionBytes -= old.weight;
                        Integer current = latest.get(old.source);
                        if (current != null && current == old.id) {
                            playlists.remove(old.source);
                            latest.remove(old.source);
                        }
                    }
                }
                super.set(p);
            }
        }
        @Override protected void done() {
            synchronized (Relay.this) {
                if (loads.get(uri) == this) loads.remove(uri);
            }
        }
    }

    private synchronized Load request(String uri,boolean warm) {
        if (stopped) throw new RejectedExecutionException();
        if (playlists.isFresh(uri)) return null;
        Load task = loads.get(uri);
        if (task == null) {
            task = new Load(new HlsPlaylist(uri,++sessionSeq));
            loads.put(uri,task);
            try { (warm ? prefetch : fetch).execute(task); }
            catch (RejectedExecutionException e) { task.cancel(false); throw e; }
        }
        return task;
    }

    private void servePlaylist(RelayResponse response,String uri) throws Exception {
        Load load = request(uri,false);
        if (load != null) load.get(15,TimeUnit.SECONDS);
        String text;
        synchronized (this) {
            text = playlists.get(uri);
            HlsPlaylist session = sessions.get(latest.get(uri));
            if (text == null || session == null || this != instance) throw new IOException("expired playlist");
            lastVariant = session.variant;
            lastPlText = text;
            lastPath = "PL " + shortName(uri);
            playlistHits++;
        }
        response.text(200,"application/vnd.apple.mpegurl",text);
        synchronized (this) { if (running) lastError = ""; }
    }

    private void acceptLoop() {
        while (running) {
            Socket accepted = null;
            try {
                accepted = server.accept();
                final Socket client = accepted;
                client.setSoTimeout(8000);
                synchronized (this) {
                    if (!running) return;
                    clients.add(client);
                    inbound.execute(new Runnable() {
                        public void run() {
                            try { handle(client); }
                            catch (IOException ignored) { /* local disconnect */ }
                            finally { release(client); }
                        }
                    });
                    accepted = null;
                }
            } catch (RejectedExecutionException ignored) {
                // Never block accept on an overloaded queue. Finally closes the rejected socket.
            } catch (IOException e) {
                if (running) try { Thread.sleep(100); } catch (InterruptedException stop) { return; }
            } finally { if (accepted != null) release(accepted); }
        }
    }

    private void release(Socket client) {
        close(client);
        synchronized (this) { clients.remove(client); }
    }

    private void handle(Socket client) throws IOException {
        InputStream in = new BufferedInputStream(client.getInputStream());
        String request = readLine(in);
        if (request == null) return;
        String[] parts = request.split(" ",3);
        if (parts.length < 2) return;
        String path = parts[1].split("\\?",2)[0];
        String range = null, line;
        int count = 0;
        while ((line = readLine(in)) != null && !line.isEmpty()) {
            if (++count > 64) return;
            if (line.regionMatches(true,0,"Range:",0,6)) range = line.substring(6).trim();
        }
        RelayResponse response = new RelayResponse(client.getOutputStream(),range,"HEAD".equals(parts[0]));
        try {
            if ("/lastpl".equals(path)) response.text(200,"text/plain; charset=utf-8",lastPlText);
            else if (path.startsWith("/s/")) serveSegment(response,path,range);
            else if (path.startsWith("/r/")) {
                String b64 = path.substring(3).split("/",2)[0];
                String url = new String(Base64.decode(b64,Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING),"UTF-8");
                serveRemote(response,url,range);
            } else response.text(404,"text/plain","bad path");
        } catch (RelayResponse.PlayerDisconnected cancelled) {
            synchronized (this) { if (running) cancelHits++; }
        } catch (Exception e) {
            if (!running) return;
            Throwable cause = e.getCause() == null ? e : e.getCause();
            synchronized (this) {
                failHits++;
                lastError = "fetch failed: " + cause.getClass().getSimpleName();
            }
            if (!response.committed) response.text(e instanceof RejectedExecutionException ? 503 : 502,"text/plain","relay error");
        }
    }

    private void serveRemote(RelayResponse response,String remote,String range) throws Exception {
        boolean known;
        synchronized (this) { known = latest.containsKey(remote); }
        if (known || isPlaylist(remote,null)) {
            servePlaylist(response,remote);
            return;
        }
        long start = System.nanoTime();
        try (RelayHttp.Body in = http.open(remote,range,response.head)) {
            HttpURLConnection c = in.connection;
            if (!isPlaylist(c.getURL().toString(),c.getContentType())) {
                lastVariant = "";
                lastPath = "STREAM " + shortName(remote);
                response.forward(in,false);
                hit("stream",response,start);
                return;
            }
        }
        // A MIME-only playlist may have been probed with Range; reload it whole.
        servePlaylist(response,remote);
    }

    private void serveSegment(RelayResponse response,String path,String range) throws Exception {
        String[] p = path.substring(3).split("[/.]",3);
        int id = Integer.parseInt(p[0]), index = Integer.parseInt(p[1]);
        HlsPlaylist session;
        synchronized (this) { session = sessions.get(id); }
        if (session == null || index < 0 || index >= session.segments.size()) {
            response.text(404,"text/plain","no session");
            return;
        }
        HlsPlaylist.Segment segment = session.segments.get(index);
        lastPath = "SEG " + shortName(segment.url);
        long start = System.nanoTime();
        if (segment.key == null) {
            try (RelayHttp.Body in = http.open(segment.url,range,response.head)) {
                response.forward(in,true);
            }
        } else {
            try (FileInputStream in = segments.open(session,index,fetch)) {
                response.slice(in,in.getChannel().size(),"video/mp2t");
            }
            segments.prefetch(session,index+1,prefetch);
        }
        hit("#" + index + (segment.key == null ? " stream" : " AES"),response,start);
    }

    private synchronized void hit(String label, RelayResponse response, long start) {
        if (!running) return;
        if (response.successfulStatus) lastError = "";
        segmentHits++;
        String[] old = segLog.split("\n");
        StringBuilder sb = new StringBuilder();
        for (int i = Math.max(0,old.length-7); i < old.length; i++) {
            if (!old[i].isEmpty()) sb.append(old[i]).append('\n');
        }
        segLog = sb.append(label).append(" bytes=").append(response.bodyBytes)
                .append(" total=").append((System.nanoTime()-start)/1_000_000L).append("ms").toString();
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1 && c != '\n') {
            if (bo.size() >= 16384) throw new IOException("header too large");
            if (c != '\r') bo.write(c);
        }
        return bo.size() == 0 && c == -1 ? null : bo.toString("UTF-8");
    }
}

package com.dubbo.cast;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * SSDP：响应手机端的 M-SEARCH，并周期性组播 ssdp:alive。
 * 没有这一步，手机的视频 App 根本“看不到”这台电视。
 */
final class SsdpServer {

    private static final String GROUP = "239.255.255.250";
    private static final int PORT = 1900;

    private final String udn;
    private final int httpPort;
    private MulticastSocket socket;
    private String address;
    private volatile boolean running;
    private Thread rx;
    private Thread beacon;

    SsdpServer(String udn, int httpPort) {
        this.udn = udn;
        this.httpPort = httpPort;
    }

    void start() throws IOException {
        start(localIp());
    }

    void start(String ip) throws IOException {
        InetAddress local = InetAddress.getByName(ip);
        NetworkInterface network = NetworkInterface.getByInetAddress(local);
        if (network == null || local.isLoopbackAddress()) throw new IOException("No LAN");
        address = ip;
        socket = new MulticastSocket(null);
        try {
            socket.setReuseAddress(true);
            socket.bind(new java.net.InetSocketAddress(PORT));
            socket.setTimeToLive(4);
            socket.setNetworkInterface(network);
            socket.joinGroup(new java.net.InetSocketAddress(GROUP, PORT), network);
            running = true;
        } finally {
            if (!running) socket.close();
        }

        rx = new Thread(new Runnable() {
            @Override
            public void run() {
                receiveLoop();
            }
        }, "ssdp-rx");
        rx.start();

        beacon = new Thread(new Runnable() {
            @Override
            public void run() {
                beaconLoop();
            }
        }, "ssdp-beacon");
        beacon.start();
    }

    boolean healthy() { return running && !socket.isClosed(); }

    void stop() {
        boolean joined = running;
        running = false;
        if (beacon != null) beacon.interrupt();
        if (rx != null) rx.interrupt();
        try {
            if (joined) announce("ssdp:byebye");
        } catch (Exception ignored) {
        } finally {
            // 关闭套接字同时退出对应接口的组播组、唤醒 receive。
            if (socket != null) socket.close();
        }
    }

    private void receiveLoop() {
        byte[] buf = new byte[2048];
        while (running) {
            try {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                socket.receive(p);
                String msg = new String(p.getData(), 0, p.getLength(), "UTF-8");
                if (!msg.toUpperCase(Locale.US).startsWith("M-SEARCH")) {
                    continue;
                }
                String st = header(msg, "ST");
                if (st == null) {
                    continue;
                }
                reply(p.getAddress(), p.getPort(), st.trim());
            } catch (Exception e) {
                if (running) {
                    try {
                        Thread.sleep(100);
                    } catch (InterruptedException ignored) {
                    }
                }
            }
        }
    }

    private void reply(InetAddress to, int port, String st) throws IOException {
        List<String[]> targets = matchTargets(st);
        for (String[] t : targets) {
            String body = "HTTP/1.1 200 OK\r\n"
                    + "CACHE-CONTROL: max-age=1800\r\n"
                    + "EXT:\r\n"
                    + "LOCATION: " + location() + "\r\n"
                    + "SERVER: Linux/3.10 UPnP/1.0 LocalCast/1.0\r\n"
                    + "ST: " + t[0] + "\r\n"
                    + "USN: " + t[1] + "\r\n"
                    + "BOOTID.UPNP.ORG: 1\r\n"
                    + "CONFIGID.UPNP.ORG: 1\r\n"
                    + "\r\n";
            byte[] b = body.getBytes("UTF-8");
            socket.send(new DatagramPacket(b, b.length, to, port));
        }
    }

    /** ST 命中哪些目标（一个 M-SEARCH 可能命中多条） */
    private List<String[]> matchTargets(String st) {
        List<String[]> out = new ArrayList<String[]>();
        String s = st.toLowerCase(Locale.US);
        if (s.contains("ssdp:all")) {
            out.add(new String[]{"upnp:rootdevice", udn + "::upnp:rootdevice"});
            out.add(new String[]{udn, udn});
            out.add(new String[]{Xml.DEVICE, udn + "::" + Xml.DEVICE});
            out.add(new String[]{Xml.AVT, udn + "::" + Xml.AVT});
            out.add(new String[]{Xml.RCS, udn + "::" + Xml.RCS});
            out.add(new String[]{Xml.CMS, udn + "::" + Xml.CMS});
            return out;
        }
        if (s.contains("upnp:rootdevice")) {
            out.add(new String[]{"upnp:rootdevice", udn + "::upnp:rootdevice"});
        }
        if (s.contains("mediarenderer")) {
            out.add(new String[]{Xml.DEVICE, udn + "::" + Xml.DEVICE});
        }
        if (s.contains("avtransport")) {
            out.add(new String[]{Xml.AVT, udn + "::" + Xml.AVT});
        }
        if (s.contains("renderingcontrol")) {
            out.add(new String[]{Xml.RCS, udn + "::" + Xml.RCS});
        }
        if (s.contains("connectionmanager")) {
            out.add(new String[]{Xml.CMS, udn + "::" + Xml.CMS});
        }
        if (s.contains("uuid:") && !s.contains("::")) {
            out.add(new String[]{udn, udn});
        }
        return out;
    }

    private void beaconLoop() {
        while (running) {
            try {
                announce("ssdp:alive");
                Thread.sleep(180000L);
            } catch (InterruptedException e) {
                break;
            } catch (Exception e) {
                // 交给服务在下一次网络检查时重建组播成员关系。
                running = false;
                socket.close();
            }
        }
    }

    private void announce(String nts) throws IOException {
        List<String[]> all = matchTargets("ssdp:all");
        InetAddress group = InetAddress.getByName(GROUP);
        for (String[] t : all) {
            StringBuilder sb = new StringBuilder();
            sb.append("NOTIFY * HTTP/1.1\r\n");
            sb.append("HOST: ").append(GROUP).append(':').append(PORT).append("\r\n");
            if ("ssdp:alive".equals(nts)) {
                sb.append("CACHE-CONTROL: max-age=1800\r\n");
                sb.append("LOCATION: ").append(location()).append("\r\n");
                sb.append("SERVER: Linux/3.10 UPnP/1.0 LocalCast/1.0\r\n");
                sb.append("BOOTID.UPNP.ORG: 1\r\n");
                sb.append("CONFIGID.UPNP.ORG: 1\r\n");
            }
            sb.append("NT: ").append(t[0]).append("\r\n");
            sb.append("NTS: ").append(nts).append("\r\n");
            sb.append("USN: ").append(t[1]).append("\r\n");
            sb.append("\r\n");
            byte[] b = sb.toString().getBytes("UTF-8");
            socket.send(new DatagramPacket(b, b.length, group, PORT));
        }
    }

    private String location() {
        return "http://" + address + ":" + httpPort + "/desc.xml";
    }

    /** 取本机在局域网里的 IPv4；优先 wlan，其次 eth，最后才用虚拟网卡 */
    static String localIp() {
        try {
            List<NetworkInterface> nis = Collections.list(NetworkInterface.getNetworkInterfaces());
            String wired = null;
            String fallback = null;
            for (NetworkInterface ni : nis) {
                if (!ni.isUp() || ni.isLoopback()) {
                    continue;
                }
                String ip = firstIpv4(ni);
                if (ip == null) {
                    continue;
                }
                String name = ni.getName() == null ? "" : ni.getName().toLowerCase(Locale.US);
                if (name.startsWith("wlan")) {
                    return ip;
                }
                if (name.startsWith("eth") && wired == null) {
                    wired = ip;
                }
                if (fallback == null) {
                    fallback = ip;
                }
            }
            return wired != null ? wired : (fallback != null ? fallback : "127.0.0.1");
        } catch (Exception ignored) {
            return "127.0.0.1";
        }
    }

    private static String firstIpv4(NetworkInterface ni) {
        for (InetAddress a : Collections.list(ni.getInetAddresses())) {
            if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress()
                    && !a.isLinkLocalAddress() && !a.isAnyLocalAddress()) {
                return a.getHostAddress();
            }
        }
        return null;
    }

    private static String header(String msg, String name) {
        for (String line : msg.split("\r\n")) {
            int c = line.indexOf(':');
            if (c > 0 && line.substring(0, c).trim().equalsIgnoreCase(name)) {
                return line.substring(c + 1).trim();
            }
        }
        return null;
    }
}

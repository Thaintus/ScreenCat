package com.dubbo.cast;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URL;
import java.util.HashSet;
import java.util.Set;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** Connections belong to one relay lifetime. Never change process TLS defaults. */
final class RelayHttp {
    private final Set<HttpURLConnection> active = new HashSet<>();
    private boolean stopped;

    final class Body extends java.io.BufferedInputStream {
        final HttpURLConnection connection;
        Body(HttpURLConnection c, InputStream in) {
            super(in);
            connection = c;
        }
        @Override public void close() throws IOException {
            try { super.close(); } finally { release(connection); }
        }
    }

    private static final class TransientStatus extends IOException { }

    // GET only. Probe one byte before anyone can commit headers, write or decrypt.
    Body open(String remote, String range, boolean head) throws IOException {
        long start = System.nanoTime();
        try { return connect(remote,range,head,0); }
        catch (TransientStatus | java.net.SocketException | java.io.EOFException e) {
            if (System.nanoTime()-start >= 1_500_000_000L || Thread.currentThread().isInterrupted()) throw e;
            for (Throwable t = e; t != null; t = t.getCause()) {
                if (t instanceof javax.net.ssl.SSLException || t instanceof java.security.cert.CertificateException) throw e;
            }
            return connect(remote,range,head,start+3_500_000_000L);
        }
    }

    private Body connect(String remote, String range, boolean head, long deadline) throws IOException {
        URL url = new URL(remote);
        for (int hops = 0; hops <= 5; hops++) {
            if (!"https".equals(url.getProtocol()) && !"http".equals(url.getProtocol())) {
                throw new IOException("bad upstream scheme");
            }
            HttpURLConnection c = (HttpURLConnection) url.openConnection();
            boolean handedOff = false;
            try {
                synchronized (this) {
                    if (stopped || Thread.currentThread().isInterrupted()) throw new IOException("stopped");
                    active.add(c);
                }
                if (c instanceof HttpsURLConnection && android.os.Build.VERSION.SDK_INT < 21) {
                    HttpsURLConnection tls = (HttpsURLConnection) c;
                    tls.setSSLSocketFactory(new LegacyTls(tls.getSSLSocketFactory()));
                }
                c.setInstanceFollowRedirects(false);
                c.setUseCaches(false);
                long left = (deadline-System.nanoTime()) / 1_000_000L;
                if (deadline != 0 && left <= 0) throw new IOException("retry timeout");
                c.setConnectTimeout(deadline == 0 ? 5000 : (int)Math.min(left,1000));
                c.setReadTimeout(deadline == 0 ? 8000 : (int)Math.min(left,2000));
                c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 4.4.2; TV) AppleWebKit/537.36 (KHTML, like Gecko) Mobile");
                c.setRequestProperty("Accept-Encoding", "identity");
                if (range != null) c.setRequestProperty("Range", range);
                int code = c.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String location = c.getHeaderField("Location");
                    if (location == null) throw new IOException("no redirect location");
                    URL next = new URL(url, location);
                    if ("https".equals(url.getProtocol()) && !"https".equals(next.getProtocol())) {
                        throw new IOException("insecure redirect");
                    }
                    url = next;
                    continue;
                }
                if ((code == 500 || code == 502 || code == 503 || code == 504)
                        && c.getHeaderField("Retry-After") == null) throw new TransientStatus();
                if (code != 200 && !(range != null && (code == 206 || code == 416))) {
                    throw new IOException("upstream HTTP " + code);
                }
                Body body = new Body(c,code == 416 || head ? new java.io.ByteArrayInputStream(new byte[0]) : c.getInputStream());
                if (!head && code != 416 && length(c) != 0) {
                    body.mark(1);
                    if (body.read() == -1) throw new java.io.EOFException("empty upstream");
                    body.reset();
                }
                handedOff = true;
                return body;
            } finally {
                if (!handedOff) release(c);
            }
        }
        throw new IOException("too many redirects");
    }

    void release(HttpURLConnection c) {
        synchronized (this) { active.remove(c); }
        try { c.disconnect(); } catch (RuntimeException ignored) { }
    }

    void stop() {
        HttpURLConnection[] snapshot;
        synchronized (this) {
            stopped = true;
            snapshot = active.toArray(new HttpURLConnection[active.size()]);
        }
        for (HttpURLConnection c : snapshot) release(c);
    }

    static long length(HttpURLConnection c) {
        try { return Long.parseLong(c.getHeaderField("Content-Length")); }
        catch (NumberFormatException e) { return -1; }
    }

    static byte[] read(Body source, int max) throws IOException {
        try (Body in = source) {
            long expected = length(in.connection);
            if (expected > max) throw new IOException("oversize body");
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            long start = System.nanoTime();
            while ((n = in.read(buf)) != -1) {
                if (Thread.currentThread().isInterrupted() || System.nanoTime() - start > 8_000_000_000L) {
                    throw new IOException("body timeout");
                }
                if (body.size() + n > max) throw new IOException("oversize body");
                body.write(buf, 0, n);
            }
            if (expected >= 0 && body.size() != expected) throw new IOException("short body");
            return body.toByteArray();
        }
    }

    /** API 19 supports TLSv1.2 but may leave it disabled. Preserve platform trust and SNI. */
    private static final class LegacyTls extends SSLSocketFactory {
        private final SSLSocketFactory base;
        LegacyTls(SSLSocketFactory base) { this.base = base; }
        private Socket enable(Socket socket) {
            if (socket instanceof SSLSocket) {
                SSLSocket s = (SSLSocket) socket;
                for (String p : s.getSupportedProtocols()) {
                    if ("TLSv1.2".equals(p)) {
                        s.setEnabledProtocols(new String[]{p});
                        break;
                    }
                }
            }
            return socket;
        }
        public String[] getDefaultCipherSuites() { return base.getDefaultCipherSuites(); }
        public String[] getSupportedCipherSuites() { return base.getSupportedCipherSuites(); }
        public Socket createSocket() throws IOException { return enable(base.createSocket()); }
        public Socket createSocket(Socket s, String h, int p, boolean close) throws IOException { return enable(base.createSocket(s,h,p,close)); }
        public Socket createSocket(String h, int p) throws IOException { return enable(base.createSocket(h,p)); }
        public Socket createSocket(InetAddress h, int p) throws IOException { return enable(base.createSocket(h,p)); }
        public Socket createSocket(String h, int p, InetAddress a, int l) throws IOException { return enable(base.createSocket(h,p,a,l)); }
        public Socket createSocket(InetAddress h, int p, InetAddress a, int l) throws IOException { return enable(base.createSocket(h,p,a,l)); }
    }
}

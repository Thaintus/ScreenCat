package com.dubbo.cast;

import java.io.EOFException;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** One response per socket. A failure after commit ends the stream, never appends a 502. */
final class RelayResponse {
    private static final Pattern RANGE = Pattern.compile("bytes=(\\d*)-(\\d*)", Pattern.CASE_INSENSITIVE);
    private static final Pattern CONTENT_RANGE = Pattern.compile("bytes (\\d+)-(\\d+)/(\\d+|\\*)", Pattern.CASE_INSENSITIVE);
    private final OutputStream out;
    private final String range;
    final boolean head;
    long bodyBytes;
    boolean committed;
    boolean successfulStatus;

    // Classify at the socket boundary: upstream reads can throw the same IOException.
    static final class PlayerDisconnected extends IOException {
        PlayerDisconnected(IOException cause) { super(cause); }
    }

    private void write(byte[] data,int length) throws PlayerDisconnected {
        try { out.write(data,0,length); }
        catch (IOException e) { throw new PlayerDisconnected(e); }
    }

    private void flush() throws PlayerDisconnected {
        try { out.flush(); }
        catch (IOException e) { throw new PlayerDisconnected(e); }
    }

    RelayResponse(OutputStream out, String range, boolean head) {
        this.out = out;
        this.range = range;
        this.head = head;
    }

    private void headers(int code,String type,long size,String cr,boolean ranges) throws IOException {
        String h = "HTTP/1.1 " + code + (code == 200 ? " OK" : code == 206 ? " Partial Content" : " Error")
                + "\r\nContent-Type: " + type
                + (size < 0 ? "" : "\r\nContent-Length: " + size)
                + (cr == null ? "" : "\r\nContent-Range: " + cr)
                + "\r\nAccept-Ranges: " + (ranges ? "bytes" : "none") + "\r\nConnection: close\r\n\r\n";
        Relay.lastReq = (range == null ? "no-range" : range) + " -> " + code + " len=" + size + " cr=" + cr;
        committed = true;
        successfulStatus = code == 200 || code == 206;
        byte[] bytes = h.getBytes("UTF-8");
        write(bytes,bytes.length);
        flush();
    }

    void text(int code, String type, String body) throws IOException {
        byte[] b = body.getBytes("UTF-8");
        headers(code,type,b.length,null,false);
        if (!head) write(b,b.length);
    }

    void forward(RelayHttp.Body in, boolean segment) throws IOException {
        HttpURLConnection c = in.connection;
        int code = c.getResponseCode();
        String cr = c.getHeaderField("Content-Range");
        if (code == 416) {
            headers(416,"text/plain",0,cr,true);
            return;
        }
        String type = c.getContentType();
        if (type == null) type = segment ? "video/mp2t" : "application/octet-stream";
        long size = RelayHttp.length(c);
        if (code == 206) {
            Matcher m = CONTENT_RANGE.matcher(cr == null ? "" : cr);
            if (!m.matches()) throw new IOException("invalid Content-Range");
            long start = Long.parseLong(m.group(1)), end = Long.parseLong(m.group(2));
            long actual = end - start + 1;
            if (actual <= 0 || (size >= 0 && size != actual)
                    || (!"*".equals(m.group(3)) && end >= Long.parseLong(m.group(3)))) {
                throw new IOException("inconsistent Content-Range");
            }
            stream(in,206,type,actual,cr,true);
        } else if (range != null && size >= 0) {
            // Some TS origins ignore Range; slice without allocating the segment.
            slice(in,size,type);
        } else {
            stream(in,200,type,size,null,size >= 0 || "bytes".equalsIgnoreCase(c.getHeaderField("Accept-Ranges")));
        }
    }

    void slice(InputStream in,long size,String type) throws IOException {
        if (range == null) {
            stream(in,200,type,size,null,true);
            return;
        }
        long start = -1, end = size - 1;
        Matcher m = RANGE.matcher(range);
        try {
            if (m.matches()) {
                if (m.group(1).isEmpty()) start = Math.max(0,size - Long.parseLong(m.group(2)));
                else {
                    if (!m.group(2).isEmpty()) end = Math.min(end,Long.parseLong(m.group(2)));
                    start = Long.parseLong(m.group(1));
                }
            }
        } catch (NumberFormatException ignored) { start = -1; }
        if (start < 0 || end < start) {
            headers(416,"text/plain",0,"bytes */" + size,true);
            return;
        }
        if (!head && start > 0) {
            if (in instanceof FileInputStream) ((FileInputStream)in).getChannel().position(start);
            else {
                long remaining = start;
                byte[] buf = new byte[16384];
                while (remaining > 0) {
                    int n = in.read(buf,0,(int)Math.min(remaining,buf.length));
                    if (n < 0) throw new EOFException("short range");
                    remaining -= n;
                }
            }
        }
        stream(in,206,type,end-start+1,"bytes " + start + "-" + end + "/" + size,true);
    }

    private void stream(InputStream in,int code,String type,long size,String cr,boolean ranges) throws IOException {
        if (head || size == 0) {
            headers(code,type,size,cr,ranges);
            return;
        }
        byte[] buf = new byte[32768];
        long remaining = size;
        while (remaining != 0) {
            int n = in.read(buf,0,remaining < 0 ? buf.length : (int)Math.min(remaining,buf.length));
            if (n < 0) {
                if (remaining > 0 || !committed) throw new EOFException("short upstream body");
                break;
            }
            if (!committed) headers(code,type,size,cr,ranges);
            write(buf,n);
            bodyBytes += n;
            if (remaining > 0) remaining -= n;
        }
        flush();
    }
}

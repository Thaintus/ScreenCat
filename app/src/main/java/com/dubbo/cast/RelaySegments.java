package com.dubbo.cast;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Only AES segments need staging: validate padding and know cleartext length before 206. */
final class RelaySegments {
    private static final long LIMIT = 24L * 1024 * 1024;
    private static final class Entry {
        final File file;
        final long size;
        Entry(File file) {
            this.file = file;
            size = file.length();
        }
    }
    private final LinkedHashMap<String,Entry> cache = new LinkedHashMap<>(8,0.75f,true);
    private long bytes;
    private final Map<String,Fetch> pending = new HashMap<>();
    private final File dir;
    private final RelayHttp http;
    private boolean closed;

    RelaySegments(File dir, RelayHttp http) {
        this.dir = dir;
        this.http = http;
    }

    private final class Fetch extends FutureTask<File> {
        final String id;
        Fetch(String id, HlsPlaylist.Segment segment) {
            super(new java.util.concurrent.Callable<File>() {
                public File call() throws Exception { return decrypt(segment); }
            });
            this.id = id;
        }
        // Publish before releasing waiters. Cancellation may race with doFinal().
        @Override protected void set(File file) {
            synchronized (RelaySegments.this) {
                if (closed || isCancelled() || pending.get(id) != this) {
                    file.delete();
                } else {
                    Entry entry = new Entry(file);
                    bytes += entry.size;
                    cache.put(id,entry);
                    while (bytes > LIMIT || cache.size() > 8) {
                        Entry old = cache.remove(cache.keySet().iterator().next());
                        bytes -= old.size;
                        old.file.delete();
                    }
                }
                super.set(file);
            }
        }
        @Override protected void done() {
            synchronized (RelaySegments.this) {
                if (pending.get(id) == this) pending.remove(id);
            }
        }
    }

    private synchronized Fetch request(String id, HlsPlaylist.Segment segment, Executor pool) {
        if (closed) throw new RejectedExecutionException();
        Entry entry = cache.get(id);
        if (entry != null && entry.file.exists()) return null;
        if (entry != null) bytes -= cache.remove(id).size;
        Fetch task = pending.get(id);
        if (task == null) {
            task = new Fetch(id, segment);
            pending.put(id, task);
            try { pool.execute(task); }
            catch (RejectedExecutionException e) { task.cancel(false); throw e; }
        }
        return task;
    }

    FileInputStream open(HlsPlaylist session, int index, Executor pool) throws Exception {
        String id = session.id + ":" + index;
        Fetch task = request(id, session.segments.get(index), pool);
        if (task != null) task.get(12,TimeUnit.SECONDS);
        synchronized (this) {
            Entry entry = cache.get(id);
            if (entry == null) throw new IOException("expired segment");
            // On Android an open descriptor remains readable across LRU unlink.
            return new FileInputStream(entry.file);
        }
    }

    void prefetch(HlsPlaylist session, int index, Executor pool) {
        if (index >= session.segments.size()) return;
        HlsPlaylist.Segment next = session.segments.get(index);
        if (next.key == null) return;
        try { request(session.id + ":" + index, next, pool); }
        catch (RejectedExecutionException ignored) { /* optional */ }
    }

    synchronized void stop() {
        closed = true;
        for (Fetch f : pending.values().toArray(new Fetch[pending.size()])) f.cancel(true);
        for (Entry entry : cache.values()) entry.file.delete();
        cache.clear();
        bytes = 0;
    }

    private static byte[] iv(HlsPlaylist.Segment s) {
        String hex = s.iv == null ? Long.toHexString(s.sequence) : s.iv;
        String padded = "00000000000000000000000000000000".substring(hex.length()) + hex;
        byte[] result = new byte[16];
        for (int i = 0; i < 16; i++) result[i] = (byte)Integer.parseInt(padded.substring(2*i,2*i+2),16);
        return result;
    }

    private File decrypt(HlsPlaylist.Segment s) throws Exception {
        // A key URI can be reused after rotation. Do not retain keys across segments.
        byte[] key = RelayHttp.read(http.open(s.key,null,false),16);
        if (key.length != 16) throw new IOException("invalid AES-128 key");
        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(Cipher.DECRYPT_MODE,new SecretKeySpec(key,"AES"),new IvParameterSpec(iv(s)));
        File file = File.createTempFile("cast-aes-", ".tmp", dir);
        boolean success = false;
        try {
            try (RelayHttp.Body in = http.open(s.url,null,false); FileOutputStream out = new FileOutputStream(file)) {
                long expected = RelayHttp.length(in.connection), total = 0;
                byte[] buf = new byte[32768];
                int n;
                long start = System.nanoTime();
                while ((n = in.read(buf)) != -1) {
                    total += n;
                    if (total > LIMIT || Thread.currentThread().isInterrupted() || System.nanoTime()-start > 12_000_000_000L) {
                        throw new IOException("segment limit");
                    }
                    byte[] plain = cipher.update(buf,0,n);
                    if (plain != null) out.write(plain);
                }
                if (expected >= 0 && total != expected) throw new IOException("short AES body");
                out.write(cipher.doFinal());
            }
            if (file.length() == 0) throw new IOException("empty AES body");
            success = true;
            return file;
        } finally { if (!success) file.delete(); }
    }
}

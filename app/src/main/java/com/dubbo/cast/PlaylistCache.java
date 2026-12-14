package com.dubbo.cast;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 播放列表缓存。
 *
 * 点播的列表允许停留较久，播放器等不起网络往返；直播只允许 1 秒，
 * 否则会把已经过期的分片窗口继续发给播放器。
 * 使用有界 LRU，避免长时间运行后每个投屏地址都永久占内存。
 */
final class PlaylistCache {

    private static final long VOD_TTL_MS = 60_000L;
    private static final long LIVE_TTL_MS = 1_000L;
    private static final int MAX_ENTRIES = 16;

    private static final class Entry {
        final String text;
        final long storedAt;
        final boolean live;

        Entry(String text) {
            this.text = text;
            this.storedAt = System.nanoTime();
            this.live = isLivePlaylist(text);
        }
    }

    private final LinkedHashMap<String, Entry> entries =
            new LinkedHashMap<String, Entry>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, PlaylistCache.Entry> eldest) {
                    return size() > MAX_ENTRIES;
                }
            };

    synchronized boolean isFresh(String uri) {
        Entry e = entries.get(uri);
        return e != null && age(e) < ttl(e);
    }

    synchronized String get(String uri) {
        Entry e = entries.get(uri);
        if (e == null) {
            return null;
        }
        if (age(e) >= ttl(e)) {
            return null;
        }
        return e.text;
    }

    synchronized boolean isLive(String uri) {
        Entry e = entries.get(uri);
        return e != null && e.live;
    }

    synchronized void put(String uri, String text) {
        if (uri != null && text != null) {
            entries.put(uri, new Entry(text));
        }
    }

    synchronized void remove(String uri) {
        entries.remove(uri);
    }

    synchronized void clear() {
        entries.clear();
    }

    private static long age(Entry e) {
        return (System.nanoTime() - e.storedAt) / 1_000_000L;
    }

    private static long ttl(Entry e) {
        return e.live ? LIVE_TTL_MS : VOD_TTL_MS;
    }

    /** 没有 ENDLIST 且未显式声明 VOD 的媒体清单按直播处理。 */
    static boolean isLivePlaylist(String text) {
        return text != null
                && text.contains("#EXTM3U")
                && !text.contains("#EXT-X-ENDLIST")
                && !text.contains("#EXT-X-PLAYLIST-TYPE:VOD");
    }
}

package com.dubbo.cast;

import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Surface;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 播放意图和播放器实例分开管理。只有主线程接触 MediaPlayer。 */
final class Renderer {
    static final Renderer I = new Renderer();

    interface Listener {
        void onChanged();
        void onPlayRequested(String title);
    }

    private static final int MAX_RETRY = 2;
    private static final long PREPARE_TIMEOUT = 30000L;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final java.util.concurrent.ExecutorService events = Background.single("renderer-event");
    private final PlaybackProgress progress = new PlaybackProgress();
    private MediaPlayer mp;
    private Surface surface;
    private Listener listener;
    private int generation, retryCount;
    private boolean prepared, seeking, scheduled;
    private long seekPendingMs = -1;
    private long retryAfter;
    private Runnable watchdog, timeout;

    // HTTP / GENA 线程只读快照，不等待主线程。
    private volatile String state = PlaybackState.NO_MEDIA_PRESENT;
    private volatile String uri = "", metadata = "", title = "", lastError = "";
    private volatile String nextUri = "", nextMetadata = "";
    private volatile int volume = 50;
    private volatile boolean mute, live;
    private volatile long positionMs, durationMs;
    private volatile Runnable eventSink, uiLauncher;

    private Renderer() {}

    void setListener(Listener l) { listener = l; }
    void detachListener(Listener owner) {
        if (listener == owner) listener = null;
    }
    void setUiLauncher(Runnable r) { uiLauncher = r; }
    void setEventSink(Runnable r) { eventSink = r; }
    String getState() { return state; }
    String getUri() { return uri; }
    String getMetadata() { return metadata; }
    String getTitle() { return title; }
    String getNextUri() { return nextUri; }
    String getNextMetadata() { return nextMetadata; }
    int getVolume() { return volume; }
    boolean isMute() { return mute; }
    boolean isLive() { return live; }
    String getLastError() { return lastError; }
    long getDurationMs() { return durationMs; }
    long getPositionMs() { return positionMs; }

    private boolean paused() { return PlaybackState.PAUSED_PLAYBACK.equals(state); }
    private boolean playing() { return PlaybackState.PLAYING.equals(state); }
    private boolean active() {
        return playing() || paused() || PlaybackState.TRANSITIONING.equals(state);
    }
    private boolean hasSurface() { return surface != null && surface.isValid(); }

    // SurfaceHolder callbacks run on the UI thread; an older Activity can exit last.
    void detachSurface(Surface owner) {
        if (surface == owner) setSurface(null);
    }

    void setSurface(Surface s) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post(() -> setSurface(s));
            return;
        }
        surface = s;
        if (!active()) return; // Stop 或自然结束：不因 Surface 重建而重播。
        if (mp != null) {
            if (hasSurface()) {
                try {
                    mp.setSurface(surface);
                    return;
                } catch (Exception ignored) { /* 旧设备不支持重绑 */ }
            }
            rememberPosition();
            discardPlayer();
        }
        schedulePrepare();
    }

    void setUri(String newUri, String newMeta) {
        main.post(() -> select(newUri, newMeta));
    }

    private void select(String source, String meta) {
        discardPlayer();
        resetSession();
        uri = source == null ? "" : source;
        metadata = meta == null ? "" : meta;
        title = parseTitle(metadata);
        live = !uri.isEmpty() && Relay.get().isLiveUri(uri);
        if (uri.isEmpty()) {
            setState(PlaybackState.NO_MEDIA_PRESENT);
            return;
        }
        setState(PlaybackState.TRANSITIONING);
        if (listener != null) listener.onPlayRequested(title);
        Runnable launch = uiLauncher;
        if (launch != null) launch.run();
        schedulePrepare();
    }

    void play() {
        main.post(() -> {
            if (uri.isEmpty() || playing() || PlaybackState.TRANSITIONING.equals(state)) return;
            if (paused() && (live || Relay.get().isLiveUri(uri))) {
                live = true;
                discardPlayer();
                positionMs = 0;
                seekPendingMs = -1;
                lastError = "正在跳到直播最新位置…";
                Relay.get().refreshLive(uri);
            } else if (paused() && prepared) {
                startPlayer();
                return;
            } else if (!paused()) {
                // 自然结束时保留了末帧，只有显式 Play 才重新创建实例。
                discardPlayer();
                retryCount = 0;
                retryAfter = positionMs = 0;
                lastError = "";
            }
            setState(PlaybackState.TRANSITIONING);
            schedulePrepare();
        });
    }

    void pause() {
        main.post(() -> {
            if (!active() || paused()) return;
            if (playing()) {
                try {
                    mp.pause();
                    samplePosition();
                } catch (Exception ignored) {
                    rememberPosition();
                    discardPlayer();
                }
            } else {
                // 准备或退避中暂停：取消未完成的工作，不让迟到的 prepared 自启。
                discardPlayer();
            }
            stopWatching();
            setState(PlaybackState.PAUSED_PLAYBACK);
        });
    }

    void stop() { main.post(() -> end(false)); }
    void clear() { main.post(() -> end(true)); }
    void release() {
        main.post(() -> {
            surface = null;
            end(true);
        });
    }

    private void end(boolean clearUri) {
        discardPlayer();
        resetSession();
        if (clearUri) {
            uri = metadata = title = "";
            live = false;
        }
        setState(uri.isEmpty() ? PlaybackState.NO_MEDIA_PRESENT : PlaybackState.STOPPED);
    }

    private void resetSession() {
        nextUri = nextMetadata = lastError = "";
        durationMs = positionMs = retryAfter = 0;
        seekPendingMs = -1;
        retryCount = 0;
    }

    void setNext(String u, String meta) {
        main.post(() -> {
            nextUri = u == null ? "" : u;
            nextMetadata = meta == null ? "" : meta;
            notifyChanged();
        });
    }

    void playNext() {
        main.post(() -> {
            if (!nextUri.isEmpty()) select(nextUri, nextMetadata);
            else {
                lastError = "没有下一条可播";
                notifyChanged();
            }
        });
    }

    void seek(long ms) {
        main.post(() -> {
            if (live || Relay.get().isLiveUri(uri)) return;
            seekPendingMs = Math.max(0, ms);
            if (prepared && active() && !seeking) applySeek();
        });
    }

    // Some TV decoders omit seek completion, even while paused (no watchdog).
    private final Runnable seekTimeout = this::finishSeek;

    private void finishSeek() {
        if (!seeking || !active()) return;
        main.removeCallbacks(seekTimeout);
        seeking = false;
        samplePosition();
        applySeek();
    }

    private void applySeek() {
        if (seekPendingMs < 0) return;
        if (live || Relay.get().isLiveUri(uri)) {
            seekPendingMs = -1;
            return;
        }
        long target = Math.min(durationMs > 0 ? durationMs : Integer.MAX_VALUE, seekPendingMs);
        seekPendingMs = -1;
        progress.reset();
        try {
            seeking = true;
            mp.seekTo((int) target);
            main.postDelayed(seekTimeout, 5000L);
            positionMs = target;
            notifyChanged();
        } catch (Exception ignored) {
            seeking = false;
        }
    }

    void setVolume(int v) {
        volume = Math.max(0, Math.min(100, v));
        main.post(this::volumeChanged);
    }
    void setMute(boolean m) {
        mute = m;
        main.post(this::volumeChanged);
    }
    private void volumeChanged() {
        if (prepared) applyVolume();
        notifyChanged();
    }
    private void applyVolume() {
        float value = mute ? 0f : volume / 100f;
        try { mp.setVolume(value, value); } catch (Exception ignored) {}
    }

    private boolean current(int gen, MediaPlayer player) {
        return generation == gen && player == mp;
    }

    private void discardPlayer() {
        ++generation; // 即使尚未 new，也必须废弃旧 prepare、重试和二次投递。
        stopWatching();
        cancelTimeout();
        MediaPlayer old = mp;
        mp = null;
        main.removeCallbacks(seekTimeout);
        scheduled = prepared = seeking = false;
        if (old != null) {
            try { old.reset(); } catch (Exception ignored) {}
            try { old.release(); } catch (Exception ignored) {}
        }
    }

    private void schedulePrepare() {
        if (!active() || uri.isEmpty() || mp != null || scheduled) return;
        if (playing()) setState(PlaybackState.TRANSITIONING);
        if (!hasSurface()) return;
        scheduled = true;
        final int gen = generation;
        // 旧电视 OMX 异步释放，重试退避后也留足 400ms。
        long delay = 400L + Math.max(0L, retryAfter - SystemClock.uptimeMillis());
        main.postDelayed(() -> {
            if (!current(gen, null)) return;
            scheduled = false;
            if (active() && hasSurface()) prepare(gen);
        }, delay);
    }

    private void prepare(int gen) {
        try {
            final MediaPlayer player = new MediaPlayer();
            mp = player;
            player.setSurface(surface);
            String source = new java.io.File("/data/local/tmp/norelay").exists()
                    ? uri : Relay.get().wrap(uri);
            player.setDataSource(source);
            player.setOnPreparedListener(p -> {
                if (!current(gen, p) || prepared || !active()) return;
                cancelTimeout();
                // start 失败或 Surface 已失效时可能释放实例，不能在原生回调栈中做。
                main.post(() -> {
                    if (current(gen, p) && !prepared && active()) finishPrepare(p);
                });
            });
            player.setOnSeekCompleteListener(p -> {
                if (current(gen, p)) finishSeek();
            });
            player.setOnCompletionListener(p -> {
                if (!current(gen, p) || !playing()) return;
                main.post(() -> {
                    if (!current(gen, p) || !playing()) return;
                    if (!nextUri.isEmpty()) select(nextUri, nextMetadata);
                    else {
                        stopWatching();
                        if (durationMs > 0) positionMs = durationMs;
                        setState(PlaybackState.STOPPED);
                    }
                });
            });
            player.setOnErrorListener((p, what, extra) -> {
                if (current(gen, p) && active()) {
                    main.post(() -> {
                        if (current(gen, p) && active()) fail(what, extra);
                    });
                }
                return true;
            });
            timeout = () -> {
                if (current(gen, player) && !prepared) fail(1, -110);
            };
            main.postDelayed(timeout, PREPARE_TIMEOUT);
            player.prepareAsync();
        } catch (Exception e) {
            discardPlayer();
            lastError = "播放器初始化失败，请检查片源后重新投屏";
            setState(paused() ? PlaybackState.PAUSED_PLAYBACK : PlaybackState.STOPPED);
        }
    }

    private void finishPrepare(MediaPlayer player) {
        if (!hasSurface()) {
            discardPlayer();
            return;
        }
        try {
            durationMs = Math.max(0, player.getDuration());
        } catch (Exception ignored) { durationMs = 0; }
        live = live || durationMs <= 0 || Relay.get().isLiveUri(uri);
        prepared = true;
        lastError = "";
        applyVolume();
        applySeek();
        if (!paused()) startPlayer();
        else notifyChanged();
    }

    private void cancelTimeout() {
        if (timeout != null) main.removeCallbacks(timeout);
        timeout = null;
    }

    private void startPlayer() {
        try {
            mp.start();
        } catch (Exception e) {
            fail(-38, 0);
            return;
        }
        stopWatching();
        final int gen = generation;
        final MediaPlayer player = mp;
        watchdog = new Runnable() {
            @Override public void run() {
                if (this != watchdog || !current(gen, player) || !playing()) return;
                if (!hasSurface()) {
                    setSurface(null);
                    return;
                }
                if (!seeking) {
                    long pos = samplePosition();
                    progress.sample(SystemClock.uptimeMillis(), pos);
                    if (progress.healthy()) retryCount = 0;
                    if (!live && Relay.get().isLiveUri(uri)) live = true;
                    if (live && progress.stalled() && (durationMs <= 0 || pos < durationMs - 2000)) {
                        fail(1, -110);
                        return;
                    }
                }
                main.postDelayed(this, 1000L);
            }
        };
        main.postDelayed(watchdog, 1000L);
        setState(PlaybackState.PLAYING);
    }

    private void stopWatching() {
        if (watchdog != null) main.removeCallbacks(watchdog);
        watchdog = null;
        progress.reset();
    }

    private long samplePosition() {
        if (!prepared || seeking) return -1;
        try {
            long p = mp.getCurrentPosition();
            if (durationMs > 0) p = Math.min(p, durationMs);
            if (p > 0) positionMs = p;
            return p;
        } catch (Exception ignored) { return -1; }
    }

    private void rememberPosition() {
        if (live || seekPendingMs >= 0) return;
        samplePosition();
        if (positionMs > 0) seekPendingMs = positionMs;
    }

    private void fail(int what, int extra) {
        rememberPosition();
        discardPlayer();
        if (paused()) return;
        if (isRetryable(what, extra) && retryCount < MAX_RETRY) {
            retryCount++;
            if (live) {
                positionMs = 0;
                Relay.get().refreshLive(uri);
            }
            long cooldown = live ? 4000L * retryCount : (retryCount == 1 ? 1200L : 2500L);
            retryAfter = SystemClock.uptimeMillis() + cooldown;
            lastError = "播放中断，正在重连（" + retryCount + "/" + MAX_RETRY + "）…";
            setState(PlaybackState.TRANSITIONING);
            schedulePrepare();
            return;
        }
        lastError = humanize(what, extra);
        setState(PlaybackState.STOPPED);
    }

    private static boolean isRetryable(int what, int extra) {
        return what != -38 && what != 200 && extra != -1010 && extra != -1007;
    }

    private static String humanize(int what, int extra) {
        String hint;
        if (what == 100) hint = "系统解码服务异常，播放器已重置，请重新投屏";
        else if (what == 200) hint = "该视频不支持边下边播";
        else if (what == -38) hint = "这台电视解不了该视频（编码或码率超出能力）";
        else if (extra == -1004) hint = "网络读取失败，请检查 Wi-Fi 后重新投屏";
        else if (extra == -1007) hint = "视频文件损坏或格式异常";
        else if (extra == -1010) hint = "不支持该视频的编码格式";
        else if (extra == -110) hint = "加载超时，请重新投屏";
        else hint = "播放器无法解码该视频";
        String advice = !isRetryable(what, extra) ? "建议在手机上换个清晰度（1080p 以下）或换片源" : "请重新投屏试试";
        return hint + "。" + advice + "（错误码 " + what + "/" + extra + "）";
    }

    private void setState(String s) {
        state = s;
        notifyChanged();
    }

    private void notifyChanged() {
        if (listener != null) listener.onChanged();
        final Runnable sink = eventSink;
        if (sink != null) events.execute(() -> {
            try { sink.run(); } catch (Exception ignored) {}
        });
    }

    private static String parseTitle(String didl) {
        if (didl == null || didl.isEmpty()) return "";
        Matcher m = Pattern.compile("<dc:title[^>]*>(.*?)</dc:title>", Pattern.DOTALL).matcher(didl);
        return m.find() ? Xml.unesc(m.group(1)).trim() : "";
    }
}

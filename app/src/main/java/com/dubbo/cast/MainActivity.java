package com.dubbo.cast;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

public class MainActivity extends Activity implements Renderer.Listener {
    private static final long SEEK_THROTTLE_MS = 160L;
    private static final long EXIT_CONFIRM_MS = 2000L;
    private static final int MUTED = 0xFFA6BFD6;
    private static final int LIGHT = 0xFFE0EFFB;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private float scale;
    private View idlePanel;
    private LinearLayout overlay;
    private SeekProgressView progress;
    private TextView titleView, stateView, errorView, hintView, discovery;
    private String address, lastUri = "", lastState = "", lastError = "";
    private long seekAccum, seekTargetMs, lastSeekAt, suppressTickUntil;
    private boolean exitArmed, ended;
    private volatile boolean resumed;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        BootDiag.record(this, "MainActivity");
        AppConfig.migrate(this);
        setContentView(buildUi());
        startService(new Intent(this, CastService.class));
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        Renderer.I.setListener(this);
        lastState = "";
        applyState();
    }

    @Override protected void onPause() {
        resumed = false;
        ui.removeCallbacksAndMessages(null);
        hideHint.run();
        hideOverlay.run();
        exitArmed = false;
        lastSeekAt = suppressTickUntil = 0;
        super.onPause();
    }

    @Override protected void onDestroy() {
        Renderer.I.detachListener(this);
        ui.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private View buildUi() {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        // 电视以画幅为基准，避免小屏高密度机型挤掉底栏。1080p 对应 2 px / 单位。
        scale = Math.min(dm.widthPixels / 960f, dm.heightPixels / 540f);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        // 始终可见，只切换上层不透明的等待页。Surface 生命周期独立于播放状态。
        SurfaceView surface = new SurfaceView(this);
        surface.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder holder) {
                Renderer.I.setSurface(holder.getSurface());
            }
            @Override public void surfaceChanged(SurfaceHolder holder, int format, int w, int h) {
                // 同一个 Surface 改变尺寸不需要重新绑定播放器。
            }
            @Override public void surfaceDestroyed(SurfaceHolder holder) {
                Renderer.I.detachSurface(holder.getSurface());
            }
        });
        root.addView(surface, MATCH_PARENT, MATCH_PARENT);
        idlePanel = buildIdle();
        root.addView(idlePanel, MATCH_PARENT, MATCH_PARENT);

        overlay = new LinearLayout(this);
        overlay.setOrientation(LinearLayout.VERTICAL);
        overlay.setPadding(dp(56), dp(64), dp(56), dp(34));
        overlay.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x00020B14, 0xCA020B14, 0xF5020B14}));
        overlay.setVisibility(View.GONE);
        titleView = text(22, Color.WHITE);
        titleView.setShadowLayer(dp(3), 0, 1, Color.BLACK);
        overlay.addView(titleView, MATCH_PARENT, WRAP_CONTENT);
        progress = new SeekProgressView(this);
        LinearLayout.LayoutParams track = row(9, dp(14));
        track.width = MATCH_PARENT;
        overlay.addView(progress, track);
        stateView = text(16, LIGHT);
        overlay.addView(stateView, row(7, WRAP_CONTENT));
        errorView = text(16, 0xFFFFBCAC);
        overlay.addView(errorView, row(6, WRAP_CONTENT));
        root.addView(overlay, new FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM));

        hintView = text(17, Color.WHITE);
        hintView.setPadding(dp(20), dp(9), dp(20), dp(9));
        hintView.setBackground(box(0xE519364D, 8));
        hintView.setVisibility(View.GONE);
        FrameLayout.LayoutParams top = new FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        top.topMargin = dp(34);
        root.addView(hintView, top);
        return root;
    }

    private View buildIdle() {
        FrameLayout panel = new FrameLayout(this);
        panel.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xFF102F49, 0xFF0B223A, 0xFF071426}));
        panel.setPadding(dp(56), dp(32), dp(56), dp(36));
        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.VERTICAL);
        hero.setGravity(Gravity.CENTER);
        hero.setPadding(0, 0, 0, dp(40));
        hero.addView(new CastUiMark(this), dp(80), dp(64));
        TextView name = text(46, Color.WHITE);
        name.setText(AppConfig.friendlyName(this));
        name.setGravity(Gravity.CENTER);
        name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        hero.addView(name, row(19, WRAP_CONTENT));
        TextView guide = text(18, LIGHT);
        guide.setText(R.string.cast_instructions);
        hero.addView(guide, row(12, WRAP_CONTENT));
        discovery = text(15, MUTED);
        discovery.setCompoundDrawablePadding(dp(9));
        hero.addView(discovery, row(19, WRAP_CONTENT));
        panel.addView(hero, MATCH_PARENT, MATCH_PARENT);

        LinearLayout keys = new LinearLayout(this);
        keys.setGravity(Gravity.CENTER);
        TextView caption = text(14, MUTED);
        caption.setText(R.string.cast_keys);
        keys.addView(caption);
        addKey(keys, R.string.cast_key_ok, R.string.cast_toggle);
        addKey(keys, R.string.cast_key_seek, R.string.cast_step);
        addKey(keys, R.string.cast_key_menu, R.string.cast_info);
        addKey(keys, R.string.cast_key_back, R.string.cast_stop);
        panel.addView(keys, new FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM));
        return panel;
    }

    private void addKey(LinearLayout keys, int label, int action) {
        TextView key = text(14, Color.WHITE);
        key.setText(label);
        key.setPadding(dp(9), dp(4), dp(9), dp(4));
        GradientDrawable outline = box(0x122D5772, 5);
        outline.setStroke(Math.max(1, dp(1)), 0x718CABBF);
        key.setBackground(outline);
        LinearLayout.LayoutParams lp = row(0, WRAP_CONTENT);
        lp.setMarginStart(dp(28));
        keys.addView(key, lp);
        TextView description = text(14, LIGHT);
        description.setText(action);
        description.setPaddingRelative(dp(9), 0, 0, 0);
        keys.addView(description);
    }

    private TextView text(int size, int color) {
        TextView t = new TextView(this);
        t.setTextColor(color);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(size));
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        return t;
    }

    private GradientDrawable box(int color, int radius) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(dp(radius));
        return bg;
    }

    private LinearLayout.LayoutParams row(int margin, int height) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(WRAP_CONTENT, height);
        lp.topMargin = dp(margin);
        return lp;
    }

    private int dp(int units) {
        return Math.round(units * scale);
    }

    private final Runnable refreshDiscovery = new Runnable() {
        @Override public void run() {
            if (!resumed || idlePanel.getVisibility() != View.VISIBLE) return;
            String next = CastService.readyAddress();
            if (!next.equals(address)) {
                address = next;
                boolean ready = !next.isEmpty();
                GradientDrawable dot = box(ready ? 0xFF57E1BD : 0xFFFFC479, 4);
                dot.setBounds(0, 0, dp(8), dp(8));
                discovery.setCompoundDrawablesRelative(dot, null, null, null);
                discovery.setText(ready ? getString(R.string.cast_ready, address) : getString(R.string.cast_waiting));
            }
            ui.postDelayed(this, 3000L);
        }
    };

    void applyState() {
        if (!resumed) return;
        String s = Renderer.I.getState();
        String uri = Renderer.I.getUri();
        String error = Renderer.I.getLastError();
        boolean session = !uri.isEmpty();
        boolean playing = PlaybackState.PLAYING.equals(s);
        boolean changed = !uri.equals(lastUri) || !s.equals(lastState) || !error.equals(lastError);
        if (!uri.equals(lastUri) || PlaybackState.TRANSITIONING.equals(s) || PlaybackState.STOPPED.equals(s)) {
            lastSeekAt = suppressTickUntil = 0;
            progress.reset();
        }
        ended = PlaybackState.STOPPED.equals(s) && error.isEmpty()
                && Renderer.I.getDurationMs() > 0 && Renderer.I.getPositionMs() >= Renderer.I.getDurationMs();
        lastState = s;
        lastUri = uri;
        lastError = error;
        idlePanel.setVisibility(session ? View.GONE : View.VISIBLE);
        getWindow().getDecorView().setKeepScreenOn(session && playing);
        ui.removeCallbacks(refreshDiscovery);
        if (!session) {
            ui.removeCallbacks(hideOverlay);
            hideOverlay.run();
            refreshDiscovery.run();
            return;
        }
        exitArmed = false;
        if (changed) {
            hideHint.run();
            showOverlayBriefly();
        } else if (overlay.getVisibility() == View.VISIBLE) {
            updateTimeText();
        }
    }

    private void updateTimeText() {
        boolean live = Renderer.I.isLive();
        long duration = Renderer.I.getDurationMs();
        boolean failed = !lastError.isEmpty() && PlaybackState.STOPPED.equals(lastState);
        boolean seekable = CastUiPolicy.seekable(live, duration) && !failed;
        String state = getString(failed ? R.string.cast_error
                : ended ? R.string.cast_ended : stateText(lastState));
        progress.setVisibility(seekable ? View.VISIBLE : View.GONE);
        if (seekable) {
            long position = SystemClock.uptimeMillis() < suppressTickUntil ? seekTargetMs : Renderer.I.getPositionMs();
            position = Math.max(0, Math.min(duration, position));
            progress.setProgress(position, duration);
            stateView.setText(getString(R.string.cast_vod, state, WebServer.fmt(position), WebServer.fmt(duration)));
        } else {
            stateView.setText(live ? getString(R.string.cast_live, state) : state);
        }
    }

    private boolean shouldTick() {
        return CastUiPolicy.tick(resumed, overlay.getVisibility() == View.VISIBLE,
                PlaybackState.PLAYING.equals(lastState), progress.getVisibility() == View.VISIBLE);
    }

    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            if (!shouldTick()) return;
            updateTimeText();
            if (shouldTick()) ui.postDelayed(this, 500L);
        }
    };

    private void showOverlayBriefly() {
        if (!resumed || Renderer.I.getUri().isEmpty()) return;
        ui.removeCallbacks(hideOverlay);
        ui.removeCallbacks(ticker);
        overlay.setVisibility(View.VISIBLE);
        String title = Renderer.I.getTitle();
        titleView.setText(TextUtils.isEmpty(title) ? getString(R.string.cast_title) : title);
        errorView.setVisibility(lastError.isEmpty() ? View.GONE : View.VISIBLE);
        errorView.setText(lastError);
        updateTimeText();
        if (shouldTick()) ui.postDelayed(ticker, 500L);
        if (PlaybackState.PLAYING.equals(lastState) || ended
                || (PlaybackState.PAUSED_PLAYBACK.equals(lastState) && lastError.isEmpty())) {
            ui.postDelayed(hideOverlay, 3000L);
        }
    }

    private final Runnable hideOverlay = () -> {
        overlay.setVisibility(View.GONE);
        ui.removeCallbacks(ticker);
    };

    private void showHint(String msg) {
        hintView.setText(msg);
        hintView.setVisibility(View.VISIBLE);
        ui.removeCallbacks(hideHint);
        ui.postDelayed(hideHint, 1600L);
    }

    private final Runnable hideHint = () -> hintView.setVisibility(View.GONE);
    private final Runnable disarmExit = () -> exitArmed = false;

    private static int stateText(String s) {
        if (PlaybackState.PLAYING.equals(s)) return R.string.cast_playing;
        if (PlaybackState.PAUSED_PLAYBACK.equals(s)) return R.string.cast_paused;
        if (PlaybackState.TRANSITIONING.equals(s)) return R.string.cast_buffering;
        return R.string.cast_stopped;
    }

    @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
        boolean session = !Renderer.I.getUri().isEmpty();
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
                if (!session || event.getRepeatCount() > 0) return true;
                if (PlaybackState.PLAYING.equals(Renderer.I.getState())) Renderer.I.pause();
                else Renderer.I.play();
                showOverlayBriefly();
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_MEDIA_REWIND:
                if (!session) break;
                doSeek(-1, event);
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                if (!session) break;
                doSeek(1, event);
                return true;
            case KeyEvent.KEYCODE_BACK:
                if (event.getRepeatCount() > 0) return true;
                if (session) {
                    Renderer.I.clear();
                    exitArmed = false;
                    showHint(getString(R.string.cast_done));
                } else if (exitArmed) {
                    stopService(new Intent(this, CastService.class));
                    finish();
                } else {
                    exitArmed = true;
                    showHint(getString(R.string.cast_exit));
                    ui.removeCallbacks(disarmExit);
                    ui.postDelayed(disarmExit, EXIT_CONFIRM_MS);
                }
                return true;
            case KeyEvent.KEYCODE_MENU:
                if (!session) break;
                showOverlayBriefly();
                return true;
            default:
                break;
        }
        return super.onKeyDown(keyCode, event);
    }

    private void doSeek(int direction, KeyEvent event) {
        long duration = Renderer.I.getDurationMs();
        if (!CastUiPolicy.seekable(Renderer.I.isLive(), duration)
                || !(PlaybackState.PLAYING.equals(lastState) || PlaybackState.PAUSED_PLAYBACK.equals(lastState))) {
            showOverlayBriefly();
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (event.getRepeatCount() > 0 && now - lastSeekAt < SEEK_THROTTLE_MS) return;
        if (lastSeekAt == 0 || now - lastSeekAt > 1500) {
            seekAccum = 0;
            seekTargetMs = Renderer.I.getPositionMs();
        }
        lastSeekAt = now;
        long next = CastUiPolicy.step(seekTargetMs, direction, duration);
        seekAccum += next - seekTargetMs;
        seekTargetMs = next;
        suppressTickUntil = now + 900;
        Renderer.I.seek(next);
        showHint(getString(seekAccum >= 0 ? R.string.cast_forward : R.string.cast_rewind,
                Math.abs(seekAccum) / 1000, WebServer.fmt(next)));
        showOverlayBriefly();
    }

    private final Runnable syncState = this::applyState;

    @Override public void onChanged() {
        if (!resumed) return;
        ui.removeCallbacks(syncState);
        ui.post(syncState);
    }

    @Override public void onPlayRequested(String title) {
        onChanged();
    }
}

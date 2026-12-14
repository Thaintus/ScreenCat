package com.dubbo.cast;

import android.content.Context;
import android.content.SharedPreferences;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 记录开机过程中「到底走到哪一步」，用来诊断自启为什么没生效。
 *
 * 这台电视的固件做了两阶段包扫描（Boot Optimization）：开机先只扫核心应用，
 * 第三方包稍后才扫。标准做法下第三方很容易错过 BOOT_COMPLETED，
 * 而 adb 手工发广播又被系统拦成 0 个接收器，没法直接测。
 * 所以只能让 App 自己记账：只要 onReceive / onCreate 被执行过就写盘。
 *
 * 仅开机入口同步落盘，避免日常启动和网络事件阻塞主线程。
 */
final class BootDiag {

    private static final String PREF = "boot_diag";
    /** 最多保留几行，避免无限增长 */
    private static final int MAX_LINES = 8;

    private static volatile String log = "";
    private static volatile boolean loaded;

    private BootDiag() {
    }

    static synchronized void init(Context context) {
        if (loaded || context == null) {
            return;
        }
        try {
            log = context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString("log", "");
            loaded = true;
        } catch (Exception ignored) {
        }
    }

    private static boolean isBootEvent(String event) {
        return "BootActivity".equals(event)
                || "android.intent.action.BOOT_COMPLETED".equals(event)
                || "android.intent.action.QUICKBOOT_POWERON".equals(event)
                || "android.intent.action.HTC_QUICKBOOT_POWERON".equals(event)
                || "android.intent.action.BOOT_COMPLETED_JAMDEO".equals(event)
                || "com.duokan.duokanplayer.BOOT_COMPLETED".equals(event);
    }

    static synchronized void record(Context context, String event) {
        if (context == null) {
            return;
        }
        init(context);
        String t;
        try {
            t = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(new Date());
        } catch (Exception e) {
            t = "?";
        }
        StringBuilder sb = new StringBuilder(log == null ? "" : log);
        if (sb.length() > 0) {
            sb.append('\n');
        }
        sb.append(t).append(' ').append(event);
        // 只保留最后 MAX_LINES 行
        String[] lines = sb.toString().split("\n");
        if (lines.length > MAX_LINES) {
            StringBuilder trim = new StringBuilder();
            for (int i = lines.length - MAX_LINES; i < lines.length; i++) {
                if (trim.length() > 0) {
                    trim.append('\n');
                }
                trim.append(lines[i]);
            }
            sb = trim;
        }
        log = sb.toString();
        try {
            SharedPreferences.Editor editor = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                    .edit().putString("log", log);
            // 开机广播返回或 BootActivity 结束后进程可能立即被回收，丢记录会误判为没启动。
            if (isBootEvent(event)) editor.commit();
            else editor.apply();
        } catch (Exception ignored) {
        }
    }

    static String summary() {
        if (log == null || log.isEmpty()) {
            return "none";
        }
        return log.replace("\n", " ;; ");
    }
}

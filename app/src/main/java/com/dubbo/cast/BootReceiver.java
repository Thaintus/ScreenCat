package com.dubbo.cast;

import android.app.ActivityManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;

import java.util.List;

/**
 * 开机自启：只把接收端服务拉起来（SSDP + HTTP 常驻，手机才扫得到）。
 *
 * 刻意**不**在开机时启动主界面——否则会顶掉当贝桌面，变成一开机就进投屏页。
 * 真正的界面等手机投屏过来时由 CastService 自动拉起（见 Renderer.uiLauncher）。
 *
 * 这台电视的固件把 ActivityManagerService 换成了
 * com.android.server.am.JamdeoBOActivityManagerService（BO = Boot Optimize），
 * 标准 BOOT_COMPLETED 只发给系统应用：实测 com.jamdeo.tv.mediacenter 能收到，
 * 我们的第三方包收不到（干净重启轮询 175 秒无进程）。
 * 系统应用 com.jamdeo.tv.livetv 监听的是厂商自定义动作
 * android.intent.action.BOOT_COMPLETED_JAMDEO，所以这里一并注册。
 *
 * 两条腿走路（开机阶段起后台服务仍可能被拦）：
 *   1) 正常路径：startService
 *   2) 兜底路径：拉起一个 Translucent 的 BootActivity，由它再 startService 然后自杀
 * USER_PRESENT 走第 1 条——这个广播随时可能来，绝不能弹界面。
 */
public class BootReceiver extends BroadcastReceiver {

    /** 厂商自定义开机广播（AMS 由 JamdeoBOActivityManagerService 发送） */
    private static final String ACTION_JAMDEO_BOOT = "android.intent.action.BOOT_COMPLETED_JAMDEO";
    /** 面板点亮：开机、从待机唤醒、切信号源都可能发 */
    private static final String ACTION_PANEL_ON = "android.intent.action.ACTION_PANEL_ON";
    /** 当贝桌面同样注册的厂商开机动作（多看），海信固件在标准 BOOT_COMPLETED 之外会发它 */
    private static final String ACTION_DUOKAN_BOOT = "com.duokan.duokanplayer.BOOT_COMPLETED";
    /** 乐视系固件的“屏幕点亮”，海信上不一定发，但注册零成本 */
    private static final String ACTION_LETV_SCREENON = "android.intent.action.LETV_SCREENON";
    /** 诊断用：adb 手工发这个动作，确认接收器链路本身是通的 */
    static final String ACTION_DIAG_PING = "com.dubbo.cast.DIAG_PING";

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (action == null) {
            return;
        }
        // 先记账：哪怕后面服务没起来，也能在状态页看到“广播到过”
        BootDiag.record(context, action);
        if (ACTION_DIAG_PING.equals(action)) {
            return;
        }
        boolean boot = Intent.ACTION_BOOT_COMPLETED.equals(action)
                || "android.intent.action.QUICKBOOT_POWERON".equals(action)
                || "android.intent.action.HTC_QUICKBOOT_POWERON".equals(action)
                || ACTION_JAMDEO_BOOT.equals(action)
                || ACTION_DUOKAN_BOOT.equals(action);
        boolean panelOn = ACTION_PANEL_ON.equals(action) || ACTION_LETV_SCREENON.equals(action);
        // 屏幕点亮只起服务，绝不弹界面：一天会亮很多次。
        boolean userPresent = Intent.ACTION_USER_PRESENT.equals(action)
                || Intent.ACTION_SCREEN_ON.equals(action)
                || "android.net.conn.CONNECTIVITY_CHANGE".equals(action)
                || Intent.ACTION_TIME_CHANGED.equals(action)
                || "android.intent.action.TIME_SET".equals(action);
        if (!boot && !panelOn && !userPresent) {
            return;
        }
        // 服务已经在跑就别再折腾：面板点亮一天会来很多次
        if (isServiceRunning(context)) {
            return;
        }
        try {
            context.startService(new Intent(context, CastService.class));
        } catch (Exception ignored) {
        }
        if (!boot && !panelOn) {
            return;
        }
        try {
            Intent i = new Intent(context, BootActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_NO_ANIMATION
                    | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);
            context.startActivity(i);
        } catch (Exception ignored) {
        }
    }

    private static boolean isServiceRunning(Context context) {
        try {
            ActivityManager am =
                    (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) {
                return false;
            }
            List<ActivityManager.RunningServiceInfo> list = am.getRunningServices(64);
            if (list == null) {
                return false;
            }
            ComponentName me = new ComponentName(context, CastService.class);
            for (ActivityManager.RunningServiceInfo info : list) {
                if (me.equals(info.service)) {
                    return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }
}

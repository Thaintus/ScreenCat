package com.dubbo.cast;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.os.IBinder;
import android.os.PowerManager;
import android.content.BroadcastReceiver;
import android.content.IntentFilter;
import android.net.ConnectivityManager;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 前台服务：拉起 SSDP + HTTP，并在有订阅者时每秒回报播放进度。
 */
public final class CastService extends Service {

    static final String ACTION_START = "com.dubbo.cast.START";
    static final int NOTIFY_ID = 1001;

    private SsdpServer ssdp;
    private volatile WebServer web;
    private WifiManager.MulticastLock multicastLock;
    private PowerManager.WakeLock wakeLock;
    private static volatile String readyIp = "";
    static String readyAddress() { return readyIp; }

    // 唯一周期任务串行管理启动、重试和换网，广播只使缓存失效，不累积任务。
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private volatile boolean started;
    private boolean registered;
    private volatile int generation;
    private int checkedGeneration = -1;
    private int countdown;
    private final BroadcastReceiver network = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            synchronized (CastService.this) {
                if (!started) return;
                readyIp = "";
                generation++;
            }
        }
    };

    private void tick() {
        if (!started) return;
        try {
            int current = generation;
            if (checkedGeneration != current || countdown-- <= 0 || (ssdp != null && !ssdp.healthy())) {
                countdown = 4;
                checkNetwork(current);
                checkedGeneration = current;
            }
            WebServer w = web;
            if (w != null && w.hasAvtSubscribers()
                    && PlaybackState.PLAYING.equals(Renderer.I.getState())) w.notifyAvt();
        } catch (Exception failure) {
            // 周期任务抛出异常会被永久取消；失败后释放所有资源并等待重试。
            disconnect();
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!started) startForeground(NOTIFY_ID, buildNotification());
        BootDiag.record(this, "service");
        if (!started) {
            Relay.init(this);
            started = true;
            try {
                registerReceiver(network, new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION));
                registered = true;
            } catch (RuntimeException ignored) {
                // 厂商系统可能禁用广播，后台仍定期核对网卡。
            }
            worker.scheduleWithFixedDelay(this::tick, 0, 1, TimeUnit.SECONDS);
        }
        return START_STICKY;
    }

    private Notification buildNotification() {
        Notification.Builder b = new Notification.Builder(this)
                .setContentTitle("本地投屏")
                .setContentText("正在等待手机投屏 · " + friendlyName())
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setOngoing(true);
        return b.getNotification();
    }

    String friendlyName() {
        return AppConfig.friendlyName(this);
    }

    private void checkNetwork(int current) throws java.io.IOException {
        String ip = SsdpServer.localIp();
        if ("127.0.0.1".equals(ip)) {
            if (web != null) disconnect();
            return;
        }
        if (ip.equals(readyIp) && ssdp != null && ssdp.healthy()) return;
        String udn = AppConfig.udn(this);
        String name = friendlyName();
        synchronized (this) {
            if (!started || generation != current) return;
            readyIp = "";
        }
        // 同一个地址重新联网也要重新入组；HTTP 监听所有接口，尽量保留订阅。
        stopDiscovery();
        int port;
        synchronized (this) {
            if (!started || generation != current) return;
            if (web == null) {
                acquireLocks();
                web = new WebServer(name, udn, 49200);
                web.start();
                Renderer.I.setEventSink(web::notifyAvt);
                Renderer.I.setUiLauncher(this::launch);
            }
            port = web.getPort();
        }
        ssdp = new SsdpServer(udn, port);
        ssdp.start(ip);
        synchronized (this) {
            if (started && generation == current && ssdp.healthy()) readyIp = ip;
        }
    }

    private void launch() {
        if (!started || web == null) return;
        try {
            Intent i = new Intent(this, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(i);
        } catch (Exception ignored) { }
    }

    private void stopDiscovery() {
        if (ssdp != null) ssdp.stop();
        ssdp = null;
    }

    private void disconnect() {
        synchronized (this) {
            if (started) detach();
        }
        stopDiscovery();
    }

    @SuppressLint("WakelockTimeout")
    private void acquireLocks() {
        try {
            // 必须用 Application context：API 19 上 Activity/Service 持有的 WifiManager 会泄漏
            Context app = getApplicationContext();
            WifiManager wm = (WifiManager) app.getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                multicastLock = wm.createMulticastLock("localcast:ssdp");
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
            }
        } catch (Exception ignored) {
        }
        try {
            PowerManager pm = (PowerManager) getApplicationContext()
                    .getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                // 投屏接收端需要长期常驻；设备是电视，长期插电，不做超时释放
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "localcast:service");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire();
            }
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onDestroy() {
        synchronized (this) {
            started = false;
            detach();
        }
        if (registered) unregisterReceiver(network);
        // 与尚未完成的 join 串行，避免主线程发送 byebye 或遗漏刚创建的套接字。
        worker.execute(this::stopDiscovery);
        worker.shutdown();
        Renderer.I.release();
        Relay.shutdown();
        super.onDestroy();
    }

    private void detach() {
        readyIp = "";
        Renderer.I.setUiLauncher(null);
        Renderer.I.setEventSink(null);
        if (web != null) {
            web.stop();
            web = null;
        }
        release(multicastLock);
        release(wakeLock);
        multicastLock = null;
        wakeLock = null;
    }

    private static void release(Object lock) {
        try {
            if (lock instanceof WifiManager.MulticastLock) {
                ((WifiManager.MulticastLock) lock).release();
            } else if (lock instanceof PowerManager.WakeLock) {
                ((PowerManager.WakeLock) lock).release();
            }
        } catch (Exception ignored) {
        }
    }
}

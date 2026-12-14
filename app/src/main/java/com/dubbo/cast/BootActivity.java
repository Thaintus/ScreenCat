package com.dubbo.cast;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/**
 * 开机拉起用的“隐形界面”。
 *
 * 为什么不用纯 Service：这台电视的固件对「开机阶段从广播里 startService」有限制，
 * 实测被 startService 后进程根本没起来。Activity 的启动优先级更高，能绕开这条限制。
 * 本界面是 Translucent.NoTitleBar + noHistory，onCreate 里起完服务立刻 finish()，用户看不到任何 UI。
 */
public class BootActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        BootDiag.record(this, "BootActivity");
        try {
            startService(new Intent(this, CastService.class));
        } catch (Exception ignored) {
        }
        finish();
        overridePendingTransition(0, 0);
    }
}

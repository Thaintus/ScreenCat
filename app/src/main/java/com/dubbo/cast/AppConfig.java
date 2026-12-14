package com.dubbo.cast;

import android.content.Context;
import android.content.SharedPreferences;
import android.preference.PreferenceManager;

import java.util.UUID;

/** 设备级配置：应用名、稳定 UDN，以及旧版本配置迁移。 */
final class AppConfig {

    static final String KEY_NAME = "friendly_name";
    static final String DEFAULT_NAME = "客厅电视";
    /** 旧版本默认名，升级时自动迁移掉。 */
    private static final String LEGACY_NAME = "客厅电视 · 无广告投屏";
    private static final String KEY_UDN = "udn";

    private AppConfig() {
    }

    static void migrate(Context ctx) {
        SharedPreferences sp = PreferenceManager.getDefaultSharedPreferences(ctx);
        if (!sp.contains(KEY_NAME)) {
            sp.edit().putString(KEY_NAME, DEFAULT_NAME).apply();
        } else if (LEGACY_NAME.equals(sp.getString(KEY_NAME, ""))) {
            sp.edit().putString(KEY_NAME, DEFAULT_NAME).apply();
        }
    }

    static String friendlyName(Context ctx) {
        String name = PreferenceManager.getDefaultSharedPreferences(ctx)
                .getString(KEY_NAME, DEFAULT_NAME);
        if (name == null || name.trim().isEmpty() || LEGACY_NAME.equals(name)) {
            return DEFAULT_NAME;
        }
        return name.trim();
    }

    /** UDN 必须稳定，否则手机会把设备当成新设备重复列出。 */
    static String udn(Context ctx) {
        SharedPreferences sp = PreferenceManager.getDefaultSharedPreferences(ctx);
        String value = sp.getString(KEY_UDN, null);
        if (value == null || value.trim().isEmpty()) {
            value = "uuid:" + UUID.randomUUID().toString();
            sp.edit().putString(KEY_UDN, value).apply();
        }
        return value;
    }
}

package com.dubbo.cast;

final class CastUiPolicy {
    private CastUiPolicy() {}

    static boolean tick(boolean resumed, boolean visible, boolean playing, boolean seekable) {
        return resumed && visible && playing && seekable;
    }

    static boolean seekable(boolean live, long duration) {
        return !live && duration > 0;
    }

    static long step(long from, int direction, long duration) {
        return Math.max(0L, Math.min(duration, from + direction * 5000L));
    }

    static float radius(int width, int height) {
        return Math.min(width, height) * .375f;
    }

    static float thumbX(int width, float radius, float ratio) {
        return radius + (width - 2 * radius) * Math.max(0f, Math.min(1f, ratio));
    }
}

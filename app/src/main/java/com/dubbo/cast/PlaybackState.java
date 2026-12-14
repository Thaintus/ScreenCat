package com.dubbo.cast;

/** UPnP AVTransport 的稳定状态名，避免字符串字面量散落到各层。 */
final class PlaybackState {

    static final String NO_MEDIA_PRESENT = "NO_MEDIA_PRESENT";
    static final String STOPPED = "STOPPED";
    static final String TRANSITIONING = "TRANSITIONING";
    static final String PLAYING = "PLAYING";
    static final String PAUSED_PLAYBACK = "PAUSED_PLAYBACK";

    private PlaybackState() {
    }

    static boolean isPlaying(String state) {
        return PLAYING.equals(state);
    }
}

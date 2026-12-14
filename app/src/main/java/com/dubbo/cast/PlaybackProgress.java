package com.dubbo.cast;

/** Main-thread samples only. Unknown clocks and discontinuities are not stalls. */
final class PlaybackProgress {
    private long previous, movingSince, advanced, lastTick, stillSince;
    private int stillSamples;
    private boolean hasClock;

    void reset() {
        previous = movingSince = advanced = lastTick = stillSince = 0;
        stillSamples = 0;
        hasClock = false;
    }

    void sample(long now, long position) {
        if (position <= 0 || position < previous || now - lastTick > 2500) reset();
        if (previous > 0 && position > previous) {
            hasClock = true;
            stillSamples = 0;
            if (movingSince == 0) movingSince = lastTick;
            advanced += position - previous;
        } else if (hasClock && position == previous) {
            if (stillSamples++ == 0) stillSince = lastTick;
            // A clock may update in chunks. Don't count a prolonged gap as progress.
            if (now - stillSince >= 3000) movingSince = advanced = 0;
        }
        previous = position;
        lastTick = now;
    }

    boolean healthy() {
        return stillSamples == 0 && movingSince > 0 && lastTick - movingSince >= 20000 && advanced >= 10000;
    }

    boolean stalled() {
        return stillSamples >= 12 && lastTick - stillSince >= 20000;
    }
}

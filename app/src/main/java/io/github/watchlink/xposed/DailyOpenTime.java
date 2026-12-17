package io.github.watchlink.xposed;

import io.github.watchlink.alarm.probe.TargetProfile;
import io.github.watchlink.validation.DailyAlarmWire;
import io.github.watchlink.validation.PhoneRingWire;

/** A new check of a still-ringing Clock instance never changes its original start or expiry. */
record DailyOpenTime(long at, long start, long verifiedAt, long verifiedElapsed) {
    static final long CLOCK_WINDOW = 30_000L;
    static final String VERIFIED_AT = "verifiedAt";
    static final String VERIFIED_ELAPSED = "verifiedElapsed";

    // Legacy senders, countdowns and calendar events have only the original 15-second window.
    DailyOpenTime(long at, long start) { this(at, start, at, start); }

    static boolean clockFresh(long at, long start, long wall, long elapsed) {
        return DailyAlarmWire.inWindow(at, start, CLOCK_WINDOW, wall, elapsed);
    }

    boolean fresh(TargetProfile source, int reminder, long wall, long elapsed) {
        if (verifiedAt != at || verifiedElapsed != start) {
            if (source != TargetProfile.CLOCK || reminder < ClockDailyAlarms.MIN_NOTICE
                    || reminder > ClockDailyAlarms.MAX_NOTICE || verifiedAt < at || verifiedElapsed < start)
                return false;
        }
        return clockFresh(at, start, wall, elapsed)
                && PhoneRingWire.fresh(verifiedAt, verifiedElapsed, wall, elapsed);
    }
}

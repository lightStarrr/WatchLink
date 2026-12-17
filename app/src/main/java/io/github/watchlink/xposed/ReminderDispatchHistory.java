package io.github.watchlink.xposed;

import android.content.SharedPreferences;
import io.github.watchlink.validation.DailyAlarmWire;

/** Accessed on the single Health delivery worker. Only random run tokens and elapsed times are stored. */
final class ReminderDispatchHistory {
    private static final int MAX_RECENT = 128;
    enum Claim { RESERVED, DUPLICATE, UNAVAILABLE }

    static Claim claim(SharedPreferences prefs, String run, long elapsed) {
        var editor = prefs.edit();
        int recent = 0;
        for (var entry : prefs.getAll().entrySet()) {
            if (entry.getValue() instanceof Long at && elapsed >= at && elapsed - at < DailyAlarmWire.MAX_WINDOW) {
                if (entry.getKey().equals(run)) return Claim.DUPLICATE;
                recent++;
            } else editor.remove(entry.getKey());
        }
        return recent < MAX_RECENT && editor.putLong(run, elapsed).commit() ? Claim.RESERVED : Claim.UNAVAILABLE;
    }

    /** Only after DailyAlarmObservation confirmed that neither dispatch path was entered. */
    static boolean release(SharedPreferences prefs, String run) {
        return prefs.edit().remove(run).commit();
    }

    private ReminderDispatchHistory() {}
}

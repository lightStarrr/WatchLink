package io.github.watchlink.xposed;

import io.github.watchlink.alarm.probe.DeviceToken;
import io.github.watchlink.alarm.probe.NativeUuid;
import io.github.watchlink.validation.PhoneRingWire;
import java.util.Calendar;

/** Worker-only. The caller independently verifies the exact running Service instance
 * and its fired state before and after reading the two stable provider snapshots. */
enum ClockRingBinding {
    VERIFIED, IMPORTED_ID, SHARED_ID, FIRST_COUNT, LEGACY_TIME, MIRRORED_STATE,
    INSTANCE_CHANGED, PARENT_MISMATCH, SCHEDULE_MISMATCH, TIME_MISMATCH, COUNT_MISMATCH, STATE_MISMATCH;

    boolean reminderOnly() {
        return switch (this) {
            case IMPORTED_ID, SHARED_ID, FIRST_COUNT, LEGACY_TIME, MIRRORED_STATE -> true;
            default -> false;
        };
    }

    static String parentToken(String uuid) throws Exception {
        String nativeToken = NativeUuid.digest(uuid);
        if (nativeToken != null) return nativeToken;
        // Imported IDs do not imply a native UUID. Match the exact value including null
        // independently of the native namespace, never emitting the ID or digest.
        if (uuid != null && uuid.length() > 512) return null;
        return "import:" + DeviceToken.of(uuid == null ? "clock-null" : "clock-import/" + uuid);
    }

    // Clock 17.9.2 uses Calendar.MONTH directly (zero based) for old alarmtime=0 rows.
    static long calendarTime(int year, int month, int day, int hour, int minute) {
        Calendar date = Calendar.getInstance();
        date.clear();
        date.setLenient(false);
        date.set(year, month, day, hour, minute);
        return date.getTimeInMillis();
    }

    static ClockRingBinding check(ClockNovemberOccurrence ring, ClockInventory read, long started) throws Exception {
        ClockInventory.Row parent = read.rows.get(ring.parent);
        if (ring.parent <= 0 || parent == null || parent.id != ring.parent || parent.token == null
                || !parent.token.equals(parentToken(ring.uuid))) return PARENT_MISMATCH;
        ClockInventory.Schedule row = read.schedules.get(ring.schedule);
        if (ring.schedule <= 0 || row == null || row.id != ring.schedule || row.parent != ring.parent)
            return SCHEDULE_MISMATCH;
        if (ring.snoozes < 0 || row.snoozeCount != ring.snoozes || row.snoozeMissing && ring.snoozes != 0)
            return COUNT_MISMATCH;
        if (ring.time < 0 || ring.time != row.time) return TIME_MISMATCH;
        if (row.state != 0 && row.state != 2) return STATE_MISMATCH; // In particular, never a snoozed row.

        boolean imported = parent.token.startsWith("import:");
        boolean shared = read.rows.values().stream().anyMatch(other ->
                other.id != ring.parent && parent.token.equals(other.token));
        if (!imported && !shared && ring.actionableRow(row)) return VERIFIED;

        // A compatibility alert needs additional temporal evidence and cannot control
        // the phone, even if the provider later changes to the normal representation.
        long scheduled = ring.time == 0 ? row.calendarTime : ring.time;
        if (scheduled <= 0 || started < scheduled || started - scheduled >= 60_000L) return TIME_MISMATCH;
        if (ring.time == 0) return LEGACY_TIME;
        if (row.snoozeMissing) return FIRST_COUNT;
        if (row.state == 2) return MIRRORED_STATE;
        return imported ? IMPORTED_ID : SHARED_ID;
    }

    static String key(ClockNovemberOccurrence ring, ClockInventory read) throws Exception {
        long time = ring.time == 0 ? read.schedules.get(ring.schedule).calendarTime : ring.time;
        // Reuse the normal ledger key if a later native start sees a repaired count/state.
        if (NativeUuid.normalize(ring.uuid) != null)
            return PhoneRingWire.occurrence(ring.uuid, ring.parent, ring.schedule, time, ring.snoozes);
        return DeviceToken.of("clock-import-ring/v1/" + read.rows.get(ring.parent).token + "/"
                + ring.parent + "/" + ring.schedule + "/" + time + "/" + ring.snoozes);
    }

    boolean confirms(PhoneRingWire.Event start, ClockNovemberOccurrence ring, ClockInventory read) throws Exception {
        return (this == VERIFIED || start.forwardOnly() && reminderOnly()) && start.key().equals(key(ring, read));
    }
}

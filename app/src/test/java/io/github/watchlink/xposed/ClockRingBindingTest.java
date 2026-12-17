package io.github.watchlink.xposed;

import io.github.watchlink.validation.PhoneRingWire;
import org.junit.Test;
import static io.github.watchlink.xposed.ClockRingBinding.*;
import static org.junit.Assert.*;

public class ClockRingBindingTest {
    private static final String UUID = "a".repeat(32);
    private static final long TIME = calendarTime(2026, 11, 14, 7, 30);

    private static ClockInventory snapshot(ClockNovemberOccurrence ring) throws Exception {
        ClockInventory read = new ClockInventory();
        var parent = new ClockInventory.Row();
        parent.id = ring.parent;
        parent.token = parentToken(ring.uuid);
        read.rows.put(parent.id, parent);
        var row = new ClockInventory.Schedule();
        row.id = ring.schedule;
        row.parent = ring.parent;
        row.time = ring.time;
        row.snoozeCount = ring.snoozes;
        read.schedules.put(row.id, row);
        return read;
    }

    private static PhoneRingWire.Event assertForward(ClockNovemberOccurrence ring,
            ClockInventory read, ClockRingBinding expected) throws Exception {
        var result = check(ring, read, TIME + 1_763);
        assertEquals(expected, result);
        assertTrue(result.reminderOnly());
        var event = PhoneRingWire.Event.reminderOnly(key(ring, read), TIME + 1_763, 500);
        assertTrue(result.confirms(event, ring, read));
        assertFalse(event.allowsAction("DISMISS"));
        assertFalse(event.allowsAction("SNOOZE"));
        assertEquals(0, event.wireSnoozeMinutes());
        assertEquals(TIME_MISMATCH, check(ring, read, TIME - 1));
        assertEquals(TIME_MISMATCH, check(ring, read, TIME + 60_000));
        return event;
    }

    @Test public void nullFirstCountMatchesZeroOnlyAndCannotGainControlAfterRepair() throws Exception {
        var ring = new ClockNovemberOccurrence(8, 4, TIME, 0, UUID);
        var read = snapshot(ring);
        var row = read.schedules.get(8L);
        assertEquals(VERIFIED, check(ring, read, TIME));
        var strict = PhoneRingWire.Event.ring(ring.key(), TIME, 500, 0, 5, true, true);
        assertTrue(strict.allowsAction("DISMISS"));
        assertTrue(strict.allowsAction("SNOOZE"));
        row.snoozeMissing = true;
        assertFalse(ring.actionableRow(row));
        assertFalse(check(ring, read, TIME).confirms(strict, ring, read));
        var forward = assertForward(ring, read, FIRST_COUNT);
        assertEquals(strict.key(), forward.key());
        assertEquals(COUNT_MISMATCH, check(new ClockNovemberOccurrence(8, 4, TIME, 1, UUID), read, TIME));
        row.snoozeMissing = false;
        assertTrue(check(ring, read, TIME).confirms(forward, ring, read));
        assertFalse(forward.allowsAction("DISMISS"));
        row.snoozeCount = -1;
        assertEquals(COUNT_MISMATCH, check(ring, read, TIME));
    }

    @Test public void importedIdsRequireExactMatchingParentAndDifferentOccurrencesStaySeparate() throws Exception {
        var keys = new java.util.HashSet<String>();
        for (String value : new String[]{null, "", "null", "backup-id", "Backup-ID"}) {
            var ring = new ClockNovemberOccurrence(8, 4, TIME, 0, value);
            var read = snapshot(ring);
            var event = assertForward(ring, read, IMPORTED_ID);
            assertTrue(keys.add(event.key()));
            var other = new ClockNovemberOccurrence(8, 4, TIME, 0, "different");
            assertEquals(PARENT_MISMATCH, check(other, read, TIME));
            assertNotEquals(event.key(), key(other, snapshot(other)));
        }
        var invalid = new ClockNovemberOccurrence(8, 4, TIME, 0, "x".repeat(513));
        assertEquals(PARENT_MISMATCH, check(invalid, snapshot(invalid), TIME));
    }

    @Test public void repeatedUuidNeverAuthorizesAnotherScheduleOrParent() throws Exception {
        var ring = new ClockNovemberOccurrence(8, 4, TIME, 0, UUID);
        var read = snapshot(ring);
        var other = new ClockNovemberOccurrence(9, 5, TIME, 0, UUID.toUpperCase());
        read.rows.putAll(snapshot(other).rows);
        read.schedules.putAll(snapshot(other).schedules);
        var one = assertForward(ring, read, SHARED_ID);
        var two = assertForward(other, read, SHARED_ID);
        assertNotEquals(one.key(), two.key());
        assertFalse(check(other, read, TIME).confirms(one, other, read));
        read.schedules.get(8L).parent = 5;
        assertEquals(SCHEDULE_MISMATCH, check(ring, read, TIME));
        read.rows.remove(4L);
        assertEquals(PARENT_MISMATCH, check(ring, read, TIME));
    }

    @Test public void zeroTimeNeedsThisExactCalendarMinuteAndNoSnoozeOrReplacement() throws Exception {
        var ring = new ClockNovemberOccurrence(8, 4, 0, 0, UUID);
        var read = snapshot(ring);
        var row = read.schedules.get(8L);
        assertEquals(TIME_MISMATCH, check(ring, read, TIME));
        row.calendarTime = TIME;
        var event = assertForward(ring, read, LEGACY_TIME);
        assertEquals(PhoneRingWire.occurrence(UUID, 4, 8, TIME, 0), event.key());
        row.calendarTime = calendarTime(2026, 11, 13, 7, 30);
        assertEquals(TIME_MISMATCH, check(ring, read, TIME));
        row.calendarTime = TIME;
        row.time = TIME;
        assertEquals(TIME_MISMATCH, check(ring, read, TIME));
        assertThrows(IllegalArgumentException.class, () -> calendarTime(2026, 1, 30, 7, 30));
    }

    @Test public void mirroredStateDoesNotPermitSnoozedMissingOrRetimedRows() throws Exception {
        var ring = new ClockNovemberOccurrence(8, 4, TIME, 0, UUID);
        var read = snapshot(ring);
        var row = read.schedules.get(8L);
        row.state = 2;
        var event = assertForward(ring, read, MIRRORED_STATE);
        for (int state : new int[]{-1, 1, 3, 4}) {
            row.state = state;
            assertEquals(STATE_MISMATCH, check(ring, read, TIME));
            assertFalse(check(ring, read, TIME).confirms(event, ring, read));
        }
        row.state = 0;
        row.time++;
        assertEquals(TIME_MISMATCH, check(ring, read, TIME));
        read.schedules.clear();
        assertEquals(SCHEDULE_MISMATCH, check(ring, read, TIME));
    }
}

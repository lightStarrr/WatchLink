package io.github.watchlink.xposed;

import io.github.watchlink.alarm.probe.TargetProfile;
import io.github.watchlink.validation.DailyAlarmWire;
import io.github.watchlink.validation.HuaweiReminderService;
import org.junit.Test;

import static io.github.watchlink.alarm.probe.TargetProfile.CLOCK;
import static io.github.watchlink.xposed.ReminderDispatchHistory.Claim.*;
import static org.junit.Assert.*;

public class DailyOpenTimeTest {
    private static final int ID = ClockDailyAlarms.MIN_NOTICE;
    private static final String KEY = HuaweiReminderService.dailyIdentifier("ring", ID, 1);

    @Test public void lateOpenRequiresAnAuthenticatedClockAlarmAndAFreshCheck() {
        var late = new DailyOpenTime(1000, 500, 17000, 16500);
        assertTrue(late.fresh(CLOCK, ID, 17001, 16501));
        assertFalse(late.fresh(TargetProfile.CALENDAR, ID, 17001, 16501));
        assertFalse(late.fresh(CLOCK, 0x30000001, 17001, 16501));
        assertFalse(late.fresh(CLOCK, ClockDailyAlarms.MAX_NOTICE + 1, 17001, 16501));
        assertFalse(late.fresh(CLOCK, ID, 31000, 16501));
        assertFalse(late.fresh(CLOCK, ID, 17001, 30500));
        var old = new DailyOpenTime(1000, 500);
        assertTrue(old.fresh(CLOCK, ID, 15999, 15499));
        assertFalse(old.fresh(CLOCK, ID, 16000, 15500));
        assertFalse(old.fresh(TargetProfile.CALENDAR, CalendarDailyAlarms.MIN_NOTICE, 16000, 15500));
        assertFalse(old.fresh(CLOCK, 0x30000001, 16000, 15500));
    }

    @Test public void rejectsPartialReversedFutureAndExpiredChecksOnEitherClock() {
        for (var times : new long[][]{{0, 1100}, {1500, -1}, {999, 1100}, {1500, 499},
                {17001, 1100}, {1500, 16501}, {2000, 16000}, {16500, 1500}}) {
            var time = new DailyOpenTime(1000, 500, times[0], times[1]);
            assertFalse(time.fresh(CLOCK, ID, 17000, 16500));
        }
    }

    @Test public void lateDispatchKeepsOriginalOwnerAndAcceptsPromptServiceReceiptAcrossDeadline() {
        var health = new DailyAlarmObservation();
        var late = new DailyOpenTime(1000, 500, 30900, 30400);
        assertEquals("READY", health.arm(CLOCK, "ring", ID, late, null, KEY, 30901, 30401, false));
        health.dispatched("ring", ID, "SENT");
        assertEquals(570000, health.owner().remaining(30500));
        assertEquals("SENT", health.deliveryStatus(CLOCK, "ring", ID, 1000, 500, KEY, 30902, 30402));
        assertNull(health.deliveryStatus(CLOCK, "ring", ID, 30900, 30400, KEY, 30902, 30402));
        assertNull(health.serviceReceived(ID, KEY + "-other", 31100, 30600));
        assertNotNull(health.serviceReceived(ID, KEY, 31100, 30600));
        assertEquals("DISMISS", health.serviceAction(ID, 2, 31110, 30610).kind());
        assertNull(health.serviceAction(ID, 2, 31111, 30611));
    }

    @Test public void newCheckCannotChangeIdentityReviveAnEndedRunOrExtendReceiptLifetime() {
        var health = new DailyAlarmObservation();
        assertEquals("READY", health.arm("ring", ID, 1000, 500, null, KEY, 1100, 600, false));
        assertTrue(health.releaseUndispatched("ring", ID));
        var late = new DailyOpenTime(1000, 500, 19000, 18500);
        var changed = new DailyOpenTime(1001, 501, 19000, 18500);
        assertNull(health.arm(CLOCK, "ring", ID, changed, null, KEY, 19001, 18501, false));
        assertEquals("READY", health.arm(CLOCK, "ring", ID, late, null, KEY, 19001, 18501, false));
        assertNull(health.serviceReceived(ID, KEY, 34000, 33500));

        var stopped = new DailyAlarmObservation();
        assertFalse(stopped.end(CLOCK, "ring", ID, 18000, 17500));
        assertNull(stopped.arm(CLOCK, "ring", ID, late, null, KEY, 19001, 18501, false));
    }

    @Test public void restartDoesNotReplayAnUncertainSendAndKnownUnsentCanRetry() {
        var prefs = new ClockSymbolResolverTest.MemoryPrefs();
        assertEquals(RESERVED, ReminderDispatchHistory.claim(prefs, "sent", 1000));
        assertEquals(RESERVED, ReminderDispatchHistory.claim(prefs, "failed", 1010));
        assertTrue(ReminderDispatchHistory.release(prefs, "failed"));
        assertEquals(RESERVED, ReminderDispatchHistory.claim(prefs, "failed", 19000));
        assertEquals(DUPLICATE, ReminderDispatchHistory.claim(prefs, "sent", 19001));
        assertEquals(RESERVED, ReminderDispatchHistory.claim(prefs, "new", 1000 + DailyAlarmWire.MAX_WINDOW));
        assertFalse(prefs.contains("sent"));
        assertTrue(prefs.contains("failed"));
    }

    @Test public void fullDispatchHistoryIsDistinctFromAGenuineDuplicate() {
        var prefs = new ClockSymbolResolverTest.MemoryPrefs();
        for (int i = 0; i < 128; i++) assertEquals(RESERVED, ReminderDispatchHistory.claim(prefs, "r" + i, 1000));
        assertEquals(UNAVAILABLE, ReminderDispatchHistory.claim(prefs, "new", 1001));
        assertEquals(DUPLICATE, ReminderDispatchHistory.claim(prefs, "r0", 1001));
    }
}

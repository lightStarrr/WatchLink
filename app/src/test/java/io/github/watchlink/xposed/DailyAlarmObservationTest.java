package io.github.watchlink.xposed;

import io.github.watchlink.alarm.probe.TargetProfile;
import io.github.watchlink.validation.HuaweiReminderService;
import org.junit.Test;
import static org.junit.Assert.*;

public class DailyAlarmObservationTest {
    private static final byte[] OPEN = {8, 9, 1, 4, 0, 0, 0, 7};
    private static final byte[] DISMISS = {8, 10, 1, 4, 0, 0, 0, 7, 2, 1, 2};
    private static final byte[] SNOOZE = {8, 10, 1, 4, 0, 0, 0, 7, 2, 1, 1};
    private final DailyAlarmObservation windows = new DailyAlarmObservation();

    private static String id(String run, int reminder) {
        return HuaweiReminderService.dailyIdentifier(run, reminder, 1);
    }

    private void armSdk() {
        assertEquals("READY", windows.arm("first", 7, 1000, 500, "watch", id("first", 7), 1002, 502, true));
    }

    @Test public void sdkActionThenMatchingServiceIntentUpgradesToDualConfirmedWithoutDuplicatingAction() {
        for (boolean snooze : new boolean[]{false, true}) {
            DailyAlarmObservation session = new DailyAlarmObservation();
            assertEquals("READY", session.arm("first", 7, 1000, 500, "watch", id("first", 7), 1000, 500, true));
            assertNull(session.observe(true, "watch", DISMISS, 1001, 501));
            assertNotNull(session.serviceReceived(7, id("first", 7), 1001, 501));
            assertNull(session.observe(false, "other", OPEN, 1001, 501));
            assertEquals("OUTBOUND", session.observe(false, "watch", OPEN, 1004, 504).kind());
            assertNull(session.observe(true, "other", DISMISS, 1005, 505));

            DailyAlarmObservation.Evidence primary = session.observe(true, "watch", snooze ? SNOOZE : DISMISS, 1006, 506);
            assertEquals(snooze ? "SNOOZE" : "DISMISS", primary.kind());
            assertEquals("SDK_ONLY", primary.actionSource());

            // Subsequent ExternalPhoneService alarm_clock_msg_from_device confirms dual agreement without re-emitting action.
            DailyAlarmObservation.Evidence confirm = session.serviceAction(7, snooze ? 1 : 2, 1008, 508);
            assertNotNull(confirm);
            assertEquals("ACTION_DUAL_CONFIRMED", confirm.kind());
            assertEquals("SDK_AND_INTENT", confirm.actionSource());

            // Duplicate or opposite replies are ignored.
            assertNull(session.serviceAction(7, snooze ? 1 : 2, 1009, 509));
            assertNull(session.serviceAction(7, snooze ? 2 : 1, 1010, 510));
            assertNull(session.observe(true, "watch", SNOOZE, 1011, 511));
        }
    }

    @Test public void unofferedSnoozeDoesNotConsumeDismissOnEitherReplyPath() {
        String identifier = HuaweiReminderService.dailyIdentifier("first", 7, 0);
        assertEquals("READY", windows.arm("first", 7, 1000, 500, "watch", identifier, 1000, 500, true));
        assertNotNull(windows.serviceReceived(7, identifier, 1001, 501));
        assertNotNull(windows.observe(false, "watch", OPEN, 1002, 502));
        assertNull(windows.observe(true, "watch", SNOOZE, 1003, 503));
        assertNull(windows.serviceAction(7, 1, 1004, 504));
        assertEquals("DISMISS", windows.observe(true, "watch", DISMISS, 1005, 505).kind());
    }

    @Test public void degradedSdkModeDeliversActionFromExternalPhoneServiceIntentDirectly() {
        DailyAlarmObservation session = new DailyAlarmObservation();
        assertEquals("READY", session.arm("degraded", 7, 1000, 500, null, id("degraded", 7), 1001, 501, false));
        assertNull(session.serviceAction(7, 2, 1002, 502)); // Not dispatched yet.
        assertEquals("SERVICE_RECEIVED", session.serviceReceived(7, id("degraded", 7), 1003, 503).kind());

        DailyAlarmObservation.Evidence action = session.serviceAction(7, 2, 1005, 505);
        assertNotNull(action);
        assertEquals("DISMISS", action.kind());
        assertEquals("INTENT_ONLY", action.actionSource());
        assertNull(session.serviceAction(7, 1, 1006, 506));
    }

    @Test public void directSdkFallbackEnablesOutboundAndReplyWithoutStartServiceReceipt() {
        armSdk();
        windows.markDirectDispatched("first", 7);
        assertEquals("OUTBOUND", windows.observe(false, "watch", OPEN, 1005, 505).kind());
        DailyAlarmObservation.Evidence reply = windows.observe(true, "watch", SNOOZE, 1008, 508);
        assertNotNull(reply);
        assertEquals("SNOOZE", reply.kind());
        assertEquals("SDK_ONLY", reply.actionSource());
    }

    @Test public void phoneEndBeforeSdkCloseKeepsOnlyCloseObservation() {
        armSdk();
        assertNotNull(windows.serviceReceived(7, id("first", 7), 1001, 501));
        assertEquals("OUTBOUND", windows.observe(false, "watch", OPEN, 1002, 502).kind());
        assertTrue(windows.end("first", 7, 1050, 550));
        assertNull(windows.observe(true, "watch", DISMISS, 1052, 552));
        assertNull(windows.serviceAction(7, 2, 1052, 552));
        assertEquals("CLOSE_OUTBOUND", windows.observe(false, "watch", SNOOZE, 1053, 553).kind());
        assertFalse(windows.end("first", 7, 1054, 554));
        assertNull(windows.observe(false, "watch", SNOOZE, 1054, 554));
        assertFalse(windows.active(6050, 5550));
    }

    @Test public void refusesOverlapReplayAndAbortReleasesSlot() {
        armSdk();
        assertEquals("BUSY", windows.arm("overlap", 8, 1005, 505, "watch", id("overlap", 8), 1005, 505, true));
        windows.abort("first", 7);
        assertFalse(windows.active(1006, 506));
        assertEquals("READY", windows.arm("next", 9, 1007, 507, "watch", id("next", 9), 1007, 507, true));
    }

    @Test public void staleOrMissingWatchFailsClosedWhenSdkAvailable() {
        assertEquals("UNAVAILABLE", windows.arm("stale", 7, 1000, 500, "watch", id("stale", 7), 16000, 505, true));
        assertEquals("UNAVAILABLE", windows.arm("no-watch", 8, 990, 490, null, id("no-watch", 8), 1000, 500, true));
    }

    @Test public void calendarSourceRoutesRepliesBackToCalendarAndIsolatesCrossSourceEnd() {
        DailyAlarmObservation session = new DailyAlarmObservation();
        assertEquals("READY", session.arm(TargetProfile.CALENDAR, "cal-run", 7, 1000, 500,
                "watch", id("cal-run", 7), 1001, 501, true));
        DailyAlarmObservation.Evidence recv = session.serviceReceived(7, id("cal-run", 7), 1002, 502);
        assertNotNull(recv);
        assertEquals(TargetProfile.CALENDAR, recv.source());
        assertEquals("OUTBOUND", session.observe(false, "watch", OPEN, 1003, 503).kind());

        // A stray Clock END cannot terminate an active Calendar session.
        assertFalse(session.end(TargetProfile.CLOCK, "cal-run", 7, 1004, 504));

        DailyAlarmObservation.Evidence reply = session.observe(true, "watch", DISMISS, 1005, 505);
        assertNotNull(reply);
        assertEquals(TargetProfile.CALENDAR, reply.source());
        assertEquals("DISMISS", reply.kind());

        assertTrue(session.end(TargetProfile.CALENDAR, "cal-run", 7, 1006, 506));
        assertNull(session.serviceAction(7, 1, 1007, 507));
    }

    @Test public void failedBeforeDispatchCanRetryOnlyTheExactFreshOccurrence() {
        armSdk();
        assertTrue(windows.releaseUndispatched("first", 7));
        assertNull(windows.arm("first", 7, 1001, 501, "watch", id("first", 7), 1005, 505, true));
        assertNull(windows.arm(TargetProfile.CALENDAR, "first", 7, 1000, 500,
                "watch", id("first", 7), 1005, 505, true));
        assertNull(windows.arm("first", 8, 1000, 500, "watch", id("first", 8), 1005, 505, true));
        assertEquals("READY", windows.arm("first", 7, 1000, 500, "watch", id("first", 7), 13000, 12500, true));
        assertTrue(windows.releaseUndispatched("first", 7));
        assertEquals("UNAVAILABLE", windows.arm("first", 7, 1000, 500, "watch", id("first", 7), 16000, 15500, true));
    }

    @Test public void endCancelsRetryEvenIfOpenHasNotBeenDelivered() {
        armSdk();
        assertTrue(windows.releaseUndispatched("first", 7));
        windows.end(TargetProfile.CLOCK, "first", 7, 1005, 505);
        assertNull(windows.arm("first", 7, 1000, 500, "watch", id("first", 7), 1006, 506, true));
        windows.end(TargetProfile.CLOCK, "late", 8, 1007, 507);
        assertNull(windows.arm("late", 8, 1006, 506, "watch", id("late", 8), 1008, 508, true));
    }

    @Test public void uncertainDirectSendCannotBeReleasedForAnotherAlert() {
        armSdk();
        windows.markDirectDispatched("first", 7);
        assertFalse(windows.releaseUndispatched("first", 7));
        windows.dispatched("first", 7, "DISPATCH_UNCONFIRMED");
        assertEquals("DISPATCH_UNCONFIRMED", windows.deliveryStatus(TargetProfile.CLOCK, "first", 7,
                1000, 500, id("first", 7), 1005, 505));
        assertNull(windows.arm("first", 7, 1000, 500, "watch", id("first", 7), 1005, 505, true));
        assertEquals("OUTBOUND", windows.observe(false, "watch", OPEN, 1006, 506).kind());
        assertEquals("OUTBOUND", windows.deliveryStatus(TargetProfile.CLOCK, "first", 7,
                1000, 500, id("first", 7), 1007, 507));
    }

    @Test public void clockCanRetryItsOriginalOpenAfterCalendarReleasesSlot() {
        assertEquals("READY", windows.arm(TargetProfile.CALENDAR, "cal", 7, 1000, 500,
                "watch", id("cal", 7), 1000, 500, true));
        assertEquals("BUSY", windows.arm("alarm", 8, 1000, 500, "watch", id("alarm", 8), 1001, 501, true));
        windows.end(TargetProfile.CALENDAR, "cal", 7, 1100, 600);
        assertEquals("READY", windows.arm("alarm", 8, 1000, 500, "watch", id("alarm", 8), 1101, 601, true));
        assertNull(windows.arm("alarm", 8, 1000, 500, "watch", id("alarm", 8), 1102, 602, true));
    }

    @Test public void delayedClockCaptureCanRetryAfterNewerCalendarOrTimerReleasesSlot() {
        for (TargetProfile source : new TargetProfile[]{TargetProfile.CALENDAR, TargetProfile.CLOCK}) {
            var session = new DailyAlarmObservation();
            int otherId = source == TargetProfile.CLOCK ? 0x30000007 : 7;
            assertEquals("READY", session.arm(source, "other", otherId, 1100, 600, "watch",
                    id("other", otherId), 1200, 700, true));
            assertEquals("BUSY", session.arm("alarm", 8, 1000, 500, "watch", id("alarm", 8), 1300, 800, true));
            assertTrue(session.end(source, "other", otherId, 1500, 1000));
            assertEquals("READY", session.arm("alarm", 8, 1000, 500, "watch", id("alarm", 8), 3300, 2800, true));
            assertTrue(session.end("alarm", 8, 3400, 2900));
            assertEquals("UNAVAILABLE", session.arm("older", 9, 999, 499, "watch", id("older", 9), 3500, 3000, true));
        }
    }

    @Test public void busyDoesNotRenewFreshnessOrBypassAnEarlyEnd() {
        assertEquals("READY", windows.arm(TargetProfile.CALENDAR, "calendar", 7, 1100, 600,
                "watch", id("calendar", 7), 1200, 700, true));
        assertEquals("BUSY", windows.arm("clock", 8, 1000, 500, "watch", id("clock", 8), 1300, 800, true));
        assertFalse(windows.end(TargetProfile.CLOCK, "clock", 8, 1400, 900));
        assertTrue(windows.end(TargetProfile.CALENDAR, "calendar", 7, 1500, 1000));
        assertNull(windows.arm("clock", 8, 1000, 500, "watch", id("clock", 8), 3300, 2800, true));
        assertEquals("UNAVAILABLE", windows.arm("late", 9, 1000, 500, "watch", id("late", 9), 16000, 15500, true));
    }

    @Test public void delayedDispatchUsesOriginalDeadlineAndCannotLoseItsCloseOnReplacement() throws Exception {
        assertEquals("READY", windows.arm("first", 7, 1000, 1000, "watchA", id("first", 7), 9000, 9000, true));
        windows.markDirectDispatched("first", 7);
        var first = windows.owner();
        assertEquals(592000, first.remaining(9000));
        assertNull(windows.takeExpired(600999, 600999));
        assertFalse(windows.active(601001, 601001));
        assertEquals(0, first.remaining(601001));
        assertEquals("BUSY", windows.arm("next", 8, 601002, 601002, "watchB", id("next", 8), 601002, 601002, true));
        assertSame(first, windows.takeExpired(601002, 601002));
        assertEquals("watchA", first.device());
        assertTrue(first.matchesRoute(io.github.watchlink.alarm.probe.DeviceToken.of("watchA")));
        assertFalse(first.matchesRoute(io.github.watchlink.alarm.probe.DeviceToken.of("watchB")));
        assertFalse(first.matchesRoute(null));
        assertFalse(first.toString().contains("watchA"));
        assertTrue(first.matches(TargetProfile.CLOCK, "first", 7));
        assertNull(windows.takeExpired(601002, 601002));
        assertEquals("READY", windows.arm("next", 8, 601002, 601002, "watchB", id("next", 8), 601002, 601002, true));
        assertFalse(windows.end(TargetProfile.CLOCK, "first", 7, 602000, 602000));
        assertFalse(windows.claimExpiredClose(TargetProfile.CLOCK, "first", 7, 609000));
        assertEquals("watchB", windows.owner().device());
        assertTrue(windows.end("next", 8, 609001, 609001));
    }

    @Test public void clockCorrectionDrainsOldOwnerBeforeAnotherOpen() {
        armSdk();
        var first = windows.owner();
        assertSame(first, windows.takeExpired(900, 510));
        assertFalse(windows.end("first", 7, 901, 511));
        assertEquals("READY", windows.arm("next", 8, 902, 512, "watch", id("next", 8), 902, 512, true));
    }

    @Test public void wallClockJumpRejectsWatchActionsButOwnerEndStillClosesExactlyOnce() {
        for (long wall : new long[]{995, 602000}) {
            DailyAlarmObservation session = new DailyAlarmObservation();
            assertEquals("READY", session.arm("first", 7, 1000, 500, "watch", id("first", 7), 1000, 500, true));
            session.markDirectDispatched("first", 7);
            assertFalse(session.active(wall, 502));
            assertNull(session.serviceAction(7, 2, wall, 502));
            assertFalse(session.end(TargetProfile.CALENDAR, "first", 7, wall, 502));
            assertTrue(session.end(TargetProfile.CLOCK, "first", 7, wall, 503));
            assertFalse(session.end(TargetProfile.CLOCK, "first", 7, wall, 504));
        }
    }

    @Test public void safetyCloseSurvivesExpiryAndCanBeClaimedOnlyOnceByItsOwner() {
        armSdk();
        assertFalse(windows.claimExpiredClose(TargetProfile.CLOCK, "first", 7, 600499));
        assertFalse(windows.active(601000, 600500));
        assertFalse(windows.claimExpiredClose(TargetProfile.CALENDAR, "first", 7, 600500));
        assertFalse(windows.claimExpiredClose(TargetProfile.CLOCK, "other", 7, 600500));
        assertFalse(windows.claimExpiredClose(TargetProfile.CLOCK, "first", 8, 600500));
        assertTrue(windows.claimExpiredClose(TargetProfile.CLOCK, "first", 7, 600500));
        assertFalse(windows.claimExpiredClose(TargetProfile.CLOCK, "first", 7, 600501));
    }

    @Test public void oldTimeoutCannotCloseReplacementOrNormallyEndedSession() {
        armSdk();
        windows.end("first", 7, 1005, 505);
        assertFalse(windows.claimExpiredClose(TargetProfile.CLOCK, "first", 7, 600500));
        assertEquals("READY", windows.arm("new", 8, 1010, 510, "watch", id("new", 8), 1010, 510, true));
        assertFalse(windows.claimExpiredClose(TargetProfile.CLOCK, "first", 7, 600600));
        assertTrue(windows.claimExpiredClose(TargetProfile.CLOCK, "new", 8, 600600));
    }

    @Test public void delayedSafetyCloseDoesNotRepeatObservedClose() {
        armSdk();
        windows.markDirectDispatched("first", 7);
        windows.observe(false, "watch", OPEN, 1002, 502);
        assertEquals("CLOSE_OUTBOUND", windows.observe(false, "watch", SNOOZE, 1003, 503).kind());
        assertFalse(windows.active(601000, 600500));
        assertFalse(windows.claimExpiredClose(TargetProfile.CLOCK, "first", 7, 600500));
    }
}

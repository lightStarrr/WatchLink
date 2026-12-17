package io.github.watchlink.xposed;

import io.github.watchlink.alarm.probe.TargetProfile;
import io.github.watchlink.validation.HuaweiReminderService;
import org.junit.Test;
import static io.github.watchlink.xposed.AlarmDeliveryRetry.Step.*;
import static org.junit.Assert.*;

public class AlarmDeliveryRetryTest {
    @Test public void retriesStopThirtySecondsAfterTheOriginalRing() {
        AlarmDeliveryRetry retry = new AlarmDeliveryRetry(1000, 500);
        int sends = 0;
        for (long offset = 0; offset < 30000; offset += 1000) {
            if (retry.poll(1000 + offset, 500 + offset, false) == SEND) sends++;
        }
        assertEquals(15, sends);
        assertEquals(EXPIRED, retry.poll(31000, 30500, true));
        assertEquals(EXPIRED, retry.poll(32000, 31500, false));
    }

    @Test public void healthReadyBurstIsThrottledAndConfirmedDeliveryStopsRetries() {
        AlarmDeliveryRetry retry = new AlarmDeliveryRetry(1000, 500);
        assertEquals(SEND, retry.poll(1000, 500, false));
        assertEquals(WAIT, retry.poll(1001, 501, false));
        assertEquals(SEND, retry.poll(1100, 600, true));
        assertEquals(WAIT, retry.poll(1101, 601, true));
        assertEquals(1899, retry.nextDelay(1101, 601));
        assertEquals(SEND, retry.poll(3000, 2500, false));
        retry.confirmed();
        assertEquals(COMPLETE, retry.poll(5000, 4500, true));
    }

    @Test public void coldStartReadyAtThirteenAndAHalfSecondsCannotPostponeNextSlot() {
        AlarmDeliveryRetry retry = new AlarmDeliveryRetry(1000, 500);
        for (int age = 500; age <= 12500; age += 2000)
            assertEquals(SEND, retry.poll(1000 + age, 500 + age, false));
        assertEquals(SEND, retry.poll(14500, 14000, true));
        // A slow provider read and a duplicate READY still leave the 14.5s attempt in place.
        assertEquals(750, retry.nextDelay(14750, 14250));
        assertEquals(WAIT, retry.poll(15499, 14999, true));
        assertEquals(1, retry.nextDelay(15499, 14999));
        assertEquals(SEND, retry.poll(15500, 15000, false));
    }

    @Test public void lastMomentReadyGetsOneChanceWithoutExtendingEitherDeadline() {
        AlarmDeliveryRetry retry = new AlarmDeliveryRetry(1000, 500);
        assertEquals(SEND, retry.poll(30000, 29500, false));
        assertEquals(SEND, retry.poll(30999, 30499, true));
        assertEquals(1, retry.nextDelay(30999, 30499));
        assertEquals(0, retry.nextDelay(31000, 30499));
        assertEquals(EXPIRED, retry.poll(31000, 30500, true));
    }

    @Test public void timeoutPreservesLastExplicitFailureAndDistinguishesMissingReply() {
        var retry = new AlarmDeliveryRetry(1000, 500);
        assertEquals("FAILED", retry.timeoutResult());
        retry.sent(1001, 501);
        assertEquals("HEALTH_UNANSWERED", retry.timeoutResult());
        for (String kind : new String[]{"BUSY", "FAILED", "BACKGROUND_RESTRICTED", "WATCH_UNAVAILABLE"}) {
            retry.failed(kind);
            retry.sent(2000, 1500);
            assertFalse(retry.queryOnly());
            assertEquals(kind, retry.timeoutResult());
        }
        assertEquals(5, retry.attempts());
        retry.accepted();
        retry.failed("BUSY");
        assertTrue(retry.queryOnly());
        assertEquals("DELIVERY_UNCONFIRMED", retry.timeoutResult());
    }

    @Test public void lateOpenWaitsForItsReplyWithoutReopeningOrClosingTooEarly() {
        var retry = new AlarmDeliveryRetry(1000, 500);
        assertEquals(SEND, retry.poll(30900, 30400, true));
        retry.sent(30900, 30400);
        assertEquals(WAIT, retry.poll(31000, 30500, true));
        assertEquals(1900, retry.nextDelay(31000, 30500));
        assertEquals(EXPIRED, retry.poll(32900, 32400, true));
        assertEquals(EXPIRED, retry.poll(30901, 32400, false));
        assertEquals(EXPIRED, retry.poll(999, 30500, true));
    }

    @Test public void neitherClockCanMoveOutsideOriginalFreshnessWindow() {
        assertEquals(EXPIRED, new AlarmDeliveryRetry(1000, 500).poll(999, 500, false));
        assertEquals(EXPIRED, new AlarmDeliveryRetry(1000, 500).poll(1000, 499, false));
        assertEquals(EXPIRED, new AlarmDeliveryRetry(1000, 500).poll(31000, 501, true));
        assertEquals(EXPIRED, new AlarmDeliveryRetry(1000, 500).poll(1001, 30500, true));
    }

    @Test public void acceptedServiceIsQueriedWithoutRedispatchAndStillHasDeliveryDeadline() {
        AlarmDeliveryRetry retry = new AlarmDeliveryRetry(1000, 500);
        DailyAlarmObservation health = new DailyAlarmObservation();
        String identifier = HuaweiReminderService.dailyIdentifier("ring", 7, 1);
        assertEquals(SEND, retry.poll(1000, 500, false));
        assertEquals("READY", health.arm("ring", 7, 1000, 500, "watch", identifier, 1000, 500, true));
        health.dispatched("ring", 7, "SENT");
        retry.accepted();
        assertTrue(retry.queryOnly());
        assertEquals(WAIT, retry.poll(1001, 501, true));
        assertFalse(health.releaseUndispatched("ring", 7));
        assertEquals("SENT", health.deliveryStatus(TargetProfile.CLOCK, "ring", 7,
                1000, 500, identifier, 3000, 2500));
        assertNull(health.arm("ring", 7, 1000, 500, "watch", identifier, 3000, 2500, true));
        assertEquals(SEND, retry.poll(3000, 2500, false));
        health.serviceReceived(7, identifier, 3001, 2501);
        assertEquals("SERVICE_RECEIVED", health.deliveryStatus(TargetProfile.CLOCK, "ring", 7,
                1000, 500, identifier, 5000, 4500));
        assertEquals(EXPIRED, retry.poll(31000, 30500, false));
    }
}

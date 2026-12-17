package io.github.watchlink.xposed;

import java.util.ArrayList;
import org.junit.Test;
import static org.junit.Assert.*;

public class ClockRingInboxTest {
    @Test public void coldStartIsReplayedWithOriginalIdentityAndTime() {
        var inbox = new ClockRingInbox<Object, Object>();
        Object service = new Object(), instance = new Object();
        var ring = inbox.begin(service, instance, 1000, 500);
        inbox.complete(ring);
        var seen = new ArrayList<ClockRingInbox.Entry<Object, Object>>();
        inbox.attach(seen::add, 6000, 5500);
        assertEquals(1, seen.size());
        assertSame(ring, seen.get(0));
        assertSame(instance, seen.get(0).instance());
        assertEquals(1000, seen.get(0).at());
        assertEquals(500, seen.get(0).elapsed());
    }

    @Test public void attachDuringNativeStartWaitsForSuccessfulReturn() {
        var inbox = new ClockRingInbox<Object, Object>();
        var ring = inbox.begin(new Object(), new Object(), 1000, 500);
        var seen = new ArrayList<ClockRingInbox.Entry<Object, Object>>();
        inbox.attach(seen::add, 1001, 501);
        assertTrue(seen.isEmpty());
        inbox.complete(ring);
        assertEquals(1, seen.size());
    }

    @Test public void stopOrDestroyBeforeAttachCannotReplayOrResurrectInFlightStart() {
        var inbox = new ClockRingInbox<Object, Object>();
        Object service = new Object();
        var ring = inbox.begin(service, new Object(), 1000, 500);
        inbox.invalidate(service);
        inbox.complete(ring);
        var seen = new ArrayList<ClockRingInbox.Entry<Object, Object>>();
        inbox.attach(seen::add, 1001, 501);
        assertTrue(seen.isEmpty());
        assertFalse(inbox.isCurrent(ring));
    }

    @Test public void latestStartWinsAndOtherServiceDestroyDoesNotCancelIt() {
        var inbox = new ClockRingInbox<Object, Object>();
        Object oldService = new Object(), newService = new Object();
        var old = inbox.begin(oldService, new Object(), 1000, 500);
        var latest = inbox.begin(newService, new Object(), 1001, 501);
        inbox.complete(latest);
        inbox.complete(old);
        inbox.invalidate(oldService);
        var seen = new ArrayList<ClockRingInbox.Entry<Object, Object>>();
        inbox.attach(seen::add, 1002, 502);
        assertEquals(1, seen.size());
        assertSame(latest, seen.get(0));
        assertFalse(inbox.isCurrent(old));
    }

    @Test public void expiredCaptureIsNotGivenANewRecoveryWindow() {
        var inbox = new ClockRingInbox<Object, Object>();
        var ring = inbox.begin(new Object(), new Object(), 1000, 500);
        inbox.complete(ring);
        var seen = new ArrayList<ClockRingInbox.Entry<Object, Object>>();
        assertTrue(inbox.busy(30999, 30499));
        assertFalse(inbox.busy(31000, 30500));
        inbox.attach(seen::add, 31000, 30500);
        assertTrue(seen.isEmpty());
        assertFalse(inbox.isCurrent(ring));
    }

    @Test public void failedNativeStartAndClosedBridgeNeverEmit() {
        var inbox = new ClockRingInbox<Object, Object>();
        var seen = new ArrayList<ClockRingInbox.Entry<Object, Object>>();
        inbox.attach(seen::add, 1000, 500);
        var failed = inbox.begin(new Object(), new Object(), 1000, 500);
        inbox.cancel(failed);
        inbox.complete(failed);
        var closing = inbox.begin(new Object(), new Object(), 1001, 501);
        inbox.close();
        inbox.complete(closing);
        assertTrue(seen.isEmpty());
        assertNull(inbox.begin(new Object(), new Object(), 1002, 502));
    }

    @Test public void unidentifiedNewStartCannotLeaveOldStartEligibleForReplay() {
        var inbox = new ClockRingInbox<Object, Object>();
        var old = inbox.begin(new Object(), new Object(), 1000, 500);
        inbox.complete(old);
        assertNull(inbox.begin(null, new Object(), 1001, 501));
        assertFalse(inbox.isCurrent(old));
        var seen = new ArrayList<ClockRingInbox.Entry<Object, Object>>();
        inbox.attach(seen::add, 1002, 502);
        assertTrue(seen.isEmpty());
    }
}

package io.github.watchlink.live;

import java.util.Set;
import org.junit.Test;
import static org.junit.Assert.*;

public class LiveWindowDeliveryTest {
    @Test public void quietHoldBetweenFailureAndRetryRequiresNewConfirmationButNeverBlocksClose() {
        var d = new LiveWindowDelivery();
        var p = card("ums:1", "配送中");
        d.offer(p, 0);
        d.complete(next(d, 0), false, 0);
        d.requireConfirmation(next(d, 1000).key());
        assertEquals(-1, d.nextDelay(5000));
        assertTrue(d.due(5000).isEmpty());
        d.confirm(p, 5500);
        assertEquals(LiveWindowPayload.OP_CREATE, next(d, 5500).payload().operation());
        d.requireConfirmation(p.stableKey());
        d.offer(p.withOperation(LiveWindowPayload.OP_CLOSE), 6000);
        assertEquals(LiveWindowPayload.OP_CLOSE, next(d, 6000).payload().operation());
    }

    private static LiveWindowPayload card(String key, String text) {
        return new LiveWindowPayload("UMS", key, "example.app", "配送", text, "配送", text, "DELIVERY", -1, 0);
    }
    private static LiveWindowDelivery.Attempt next(LiveWindowDelivery d, long now) {
        var attempts = d.due(now); assertEquals(1, attempts.size()); return attempts.get(0);
    }

    @Test public void failedUpdateUsesLatestSourceAndKeepsLastSubmittedState() {
        var d = new LiveWindowDelivery();
        d.offer(card("ums:1", "10分钟"), 0); d.complete(next(d, 0), true, 0);
        d.offer(card("ums:1", "9分钟"), 2500);
        var failed = next(d, 2500);
        assertEquals(LiveWindowPayload.OP_UPDATE, failed.payload().operation());
        d.complete(failed, false, 2500);
        d.confirm(card("ums:1", "8分钟"), 2600);
        var latest = next(d, 2600);
        assertEquals("8分钟", latest.payload().text());
        d.complete(failed, true, 2700); // late result must not mark the new revision as submitted
        assertTrue(d.pending("ums:1"));
        d.complete(latest, true, 2800); assertFalse(d.pending("ums:1"));
    }

    @Test public void failedCreateRemainsCreateAndRetriesAreBounded() {
        var d = new LiveWindowDelivery(); d.offer(card("ums:1", "当前"), 0);
        long now = 0;
        for (int i = 0; i < 4; i++) {
            var a = next(d, now); assertEquals(LiveWindowPayload.OP_CREATE, a.payload().operation());
            d.complete(a, false, now);
            if (i < 3) { assertEquals(1000L << i, d.nextDelay(now)); now += 1000L << i; }
        }
        assertEquals(-1, d.nextDelay(now)); assertTrue(d.due(now + 100_000).isEmpty());
        d.confirm(card("ums:1", "当前"), now + 100_000);
        assertEquals(1, d.due(now + 100_000).size());
    }

    @Test public void closeCancelsOldUpdateAndLateResultCannotResurrectIt() {
        var d = new LiveWindowDelivery(); d.offer(card("ums:1", "当前"), 0);
        var old = next(d, 0);
        d.offer(card("ums:1", "").withOperation(LiveWindowPayload.OP_CLOSE), 1);
        d.complete(old, true, 2);
        var close = next(d, 2); assertEquals(LiveWindowPayload.OP_CLOSE, close.payload().operation());
        d.complete(close, false, 2); assertTrue(d.due(1001).isEmpty());
        d.complete(next(d, 1002), true, 1002);
        d.complete(old, false, 1003); assertEquals(0, d.size());
    }

    @Test public void disconnectRequiresFreshConfirmationEvenAfterSuccessfulSubmission() {
        var d = new LiveWindowDelivery(); d.offer(card("ums:1", "旧状态"), 0);
        d.complete(next(d, 0), true, 0);
        d.connection(false, 100); d.connection(true, 200);
        assertEquals(-1, d.nextDelay(200)); assertTrue(d.due(200).isEmpty());
        d.confirm(card("ums:1", "最新状态"), 300);
        var a = next(d, 300); assertEquals("最新状态", a.payload().text());
        assertEquals(LiveWindowPayload.OP_CREATE, a.payload().operation());
    }

    @Test public void disconnectedCloseResumesButOpenDoesNot() {
        var d = new LiveWindowDelivery();
        d.offer(card("ums:open", "有效"), 0); d.offer(card("ums:closed", "结束"), 0);
        d.connection(false, 1);
        d.offer(card("ums:closed", "").withOperation(LiveWindowPayload.OP_CLOSE), 2);
        assertTrue(d.due(100).isEmpty());
        d.connection(true, 200);
        var a = next(d, 200); assertEquals("ums:closed", a.key());
        assertEquals(LiveWindowPayload.OP_CLOSE, a.payload().operation());
    }

    @Test public void completeSnapshotMissingTaskClosesItInsteadOfReplayingIt() {
        var tracker = new LiveWindowTracker(); var d = new LiveWindowDelivery();
        d.offer(tracker.onUpsert(card("ums:ended", "旧任务"), 0), 0);
        d.complete(next(d, 0), true, 0);
        d.connection(false, 1); d.connection(true, 2);
        for (var close : tracker.reconcilePrefix("ums:", Set.of(), true)) d.offer(close, 3);
        assertEquals(LiveWindowPayload.OP_CLOSE, next(d, 3).payload().operation());
    }

    @Test public void unchangedSourceRenewsLivenessWithoutBluetoothResubmission() {
        var tracker = new LiveWindowTracker(); var d = new LiveWindowDelivery();
        var p = card("ums:1", "等候" ); d.offer(tracker.onUpsert(p, 0), 0);
        d.complete(next(d, 0), true, 0);
        for (long now = 300_000; now <= 3_600_000; now += 300_000) {
            tracker.touch(p.stableKey(), now); d.confirm(p, now);
            assertNull(tracker.onUpsert(p, now)); assertTrue(d.due(now).isEmpty());
            assertTrue(tracker.expireStale(now, LiveWindowTracker.DEFAULT_ORPHAN_TIMEOUT_MS).isEmpty());
        }
    }

    @Test public void returningToSubmittedContentCancelsFailedUpdate() {
        var d = new LiveWindowDelivery(); var p = card("ums:1", "原状态");
        d.offer(p, 0); d.complete(next(d, 0), true, 0);
        d.offer(card("ums:1", "临时状态"), 2500); d.complete(next(d, 2500), false, 2500);
        d.confirm(p, 2600); assertEquals(-1, d.nextDelay(2600));
    }

    @Test public void reusedKeyInvalidatesPendingClose() {
        var d = new LiveWindowDelivery();
        d.offer(card("ums:1", "旧").withOperation(2), 0); var close = next(d, 0);
        d.confirm(card("ums:1", "新"), 1); d.complete(close, true, 2);
        var a = next(d, 2); assertEquals(0, a.payload().operation()); assertEquals("新", a.payload().text());
    }

    @Test public void boundedOfflineClosuresExpireWithoutEvictingFreshCleanup() {
        var d = new LiveWindowDelivery(); d.connection(false, 0);
        for (int i = 0; i < LiveWindowDelivery.MAX_ENTRIES; i++)
            assertTrue(d.offer(card("ums:" + i, "").withOperation(2), 0));
        assertFalse(d.offer(card("ums:overflow", "").withOperation(2), 1));
        d.prune(LiveWindowTracker.DEFAULT_ORPHAN_TIMEOUT_MS);
        assertEquals(0, d.size());
    }
}

package io.github.watchlink.live;

import java.util.List;
import java.util.Set;
import org.junit.Test;
import static org.junit.Assert.*;

public class LiveDeliverySourcesTest {
    @Test public void revokedUmsStageIsNotReplayedBySurvivingNotification() {
        var sources = new LiveDeliverySources();
        var notification = card("daemon:test", "one", "商家备餐中");
        var fluid = card("ums:test", "one", "骑手配送中");
        sources.upsert(notification, 1);
        var shown = only(sources.upsert(fluid, 2));
        var tracker = new LiveWindowTracker();
        tracker.onUpsert(shown, 2);
        sources.forgetRevoked(p -> p.source().equals("UMS"));
        var close = only(tracker.closeMatching(p -> p.source().equals("UMS")));
        assertEquals(LiveWindowPayload.OP_CLOSE, close.operation());
        assertEquals(shown.stableKey(), close.stableKey());
        assertFalse(sources.contains("ums:test"));
        assertTrue(sources.contains("daemon:test"));
        var fresh = only(sources.upsert(notification, 4));
        assertEquals("DAEMON", fresh.source());
        assertEquals(notification.title(), fresh.title());
        assertEquals(shown.stableKey(), fresh.stableKey());
        assertEquals(LiveWindowPayload.OP_CREATE, tracker.onUpsert(fresh, 4).operation());
    }

    private static final String APP = "com.sankuai.meituan";
    private static LiveWindowPayload card(String key, String pkg, String order, String status, String eta) {
        return new LiveWindowPayload(key.startsWith("ums:") ? "UMS" : "DAEMON", key, pkg,
                status, eta, status, eta, "DELIVERY", -1, 0)
                .withDeliveryIdentity(DeliveryIdentity.order(pkg, order), pkg);
    }
    private static LiveWindowPayload card(String key, String order, String status) {
        return card(key, APP, order, status, "5分钟");
    }
    private static LiveWindowPayload only(List<LiveWindowPayload> changes) {
        assertEquals(1, changes.size()); return changes.get(0);
    }
    @Test public void notificationAdvanceWinsImmediatelyAndOldFluidSnapshotCannotRegressIt() {
        var sources = new LiveDeliverySources(); var tracker = new LiveWindowTracker();
        var old = card("ums:1", "order", "商家正在备餐");
        var initial = only(sources.upsert(old, 0)); tracker.onUpsert(initial, 0);
        var current = only(sources.upsert(card("daemon:1", "order", "骑手正在送货"), 100));
        assertEquals(initial.stableKey(), current.stableKey());
        assertEquals(1, sources.groupCount());
        assertEquals(LiveWindowPayload.OP_UPDATE, tracker.onUpsert(current, 100).operation());
        for (int now : new int[]{200, 15_000, 30_000}) {
            var repeated = only(sources.upsert(old, now));
            assertEquals(current.contentFingerprint(), repeated.contentFingerprint());
            assertNull(tracker.onUpsert(repeated, now));
        }
    }
    @Test public void newOrderAndUnknownOrdersNeverSuppressOtherCardsInSameApp() {
        var sources = new LiveDeliverySources();
        var first = only(sources.upsert(card("ums:a", "a", "商家正在备餐"), 0));
        var second = only(sources.upsert(card("daemon:b", "b", "配送中"), 1));
        var third = only(sources.upsert(card("ums:c", "", "配送中"), 2));
        var fourth = only(sources.upsert(card("daemon:c", "", "配送中"), 3));
        assertEquals(4, Set.of(first.stableKey(), second.stableKey(), third.stableKey(), fourth.stableKey()).size());
        assertEquals(4, sources.groupCount());
    }
    @Test public void sameOrderStringInDifferentAppsDoesNotMerge() {
        var sources = new LiveDeliverySources();
        var a = only(sources.upsert(card("ums:a", "fixture", "配送中"), 0));
        var b = only(sources.upsert(card("daemon:b", "me.ele", "fixture", "配送中", "8分钟"), 0));
        assertNotEquals(a.stableKey(), b.stableKey());
    }
    @Test public void firstAlternateTemplateDoesNotStealOwnershipButActualEtaChangeCanUpdate() {
        var sources = new LiveDeliverySources();
        var a = only(sources.upsert(card("ums:a", APP, "fixture", "配送中", "5分钟"), 0));
        var alternate = card("daemon:b", APP, "fixture", "配送中", "预计18:30送达");
        assertEquals(a.contentFingerprint(), only(sources.upsert(alternate, 10)).contentFingerprint());
        var updated = only(sources.upsert(card("daemon:b", APP, "fixture", "配送中", "4分钟"), 20));
        assertEquals("4分钟", updated.text());
        assertEquals(updated.contentFingerprint(), only(sources.upsert(card("ums:a", APP, "fixture", "配送中", "5分钟"), 30)).contentFingerprint());
    }
    @Test public void removingNewerSourceDoesNotRestoreOldStageAndLastRemovalCloses() {
        var sources = new LiveDeliverySources();
        sources.upsert(card("ums:a", "fixture", "商家正在备餐"), 0);
        var current = only(sources.upsert(card("daemon:b", "fixture", "配送中"), 1));
        assertEquals(current.contentFingerprint(), only(sources.remove("daemon:b")).contentFingerprint());
        var close = only(sources.remove("ums:a"));
        assertEquals(current.stableKey(), close.stableKey());
        assertEquals(LiveWindowPayload.OP_CLOSE, close.operation());
        assertEquals(0, sources.groupCount());
    }
    @Test public void completeSnapshotReconcilesOnlyItsOwnAliases() {
        var sources = new LiveDeliverySources();
        sources.upsert(card("ums:a", "fixture", "配送中"), 0);
        sources.upsert(card("daemon:b", "fixture", "配送中"), 1);
        assertTrue(sources.reconcile("ums:", Set.of(), false).isEmpty());
        assertTrue(sources.contains("ums:a"));
        assertNotEquals(2, only(sources.reconcile("ums:", Set.of(), true)).operation());
        assertFalse(sources.contains("ums:a")); assertTrue(sources.contains("daemon:b"));
        assertEquals(2, only(sources.reconcile("daemon:", Set.of(), true)).operation());
    }
    @Test public void reconnectNeedsCurrentSourceRatherThanRememberedOrOlderFrame() {
        var sources = new LiveDeliverySources();
        var old = card("ums:a", "fixture", "商家正在备餐");
        var current = card("daemon:b", "fixture", "配送中");
        sources.upsert(old, 0); sources.upsert(current, 1); sources.disconnected();
        assertTrue(sources.upsert(old, 20).isEmpty());
        assertEquals(current.contentFingerprint(), only(sources.upsert(current, 21)).contentFingerprint());
        sources.disconnected(); assertTrue(sources.remove("ums:a").isEmpty());
        assertEquals(2, only(sources.remove("daemon:b")).operation());
    }
    @Test public void keyReuseForAnotherOrderClosesOldCanonicalBeforeCreatingNew() {
        var sources = new LiveDeliverySources();
        var a = only(sources.upsert(card("ums:a", "one", "配送中"), 0));
        var changes = sources.upsert(card("ums:a", "two", "商家正在备餐"), 1);
        assertEquals(2, changes.size()); assertEquals(2, changes.get(0).operation());
        assertEquals(a.stableKey(), changes.get(0).stableKey());
        assertNotEquals(a.stableKey(), changes.get(1).stableKey());
        assertEquals("商家正在备餐", changes.get(1).title());
    }
    @Test public void sourcePackageCorrectionRetiresOnlyPriorCanonicalIdentity() {
        var sources = new LiveDeliverySources();
        var a = only(sources.upsert(card("daemon:a", "example.proxy", "", "配送中", "5分钟"), 0));
        var changes = sources.upsert(card("daemon:a", "", "配送中"), 1);
        assertEquals(2, changes.size()); assertEquals(a.stableKey(), changes.get(0).stableKey());
        assertEquals("example.proxy", changes.get(0).packageName());
        assertEquals(APP, changes.get(1).packageName());
    }
    @Test public void presenceTouchExtendsLifetimeWithoutManufacturingNewContent() {
        var sources = new LiveDeliverySources();
        var p = only(sources.upsert(card("ums:a", "fixture", "配送中"), 0));
        assertEquals(p.stableKey(), sources.touch("ums:a", 100));
        assertTrue(sources.expire(150, 100).isEmpty());
        assertEquals(2, only(sources.expire(200, 100)).operation());
        assertEquals(0, sources.groupCount());
    }
    @Test public void boundedAliasesAndClear() {
        var sources = new LiveDeliverySources();
        for (int i = 0; i < 128; i++) sources.upsert(card("ums:" + i, "o" + i, "配送中"), i);
        var overflow = card("ums:overflow", "overflow", "配送中");
        assertEquals(overflow.stableKey(), only(sources.upsert(overflow, 130)).stableKey());
        assertEquals(128, sources.groupCount());
        sources.clear(); assertEquals(0, sources.groupCount()); assertFalse(sources.contains("ums:0"));
    }
    @Test public void migrationCancelsOldOpenAndReusedRawKeyCancelsItsRetirement() {
        var delivery = new LiveWindowDelivery();
        var p = card("daemon:a", "fixture", "配送中");
        delivery.offer(p, 0); var staleOpen = onlyAttempt(delivery.due(0));
        delivery.offerRetirement(p, 1); delivery.complete(staleOpen, true, 2);
        var staleClose = onlyAttempt(delivery.due(2));
        assertEquals(2, staleClose.payload().operation());
        delivery.offer(p, 3); delivery.complete(staleClose, true, 4);
        assertEquals(0, onlyAttempt(delivery.due(4)).payload().operation());
    }
    private static LiveWindowDelivery.Attempt onlyAttempt(List<LiveWindowDelivery.Attempt> attempts) {
        assertEquals(1, attempts.size()); return attempts.get(0);
    }
    @Test public void legacyProxyAndBusinessClosuresRetryIndependentlyWithOriginalNativeIds() {
        var delivery = new LiveWindowDelivery();
        var current = card("daemon:a", "fixture", "配送中");
        var proxy = current.withPackageName("example.proxy");
        assertTrue(delivery.offerRetirement(current, 0)); assertTrue(delivery.offerRetirement(proxy, 0));
        var attempts = delivery.due(0); assertEquals(2, attempts.size());
        for (var a : attempts) {
            assertEquals(2, a.payload().operation()); assertEquals(current.notificationId(), a.payload().notificationId());
            assertEquals(current.stableKey(), a.payload().stableKey()); delivery.complete(a, false, 0);
        }
        assertEquals(2, delivery.due(1000).size());
        assertNotEquals(attempts.get(0).payload().notificationKey(), attempts.get(1).payload().notificationKey());
        for (var a : delivery.due(1000)) delivery.complete(a, true, 1000);
        assertEquals(0, delivery.size());
    }
}

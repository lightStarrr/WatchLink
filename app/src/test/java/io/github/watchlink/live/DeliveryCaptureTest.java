package io.github.watchlink.live;

import java.util.List;
import java.util.Set;
import org.junit.Test;
import static org.junit.Assert.*;

/** Synthetic cards for both capture paths. No private order or notification data. */
public class DeliveryCaptureTest {
    private static final String JD = "com.jingdong.app.mall";
    private static final String MT = "com.sankuai.meituan";
    private static final String ETA = "预计17分钟后送达";
    private static final String CARD = """
            {"criticalData":{"firstTitle":{"text":"商家备餐中"},"firstContent":{"text":"预计17分钟后送达"}},
             "extensionData":{"btns":[{"text":"取消订单"}]}}
            """;
    private static final String CAPSULE = """
            {"capsuleData":{"lastTitle":{"text":"预计17分钟后送达，请留意配送进度"}}}
            """;
    private static final UmsSourceState.Selector WIDGET = new UmsSourceState.Selector(1, "takeout");

    private static LiveWindowPayload row(String pkg, String business, String param) {
        return PantanalFluidParser.parseDecisionRow(1, "demo", pkg, "", "", business, param);
    }
    private static LiveWindowPayload notification(String pkg, int flags, String text,
            String config, String card, String capsule) {
        return PantanalFluidParser.parsePromotedNotification("n", pkg, "应用", flags, false, "",
                config, "门店", text, "", "", "", -1, 0, false, "", card, capsule);
    }
    private static LiveWindowPayload push(String pkg, String order) {
        return PantanalFluidParser.parsePushData(1, 20, "takeout", "", "",
                "{\"orderId\":\"" + order + "\",\"mainContent\":\"商家备餐中\"}", pkg, "");
    }

    @Test public void deliveryEstimatesWorkWithoutAKeywordInTheShopNameOrScene() {
        for (String pkg : List.of(JD, MT, "com.sankuai.meituan.takeoutnew")) {
            for (String eta : List.of(ETA, "预计17:31送达", "预计 12：35 - 12：48 送达", "商家备餐中")) {
                var decision = row(pkg, "{\"title\":\"门店\",\"etaText\":\"" + eta + "\"}", "");
                var notice = notification(pkg, 2, eta, "{}", "", "");
                for (var p : List.of(decision, notice)) {
                    assertEquals("DELIVERY", p.businessKind());
                    assertEquals(pkg, p.packageName());
                    assertEquals(eta, p.text());
                    assertNotEquals(6, DeliveryStage.of(p));
                }
            }
        }
    }

    @Test public void nestedCardAndParameterTemplatesSurviveMetadataOnlyHeadings() {
        String content = "{\"mainContent\":\"骑手已取餐\",\"subContent\":\"预计17分钟后送达\"}";
        for (var p : List.of(
                row(JD, "{\"title\":\"京东\",\"ui_data\":" + content + "}", ""),
                row(MT, "{\"progress\":\"25\",\"initData\":" + content + "}", ""),
                row(MT, "{\"title\":\"美团外卖\"}", content))) {
            assertEquals("DELIVERY", p.eventType());
            assertTrue(p.toSmartEdgeJson().contains("骑手已取餐"));
            assertTrue(p.toSmartEdgeJson().contains(ETA));
        }
        assertNull(row(JD, "{\"title\":\"京东\",\"orderId\":\"new\"}",
                "{\"orderId\":\"old\",\"mainContent\":\"配送中\"}"));
        assertNull(row(MT, "{\"orderId\":\"new\",\"progress\":\"25\"}",
                "{\"orderId\":\"old\",\"mainContent\":\"骑手正在配送\"}"));
        assertNull(row(MT, "{\"title\":\"订单已取消\",\"ui_data\":" + content + "}", ""));
        assertNull(row(MT, "{\"title\":\"门店\",\"old\":" + content + "}", ""));
        assertFalse(row(JD, "{\"title\":\"骑手正在配送\",\"ui_data\":" + content + "}", "")
                .toSmartEdgeJson().contains("已取餐"));
    }

    @Test public void arrivalTimeAndStageCanBeOnSeparateLines() {
        var expanded = PantanalFluidParser.parsePromotedNotification("n", JD, "京东", 2, true, "", "",
                "门店", ETA, "骑手配送中", "", "", -1, 0, false);
        assertEquals("骑手配送中 " + ETA, expanded.text());
        var timed = PantanalFluidParser.parseDecisionRow(1, "order", MT, "", "takeout",
                "{\"etaText\":\"13:25\"}", "");
        assertEquals("13:25", timed.text());
        assertNull(row(MT, "{\"etaText\":\"13:25\"}", ""));
    }

    @Test public void splitOplusPresentationDoesNotNeedAndroidPromotion() {
        var p = notification(MT, 0, "查看详情", "{\"orderId\":\"sample\"}", CARD, CAPSULE);
        assertEquals("商家备餐中", p.title());
        assertEquals(ETA, p.text());
        assertEquals("预计17分钟后送达，请留意配送进度", p.capsuleContent());
        assertFalse(p.toSmartEdgeJson().contains("取消订单"));
        assertEquals(DeliveryIdentity.order(MT, "sample"), p.deliveryIdentity());
        String separated = """
                {"criticalData":{"firstTitle":{"text":"京东"}},
                 "headerData":{"lastTitle":{"text":"预计17:31送达"}}}
                """;
        assertEquals("预计17:31送达", notification(JD, 0, "详情", "", separated, "").text());
        assertEquals(ETA, notification(JD, 0, "", "", "", CAPSULE.replace("，请留意配送进度", "")).text());
        var persistent = notification(JD, 32, ETA, "{\"remindType\":0}", "", "");
        assertEquals("DELIVERY", persistent.eventType());
        assertEquals("DELIVERY", notification(JD, 0, "查看详情",
                "{\"mainContent\":\"配送中\",\"subContent\":\"预计17:31送达\"}", "", "").eventType());
    }

    @Test public void ordinaryAndCancelledNotificationsStillUseTheNativeRoute() {
        for (String cfg : List.of("", "{}", "{\"orderId\":\"x\"}", "invalid")) {
            assertNull(notification(MT, 0, ETA, cfg, "", ""));
        }
        assertNull(notification(JD, 0, ETA, "", "{\"extensionData\":{\"text\":\"配送中\"}}", ""));
        assertNull(notification(JD, 32, ETA, "{\"orderId\":\"sample\"}", "", ""));
        assertNull(notification(MT, 0x200, ETA, "{}", CARD, CAPSULE));
        assertNull(notification(JD, 2, "订单已取消", "{}", CARD, CAPSULE));
        assertNull(notification(MT, 2, "外卖优惠券，立即下单预计17分钟后送达", "{}", "", ""));
        assertNull(notification(JD, 2, "预计17:31", "{}", "", ""));
        var current = notification(MT, 2, "骑手配送中，预计3分钟后送达", "{}", CARD, CAPSULE);
        assertFalse(current.toSmartEdgeJson().contains("17分钟"));
        assertFalse(current.toSmartEdgeJson().contains("备餐"));
    }

    @Test public void identifiedPushOpensOnceAndPassesOwnershipToTheSameDecisionOrder() {
        var state = new UmsSourceState();
        var early = state.push(WIDGET, push(MT, "a").withObservation(10), 10);
        assertEquals(List.of(early), state.scan(List.of(), Set.of(), true, 6000).payloads());
        var later = row(MT, "{\"orderId\":\"a\",\"mainContent\":\"骑手配送中\"}", "").withObservation(8000);
        var scan = state.scan(List.of(later), Set.of(), true, 8000);
        assertEquals(List.of(later), scan.payloads());
        assertEquals(Set.of(early.stableKey()), state.takeRetired());
        var health = new LiveDeliverySources();
        var tracker = new LiveWindowTracker();
        var created = tracker.onUpsert(health.upsert(early, 10).get(0), 10);
        assertEquals(LiveWindowPayload.OP_CREATE, created.operation());
        var updated = tracker.onUpsert(health.upsert(later, 8000).get(0), 8000);
        assertEquals(created.notificationId(), updated.notificationId());
        assertEquals(LiveWindowPayload.OP_UPDATE, updated.operation());
        assertNull(tracker.onUpsert(health.remove(early.stableKey()).get(0), 8010));
        assertTrue(state.scan(List.of(), Set.of(), true, 8020).payloads().isEmpty());
        assertEquals(LiveWindowPayload.OP_CLOSE, health.reconcile("ums:", Set.of(), true).get(0).operation());
    }

    @Test public void sharedWidgetNeverMakesOneOrderCloseAnotherOrRenewItForever() {
        var state = new UmsSourceState();
        var one = state.push(WIDGET, push(JD, "a"), 1);
        assertTrue(state.remove(WIDGET, "ums:1:other", 1).isEmpty());
        var two = state.push(WIDGET, push(JD, "b"), 2);
        assertTrue(state.remove(WIDGET, 3).isEmpty());
        assertEquals(Set.of(one.stableKey()), state.remove(WIDGET, one.stableKey(), 4));
        assertTrue(state.remove(WIDGET, one.stableKey(), 5).isEmpty());
        assertEquals(List.of(two), state.scan(List.of(), Set.of(), true, 10_000).payloads());
        assertEquals(UmsSourceState.ORDER_PUSH_TIMEOUT_MS - 9998, state.nextOrderExpiryDelay(10_000));
        assertTrue(state.scan(List.of(), Set.of(), true, 2 + UmsSourceState.ORDER_PUSH_TIMEOUT_MS).payloads().isEmpty());
        assertEquals(-1, state.nextOrderExpiryDelay(500_000));
        assertEquals(Set.of(two.stableKey()), state.takeRetired());
        assertNull(state.push(WIDGET, push(JD, ""), 500_000));
        assertNull(state.push(WIDGET, push("com.oplus.pantanal.ums", "a"), 500_000));
    }

    @Test public void lateDecisionDoesNotResurrectAWithdrawnPush() {
        var state = new UmsSourceState();
        var early = state.push(WIDGET, push(JD, "one"), 1);
        assertEquals(Set.of(early.stableKey()), state.remove(WIDGET, 2));
        state.scan(List.of(), Set.of(), true, 3);
        var late = row(JD, "{\"orderId\":\"one\",\"mainContent\":\"配送中\"}", "");
        assertTrue(state.scan(List.of(late), Set.of(), true, 4).payloads().isEmpty());
        assertNotNull(state.push(WIDGET, push(JD, "one"), 5));
        assertEquals(List.of(late), state.scan(List.of(late), Set.of(), true, 6).payloads());
    }
}

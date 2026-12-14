package io.github.watchlink.live;

import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

/** Synthetic fixtures for selection, presentation and deduplication on the two input paths. */
public class LiveContentRegressionTest {
    private static LiveWindowPayload notice(String pkg, String title, String text, String expanded, String config) {
        return PantanalFluidParser.parsePromotedNotification("notice", pkg, "应用", 2, true, "", config,
                title, text, expanded, "", "", -1, 0, false);
    }
    private static LiveWindowPayload notice(String title, String text) {
        return notice("example.shop", title, text, "", "");
    }
    private static LiveWindowPayload ums(String scene, String row) {
        return PantanalFluidParser.parseDecisionRow(101, "key", "example.shop", "", scene, row, "");
    }

    @Test public void completeIdentifiersAndRawUmsPresentationSurviveBothInputs() {
        for (String code : List.of("0123456789", "A-00000123-001234", "1-2-34567890", "00012345678901234567890123456")) {
            for (String label : List.of("取餐码", "取件码", "取票码")) {
                var p = notice("订单", label + "为 " + code);
                assertEquals(label + "为 " + code, p.text());
                assertTrue(p.capsuleContent().contains(code));
                assertEquals(code, WatchLiveTextFormatter.labeledCode(p.text()));
            }
        }
        String title = "生椰拿铁超大杯少冰少糖可取餐";
        String content = "取餐码 A-00000123-001234，请到右手边第三号窗口";
        String data = "{\"fluidTitle\":\"" + title + "\",\"fluidContent\":\"" + content + "\","
                + "\"appName\":\"咖啡店\",\"pickupCode\":\"OLD1\",\"waitTime\":\"约3分钟\"}";
        for (var card : List.of(ums("pickup", data), PantanalFluidParser.parsePushData(
                4, 3, "pickup", "", "", data, "example.shop", ""))) {
            assertEquals(title, card.title());
            assertEquals(content, card.text());
            assertEquals(content, card.capsuleContent());
            assertFalse(card.toSmartEdgeJson().contains("OLD1"));
        }
    }

    @Test public void separateUmsCapsulesKeepOriginalWordsAndPunctuation() {
        var nav = PantanalFluidParser.parseDecisionRow(99, "nav", "com.autonavi.minimap", "TRAVEL", "navigation",
                "{\"mainContent\":\"前方150米后右转\",\"subContent\":\"进入中山路\","
                        + "\"capsuleTitle\":\"导航右转提醒\",\"capsuleContent\":\"前方150米后右转，进入中山路\"}", "");
        assertEquals("前方150米后右转", nav.title());
        assertEquals("进入中山路", nav.text());
        assertEquals("导航右转提醒", nav.capsuleTitle());
        assertEquals("前方150米后右转，进入中山路", nav.capsuleContent());
        var game = PantanalFluidParser.parsePushData(1, 2, "game_flashback", "game_revive_card", "gamespace",
                "{\"extra_title\":\"王者荣耀\",\"extra_content\":\"复活倒计时 28秒\","
                        + "\"capsuleTitle\":\"返回游戏\",\"capsuleContent\":\"距离复活还剩 28 秒\"}", "com.oplus.games", "");
        assertEquals("返回游戏", game.capsuleTitle());
        assertEquals("距离复活还剩 28 秒", game.capsuleContent());
        var taxi = ums("taxi", "{\"plateNumber\":\"粤A12345\",\"fluidTitle\":\"司机已接单\",\"fluidContent\":\"3分钟后到达\","
                + "\"capsuleTitle\":\"司机已出发\",\"capsuleContent\":\"即将抵达上车点\"}");
        assertEquals("即将抵达上车点", taxi.capsuleContent());
        var cancelled = ums("flight", "{\"flightNo\":\"CA1234\",\"fluidTitle\":\"航班CA1234已取消\","
                + "\"fluidContent\":\"查看退款进度\",\"boardingGate\":\"B12\"}");
        assertEquals("航班CA1234已取消", cancelled.title());
        assertEquals("查看退款进度", cancelled.text());
        assertFalse(cancelled.toSmartEdgeJson().contains("B12"));
    }

    @Test public void explicitPickupOrdersMatchAcrossChannelsButDoNotMergeDifferentPurchases() {
        String data = "{\"pickupCode\":\"A123\",\"shopName\":\"咖啡店\",\"orderId\":\"first\"}";
        var one = ums("pickup", data);
        var other = notice("example.shop", "咖啡店", "取餐码 A123", "", data.replace("first", "second"));
        var same = notice("example.shop", "咖啡店", "取餐码 A123", "", data);
        assertEquals(one.pickupIdentity(), other.pickupIdentity());
        assertNotEquals("", one.taskIdentity());
        assertEquals(one.taskIdentity(), same.taskIdentity());
        assertNotEquals(one.taskIdentity(), other.taskIdentity());
        var sources = new LivePickupSources();
        sources.upsert(one, 10);
        sources.upsert(same, 11);
        assertEquals(1, sources.groupCount());
        sources.upsert(other.withStableKey("daemon:other"), 12);
        assertEquals(2, sources.groupCount());
        assertEquals("", ums("pickup", "{\"pickupCode\":\"A123\",\"shopName\":\"咖啡店\"}").taskIdentity());
    }

    @Test public void currentTaskBeatsStaleTemplateAndAmbiguousCodesAreIgnored() {
        String old = "{\"appName\":\"咖啡店\",\"pickupCode\":\"A123\"}";
        var p = notice("example.shop", "咖啡店", "取餐码 B234", "", old);
        assertFalse(p.toSmartEdgeJson().contains("A123"));
        assertTrue(p.toSmartEdgeJson().contains("B234"));
        assertNull(notice("example.shop", "门店", "取餐码 B234", "取餐码 A123", old));
        assertTrue(notice("example.shop", "门店", "请取餐", "您的取餐码为 8866", old).text().contains("8866"));
        String stale = "{\"title\":\"外卖订单\",\"text\":\"正在配送\"}";
        for (String status : List.of("订单已取消", "取件成功", "取餐码已过期", "导航已结束", "正在下载"))
            assertNull(notice("example.shop", status, "查看详情", "", stale));
        var closed = PantanalFluidParser.captureDecisionRow(1, "k", "example.shop", "", "takeout",
                "{\"title\":\"订单已取消\"}", stale);
        assertTrue(closed.excluded());
        assertNull(closed.payload());
        assertEquals("ums:1:k", closed.stableKey());
    }

    @Test public void flightChangesReachTrackerEvenWhenNumberAndGateAreUnchanged() {
        var tracker = new LiveWindowTracker();
        long elapsed = 1_000;
        for (String status : List.of("正在登机", "航班延误", "航班取消")) {
            var p = ums("flight", "{\"flightNo\":\"CA1234\",\"boardingGate\":\"A1\",\"statusText\":\"" + status + "\"}");
            assertEquals("FLIGHT", p.businessKind());
            assertTrue(p.text().contains(status));
            if (status.endsWith("取消")) assertFalse(p.toSmartEdgeJson().contains(" A1"));
            assertNotNull(tracker.onUpsert(p, elapsed));
            assertNull(tracker.onUpsert(p, elapsed + 1));
            elapsed += 5_000;
        }
        String config = "{\"flightNo\":\"CA1234\",\"title\":\"正在登机\",\"boardingGate\":\"B12\"}";
        var changed = notice("example.travel", "航班CA1234", "登机口已改为 C10", "", config);
        assertTrue(changed.capsuleContent().contains("C10"));
        assertFalse(changed.toSmartEdgeJson().contains("B12"));
        var cancelled = notice("example.travel", "航班已取消", "查看退款", "", config);
        assertTrue(cancelled.toSmartEdgeJson().contains("航班已取消"));
        assertFalse(cancelled.toSmartEdgeJson().contains("正在登机"));
        assertFalse(cancelled.toSmartEdgeJson().contains("B12"));
        assertEquals("TRAIN", notice("高铁G1234次", "列车即将发车").businessKind());
        assertNull(notice("高铁XG1234Z", "检票口 5B"));
        assertNull(notice("航班XXCA1234A", "登机口 B12"));
    }

    @Test public void currentGateAndPlateOverrideTemplatesInBothFieldOrders() {
        for (String guidance : List.of("请前往 8B 检票口", "检票口 8B，请提前准备身份证", "请前往8B号检票口检票")) {
            var train = notice("example.travel", "高铁G1234次", guidance, "",
                    "{\"trainNo\":\"G1234\",\"checkPort\":\"2A\"}");
            assertEquals(guidance, train.capsuleContent());
            assertFalse(train.toSmartEdgeJson().contains("2A"));
        }
        for (String current : List.of("司机已接单，车牌粤B12345", "接驾中，粤B·D12345，白色轿车即将到达")) {
            var taxi = notice("example.travel", "网约车", current, "", "{\"plateNumber\":\"粤A12345\"}");
            assertEquals(current, taxi.capsuleContent());
            assertFalse(taxi.toSmartEdgeJson().contains("粤A12345"));
        }
    }

    @Test public void primaryUmsTextSupersedesConflictingCapsulesButKeepsChangeContext() {
        for (String guidance : List.of("登机口 B08", "请前往 B08 登机口", "登机口由 A12 改为 B08")) {
            String data = "{\"flightNo\":\"CA1234\",\"fluidTitle\":\"航班 CA1234\",\"fluidContent\":\""
                    + guidance + "\",\"capsuleContent\":\"登机口 A12\",\"boardingGate\":\"A12\"}";
            for (var p : List.of(ums("flight", data), PantanalFluidParser.parsePushData(
                    4, 3, "flight", "", "", data, "example.travel", ""))) {
                assertEquals(guidance, p.text());
                assertEquals(guidance, p.capsuleContent());
            }
        }
        assertNull(ums("pickup", "{\"fluidTitle\":\"取餐码 A123\",\"fluidContent\":\"取餐码 B234\"}"));
        assertNull(ums("movie", "{\"fluidTitle\":\"取票码 A123\",\"fluidContent\":\"取票码 B234\"}"));
        var ambiguous = PantanalFluidParser.captureDecisionRow(101, "key", "example.shop", "", "pickup",
                "{\"fluidTitle\":\"取餐码 A123\",\"fluidContent\":\"取餐码 B234\"}", "");
        assertTrue(ambiguous.excluded());
        assertEquals("ums:101:key", ambiguous.stableKey());
        for (String old : List.of("取餐码 A123", "A123")) {
            var p = ums("pickup", "{\"fluidTitle\":\"咖啡店\",\"fluidContent\":\"取餐码 B234，请前往二楼取餐\","
                    + "\"capsuleContent\":\"" + old + "\"}");
            assertFalse(p.toSmartEdgeJson().contains("A123"));
            assertEquals(p.text(), p.capsuleContent());
        }
    }

    @Test public void expandedCurrentDetailsBeatOlderStructuredFieldsAndUnrelatedCapsuleTextSurvives() {
        var flight = ums("flight", "{\"fluidTitle\":\"航班 CA1234\",\"fluidContent\":\"登机口 B08\","
                + "\"capsuleTitle\":\"CA1234\",\"capsuleContent\":\"登机口 B08，请注意登机时间\"}");
        assertEquals("CA1234", flight.capsuleTitle());
        assertEquals("登机口 B08，请注意登机时间", flight.capsuleContent());
        var taxi = notice("example.taxi", "网约车", "司机已接单", "请认准粤B12345，白色轿车",
                "{\"plateNumber\":\"粤A12345\"}");
        assertTrue(taxi.text().contains("司机已接单"));
        assertTrue(taxi.text().contains("请认准粤B12345，白色轿车"));
        assertFalse(taxi.toSmartEdgeJson().contains("粤A12345"));
    }

    @Test public void fullNavigationAndGameWordingReachTheWire() {
        String road = "前方200米右转进入中山路，然后直行经过第二个红绿灯，预计18:30到达目的地附近";
        String game = "距离复活还剩 28 秒，点击返回游戏继续战斗";
        var nav = notice("com.autonavi.minimap", "全程剩余12公里", "前方200米右转", road, "");
        var flashback = notice("com.oplus.games", "王者荣耀", game, "", "");
        assertEquals(road, nav.text());
        assertEquals(game, flashback.text());
        for (var p : List.of(nav, flashback)) {
            var root = SimpleJson.parseObject(p.toSmartEdgeJson());
            var capsule = (java.util.Map<?, ?>) root.get("notification.live.capsule");
            assertEquals(p.title(), capsule.get("notification.live.capsuleTitle"));
            assertEquals(p.text(), capsule.get("notification.live.capsuleContent"));
            assertEquals(p.text(), root.get("notification.live.contentOverlay"));
        }
    }

    @Test public void gameRequiresTrustedSourceAndCurrentAction() {
        String countdown = "起飞倒计时 4秒";
        var flight = notice("航班 CA1234", countdown);
        assertEquals("FLIGHT", flight.businessKind());
        assertFalse(flight.isGameFlashback());
        assertNull(notice("消息", countdown));
        assertNull(ums("game_revive", "{\"title\":\"复活倒计时 4秒\"}"));
        String stale = "{\"title\":\"复活倒计时\",\"reviveSeconds\":60}";
        var game = notice("com.oplus.games", "王者荣耀", "复活倒计时 2秒", "", stale);
        assertTrue(game.isGameFlashback());
        assertEquals("复活倒计时 2秒", game.capsuleContent());
        assertFalse(game.toSmartEdgeJson().contains("60秒"));
        var bare = notice("com.oplus.games", "王者荣耀", "剩余2秒", "",
                "{\"title\":\"复活倒计时\",\"text\":\"60秒\"}");
        assertEquals("剩余2秒", bare.capsuleContent());
        assertNull(notice("example.app", "复活倒计时", "2秒", "", "{\"launchPackage\":\"com.oplus.games\"}"));
    }

    @Test public void carrierAndWeakKeywordsAreInsufficient() {
        assertNull(notice("文件传输", "文件已送达对方设备"));
        assertNull(notice("com.tencent.mm", "好友", "帮我取件，取件码 A123", "", ""));
        assertNull(notice("限时特价", "电影票低至9.9元"));
        assertNull(notice("餐厅预约", "预约成功，2人桌"));
        assertNull(notice("机场指南", "请前往B12登机口"));
        assertNull(ums("support", "{\"title\":\"售后服务\",\"ticketCode\":\"S123456\"}"));
        assertNull(ums("movie", "{\"title\":\"电影票低至9.9元\"}"));
        assertNull(ums("navigation", "{\"title\":\"导航中\"}"));
        assertEquals("DELIVERY", notice("外卖配送", "骑手正在等待取餐，预计15分钟送达").businessKind());
        assertEquals("DELIVERY", notice("外卖配送", "骑手已取走餐品").businessKind());
    }

    @Test public void structuredFieldsSupplementMissingDetailsWithoutReplacingSourceCopy() {
        var taxi = ums("taxi", "{\"plateNumber\":\"粤A12345\",\"fluidTitle\":\"司机已接单\",\"fluidContent\":\"3分钟后到达\"}");
        assertEquals("司机已接单", taxi.title());
        assertEquals("3分钟后到达", taxi.text());
        assertTrue(taxi.capsuleContent().contains("粤A12345"));
        var queue = ums("queue", "{\"queueNo\":\"A28\",\"shopName\":\"火锅店\",\"fluidTitle\":\"火锅店\",\"fluidContent\":\"前面还有2桌\"}");
        assertEquals("前面还有2桌", queue.text());
        assertTrue(queue.capsuleContent().contains(queue.text()));
        assertTrue(queue.capsuleContent().contains("A28"));
    }

    @Test public void navigationPairsActionWithItsOwnDistanceAndKeepsRoadName() {
        String pkg = "com.autonavi.minimap";
        for (String landmark : List.of("中山路", "登机口", "上车点")) {
            var p = notice(pkg, "剩余12公里", "前方200米右转进入" + landmark, "", "");
            assertEquals("NAVIGATION", p.businessKind());
            assertEquals("前方200米右转进入" + landmark, p.capsuleContent());
            assertFalse(p.capsuleContent().contains("12公里"));
        }
        assertEquals("右转进入中山路", NavigationText.maneuverForThrottle("剩余12公里", "右转进入中山路"));
        assertEquals("右转进入中山路", NavigationText.maneuverForThrottle("", "剩余12公里，右转进入中山路"));
        var p = notice(pkg, "地图", "导航中", "前方200米右转进入中山路", "");
        assertEquals("前方200米右转进入中山路", p.capsuleContent());
        assertTrue(LiveSemanticThrottle.immediate(notice(pkg, "剩余12公里", "前方110米右转进入中山路", "", ""),
                notice(pkg, "剩余12公里", "前方100米右转进入中山路", "", "")));
    }
}

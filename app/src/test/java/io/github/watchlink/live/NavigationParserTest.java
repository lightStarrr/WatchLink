package io.github.watchlink.live;

import org.junit.Test;
import static org.junit.Assert.*;

public class NavigationParserTest {
    private static LiveWindowPayload notification(String pkg, String title, String text, boolean promoted, String bigTitle) {
        return PantanalFluidParser.parsePromotedNotification("key", pkg, "应用", 2, promoted,
                "", "", title, text, "", "", "", -1, 0, false, bigTitle);
    }

    @Test public void bigTitleIsFallbackAndParticipatesInAdmission() {
        var p = notification("example.app", " ", "预计10分钟", true, "顺丰派件中");
        assertNotNull(p); assertEquals("顺丰派件中", p.title());
        assertEquals("原始配送中", notification("example.app", "原始配送中", "预计10分钟", true, "顺丰派件中").title());
        assertNull(notification("example.app", "消息", "欢迎使用", true, "顺丰派件中"));
    }

    @Test public void ordinaryOngoingRequiresMapAndStrongNavigationEvidence() {
        for (String pkg : new String[]{"com.autonavi.minimap", "com.baidu.BaiduMap", "com.tencent.map", "com.google.android.apps.maps"}) {
            var p = notification(pkg, "150米后右转", "进入深南大道", false, "");
            assertNotNull(p); assertEquals("NAVIGATION", p.businessKind()); assertEquals("QUEUE", p.eventType());
            assertEquals("150米后右转", p.capsuleTitle());
            assertEquals("进入深南大道", p.capsuleContent());
            assertNull(notification(pkg, "正在后台运行", "位置共享 前方150米右转", false, ""));
            assertNull(notification(pkg, "领券优惠", "前方150米右转", true, ""));
            assertNull(notification(pkg, "地图", "后台定位服务", false, ""));
        }
        assertNull(notification("example.app", "150米后右转", "深南大道", false, ""));
        assertEquals("TAXI", notification("com.autonavi.minimap", "司机距您150米", "请到上车点", true, "").businessKind());
        assertNotNull(notification("com.google.android.apps.maps", "Turn right in 150 m", "Main Street", false, ""));
    }

    @Test public void umsNavigationAndNoiseAreClassifiedBeforeGenericLayouts() {
        var p = PantanalFluidParser.parseDecisionRow(99, "nav", "com.oplus.sceneservice", "TRAVEL", "navigation",
                "{\"launchPackage\":\"com.autonavi.minimap\",\"title\":\"150米后右转\",\"content\":\"进入深南大道\"}", "");
        assertNotNull(p); assertEquals("NAVIGATION", p.businessKind());
        assertNull(PantanalFluidParser.parseDecisionRow(99, "nav", "com.oplus.sceneservice", "TRAVEL", "navigation",
                "{\"title\":\"位置共享\",\"content\":\"150米后右转\"}", ""));
    }
}

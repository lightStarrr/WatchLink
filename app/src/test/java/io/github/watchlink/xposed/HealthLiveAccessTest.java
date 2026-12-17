package io.github.watchlink.xposed;

import io.github.watchlink.live.LiveWindowPayload;
import io.github.watchlink.live.LiveDeliverySources;
import io.github.watchlink.live.PantanalFluidParser;
import org.junit.Test;
import static io.github.watchlink.xposed.HealthLiveAccess.Decision.*;
import static org.junit.Assert.*;

public class HealthLiveAccessTest {
    public static boolean enabled() { return true; }
    public static boolean disabled() { return false; }
    public static boolean allowed(String pkg) { return "demo.shop".equals(pkg); }
    public static boolean failure(String pkg) { throw new IllegalStateException(); }

    private HealthLiveAccess policy(String master, String app) throws Exception {
        return new HealthLiveAccess(getClass().getMethod(master),getClass().getMethod(app,String.class));
    }

    @Test public void honorsBothSwitchesAndActualBusinessPackageBehindSystemProxy() throws Exception {
        var card = new LiveWindowPayload("UMS","ums:1","demo.shop","取餐","取餐码1234","店铺",
                "1234","PICK_UP",-1,0).withDeliveryIdentity("","com.oplus.exsystemservice");
        assertEquals(ALLOWED, policy("enabled","allowed").evaluate(card));
        assertEquals(MASTER_DENIED, policy("disabled","allowed").evaluate(card));
        assertEquals(ACCESS_UNAVAILABLE, policy("enabled","failure").evaluate(card));
        assertEquals(APP_DENIED, policy("enabled","allowed").evaluate(card.withPackageName("demo.disabled")));
        assertEquals(ORIGIN_DENIED, policy("enabled","allowed").evaluate(card.withDeliveryIdentity("","demo.disabled")));
    }

    @Test public void deliveryUsesSamePolicyWithFirstDeniedSwitchReported() throws Exception {
        var delivery = new LiveWindowPayload("DAEMON", "daemon:1", "demo.shop", "配送中", "",
                "", "", "DELIVERY", -1, 0);
        assertEquals(ALLOWED, policy("enabled","allowed").evaluate(delivery));
        assertEquals(MASTER_DENIED, policy("disabled","failure").evaluate(delivery));
        var proxy = delivery.withDeliveryIdentity("", "demo.denied");
        assertEquals(ORIGIN_DENIED, policy("enabled","allowed").evaluate(proxy));
        assertEquals(APP_DENIED, policy("enabled","allowed").evaluate(proxy.withPackageName("demo.other")));
    }

    @Test public void optInRestoresAnAlreadyVisibleDeliveryAtAdmissionAndSubmission() throws Exception {
        for (String pkg : new String[]{"com.jingdong.app.mall", "com.sankuai.meituan", "com.sankuai.meituan.takeoutnew"}) {
            var p = PantanalFluidParser.parseDecisionRow(1, "test", "com.oplus.exsystemservice",
                    "takeout", "", "{\"launchPackage\":\"" + pkg + "\",\"title\":\"骑手正在配送\"}", "");
            assertNotNull(p);
            var access = policy("enabled", "allowed");
            var tracker = new LiveDeliverySources();
            for (var card : new LiveWindowPayload[]{p, tracker.upsert(p, 1).get(0)}) {
                assertEquals(APP_DENIED, access.evaluate(card));
                assertEquals(ALLOWED, access.evaluate(card, true));
                assertEquals(APP_DENIED, access.evaluate(card, false));
                assertEquals(MASTER_DENIED, policy("disabled", "failure").evaluate(card, true));
                assertEquals(ORIGIN_DENIED, access.evaluate(card.withDeliveryIdentity("", "demo.publisher"), true));
                assertEquals(ALLOWED, access.evaluate(card.withDeliveryIdentity("", "demo.shop"), true));
            }
        }
    }

    @Test public void optInCannotClaimNotificationsOrOtherBusinesses() throws Exception {
        var access = policy("enabled", "allowed");
        for (var p : new LiveWindowPayload[]{
                new LiveWindowPayload("DAEMON","daemon:1","demo.no","配送中","","","","DELIVERY",-1,0),
                new LiveWindowPayload("UMS","ums:1","demo.no","取餐","","","","PICK_UP",-1,0),
                new LiveWindowPayload("UMS","ums:1","demo.no","其他","","","","DELIVERY",-1,0,"","MOVIE"),
                new LiveWindowPayload("UMS","ums:1","com.heytap.market","配送中","","","","DELIVERY",-1,0)}) {
            assertFalse(HealthLiveAccess.independentCandidate(p));
            assertEquals(APP_DENIED, access.evaluate(p, true));
        }
    }
}

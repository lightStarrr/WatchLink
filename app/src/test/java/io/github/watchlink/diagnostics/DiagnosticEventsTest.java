package io.github.watchlink.diagnostics;

import java.util.ArrayDeque;
import org.junit.Test;
import static org.junit.Assert.*;

public final class DiagnosticEventsTest {
    @Test public void notificationRemovalStagesIdentifyDingTalkWithoutExportingNotificationIdentity() {
        for (String event : new String[]{"HEALTH_NOTIFY_REMOVAL_CAPTURED", "HEALTH_NOTIFY_REMOVAL_SOURCE_REMOVED",
                "HEALTH_NOTIFY_REMOVAL_SUBMITTED"}) {
            String safe = event + " source=PHONE source_app=DINGTALK";
            assertEquals(safe, DiagnosticEvents.event(safe + " key=private text=private"));
        }
    }

    @Test public void hostContractFailuresAndPanelRoutingSurviveExportWithoutPrivateData() {
        for (String operation : new String[]{"ICON_IDENTITY", "ICON_PLUGIN", "ICON_CONVERTER",
                "CARD_EVENT", "OBSERVER_RECOVERY", "OBSERVER_RESCAN", "OBSERVER_UPDATE"}) {
            String event = "MYDEVICES_CARD_HOOK_FAILED source=MY_DEVICES operation=" + operation;
            assertEquals(event, DiagnosticEvents.event(event + " device=private path=private"));
        }
        for (String event : new String[]{"MYDEVICES_CONTROL_CENTER_HOOK_READY",
                "MYDEVICES_CONTROL_CENTER_ROUTE_APPLIED", "MYDEVICES_NATIVE_PANEL_HOOK_READY",
                "MYDEVICES_NATIVE_PANEL_SHOWN"}) {
            assertEquals(event, DiagnosticEvents.event(event + " device=private"));
        }
        for (String event : new String[]{"MYDEVICES_CONTROL_CENTER_HOOK_FAILED",
                "MYDEVICES_NATIVE_PANEL_HOOK_FAILED", "HEALTH_PURIFY_FAILED"}) {
            String safe = event + " type=NoSuchMethodException";
            assertEquals(safe, DiagnosticEvents.event(safe + " message=private"));
            assertEquals("1700000000000 " + safe,
                    DiagnosticEvents.read("1700000000000 " + safe + " device=private").getFirst());
        }
        assertEquals("HEALTH_NOTIFY_REMOVAL_UNAVAILABLE source=PHONE reason=CONTRACT",
                DiagnosticEvents.event("HEALTH_NOTIFY_REMOVAL_UNAVAILABLE source=PHONE reason=CONTRACT"));
        String purification = "HEALTH_PURIFY_FAILED operation=TELEMETRY_ENQUEUE type=NoSuchMethodException process=main";
        assertEquals(purification, DiagnosticEvents.event(purification + " operation=private"));
    }

    @Test public void napInstallErrorsKeepOnlyTheStageAndExceptionType() {
        for (String stage : new String[]{"NAP_SYMBOLS", "NAP_BINDING", "NAP_ACCOUNT", "NAP_CARD", "NAP_PREFS"}) {
            String safe = "HEALTH_SYNC_NAP_UI_UNAVAILABLE operation=" + stage + " type=NoSuchMethodException";
            assertEquals(safe, DiagnosticEvents.event(safe + " account=private date=private error=private"));
        }
    }

    @Test public void healthUpgradeDiagnosticsKeepOnlyKnownHookStatus() {
        for (String event : new String[]{
                "HEALTH_PURIFY_FAILED operation=SCHEDULE_SYMBOLS type=NoSuchMethodException",
                "HEALTH_PURIFY_FAILED operation=SENSOR_SYMBOLS type=NoSuchFieldException",
                "HEALTH_WATCH_STATUS_READY source=HEALTH direct_query=true charge_hook=false",
                "HEALTH_BATTERY_ALERT_READY source=HEALTH native_full=true"}) {
            assertEquals(event, DiagnosticEvents.event(event + " device=private charge_hook=unknown"));
        }
    }

    @Test public void liveDeliveryDiagnosticsKeepOnlyBoundedStatusFields() {
        assertEquals("HEALTH_LIVE_DELIVERY_SOURCE source=UMS result=FALLBACK_RETIRED",
                DiagnosticEvents.event("HEALTH_LIVE_DELIVERY_SOURCE source=UMS result=FALLBACK_RETIRED text=secret"));
        assertEquals("HEALTH_LIVE_SUBMISSION source=UMS result=SUBMITTED",
                DiagnosticEvents.event("HEALTH_LIVE_SUBMISSION source=UMS result=SUBMITTED key=order123"));
        assertEquals("HEALTH_LIVE_SNAPSHOT source=UMS complete=true",
                DiagnosticEvents.event("HEALTH_LIVE_SNAPSHOT source=UMS complete=true count=2 title=private"));
    }
    @Test public void allowlistsOnlyStructuredMetadataAndStripsUnknownFields() {
        assertEquals("CLOCK_LIVE_ACTION operation=SNOOZE result=VERIFIED", DiagnosticEvents.event(
                "CLOCK_LIVE_ACTION run=private-session operation=SNOOZE label=private result=VERIFIED device=mac"));
        assertEquals("HEALTH_DISPATCH_START_SERVICE mode=START_SERVICE", DiagnosticEvents.event(
                "HEALTH_DISPATCH_START_SERVICE mode=START_SERVICE title=my-alarm"));
        assertEquals("HEALTH_DISPATCH_FALLBACK_DIRECT mode=DIRECT_SDK", DiagnosticEvents.event(
                "HEALTH_DISPATCH_FALLBACK_DIRECT mode=DIRECT_SDK mac=AA:BB:CC"));
        assertEquals("HEALTH_DEVICE_ACTION_INTENT operation=DISMISS", DiagnosticEvents.event(
                "HEALTH_DEVICE_ACTION_INTENT operation=DISMISS id=12345"));
        assertEquals("HEALTH_TEST_STATUS result=SNOOZE action_source=SDK_AND_INTENT", DiagnosticEvents.event(
                "HEALTH_TEST_STATUS result=SNOOZE action_source=SDK_AND_INTENT secret=abc"));
        assertEquals("CLOCK_SYMBOLS_RESOLVED source=CLOCK resolver=DEX_SCAN", DiagnosticEvents.event(
                "CLOCK_SYMBOLS_RESOLVED source=CLOCK resolver=DEX_SCAN class=secret"));
        assertEquals("CALENDAR_SYMBOLS_RESOLVED source=CALENDAR resolver=CACHE", DiagnosticEvents.event(
                "CALENDAR_SYMBOLS_RESOLVED source=CALENDAR resolver=CACHE title=meeting"));
        assertEquals("CALENDAR_LIVE_ACTION operation=SNOOZE ui_mode=LOCK_SCREEN result=APPLIED", DiagnosticEvents.event(
                "CALENDAR_LIVE_ACTION operation=SNOOZE ui_mode=LOCK_SCREEN result=APPLIED title=private"));
        assertEquals("MODULE_HOT_RELOADED source=HEALTH api=102", DiagnosticEvents.event(
                "MODULE_HOT_RELOADED source=HEALTH api=102 path=/data/app/x"));
        assertEquals("HOT_RELOAD_RESULT result=SUCCEEDED", DiagnosticEvents.event(
                "HOT_RELOAD_RESULT result=SUCCEEDED detail=private"));
        assertEquals("HEALTH_DISPATCH_BG_RESTRICTED type=BackgroundServiceStartNotAllowedException",
                DiagnosticEvents.event("HEALTH_DISPATCH_BG_RESTRICTED type=BackgroundServiceStartNotAllowedException"));
        assertEquals("HEALTH_LIVE_DISPATCH source=UMS live_op=CREATE live_event=PICK_UP mode=START_SERVICE",
                DiagnosticEvents.event("HEALTH_LIVE_DISPATCH source=UMS live_op=CREATE live_event=PICK_UP mode=START_SERVICE code=A739"));
        assertEquals("UMS_SYMBOLS_RESOLVED source=UMS resolver=DEX_SCAN",
                DiagnosticEvents.event("UMS_SYMBOLS_RESOLVED source=UMS resolver=DEX_SCAN title=Cotti"));
        assertEquals("HEALTH_NOTIFY_DISCONNECT_STAGED source=HEALTH",
                DiagnosticEvents.event("HEALTH_NOTIFY_DISCONNECT_STAGED source=HEALTH text=secret"));
        assertEquals("HEALTH_NOTIFY_DISCONNECT_FLUSHED source=HEALTH",
                DiagnosticEvents.event("HEALTH_NOTIFY_DISCONNECT_FLUSHED source=HEALTH pkg=com.tencent.mm"));
        assertEquals("HEALTH_NOTIFY_SILENT_PUSH source=HEALTH silent_reason=DISCONNECT_STAGED",
                DiagnosticEvents.event("HEALTH_NOTIFY_SILENT_PUSH source=HEALTH silent_reason=DISCONNECT_STAGED title=x"));
        assertEquals("HEALTH_NOTIFY_SILENT_PUSH source=HEALTH silent_reason=BURST_THROTTLE",
                DiagnosticEvents.event("HEALTH_NOTIFY_SILENT_PUSH source=HEALTH silent_reason=BURST_THROTTLE pkg=secret"));
        assertEquals("HEALTH_BATTERY_PHONE_ALERT source=HEALTH battery_event=PHONE_FULL_LIMIT",
                DiagnosticEvents.event("HEALTH_BATTERY_PHONE_ALERT source=HEALTH battery_event=PHONE_FULL_LIMIT level=90"));
        assertEquals("HEALTH_BATTERY_WATCH_ALERT source=HEALTH battery_event=WATCH_LOW",
                DiagnosticEvents.event("HEALTH_BATTERY_WATCH_ALERT source=HEALTH battery_event=WATCH_LOW name=secret"));
        assertEquals("WECHAT_NATIVE_BLOCKED source=PHONE route=RECEIVER",
                DiagnosticEvents.event("WECHAT_NATIVE_BLOCKED source=PHONE route=RECEIVER text=private key=secret"));
        assertEquals("WECHAT_NATIVE_SWITCH_UNSUPPORTED source=PHONE",
                DiagnosticEvents.event("WECHAT_NATIVE_SWITCH_UNSUPPORTED source=PHONE device=private"));
        assertEquals("WECHAT_PROXY_ENCODED type=127 silent=true link=false",
                DiagnosticEvents.event("WECHAT_PROXY_ENCODED type=127 silent=true link=false text=private key=secret"));
        assertEquals("WECHAT_ICON_REQUESTED modern=true legacy=false link_capability=true",
                DiagnosticEvents.event("WECHAT_ICON_REQUESTED modern=true legacy=false link_capability=true package=private"));
        assertEquals("WECHAT_TAKEOVER_UNSUPPORTED source=HEALTH reason=TRANSPORT",
                DiagnosticEvents.event("WECHAT_TAKEOVER_UNSUPPORTED source=HEALTH reason=TRANSPORT"));
        assertNull(DiagnosticEvents.event("UNKNOWN_EVENT private=anything"));
        assertNull(DiagnosticEvents.event("DAILY_HEALTH_OUTBOUND\nDAILY_HEALTH_DISMISS"));
    }

    @Test public void incomingFramesAreSanitizedAgainAndBoundedByNewestEvent() {
        StringBuilder packet = new StringBuilder("badtime DAILY_HEALTH_OUTBOUND\n1234567890123 secret\n");
        for (int i = 0; i <= DiagnosticEvents.LIMIT; i++)
            packet.append(1700000000000L + i).append(" DAILY_HEALTH_OUTBOUND run=private\n");
        ArrayDeque<String> rows = DiagnosticEvents.read(packet.toString());
        assertEquals(DiagnosticEvents.LIMIT, rows.size());
        assertEquals("1700000000001 DAILY_HEALTH_OUTBOUND", rows.getFirst());
        assertEquals((1700000000000L + DiagnosticEvents.LIMIT) + " DAILY_HEALTH_OUTBOUND", rows.getLast());
        assertTrue(DiagnosticEvents.read("x".repeat(DiagnosticEvents.MAX_TEXT + 1)).isEmpty());
    }

    @Test public void customChargeEventExportsWithoutWatchNameOrRawLevel() {
        assertEquals("HEALTH_BATTERY_WATCH_ALERT source=HEALTH battery_event=WATCH_CHARGE",
                DiagnosticEvents.event("HEALTH_BATTERY_WATCH_ALERT source=HEALTH battery_event=WATCH_CHARGE name=private level=80"));
    }
}

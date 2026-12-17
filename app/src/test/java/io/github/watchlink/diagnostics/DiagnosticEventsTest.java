package io.github.watchlink.diagnostics;

import java.util.ArrayDeque;
import org.junit.Test;
import static org.junit.Assert.*;

public final class DiagnosticEventsTest {
    @Test public void ringBindingIncludesOnlyAnEnumeratedReason() {
        for (String code : new String[]{"VERIFIED", "IMPORTED_ID", "SHARED_ID", "FIRST_COUNT", "LEGACY_TIME",
                "MIRRORED_STATE", "INSTANCE_CHANGED", "PARENT_MISMATCH", "SCHEDULE_MISMATCH", "TIME_MISMATCH",
                "COUNT_MISMATCH", "STATE_MISMATCH"}) {
            for (String name : new String[]{"CLOCK_RING_WAIT", "CLOCK_RING_BOUND"}) {
                String safe = name + " binding=" + code;
                assertEquals(safe, DiagnosticEvents.event(safe + " uuid=private binding=private label=private"));
            }
            assertEquals("MODULE_LOADED", DiagnosticEvents.event("MODULE_LOADED binding=" + code));
        }
        assertEquals("CLOCK_RING_FORWARD_END", DiagnosticEvents.event("CLOCK_RING_FORWARD_END key=private"));
    }

    @Test public void healthAlarmDiagnosticsKeepKnownRepliesAndWatchStatesWithoutIdentity() {
        for (String kind : new String[]{"SENT", "SENT_DIRECT", "WATCH_UNAVAILABLE", "BUSY",
                "BACKGROUND_RESTRICTED", "FAILED", "DISABLED", "DENIED"}) {
            String safe = "DAILY_HEALTH_" + kind + " source=CLOCK";
            assertEquals(safe, DiagnosticEvents.event(safe + " run=private reminder=123 title=private"));
        }
        assertNull(DiagnosticEvents.event("DAILY_HEALTH_PRIVATE source=CLOCK"));
        for (String state : new String[]{"WATCH_DISCONNECTED", "READY_SUPPORTED_ON", "READY_SUPPORTED_UNSET",
                "READY_SUPPORTED_OFF", "READY_UNSUPPORTED", "READY_UNKNOWN", "READY_DEVICE_MISMATCH", "UNKNOWN"}) {
            String safe = "DAILY_HEALTH_WATCH_CHECK source=CLOCK result=" + state;
            assertEquals(safe, DiagnosticEvents.event(safe + " device=private mac=private result=READY_PRIVATE"));
        }
    }

    @Test public void clockRetryCountersAreBoundedAndLimitedToDeliveryAndReadyEvents() {
        for (String name : new String[]{"DAILY_CLOCK_HEALTH_READY", "DAILY_CLOCK_DELIVERY"}) {
            for (String fields : new String[]{"age_ms=0 attempts=0", "age_ms=14999 attempts=8",
                    "age_ms=99999 attempts=99"}) {
                String safe = name + " result=HEALTH_UNANSWERED " + fields;
                assertEquals(safe, DiagnosticEvents.event(safe + " label=private run=private result=private"));
                assertEquals("1700000000000 " + safe, DiagnosticEvents.read(
                        "1700000000000 " + safe + " id=private attempts=100").getFirst());
            }
            assertEquals(name, DiagnosticEvents.event(name + " age_ms=100000 attempts=100 age_ms=-1 attempts=-1"
                    + " age_ms=01 attempts=00 age_ms=2s attempts=2.5 age_ms= attempts= age_ms=+3 attempts=+4"));
        }
        for (String name : new String[]{"DAILY_CLOCK_STATUS", "DAILY_CLOCK_OPEN_SENT",
                "DAILY_HEALTH_WATCH_CHECK", "DAILY_HEALTH_SENT", "MODULE_LOADED"}) {
            assertEquals(name, DiagnosticEvents.event(name + " age_ms=1234 attempts=2"));
        }
    }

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
        assertEquals("HEALTH_LIVE_SNAPSHOT source=UMS complete=true count=2 delivery_count=1",
                DiagnosticEvents.event("HEALTH_LIVE_SNAPSHOT source=UMS complete=true count=2 delivery_count=1 title=private"));
    }

    @Test public void liveSnapshotCountsAreBoundedAndSpecificToSnapshots() {
        String event = "HEALTH_LIVE_SNAPSHOT source=DAEMON complete=true";
        for (int count = 0; count <= 128; count++) {
            String safe = event + " count=" + count + " delivery_count=" + count;
            assertEquals(safe, DiagnosticEvents.event(safe));
            assertEquals("1700000000000 " + safe,
                    DiagnosticEvents.read("1700000000000 " + safe + " orderId=private").getFirst());
        }
        for (String invalid : new String[]{"129", "200", "-1", "01", "+1", "2.5", "1234567890", "secret", ""}) {
            assertEquals(event, DiagnosticEvents.event(event + " count=" + invalid + " delivery_count=" + invalid));
        }
        assertEquals("HEALTH_LIVE_SUBMISSION", DiagnosticEvents.event("HEALTH_LIVE_SUBMISSION count=2 delivery_count=1"));
    }

    @Test public void liveSkipReasonsRevealNoApplicationOrOrderIdentity() {
        for (String reason : new String[]{"MASTER_DENIED", "APP_DENIED", "ORIGIN_DENIED", "ACCESS_UNAVAILABLE", "QUIET"}) {
            String safe = "HEALTH_LIVE_SKIPPED source=DAEMON live_event=DELIVERY reason=" + reason;
            assertEquals(safe, DiagnosticEvents.event(safe + " pkg=private origin=private orderId=private text=private"));
            assertEquals(safe + " repeated=7 window=120s",
                    DiagnosticEvents.event(safe + " reason=private repeated=7 window=120s"));
            assertEquals("HEALTH_LIVE_SNAPSHOT", DiagnosticEvents.event("HEALTH_LIVE_SNAPSHOT reason=" + reason));
        }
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

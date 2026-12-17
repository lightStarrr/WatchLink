package io.github.watchlink.xposed;

import android.content.Context;
import io.github.watchlink.alarm.probe.TargetProfile;
import io.github.watchlink.validation.HuaweiReminderService;
import io.github.watchlink.validation.HuaweiReminderService.OpenSnooze;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import org.junit.Test;
import static org.junit.Assert.*;

public class HealthExternalSenderTest {
    interface FakeMgr {}
    static class Provider330 {
        public static FakeMgr d(Context c) { return null; }
        public static void other(Context c) {}
    }
    static class Provider300 {
        public static FakeMgr e(Context c) { return null; }
    }
    static class AmbiguousProvider {
        public static FakeMgr d(Context c) { return null; }
        public static FakeMgr e(Context c) { return null; }
    }

    static class DeviceCommand {
        String device;
        public void setServiceID(int id) {}
        public void setCommandID(int id) {}
        public void setDataContent(byte[] data) {}
        public void setDataLen(int length) {}
        public void setmIdentify(String device) {
            if (device.isEmpty()) throw new IllegalArgumentException();
            this.device = device;
        }
    }
    static class BrokenCommand extends DeviceCommand {
        BrokenCommand() { throw new IllegalStateException(); }
    }
    static class DeviceManager {
        public static DeviceManager unavailable(Context app) { return null; }
        public static DeviceManager ready(Context app) { return new DeviceManager(); }
        public void sendDeviceData(DeviceCommand command) {
            if ("throw".equals(command.device)) throw new IllegalStateException();
        }
    }

    private static HealthExternalSender.DirectChannel channel(String factory, Class<? extends DeviceCommand> type)
            throws ReflectiveOperationException {
        return new HealthExternalSender.DirectChannel(
                DeviceManager.class.getDeclaredMethod(factory, Context.class),
                DeviceManager.class.getDeclaredMethod("sendDeviceData", DeviceCommand.class),
                null, null, type.getDeclaredConstructor(),
                type.getMethod("setServiceID", int.class), type.getMethod("setCommandID", int.class),
                type.getMethod("setDataContent", byte[].class), type.getMethod("setDataLen", int.class),
                type.getMethod("setmIdentify", String.class));
    }

    @Test public void directSetupFailuresLeaveTheAlarmRetryable() throws Exception {
        var session = new DailyAlarmObservation();
        String id = HuaweiReminderService.dailyIdentifier("run", 7, 0);
        assertEquals("READY", session.arm("run", 7, 1000, 500, "watch", id, 1000, 500, true));
        Runnable mark = () -> session.markDirectDispatched("run", 7);
        byte[] payload = {1};
        assertThrows(IllegalStateException.class, () ->
                channel("unavailable", DeviceCommand.class).send(null, "watch", 8, 9, payload, mark));
        assertThrows(InvocationTargetException.class, () ->
                channel("ready", BrokenCommand.class).send(null, "watch", 8, 9, payload, mark));
        assertThrows(InvocationTargetException.class, () ->
                channel("ready", DeviceCommand.class).send(null, "", 8, 9, payload, mark));
        assertTrue(session.releaseUndispatched("run", 7));
    }

    @Test public void sdkThrowAfterInvocationPreventsRedispatch() throws Exception {
        var session = new DailyAlarmObservation();
        String id = HuaweiReminderService.dailyIdentifier("run", 7, 0);
        assertEquals("READY", session.arm("run", 7, 1000, 500, "watch", id, 1000, 500, true));
        var direct = channel("ready", DeviceCommand.class);
        assertThrows(InvocationTargetException.class, () -> direct.send(null, "throw", 8, 9,
                new byte[]{1}, () -> session.markDirectDispatched("run", 7)));
        assertFalse(session.releaseUndispatched("run", 7));
    }

    @Test public void directCommandsCanSendWithOrWithoutAnAlarmMarker() throws Exception {
        var direct = channel("ready", DeviceCommand.class);
        int[] calls = {0};
        direct.send(null, "watch", 8, 9, new byte[]{1}, () -> calls[0]++);
        direct.send(null, "watch", 8, 10, new byte[]{1}, null);
        assertEquals(1, calls[0]);
    }

    @Test public void openPayloadMatchesHuaweiService8Command9TlvLayout() {
        byte[] payload = HealthExternalSender.encodeOpenPayload(0x50000001, "早班", new OpenSnooze(5, 5));
        byte[] title = "早班".getBytes(StandardCharsets.UTF_8);
        // Tag 1 (6B) + Tag 2 (2 + 6B) + Tag 4 (3B) = 17B
        assertEquals(6 + 2 + title.length + 3, payload.length);
        assertArrayEquals(new byte[]{0x01, 0x04, 0x50, 0x00, 0x00, 0x01},
                java.util.Arrays.copyOfRange(payload, 0, 6));
        assertEquals(0x02, payload[6]);
        assertEquals(title.length, payload[7]);
        assertArrayEquals(title, java.util.Arrays.copyOfRange(payload, 8, 8 + title.length));
        int snoozeOffset = 8 + title.length;
        assertArrayEquals(new byte[]{0x04, 0x01, 0x05},
                java.util.Arrays.copyOfRange(payload, snoozeOffset, snoozeOffset + 3));
    }

    @Test public void openPayloadOmitsUnavailableSnoozeAndEmptyTitle() {
        byte[] payload = HealthExternalSender.encodeOpenPayload(7, "", new OpenSnooze(0, 0));
        assertArrayEquals(new byte[]{0x01, 0x04, 0x00, 0x00, 0x00, 0x07}, payload);
    }

    @Test public void finalClockRingCarriesConfiguredDelayButOnlyAcceptsDismiss() {
        OpenSnooze snooze = OpenSnooze.forDaily(TargetProfile.CLOCK, false, 0, 10);
        String identifier = HuaweiReminderService.dailyIdentifier("run", 7, 0);
        assertEquals(identifier, snooze.identifier("run", 7));
        byte[] payload = HealthExternalSender.encodeOpenPayload(7, "A", snooze);
        assertArrayEquals(new byte[]{1, 4, 0, 0, 0, 7, 2, 1, 'A', 4, 1, 10}, payload);
        byte[] open = new byte[2 + payload.length];
        open[0] = 8;
        open[1] = 9;
        System.arraycopy(payload, 0, open, 2, payload.length);
        byte[] snoozeReply = {8, 10, 1, 4, 0, 0, 0, 7, 2, 1, 1};
        byte[] dismissReply = {8, 10, 1, 4, 0, 0, 0, 7, 2, 1, 2};
        for (boolean direct : new boolean[]{false, true}) {
            DailyAlarmObservation session = new DailyAlarmObservation();
            assertEquals("READY", session.arm("run", 7, 1000, 500, "watch", identifier, 1000, 500, true));
            if (direct) session.markDirectDispatched("run", 7);
            else assertNotNull(session.serviceReceived(7, snooze.identifier("run", 7), 1001, 501));
            assertEquals("OUTBOUND", session.observe(false, "watch", open, 1002, 502).kind());
            assertNull(session.observe(true, "watch", snoozeReply, 1003, 503));
            assertNull(session.serviceAction(7, 1, 1004, 504));
            assertEquals("DISMISS", session.serviceAction(7, 2, 1005, 505).kind());
            assertEquals("ACTION_DUAL_CONFIRMED", session.observe(true, "watch", dismissReply, 1006, 506).kind());
        }
    }

    @Test public void closePayloadMatchesService8Command10Type1WireShape() {
        byte[] payload = HealthExternalSender.encodeClosePayload(0x01020304);
        assertArrayEquals(new byte[]{0x01, 0x04, 0x01, 0x02, 0x03, 0x04, 0x02, 0x01, 0x01}, payload);
        // Prepending service=8, cmd=10 yields the exact 11-byte frame recognized by WatchCooperativeReport.
        byte[] frame = new byte[11];
        frame[0] = 8;
        frame[1] = 10;
        System.arraycopy(payload, 0, frame, 2, payload.length);
        assertEquals(1, WatchCooperativeReport.action(frame));
    }

    @Test public void resolvesManagerFactoryAcrossHealth300And330WithoutHardcodingName() throws Exception {
        assertEquals(Provider330.class.getDeclaredMethod("d", Context.class),
                HealthExternalSender.findManagerFactory(Provider330.class, FakeMgr.class));
        assertEquals(Provider300.class.getDeclaredMethod("e", Context.class),
                HealthExternalSender.findManagerFactory(Provider300.class, FakeMgr.class));
        assertNull(HealthExternalSender.findManagerFactory(AmbiguousProvider.class, FakeMgr.class));
    }
}

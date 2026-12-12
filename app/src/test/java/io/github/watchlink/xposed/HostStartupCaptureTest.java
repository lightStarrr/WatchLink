package io.github.watchlink.xposed;

import android.content.Context;
import android.content.Intent;
import org.junit.Test;
import static org.junit.Assert.*;

public class HostStartupCaptureTest {
    static class SleepCallback {}
    static class SleepManager {
        SleepCallback callback;
        private void helper(String device, int action) {}
        public void event(String device, int action) {}
    }
    static class AmbiguousSleep {
        SleepCallback callback;
        public void first(String device, int action) {}
        public void second(String device, int action) {}
    }

    @Test public void earlyAndLateSleepUseTheSameUniquePublicAction() throws Exception {
        assertEquals(SleepManager.class.getDeclaredMethod("event", String.class, int.class),
                HealthSleepDndBridge.sleepAction(SleepManager.class, SleepCallback.class));
        assertNull(HealthSleepDndBridge.sleepAction(SleepManager.class, Runnable.class));
        assertNull(HealthSleepDndBridge.sleepAction(AmbiguousSleep.class, SleepCallback.class));
    }

    static class RenamedTimer { public void renamed(Context context, Intent intent) {} }
    static class AmbiguousTimer {
        public void first(Context context, Intent intent) {}
        public void second(Context context, Intent intent) {}
    }
    static class WrongShape { public static void show(Context context, Intent intent) {} }
    static class ExpandedTimer {
        public void display(ExpandedTimer view, Intent intent, String name, String index) {}
    }
    static class AmbiguousExpandedTimer {
        public void first(AmbiguousExpandedTimer view, Intent intent, String name, String index) {}
        public void second(AmbiguousExpandedTimer view, Intent intent, String name, String index) {}
    }

    @Test public void earlyTimerRecognizesOnlyTheVerifiedDisplayShapes() throws Exception {
        assertEquals(ExpandedTimer.class.getDeclaredMethod("display", ExpandedTimer.class, Intent.class,
                String.class, String.class), HostStartupCapture.timerShow(ExpandedTimer.class));
        assertEquals(RenamedTimer.class.getDeclaredMethod("renamed", Context.class, Intent.class),
                HostStartupCapture.timerShow(RenamedTimer.class));
        assertNull(HostStartupCapture.timerShow(AmbiguousExpandedTimer.class));
        assertNull(HostStartupCapture.timerShow(WrongShape.class));
    }
    @Test public void fallbackRequiresUniqueExactShape() throws Exception {
        assertEquals(RenamedTimer.class.getDeclaredMethod("renamed", Context.class, Intent.class),
                HostStartupCapture.unique(RenamedTimer.class, void.class, false, Context.class, Intent.class));
        assertNull(HostStartupCapture.unique(AmbiguousTimer.class, void.class, false, Context.class, Intent.class));
        assertNull(HostStartupCapture.unique(WrongShape.class, void.class, false, Context.class, Intent.class));
    }
}

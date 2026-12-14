package io.github.watchlink.notify;

import io.github.watchlink.alarm.probe.TargetProfile;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Pure-Java fixed-window per-app burst throttling policy.
 *
 * <p>Within {@code windowSec} seconds after a real vibrating notification from a given package,
 * subsequent notifications from the same package are downgraded to silent watch delivery
 * ({@code TLV 13 02 00 00}). Calls, alarms/timers, short-disconnect replays, WatchLink battery
 * alerts, and notifications that are already silent are never throttled and never arm the window.
 */
public final class NotificationBurstThrottlePolicy {
    static final int MAX_TRACKED_PACKAGES = 128;

    private final LinkedHashMap<String, Long> lastVibrateByPkg = new LinkedHashMap<>();
    private long generation;

    /** Planning a replacement or a failed submission must never spend a vibration. */
    public record Plan(boolean silence, String packageName, long windowMs, long generation) {
        public static final Plan SKIP = new Plan(false, null, 0, 0);
        private static final Plan MUTE = new Plan(true, null, 0, 0);
    }

    public synchronized boolean shouldSilenceAndRecord(
            boolean enabled,
            int windowSec,
            String packageName,
            String category,
            boolean wechatCall,
            boolean noWechatCall,
            boolean isReplay,
            boolean isBatteryAlert,
            boolean alreadySilent,
            long nowElapsedMs) {
        Plan plan = plan(enabled, windowSec, packageName, category, wechatCall, noWechatCall,
                isReplay, isBatteryAlert, alreadySilent, nowElapsedMs);
        submitted(plan, nowElapsedMs);
        return plan.silence();
    }

    public synchronized Plan plan(
            boolean enabled, int windowSec, String packageName, String category,
            boolean wechatCall, boolean noWechatCall, boolean isReplay, boolean isBatteryAlert,
            boolean alreadySilent, long nowElapsedMs) {
        if (!enabled || windowSec <= 0 || packageName == null || packageName.isEmpty() || alreadySilent
                || isExempt(packageName, category, wechatCall, noWechatCall, isReplay, isBatteryAlert)) {
            return Plan.SKIP;
        }
        long windowMs = windowSec * 1_000L;
        Long last = lastVibrateByPkg.get(packageName);
        if (last != null && nowElapsedMs >= last && (nowElapsedMs - last) < windowMs) {
            return Plan.MUTE;
        }
        return new Plan(false, packageName, windowMs, generation);
    }

    public synchronized void submitted(Plan plan, long nowElapsedMs) {
        if (plan.packageName() == null || plan.generation() != generation) return;
        Long last = lastVibrateByPkg.get(plan.packageName());
        if (last != null && nowElapsedMs >= last && nowElapsedMs - last < plan.windowMs()) return;
        lastVibrateByPkg.remove(plan.packageName());
        lastVibrateByPkg.put(plan.packageName(), nowElapsedMs);
        pruneIfNeededLocked(nowElapsedMs, plan.windowMs());
    }

    public static boolean isExempt(
            String packageName,
            String category,
            boolean wechatCall,
            boolean noWechatCall,
            boolean isReplay,
            boolean isBatteryAlert) {
        if (isReplay || isBatteryAlert || NotificationDndPolicy.isCall(category, wechatCall, noWechatCall)) {
            return true;
        }
        if (TargetProfile.CLOCK.packageName.equals(packageName)) {
            return true;
        }
        return NotificationDndPolicy.CATEGORY_ALARM.equals(category);
    }

    public synchronized void clear() {
        generation++;
        lastVibrateByPkg.clear();
    }

    public synchronized int trackedCount() {
        return lastVibrateByPkg.size();
    }

    private void pruneIfNeededLocked(long nowElapsedMs, long windowMs) {
        if (lastVibrateByPkg.size() <= MAX_TRACKED_PACKAGES) {
            return;
        }
        Iterator<Map.Entry<String, Long>> it = lastVibrateByPkg.entrySet().iterator();
        while (it.hasNext()) {
            long ts = it.next().getValue();
            if (nowElapsedMs < ts || (nowElapsedMs - ts) >= windowMs) {
                it.remove();
            }
        }
        while (lastVibrateByPkg.size() > MAX_TRACKED_PACKAGES) {
            Iterator<String> oldest = lastVibrateByPkg.keySet().iterator();
            if (!oldest.hasNext()) break;
            oldest.next();
            oldest.remove();
        }
    }
}

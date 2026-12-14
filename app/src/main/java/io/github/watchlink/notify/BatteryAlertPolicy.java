package io.github.watchlink.notify;

import io.github.watchlink.setup.WatchLinkPrefs;

/**
 * Pure-Java state machine for bidirectional phone <-> watch battery and charging alerts.
 *
 * <ul>
 *   <li>Phone -> Watch full alert: fires once per plug session only after active charging below
 *       target has been observed, when standard 100% reaches true full ({@code BATTERY_STATUS_FULL}
 *       or sustained {@code NOT_CHARGING} at 100% — never immediately on trickle 100%
 *       {@code STATUS_CHARGING} and never on a 100->99 drop), ColorOS charging limit
 *       ({@code regular_charge_protection_switch_state=1} +
 *       {@code regular_charge_protection_open_power_level}), or sustained generic {@code NOT_CHARGING}
 *       cap (>= 80% at session peak). Explicitly excludes {@code DISCHARGING}/{@code UNKNOWN},
 *       ColorOS smart-charging overnight pause ({@code smart_charge_protection_status > 0}),
 *       bypass charging ({@code bypass_charge_state > 0}), and battery overheat.</li>
 *   <li>Phone -> Watch low alert: fires once when unplugged battery drops to {@code <= threshold}
 *       (1..80%, default 20%), resetting on plug-in or recovery to {@code min(100, threshold + 5)}.</li>
 *   <li>Watch -> Phone charge alert: configurable 60..100% (default 100%). Custom targets fire
 *       once per observed charging session; 100% retains native full-battery deduplication,
 *       recharge handling and stop-at-full behavior. Cold starts above the target are suppressed.</li>
 *   <li>Watch -> Phone low alert: fires once when connected &amp; not charging drops to
 *       {@code <= threshold} (1..80%, default 20%), resetting on charge or recovery to
 *       {@code min(100, threshold + 5)}.</li>
 * </ul>
 */
public final class BatteryAlertPolicy {
    public static final int STATUS_UNKNOWN = 1;
    public static final int STATUS_CHARGING = 2;
    public static final int STATUS_DISCHARGING = 3;
    public static final int STATUS_NOT_CHARGING = 4;
    public static final int STATUS_FULL = 5;

    public static final int LOW_HYSTERESIS_DELTA = 5;
    public static final int MIN_REGULAR_LIMIT_LEVEL = 50;
    public static final int MAX_REGULAR_LIMIT_LEVEL = 99;
    public static final int GENERIC_CAP_MIN_LEVEL = 80;
    public static final long COLOROS_LIMIT_SUSTAIN_MS = 15_000L;
    public static final long STANDARD_FULL_NOT_CHARGING_SUSTAIN_MS = 20_000L;
    public static final long GENERIC_NOT_CHARGING_SUSTAIN_MS = 20_000L;
    public static final long NATIVE_WATCH_FULL_DEDUP_MS = 60_000L;

    public record PhoneSample(
            int level,
            int plugged,
            int status,
            boolean overheat,
            boolean bypassCharging,
            boolean smartChargeProtecting,
            boolean regularLimitEnabled,
            int regularLimitLevel,
            boolean regularLimitActive,
            boolean chargeProtectionActive,
            long elapsedMs) {}

    public enum PhoneFullKind {
        STANDARD_100,
        COLOROS_CHARGE_LIMIT,
        GENERIC_CHARGE_LIMIT
    }

    public record PhoneAlert(boolean fullAlert, PhoneFullKind fullKind, int level) {
        public static PhoneAlert full(PhoneFullKind kind, int level) {
            return new PhoneAlert(true, kind, level);
        }

        public static PhoneAlert low(int level) {
            return new PhoneAlert(false, null, level);
        }
    }

    public record WatchAlert(boolean fullAlert, int level, int chargeThreshold) {
        public WatchAlert(boolean fullAlert, int level) {
            this(fullAlert, level, WatchLinkPrefs.DEFAULT_BATTERY_CHARGE_THRESHOLD);
        }

        public static WatchAlert charged(int level, int threshold) {
            return new WatchAlert(true, level, threshold);
        }

        public static WatchAlert full(int level) {
            return new WatchAlert(true, level);
        }

        public static WatchAlert low(int level) {
            return new WatchAlert(false, level);
        }
    }

    // Phone state
    private boolean phoneSeeded;
    private boolean phoneWasPlugged;
    private boolean phoneSawActiveChargingInPlugSession;
    private boolean phoneFullNotifiedForPlug;
    private int maxLevelInPlugSession = -1;
    private long colorosLimitReachedSinceMs = -1L;
    private long standardFullNotChargingSinceMs = -1L;
    private long genericNotChargingSinceMs = -1L;
    private boolean phoneLowNotified;

    // Watch state
    private String watchId;
    private boolean watchSeeded;
    private int watchChargeThreshold = WatchLinkPrefs.DEFAULT_BATTERY_CHARGE_THRESHOLD;
    private boolean watchWasCharging;
    private boolean watchSawBelowFullInChargeSession;
    private boolean watchFullNotifiedForCharge;
    private long lastNativeWatchFullElapsedMs = -1L;
    private boolean watchLowNotified;

    public synchronized void resetAll() {
        phoneSeeded = false;
        phoneWasPlugged = false;
        phoneSawActiveChargingInPlugSession = false;
        phoneFullNotifiedForPlug = false;
        maxLevelInPlugSession = -1;
        colorosLimitReachedSinceMs = -1L;
        standardFullNotChargingSinceMs = -1L;
        genericNotChargingSinceMs = -1L;
        phoneLowNotified = false;
        resetWatch(null);
    }

    private void resetWatch(String id) {
        watchId = id;
        watchSeeded = false;
        watchChargeThreshold = WatchLinkPrefs.DEFAULT_BATTERY_CHARGE_THRESHOLD;
        watchWasCharging = false;
        watchSawBelowFullInChargeSession = false;
        watchFullNotifiedForCharge = false;
        lastNativeWatchFullElapsedMs = -1L;
        watchLowNotified = false;
    }

    public synchronized void markNativeWatchFullNotified(long nowElapsedMs) {
        lastNativeWatchFullElapsedMs = nowElapsedMs;
        if (watchChargeThreshold == 100) watchFullNotifiedForCharge = true;
    }

    /** Ignore delayed native notifications from a previous or secondary watch. */
    public synchronized void markNativeWatchFullNotified(String id, long nowElapsedMs) {
        if (id != null && id.equals(watchId)) markNativeWatchFullNotified(nowElapsedMs);
    }

    public static int hysteresisResetLevel(int threshold) {
        return Math.min(100, Math.max(1, threshold) + LOW_HYSTERESIS_DELTA);
    }

    /**
     * Evaluates a phone battery sample against the enabled phone-full and phone-low switches.
     * Returns null when no alert should fire.
     */
    public synchronized PhoneAlert onPhoneSample(
            PhoneSample sample,
            boolean fullAlertEnabled,
            boolean lowAlertEnabled,
            int lowThreshold) {
        if (sample == null || sample.level() < 0 || sample.level() > 100) {
            return null;
        }
        int level = sample.level();
        boolean plugged = sample.plugged() != 0;
        long now = sample.elapsedMs();
        int resetLowAt = hysteresisResetLevel(lowThreshold);

        if (!phoneSeeded) {
            phoneSeeded = true;
            phoneWasPlugged = plugged;
            maxLevelInPlugSession = plugged ? level : -1;
            PhoneFullKind initialFull = evaluateFullKindLocked(sample, now);
            if (plugged) {
                int target = effectiveFullTarget(sample);
                phoneFullNotifiedForPlug = initialFull != null;
                phoneSawActiveChargingInPlugSession = initialFull == null
                        && sample.status() == STATUS_CHARGING
                        && level < target;
            } else {
                phoneFullNotifiedForPlug = false;
                phoneSawActiveChargingInPlugSession = false;
            }
            phoneLowNotified = !plugged && level <= lowThreshold;
            return null;
        }

        if (plugged) {
            if (!phoneWasPlugged) {
                // Fresh plug-in session.
                phoneWasPlugged = true;
                phoneFullNotifiedForPlug = false;
                phoneSawActiveChargingInPlugSession = false;
                maxLevelInPlugSession = level;
                colorosLimitReachedSinceMs = -1L;
                standardFullNotChargingSinceMs = -1L;
                genericNotChargingSinceMs = -1L;
            } else if (level > maxLevelInPlugSession) {
                maxLevelInPlugSession = level;
            }
            phoneLowNotified = false;

            int target = effectiveFullTarget(sample);
            PhoneFullKind fullKind = evaluateFullKindLocked(sample, now);
            if (fullKind == null) {
                if (sample.status() == STATUS_CHARGING && level < target) {
                    phoneSawActiveChargingInPlugSession = true;
                    if (level <= target - 3) {
                        phoneFullNotifiedForPlug = false;
                        maxLevelInPlugSession = level;
                    }
                }
                return null;
            }
            if (!phoneFullNotifiedForPlug) {
                phoneFullNotifiedForPlug = true;
                if (phoneSawActiveChargingInPlugSession && fullAlertEnabled) {
                    return PhoneAlert.full(fullKind, level);
                }
            }
            return null;
        } else {
            // Unplugged.
            phoneWasPlugged = false;
            phoneFullNotifiedForPlug = false;
            phoneSawActiveChargingInPlugSession = false;
            maxLevelInPlugSession = -1;
            colorosLimitReachedSinceMs = -1L;
            standardFullNotChargingSinceMs = -1L;
            genericNotChargingSinceMs = -1L;

            if (level >= resetLowAt) {
                phoneLowNotified = false;
                return null;
            }
            if (level >= 1 && level <= lowThreshold && !phoneLowNotified) {
                phoneLowNotified = true;
                if (lowAlertEnabled) {
                    return PhoneAlert.low(level);
                }
            }
            return null;
        }
    }

    /**
     * Evaluates a watch status update against the enabled watch-full and watch-low switches.
     * Returns null when no alert should fire.
     */
    public synchronized WatchAlert onWatchSample(
            String id, boolean connected, int level, boolean charging, long nowElapsedMs,
            boolean fullAlertEnabled, boolean lowAlertEnabled, int lowThreshold, int chargeThreshold) {
        if (!connected || id == null || id.isBlank()) return null;
        // A disconnected snapshot may still expose cached identity. Only a live route can switch it.
        if (!id.equals(watchId)) resetWatch(id);
        return onWatchSample(true, level, charging, nowElapsedMs,
                fullAlertEnabled, lowAlertEnabled, lowThreshold, chargeThreshold);
    }

    public synchronized WatchAlert onWatchSample(
            boolean connected,
            int level,
            boolean charging,
            long nowElapsedMs,
            boolean fullAlertEnabled,
            boolean lowAlertEnabled,
            int lowThreshold) {
        return onWatchSample(connected, level, charging, nowElapsedMs,
                fullAlertEnabled, lowAlertEnabled, lowThreshold,
                WatchLinkPrefs.DEFAULT_BATTERY_CHARGE_THRESHOLD);
    }

    public synchronized WatchAlert onWatchSample(
            boolean connected,
            int level,
            boolean charging,
            long nowElapsedMs,
            boolean fullAlertEnabled,
            boolean lowAlertEnabled,
            int lowThreshold,
            int chargeThreshold) {
        if (!connected || level < 0 || level > 100) {
            return null;
        }
        int resetLowAt = hysteresisResetLevel(lowThreshold);
        int target = WatchLinkPrefs.clampBatteryChargeThreshold(chargeThreshold);
        if (watchChargeThreshold != target) {
            // Treat a settings change as a fresh baseline, not a battery crossing. Keep low state.
            watchChargeThreshold = target;
            watchWasCharging = charging;
            watchFullNotifiedForCharge = charging && level >= target;
            watchSawBelowFullInChargeSession = charging && level < target;
        }

        if (!watchSeeded) {
            watchSeeded = true;
            watchWasCharging = charging;
            watchFullNotifiedForCharge = charging && level >= target;
            watchSawBelowFullInChargeSession = charging && level < target;
            watchLowNotified = !charging && level <= lowThreshold;
            return null;
        }

        if (charging) {
            if (!watchWasCharging) {
                watchWasCharging = true;
                watchFullNotifiedForCharge = false;
                watchSawBelowFullInChargeSession = level < target;
            }
            watchLowNotified = false;
            if (level < target) {
                watchSawBelowFullInChargeSession = true;
                if (target == 100 && level <= 98) {
                    watchFullNotifiedForCharge = false;
                }
                return null;
            }
            // At or above the selected target while charging. Custom targets never rearm on dips.
            boolean suppressedByNative = target == 100 && lastNativeWatchFullElapsedMs >= 0L
                    && nowElapsedMs >= lastNativeWatchFullElapsedMs
                    && (nowElapsedMs - lastNativeWatchFullElapsedMs) < NATIVE_WATCH_FULL_DEDUP_MS;
            if (!watchFullNotifiedForCharge && watchSawBelowFullInChargeSession && !suppressedByNative) {
                watchFullNotifiedForCharge = true;
                if (fullAlertEnabled) {
                    return WatchAlert.charged(level, target);
                }
            }
            return null;
        } else {
            boolean justFinishedChargingAtFull = target == 100 && watchWasCharging
                    && watchSawBelowFullInChargeSession
                    && level >= 100
                    && !watchFullNotifiedForCharge;
            watchWasCharging = false;
            watchSawBelowFullInChargeSession = false;
            if (justFinishedChargingAtFull) {
                boolean suppressedByNative = target == 100 && lastNativeWatchFullElapsedMs >= 0L
                        && nowElapsedMs >= lastNativeWatchFullElapsedMs
                        && (nowElapsedMs - lastNativeWatchFullElapsedMs) < NATIVE_WATCH_FULL_DEDUP_MS;
                watchFullNotifiedForCharge = true;
                if (!suppressedByNative && fullAlertEnabled) {
                    return WatchAlert.charged(level, target);
                }
            }
            if (target == 100 && level <= 98) {
                watchFullNotifiedForCharge = false;
            }
            if (level >= resetLowAt) {
                watchLowNotified = false;
                return null;
            }
            if (level >= 1 && level <= lowThreshold && !watchLowNotified) {
                watchLowNotified = true;
                if (lowAlertEnabled) {
                    return WatchAlert.low(level);
                }
            }
            return null;
        }
    }

    /**
     * Returns a pending delay in ms if a sustained-cap timer is active and waiting to mature,
     * or -1 if no delayed re-check is needed.
     */
    public synchronized long pendingSustainCheckDelayMs(long nowElapsedMs) {
        long best = -1L;
        if (colorosLimitReachedSinceMs >= 0L) {
            long rem = COLOROS_LIMIT_SUSTAIN_MS - Math.max(0L, nowElapsedMs - colorosLimitReachedSinceMs);
            if (rem > 0L) best = rem;
        }
        if (standardFullNotChargingSinceMs >= 0L) {
            long rem = STANDARD_FULL_NOT_CHARGING_SUSTAIN_MS - Math.max(0L, nowElapsedMs - standardFullNotChargingSinceMs);
            if (rem > 0L && (best < 0L || rem < best)) best = rem;
        }
        if (genericNotChargingSinceMs >= 0L) {
            long rem = GENERIC_NOT_CHARGING_SUSTAIN_MS - Math.max(0L, nowElapsedMs - genericNotChargingSinceMs);
            if (rem > 0L && (best < 0L || rem < best)) best = rem;
        }
        return best;
    }

    private static int effectiveFullTarget(PhoneSample sample) {
        if (sample.regularLimitEnabled()
                && sample.regularLimitLevel() >= MIN_REGULAR_LIMIT_LEVEL
                && sample.regularLimitLevel() <= MAX_REGULAR_LIMIT_LEVEL) {
            return sample.regularLimitLevel();
        }
        return 100;
    }

    private PhoneFullKind evaluateFullKindLocked(PhoneSample sample, long now) {
        int status = sample.status();
        if (sample.plugged() == 0
                || status == STATUS_DISCHARGING
                || status == STATUS_UNKNOWN
                || sample.overheat()
                || sample.bypassCharging()
                || sample.smartChargeProtecting()) {
            colorosLimitReachedSinceMs = -1L;
            standardFullNotChargingSinceMs = -1L;
            genericNotChargingSinceMs = -1L;
            return null;
        }
        int level = sample.level();
        boolean validRegularLimit = sample.regularLimitEnabled()
                && sample.regularLimitLevel() >= MIN_REGULAR_LIMIT_LEVEL
                && sample.regularLimitLevel() <= MAX_REGULAR_LIMIT_LEVEL;

        // 1) ColorOS explicit charging limit (e.g. 80/85/90/95%):
        //    ColorOS may continue charging briefly after reaching the target percentage before
        //    cutting off; never trigger while status is still STATUS_CHARGING — wait until
        //    charging actually stops (STATUS_FULL or STATUS_NOT_CHARGING).
        if (validRegularLimit && level >= sample.regularLimitLevel()) {
            standardFullNotChargingSinceMs = -1L;
            genericNotChargingSinceMs = -1L;
            boolean chargingStopped = status == STATUS_FULL || status == STATUS_NOT_CHARGING;
            if (!chargingStopped) {
                colorosLimitReachedSinceMs = -1L;
                return null;
            }
            if (status == STATUS_FULL || sample.regularLimitActive() || sample.chargeProtectionActive()) {
                colorosLimitReachedSinceMs = -1L;
                return PhoneFullKind.COLOROS_CHARGE_LIMIT;
            }
            if (colorosLimitReachedSinceMs < 0L) {
                colorosLimitReachedSinceMs = now;
            } else if (now >= colorosLimitReachedSinceMs
                    && (now - colorosLimitReachedSinceMs) >= COLOROS_LIMIT_SUSTAIN_MS) {
                colorosLimitReachedSinceMs = -1L;
                return PhoneFullKind.COLOROS_CHARGE_LIMIT;
            }
            return null;
        } else {
            colorosLimitReachedSinceMs = -1L;
        }

        // 2) Standard 100% true full: wait for BATTERY_STATUS_FULL (CV trickle complete),
        //    or sustained NOT_CHARGING at 100% (20s) for chargers/kernels that never emit FULL.
        //    Just reaching 100% with STATUS_CHARGING stays pending; level < 100 never matches.
        if (level >= 100) {
            genericNotChargingSinceMs = -1L;
            if (status == STATUS_FULL) {
                standardFullNotChargingSinceMs = -1L;
                return PhoneFullKind.STANDARD_100;
            }
            if (status == STATUS_NOT_CHARGING) {
                if (standardFullNotChargingSinceMs < 0L) {
                    standardFullNotChargingSinceMs = now;
                } else if (now >= standardFullNotChargingSinceMs
                        && (now - standardFullNotChargingSinceMs) >= STANDARD_FULL_NOT_CHARGING_SUSTAIN_MS) {
                    standardFullNotChargingSinceMs = -1L;
                    return PhoneFullKind.STANDARD_100;
                }
            } else {
                standardFullNotChargingSinceMs = -1L;
            }
            return null;
        } else {
            standardFullNotChargingSinceMs = -1L;
        }

        // 3) Generic third-party / kernel charge-cap fallback: NOT_CHARGING at >= 80% sustained
        //    at session peak (never triggers on a battery-level drop such as 100% -> 99%).
        if (!validRegularLimit && status == STATUS_NOT_CHARGING
                && level >= GENERIC_CAP_MIN_LEVEL
                && level >= maxLevelInPlugSession) {
            if (genericNotChargingSinceMs < 0L) {
                genericNotChargingSinceMs = now;
            } else if (now >= genericNotChargingSinceMs
                    && (now - genericNotChargingSinceMs) >= GENERIC_NOT_CHARGING_SUSTAIN_MS) {
                genericNotChargingSinceMs = -1L;
                return PhoneFullKind.GENERIC_CHARGE_LIMIT;
            }
        } else {
            genericNotChargingSinceMs = -1L;
        }
        return null;
    }
}

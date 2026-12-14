package io.github.watchlink.notify;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class BatteryAlertPolicyTest {

    private static BatteryAlertPolicy.PhoneSample phoneSample(
            int level,
            int plugged,
            int status,
            boolean overheat,
            boolean bypass,
            boolean smartProtect,
            boolean regularLimitEnabled,
            int regularLimitLevel,
            boolean regularLimitActive,
            boolean chargeProtectActive,
            long elapsedMs) {
        return new BatteryAlertPolicy.PhoneSample(
                level, plugged, status, overheat, bypass, smartProtect,
                regularLimitEnabled, regularLimitLevel, regularLimitActive, chargeProtectActive, elapsedMs);
    }

    @Test
    public void explicitLimitPreventsAnEarlyGenericCapAndKeepsTheRealAlertArmed() {
        var policy = new BatteryAlertPolicy();
        assertNull(policy.onPhoneSample(phoneSample(83, 1, BatteryAlertPolicy.STATUS_CHARGING,
                false, false, false, true, 95, false, false, 1_000), true, false, 20));
        for (long time : new long[]{2_000, 22_000}) {
            assertNull(policy.onPhoneSample(phoneSample(84, 1, BatteryAlertPolicy.STATUS_NOT_CHARGING,
                    false, false, false, true, 95, false, false, time), true, false, 20));
            assertEquals(-1L, policy.pendingSustainCheckDelayMs(time));
        }
        assertNull(policy.onPhoneSample(phoneSample(94, 1, BatteryAlertPolicy.STATUS_CHARGING,
                false, false, false, true, 95, false, false, 23_000), true, false, 20));
        assertEquals(BatteryAlertPolicy.PhoneFullKind.COLOROS_CHARGE_LIMIT, policy.onPhoneSample(
                phoneSample(95, 1, BatteryAlertPolicy.STATUS_FULL,
                        false, false, false, true, 95, false, false, 24_000), true, false, 20).fullKind());
    }

    @Test
    public void switchingWatchesSeedsFreshChargeAndLowBaselinesWithoutResettingThePhone() {
        var p = new BatteryAlertPolicy();
        assertNull(p.onPhoneSample(phoneSample(21, 0, BatteryAlertPolicy.STATUS_DISCHARGING,
                false, false, false, false, -1, false, false, 100), false, true, 20));
        assertNull(p.onWatchSample("A", true, 75, true, 1000, true, true, 20, 80));
        assertNull(p.onWatchSample("B", true, 93, true, 2000, true, true, 20, 80));
        assertNull(p.onWatchSample("C", true, 15, false, 3000, true, true, 20, 80));
        assertNotNull(p.onPhoneSample(phoneSample(20, 0, BatteryAlertPolicy.STATUS_DISCHARGING,
                false, false, false, false, -1, false, false, 4000), false, true, 20));
    }

    @Test
    public void watchIdentityScopesNativeDedupAndPreservesSessionsOverDisconnect() {
        var p = new BatteryAlertPolicy();
        assertNull(p.onWatchSample("A", true, 99, true, 1000, true, false, 20, 100));
        p.markNativeWatchFullNotified("A", 1500);
        assertNull(p.onWatchSample("B", true, 99, true, 2000, true, false, 20, 100));
        p.markNativeWatchFullNotified("A", 2500);
        assertNull(p.onWatchSample("", false, -1, false, 2600, true, false, 20, 100));
        assertNotNull(p.onWatchSample("B", true, 100, true, 3000, true, false, 20, 100));
        assertNull(p.onWatchSample("B", true, 98, true, 4000, true, false, 20, 100));
        p.markNativeWatchFullNotified("B", 4500);
        assertNull(p.onWatchSample("B", true, 100, true, 5000, true, false, 20, 100));
    }

    @Test
    public void coldStartAtFullOrLowDoesNotSpam() {
        BatteryAlertPolicy policy = new BatteryAlertPolicy();
        assertNull(policy.onPhoneSample(
                phoneSample(100, 1, BatteryAlertPolicy.STATUS_FULL, false, false, false, false, 0, false, false, 1_000L),
                true, true, 20));
        assertNull(policy.onPhoneSample(
                phoneSample(100, 1, BatteryAlertPolicy.STATUS_FULL, false, false, false, false, 0, false, false, 5_000L),
                true, true, 20));

        BatteryAlertPolicy lowPolicy = new BatteryAlertPolicy();
        assertNull(lowPolicy.onPhoneSample(
                phoneSample(15, 0, BatteryAlertPolicy.STATUS_DISCHARGING, false, false, false, false, 0, false, false, 1_000L),
                true, true, 20));
        assertNull(lowPolicy.onPhoneSample(
                phoneSample(14, 0, BatteryAlertPolicy.STATUS_DISCHARGING, false, false, false, false, 0, false, false, 2_000L),
                true, true, 20));
    }

    @Test
    public void phoneStandardFullFiresOncePerPlugSession() {
        BatteryAlertPolicy policy = new BatteryAlertPolicy();
        // Seed unplugged at 95%.
        assertNull(policy.onPhoneSample(
                phoneSample(95, 0, BatteryAlertPolicy.STATUS_DISCHARGING, false, false, false, false, 0, false, false, 1_000L),
                true, false, 20));
        // Plug in at 95% charging.
        assertNull(policy.onPhoneSample(
                phoneSample(95, 1, BatteryAlertPolicy.STATUS_CHARGING, false, false, false, false, 0, false, false, 2_000L),
                true, false, 20));
        // Reach 100% while still STATUS_CHARGING (CV trickle phase) -> must wait for true full.
        assertNull(policy.onPhoneSample(
                phoneSample(100, 1, BatteryAlertPolicy.STATUS_CHARGING, false, false, false, false, 0, false, false, 2_500L),
                true, false, 20));

        // Transition to BATTERY_STATUS_FULL at 100% -> fires once.
        BatteryAlertPolicy.PhoneAlert alert = policy.onPhoneSample(
                phoneSample(100, 1, BatteryAlertPolicy.STATUS_FULL, false, false, false, false, 0, false, false, 3_000L),
                true, false, 20);
        assertNotNull(alert);
        assertTrue(alert.fullAlert());
        assertEquals(BatteryAlertPolicy.PhoneFullKind.STANDARD_100, alert.fullKind());
        assertEquals(100, alert.level());

        // Stays 100% -> no duplicate.
        assertNull(policy.onPhoneSample(
                phoneSample(100, 1, BatteryAlertPolicy.STATUS_FULL, false, false, false, false, 0, false, false, 4_000L),
                true, false, 20));

        // Unplug and replug at 98% -> 100% CHARGING still waits; 100% NOT_CHARGING sustained 20s fires fallback.
        assertNull(policy.onPhoneSample(
                phoneSample(98, 0, BatteryAlertPolicy.STATUS_DISCHARGING, false, false, false, false, 0, false, false, 5_000L),
                true, false, 20));
        assertNull(policy.onPhoneSample(
                phoneSample(98, 1, BatteryAlertPolicy.STATUS_CHARGING, false, false, false, false, 0, false, false, 6_000L),
                true, false, 20));
        assertNull(policy.onPhoneSample(
                phoneSample(100, 1, BatteryAlertPolicy.STATUS_CHARGING, false, false, false, false, 0, false, false, 7_000L),
                true, false, 20));
        assertNull(policy.onPhoneSample(
                phoneSample(100, 1, BatteryAlertPolicy.STATUS_NOT_CHARGING, false, false, false, false, 0, false, false, 10_000L),
                true, false, 20));
        assertTrue(policy.pendingSustainCheckDelayMs(10_000L) > 0L);
        assertNull(policy.onPhoneSample(
                phoneSample(100, 1, BatteryAlertPolicy.STATUS_NOT_CHARGING, false, false, false, false, 0, false, false, 25_000L),
                true, false, 20));
        BatteryAlertPolicy.PhoneAlert second = policy.onPhoneSample(
                phoneSample(100, 1, BatteryAlertPolicy.STATUS_NOT_CHARGING, false, false, false, false, 0, false, false, 30_000L),
                true, false, 20);
        assertNotNull(second);
        assertEquals(BatteryAlertPolicy.PhoneFullKind.STANDARD_100, second.fullKind());
        assertEquals(100, second.level());
    }

    @Test
    public void phoneDropFrom100To99NeverTriggersFullAlert() {
        // 1) Unplugged drop 100% -> 99% never fires.
        BatteryAlertPolicy unplugged = new BatteryAlertPolicy();
        assertNull(unplugged.onPhoneSample(
                phoneSample(100, 0, BatteryAlertPolicy.STATUS_DISCHARGING, false, false, false, false, 0, false, false, 1_000L),
                true, false, 20));
        assertNull(unplugged.onPhoneSample(
                phoneSample(99, 0, BatteryAlertPolicy.STATUS_DISCHARGING, false, false, false, false, 0, false, false, 2_000L),
                true, false, 20));

        // 2) Plugged in already at 100%, then drops 100% -> 99% while plugged -> must never fire.
        BatteryAlertPolicy pluggedAtFull = new BatteryAlertPolicy();
        assertNull(pluggedAtFull.onPhoneSample(
                phoneSample(100, 0, BatteryAlertPolicy.STATUS_DISCHARGING, false, false, false, false, 0, false, false, 1_000L),
                true, false, 20));
        assertNull(pluggedAtFull.onPhoneSample(
                phoneSample(100, 1, BatteryAlertPolicy.STATUS_FULL, false, false, false, false, 0, false, false, 2_000L),
                true, false, 20));
        assertNull(pluggedAtFull.onPhoneSample(
                phoneSample(99, 1, BatteryAlertPolicy.STATUS_NOT_CHARGING, false, false, false, false, 0, false, false, 3_000L),
                true, false, 20));
        assertNull(pluggedAtFull.onPhoneSample(
                phoneSample(99, 1, BatteryAlertPolicy.STATUS_NOT_CHARGING, false, false, false, false, 0, false, false, 30_000L),
                true, false, 20));
        assertNull(pluggedAtFull.onPhoneSample(
                phoneSample(99, 1, BatteryAlertPolicy.STATUS_FULL, false, false, false, false, 0, false, false, 35_000L),
                true, false, 20));
        assertNull(pluggedAtFull.onPhoneSample(
                phoneSample(100, 1, BatteryAlertPolicy.STATUS_FULL, false, false, false, false, 0, false, false, 40_000L),
                true, false, 20));

        // 3) Actively charged 95% -> 100% (trickle), then drops 100% -> 99% (stale STATUS_FULL / NOT_CHARGING / DISCHARGING) -> must never fire.
        BatteryAlertPolicy trickleDrop = new BatteryAlertPolicy();
        assertNull(trickleDrop.onPhoneSample(
                phoneSample(95, 1, BatteryAlertPolicy.STATUS_CHARGING, false, false, false, false, 0, false, false, 1_000L),
                true, false, 20));
        assertNull(trickleDrop.onPhoneSample(
                phoneSample(100, 1, BatteryAlertPolicy.STATUS_CHARGING, false, false, false, false, 0, false, false, 2_000L),
                true, false, 20));
        assertNull(trickleDrop.onPhoneSample(
                phoneSample(99, 1, BatteryAlertPolicy.STATUS_FULL, false, false, false, false, 0, false, false, 3_000L),
                true, false, 20));
        assertNull(trickleDrop.onPhoneSample(
                phoneSample(99, 1, BatteryAlertPolicy.STATUS_NOT_CHARGING, false, false, false, false, 0, false, false, 4_000L),
                true, false, 20));
        assertNull(trickleDrop.onPhoneSample(
                phoneSample(99, 1, BatteryAlertPolicy.STATUS_NOT_CHARGING, false, false, false, false, 0, false, false, 35_000L),
                true, false, 20));
        assertNull(trickleDrop.onPhoneSample(
                phoneSample(99, 1, BatteryAlertPolicy.STATUS_DISCHARGING, false, false, false, false, 0, false, false, 40_000L),
                true, false, 20));
        // Unplug during 100% trickle then drop to 99% -> must never fire.
        assertNull(trickleDrop.onPhoneSample(
                phoneSample(100, 0, BatteryAlertPolicy.STATUS_DISCHARGING, false, false, false, false, 0, false, false, 45_000L),
                true, false, 20));
        assertNull(trickleDrop.onPhoneSample(
                phoneSample(99, 0, BatteryAlertPolicy.STATUS_DISCHARGING, false, false, false, false, 0, false, false, 50_000L),
                true, false, 20));
    }

    @Test
    public void phoneFullRequiresActiveChargingInCurrentPlugSession() {
        BatteryAlertPolicy policy = new BatteryAlertPolicy();
        // Seed unplugged at 95%.
        assertNull(policy.onPhoneSample(
                phoneSample(95, 0, BatteryAlertPolicy.STATUS_DISCHARGING, false, false, false, false, 0, false, false, 1_000L),
                true, false, 20));
        // Plugged into weak/unpowered source reporting DISCHARGING/NOT_CHARGING without ever actively charging.
        assertNull(policy.onPhoneSample(
                phoneSample(95, 1, BatteryAlertPolicy.STATUS_DISCHARGING, false, false, false, false, 0, false, false, 2_000L),
                true, false, 20));
        assertNull(policy.onPhoneSample(
                phoneSample(100, 1, BatteryAlertPolicy.STATUS_DISCHARGING, false, false, false, false, 0, false, false, 3_000L),
                true, false, 20));
        assertNull(policy.onPhoneSample(
                phoneSample(100, 1, BatteryAlertPolicy.STATUS_FULL, false, false, false, false, 0, false, false, 4_000L),
                true, false, 20));
    }

    @Test
    public void colorosChargeLimitTreatsTargetCapAsFull() {
        BatteryAlertPolicy policy = new BatteryAlertPolicy();
        // Seed charging at 85% with ColorOS 90% charging limit enabled.
        assertNull(policy.onPhoneSample(
                phoneSample(85, 1, BatteryAlertPolicy.STATUS_CHARGING, false, false, false, true, 90, false, false, 1_000L),
                true, false, 20));
        // Reaches 90% while ColorOS is still actively topping off (STATUS_CHARGING) -> must wait!
        assertNull(policy.onPhoneSample(
                phoneSample(90, 1, BatteryAlertPolicy.STATUS_CHARGING, false, false, false, true, 90, true, true, 1_500L),
                true, false, 20));
        // Stops charging at 90% with regularLimitActive=true -> immediately fires COLOROS_CHARGE_LIMIT.
        BatteryAlertPolicy.PhoneAlert alert = policy.onPhoneSample(
                phoneSample(90, 1, BatteryAlertPolicy.STATUS_NOT_CHARGING, false, false, false, true, 90, true, true, 2_000L),
                true, false, 20);
        assertNotNull(alert);
        assertTrue(alert.fullAlert());
        assertEquals(BatteryAlertPolicy.PhoneFullKind.COLOROS_CHARGE_LIMIT, alert.fullKind());
        assertEquals(90, alert.level());

        // Subsequent updates at 90% do not re-fire.
        assertNull(policy.onPhoneSample(
                phoneSample(90, 1, BatteryAlertPolicy.STATUS_NOT_CHARGING, false, false, false, true, 90, true, true, 30_000L),
                true, false, 20));

        // Raising ColorOS limit from 90% -> 95% while plugged in resumes charging and fires at 95%.
        assertNull(policy.onPhoneSample(
                phoneSample(90, 1, BatteryAlertPolicy.STATUS_CHARGING, false, false, false, true, 95, false, false, 40_000L),
                true, false, 20));
        BatteryAlertPolicy.PhoneAlert raised = policy.onPhoneSample(
                phoneSample(95, 1, BatteryAlertPolicy.STATUS_NOT_CHARGING, false, false, false, true, 95, true, true, 50_000L),
                true, false, 20);
        assertNotNull(raised);
        assertEquals(BatteryAlertPolicy.PhoneFullKind.COLOROS_CHARGE_LIMIT, raised.fullKind());
        assertEquals(95, raised.level());
    }

    @Test
    public void colorosChargeLimitWaitsUntilChargingStopsThenFires() {
        BatteryAlertPolicy policy = new BatteryAlertPolicy();
        assertNull(policy.onPhoneSample(
                phoneSample(78, 1, BatteryAlertPolicy.STATUS_CHARGING, false, false, false, true, 80, false, false, 1_000L),
                true, false, 20));
        // Reaches 80% while still actively charging (even for > 60s or with protection flags already set) -> must NOT fire.
        assertNull(policy.onPhoneSample(
                phoneSample(80, 1, BatteryAlertPolicy.STATUS_CHARGING, false, false, false, true, 80, false, false, 10_000L),
                true, false, 20));
        assertTrue(policy.pendingSustainCheckDelayMs(10_000L) < 0L);
        assertNull(policy.onPhoneSample(
                phoneSample(80, 1, BatteryAlertPolicy.STATUS_CHARGING, false, false, false, true, 80, true, true, 90_000L),
                true, false, 20));
        assertTrue(policy.pendingSustainCheckDelayMs(90_000L) < 0L);

        // Once charging actually stops (STATUS_NOT_CHARGING without explicit protection flags) -> arms 15s sustain check.
        assertNull(policy.onPhoneSample(
                phoneSample(80, 1, BatteryAlertPolicy.STATUS_NOT_CHARGING, false, false, false, true, 80, false, false, 100_000L),
                true, false, 20));
        assertTrue(policy.pendingSustainCheckDelayMs(100_000L) > 0L);
        assertNull(policy.onPhoneSample(
                phoneSample(80, 1, BatteryAlertPolicy.STATUS_NOT_CHARGING, false, false, false, true, 80, false, false, 110_000L),
                true, false, 20));
        // At >= 15s of NOT_CHARGING -> fires COLOROS_CHARGE_LIMIT.
        BatteryAlertPolicy.PhoneAlert alert = policy.onPhoneSample(
                phoneSample(80, 1, BatteryAlertPolicy.STATUS_NOT_CHARGING, false, false, false, true, 80, false, false, 115_000L),
                true, false, 20);
        assertNotNull(alert);
        assertEquals(BatteryAlertPolicy.PhoneFullKind.COLOROS_CHARGE_LIMIT, alert.fullKind());
        assertEquals(80, alert.level());
    }

    @Test
    public void smartChargeProtectionBypassAndOverheatNeverTriggerFullAlert() {
        BatteryAlertPolicy policy = new BatteryAlertPolicy();
        assertNull(policy.onPhoneSample(
                phoneSample(75, 1, BatteryAlertPolicy.STATUS_CHARGING, false, false, false, false, 90, false, false, 1_000L),
                true, false, 20));

        // Overnight smart charge protection paused at 80% -> MUST NOT fire.
        assertNull(policy.onPhoneSample(
                phoneSample(80, 1, BatteryAlertPolicy.STATUS_NOT_CHARGING, false, false, true, false, 90, false, true, 5_000L),
                true, false, 20));
        assertNull(policy.onPhoneSample(
                phoneSample(80, 1, BatteryAlertPolicy.STATUS_NOT_CHARGING, false, false, true, false, 90, false, true, 60_000L),
                true, false, 20));

        // Bypass charging in game -> MUST NOT fire even at 90% with regular limit enabled.
        assertNull(policy.onPhoneSample(
                phoneSample(90, 1, BatteryAlertPolicy.STATUS_NOT_CHARGING, false, true, false, true, 90, true, true, 90_000L),
                true, false, 20));

        // Overheat -> MUST NOT fire.
        assertNull(policy.onPhoneSample(
                phoneSample(90, 1, BatteryAlertPolicy.STATUS_NOT_CHARGING, true, false, false, true, 90, true, true, 120_000L),
                true, false, 20));
    }

    @Test
    public void genericNotChargingAt80PlusFiresAfterSustainWindow() {
        BatteryAlertPolicy policy = new BatteryAlertPolicy();
        assertNull(policy.onPhoneSample(
                phoneSample(79, 1, BatteryAlertPolicy.STATUS_CHARGING, false, false, false, false, -1, false, false, 1_000L),
                true, false, 20));
        assertNull(policy.onPhoneSample(
                phoneSample(85, 1, BatteryAlertPolicy.STATUS_NOT_CHARGING, false, false, false, false, -1, false, false, 10_000L),
                true, false, 20));
        assertNull(policy.onPhoneSample(
                phoneSample(85, 1, BatteryAlertPolicy.STATUS_NOT_CHARGING, false, false, false, false, -1, false, false, 25_000L),
                true, false, 20));
        BatteryAlertPolicy.PhoneAlert alert = policy.onPhoneSample(
                phoneSample(85, 1, BatteryAlertPolicy.STATUS_NOT_CHARGING, false, false, false, false, -1, false, false, 30_000L),
                true, false, 20);
        assertNotNull(alert);
        assertEquals(BatteryAlertPolicy.PhoneFullKind.GENERIC_CHARGE_LIMIT, alert.fullKind());
        assertEquals(85, alert.level());
    }

    @Test
    public void phoneLowAlertUsesCustomThresholdAndPlusFiveHysteresis() {
        BatteryAlertPolicy policy = new BatteryAlertPolicy();
        assertNull(policy.onPhoneSample(
                phoneSample(35, 0, BatteryAlertPolicy.STATUS_DISCHARGING, false, false, false, false, 0, false, false, 1_000L),
                false, true, 30));

        // Drops to 30% -> fires low alert.
        BatteryAlertPolicy.PhoneAlert low = policy.onPhoneSample(
                phoneSample(30, 0, BatteryAlertPolicy.STATUS_DISCHARGING, false, false, false, false, 0, false, false, 2_000L),
                false, true, 30);
        assertNotNull(low);
        assertFalse(low.fullAlert());
        assertEquals(30, low.level());

        // Bounces to 34% (< 30 + 5) then back to 29% -> does not re-fire.
        assertNull(policy.onPhoneSample(
                phoneSample(34, 0, BatteryAlertPolicy.STATUS_DISCHARGING, false, false, false, false, 0, false, false, 3_000L),
                false, true, 30));
        assertNull(policy.onPhoneSample(
                phoneSample(29, 0, BatteryAlertPolicy.STATUS_DISCHARGING, false, false, false, false, 0, false, false, 4_000L),
                false, true, 30));

        // Recovers to 35% (>= 30 + 5), then drops back to 30% -> fires again.
        assertNull(policy.onPhoneSample(
                phoneSample(35, 0, BatteryAlertPolicy.STATUS_DISCHARGING, false, false, false, false, 0, false, false, 5_000L),
                false, true, 30));
        BatteryAlertPolicy.PhoneAlert lowAgain = policy.onPhoneSample(
                phoneSample(30, 0, BatteryAlertPolicy.STATUS_DISCHARGING, false, false, false, false, 0, false, false, 6_000L),
                false, true, 30);
        assertNotNull(lowAgain);
        assertFalse(lowAgain.fullAlert());
    }

    @Test
    public void watchFullFiresOnceAndDeduplicatesNativeAlert() {
        BatteryAlertPolicy policy = new BatteryAlertPolicy();
        // Seed charging at 90%.
        assertNull(policy.onWatchSample(true, 90, true, 1_000L, true, false, 20));
        BatteryAlertPolicy.WatchAlert full = policy.onWatchSample(true, 100, true, 2_000L, true, false, 20);
        assertNotNull(full);
        assertTrue(full.fullAlert());
        assertEquals(100, full.level());

        // Still 100% -> no duplicate.
        assertNull(policy.onWatchSample(true, 100, true, 3_000L, true, false, 20));

        // Take off charger, drops to 97%, put back on charger, native Health fires first -> suppressed!
        assertNull(policy.onWatchSample(true, 97, false, 4_000L, true, false, 20));
        assertNull(policy.onWatchSample(true, 97, true, 5_000L, true, false, 20));
        policy.markNativeWatchFullNotified(6_000L);
        assertNull(policy.onWatchSample(true, 100, true, 7_000L, true, false, 20));

        // Watch stops charging right as it hits 100% -> still fires WATCH_FULL once.
        BatteryAlertPolicy stopAtFull = new BatteryAlertPolicy();
        assertNull(stopAtFull.onWatchSample(true, 99, true, 1_000L, true, false, 20));
        BatteryAlertPolicy.WatchAlert stopFullAlert =
                stopAtFull.onWatchSample(true, 100, false, 2_000L, true, false, 20);
        assertNotNull(stopFullAlert);
        assertTrue(stopFullAlert.fullAlert());
        assertEquals(100, stopFullAlert.level());
    }

    @Test
    public void watchLowAlertSupportsRange1To80WithPlusFiveHysteresis() {
        BatteryAlertPolicy policy = new BatteryAlertPolicy();
        assertEquals(6, BatteryAlertPolicy.hysteresisResetLevel(1));
        assertEquals(85, BatteryAlertPolicy.hysteresisResetLevel(80));

        // Seed connected at 85% not charging.
        assertNull(policy.onWatchSample(true, 85, false, 1_000L, false, true, 80));
        BatteryAlertPolicy.WatchAlert low = policy.onWatchSample(true, 80, false, 2_000L, false, true, 80);
        assertNotNull(low);
        assertFalse(low.fullAlert());
        assertEquals(80, low.level());

        // Drops to 79 -> no duplicate.
        assertNull(policy.onWatchSample(true, 79, false, 3_000L, false, true, 80));
        // Plug in to charge -> resets; unplug at 78 -> fires again.
        assertNull(policy.onWatchSample(true, 79, true, 4_000L, false, true, 80));
        BatteryAlertPolicy.WatchAlert afterCharge = policy.onWatchSample(true, 78, false, 5_000L, false, true, 80);
        assertNotNull(afterCharge);
        assertEquals(78, afterCharge.level());
    }

    @Test
    public void customChargeTargetsFireAtOrAboveEveryAllowedThreshold() {
        for (int target = 60; target < 100; target++) {
            BatteryAlertPolicy policy = new BatteryAlertPolicy();
            assertNull(policy.onWatchSample(true, target - 1, true, 1000, true, true, 20, target));
            var alert = policy.onWatchSample(true, target, true, 2000, true, true, 20, target);
            assertNotNull(alert);
            assertTrue(alert.fullAlert());
            assertEquals(target, alert.chargeThreshold());
            assertEquals(target, alert.level());
        }
        BatteryAlertPolicy skippedPercentage = new BatteryAlertPolicy();
        assertNull(skippedPercentage.onWatchSample(true, 78, true, 1000, true, false, 20, 80));
        var alert = skippedPercentage.onWatchSample(true, 82, true, 2000, true, false, 20, 80);
        assertNotNull(alert);
        assertEquals(82, alert.level());
        assertEquals(80, alert.chargeThreshold());
    }

    @Test
    public void customChargeIsOncePerSessionDespiteDipsAndReconnect() {
        BatteryAlertPolicy policy = new BatteryAlertPolicy();
        assertNull(policy.onWatchSample(true, 70, true, 1000, true, false, 20, 80));
        assertNotNull(policy.onWatchSample(true, 80, true, 2000, true, false, 20, 80));
        assertNull(policy.onWatchSample(true, 77, true, 3000, true, false, 20, 80));
        assertNull(policy.onWatchSample(true, 80, true, 4000, true, false, 20, 80));
        assertNull(policy.onWatchSample(false, 0, false, 5000, true, false, 20, 80));
        assertNull(policy.onWatchSample(true, 82, true, 6000, true, false, 20, 80));
        assertNull(policy.onWatchSample(true, 70, false, 7000, true, false, 20, 80));
        assertNull(policy.onWatchSample(true, 79, true, 8000, true, false, 20, 80));
        assertNotNull(policy.onWatchSample(true, 80, true, 9000, true, false, 20, 80));
    }

    @Test
    public void customChargeSuppressesColdStartAndDisabledCrossing() {
        BatteryAlertPolicy policy = new BatteryAlertPolicy();
        assertNull(policy.onWatchSample(true, 85, true, 1000, true, false, 20, 80));
        assertNull(policy.onWatchSample(true, 79, true, 2000, true, false, 20, 80));
        assertNull(policy.onWatchSample(true, 80, true, 3000, true, false, 20, 80));
        policy.resetAll();
        assertNull(policy.onWatchSample(true, 79, true, 4000, false, false, 20, 80));
        assertNull(policy.onWatchSample(true, 80, true, 5000, false, false, 20, 80));
        assertNull(policy.onWatchSample(true, 81, true, 6000, true, false, 20, 80));
    }

    @Test
    public void customChargeRequiresChargingAndKeepsLowAlertIndependent() {
        BatteryAlertPolicy policy = new BatteryAlertPolicy();
        assertNull(policy.onWatchSample(true, 79, true, 1000, true, true, 20, 80));
        assertNull(policy.onWatchSample(true, 80, false, 2000, true, true, 20, 80));
        var low = policy.onWatchSample(true, 20, false, 3000, true, true, 20, 80);
        assertNotNull(low);
        assertFalse(low.fullAlert());
        // Changing charge settings must not re-arm an already sent low battery alert.
        assertNull(policy.onWatchSample(true, 19, false, 4000, true, true, 20, 90));
        assertNull(policy.onWatchSample(true, 80, true, 5000, true, true, 20, 90));
        assertNotNull(policy.onWatchSample(true, 90, true, 6000, true, true, 20, 90));
    }

    @Test
    public void changingChargeTargetSeedsBaselineWithoutRetroactiveNotification() {
        BatteryAlertPolicy policy = new BatteryAlertPolicy();
        assertNull(policy.onWatchSample(true, 85, true, 1000, true, false, 20, 100));
        assertNull(policy.onWatchSample(true, 85, true, 2000, true, false, 20, 80));
        assertNull(policy.onWatchSample(true, 86, true, 3000, true, false, 20, 80));
        assertNull(policy.onWatchSample(true, 86, true, 4000, true, false, 20, 90));
        assertNotNull(policy.onWatchSample(true, 90, true, 5000, true, false, 20, 90));
    }

    @Test
    public void explicitHundredKeepsStopAtFullNativeDedupAndRechargeBehavior() {
        BatteryAlertPolicy policy = new BatteryAlertPolicy();
        assertNull(policy.onWatchSample(true, 99, true, 1000, true, false, 20, 100));
        var full = policy.onWatchSample(true, 100, false, 2000, true, false, 20, 100);
        assertNotNull(full);
        assertEquals(100, full.chargeThreshold());
        assertNull(policy.onWatchSample(true, 98, true, 3000, true, false, 20, 100));
        policy.markNativeWatchFullNotified(4000);
        assertNull(policy.onWatchSample(true, 100, true, 5000, true, false, 20, 100));
        assertNull(policy.onWatchSample(true, 98, true, 65000, true, false, 20, 100));
        assertNotNull(policy.onWatchSample(true, 100, true, 66000, true, false, 20, 100));
    }
}

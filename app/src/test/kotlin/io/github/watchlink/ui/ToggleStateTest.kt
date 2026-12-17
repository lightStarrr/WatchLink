package io.github.watchlink.ui

import io.github.watchlink.healthsync.HealthSyncConfig
import io.github.watchlink.setup.HealthPurificationConfig
import io.github.watchlink.setup.ModuleScope
import io.github.watchlink.setup.SettingsSnapshot
import io.github.watchlink.setup.WatchLinkPrefs
import io.github.watchlink.validation.ClockHostControl
import io.github.watchlink.validation.HealthHostControl
import org.junit.Assert.*
import org.junit.Test

class ToggleStateTest {
    private val toggles = mapOf<String, (WatchLinkUiState) -> Boolean>(
        WatchLinkPrefs.KEY_ENABLED to { it.effectiveEnabled },
        WatchLinkPrefs.KEY_TIMER_ENABLED to { it.effectiveTimerEnabled },
        WatchLinkPrefs.KEY_TIMER_LIVE to { it.effectiveTimerLive },
        WatchLinkPrefs.KEY_TIMER_RESTART to { it.effectiveTimerRestart },
        WatchLinkPrefs.KEY_CALENDAR_ENABLED to { it.effectiveCalendarEnabled },
        WatchLinkPrefs.KEY_LIVE_WINDOW_ENABLED to { it.effectiveLiveWindowEnabled },
        WatchLinkPrefs.KEY_INDEPENDENT_DELIVERY to { it.effectiveIndependentDelivery },
        WatchLinkPrefs.KEY_GAME_FLASHBACK_ENABLED to { it.effectiveGameFlashbackEnabled },
        WatchLinkPrefs.KEY_NOTIFY_MUTE_DND_ENABLED to { it.effectiveNotifyMuteDndEnabled },
        WatchLinkPrefs.KEY_NOTIFY_SILENT_PUSH_ENABLED to { it.effectiveNotifySilentPushEnabled },
        WatchLinkPrefs.KEY_NOTIFY_SILENT_FOCUS_ENABLED to { it.effectiveNotifySilentFocusEnabled },
        WatchLinkPrefs.KEY_NOTIFY_SILENT_GAME_ENABLED to { it.effectiveNotifySilentGameEnabled },
        WatchLinkPrefs.KEY_WECHAT_SILENT_TAKEOVER_ENABLED to { it.effectiveWechatSilentTakeoverEnabled },
        HealthSyncConfig.ENABLED to { it.effectiveHealthSyncEnabled },
        WatchLinkPrefs.KEY_NOTIFY_REMOVAL_SYNC_ENABLED to { it.effectiveNotifyRemovalSyncEnabled },
        WatchLinkPrefs.KEY_NOTIFY_DISCONNECT_STAGE_ENABLED to { it.effectiveNotifyDisconnectStageEnabled },
        WatchLinkPrefs.KEY_NOTIFY_BURST_THROTTLE_ENABLED to { it.effectiveNotifyBurstThrottleEnabled },
        WatchLinkPrefs.KEY_BATTERY_PHONE_FULL_WATCH_ENABLED to { it.effectiveBatteryPhoneFullWatchEnabled },
        WatchLinkPrefs.KEY_BATTERY_PHONE_LOW_WATCH_ENABLED to { it.effectiveBatteryPhoneLowWatchEnabled },
        WatchLinkPrefs.KEY_BATTERY_WATCH_FULL_PHONE_ENABLED to { it.effectiveBatteryWatchFullPhoneEnabled },
        WatchLinkPrefs.KEY_BATTERY_WATCH_LOW_PHONE_ENABLED to { it.effectiveBatteryWatchLowPhoneEnabled },
        WatchLinkPrefs.KEY_SLEEP_AUTO_DND_ENABLED to { it.effectiveSleepAutoDndEnabled },
        WatchLinkPrefs.KEY_WAKE_EXIT_DND_ENABLED to { it.effectiveWakeExitDndEnabled },
        WatchLinkPrefs.KEY_SLEEP_PAUSE_MEDIA_ENABLED to { it.effectiveSleepPauseMediaEnabled },
        WatchLinkPrefs.KEY_SLEEP_STOP_VIDEO_ENABLED to { it.effectiveSleepStopVideoEnabled },
        WatchLinkPrefs.KEY_MYDEVICES_CARD_ENABLED to { it.effectiveMyDevicesCardEnabled },
        WatchLinkPrefs.KEY_WIFI_AUTO_SYNC_ENABLED to { it.effectiveWifiAutoEnabled },
        WatchLinkPrefs.KEY_RAW_COMMAND_DEBUG to { it.effectiveRawCommandDebugEnabled },
    ) + HealthPurificationConfig.SWITCH_KEYS.associateWith { key ->
        { state: WatchLinkUiState -> state.purification.enabled(key) }
    }

    private fun view(settings: SettingsSnapshot, available: Boolean = true): ModuleScope.View {
        val absent = ModuleScope.TargetRuntime.ABSENT
        return ModuleScope.View(available, "", "", 102,
            false, false, false, false, false,
            false, false, false, false, false,
            absent, absent, absent, absent, absent, absent,
            false, false, "IDLE", available,
            false, false, absent, settings)
    }

    @Test fun everyFeatureUsesItsOwnKeyAndTheSamePendingAndRollbackRules() {
        for ((key, checked) in toggles) {
            val saved = WatchLinkUiState(scope = view(SettingsSnapshot.read(mapOf(key to true))))
                .retainingConfirmedToggles()
            for ((other, read) in toggles) assertEquals(other, other == key, read(saved))
            val saving = saved.copy(pendingToggles = mapOf(key to false)).retainingConfirmedToggles()
            assertFalse(key, checked(saving))
            // Clearing a failed pending save restores the confirmed value, not the user's uncommitted choice.
            assertTrue(key, checked(saving.copy(pendingToggles = emptyMap())))
            val committed = saving.copy(scope = view(SettingsSnapshot.read(mapOf(key to false))),
                pendingToggles = emptyMap()).retainingConfirmedToggles()
            assertFalse(key, checked(committed))
        }
    }

    @Test fun allFeatureStatesSurviveUnavailableReadsAndRespectANewCompleteRead() {
        val enabled = SettingsSnapshot.read(toggles.keys.associateWith { true })
        val online = WatchLinkUiState(scope = view(enabled)).retainingConfirmedToggles()
        val disconnected = online.copy(scope = view(enabled, false)).retainingConfirmedToggles()
        for ((key, checked) in toggles) {
            assertTrue(key, checked(disconnected))
        }
        val cleared = disconnected.copy(scope = view(SettingsSnapshot.read(emptyMap<String, Boolean>())))
            .retainingConfirmedToggles()
        for ((key, checked) in toggles) assertFalse(key, checked(cleared))
    }

    @Test fun independentDeliveryCanBeRevokedEvenWhenTheLiveWindowIsOff() {
        val live = SettingsSnapshot.read(mapOf(WatchLinkPrefs.KEY_LIVE_WINDOW_ENABLED to true))
        val state = WatchLinkUiState(scope = view(live))
        assertFalse(state.effectiveIndependentDelivery)
        assertTrue(state.canToggleIndependentDelivery)
        assertFalse(state.copy(liveWindowSaving = true).canToggleIndependentDelivery)
        assertFalse(state.copy(scope = view(live, false)).canToggleIndependentDelivery)
        val paused = state.copy(scope = view(SettingsSnapshot.read(
            mapOf(WatchLinkPrefs.KEY_INDEPENDENT_DELIVERY to true))))
        assertFalse(paused.effectiveLiveWindowEnabled)
        assertTrue(paused.canToggleIndependentDelivery)
        assertFalse(state.copy(scope = view(SettingsSnapshot.UNKNOWN)).canToggleIndependentDelivery)
    }

    @Test fun liveDiagnosticsKeepSkipReasonsWithoutAttributingThePreviousDispatch() {
        for ((reason, hint) in mapOf(
            "MASTER_DENIED" to "通知总开关", "APP_DENIED" to "对应应用", "ORIGIN_DENIED" to "发布通知",
            "ACCESS_UNAVAILABLE" to "未能读取", "QUIET" to "静音", "SUBMITTED" to "已提交",
            "PENDING_RETRY" to "重试",
        )) {
            val reply = HealthHostControl.Reply(
                true, true, false, true, true, true, "CACHE",
                "READY_SUPPORTED_ON", "NONE", "NONE", "IDLE", "NONE", "NONE",
                false, "UNKNOWN", false, 0, "NONE", "NONE", 0L,
                true, "SUPPORTED_LIVE_LEVEL", 0, reason, "UMS", "START_SERVICE", "IDLE",
            )
            val text = liveDiagnosticsText(reply)
            assertTrue(reason, text.contains("流体云") && text.contains(hint))
            if (reason != "SUBMITTED" && reason != "PENDING_RETRY") assertFalse(text.contains("原生服务自启"))
        }
    }

    @Test fun hostFallbackSurvivesTimeoutButNeverOverridesConfirmedRemoteSettings() {
        val host = ClockHostControl.Reply(true, true, "READY", true, true, "CACHE")
        val fallback = WatchLinkUiState(clockHost = host).retainingConfirmedToggles()
        assertTrue(fallback.effectiveEnabled)
        assertTrue(fallback.copy(clockHost = null).retainingConfirmedToggles().effectiveEnabled)
        assertTrue(fallback.copy(scope = view(SettingsSnapshot.read(emptyMap<String, Boolean>()))).effectiveEnabled)
        val disabled = fallback.copy(scope = view(SettingsSnapshot.read(mapOf(WatchLinkPrefs.KEY_ENABLED to false))))
        assertFalse(disabled.effectiveEnabled)
        assertFalse(disabled.copy(scope = view(disabled.scope!!.settings(), false)).effectiveEnabled)
    }

    @Test fun experimentalFeaturesKeepHealthSyncSettingsAndRequireFreshWechatOptIn() {
        val key = WatchLinkPrefs.KEY_WECHAT_SILENT_TAKEOVER_ENABLED
        val previous = SettingsSnapshot.read(mapOf("wechat_silent_takeover_enabled" to true,
            HealthSyncConfig.ENABLED to true, HealthSyncConfig.HEART to true))
        val state = WatchLinkUiState(scope = view(previous))
        assertTrue(state.effectiveHealthSyncEnabled)
        assertFalse(state.effectiveWechatSilentTakeoverEnabled)
        assertEquals(1, state.enabledFeatureCount)
        assertTrue(state.canToggleWechatSilentTakeover)
        assertFalse(state.copy(scope = view(previous, false)).canToggleWechatSilentTakeover)
        val saving = state.copy(wechatSilentTakeoverSaving = true, pendingToggles = mapOf(key to true))
        assertTrue(saving.effectiveWechatSilentTakeoverEnabled)
        assertFalse(saving.canToggleWechatSilentTakeover)
        assertEquals(2, saving.enabledFeatureCount)
        assertEquals(0, WatchLinkUiState().enabledFeatureCount)
    }

    @Test fun groupedPurificationSaveUsesTheSamePendingValuesWithoutTouchingOtherSwitches() {
        val values = toggles.keys.associateWith { true }
        val online = WatchLinkUiState(scope = view(SettingsSnapshot.read(values)))
        val pending = HealthPurificationConfig.OVERHEAD_KEYS.associateWith { false }
        val saving = online.copy(pendingToggles = pending).retainingConfirmedToggles()
        assertFalse(saving.purification.overheadAnyEnabled())
        assertTrue(saving.purification.releaseMain())
        assertTrue(saving.effectiveNotifyRemovalSyncEnabled)
        assertTrue(saving.copy(pendingToggles = emptyMap()).purification.overheadAllEnabled())
        val saved = saving.copy(scope = view(SettingsSnapshot.read(values + pending)),
            pendingToggles = emptyMap())
        assertFalse(saved.purification.overheadAnyEnabled())
        assertTrue(saved.effectiveNotifyRemovalSyncEnabled)
    }
}

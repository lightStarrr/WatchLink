package io.github.watchlink.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.watchlink.BuildConfig
import io.github.watchlink.alarm.probe.TargetProfile
import io.github.watchlink.healthsync.HealthSyncConfig
import io.github.watchlink.notify.DisconnectNotificationQueue
import io.github.watchlink.notify.SleepVideoStopPolicy
import io.github.watchlink.setup.HealthPurificationConfig
import io.github.watchlink.setup.ModuleScope
import io.github.watchlink.setup.WatchLinkPrefs
import io.github.watchlink.update.ReleaseUpdateModel
import io.github.watchlink.validation.CalendarHostControl
import io.github.watchlink.validation.ClockHostControl
import io.github.watchlink.validation.HealthHostControl
import io.github.watchlink.validation.HuaweiReminderService
import io.github.watchlink.wifi.WifiNetworkRecord
import java.text.DateFormat
import java.util.Date

internal data class WifiBulkItem(
    val key: String,
    val record: WifiNetworkRecord,
    val selected: Boolean,
    val status: String = "IDLE",
)

internal data class WifiBulkUiState(
    val loading: Boolean = false,
    val loadError: String? = null,
    val items: List<WifiBulkItem> = emptyList(),
    val forceResend: Boolean = false,
    val syncing: Boolean = false,
    val completedCount: Int = 0,
    val totalCount: Int = 0,
    val successCount: Int = 0,
    val summaryMessage: String? = null,
)

internal enum class AppUpdateStatus {
    IDLE,
    CHECKING,
    UP_TO_DATE,
    AVAILABLE,
    DOWNLOADING,
    READY_TO_INSTALL,
    ERROR,
}

internal data class AppUpdateUiState(
    val status: AppUpdateStatus = AppUpdateStatus.IDLE,
    val release: ReleaseUpdateModel.ReleaseInfo? = null,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = -1L,
    val activeMirror: String = "",
    val downloadedApkPath: String? = null,
    val errorMessage: String? = null,
)

internal data class WatchLinkUiState(
    val interfaceStyle: InterfaceStyle = InterfaceStyle.Default,
    val appearanceMode: AppearanceMode = AppearanceMode.SYSTEM,
    val clockHost: ClockHostControl.Reply? = null,
    val calendarHost: CalendarHostControl.Reply? = null,
    val healthHost: HealthHostControl.Reply? = null,
    val checks: HomeChecks? = null,
    val scope: ModuleScope.View? = null,
    val saving: Boolean = false,
    val timerSaving: Boolean = false,
    val calendarSaving: Boolean = false,
    val liveWindowSaving: Boolean = false,
    val gameFlashbackSaving: Boolean = false,
    val purificationSaving: Boolean = false,
    val notifyMuteDndSaving: Boolean = false,
    val notifySilentPushSaving: Boolean = false,
    val notifySilentFocusSaving: Boolean = false,
    val notifySilentGameSaving: Boolean = false,
    val wechatSilentTakeoverSaving: Boolean = false,
    val notifyRemovalSyncSaving: Boolean = false,
    val notifyDisconnectStageSaving: Boolean = false,
    val notifyBurstThrottleSaving: Boolean = false,
    val batteryPhoneFullWatchSaving: Boolean = false,
    val batteryPhoneLowWatchSaving: Boolean = false,
    val batteryWatchFullPhoneSaving: Boolean = false,
    val batteryWatchLowPhoneSaving: Boolean = false,
    val sleepAutoDndSaving: Boolean = false,
    val wakeExitDndSaving: Boolean = false,
    val sleepPauseMediaSaving: Boolean = false,
    val sleepStopVideoSaving: Boolean = false,
    val myDevicesCardSaving: Boolean = false,
    val wifiAutoSaving: Boolean = false,
    val rawCommandDebugSaving: Boolean = false,
    val wifiSyncingCurrent: Boolean = false,
    val reloading: Boolean = false,
    val testing: Boolean = false,
    val liveTesting: Boolean = false,
    val sharing: Boolean = false,
    val refreshing: Boolean = false,
    val readError: Boolean = false,
    val message: String? = null,
    val predictiveBackEnabled: Boolean = true,
    val pendingToggles: Map<String, Boolean> = emptyMap(),
    val confirmedHostToggles: Map<String, Boolean> = emptyMap(),
    val appUpdate: AppUpdateUiState = AppUpdateUiState(),
) {
    private fun hostToggle(key: String): Boolean? = when (key) {
        WatchLinkPrefs.KEY_ENABLED -> clockHost?.takeIf { it.reachable() }?.enabled() ?: healthHost?.takeIf { it.reachable() }?.enabled()
        WatchLinkPrefs.KEY_CALENDAR_ENABLED -> calendarHost?.takeIf { it.reachable() }?.enabled() ?: healthHost?.takeIf { it.reachable() }?.calendarEnabled()
        WatchLinkPrefs.KEY_LIVE_WINDOW_ENABLED -> healthHost?.takeIf { it.reachable() }?.liveWindowEnabled()
        WatchLinkPrefs.KEY_GAME_FLASHBACK_ENABLED -> healthHost?.takeIf { it.reachable() }?.gameFlashbackEnabled()
        WatchLinkPrefs.KEY_NOTIFY_MUTE_DND_ENABLED -> healthHost?.takeIf { it.reachable() }?.notifyMuteDndEnabled()
        WatchLinkPrefs.KEY_NOTIFY_SILENT_PUSH_ENABLED -> healthHost?.takeIf { it.reachable() }?.notifySilentPushEnabled()
        WatchLinkPrefs.KEY_NOTIFY_SILENT_FOCUS_ENABLED -> healthHost?.takeIf { it.reachable() }?.notifySilentFocusEnabled()
        WatchLinkPrefs.KEY_NOTIFY_SILENT_GAME_ENABLED -> healthHost?.takeIf { it.reachable() }?.notifySilentGameEnabled()
        WatchLinkPrefs.KEY_NOTIFY_DISCONNECT_STAGE_ENABLED -> healthHost?.takeIf { it.reachable() }?.notifyDisconnectStageEnabled()
        WatchLinkPrefs.KEY_NOTIFY_BURST_THROTTLE_ENABLED -> healthHost?.takeIf { it.reachable() }?.notifyBurstThrottleEnabled()
        WatchLinkPrefs.KEY_BATTERY_PHONE_FULL_WATCH_ENABLED -> healthHost?.takeIf { it.reachable() }?.batteryPhoneFullWatchEnabled()
        WatchLinkPrefs.KEY_BATTERY_PHONE_LOW_WATCH_ENABLED -> healthHost?.takeIf { it.reachable() }?.batteryPhoneLowWatchEnabled()
        WatchLinkPrefs.KEY_BATTERY_WATCH_FULL_PHONE_ENABLED -> healthHost?.takeIf { it.reachable() }?.batteryWatchFullPhoneEnabled()
        WatchLinkPrefs.KEY_BATTERY_WATCH_LOW_PHONE_ENABLED -> healthHost?.takeIf { it.reachable() }?.batteryWatchLowPhoneEnabled()
        WatchLinkPrefs.KEY_SLEEP_AUTO_DND_ENABLED -> healthHost?.takeIf { it.reachable() }?.sleepAutoDndEnabled()
        WatchLinkPrefs.KEY_WAKE_EXIT_DND_ENABLED -> healthHost?.takeIf { it.reachable() }?.wakeExitDndEnabled()
        WatchLinkPrefs.KEY_SLEEP_PAUSE_MEDIA_ENABLED -> healthHost?.takeIf { it.reachable() }?.sleepPauseMediaEnabled()
        WatchLinkPrefs.KEY_SLEEP_STOP_VIDEO_ENABLED -> healthHost?.takeIf { it.reachable() }?.sleepStopVideoEnabled()
        WatchLinkPrefs.KEY_MYDEVICES_CARD_ENABLED -> healthHost?.takeIf { it.reachable() }?.myDevicesCardEnabled()
        WatchLinkPrefs.KEY_WIFI_AUTO_SYNC_ENABLED -> healthHost?.takeIf { it.reachable() }?.wifiAutoSyncEnabled()
        WatchLinkPrefs.KEY_RAW_COMMAND_DEBUG -> healthHost?.takeIf { it.reachable() }?.rawCommandDebugEnabled()
        else -> null
    }

    private fun confirmedToggle(key: String): Boolean? {
        val remote = scope?.settings()?.toggle(key)
        return remote ?: hostToggle(key) ?: confirmedHostToggles[key]
    }

    private fun toggle(key: String): Boolean = pendingToggles[key] ?: confirmedToggle(key) ?: false

    // Remote values live in the immutable scope snapshot. Cache only confirmed host fallbacks,
    // so a host timeout does not reset its switches or turn pending choices into saved values.
    fun retainingConfirmedToggles(): WatchLinkUiState {
        val values = confirmedHostToggles.toMutableMap()
        for (key in hostToggleKeys) hostToggle(key)?.let { values[key] = it }
        return copy(confirmedHostToggles = values.toMap())
    }

    private companion object {
        val hostToggleKeys = listOf(
            WatchLinkPrefs.KEY_ENABLED,
            WatchLinkPrefs.KEY_CALENDAR_ENABLED,
            WatchLinkPrefs.KEY_LIVE_WINDOW_ENABLED,
            WatchLinkPrefs.KEY_GAME_FLASHBACK_ENABLED,
            WatchLinkPrefs.KEY_NOTIFY_MUTE_DND_ENABLED,
            WatchLinkPrefs.KEY_NOTIFY_SILENT_PUSH_ENABLED,
            WatchLinkPrefs.KEY_NOTIFY_SILENT_FOCUS_ENABLED,
            WatchLinkPrefs.KEY_NOTIFY_SILENT_GAME_ENABLED,
            WatchLinkPrefs.KEY_NOTIFY_DISCONNECT_STAGE_ENABLED,
            WatchLinkPrefs.KEY_NOTIFY_BURST_THROTTLE_ENABLED,
            WatchLinkPrefs.KEY_BATTERY_PHONE_FULL_WATCH_ENABLED,
            WatchLinkPrefs.KEY_BATTERY_PHONE_LOW_WATCH_ENABLED,
            WatchLinkPrefs.KEY_BATTERY_WATCH_FULL_PHONE_ENABLED,
            WatchLinkPrefs.KEY_BATTERY_WATCH_LOW_PHONE_ENABLED,
            WatchLinkPrefs.KEY_SLEEP_AUTO_DND_ENABLED,
            WatchLinkPrefs.KEY_WAKE_EXIT_DND_ENABLED,
            WatchLinkPrefs.KEY_SLEEP_PAUSE_MEDIA_ENABLED,
            WatchLinkPrefs.KEY_SLEEP_STOP_VIDEO_ENABLED,
            WatchLinkPrefs.KEY_MYDEVICES_CARD_ENABLED,
            WatchLinkPrefs.KEY_WIFI_AUTO_SYNC_ENABLED,
            WatchLinkPrefs.KEY_RAW_COMMAND_DEBUG,
        )
    }

    private val canWriteHealth: Boolean
        get() = scope?.remotePrefsSupported() == true || healthHost?.reachable() == true

    val effectiveEnabled: Boolean
        get() = toggle(WatchLinkPrefs.KEY_ENABLED)

    val canToggle: Boolean
        get() = scope?.remotePrefsSupported() == true
            || clockHost?.reachable() == true
            || healthHost?.reachable() == true

    val effectiveTimerEnabled: Boolean
        get() = toggle(WatchLinkPrefs.KEY_TIMER_ENABLED)

    val effectiveTimerLive: Boolean
        get() = toggle(WatchLinkPrefs.KEY_TIMER_LIVE)

    val effectiveTimerRestart: Boolean
        get() = toggle(WatchLinkPrefs.KEY_TIMER_RESTART)

    val effectiveCalendarEnabled: Boolean
        get() = toggle(WatchLinkPrefs.KEY_CALENDAR_ENABLED)

    val canToggleCalendar: Boolean
        get() = scope?.remotePrefsSupported() == true
            || calendarHost?.reachable() == true
            || healthHost?.reachable() == true

    val effectiveLiveWindowEnabled: Boolean
        get() = toggle(WatchLinkPrefs.KEY_LIVE_WINDOW_ENABLED)

    val canToggleLiveWindow: Boolean
        get() = canWriteHealth

    val effectiveIndependentDelivery: Boolean
        get() = toggle(WatchLinkPrefs.KEY_INDEPENDENT_DELIVERY)

    val canToggleIndependentDelivery: Boolean
        get() = scope?.remotePrefsSupported() == true && !liveWindowSaving &&
            (effectiveLiveWindowEnabled || effectiveIndependentDelivery)

    val effectiveGameFlashbackEnabled: Boolean
        get() = toggle(WatchLinkPrefs.KEY_GAME_FLASHBACK_ENABLED)

    val effectiveGameFlashbackLeadSec: Int
        get() = scope?.remoteGameFlashbackLeadSec()
            ?: healthHost?.takeIf { it.reachable() }?.gameFlashbackLeadSec()
            ?: WatchLinkPrefs.DEFAULT_GAME_FLASHBACK_LEAD_SEC

    val canToggleGameFlashback: Boolean
        get() = canWriteHealth

    val effectiveNotifyMuteDndEnabled: Boolean
        get() = toggle(WatchLinkPrefs.KEY_NOTIFY_MUTE_DND_ENABLED)

    val canToggleNotifyMuteDnd: Boolean
        get() = canWriteHealth

    val effectiveNotifySilentPushEnabled: Boolean
        get() = toggle(WatchLinkPrefs.KEY_NOTIFY_SILENT_PUSH_ENABLED)

    val canToggleNotifySilentPush: Boolean
        get() = canWriteHealth

    val effectiveNotifySilentFocusEnabled: Boolean
        get() = toggle(WatchLinkPrefs.KEY_NOTIFY_SILENT_FOCUS_ENABLED)

    val canToggleNotifySilentFocus: Boolean
        get() = canWriteHealth

    val effectiveWechatSilentTakeoverEnabled: Boolean
        get() = toggle(WatchLinkPrefs.KEY_WECHAT_SILENT_TAKEOVER_ENABLED)

    val canToggleWechatSilentTakeover: Boolean
        get() = scope?.remotePrefsSupported() == true && !wechatSilentTakeoverSaving

    val effectiveHealthSyncEnabled: Boolean
        get() = toggle(HealthSyncConfig.ENABLED)

    val effectiveNotifySilentGameEnabled: Boolean
        get() = toggle(WatchLinkPrefs.KEY_NOTIFY_SILENT_GAME_ENABLED)

    val canToggleNotifySilentGame: Boolean
        get() = canWriteHealth

    val effectiveNotifyDisconnectStageEnabled: Boolean
        get() = toggle(WatchLinkPrefs.KEY_NOTIFY_DISCONNECT_STAGE_ENABLED)

    val canToggleNotifyDisconnectStage: Boolean
        get() = canWriteHealth

    val effectiveNotifyBurstThrottleEnabled: Boolean
        get() = toggle(WatchLinkPrefs.KEY_NOTIFY_BURST_THROTTLE_ENABLED)

    val effectiveNotifyBurstThrottleSec: Int
        get() = scope?.remoteNotifyBurstThrottleSec()
            ?: healthHost?.takeIf { it.reachable() }?.notifyBurstThrottleSec()
            ?: WatchLinkPrefs.DEFAULT_NOTIFY_BURST_THROTTLE_SEC

    val canToggleNotifyBurstThrottle: Boolean
        get() = canWriteHealth

    val effectiveBatteryPhoneFullWatchEnabled: Boolean
        get() = toggle(WatchLinkPrefs.KEY_BATTERY_PHONE_FULL_WATCH_ENABLED)

    val canToggleBatteryPhoneFullWatch: Boolean
        get() = canWriteHealth

    val effectiveBatteryPhoneLowWatchEnabled: Boolean
        get() = toggle(WatchLinkPrefs.KEY_BATTERY_PHONE_LOW_WATCH_ENABLED)

    val effectiveBatteryPhoneLowThreshold: Int
        get() = scope?.remoteBatteryPhoneLowThreshold()
            ?: healthHost?.takeIf { it.reachable() }?.batteryPhoneLowThreshold()
            ?: WatchLinkPrefs.DEFAULT_BATTERY_LOW_THRESHOLD

    val canToggleBatteryPhoneLowWatch: Boolean
        get() = canWriteHealth

    val effectiveBatteryWatchFullPhoneEnabled: Boolean
        get() = toggle(WatchLinkPrefs.KEY_BATTERY_WATCH_FULL_PHONE_ENABLED)

    val canToggleBatteryWatchFullPhone: Boolean
        get() = canWriteHealth

    val effectiveBatteryWatchLowPhoneEnabled: Boolean
        get() = toggle(WatchLinkPrefs.KEY_BATTERY_WATCH_LOW_PHONE_ENABLED)

    val effectiveBatteryWatchLowThreshold: Int
        get() = scope?.remoteBatteryWatchLowThreshold()
            ?: healthHost?.takeIf { it.reachable() }?.batteryWatchLowThreshold()
            ?: WatchLinkPrefs.DEFAULT_BATTERY_LOW_THRESHOLD

    val effectiveBatteryWatchChargeThreshold: Int
        get() = scope?.remoteBatteryWatchChargeThreshold()
            ?: healthHost?.takeIf { it.reachable() }?.batteryWatchChargeThreshold()
            ?: WatchLinkPrefs.DEFAULT_BATTERY_CHARGE_THRESHOLD

    val canToggleBatteryWatchLowPhone: Boolean
        get() = canWriteHealth

    val effectiveSleepAutoDndEnabled: Boolean
        get() = toggle(WatchLinkPrefs.KEY_SLEEP_AUTO_DND_ENABLED)

    val canToggleSleepAutoDnd: Boolean
        get() = canWriteHealth

    val effectiveWakeExitDndEnabled: Boolean
        get() = toggle(WatchLinkPrefs.KEY_WAKE_EXIT_DND_ENABLED)

    val canToggleWakeExitDnd: Boolean
        get() = canWriteHealth

    val effectiveSleepPauseMediaEnabled: Boolean
        get() = toggle(WatchLinkPrefs.KEY_SLEEP_PAUSE_MEDIA_ENABLED)

    val canToggleSleepPauseMedia: Boolean
        get() = canWriteHealth

    val effectiveSleepStopVideoEnabled: Boolean
        get() = toggle(WatchLinkPrefs.KEY_SLEEP_STOP_VIDEO_ENABLED)

    val effectiveSleepStopVideoCustomPkgs: String
        get() = scope?.remoteSleepStopVideoCustomPkgs()
            ?: healthHost?.takeIf { it.reachable() }?.sleepStopVideoCustomPkgs()
            ?: ""

    val canToggleSleepStopVideo: Boolean
        get() = canWriteHealth

    val effectiveMyDevicesCardEnabled: Boolean
        get() = toggle(WatchLinkPrefs.KEY_MYDEVICES_CARD_ENABLED)

    val effectiveMyDevicesTapTarget: String
        get() = scope?.remoteMyDevicesTapTarget()
            ?: healthHost?.takeIf { it.reachable() }?.myDevicesTapTarget()
            ?: WatchLinkPrefs.TAP_TARGET_HEALTH

    val canToggleMyDevicesCard: Boolean
        get() = canWriteHealth

    val effectiveWifiAutoEnabled: Boolean
        get() = toggle(WatchLinkPrefs.KEY_WIFI_AUTO_SYNC_ENABLED)

    val canToggleWifiAuto: Boolean
        get() = canWriteHealth

    val effectiveRawCommandDebugEnabled: Boolean
        get() = toggle(WatchLinkPrefs.KEY_RAW_COMMAND_DEBUG)

    val canToggleRawCommandDebug: Boolean
        get() = canWriteHealth

    val effectiveNotifyRemovalSyncEnabled: Boolean
        get() = toggle(WatchLinkPrefs.KEY_NOTIFY_REMOVAL_SYNC_ENABLED)

    val canToggleNotifyRemovalSync: Boolean
        get() = scope?.remotePrefsSupported() == true && !notifyRemovalSyncSaving

    val purification: HealthPurificationConfig
        get() {
            val config = scope?.settings()?.purification() ?: HealthPurificationConfig.DEFAULT
            return HealthPurificationConfig(
                toggle(HealthPurificationConfig.RELEASE_MAIN),
                toggle(HealthPurificationConfig.DISABLE_MONITORS),
                toggle(HealthPurificationConfig.DISABLE_TELEMETRY),
                toggle(HealthPurificationConfig.THROTTLE_PERIODIC),
                toggle(HealthPurificationConfig.TRIM_STARTUP_SDKS),
                toggle(HealthPurificationConfig.RELEASE_ON_TASK_REMOVED),
                config.cloudHours(), config.tokenHours(),
            )
        }

    val enabledFeatureCount: Int
        get() = listOf(
            effectiveEnabled,
            effectiveTimerEnabled,
            effectiveCalendarEnabled,
            effectiveLiveWindowEnabled,
            effectiveGameFlashbackEnabled,
            effectiveNotifyMuteDndEnabled,
            effectiveNotifySilentPushEnabled,
            effectiveNotifySilentFocusEnabled,
            effectiveNotifySilentGameEnabled,
            effectiveWechatSilentTakeoverEnabled,
            effectiveHealthSyncEnabled,
            effectiveNotifyRemovalSyncEnabled,
            effectiveNotifyDisconnectStageEnabled,
            effectiveNotifyBurstThrottleEnabled,
            effectiveBatteryPhoneFullWatchEnabled,
            effectiveBatteryPhoneLowWatchEnabled,
            effectiveBatteryWatchFullPhoneEnabled,
            effectiveBatteryWatchLowPhoneEnabled,
            effectiveSleepAutoDndEnabled,
            effectiveWakeExitDndEnabled,
            effectiveSleepPauseMediaEnabled,
            effectiveSleepStopVideoEnabled,
            effectiveMyDevicesCardEnabled,
            effectiveWifiAutoEnabled,
        ).count { it } + purification.uiEnabledCount()
}

internal enum class WatchLinkPage(val title: String) {
    HOME("WatchLink"),
    REMINDERS("提醒同步"),
    LIVE("实况窗"),
    PURIFICATION("运动健康净化"),
    NOTIFICATIONS("通知管理"),
    SLEEP("入睡联动"),
    HEALTH_SYNC("健康数据同步"),
    BATTERY("电量提醒"),
    MY_DEVICES("设备与网络"),
    WIFI("设备与网络"), // Retain the old route for activities restored after an update.
    WIFI_SYNC("批量同步 Wi-Fi"),
    DIAGNOSTICS("状态与诊断"),
    COMPATIBILITY("通道与兼容详情"),
    ABOUT("关于与更新"),
    GUIDE("使用说明"),
    APPEARANCE("外观与交互"),
}

@Composable
internal fun WatchLinkScreen(
    page: WatchLinkPage,
    state: WatchLinkUiState,
    onOpenPage: (WatchLinkPage) -> Unit,
    onBack: () -> Unit,
    onEnable: (Boolean) -> Unit,
    onCalendarEnable: (Boolean) -> Unit,
    onTimerOption: (String, Boolean) -> Unit,
    onLiveWindowEnable: (Boolean) -> Unit,
    onIndependentDeliveryEnable: (Boolean) -> Unit,
    onGameFlashbackEnable: (Boolean) -> Unit,
    onGameFlashbackLeadSec: (Int) -> Unit,
    onPurificationSwitches: (List<String>, Boolean) -> Unit,
    onPurificationHours: (String, Int) -> Unit,
    onNotifyMuteDndEnable: (Boolean) -> Unit,
    onNotifySilentPushEnable: (Boolean) -> Unit,
    onNotifySilentFocusEnable: (Boolean) -> Unit,
    onNotifySilentGameEnable: (Boolean) -> Unit,
    onWechatSilentTakeoverEnable: (Boolean) -> Unit,
    onNotifyRemovalSyncEnable: (Boolean) -> Unit,
    onNotifyDisconnectStageEnable: (Boolean) -> Unit,
    onNotifyBurstThrottleEnable: (Boolean) -> Unit,
    onNotifyBurstThrottleSec: (Int) -> Unit,
    onBatteryPhoneFullWatchEnable: (Boolean) -> Unit,
    onBatteryPhoneLowWatchEnable: (Boolean) -> Unit,
    onBatteryPhoneLowThreshold: (Int) -> Unit,
    onBatteryWatchFullPhoneEnable: (Boolean) -> Unit,
    onBatteryWatchLowPhoneEnable: (Boolean) -> Unit,
    onBatteryWatchLowThreshold: (Int) -> Unit,
    onBatteryWatchChargeThreshold: (Int) -> Unit,
    onSleepAutoDndEnable: (Boolean) -> Unit,
    onWakeExitDndEnable: (Boolean) -> Unit,
    onSleepPauseMediaEnable: (Boolean) -> Unit,
    onSleepStopVideoEnable: (Boolean) -> Unit,
    onSleepStopVideoCustomPkgs: (String) -> Unit,
    onMyDevicesCardEnable: (Boolean) -> Unit,
    onMyDevicesTapTarget: (String) -> Unit,
    onMyDevicesControlOption: (String, Boolean) -> Unit,
    onOpenDndAccessSettings: () -> Unit,
    onOpenWriteSettingsAccess: () -> Unit,
    onWifiAutoEnable: (Boolean) -> Unit,
    onRawCommandDebugEnable: (Boolean) -> Unit,
    onDismissMessage: () -> Unit,
    onClock: () -> Unit,
    onCalendar: () -> Unit,
    onHealth: () -> Unit,
    onRequestScope: () -> Unit,
    onRequestHostScope: (TargetProfile) -> Unit,
    onRequestAllScopes: () -> Unit,
    onRequestCalendarScope: () -> Unit,
    onRequestUmsScope: () -> Unit,
    onRequestWirelessScope: () -> Unit,
    onRequestMyDevicesScope: () -> Unit,
    onSyncCurrentWifi: () -> Unit,
    wifiBulkSession: WifiBulkSession?,
    onHotReload: (Boolean) -> Unit,
    onRefresh: () -> Unit,
    onHealthDownload: () -> Unit,
    onCoolapk: () -> Unit,
    onGitHub: () -> Unit,
    onCheckUpdate: () -> Unit,
    onDownloadInstallUpdate: () -> Unit,
    onCancelUpdateDownload: () -> Unit,
    onOpenReleasePage: () -> Unit,
    onStartTest: () -> Unit,
    onCancelTest: () -> Unit,
    onStartLiveTest: () -> Unit,
    onCancelLiveTest: () -> Unit,
    onShare: () -> Unit,
    onPredictiveBackEnable: (Boolean) -> Unit,
    onInterfaceStyleChange: (InterfaceStyle) -> Unit,
    onAppearanceModeChange: (AppearanceMode) -> Unit,
) {
    InterfaceTheme(state.interfaceStyle, state.appearanceMode) {
        val scroll = rememberLazyListState()
        InterfaceScaffold(
            title = page.title,
            home = page == WatchLinkPage.HOME,
            navigationIcon = { IconButton(onClick = onBack) { Icon(Back, "返回") } },
        ) { insets, scrollModifier ->
            Box(Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets)) {
                Column(Modifier.align(Alignment.TopCenter).widthIn(max = 720.dp).fillMaxSize()) {
                    var lastBanner by remember { mutableStateOf<String?>(null) }
                    val currentMsg = state.message
                    if (currentMsg != null) lastBanner = currentMsg
                    ExpandableSection(visible = currentMsg != null) {
                        lastBanner?.let { message ->
                            Box(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp)) {
                                Card(Modifier.fillMaxWidth()) {
                                    BasicComponent(title = message, endActions = { TextButton("知道了", onDismissMessage) })
                                }
                            }
                        }
                    }
                    LazyColumn(
                        modifier = Modifier.weight(1f).fillMaxWidth()
                            .then(scrollModifier),
                        state = scroll,
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        when (page) {
                            WatchLinkPage.APPEARANCE -> {
                                item("appearance-title") { SectionTitle("界面风格") }
                                appearancePage(state.interfaceStyle, onInterfaceStyleChange, state.appearanceMode, onAppearanceModeChange)
                                item("watch-card-image-title") { SectionTitle("自定义手表卡片图") }
                                item("watch-card-image") {
                                    WatchImageSettings(state.scope?.remotePrefsSupported() == true,
                                        state.scope?.settings()?.string(io.github.watchlink.appearance.WatchImageConfig.KEY))
                                }
                                item("interaction-title") { SectionTitle("交互") }
                                item("interaction-card") {
                                    Card(Modifier.fillMaxWidth()) {
                                        SwitchRow("预测性返回手势", "侧滑返回时实时预览上一页与桌面，关闭则使用经典返回",
                                            state.predictiveBackEnabled, true, onPredictiveBackEnable)
                                    }
                                }
                            }
                            WatchLinkPage.HOME -> homePage(state, onOpenPage)
                            WatchLinkPage.HEALTH_SYNC -> healthSyncPage(state, onRefresh)
                            WatchLinkPage.REMINDERS -> remindersPage(
                                state = state,
                                onEnable = onEnable,
                                onTimerOption = onTimerOption,
                                onCalendarEnable = onCalendarEnable,
                                onRequestCalendarScope = onRequestCalendarScope,
                                onOpenCalendar = onCalendar,
                                onRefresh = onRefresh,
                            )
                            WatchLinkPage.PURIFICATION -> purificationPage(state, onPurificationSwitches, onPurificationHours)
                            WatchLinkPage.LIVE -> livePage(
                                state = state,
                                onLiveWindowEnable = onLiveWindowEnable,
                                onIndependentDeliveryEnable = onIndependentDeliveryEnable,
                                onGameFlashbackEnable = onGameFlashbackEnable,
                                onGameFlashbackLeadSec = onGameFlashbackLeadSec,
                                onRequestUmsScope = onRequestUmsScope,
                            )
                            WatchLinkPage.NOTIFICATIONS -> notificationsPage(
                                state = state,
                                onNotifyMuteDndEnable = onNotifyMuteDndEnable,
                                onNotifySilentPushEnable = onNotifySilentPushEnable,
                                onNotifySilentFocusEnable = onNotifySilentFocusEnable,
                                onNotifySilentGameEnable = onNotifySilentGameEnable,
                                onNotifyRemovalSyncEnable = onNotifyRemovalSyncEnable,
                                onNotifyDisconnectStageEnable = onNotifyDisconnectStageEnable,
                                onNotifyBurstThrottleEnable = onNotifyBurstThrottleEnable,
                                onNotifyBurstThrottleSec = onNotifyBurstThrottleSec,
                            )
                            WatchLinkPage.SLEEP -> sleepPage(
                                state = state,
                                onSleepAutoDndEnable = onSleepAutoDndEnable,
                                onWakeExitDndEnable = onWakeExitDndEnable,
                                onSleepPauseMediaEnable = onSleepPauseMediaEnable,
                                onSleepStopVideoEnable = onSleepStopVideoEnable,
                                onSleepStopVideoCustomPkgs = onSleepStopVideoCustomPkgs,
                                onOpenDndAccessSettings = onOpenDndAccessSettings,
                                onOpenWriteSettingsAccess = onOpenWriteSettingsAccess,
                            )
                            WatchLinkPage.BATTERY -> batteryPage(
                                state = state,
                                onBatteryPhoneFullWatchEnable = onBatteryPhoneFullWatchEnable,
                                onBatteryPhoneLowWatchEnable = onBatteryPhoneLowWatchEnable,
                                onBatteryPhoneLowThreshold = onBatteryPhoneLowThreshold,
                                onBatteryWatchFullPhoneEnable = onBatteryWatchFullPhoneEnable,
                                onBatteryWatchLowPhoneEnable = onBatteryWatchLowPhoneEnable,
                                onBatteryWatchLowThreshold = onBatteryWatchLowThreshold,
                                onBatteryWatchChargeThreshold = onBatteryWatchChargeThreshold,
                            )
                            WatchLinkPage.MY_DEVICES, WatchLinkPage.WIFI -> {
                                myDevicesPage(state, onMyDevicesCardEnable, onRequestMyDevicesScope, onMyDevicesControlOption)
                                wifiPage(state, onWifiAutoEnable, onRequestWirelessScope, onSyncCurrentWifi,
                                    onOpenWifiBulk = { onOpenPage(WatchLinkPage.WIFI_SYNC) })
                            }
                            WatchLinkPage.WIFI_SYNC -> wifiBulkSession?.let { session ->
                                wifiBulkSyncPage(state, session)
                            }
                            WatchLinkPage.DIAGNOSTICS -> {
                                setupActions(state, onHotReload, onRequestScope, onClock, onHealth, onRefresh, onHealthDownload)
                                runtimeOverview(state, onHotReload, onRefresh)
                                diagnosticsPage(
                                    state, onStartTest, onCancelTest, onStartLiveTest, onCancelLiveTest,
                                    onRequestHostScope, onRequestAllScopes,
                                    onOpenPage, onWechatSilentTakeoverEnable, onShare,
                                )
                            }
                            WatchLinkPage.COMPATIBILITY -> compatibilityPage(state, onRawCommandDebugEnable)
                            WatchLinkPage.GUIDE -> guidePage()
                            WatchLinkPage.ABOUT -> aboutPage(
                                state = state,
                                onCoolapk = onCoolapk,
                                onGitHub = onGitHub,
                                onCheckUpdate = onCheckUpdate,
                                onDownloadInstallUpdate = onDownloadInstallUpdate,
                                onCancelUpdateDownload = onCancelUpdateDownload,
                                onOpenReleasePage = onOpenReleasePage,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun LazyListScope.homePage(
    state: WatchLinkUiState,
    openPage: (WatchLinkPage) -> Unit,
) {
    val issues = state.checks?.issues(state.scope).orEmpty()
    item("status") { StatusCard(state, issues) { openPage(WatchLinkPage.DIAGNOSTICS) } }
    val groups = listOf(
        "消息与提醒" to listOf(
            WatchLinkPage.REMINDERS to "手机闹钟、倒计时与日历强提醒",
            WatchLinkPage.LIVE to "流体云、实况通知与游戏闪回",
            WatchLinkPage.NOTIFICATIONS to "静默推送、防轰炸、同步清理与断连补发",
        ),
        "场景与系统" to listOf(
            WatchLinkPage.SLEEP to "入睡免打扰、暂停媒体与停止短视频",
            WatchLinkPage.BATTERY to "手机与手表充电、低电量双向提醒",
            WatchLinkPage.MY_DEVICES to "设备空间手表卡片与 Wi-Fi 同步",
            WatchLinkPage.PURIFICATION to "释放闲置进程与精简后台任务",
        ),
        "应用与诊断" to listOf(
            WatchLinkPage.APPEARANCE to "界面风格（Miuix / COUI）与返回手势",
            WatchLinkPage.GUIDE to "快速配置、作用域说明与常见问题",
            WatchLinkPage.DIAGNOSTICS to "运行状态、待测试功能、热重载与日志导出",
            WatchLinkPage.ABOUT to (state.appUpdate.release?.takeIf { ReleaseUpdateModel.isNewer(it.versionName(), BuildConfig.VERSION_NAME) }
                ?.let { "发现新版本 v${it.versionName()}" }
                ?: "v${BuildConfig.VERSION_NAME} · 检查更新与项目主页"),
        ),
    )
    groups.forEach { (title, entries) ->
        item("home-title-$title") { SectionTitle(title) }
        item("home-group-$title") {
            Card(Modifier.fillMaxWidth()) {
                entries.forEachIndexed { index, (page, summary) ->
                    if (index > 0) HorizontalDivider()
                    Menu(page.title, summary) { openPage(page) }
                }
            }
        }
    }
}

@Composable
private fun StatusCard(
    state: WatchLinkUiState,
    issues: List<SetupIssue>,
    onOpenDiagnostics: () -> Unit,
) {
    val level = setupLevel(state.checks, issues, state.scope)
    val enabledCount = state.enabledFeatureCount

    val (background, ink) = when (level) {
        SetupLevel.READY -> (if (enabledCount > 0) Color(0xFF15694E) else Color(0xFF2356B8)) to Color.White
        SetupLevel.ATTENTION -> Color(0xFFFFDF8E) to Color(0xFF473108)
        SetupLevel.MISSING_SCOPE -> Color(0xFFB0323F) to Color.White
        SetupLevel.PENDING -> if (LocalAppearanceDark.current) Color(0xFF373A3E) to Color(0xFFE4E6EA)
        else Color(0xFFE9EBEE) to Color(0xFF393C41)
    }
    val title = when (level) {
        SetupLevel.READY -> if (enabledCount > 0) "运行中" else "已就绪"
        SetupLevel.ATTENTION -> "有 ${issues.size} 项待处理"
        SetupLevel.MISSING_SCOPE -> "未配置作用域"
        SetupLevel.PENDING -> when {
            state.readError -> "状态读取失败"
            state.refreshing || state.checks == null -> "检查中…"
            else -> "等待宿主响应"
        }
    }
    val summary = when (level) {
        SetupLevel.READY -> if (enabledCount > 0) "已开启 $enabledCount 项功能" else "可按需开启功能"
        SetupLevel.ATTENTION -> "轻触查看详情与处理建议"
        SetupLevel.MISSING_SCOPE -> "轻触前往配置作用域"
        SetupLevel.PENDING -> "轻触查看宿主与连接状态"
    }

    Card(modifier = Modifier.fillMaxWidth(), background = background, foreground = ink) {
        Row(
            modifier = Modifier.fillMaxWidth()
                .clickable(
                    role = Role.Button,
                    onClickLabel = "查看状态与诊断",
                    onClick = onOpenDiagnostics,
                )
                .padding(horizontal = 18.dp, vertical = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Box(Modifier.size(44.dp).background(ink.copy(alpha = .14f), CircleShape), contentAlignment = Alignment.Center) {
                Icon(if (level == SetupLevel.READY) ShieldReady else ShieldStatus, null, tint = ink, modifier = Modifier.size(26.dp))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    title,
                    color = ink,
                    fontSize = 21.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.semantics { heading() }
                )
                Text(summary, color = ink.copy(alpha = .9f), fontSize = 13.5.sp)
            }
            Icon(Next, null, tint = ink.copy(alpha = .85f), modifier = Modifier.size(18.dp))
        }
    }
}

private fun LazyListScope.remindersPage(
    state: WatchLinkUiState,
    onEnable: (Boolean) -> Unit,
    onTimerOption: (String, Boolean) -> Unit,
    onCalendarEnable: (Boolean) -> Unit,
    onRequestCalendarScope: () -> Unit,
    onOpenCalendar: () -> Unit,
    onRefresh: () -> Unit,
) {
    item("clock-title") { SectionTitle("系统时钟") }
    item("clock-card") { ClockRemindersCard(state, onEnable, onTimerOption) }
    item("calendar-title") { SectionTitle("系统日历") }
    item("calendar-card") {
        CalendarReminderCard(state, onCalendarEnable, onRequestCalendarScope, onOpenCalendar, onRefresh)
    }
}

@Composable
private fun ClockRemindersCard(
    state: WatchLinkUiState,
    onEnable: (Boolean) -> Unit,
    onTimerOption: (String, Boolean) -> Unit,
) {
    val alarmEnabled = state.effectiveEnabled
    val alarmSummary = when {
        !state.canToggle -> "请先启用模块或打开系统时钟"
        else -> "手机上设定的闹钟响铃时，手表同步震动，双端停止或延后自动同步"
    }

    val timerEnabled = state.effectiveTimerEnabled
    val canSaveTimer = state.scope?.remotePrefsSupported() == true
    val timerSummary = when {
        !canSaveTimer -> "需要 LSPosed RemotePreferences 支持"
        else -> "倒计时结束时同步提醒手表，支持双端停止同步"
    }
    val liveSupport = state.healthHost?.takeIf { it.reachable() }?.liveWatchSupport()
    val timerLiveSummary = if (liveSupport == "UNSUPPORTED") "当前手表不支持实况窗" else "在手表实时显示进度与预计结束时间"

    Card(Modifier.fillMaxWidth()) {
        SwitchRow("同步手机闹钟", alarmSummary, alarmEnabled, state.canToggle, onEnable)
        HorizontalDivider()
        SwitchRow("同步倒计时", timerSummary, timerEnabled, canSaveTimer) {
            onTimerOption(WatchLinkPrefs.KEY_TIMER_ENABLED, it)
        }
        ExpandableSection(visible = timerEnabled) {
            HorizontalDivider()
            SwitchRow("进行中显示实况窗", timerLiveSummary, state.effectiveTimerLive, canSaveTimer) {
                onTimerOption(WatchLinkPrefs.KEY_TIMER_LIVE, it)
            }
            HorizontalDivider()
            SwitchRow("表端延后改为再次计时", "表端点击延后时按原时长重新计时", state.effectiveTimerRestart, canSaveTimer) {
                onTimerOption(WatchLinkPrefs.KEY_TIMER_RESTART, it)
            }
        }
    }
}

@Composable
private fun CalendarReminderCard(
    state: WatchLinkUiState,
    onEnable: (Boolean) -> Unit,
    onRequestCalendarScope: () -> Unit,
    onOpenCalendar: () -> Unit,
    onRefresh: () -> Unit,
) {
    val enabled = state.effectiveCalendarEnabled
    val scope = state.scope
    val checks = state.checks
    val calendarHost = state.calendarHost
    val trusted = checks == null || checks.calendarTrusted
    val needsScope = enabled && trusted && scope?.frameworkConnected() == true && !scope.calendarGranted()
    val needsLaunch = enabled && trusted && !needsScope && scope?.calendarReady() != true && calendarHost?.reachable() != true

    val summary = when {
        !trusted -> "未检测到系统日历"
        !state.canToggleCalendar -> "请先启用模块或打开系统日历"
        needsScope -> "需授权「系统日历」作用域"
        needsLaunch -> "请打开或重启系统日历以生效"
        else -> "同步开启强提醒的日程与待办，支持表端停止或延后 ${HuaweiReminderService.SNOOZE_MINUTES} 分钟"
    }

    Card(Modifier.fillMaxWidth()) {
        SwitchRow("同步日历强提醒", summary, enabled, trusted && state.canToggleCalendar, onEnable)
        ExpandableSection(visible = needsScope) {
            HorizontalDivider()
            if (scope?.requestPending() == true) {
                BasicComponent(title = "等待 LSPosed 授权", summary = "请在弹窗中同意「系统日历」")
            } else {
                Menu("申请系统日历作用域", "授权后即可同步日历强提醒", onRequestCalendarScope)
            }
        }
        ExpandableSection(visible = !needsScope && needsLaunch) {
            HorizontalDivider()
            Menu("打开系统日历", "启动日历以加载模块", onOpenCalendar)
            HorizontalDivider()
            Menu("刷新状态", "重启日历后点此确认", onRefresh)
        }
    }
}

private fun LazyListScope.livePage(
    state: WatchLinkUiState,
    onLiveWindowEnable: (Boolean) -> Unit,
    onIndependentDeliveryEnable: (Boolean) -> Unit,
    onGameFlashbackEnable: (Boolean) -> Unit,
    onGameFlashbackLeadSec: (Int) -> Unit,
    onRequestUmsScope: () -> Unit,
) {
    val liveEnabled = state.effectiveLiveWindowEnabled
    val gameEnabled = state.effectiveGameFlashbackEnabled
    val leadSec = state.effectiveGameFlashbackLeadSec
    val scope = state.scope
    val checks = state.checks
    val umsTrusted = checks == null || checks.umsTrusted
    val needsUmsScope = (liveEnabled || gameEnabled) && umsTrusted && scope?.frameworkConnected() == true && !scope.umsGranted()

    val liveSummary = when {
        !state.canToggleLiveWindow -> "请先启用模块或打开运动健康"
        needsUmsScope -> "需授权「智慧服务」以读取流体云"
        else -> "保留流体云原文，静默同步取餐、配送、打车、导航、行程、影票和排号。默认需在华为运动健康允许对应应用通知"
    }
    val deliverySummary = when {
        scope?.remotePrefsSupported() != true -> "需连接 LSPosed 远程配置才能更改"
        !liveEnabled -> "实况窗同步已暂停，重新开启后按此设置同步配送进度"
        else -> "仅同步智慧服务的外卖和快递配送进度，无需开启对应应用的普通通知。仍需开启华为运动健康的通知总开关"
    }
    val health = state.healthHost
    val lastSkip = if (health?.reachable() == true && liveSkipReason(health.liveLastResult()) != null)
        liveResultSimple(health.liveLastResult(), health.liveLastSource()) else ""
    val gameSummary = when {
        !state.canToggleGameFlashback -> "请先启用模块或打开运动健康"
        else -> "同步游戏复活与起飞倒计时，游戏前台时自动提醒"
    }

    item("live-regular-title") { SectionTitle("流体云与实况通知") }
    item("live-regular-card") {
        Card(Modifier.fillMaxWidth()) {
            SwitchRow("同步流体云与实况通知", liveSummary, liveEnabled,
                state.canToggleLiveWindow && !state.liveWindowSaving, onLiveWindowEnable)
            ExpandableSection(visible = liveEnabled || state.effectiveIndependentDelivery) {
                HorizontalDivider()
                SwitchRow("独立同步配送流体云", deliverySummary, state.effectiveIndependentDelivery,
                    state.canToggleIndependentDelivery, onIndependentDeliveryEnable)
            }
            if (liveEnabled && lastSkip.isNotEmpty()) {
                HorizontalDivider()
                BasicComponent(title = "最近一次未同步", summary = lastSkip)
            }
            ExpandableSection(visible = needsUmsScope) {
                HorizontalDivider()
                if (scope?.requestPending() == true) {
                    BasicComponent(title = "等待 LSPosed 授权", summary = "请在弹窗中同意「智慧服务」")
                } else {
                    Menu("申请智慧服务作用域", "用于读取 ColorOS 流体云进度", onRequestUmsScope)
                }
            }
        }
    }

    item("live-game-title") { SectionTitle("游戏闪回") }
    item("live-game-card") {
        Card(Modifier.fillMaxWidth()) {
            SwitchRow("同步游戏闪回", gameSummary, gameEnabled, state.canToggleGameFlashback, onGameFlashbackEnable)
            ExpandableSection(visible = gameEnabled) {
                HorizontalDivider()
                var leadInput by rememberSaveable(leadSec) { mutableStateOf(leadSec.toString()) }
                var leadError by remember { mutableStateOf<String?>(null) }
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "提前震动时间（秒）",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                        color = InterfaceColors.onSurface,
                    )
                    Text(
                        text = "当前：提前 $leadSec 秒（0 秒为倒计时结束时提醒；超出剩余时间时立即提醒一次）",
                        fontSize = 12.sp,
                        color = InterfaceColors.onSurfaceVariantSummary,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextField(
                            value = leadInput,
                            onValueChange = { raw ->
                                leadInput = raw.filter { it.isDigit() }.take(WatchLinkPrefs.MAX_GAME_FLASHBACK_LEAD_SEC.toString().length)
                                leadError = null
                            },
                            label = "${WatchLinkPrefs.MIN_GAME_FLASHBACK_LEAD_SEC} ~ ${WatchLinkPrefs.MAX_GAME_FLASHBACK_LEAD_SEC} 秒",
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            text = "保存",
                            enabled = state.canToggleGameFlashback && leadInput.isNotBlank(),
                            onClick = {
                                val parsed = leadInput.toIntOrNull()
                                if (parsed == null || parsed < WatchLinkPrefs.MIN_GAME_FLASHBACK_LEAD_SEC
                                    || parsed > WatchLinkPrefs.MAX_GAME_FLASHBACK_LEAD_SEC) {
                                    leadError = "请输入 ${WatchLinkPrefs.MIN_GAME_FLASHBACK_LEAD_SEC} ~ ${WatchLinkPrefs.MAX_GAME_FLASHBACK_LEAD_SEC} 之间的整数"
                                } else {
                                    leadError = null
                                    onGameFlashbackLeadSec(parsed)
                                }
                            },
                        )
                    }
                    ExpandableSection(visible = leadError != null) {
                        leadError?.let { err ->
                            Text(
                                text = err,
                                fontSize = 12.sp,
                                color = InterfaceColors.error,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun LazyListScope.notificationsPage(
    state: WatchLinkUiState,
    onNotifyMuteDndEnable: (Boolean) -> Unit,
    onNotifySilentPushEnable: (Boolean) -> Unit,
    onNotifySilentFocusEnable: (Boolean) -> Unit,
    onNotifySilentGameEnable: (Boolean) -> Unit,
    onNotifyRemovalSyncEnable: (Boolean) -> Unit,
    onNotifyDisconnectStageEnable: (Boolean) -> Unit,
    onNotifyBurstThrottleEnable: (Boolean) -> Unit,
    onNotifyBurstThrottleSec: (Int) -> Unit,
) {
    val muteDndEnabled = state.effectiveNotifyMuteDndEnabled
    val silentPushEnabled = state.effectiveNotifySilentPushEnabled
    val silentFocusEnabled = state.effectiveNotifySilentFocusEnabled
    val silentGameEnabled = state.effectiveNotifySilentGameEnabled
    val disconnectStageEnabled = state.effectiveNotifyDisconnectStageEnabled
    val burstThrottleEnabled = state.effectiveNotifyBurstThrottleEnabled
    val burstThrottleSec = state.effectiveNotifyBurstThrottleSec
    val muteDndSummary = when {
        !state.canToggleNotifyMuteDnd -> "请先启用模块或打开运动健康"
        else -> "手机开启免打扰时，手表静默接收不震动"
    }
    val silentPushSummary = when {
        !state.canToggleNotifySilentPush -> "请先启用模块或打开运动健康"
        else -> "手机无声无震动的通知，推送至手表时保持静默"
    }
    val silentFocusSummary = when {
        !state.canToggleNotifySilentFocus -> "请先启用模块或打开运动健康"
        else -> "开启禅定空间（含轻禅定）或专注模式时静默接收"
    }
    val silentGameSummary = when {
        !state.canToggleNotifySilentGame -> "请先启用模块或打开运动健康"
        else -> "游戏在前台运行时普通通知静默，游戏闪回不受影响"
    }
    val disconnectStageSummary = when {
        !state.canToggleNotifyDisconnectStage -> "请先启用模块或打开运动健康"
        else -> "断连 ${DisconnectNotificationQueue.TTL_MS / 1000} 秒内暂存最多 ${DisconnectNotificationQueue.MAX_STAGED} 条通知，重连后仅最新非静默通知震动，其余静默补发"
    }
    val burstThrottleSummary = when {
        !state.canToggleNotifyBurstThrottle -> "请先启用模块或打开运动健康"
        else -> "设定时间窗口内，同一应用仅首条震动，后续通知改为静默推送"
    }
    item("notify-dnd-title") { SectionTitle("静默推送") }
    item("notify-note") { BasicComponent(title = "仅对普通通知生效", summary = "不影响来电与强提醒") }
    item("notify-dnd-card") {
        Card(Modifier.fillMaxWidth()) {
            SwitchRow(
                "免打扰时静默",
                muteDndSummary,
                muteDndEnabled,
                state.canToggleNotifyMuteDnd,
                onNotifyMuteDndEnable,
            )
            HorizontalDivider()
            SwitchRow(
                "静默通知保持静默",
                silentPushSummary,
                silentPushEnabled,
                state.canToggleNotifySilentPush,
                onNotifySilentPushEnable,
            )
            HorizontalDivider()
            SwitchRow(
                "禅定与专注时静默",
                silentFocusSummary,
                silentFocusEnabled,
                state.canToggleNotifySilentFocus,
                onNotifySilentFocusEnable,
            )
            HorizontalDivider()
            SwitchRow(
                "游戏前台时静默",
                silentGameSummary,
                silentGameEnabled,
                state.canToggleNotifySilentGame,
                onNotifySilentGameEnable,
            )
        }
    }

    item("notify-burst-title") { SectionTitle("防打扰与同步") }
    item("notify-burst-card") {
        Card(Modifier.fillMaxWidth()) {
            SwitchRow(
                "同应用连发防轰炸",
                burstThrottleSummary,
                burstThrottleEnabled,
                state.canToggleNotifyBurstThrottle,
                onNotifyBurstThrottleEnable,
            )
            ExpandableSection(visible = burstThrottleEnabled) {
                HorizontalDivider()
                var secInput by rememberSaveable(burstThrottleSec) { mutableStateOf(burstThrottleSec.toString()) }
                var secError by remember { mutableStateOf<String?>(null) }
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "冷却时间（秒）",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                        color = InterfaceColors.onSurface,
                    )
                    Text(
                        text = "当前：$burstThrottleSec 秒；固定窗口内同一应用后续普通通知自动转为静默，不影响来电与强提醒",
                        fontSize = 12.sp,
                        color = InterfaceColors.onSurfaceVariantSummary,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextField(
                            value = secInput,
                            onValueChange = { raw ->
                                secInput = raw.filter { it.isDigit() }.take(WatchLinkPrefs.MAX_NOTIFY_BURST_THROTTLE_SEC.toString().length)
                                secError = null
                            },
                            label = "${WatchLinkPrefs.MIN_NOTIFY_BURST_THROTTLE_SEC} ~ ${WatchLinkPrefs.MAX_NOTIFY_BURST_THROTTLE_SEC} 秒",
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            text = "保存",
                            enabled = state.canToggleNotifyBurstThrottle && secInput.isNotBlank(),
                            onClick = {
                                val parsed = secInput.toIntOrNull()
                                if (parsed == null || parsed < WatchLinkPrefs.MIN_NOTIFY_BURST_THROTTLE_SEC
                                    || parsed > WatchLinkPrefs.MAX_NOTIFY_BURST_THROTTLE_SEC) {
                                    secError = "请输入 ${WatchLinkPrefs.MIN_NOTIFY_BURST_THROTTLE_SEC} ~ ${WatchLinkPrefs.MAX_NOTIFY_BURST_THROTTLE_SEC} 之间的整数"
                                } else {
                                    secError = null
                                    onNotifyBurstThrottleSec(parsed)
                                }
                            },
                        )
                    }
                    ExpandableSection(visible = secError != null) {
                        secError?.let { err ->
                            Text(
                                text = err,
                                fontSize = 12.sp,
                                color = InterfaceColors.error,
                            )
                        }
                    }
                }
            }
        }
    }

    item("notify-removal-card") {
        Card(Modifier.fillMaxWidth()) {
            SwitchRow(
                "同步清除手表通知",
                "手机划掉、清空或应用撤回通知时，同步清理手表对应通知（限本次连接中已同步的通知）",
                state.effectiveNotifyRemovalSyncEnabled,
                state.canToggleNotifyRemovalSync,
                onNotifyRemovalSyncEnable,
            )
        }
    }

    item("notify-disconnect-card") {
        Card(Modifier.fillMaxWidth()) {
            SwitchRow(
                "短时断连暂存补发",
                disconnectStageSummary,
                disconnectStageEnabled,
                state.canToggleNotifyDisconnectStage,
                onNotifyDisconnectStageEnable,
            )
        }
    }

}

private fun LazyListScope.sleepPage(
    state: WatchLinkUiState,
    onSleepAutoDndEnable: (Boolean) -> Unit,
    onWakeExitDndEnable: (Boolean) -> Unit,
    onSleepPauseMediaEnable: (Boolean) -> Unit,
    onSleepStopVideoEnable: (Boolean) -> Unit,
    onSleepStopVideoCustomPkgs: (String) -> Unit,
    onOpenDndAccessSettings: () -> Unit,
    onOpenWriteSettingsAccess: () -> Unit,
) {
    val sleepDndEnabled = state.effectiveSleepAutoDndEnabled
    val wakeDndEnabled = state.effectiveWakeExitDndEnabled
    val sleepPauseMediaEnabled = state.effectiveSleepPauseMediaEnabled
    val sleepStopVideoEnabled = state.effectiveSleepStopVideoEnabled
    val customVideoPkgsRaw = state.effectiveSleepStopVideoCustomPkgs
    val customVideoPkgs = SleepVideoStopPolicy.parseCustomPackages(customVideoPkgsRaw)
    val health = state.healthHost
    val missingDndPolicy = (sleepDndEnabled || wakeDndEnabled)
            && health?.reachable() == true && !health.dndPolicyAccess()
    val missingWriteSettings = sleepStopVideoEnabled
            && health?.reachable() == true && !health.writeSettingsAccess()

    val sleepDndSummary = when {
        !state.canToggleSleepAutoDnd -> "请先启用模块或打开运动健康"
        sleepDndEnabled && missingDndPolicy -> "需在系统「勿扰权限」允许华为运动健康"
        else -> "检测到入睡时自动开启手机免打扰"
    }
    val wakeDndSummary = when {
        !state.canToggleWakeExitDnd -> "请先启用模块或打开运动健康"
        wakeDndEnabled && missingDndPolicy -> "需在系统「勿扰权限」允许华为运动健康"
        else -> "检测到醒来时自动关闭手机免打扰"
    }
    val sleepPauseMediaSummary = when {
        !state.canToggleSleepPauseMedia -> "请先启用模块或打开运动健康"
        else -> "检测到入睡时暂停手机媒体播放，醒来不自动恢复"
    }
    val sleepStopVideoSummary = when {
        !state.canToggleSleepStopVideo -> "请先启用模块或打开运动健康"
        else -> "入睡时停止匹配的媒体播放。确认目标应用在前台时返回桌面并尝试息屏"
    }

    item("sleep-dnd-title") { SectionTitle("睡眠动作") }
    item("sleep-dnd-card") {
        Card(Modifier.fillMaxWidth()) {
            SwitchRow(
                "入睡开启免打扰",
                sleepDndSummary,
                sleepDndEnabled,
                state.canToggleSleepAutoDnd,
                onSleepAutoDndEnable,
            )
            HorizontalDivider()
            SwitchRow(
                "醒来退出免打扰",
                wakeDndSummary,
                wakeDndEnabled,
                state.canToggleWakeExitDnd,
                onWakeExitDndEnable,
            )
            HorizontalDivider()
            SwitchRow(
                "入睡暂停媒体",
                sleepPauseMediaSummary,
                sleepPauseMediaEnabled,
                state.canToggleSleepPauseMedia,
                onSleepPauseMediaEnable,
            )
            HorizontalDivider()
            SwitchRow(
                "入睡停止短视频与直播",
                sleepStopVideoSummary,
                sleepStopVideoEnabled,
                state.canToggleSleepStopVideo,
                onSleepStopVideoEnable,
            )
            ExpandableSection(visible = missingDndPolicy) {
                HorizontalDivider()
                Menu("授予勿扰权限", "前往系统「勿扰权限」允许华为运动健康", onOpenDndAccessSettings)
            }
            ExpandableSection(visible = missingWriteSettings) {
                HorizontalDivider()
                Menu("授予修改系统设置权限", "允许华为运动健康在停止视频后自动息屏", onOpenWriteSettingsAccess)
            }
        }
    }

    item("sleep-video-pkgs") {
        ExpandableSection(visible = sleepStopVideoEnabled) {
            var inputPkg by rememberSaveable { mutableStateOf("") }
            var inputError by remember { mutableStateOf<String?>(null) }
            val presetLabels = remember {
                SleepVideoStopPolicy.DEFAULT_PRESETS.joinToString("、") { it.label() }
            }
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SectionTitle("短视频与直播应用")
                Card(Modifier.fillMaxWidth()) {
                    BasicComponent(
                        title = "内置支持平台（${SleepVideoStopPolicy.DEFAULT_PRESETS.size} 个）",
                        summary = presetLabels,
                    )
                    HorizontalDivider()
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "添加自定义包名",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = InterfaceColors.onSurface,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TextField(
                                value = inputPkg,
                                onValueChange = {
                                    inputPkg = it
                                    inputError = null
                                },
                                label = "例如 com.example.video",
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                text = "添加",
                                enabled = state.canToggleSleepStopVideo && inputPkg.isNotBlank(),
                                onClick = {
                                    val candidate = inputPkg.trim()
                                    if (!SleepVideoStopPolicy.isValidPackageName(candidate)) {
                                        inputError = "包名格式不正确，需包含点号（如 com.example.app）"
                                    } else if (customVideoPkgs.contains(candidate)) {
                                        inputError = "该包名已在自定义列表中"
                                    } else {
                                        val updated = SleepVideoStopPolicy.addCustomPackage(customVideoPkgsRaw, candidate)
                                        inputPkg = ""
                                        inputError = null
                                        onSleepStopVideoCustomPkgs(updated)
                                    }
                                },
                            )
                        }
                        ExpandableSection(visible = inputError != null) {
                            inputError?.let { err ->
                                Text(
                                    text = err,
                                    fontSize = 12.sp,
                                    color = InterfaceColors.error,
                                )
                            }
                        }
                    }
                    if (customVideoPkgs.isEmpty()) {
                        HorizontalDivider()
                        BasicComponent(
                            title = "已添加自定义包名",
                            summary = "暂未添加，可按需补充其他短视频、短剧或直播 APP 包名",
                        )
                    } else {
                        customVideoPkgs.forEach { pkg ->
                            HorizontalDivider()
                            BasicComponent(
                                title = pkg,
                                summary = "自定义短视频 / 直播应用",
                                endActions = {
                                    TextButton(
                                        text = "移除",
                                        enabled = state.canToggleSleepStopVideo,
                                        onClick = {
                                            val updated = SleepVideoStopPolicy.removeCustomPackage(customVideoPkgsRaw, pkg)
                                            onSleepStopVideoCustomPkgs(updated)
                                        },
                                    )
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun LazyListScope.batteryPage(
    state: WatchLinkUiState,
    onBatteryPhoneFullWatchEnable: (Boolean) -> Unit,
    onBatteryPhoneLowWatchEnable: (Boolean) -> Unit,
    onBatteryPhoneLowThreshold: (Int) -> Unit,
    onBatteryWatchFullPhoneEnable: (Boolean) -> Unit,
    onBatteryWatchLowPhoneEnable: (Boolean) -> Unit,
    onBatteryWatchLowThreshold: (Int) -> Unit,
    onBatteryWatchChargeThreshold: (Int) -> Unit,
) {
    val phoneFullEnabled = state.effectiveBatteryPhoneFullWatchEnabled
    val phoneLowEnabled = state.effectiveBatteryPhoneLowWatchEnabled
    val phoneLowThreshold = state.effectiveBatteryPhoneLowThreshold
    val watchFullEnabled = state.effectiveBatteryWatchFullPhoneEnabled
    val watchChargeThreshold = state.effectiveBatteryWatchChargeThreshold
    val watchLowEnabled = state.effectiveBatteryWatchLowPhoneEnabled
    val watchLowThreshold = state.effectiveBatteryWatchLowThreshold

    val phoneFullSummary = when {
        !state.canToggleBatteryPhoneFullWatch -> "请先启用模块或打开运动健康"
        else -> "手机完全充满或达到 ColorOS 充电上限时提醒手表（智能充电保护暂缓与旁路供电不触发），遵循静默推送规则"
    }
    val phoneLowSummary = when {
        !state.canToggleBatteryPhoneLowWatch -> "请先启用模块或打开运动健康"
        else -> "手机未插电且电量降至设定阈值时提醒手表，遵循静默推送规则"
    }
    val watchFullSummary = when {
        !state.canToggleBatteryWatchFullPhone -> "请先启用模块或打开运动健康"
        else -> "充电达到设定电量时通知手机"
    }
    val watchLowSummary = when {
        !state.canToggleBatteryWatchLowPhone -> "请先启用模块或打开运动健康"
        else -> "未充电且电量降至阈值时通知手机"
    }

    item("battery-phone-title") { SectionTitle("手机 → 手表") }
    item("battery-phone-card") {
        Card(Modifier.fillMaxWidth()) {
            SwitchRow(
                "手机充满提醒",
                phoneFullSummary,
                phoneFullEnabled,
                state.canToggleBatteryPhoneFullWatch,
                onBatteryPhoneFullWatchEnable,
            )
            HorizontalDivider()
            SwitchRow(
                "手机低电量提醒",
                phoneLowSummary,
                phoneLowEnabled,
                state.canToggleBatteryPhoneLowWatch,
                onBatteryPhoneLowWatchEnable,
            )
            ExpandableSection(visible = phoneLowEnabled) {
                HorizontalDivider()
                var phoneInput by rememberSaveable(phoneLowThreshold) { mutableStateOf(phoneLowThreshold.toString()) }
                var phoneError by remember { mutableStateOf<String?>(null) }
                val resetAt = io.github.watchlink.notify.BatteryAlertPolicy.hysteresisResetLevel(phoneLowThreshold)
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "低电量阈值（%）",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                        color = InterfaceColors.onSurface,
                    )
                    Text(
                        text = "当前：$phoneLowThreshold%；插电或电量回升至 $resetAt% 后重置提醒状态",
                        fontSize = 12.sp,
                        color = InterfaceColors.onSurfaceVariantSummary,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextField(
                            value = phoneInput,
                            onValueChange = { raw ->
                                phoneInput = raw.filter { it.isDigit() }.take(WatchLinkPrefs.MAX_BATTERY_LOW_THRESHOLD.toString().length)
                                phoneError = null
                            },
                            label = "${WatchLinkPrefs.MIN_BATTERY_LOW_THRESHOLD} ~ ${WatchLinkPrefs.MAX_BATTERY_LOW_THRESHOLD}%",
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            text = "保存",
                            enabled = state.canToggleBatteryPhoneLowWatch && phoneInput.isNotBlank(),
                            onClick = {
                                val parsed = phoneInput.toIntOrNull()
                                if (parsed == null || parsed < WatchLinkPrefs.MIN_BATTERY_LOW_THRESHOLD
                                    || parsed > WatchLinkPrefs.MAX_BATTERY_LOW_THRESHOLD) {
                                    phoneError = "请输入 ${WatchLinkPrefs.MIN_BATTERY_LOW_THRESHOLD} ~ ${WatchLinkPrefs.MAX_BATTERY_LOW_THRESHOLD} 之间的整数"
                                } else {
                                    phoneError = null
                                    onBatteryPhoneLowThreshold(parsed)
                                }
                            },
                        )
                    }
                    ExpandableSection(visible = phoneError != null) {
                        phoneError?.let { err ->
                            Text(
                                text = err,
                                fontSize = 12.sp,
                                color = InterfaceColors.error,
                            )
                        }
                    }
                }
            }
        }
    }

    item("battery-watch-title") { SectionTitle("手表 → 手机") }
    item("battery-watch-card") {
        Card(Modifier.fillMaxWidth()) {
            SwitchRow(
                "手表充电提醒",
                watchFullSummary,
                watchFullEnabled,
                state.canToggleBatteryWatchFullPhone,
                onBatteryWatchFullPhoneEnable,
            )
            ExpandableSection(visible = watchFullEnabled) {
                HorizontalDivider()
                var watchChargeInput by rememberSaveable(watchChargeThreshold) { mutableStateOf(watchChargeThreshold.toString()) }
                var watchChargeError by remember { mutableStateOf<String?>(null) }
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "提醒电量（%）",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                        color = InterfaceColors.onSurface,
                    )
                    Text(
                        text = "当前：$watchChargeThreshold%；未充满时达标提醒一次，充满阈值按充满提醒执行",
                        fontSize = 12.sp,
                        color = InterfaceColors.onSurfaceVariantSummary,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextField(
                            value = watchChargeInput,
                            onValueChange = { raw ->
                                watchChargeInput = raw.filter { it.isDigit() }.take(WatchLinkPrefs.MAX_BATTERY_CHARGE_THRESHOLD.toString().length)
                                watchChargeError = null
                            },
                            label = "${WatchLinkPrefs.MIN_BATTERY_CHARGE_THRESHOLD} ~ ${WatchLinkPrefs.MAX_BATTERY_CHARGE_THRESHOLD}%",
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            text = "保存",
                            enabled = state.canToggleBatteryWatchFullPhone && watchChargeInput.isNotBlank(),
                            onClick = {
                                val parsed = watchChargeInput.toIntOrNull()
                                if (parsed == null || parsed < WatchLinkPrefs.MIN_BATTERY_CHARGE_THRESHOLD
                                    || parsed > WatchLinkPrefs.MAX_BATTERY_CHARGE_THRESHOLD) {
                                    watchChargeError = "请输入 ${WatchLinkPrefs.MIN_BATTERY_CHARGE_THRESHOLD} ~ ${WatchLinkPrefs.MAX_BATTERY_CHARGE_THRESHOLD} 之间的整数"
                                } else {
                                    watchChargeError = null
                                    onBatteryWatchChargeThreshold(parsed)
                                }
                            },
                        )
                    }
                    ExpandableSection(visible = watchChargeError != null) {
                        watchChargeError?.let { err ->
                            Text(
                                text = err,
                                fontSize = 12.sp,
                                color = InterfaceColors.error,
                            )
                        }
                    }
                }
            }
            HorizontalDivider()
            SwitchRow(
                "手表低电量提醒",
                watchLowSummary,
                watchLowEnabled,
                state.canToggleBatteryWatchLowPhone,
                onBatteryWatchLowPhoneEnable,
            )
            ExpandableSection(visible = watchLowEnabled) {
                HorizontalDivider()
                var watchInput by rememberSaveable(watchLowThreshold) { mutableStateOf(watchLowThreshold.toString()) }
                var watchError by remember { mutableStateOf<String?>(null) }
                val resetAt = io.github.watchlink.notify.BatteryAlertPolicy.hysteresisResetLevel(watchLowThreshold)
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "低电量阈值（%）",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                        color = InterfaceColors.onSurface,
                    )
                    Text(
                        text = "当前：$watchLowThreshold%；开始充电或电量回升至 $resetAt% 后重置提醒状态",
                        fontSize = 12.sp,
                        color = InterfaceColors.onSurfaceVariantSummary,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextField(
                            value = watchInput,
                            onValueChange = { raw ->
                                watchInput = raw.filter { it.isDigit() }.take(WatchLinkPrefs.MAX_BATTERY_LOW_THRESHOLD.toString().length)
                                watchError = null
                            },
                            label = "${WatchLinkPrefs.MIN_BATTERY_LOW_THRESHOLD} ~ ${WatchLinkPrefs.MAX_BATTERY_LOW_THRESHOLD}%",
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            text = "保存",
                            enabled = state.canToggleBatteryWatchLowPhone && watchInput.isNotBlank(),
                            onClick = {
                                val parsed = watchInput.toIntOrNull()
                                if (parsed == null || parsed < WatchLinkPrefs.MIN_BATTERY_LOW_THRESHOLD
                                    || parsed > WatchLinkPrefs.MAX_BATTERY_LOW_THRESHOLD) {
                                    watchError = "请输入 ${WatchLinkPrefs.MIN_BATTERY_LOW_THRESHOLD} ~ ${WatchLinkPrefs.MAX_BATTERY_LOW_THRESHOLD} 之间的整数"
                                } else {
                                    watchError = null
                                    onBatteryWatchLowThreshold(parsed)
                                }
                            },
                        )
                    }
                    ExpandableSection(visible = watchError != null) {
                        watchError?.let { err ->
                            Text(
                                text = err,
                                fontSize = 12.sp,
                                color = InterfaceColors.error,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun LazyListScope.myDevicesPage(
    state: WatchLinkUiState,
    onMyDevicesCardEnable: (Boolean) -> Unit,
    onRequestMyDevicesScope: () -> Unit,
    onControlOption: (String, Boolean) -> Unit,
) {
    val enabled = state.effectiveMyDevicesCardEnabled
    val scope = state.scope
    val checks = state.checks
    val trusted = checks == null || checks.myDevicesTrusted
    val needsScope = enabled && trusted && scope?.frameworkConnected() == true && !scope.myDevicesGranted()

    val cardSummary = when {
        !trusted -> "未检测到 ColorOS 设备空间"
        !state.canToggleMyDevicesCard -> "请先启用模块或打开运动健康"
        needsScope -> "需授权「设备空间」作用域"
        else -> "在设备空间、桌面卡片及控制中心显示手表电量与快捷面板"
    }

    item("mydevices-title") { SectionTitle("ColorOS 设备空间") }
    item("mydevices-controls") {
        Card(Modifier.fillMaxWidth()) {
            listOf(
                Triple(WatchLinkPrefs.KEY_MYDEVICES_PIN, "控制中心置顶手表卡片", "优先显示手表，关闭后恢复宿主原有排序"),
                Triple(WatchLinkPrefs.KEY_MYDEVICES_PULL_REFRESH, "下拉控制中心刷新手表状态", "按需查询电量与连接状态，短时间重复下拉会合并"),
            ).forEachIndexed { index, (key, title, summary) ->
                if (index > 0) HorizontalDivider()
                SwitchRow(title, summary, state.pendingToggles[key] ?: (state.scope?.settings()?.toggle(key) == true),
                    enabled && trusted && scope?.remotePrefsSupported() == true && !state.myDevicesCardSaving,
                    { onControlOption(key, it) })
            }
        }
    }
    item("mydevices-card") {
        Card(Modifier.fillMaxWidth()) {
            SwitchRow(
                "显示手表设备卡片",
                cardSummary,
                enabled,
                trusted && state.canToggleMyDevicesCard,
                onMyDevicesCardEnable,
            )
            ExpandableSection(visible = needsScope) {
                HorizontalDivider()
                if (scope?.requestPending() == true) {
                    BasicComponent(title = "等待 LSPosed 授权", summary = "请在弹窗中同意「我的设备（设备空间）」")
                } else {
                    Menu("申请设备空间作用域", "向 LSPosed 申请「设备空间」作用域", onRequestMyDevicesScope)
                }
            }
            ExpandableSection(visible = enabled) {
                HorizontalDivider()
                BasicComponent(
                    title = "点击卡片打开手表面板",
                    summary = "可打开华为运动健康、WatchLink 或蓝牙设置",
                )
            }
        }
    }
}

private fun LazyListScope.wifiPage(
    state: WatchLinkUiState,
    onWifiAutoEnable: (Boolean) -> Unit,
    onRequestWirelessScope: () -> Unit,
    onSyncCurrentWifi: () -> Unit,
    onOpenWifiBulk: () -> Unit,
) {
    val enabled = state.effectiveWifiAutoEnabled
    val scope = state.scope
    val checks = state.checks
    val health = state.healthHost
    val trusted = checks == null || checks.wirelessTrusted
    val needsScope = enabled && trusted && scope?.frameworkConnected() == true && !scope.wirelessGranted()

    val autoSummary = when {
        !trusted -> "未检测到无线设置"
        !state.canToggleWifiAuto -> "请先启用模块或打开运动健康"
        needsScope -> "需授权「无线设置」作用域"
        else -> "手机连入新网络时免 Root 自动同步到手表"
    }

    item("wifi-auto-title") { SectionTitle("Wi-Fi 同步") }
    item("wifi-auto-card") {
        Card(Modifier.fillMaxWidth()) {
            SwitchRow("自动同步新连 Wi-Fi", autoSummary, enabled, trusted && state.canToggleWifiAuto, onWifiAutoEnable)
            ExpandableSection(visible = needsScope) {
                HorizontalDivider()
                if (scope?.requestPending() == true) {
                    BasicComponent(title = "等待 LSPosed 授权", summary = "请在弹窗中同意「无线设置」")
                } else {
                    Menu("申请无线设置作用域", "无需定位权限即可读取当前已连接网络", onRequestWirelessScope)
                }
            }
            val showManualSync = !needsScope && trusted && health?.reachable() == true
                && health.watchConnected() && health.wifiWatchSupport().startsWith("SUPPORTED_")
                && (scope?.wirelessGranted() == true || scope?.frameworkConnected() != true)
            ExpandableSection(visible = showManualSync) {
                HorizontalDivider()
                BasicComponent(
                    title = "立即同步当前 Wi-Fi",
                    summary = if (state.wifiSyncingCurrent) "正在同步到手表…" else "手动将当前已连接的 Wi-Fi 下发到手表",
                    endActions = {
                        TextButton(
                            if (state.wifiSyncingCurrent) "同步中…" else "同步",
                            onSyncCurrentWifi,
                            enabled = !state.wifiSyncingCurrent
                        )
                    }
                )
            }
        }
    }

    item("wifi-bulk-card") {
        Card(Modifier.fillMaxWidth()) {
            Menu("批量同步已保存 Wi-Fi", "临时使用 Root 读取并批量导入手机已保存网络", onOpenWifiBulk)
        }
    }
}

private fun LazyListScope.wifiBulkSyncPage(
    state: WatchLinkUiState,
    session: WifiBulkSession,
) {
    val bulk = session.state
    val health = state.healthHost
    val supportedItems = bulk.items.filter { it.record.isSupportedByWatch() }
    val selectedCount = supportedItems.count { it.selected }

    item("wifi-bulk-read") {
        Card(Modifier.fillMaxWidth()) {
            BasicComponent(
                title = if (bulk.items.isEmpty()) "读取已保存 Wi-Fi" else "重新读取列表",
                summary = when {
                    bulk.loading -> "正在通过 Root 读取…"
                    bulk.loadError != null -> bulk.loadError
                    bulk.items.isNotEmpty() -> "共 ${bulk.items.size} 个网络，可同步 ${supportedItems.size} 个"
                    else -> "临时 Root 仅内存读取，离页清空，不展示明文密码"
                },
                endActions = {
                    TextButton(
                        if (bulk.loading) "读取中…" else "读取",
                        session::loadSavedWifiViaRoot,
                        enabled = !bulk.loading && !bulk.syncing
                    )
                }
            )
        }
    }

    if (bulk.items.isNotEmpty()) {
        item("wifi-bulk-controls") {
            Card(Modifier.fillMaxWidth()) {
                BasicComponent(
                    title = "已选 $selectedCount / ${supportedItems.size}",
                    summary = "支持开放与加密网络，暂不支持企业认证",
                    endActions = {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            TextButton("全选", { session.selectWifiPreset("ALL") }, enabled = !bulk.syncing)
                            TextButton("仅加密", { session.selectWifiPreset("ENCRYPTED") }, enabled = !bulk.syncing)
                            TextButton("清空", { session.selectWifiPreset("NONE") }, enabled = !bulk.syncing)
                        }
                    }
                )
                HorizontalDivider()
                SwitchRow("强制重发已同步网络", "重发手表已记录的网络", bulk.forceResend, !bulk.syncing, session::toggleWifiForceResend)
                HorizontalDivider()
                val progressSummary = when {
                    bulk.syncing -> "同步中 ${bulk.completedCount} / ${bulk.totalCount}（已确认 ${bulk.successCount}）"
                    bulk.summaryMessage != null -> bulk.summaryMessage
                    health?.reachable() != true -> "请先打开华为运动健康并连接手表"
                    else -> "按序下发到手表并等待回执"
                }
                BasicComponent(
                    title = if (bulk.syncing) "正在同步" else "开始同步",
                    summary = progressSummary,
                    endActions = {
                        if (bulk.syncing) {
                            TextButton("停止", session::cancelBulkWifiSync)
                        } else {
                            TextButton(
                                "同步（$selectedCount）",
                                session::startBulkWifiSync,
                                enabled = selectedCount > 0 && health?.reachable() == true
                            )
                        }
                    }
                )
            }
        }

        item("wifi-bulk-list-title") { SectionTitle("网络列表") }
        item("wifi-bulk-list") {
            Card(Modifier.fillMaxWidth()) {
                bulk.items.forEachIndexed { index, item ->
                    if (index > 0) HorizontalDivider()
                    val supported = item.record.isSupportedByWatch()
                    val statusText = wifiBulkItemStatusText(item.status)
                    val summary = buildString {
                        append(item.record.securityLabel())
                        if (item.record.hidden()) append(" · 隐藏网络")
                        if (statusText.isNotEmpty()) append(" · ").append(statusText)
                    }
                    BasicComponent(
                        title = item.record.ssid(),
                        summary = summary,
                        onClick = if (supported && !bulk.syncing) { { session.toggleWifiSelection(item.key) } } else null,
                        endActions = {
                            Checkbox(
                                state = if (item.selected) ToggleableState.On else ToggleableState.Off,
                                onClick = { session.toggleWifiSelection(item.key) },
                                enabled = supported && !bulk.syncing
                            )
                        }
                    )
                }
            }
        }
    }
}

private fun LazyListScope.setupActions(
    state: WatchLinkUiState,
    onHotReload: (Boolean) -> Unit,
    onRequestScope: () -> Unit,
    onClock: () -> Unit,
    onHealth: () -> Unit,
    onRefresh: () -> Unit,
    onHealthDownload: () -> Unit,
) {
    val issues = buildList {
        // Scope inspection can finish before host checks; show stale hosts immediately and first.
        if (state.scope?.hasStaleTarget() == true) add(SetupIssue.HOST_STALE)
        addAll(state.checks?.issues(state.scope).orEmpty().filter { it != SetupIssue.HOST_STALE })
    }
    if (issues.isNotEmpty()) {
        item("remedies-title") { SectionTitle("待处理事项") }
        item("remedies") {
            Card(Modifier.fillMaxWidth()) {
                issues.forEachIndexed { index, issue ->
                    if (index > 0) HorizontalDivider()
                    when (issue) {
                        SetupIssue.HOST_STALE -> BasicComponent(
                            title = "热重载宿主以应用新版本",
                            summary = "有宿主仍在运行旧版本，点击即可热重载生效，无需重启手机。",
                            endActions = {
                                TextButton(
                                    if (state.reloading) "重载中…" else "热重载",
                                    { onHotReload(true) },
                                    enabled = !state.reloading
                                )
                            }
                        )
                        SetupIssue.SCOPE -> ScopeActions(state.scope, onRequestScope, onClock, onHealth, onRefresh)
                        SetupIssue.CLOCK_APP -> Menu("检查系统时钟", "请确认已安装一加 / ColorOS 系统时钟。", onClock)
                        SetupIssue.CLOCK_CONTRACT -> BasicComponent(
                            title = "表端反控已保护性暂停",
                            summary = "提醒仍可同步到手表，当前时钟版本的表端停止/延后已自动禁用。"
                        )
                        SetupIssue.HEALTH_SERVICE -> Menu("检查华为运动健康", "请确认已安装华为运动健康且联动服务可用。", onHealthDownload)
                        SetupIssue.HEALTH_STOPPED -> Menu("打开华为运动健康", "运动健康当前已停止，打开后确认手表已连接。", onHealth)
                        SetupIssue.WATCH_DISCONNECTED -> Menu("连接华为手表", "未检测到已连接的手表，请打开运动健康确认连接。", onHealth)
                        SetupIssue.WATCH_SWITCH_OFF -> Menu("检查手表闹钟协同", "运动健康中该手表的闹钟协同记录为关闭状态。", onHealth)
                        SetupIssue.WATCH_UNSUPPORTED -> BasicComponent(
                            title = "手表不支持原生闹钟协同",
                            summary = "已连接设备未声明华为原生协同闹钟能力。"
                        )
                        SetupIssue.WATCH_DEVICE_MISMATCH -> Menu("确认主设备", "运动健康的主设备与连接记录不一致。", onHealth)
                        SetupIssue.HEALTH_SDK_DEGRADED -> BasicComponent(
                            title = "运动健康处于兼容模式",
                            summary = "可发送测试提醒验证弹窗与表端按键回传。"
                        )
                    }
                }
            }
        }
    }
}

private fun LazyListScope.diagnosticsPage(
    state: WatchLinkUiState,
    onStartTest: () -> Unit,
    onCancelTest: () -> Unit,
    onStartLiveTest: () -> Unit,
    onCancelLiveTest: () -> Unit,
    onRequestHostScope: (TargetProfile) -> Unit,
    onRequestAllScopes: () -> Unit,
    onOpenPage: (WatchLinkPage) -> Unit,
    onWechatSilentTakeoverEnable: (Boolean) -> Unit,
    onShare: () -> Unit,
) {
    val health = state.healthHost
    val clock = state.clockHost
    val calendar = state.calendarHost
    val scope = state.scope
    val testState = health?.testState() ?: "IDLE"
    val testRunning = testState in setOf("SENDING", "SENT", "SENT_DIRECT", "SERVICE_RECEIVED", "OUTBOUND")
    val liveTestState = health?.liveTestState() ?: "IDLE"
    val liveTestRunning = liveTestState in setOf("OPENED", "UPDATED")

    item("test-title") { SectionTitle("功能测试") }
    item("test-card") {
        Card(Modifier.fillMaxWidth()) {
            BasicComponent(
                title = "强提醒测试",
                summary = if (health?.reachable() != true) {
                    "运动健康未应答，请先打开运动健康并连接手表。"
                } else {
                    testStateSummary(testState, health.testDispatchMode(), health.testActionSource())
                },
                endActions = {
                    if (testRunning) {
                        TextButton("结束", onCancelTest, enabled = !state.testing)
                    } else {
                        TextButton("发送", onStartTest, enabled = !state.testing && health?.reachable() == true)
                    }
                }
            )
            HorizontalDivider()
            BasicComponent(
                title = "实况窗测试",
                summary = if (health?.reachable() != true) {
                    "运动健康未应答，请先打开运动健康并连接手表。"
                } else {
                    liveTestStateSummary(liveTestState, health.liveDispatchMode())
                },
                endActions = {
                    if (liveTestRunning) {
                        TextButton("结束", onCancelLiveTest, enabled = !state.liveTesting)
                    } else {
                        TextButton("发送", onStartLiveTest, enabled = !state.liveTesting && health?.reachable() == true)
                    }
                }
            )
        }
    }

    item("experimental-title") { SectionTitle("待测试功能（不稳定）") }
    item("experimental-card") {
        Card(Modifier.fillMaxWidth()) {
            SwitchRow(
                title = "微信静默推送",
                summary = when {
                    state.wechatSilentTakeoverSaving -> "正在保存…"
                    !state.canToggleWechatSilentTakeover -> "请先连接 LSPosed 以保存设置"
                    else -> "手表登录微信后，若静默消息仍振动，可尝试开启。需在华为运动健康中允许微信通知。静默消息不支持快捷回复。"
                },
                checked = state.effectiveWechatSilentTakeoverEnabled,
                enabled = state.canToggleWechatSilentTakeover,
                onCheckedChange = onWechatSilentTakeoverEnable,
            )
            HorizontalDivider()
            Menu(
                title = WatchLinkPage.HEALTH_SYNC.title,
                summary = when {
                    state.checks?.ohealthInstalled == false -> "未检测到 OPPO 健康，安装后可配置同步"
                    state.effectiveHealthSyncEnabled -> "已开启 · 华为运动健康 → OPPO 健康"
                    else -> "将华为运动健康数据同步至 OPPO 健康"
                },
            ) { onOpenPage(WatchLinkPage.HEALTH_SYNC) }
        }
    }

    val hasClockRing = clock != null && clock.reachable() && clock.lastRingAt() > 0
    val hasCalendarRing = calendar != null && calendar.reachable() && calendar.lastRingAt() > 0
    if (hasClockRing || hasCalendarRing) {
        item("recent-title") { SectionTitle("最近同步记录") }
        item("recent-card") {
            Card(Modifier.fillMaxWidth()) {
                if (hasClockRing) {
                    RingHistoryItem(
                        at = clock.lastRingAt(),
                        delivery = clock.delivery(),
                        action = clock.action(),
                        actionResult = clock.actionResult(),
                        close = clock.close(),
                        subject = "手机闹钟",
                    )
                }
                if (hasClockRing && hasCalendarRing) HorizontalDivider()
                if (hasCalendarRing) {
                    RingHistoryItem(
                        at = calendar.lastRingAt(),
                        delivery = calendar.delivery(),
                        action = calendar.action(),
                        actionResult = calendar.actionResult(),
                        close = calendar.close(),
                        subject = "日历强提醒",
                    )
                }
            }
        }
    }

    item("hosts-title") { SectionTitle("宿主状态") }
    item("hosts-card") {
        Card(Modifier.fillMaxWidth()) {
            diagnosticHosts.forEachIndexed { index, (target, title) ->
                if (index > 0) HorizontalDivider()
                if (scope?.frameworkConnected() == true && !scopeGranted(scope, target)) {
                    BasicComponent(title = title,
                        summary = if (scope.requestPending()) "等待 LSPosed 授权" else "未勾选（点击申请）",
                        modifier = Modifier.clickable(enabled = !scope.requestPending(), role = Role.Button) { onRequestHostScope(target) })
                } else {
                    BasicComponent(title = title, summary = targetRuntimeText(scope, target))
                }
            }
            if (scope?.frameworkConnected() == true && diagnosticHosts.any { !scopeGranted(scope, it.first) }) {
                HorizontalDivider()
                BasicComponent(title = "一键申请全部未勾选作用域",
                    summary = if (scope.requestPending()) "等待 LSPosed 授权" else "向 LSPosed 申请尚未勾选的宿主",
                    modifier = Modifier.clickable(enabled = !scope.requestPending(), role = Role.Button, onClick = onRequestAllScopes))
            }
        }
    }

    item("share-title") { SectionTitle("日志与进阶") }
    item("share-card") {
        Card(Modifier.fillMaxWidth()) {
            if (state.sharing) {
                BasicComponent(title = "正在打包脱敏日志…", summary = "仅收集允许列表事件，不含个人内容。")
            } else {
                Menu("导出脱敏日志", "生成 ZIP 诊断包，不含日程、闹钟原文与设备号", onShare)
            }
            HorizontalDivider()
            Menu("通道与兼容详情", "查看手表能力、符号解析、睡眠记录与开发者调试") {
                onOpenPage(WatchLinkPage.COMPATIBILITY)
            }
        }
    }
}

private val diagnosticHosts = listOf(
    TargetProfile.HEALTH to "华为运动健康", TargetProfile.CLOCK to "系统时钟",
    TargetProfile.CALENDAR to "系统日历", TargetProfile.UMS to "智慧服务",
    TargetProfile.MY_DEVICES to "设备空间", TargetProfile.WIRELESS_SETTINGS to "无线设置",
)

private fun scopeGranted(scope: ModuleScope.View, target: TargetProfile): Boolean = when (target) {
    TargetProfile.HEALTH -> scope.healthGranted()
    TargetProfile.CLOCK -> scope.clockGranted()
    TargetProfile.CALENDAR -> scope.calendarGranted()
    TargetProfile.UMS -> scope.umsGranted()
    TargetProfile.MY_DEVICES -> scope.myDevicesGranted()
    TargetProfile.WIRELESS_SETTINGS -> scope.wirelessGranted()
}

private fun capabilityText(health: HealthHostControl.Reply?, value: String?, supported: String): String = when {
    health?.reachable() != true -> "待运动健康上线"
    value?.startsWith("SUPPORTED_") == true -> supported
    value == "UNSUPPORTED" -> "不支持"
    value == "WATCH_DISCONNECTED" -> "手表未连接"
    else -> "待确认"
}

private fun LazyListScope.compatibilityPage(state: WatchLinkUiState, onRawCommandDebugEnable: (Boolean) -> Unit) {
    val health = state.healthHost
    val clock = state.clockHost
    val calendar = state.calendarHost
    val scope = state.scope
    item("capabilities-title") { SectionTitle("手表能力支持") }
    item("capabilities-card") {
        Card(Modifier.fillMaxWidth()) {
            BasicComponent(title = "实况窗", summary = liveSupportSimple(health))
            HorizontalDivider()
            BasicComponent(title = "静默推送", summary = capabilityText(health, health?.silentPushWatchSupport(), "支持（bit 94）"))
            HorizontalDivider()
            BasicComponent(title = "实时睡眠", summary = capabilityText(health, health?.sleepWatchSupport(), "支持（bit 136）"))
            HorizontalDivider()
            BasicComponent(title = "Wi-Fi 同步", summary = wifiSupportSimple(health))
        }
    }
    item("channels-title") { SectionTitle("通道与联动状态") }
    item("channels-card") {
        Card(Modifier.fillMaxWidth()) {
            BasicComponent(title = "提醒下发方式", summary = dispatchModeText(health?.lastDispatchMode() ?: clock?.dispatchMode()))
            HorizontalDivider()
            BasicComponent(title = "表端按键回程", summary = actionSourceText(health?.lastActionSource() ?: clock?.actionSource()))
            HorizontalDivider()
            BasicComponent(title = "实况窗通道", summary = liveDiagnosticsText(health))
            HorizontalDivider()
            BasicComponent(title = "入睡联动", summary = sleepDndDiagnosticsText(health))
            HorizontalDivider()
            BasicComponent(title = "Wi-Fi 通道", summary = wifiDiagnosticsText(health))
        }
    }

    item("symbols-title") { SectionTitle("宿主进程与符号解析") }
    item("symbols-card") {
        Card(Modifier.fillMaxWidth()) {
            BasicComponent(title = "运动健康进程", summary = ":PhoneService：${targetRuntimeText(scope, TargetProfile.HEALTH)}\n:DaemonService：${daemonRuntimeText(scope)}")
            HorizontalDivider()
            if (scope != null && scope.runningProcesses().isNotEmpty()) {
                BasicComponent(
                    title = "已加载模块的宿主进程",
                    summary = scope.runningProcesses().joinToString("\n") { process ->
                        "${process.name()} (PID ${process.pid()}) · ${process.runtime().state()} · code${process.runtime().loadedVersionCode()}"
                    }
                )
                HorizontalDivider()
            }
            BasicComponent(title = "时钟适配", summary = clockResilienceText(clock))
            HorizontalDivider()
            BasicComponent(title = "日历适配", summary = calendarResilienceText(calendar))
            HorizontalDivider()
            BasicComponent(title = "运动健康适配", summary = healthResilienceText(health))
            HorizontalDivider()
            BasicComponent(title = "远程配置读取", summary = remotePrefsDetail(state))
        }
    }

    item("debug-raw-title") { SectionTitle("开发者调试") }
    item("debug-raw-card") {
        Card(Modifier.fillMaxWidth()) {
            SwitchRow(
                title = "自定义指令调试",
                summary = "高风险：允许通过 ADB 广播（${BuildConfig.APPLICATION_ID}.debug.SEND_RAW_COMMAND）向手表发送底层蓝牙指令，错误指令可能导致手表异常或恢复出厂设置，仅限开发者调试使用。",
                checked = state.effectiveRawCommandDebugEnabled,
                enabled = state.canToggleRawCommandDebug,
                onCheckedChange = onRawCommandDebugEnable,
            )
        }
    }

}

private fun LazyListScope.runtimeOverview(state: WatchLinkUiState, onHotReload: (Boolean) -> Unit, onRefresh: () -> Unit) {
    val scope = state.scope
    item("overview-title") { SectionTitle("运行概览") }
    item("overview-card") {
        Card(Modifier.fillMaxWidth()) {
            BasicComponent(title = "手表状态", summary = watchStateSimple(state.healthHost))
            HorizontalDivider()
            BasicComponent(title = "运行环境", summary = frameworkSummaryText(scope) +
                if (scope?.remotePrefsSupported() == true) " · 远程配置已启用" else " · 远程配置不可用")
            HorizontalDivider()
            BasicComponent(
                title = "热重载宿主",
                summary = when {
                    scope == null -> "正在查询 LSPosed 服务。"
                    scope.targetQuery() == ModuleScope.TargetQueryState.DISCONNECTED -> "未连接到 LSPosed 服务。"
                    scope.targetQuery() == ModuleScope.TargetQueryState.QUERY_FAILED -> "读取运行中宿主失败，请刷新重试。"
                    scope.targetQuery() == ModuleScope.TargetQueryState.UNSUPPORTED -> "当前框架不支持热重载，请手动重启宿主。"
                    !scope.canHotReloadAny() -> "暂无运行中的可热重载宿主。"
                    scope.hasStaleTarget() -> "检测到旧版本宿主，点击即可热重载（响铃中自动延后）。"
                    else -> "手动重载运行中宿主（响铃中自动延后）"
                },
                endActions = {
                    TextButton(
                        if (state.reloading) "重载中…" else "热重载",
                        { onHotReload(false) },
                        enabled = !state.reloading && scope?.canHotReloadAny() == true
                    )
                }
            )
            HorizontalDivider()
            Menu("刷新全部状态", "重新查询作用域、宿主与手表状态", onRefresh)
        }
    }
}

@Composable
private fun RingHistoryItem(
    at: Long,
    delivery: String,
    action: String,
    actionResult: String,
    close: String,
    subject: String,
) {
    val stamp = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM) }
    val actionLabel = when (action) {
        "SNOOZE" -> "延后"
        "DISMISS" -> "停止"
        else -> ""
    }
    BasicComponent(
        title = "$subject · ${stamp.format(Date(at))}",
        summary = buildList {
            add(deliverySummarySimple(delivery, subject))
            if (actionLabel.isNotEmpty()) {
                add(when (actionResult) {
                    "VERIFIED" -> "表端点击「$actionLabel」，手机已同步$actionLabel。"
                    "REJECTED" -> "收到表端「$actionLabel」，手机未执行。"
                    else -> "收到表端「$actionLabel」，结果待核对。"
                })
            }
            when (close) {
                "OUTBOUND" -> add("手机响铃结束后，手表提醒已提交关闭请求。")
                "SENT" -> add("已通知手表关闭本次提醒。")
                "UNCERTAIN" -> add("手表提醒关闭结果待核对。")
            }
        }.joinToString("\n")
    )
}

@Composable
private fun ScopeActions(
    scope: ModuleScope.View?,
    onRequest: () -> Unit,
    onClock: () -> Unit,
    onHealth: () -> Unit,
    onRefresh: () -> Unit,
) {
    val guidance = when {
        scope?.requestPending() == true -> "请在 LSPosed 弹窗中同意「系统时钟」与「华为运动健康」。"
        scope?.requestResult() == "DENIED" -> "上次申请未通过，可重试或在 LSPosed 中手动勾选。"
        scope?.frameworkConnected() != true -> "请在 LSPosed 启用 WatchLink，并勾选「系统时钟」与「华为运动健康」。"
        scope.configured() -> "作用域已勾选，请重启未生效的宿主后返回刷新。"
        else -> "自动向 LSPosed 申请「系统时钟」与「华为运动健康」作用域。"
    }
    if (scope?.requestPending() == true) {
        BasicComponent(title = "等待 LSPosed 授权", summary = guidance)
    } else if (scope?.configured() == true) {
        Menu("刷新生效状态", guidance, onRefresh)
    } else {
        Menu("申请时钟与运动健康作用域", guidance, onRequest)
    }
    if (scope?.configured() == true && !scope.clockActive()) {
        HorizontalDivider()
        Menu("打开系统时钟", "启动系统时钟以加载模块", onClock)
    }
    if (scope?.configured() == true && !scope.healthActive()) {
        HorizontalDivider()
        Menu("打开华为运动健康", "启动运动健康并保持手表连接", onHealth)
    }
}

private fun LazyListScope.guidePage() {
    val groups = listOf(
        "快速上手" to listOf(
            "1. 勾选作用域" to "在 LSPosed 中启用 WatchLink，按需勾选对应宿主（也可在「状态与诊断」中直接申请）",
            "2. 生效与热重载" to "首次勾选后重启已勾选宿主；后续模块更新可在「状态与诊断」一键热重载",
            "3. 按需开启功能" to "所有功能默认关闭，配置完成后可直接关闭应用",
        ),
        "作用域对应功能" to listOf(
            "系统时钟" to "手机闹钟、倒计时双向同步",
            "华为运动健康" to "表端通信、通知管理、电量提醒、入睡联动、后台净化",
            "系统日历" to "日程与待办强提醒同步",
            "智慧服务" to "ColorOS 流体云与游戏闪回同步",
            "设备空间" to "设备空间卡片、桌面卡片与控制中心手表磁贴",
            "无线设置" to "新连 Wi-Fi 免 Root 自动同步",
        ),
        "排查建议" to listOf(
            "未能同步" to "确认华为运动健康后台正常且手表保持连接，可在「状态与诊断」发送测试提醒验证链路",
            "后台净化生效" to "修改净化开关后需停止华为运动健康，建议全部开启后重启手机一次",
            "反馈问题" to "可在「状态与诊断」导出脱敏诊断日志（不含个人通知正文、日程原文与设备号）",
        ),
    )
    groups.forEach { (title, entries) ->
        item("guide-title-$title") { SectionTitle(title) }
        item("guide-group-$title") {
            Card(Modifier.fillMaxWidth()) {
                entries.forEachIndexed { index, (name, summary) ->
                    if (index > 0) HorizontalDivider()
                    BasicComponent(title = name, summary = summary)
                }
            }
        }
    }
}

private fun LazyListScope.aboutPage(
    state: WatchLinkUiState,
    onCoolapk: () -> Unit,
    onGitHub: () -> Unit,
    onCheckUpdate: () -> Unit,
    onDownloadInstallUpdate: () -> Unit,
    onCancelUpdateDownload: () -> Unit,
    onOpenReleasePage: () -> Unit,
) {
    item("about-title") { SectionTitle("关于") }
    item("about-card") {
        Card(Modifier.fillMaxWidth()) {
            BasicComponent(
                title = "版本信息",
                summary = "WatchLink v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})\n" +
                    "包名：${BuildConfig.APPLICATION_ID}\n" +
                    "框架：LSPosed API ${BuildConfig.XPOSED_TARGET_API}（兼容 API ${BuildConfig.XPOSED_MIN_API}）"
            )
            HorizontalDivider()
            UpdateCheckSection(
                update = state.appUpdate,
                onCheckUpdate = onCheckUpdate,
                onDownloadInstallUpdate = onDownloadInstallUpdate,
                onCancelUpdateDownload = onCancelUpdateDownload,
                onOpenReleasePage = onOpenReleasePage,
            )
            HorizontalDivider()
            Menu("GitHub 项目主页", ReleaseUpdateModel.REPO_URL, onGitHub)
            HorizontalDivider()
            Menu("作者酷安主页", "查看更新日志与问题反馈", onCoolapk)
        }
    }
}

@Composable
private fun UpdateCheckSection(
    update: AppUpdateUiState,
    onCheckUpdate: () -> Unit,
    onDownloadInstallUpdate: () -> Unit,
    onCancelUpdateDownload: () -> Unit,
    onOpenReleasePage: () -> Unit,
) {
    val busy = update.status == AppUpdateStatus.CHECKING || update.status == AppUpdateStatus.DOWNLOADING
    val summary = when (update.status) {
        AppUpdateStatus.IDLE -> "当前版本 v${BuildConfig.VERSION_NAME}，通过国内 CDN 检测 GitHub 新版本"
        AppUpdateStatus.CHECKING -> "正在通过国内 CDN 检测最新版本…"
        AppUpdateStatus.UP_TO_DATE -> {
            val src = update.release?.sourceLabel()?.takeIf { it.isNotBlank() }?.let { " · 节点 $it" }.orEmpty()
            "当前已是最新版本 v${BuildConfig.VERSION_NAME}$src"
        }
        AppUpdateStatus.AVAILABLE -> {
            val ver = update.release?.versionName().orEmpty()
            val size = ReleaseUpdateModel.formatBytes(update.release?.apkSizeBytes() ?: -1L)
                .takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
            "发现新版本 v$ver$size"
        }
        AppUpdateStatus.DOWNLOADING -> {
            val mirror = update.activeMirror.takeIf { it.isNotBlank() }?.let { "（$it）" }.orEmpty()
            if (update.totalBytes > 0L) {
                val pct = ((update.downloadedBytes * 100L) / update.totalBytes).coerceIn(0L, 100L)
                "正在下载更新$mirror $pct% · ${ReleaseUpdateModel.formatBytes(update.downloadedBytes)} / ${ReleaseUpdateModel.formatBytes(update.totalBytes)}"
            } else if (update.downloadedBytes > 0L) {
                "正在下载更新$mirror ${ReleaseUpdateModel.formatBytes(update.downloadedBytes)}"
            } else {
                "正在连接下载节点$mirror…"
            }
        }
        AppUpdateStatus.READY_TO_INSTALL -> {
            val ver = update.release?.versionName().orEmpty()
            "v$ver 安装包已校验就绪，点击下方按钮安装"
        }
        AppUpdateStatus.ERROR -> update.errorMessage ?: "检测更新失败，点此重试"
    }

    val endActionLabel = when (update.status) {
        AppUpdateStatus.CHECKING -> "检测中"
        AppUpdateStatus.DOWNLOADING -> "下载中"
        AppUpdateStatus.ERROR -> "重试"
        else -> "检测"
    }

    BasicComponent(
        title = "检查更新",
        summary = summary,
        enabled = !busy,
        onClick = if (busy) null else onCheckUpdate,
        endActions = {
            TextButton(
                text = endActionLabel,
                enabled = !busy,
                onClick = onCheckUpdate,
            )
        },
    )

    val showPanel = update.status == AppUpdateStatus.AVAILABLE
        || update.status == AppUpdateStatus.DOWNLOADING
        || update.status == AppUpdateStatus.READY_TO_INSTALL
        || update.status == AppUpdateStatus.ERROR
    ExpandableSection(visible = showPanel) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (update.status == AppUpdateStatus.DOWNLOADING) {
                val fraction = if (update.totalBytes > 0L) {
                    (update.downloadedBytes.toFloat() / update.totalBytes.toFloat()).coerceIn(0f, 1f)
                } else 0f
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(InterfaceColors.surfaceContainerHighest),
                ) {
                    if (fraction > 0f) {
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .fillMaxWidth(fraction)
                                .clip(RoundedCornerShape(3.dp))
                                .background(InterfaceColors.primary),
                        )
                    }
                }
            }

            val notes = update.release?.notes().orEmpty()
            if (notes.isNotBlank() && update.status != AppUpdateStatus.ERROR) {
                Text(
                    text = notes,
                    fontSize = 12.sp,
                    color = InterfaceColors.onSurfaceVariantSummary,
                )
            }

            if (!update.errorMessage.isNullOrBlank() && update.status != AppUpdateStatus.ERROR) {
                Text(
                    text = update.errorMessage,
                    fontSize = 12.sp,
                    color = InterfaceColors.error,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                when (update.status) {
                    AppUpdateStatus.AVAILABLE -> {
                        TextButton(
                            text = if (!update.release?.apkUrl().isNullOrBlank()) "下载并安装" else "前往下载",
                            onClick = onDownloadInstallUpdate,
                        )
                        TextButton(
                            text = "在浏览器打开",
                            onClick = onOpenReleasePage,
                        )
                    }
                    AppUpdateStatus.DOWNLOADING -> {
                        TextButton(
                            text = "取消下载",
                            onClick = onCancelUpdateDownload,
                        )
                    }
                    AppUpdateStatus.READY_TO_INSTALL -> {
                        TextButton(
                            text = "立即安装",
                            onClick = onDownloadInstallUpdate,
                        )
                        TextButton(
                            text = "重新检测",
                            onClick = onCheckUpdate,
                        )
                    }
                    AppUpdateStatus.ERROR -> {
                        TextButton(
                            text = "重新检测",
                            onClick = onCheckUpdate,
                        )
                        TextButton(
                            text = "前往 Releases",
                            onClick = onOpenReleasePage,
                        )
                    }
                    else -> Unit
                }
            }
        }
    }
}

@Composable
internal fun ExpandableSection(
    visible: Boolean,
    content: @Composable () -> Unit,
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(animationSpec = tween(durationMillis = 190, easing = FastOutSlowInEasing)) +
            expandVertically(
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMediumLow,
                ),
                expandFrom = Alignment.Top,
            ),
        exit = fadeOut(animationSpec = tween(durationMillis = 140, easing = FastOutSlowInEasing)) +
            shrinkVertically(
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMedium,
                ),
                shrinkTowards = Alignment.Top,
            ),
    ) {
        Column(Modifier.fillMaxWidth()) {
            content()
        }
    }
}

@Composable
internal fun SwitchRow(
    title: String,
    summary: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    BasicComponent(
        title = title,
        summary = summary,
        onClick = if (enabled) { { onCheckedChange(!checked) } } else null,
        endActions = { Switch(checked = checked, enabled = enabled, onCheckedChange = onCheckedChange) }
    )
}

private fun liveSupportSimple(health: HealthHostControl.Reply?): String = when {
    health == null || !health.reachable() -> "待运动健康上线"
    else -> when (health.liveWatchSupport()) {
        "SUPPORTED_LIVE_LEVEL" -> "已支持原生实况窗（bit 84 + 219）"
        "SUPPORTED_BASIC" -> "已支持基础实况窗（bit 84）"
        "UNSUPPORTED" -> "手表不支持实况窗"
        "WATCH_DISCONNECTED" -> "手表未连接"
        else -> "待确认"
    }
}

private fun liveSkipReason(result: String?): String? = when (result) {
    "MASTER_DENIED" -> "请检查华为运动健康的通知总开关"
    "APP_DENIED" -> "对应应用未通过通知检查。请在华为运动健康允许该应用通知"
    "ORIGIN_DENIED" -> "发布通知的应用未通过检查。请在华为运动健康允许该来源的通知"
    "ACCESS_UNAVAILABLE" -> "未能读取华为运动健康的通知设置"
    "QUIET" -> "已按当前静音策略暂停同步"
    else -> null
}

private fun liveResultSimple(result: String?, source: String?): String {
    val src = when (source) {
        "UMS" -> "流体云"
        "DAEMON" -> "实况通知"
        "CLOCK_TIMER" -> "倒计时"
        "TEST" -> "实况测试"
        else -> ""
    }
    val msg = liveSkipReason(result) ?: when (result) {
        "OPENED" -> "已提交实况窗"
        "SUBMITTED" -> "已提交实况窗状态（未确认手表展示）"
        "PENDING_RETRY" -> "实况窗状态待重试或重连恢复"
        "UPDATED" -> "已提交静默更新"
        "CLOSED" -> "已提交关闭请求"
        "WATCH_DISCONNECTED" -> "未连接手表"
        "UNSUPPORTED_WATCH" -> "手表不支持"
        "DISABLED" -> "开关已关闭"
        "BG_RESTRICTED" -> "后台受限且直发不可用"
        "FAILED" -> "推送失败"
        else -> ""
    }
    return if (msg.isEmpty()) "" else if (src.isEmpty()) msg else "$src · $msg"
}

internal fun liveDiagnosticsText(health: HealthHostControl.Reply?): String {
    if (health == null || !health.reachable()) return "待运动健康上线"
    val cap = liveSupportSimple(health)
    val last = liveResultSimple(health.liveLastResult(), health.liveLastSource())
    return buildString {
        append(cap).append(" · 活跃 ").append(health.liveActiveCount()).append(" 条")
        if (last.isNotEmpty()) {
            append("\n最近记录为 ").append(last)
            if (liveSkipReason(health.liveLastResult()) == null && health.liveDispatchMode() != "NONE") {
                append("（").append(dispatchModeText(health.liveDispatchMode())).append("）")
            }
        }
    }
}

private fun liveTestStateSummary(state: String, mode: String): String = when (state) {
    "IDLE" -> "发送模拟配送实况窗（35% 弹窗 → 6 秒静默更新至 80% → 14 秒关闭）。"
    "OPENED" -> "已提交 35% 模拟实况窗（${dispatchModeText(mode)}），6 秒后更新…"
    "UPDATED" -> "已提交 80% 静默更新，即将自动关闭…"
    "CLOSED" -> "已提交测试实况窗关闭请求（${dispatchModeText(mode)}）。"
    "WATCH_UNAVAILABLE" -> "未检测到支持实况窗的已连接手表。"
    else -> "测试未成功，请确认手表连接或热重载后重试。"
}

private fun sleepDndDiagnosticsText(health: HealthHostControl.Reply?): String {
    if (health == null || !health.reachable()) return "待运动健康上线"
    val cap = when (health.sleepWatchSupport()) {
        "SUPPORTED_136" -> "实时睡眠（bit 136）"
        "UNSUPPORTED" -> "未声明 bit 136"
        "WATCH_DISCONNECTED" -> "手表未连接"
        else -> "睡眠能力待确认"
    }
    val silentCap = when (health.silentPushWatchSupport()) {
        "SUPPORTED_94" -> "静默推送（bit 94）"
        "UNSUPPORTED" -> "未声明 bit 94"
        "WATCH_DISCONNECTED" -> "手表未连接"
        else -> "静默能力待确认"
    }
    val hook = if (health.sleepHookReady()) "睡眠监听就绪" else "睡眠监听降级"
    val policy = if (health.dndPolicyAccess()) "免打扰权限就绪" else "缺少免打扰权限"
    val last = when (health.sleepLastEvent()) {
        "FALL_ASLEEP_DND_ON" -> "入睡已开启手机免打扰"
        "FALL_ASLEEP_SKIP_ALREADY_DND" -> "入睡时手机已免打扰（已跳过）"
        "FALL_ASLEEP_MEDIA_PAUSED" -> "入睡已暂停手机媒体播放"
        "FALL_ASLEEP_VIDEO_STOPPED" -> "入睡已处理目标视频或直播"
        "WAKE_UP_DND_OFF" -> "醒来已退出手机免打扰"
        "WAKE_UP_SKIP_ALREADY_OFF" -> "醒来时手机未开免打扰（已跳过）"
        "WAKE_UP_SKIP_NOT_OWNED" -> "醒来已跳过"
        "DND_REQUESTED" -> "已请求切换免打扰，正在核对手机状态"
        "DND_UNCONFIRMED" -> "未能确认手机已切换免打扰"
        "NO_POLICY_ACCESS" -> "缺少免打扰权限"
        "FAILED" -> "切换免打扰失败"
        else -> ""
    }
    val stamp = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM)
    val fallAsleepText = if (health.sleepLastFallAsleepAt() > 0L) {
        stamp.format(Date(health.sleepLastFallAsleepAt()))
    } else "暂无记录"
    val wakeUpText = if (health.sleepLastWakeUpAt() > 0L) {
        stamp.format(Date(health.sleepLastWakeUpAt()))
    } else "暂无记录"
    return buildString {
        append(silentCap).append(" · ").append(cap)
        append("\n").append(hook).append(" · ").append(policy)
        append("\n最近入睡：").append(fallAsleepText)
        append("\n最近醒来：").append(wakeUpText)
        if (last.isNotEmpty()) append("\n最近联动：").append(last)
    }
}

private fun wifiSupportSimple(health: HealthHostControl.Reply?): String = when {
    health == null || !health.reachable() -> "待运动健康上线"
    else -> when (health.wifiWatchSupport()) {
        "SUPPORTED_NEW" -> "已支持新版同步（bit 241）"
        "SUPPORTED_LEGACY" -> "已支持标准同步"
        "SUPPORTED_UNKNOWN_CAP" -> "已支持 Wi-Fi 同步"
        "UNSUPPORTED" -> "手表不支持 Wi-Fi 同步"
        "WATCH_DISCONNECTED" -> "手表未连接"
        else -> "待确认"
    }
}

private fun wifiResultSimple(result: String?, source: String?): String {
    val src = when (source) {
        "BULK_1A" -> "批量"
        "AUTO_1B" -> "自动"
        else -> ""
    }
    val msg = when (result) {
        "SENDING" -> "同步中…"
        "ACK_OK" -> "手表已确认（100000）"
        "SENT_NO_ACK_HOOK" -> "已发送，手表未确认（无回执监听）"
        "RECENT_UNCONFIRMED" -> "上次发送未确认，稍后可重试"
        "SKIPPED_DUP" -> "已同步过，已跳过"
        "ACK_FAIL" -> "手表返回失败"
        "ACK_PENDING" -> "等待上一项回执，手表重新连接后也可重试"
        "ACK_TIMEOUT" -> "等待手表回执超时"
        "WATCH_DISCONNECTED" -> "手表未连接"
        "UNSUPPORTED_WATCH" -> "手表不支持"
        "UNSUPPORTED_NETWORK" -> "不支持的网络类型"
        "WIRELESS_UNANSWERED" -> "无线设置未应答"
        "NOT_CONNECTED" -> "当前未连接 Wi-Fi"
        "DISABLED" -> "自动同步已关闭"
        "DIRECT_UNAVAILABLE" -> "直发通道未就绪"
        "FAILED" -> "同步失败"
        else -> ""
    }
    return if (msg.isEmpty()) "" else if (src.isEmpty()) msg else "$src · $msg"
}

private fun wifiBulkItemStatusText(status: String): String = when (status) {
    "PENDING" -> "排队中"
    "SENDING" -> "同步中…"
    "ACK_OK" -> "已确认"
    "SENT_NO_ACK_HOOK" -> "已发送，未确认"
    "RECENT_UNCONFIRMED" -> "近期已发送，未确认"
    "SKIPPED_DUP" -> "此前已确认"
    "ACK_FAIL" -> "手表拒绝"
    "ACK_PENDING" -> "等待上一项回执"
    "ACK_TIMEOUT" -> "超时"
    "WATCH_DISCONNECTED" -> "未连接"
    "UNSUPPORTED_WATCH" -> "手表不支持"
    "UNSUPPORTED_NETWORK" -> "不支持"
    "HEALTH_UNREACHABLE" -> "健康未应答"
    "FAILED", "DIRECT_UNAVAILABLE" -> "失败"
    else -> ""
}

private fun wifiDiagnosticsText(health: HealthHostControl.Reply?): String {
    if (health == null || !health.reachable()) return "待运动健康上线"
    val cap = wifiSupportSimple(health)
    val ack = if (health.wifiAckReady()) "回执就绪" else "回执降级"
    val last = wifiResultSimple(health.wifiLastResult(), health.wifiLastSource())
    return buildString {
        append(cap).append(" · ").append(ack).append(" · 已同步 ").append(health.wifiSyncedCount()).append(" 个")
        if (last.isNotEmpty()) append("\n最近：").append(last)
    }
}

private fun watchStateSimple(health: HealthHostControl.Reply?): String {
    if (health == null || !health.reachable()) return "待运动健康上线"
    val base = when (health.watchState()) {
        "READY_SUPPORTED_ON" -> "已连接，支持协同"
        "READY_SUPPORTED_UNSET" -> "已连接，首次响铃自动启用"
        "READY_SUPPORTED_OFF" -> "已连接，协同开关已关闭"
        "READY_UNSUPPORTED" -> "设备不支持原生协同"
        "READY_DEVICE_MISMATCH" -> "多设备或主设备不一致"
        "WATCH_DISCONNECTED" -> "手表未连接"
        "DEGRADED" -> "兼容模式"
        else -> "待确认"
    }
    if (!health.watchConnected()) return base
    val parts = buildList {
        if (health.watchName().isNotEmpty()) add(health.watchName())
        add(base)
        if (health.watchBattery() >= 0) {
            add(if (health.watchCharging()) "充电中 ${health.watchBattery()}%" else "电量 ${health.watchBattery()}%")
        } else if (health.watchCharging()) {
            add("充电中")
        }
    }
    return parts.joinToString(" · ")
}

private fun frameworkSummaryText(scope: ModuleScope.View?): String {
    if (scope == null || !scope.frameworkConnected()) return "未连接到 LSPosed 服务"
    val name = scope.frameworkName().ifEmpty { "LSPosed" }
    val ver = if (scope.frameworkVersion().isEmpty()) "" else " ${scope.frameworkVersion()}"
    if (scope.frameworkApiVersion() == 0) return "$name$ver · 无法读取 API 版本"
    val apiLabel = if (scope.supportsApi102()) "API ${scope.frameworkApiVersion()}（支持热重载）"
    else "API ${scope.frameworkApiVersion()}（兼容模式）"
    return "$name$ver · $apiLabel"
}

private fun targetRuntimeText(scope: ModuleScope.View?, target: TargetProfile): String {
    if (scope == null) return "检查中"
    val active = when (target) {
        TargetProfile.CLOCK -> scope.clockActive()
        TargetProfile.CALENDAR -> scope.calendarActive()
        TargetProfile.HEALTH -> scope.healthActive()
        TargetProfile.WIRELESS_SETTINGS -> scope.wirelessActive()
        TargetProfile.UMS -> scope.umsActive()
        TargetProfile.MY_DEVICES -> scope.myDevicesActive()
    }
    val runtime = when (target) {
        TargetProfile.CLOCK -> scope.clockRuntime()
        TargetProfile.CALENDAR -> scope.calendarRuntime()
        TargetProfile.HEALTH -> scope.healthRuntime()
        TargetProfile.WIRELESS_SETTINGS -> scope.wirelessRuntime()
        TargetProfile.UMS -> scope.umsRuntime()
        TargetProfile.MY_DEVICES -> scope.myDevicesRuntime()
    }
    if (scope.frameworkConnected() && !scopeGranted(scope, target)) return "未勾选（点击申请）"
    val witness = when {
        target == TargetProfile.HEALTH && active && runtime.state() == "UP_TO_DATE" && scope.daemonRuntime().state() == "UP_TO_DATE" -> "双进程就绪"
        active -> "已应答"
        target == TargetProfile.CLOCK -> "空闲待唤醒"
        else -> "未运行"
    }
    if (!scope.supportsApi102() || runtime.state() == "UNSUPPORTED") {
        return witness
    }
    val codeNote = if (runtime.loadedVersionCode() > 0) " · code ${runtime.loadedVersionCode()}" else ""
    val stateLabel = when (runtime.state()) {
        "UP_TO_DATE" -> "最新"
        "STALE" -> "旧版本，建议热重载"
        "RELOADING" -> "热重载中"
        "FAILED" -> "加载失败，建议重载"
        "ABSENT" -> "未运行"
        else -> runtime.state()
    }
    return "$stateLabel$codeNote · $witness"
}

private fun daemonRuntimeText(scope: ModuleScope.View?): String {
    if (scope == null) return "检查中"
    if (!scope.supportsApi102() || scope.daemonRuntime().state() == "UNSUPPORTED") {
        return "按需随通知监听加载"
    }
    val runtime = scope.daemonRuntime()
    val codeNote = if (runtime.loadedVersionCode() > 0) " · code ${runtime.loadedVersionCode()}" else ""
    val stateLabel = when (runtime.state()) {
        "UP_TO_DATE" -> "最新"
        "STALE" -> "旧版本，建议热重载"
        "RELOADING" -> "热重载中"
        "FAILED" -> "加载失败，建议重载"
        "ABSENT" -> "未运行"
        else -> runtime.state()
    }
    return "$stateLabel$codeNote"
}

private fun clockResilienceText(clock: ClockHostControl.Reply?): String {
    if (clock == null || !clock.reachable()) return "待系统时钟上线"
    val source = when (clock.symbolSource()) {
        "CACHE" -> "缓存命中"
        "DEX_SCAN" -> "DEX 自动解析"
        else -> "未知"
    }
    val contract = if (clock.localClockControl()) "反控契约已校验" else "反控已保护禁用"
    return "$source · $contract"
}

private fun calendarResilienceText(calendar: CalendarHostControl.Reply?): String {
    if (calendar == null || !calendar.reachable()) return "未启用或待日历上线"
    val source = when (calendar.symbolSource()) {
        "CACHE" -> "缓存命中"
        "DEX_SCAN" -> "DEX 自动解析"
        else -> "未知"
    }
    val contract = if (calendar.localCalendarControl()) "反控契约已校验" else "仅单向提醒"
    return "$source · $contract"
}

private fun healthResilienceText(health: HealthHostControl.Reply?): String {
    if (health == null || !health.reachable()) return "待运动健康上线"
    val source = when (health.symbolSource()) {
        "CACHE" -> "缓存命中"
        "FAST_PATH" -> "基线匹配"
        "DEX_SCAN" -> "DEX 自动解析"
        "DEGRADED" -> "零混淆兼容模式"
        else -> "未知"
    }
    val mode = when {
        health.serviceWitness() && health.sdkObserver() -> "原生服务 + SDK 观测"
        health.serviceWitness() -> "原生服务（SDK 降级）"
        else -> "未就绪"
    }
    return "$source · $mode"
}

private fun remotePrefsDetail(state: WatchLinkUiState): String {
    val uiSupport = if (state.scope?.remotePrefsSupported() == true) "支持" else "未检测到"
    val clockSupport = when {
        state.clockHost?.reachable() != true -> "离线"
        state.clockHost.remotePrefs() -> "已读取"
        else -> "本地回退"
    }
    val healthSupport = when {
        state.healthHost?.reachable() != true -> "离线"
        state.healthHost.remotePrefs() -> "已读取"
        else -> "本地回退"
    }
    val calendarPart = if (state.calendarHost?.reachable() == true) {
        " · 日历：" + if (state.calendarHost.remotePrefs()) "已读取" else "本地回退"
    } else ""
    return "设置页：$uiSupport · 时钟：$clockSupport$calendarPart · 健康：$healthSupport"
}

private fun dispatchModeText(mode: String?): String = when (mode) {
    "START_SERVICE" -> "原生服务自启"
    "DIRECT_SDK" -> "SDK 直发回退"
    "SUBMITTED" -> "已提交原生入口"
    "PENDING_RETRY" -> "等待重试或重连"
    "BG_RESTRICTED" -> "后台受限且直发不可用"
    "DENIED" -> "系统拒绝"
    "FAILED" -> "发送失败"
    else -> "暂无记录"
}

private fun actionSourceText(source: String?): String = when (source) {
    "SDK_AND_INTENT" -> "SDK + 原生服务双通道一致"
    "INTENT_ONLY" -> "原生服务回程"
    "SDK_ONLY" -> "SDK 报文观测"
    else -> "暂无记录"
}

private fun testStateSummary(state: String, mode: String, actionSource: String): String = when (state) {
    "IDLE" -> "发送独立「WatchLink 测试」强提醒，验证弹窗与停止/延后按键回传。"
    "SENDING" -> "正在发送测试提醒…"
    "SENT" -> "已提交至运动健康原生服务，等待手表响铃…"
    "SENT_DIRECT" -> "已通过 SDK 直发提交，等待手表响铃…"
    "SERVICE_RECEIVED" -> "运动健康已受理，等待手表显示…"
    "OUTBOUND" -> "运动健康已调用发送接口，手表响铃后请点击「停止」或「延后」。"
    "SNOOZE" -> "测试成功：收到「延后」（${actionSourceText(actionSource)} · ${dispatchModeText(mode)}）。"
    "DISMISS" -> "测试成功：收到「停止」（${actionSourceText(actionSource)} · ${dispatchModeText(mode)}）。"
    "CLOSED" -> "本轮测试已结束（${dispatchModeText(mode)}）。"
    "WATCH_UNAVAILABLE" -> "未检测到支持协同的已连接手表。"
    "BUSY" -> "当前已有进行中的提醒或测试，请稍后再试。"
    "BACKGROUND_RESTRICTED" -> "后台服务受限且直发回退不可用。"
    "DENIED" -> "发送被系统拒绝，可导出日志排查。"
    else -> "测试未完成，请确认手表连接后重试。"
}

private fun deliverySummarySimple(status: String, subject: String): String = when (status) {
    "SENDING" -> "正在推送${subject}到手表…"
    "SENT", "SENT_DIRECT", "SERVICE_RECEIVED" -> "运动健康已受理，等待确认发出。"
    "DISPATCH_UNCONFIRMED", "DELIVERY_UNCONFIRMED" -> "尚未确认闹钟指令发出，请检查手表连接及诊断日志。"
    "ENDED" -> "本次闹钟同步已结束。"
    "OUTBOUND" -> "运动健康已调用${subject}发送接口，手表是否收到尚未确认。"
    "ENDED_BEFORE_OPEN" -> "送达手表前，${subject}已结束。"
    "DISABLED" -> "当时同步开关关闭，未推送。"
    "WATCH_UNAVAILABLE" -> "响铃时手表未连接或不支持协同。"
    "HEALTH_UNANSWERED" -> "运动健康未应答，请确保其后台运行。"
    "HEALTH_STOPPED" -> "响铃时运动健康已停止。"
    "BACKGROUND_RESTRICTED" -> "运动健康后台受限，推送失败。"
    "DENIED" -> "系统拒绝本次推送。"
    "BUSY" -> "已有另一轮提醒进行中，本次已跳过。"
    "FAILED", "UNAVAILABLE" -> "推送失败，可导出日志排查。"
    else -> "已检测到${subject}响铃。"
}

@Composable
internal fun Menu(title: String, summary: String? = null, action: () -> Unit) {
    BasicComponent(
        title = title,
        summary = summary,
        onClick = action,
        endActions = {
            Icon(Next, null, tint = InterfaceColors.onSurfaceVariantSummary, modifier = Modifier.size(18.dp))
        },
    )
}

@Composable
internal fun SectionTitle(text: String) {
    SmallTitle(text, Modifier.semantics { heading() }, insideMargin = PaddingValues(horizontal = 12.dp))
}

private fun arrow(name: String, left: Boolean) = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
    path(
        fill = null, stroke = SolidColor(Color.Black), strokeLineWidth = 1.8f,
        strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round
    ) {
        val edge = if (left) 15f else 9f
        moveTo(edge, 5f)
        lineTo(24f - edge, 12f)
        lineTo(edge, 19f)
    }
}.build()

private val Back = arrow("Back", true)
private val Next = arrow("Next", false)

private fun shield(ready: Boolean) = ImageVector.Builder(if (ready) "Ready" else "Status", 24.dp, 24.dp, 24f, 24f).apply {
    path(
        fill = null, stroke = SolidColor(Color.Black), strokeLineWidth = 1.8f,
        strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round
    ) {
        moveTo(12f, 2.5f); lineTo(20f, 5.5f); verticalLineTo(11.8f)
        curveTo(20f, 16f, 17f, 19.4f, 12f, 21.5f)
        curveTo(7f, 19.4f, 4f, 16f, 4f, 11.8f)
        verticalLineTo(5.5f); close()
        if (ready) {
            moveTo(8.6f, 11.9f); lineTo(11f, 14.3f); lineTo(15.6f, 9.6f)
        } else {
            moveTo(12f, 8f); verticalLineTo(12.6f); moveTo(12f, 15.7f); verticalLineTo(15.8f)
        }
    }
}.build()

private val ShieldReady = shield(true)
private val ShieldStatus = shield(false)

private fun LazyListScope.purificationPage(
    state: WatchLinkUiState,
    onSwitches: (List<String>, Boolean) -> Unit,
    onHours: (String, Int) -> Unit,
) {
    val config = state.purification
    val canSave = state.scope?.remotePrefsSupported() == true && !state.purificationSaving
    val healthVersion = state.checks?.healthVersion
    val versionMismatch = healthVersion != null && healthVersion != HealthPurificationConfig.VERIFIED_HEALTH_VERSION
    val allEnabled = config.allSwitchesEnabled()
    val anyEnabled = config.anySwitchEnabled()
    val enabledGroups = config.uiEnabledCount()

    item("purification-overview") {
        Card(Modifier.fillMaxWidth()) {
            BasicComponent(
                title = when {
                    allEnabled -> "已开启全部净化"
                    anyEnabled -> "已开启 $enabledGroups / ${HealthPurificationConfig.UI_SWITCH_COUNT} 项净化"
                    else -> "后台净化（未开启）"
                },
                summary = "后台仅保留核心连接进程，降低 CPU 与内存占用。修改开关后需停止华为运动健康生效（建议重启手机）。",
            )
            // Keep bulk actions out of BasicComponent's constrained trailing slot.
            // Flow onto another line on narrow windows or with a large system font.
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!allEnabled) {
                    TextButton("全部开启", { onSwitches(HealthPurificationConfig.SWITCH_KEYS, true) }, enabled = canSave)
                }
                if (anyEnabled) {
                    TextButton("全部关闭", { onSwitches(HealthPurificationConfig.SWITCH_KEYS, false) }, enabled = canSave)
                }
            }
            if (versionMismatch) {
                HorizontalDivider()
                BasicComponent(title = "版本提示", summary = "当前运动健康 $healthVersion 与实测基线 ${HealthPurificationConfig.VERIFIED_HEALTH_VERSION} 不同，将按接口逐项检查兼容")
            }
            if (!canSave && !state.purificationSaving) {
                HorizontalDivider()
                BasicComponent(title = "远程配置暂不可用", summary = "请确认 LSPosed 已启用 WatchLink 并勾选华为运动健康")
            }
        }
    }

    item("purification-process-title") { SectionTitle("进程净化") }
    item("purification-process-card") {
        Card(Modifier.fillMaxWidth()) {
            SwitchRow(
                title = "释放闲置主进程",
                summary = "后台空闲时自动释放主进程，保留进行中的运动与活跃服务",
                checked = config.releaseMain(),
                enabled = canSave,
                onCheckedChange = { onSwitches(listOf(HealthPurificationConfig.RELEASE_MAIN), it) },
            )
            HorizontalDivider()
            SwitchRow(
                title = "退后台彻底净化",
                summary = "切后台、锁屏或划卡后释放主进程与辅助进程；运动记录、固件升级或传输时请保持前台",
                checked = config.releaseOnTaskRemoved(),
                enabled = canSave,
                onCheckedChange = { onSwitches(listOf(HealthPurificationConfig.RELEASE_ON_TASK_REMOVED), it) },
            )
        }
    }

    val overheadSummary = buildString {
        append("停用性能/ANR 监控、日志上传、广告预加载及自动更新检查")
        if (config.overheadPartial()) append("（当前仅部分旧项生效，重新开关可同步全部）")
    }

    item("purification-background-title") { SectionTitle("任务精简") }
    item("purification-background-card") {
        Card(Modifier.fillMaxWidth()) {
            SwitchRow(
                title = "关闭监控与启动冗余",
                summary = overheadSummary,
                checked = config.overheadAnyEnabled(),
                enabled = canSave,
                onCheckedChange = { onSwitches(HealthPurificationConfig.OVERHEAD_KEYS, it) },
            )
            HorizontalDivider()
            SwitchRow(
                title = "精简后台周期任务",
                summary = "暂停手机计步与闲置小组件任务，隐藏步数及状态栏通知开启提示，保留手表同步",
                checked = config.throttlePeriodic(),
                enabled = canSave,
                onCheckedChange = { onSwitches(listOf(HealthPurificationConfig.THROTTLE_PERIODIC), it) },
            )
            ExpandableSection(visible = config.throttlePeriodic()) {
                HorizontalDivider()
                PurificationHoursField(
                    title = "后台云同步间隔（小时）",
                    description = "当前：${config.cloudHours()} 小时（默认 ${HealthPurificationConfig.DEFAULT_CLOUD_HOURS} 小时，范围 ${HealthPurificationConfig.MIN_HOURS}–${HealthPurificationConfig.MAX_HOURS} 小时）",
                    key = HealthPurificationConfig.CLOUD_HOURS,
                    hours = config.cloudHours(),
                    enabled = canSave,
                    onSave = onHours,
                )
                HorizontalDivider()
                PurificationHoursField(
                    title = "账号刷新间隔（小时）",
                    description = "当前：${config.tokenHours()} 小时（默认 ${HealthPurificationConfig.DEFAULT_TOKEN_HOURS} 小时；过长可能导致登录失效或云服务延迟）",
                    key = HealthPurificationConfig.TOKEN_HOURS,
                    hours = config.tokenHours(),
                    enabled = canSave,
                    onSave = onHours,
                )
            }
        }
    }
}

@Composable
private fun PurificationHoursField(
    title: String,
    description: String,
    key: String,
    hours: Int,
    enabled: Boolean,
    onSave: (String, Int) -> Unit,
) {
    var input by rememberSaveable(key, hours) { mutableStateOf(hours.toString()) }
    var error by remember(key) { mutableStateOf(false) }
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = title,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
            color = InterfaceColors.onSurface,
        )
        Text(
            text = description,
            fontSize = 12.sp,
            color = InterfaceColors.onSurfaceVariantSummary,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TextField(
                value = input,
                onValueChange = { raw ->
                    input = raw.filter { it.isDigit() }.take(HealthPurificationConfig.MAX_HOURS.toString().length)
                    error = false
                },
                label = "${HealthPurificationConfig.MIN_HOURS} ~ ${HealthPurificationConfig.MAX_HOURS} 小时",
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(1f),
            )
            TextButton(
                text = "保存",
                enabled = enabled && input.isNotBlank(),
                onClick = {
                    val parsed = HealthPurificationConfig.parseHours(input)
                    error = parsed == null
                    if (parsed != null) onSave(key, parsed)
                },
            )
        }
        ExpandableSection(visible = error) {
            Text(
                text = "请输入 ${HealthPurificationConfig.MIN_HOURS} ~ ${HealthPurificationConfig.MAX_HOURS} 之间的整数小时",
                color = InterfaceColors.error,
                fontSize = 12.sp,
            )
        }
    }
}

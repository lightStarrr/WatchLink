package io.github.watchlink

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.AlarmClock
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.net.toUri
import io.github.watchlink.alarm.probe.SenderVerifier
import io.github.watchlink.alarm.probe.TargetProfile
import io.github.watchlink.diagnostics.DiagnosticShare
import io.github.watchlink.notify.SleepVideoStopPolicy
import io.github.watchlink.setup.HealthPurificationConfig
import io.github.watchlink.setup.ModuleScope
import io.github.watchlink.setup.WatchLinkPrefs
import io.github.watchlink.ui.AppUpdateStatus
import io.github.watchlink.ui.AppUpdateUiState
import io.github.watchlink.ui.AppearanceMode
import io.github.watchlink.ui.InterfaceStyle
import io.github.watchlink.ui.HomeChecks
import io.github.watchlink.ui.WatchLinkUiState
import io.github.watchlink.ui.WifiBulkSession
import io.github.watchlink.update.AppUpdater
import io.github.watchlink.update.ReleaseUpdateModel
import io.github.watchlink.validation.CalendarHostControl
import io.github.watchlink.validation.ClockHostControl
import io.github.watchlink.validation.HealthHostControl
import io.github.watchlink.validation.HuaweiReminderService
import io.github.watchlink.wifi.RootWifiConfigReader
import io.github.watchlink.wifi.WifiNetworkRecord
import io.github.watchlink.wifi.WifiSyncWire
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/**
 * Process-local UI state holder shared across MainActivity and SubPageActivity.
 * Runs host polling only while at least one WatchLink Activity is RESUMED; never stays resident in background.
 */
internal object WatchLinkController {
    private const val UI_PREFS_NAME = "watchlink_ui_prefs_v1"
    private const val KEY_APPEARANCE_MODE = "appearance_mode"
    private const val KEY_INTERFACE_STYLE = "interface_style"
    private const val KEY_PREDICTIVE_BACK_ENABLED = "predictive_back_enabled"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var appContext: Context
    private var initialized = false
    private var switchRevision = 0
    private var resumedActivities = 0
    private var pollJob: Job? = null
    private var updateJob: Job? = null

    private var currentUi by mutableStateOf(WatchLinkUiState())
    var ui: WatchLinkUiState
        get() = currentUi
        private set(value) { currentUi = value.retainingConfirmedToggles() }

    fun attach(context: Context) {
        if (!initialized) {
            appContext = context.applicationContext
            val uiPrefs = appContext.getSharedPreferences(UI_PREFS_NAME, Context.MODE_PRIVATE)
            ui = ui.copy(
                predictiveBackEnabled = uiPrefs.getBoolean(KEY_PREDICTIVE_BACK_ENABLED, true),
                interfaceStyle = InterfaceStyle.fromPreference(uiPrefs.getString(KEY_INTERFACE_STYLE, null)),
                appearanceMode = AppearanceMode.fromPreference(uiPrefs.getString(KEY_APPEARANCE_MODE, null)),
            )
            initialized = true
        }
    }

    fun onActivityResumed() {
        resumedActivities++
        if (resumedActivities == 1) {
            startPolling()
        }
    }

    fun onActivityPaused() {
        resumedActivities = (resumedActivities - 1).coerceAtLeast(0)
        if (resumedActivities == 0) {
            pollJob?.cancel()
            pollJob = null
        }
    }

    private fun startPolling() {
        pollJob?.cancel()
        pollJob = scope.launch {
            if (ui.checks == null) {
                ui = ui.copy(readError = false)
            }
            refreshAll(forceScope = true)
            while (true) {
                val activeTest = ui.healthHost?.testState() in setOf(
                    "SENDING", "SENT", "SENT_DIRECT", "SERVICE_RECEIVED", "OUTBOUND",
                ) || ui.healthHost?.liveTestState() in setOf("OPENED", "UPDATED")
                delay(if (activeTest) 1500L else 5000L)
                refreshAll(forceScope = false)
            }
        }
    }

    fun refreshNow() {
        scope.launch { refreshAll(forceScope = true) }
    }

    fun dismissMessage() {
        ui = ui.copy(message = null)
    }

    fun setInterfaceStyle(style: InterfaceStyle) {
        if (ui.interfaceStyle == style) return
        appContext.getSharedPreferences(UI_PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_INTERFACE_STYLE, style.preferenceValue).apply()
        ui = ui.copy(interfaceStyle = style)
    }

    fun setAppearanceMode(mode: AppearanceMode) {
        if (ui.appearanceMode == mode) return
        appContext.getSharedPreferences(UI_PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_APPEARANCE_MODE, mode.preferenceValue).apply()
        ui = ui.copy(appearanceMode = mode)
    }

    fun setPredictiveBackEnabled(enable: Boolean) {
        appContext.getSharedPreferences(UI_PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_PREDICTIVE_BACK_ENABLED, enable)
            .apply()
        ui = ui.copy(predictiveBackEnabled = enable)
    }

    private suspend fun refreshAll(forceScope: Boolean) {
        if (ui.refreshing) return
        ui = ui.copy(refreshing = true)
        try {
            refreshScope(forceScope)
            queryHosts()
            readChecks()
        } finally {
            ui = ui.copy(refreshing = false)
        }
    }

    private suspend fun clockCommand(action: String): ClockHostControl.Reply =
        suspendCancellableCoroutine { continuation ->
            ClockHostControl.send(appContext, action) { reply ->
                if (continuation.isActive) continuation.resume(reply)
            }
        }

    private suspend fun calendarCommand(action: String): CalendarHostControl.Reply =
        suspendCancellableCoroutine { continuation ->
            CalendarHostControl.send(appContext, action) { reply ->
                if (continuation.isActive) continuation.resume(reply)
            }
        }

    private suspend fun healthCommand(action: String): HealthHostControl.Reply =
        suspendCancellableCoroutine { continuation ->
            HealthHostControl.send(appContext, action) { reply ->
                if (continuation.isActive) continuation.resume(reply)
            }
        }

    private suspend fun writeRemoteEnabled(enabled: Boolean): Boolean =
        suspendCancellableCoroutine { continuation ->
            ModuleScope.writeRemoteEnabled(enabled) { ok ->
                if (continuation.isActive) continuation.resume(ok)
            }
        }

    private suspend fun writeRemoteCalendarEnabled(enabled: Boolean): Boolean =
        suspendCancellableCoroutine { continuation ->
            ModuleScope.writeRemoteCalendarEnabled(enabled) { ok ->
                if (continuation.isActive) continuation.resume(ok)
            }
        }

    private suspend fun writeRemoteWifiAutoSyncEnabled(enabled: Boolean): Boolean =
        suspendCancellableCoroutine { continuation ->
            ModuleScope.writeRemoteWifiAutoSyncEnabled(enabled) { ok ->
                if (continuation.isActive) continuation.resume(ok)
            }
        }

    private suspend fun writeRemoteLiveWindowEnabled(enabled: Boolean): Boolean =
        suspendCancellableCoroutine { continuation ->
            ModuleScope.writeRemoteLiveWindowEnabled(enabled) { ok ->
                if (continuation.isActive) continuation.resume(ok)
            }
        }

    private suspend fun writeRemoteGameFlashbackEnabled(enabled: Boolean): Boolean =
        suspendCancellableCoroutine { continuation ->
            ModuleScope.writeRemoteGameFlashbackEnabled(enabled) { ok ->
                if (continuation.isActive) continuation.resume(ok)
            }
        }

    private suspend fun writeRemoteGameFlashbackLeadSec(leadSec: Int): Boolean =
        suspendCancellableCoroutine { continuation ->
            ModuleScope.writeRemoteGameFlashbackLeadSec(leadSec) { ok ->
                if (continuation.isActive) continuation.resume(ok)
            }
        }

    private suspend fun writeRemoteNotifyMuteDndEnabled(enabled: Boolean): Boolean =
        suspendCancellableCoroutine { continuation ->
            ModuleScope.writeRemoteNotifyMuteDndEnabled(enabled) { ok ->
                if (continuation.isActive) continuation.resume(ok)
            }
        }

    private suspend fun writeRemoteNotifySilentPushEnabled(enabled: Boolean): Boolean =
        suspendCancellableCoroutine { continuation ->
            ModuleScope.writeRemoteNotifySilentPushEnabled(enabled) { ok ->
                if (continuation.isActive) continuation.resume(ok)
            }
        }


    private suspend fun writeRemoteNotifySilentFocusEnabled(enabled: Boolean): Boolean =
        suspendCancellableCoroutine { continuation ->
            ModuleScope.writeRemoteNotifySilentFocusEnabled(enabled) { ok ->
                if (continuation.isActive) continuation.resume(ok)
            }
        }

    private suspend fun writeRemoteNotifySilentGameEnabled(enabled: Boolean): Boolean =
        suspendCancellableCoroutine { continuation ->
            ModuleScope.writeRemoteNotifySilentGameEnabled(enabled) { ok ->
                if (continuation.isActive) continuation.resume(ok)
            }
        }

    private suspend fun writeRemoteNotifyDisconnectStageEnabled(enabled: Boolean): Boolean =
        suspendCancellableCoroutine { continuation ->
            ModuleScope.writeRemoteNotifyDisconnectStageEnabled(enabled) { ok ->
                if (continuation.isActive) continuation.resume(ok)
            }
        }

    private suspend fun writeRemoteNotifyBurstThrottleEnabled(enabled: Boolean): Boolean =
        suspendCancellableCoroutine { continuation ->
            ModuleScope.writeRemoteNotifyBurstThrottleEnabled(enabled) { ok ->
                if (continuation.isActive) continuation.resume(ok)
            }
        }

    private suspend fun writeRemoteNotifyBurstThrottleSec(sec: Int): Boolean =
        suspendCancellableCoroutine { continuation ->
            ModuleScope.writeRemoteNotifyBurstThrottleSec(sec) { ok ->
                if (continuation.isActive) continuation.resume(ok)
            }
        }

    private suspend fun writeRemoteBatteryPhoneFullWatchEnabled(enabled: Boolean): Boolean =
        suspendCancellableCoroutine { continuation ->
            ModuleScope.writeRemoteBatteryPhoneFullWatchEnabled(enabled) { ok ->
                if (continuation.isActive) continuation.resume(ok)
            }
        }

    private suspend fun writeRemoteBatteryPhoneLowWatchEnabled(enabled: Boolean): Boolean =
        suspendCancellableCoroutine { continuation ->
            ModuleScope.writeRemoteBatteryPhoneLowWatchEnabled(enabled) { ok ->
                if (continuation.isActive) continuation.resume(ok)
            }
        }

    private suspend fun writeRemoteBatteryPhoneLowThreshold(percent: Int): Boolean =
        suspendCancellableCoroutine { continuation ->
            ModuleScope.writeRemoteBatteryPhoneLowThreshold(percent) { ok ->
                if (continuation.isActive) continuation.resume(ok)
            }
        }

    private suspend fun writeRemoteBatteryWatchFullPhoneEnabled(enabled: Boolean): Boolean =
        suspendCancellableCoroutine { continuation ->
            ModuleScope.writeRemoteBatteryWatchFullPhoneEnabled(enabled) { ok ->
                if (continuation.isActive) continuation.resume(ok)
            }
        }

    private suspend fun writeRemoteBatteryWatchLowPhoneEnabled(enabled: Boolean): Boolean =
        suspendCancellableCoroutine { continuation ->
            ModuleScope.writeRemoteBatteryWatchLowPhoneEnabled(enabled) { ok ->
                if (continuation.isActive) continuation.resume(ok)
            }
        }

    private suspend fun writeRemoteBatteryWatchLowThreshold(percent: Int): Boolean =
        suspendCancellableCoroutine { continuation ->
            ModuleScope.writeRemoteBatteryWatchLowThreshold(percent) { ok ->
                if (continuation.isActive) continuation.resume(ok)
            }
        }

    private suspend fun writeRemoteBatteryWatchChargeThreshold(percent: Int): Boolean =
        suspendCancellableCoroutine { continuation ->
            ModuleScope.writeRemoteBatteryWatchChargeThreshold(percent) { ok ->
                if (continuation.isActive) continuation.resume(ok)
            }
        }

    private suspend fun writeRemoteSleepAutoDndEnabled(enabled: Boolean): Boolean =
        suspendCancellableCoroutine { continuation ->
            ModuleScope.writeRemoteSleepAutoDndEnabled(enabled) { ok ->
                if (continuation.isActive) continuation.resume(ok)
            }
        }

    private suspend fun writeRemoteWakeExitDndEnabled(enabled: Boolean): Boolean =
        suspendCancellableCoroutine { continuation ->
            ModuleScope.writeRemoteWakeExitDndEnabled(enabled) { ok ->
                if (continuation.isActive) continuation.resume(ok)
            }
        }

    private suspend fun writeRemoteSleepPauseMediaEnabled(enabled: Boolean): Boolean =
        suspendCancellableCoroutine { continuation ->
            ModuleScope.writeRemoteSleepPauseMediaEnabled(enabled) { ok ->
                if (continuation.isActive) continuation.resume(ok)
            }
        }

    private suspend fun writeRemoteSleepStopVideoEnabled(enabled: Boolean): Boolean =
        suspendCancellableCoroutine { continuation ->
            ModuleScope.writeRemoteSleepStopVideoEnabled(enabled) { ok ->
                if (continuation.isActive) continuation.resume(ok)
            }
        }

    private suspend fun writeRemoteSleepStopVideoCustomPkgs(raw: String): Boolean =
        suspendCancellableCoroutine { continuation ->
            ModuleScope.writeRemoteSleepStopVideoCustomPkgs(raw) { ok ->
                if (continuation.isActive) continuation.resume(ok)
            }
        }

    private suspend fun writeRemoteMyDevicesCardEnabled(enabled: Boolean): Boolean =
        suspendCancellableCoroutine { continuation ->
            ModuleScope.writeRemoteMyDevicesCardEnabled(enabled) { ok ->
                if (continuation.isActive) continuation.resume(ok)
            }
        }

    private suspend fun writeRemoteMyDevicesTapTarget(target: String): Boolean =
        suspendCancellableCoroutine { continuation ->
            ModuleScope.writeRemoteMyDevicesTapTarget(target) { ok ->
                if (continuation.isActive) continuation.resume(ok)
            }
        }

    private suspend fun writeRemoteRawCommandDebugEnabled(enabled: Boolean): Boolean =
        suspendCancellableCoroutine { continuation ->
            ModuleScope.writeRemoteRawCommandDebugEnabled(enabled) { ok ->
                if (continuation.isActive) continuation.resume(ok)
            }
        }

    private suspend fun syncOneWifi(record: WifiNetworkRecord, force: Boolean): WifiSyncWire.SyncResult =
        suspendCancellableCoroutine { continuation ->
            WifiSyncWire.sendSyncOne(appContext, record, force) { result ->
                if (continuation.isActive) continuation.resume(result)
            }
        }

    private suspend fun hotReloadTargets(onlyStale: Boolean): ModuleScope.HotReloadResult =
        suspendCancellableCoroutine { continuation ->
            ModuleScope.hotReloadTargets(appContext, onlyStale) { outcome ->
                if (continuation.isActive) continuation.resume(outcome)
            }
        }

    private fun hasAnySaving(): Boolean =
        ui.saving || ui.timerSaving || ui.calendarSaving || ui.wifiAutoSaving || ui.liveWindowSaving
            || ui.gameFlashbackSaving || ui.notifyMuteDndSaving || ui.notifySilentPushSaving
            || ui.notifySilentFocusSaving || ui.notifySilentGameSaving || ui.wechatSilentTakeoverSaving
            || ui.notifyRemovalSyncSaving || ui.purificationSaving || ui.notifyDisconnectStageSaving || ui.notifyBurstThrottleSaving
            || ui.batteryPhoneFullWatchSaving || ui.batteryPhoneLowWatchSaving
            || ui.batteryWatchFullPhoneSaving || ui.batteryWatchLowPhoneSaving
            || ui.sleepAutoDndSaving || ui.wakeExitDndSaving || ui.sleepPauseMediaSaving
            || ui.sleepStopVideoSaving || ui.myDevicesCardSaving || ui.rawCommandDebugSaving

    private suspend fun queryHosts() {
        if (hasAnySaving()) return
        val revision = ++switchRevision
        val (clockReply, calendarReply, healthReply) = coroutineScope {
            val clockJob = async { clockCommand(ClockHostControl.QUERY) }
            val calendarJob = async { calendarCommand(CalendarHostControl.QUERY) }
            val healthJob = async { healthCommand(HealthHostControl.QUERY) }
            Triple(clockJob.await(), calendarJob.await(), healthJob.await())
        }
        if (revision == switchRevision) {
            ui = ui.copy(clockHost = clockReply, calendarHost = calendarReply, healthHost = healthReply)
        }
    }

    private suspend fun readChecks() {
        val revision = switchRevision
        val currentClock = ui.clockHost
        val currentCalendar = ui.calendarHost
        val currentHealth = ui.healthHost
        val checks = withContext(Dispatchers.IO) {
            runCatching {
                val clockVersion = readVersion(TargetProfile.CLOCK.packageName)
                val calendarVersion = readVersion(TargetProfile.CALENDAR.packageName)
                val healthVersion = readVersion(TargetProfile.HEALTH.packageName)
                val wirelessVersion = readVersion(TargetProfile.WIRELESS_SETTINGS.packageName)
                val umsVersion = readVersion(TargetProfile.UMS.packageName)
                val myDevicesVersion = readVersion(TargetProfile.MY_DEVICES.packageName)
                HomeChecks(
                    clockVersion = clockVersion,
                    clockTrusted = SenderVerifier.trustedReminderTarget(appContext, TargetProfile.CLOCK),
                    healthVersion = healthVersion,
                    health = HuaweiReminderService.inspectHealthEndpoint(appContext),
                    clockHost = currentClock,
                    healthHost = currentHealth,
                    calendarVersion = calendarVersion,
                    calendarTrusted = SenderVerifier.trustedReminderTarget(appContext, TargetProfile.CALENDAR),
                    calendarHost = currentCalendar,
                    wirelessVersion = wirelessVersion,
                    wirelessTrusted = SenderVerifier.trustedReminderTarget(appContext, TargetProfile.WIRELESS_SETTINGS),
                    umsVersion = umsVersion,
                    umsTrusted = SenderVerifier.trustedReminderTarget(appContext, TargetProfile.UMS),
                    ohealthInstalled = io.github.watchlink.healthsync.HealthSyncConfig.installed(appContext),
                    myDevicesVersion = myDevicesVersion,
                    myDevicesTrusted = SenderVerifier.trustedReminderTarget(appContext, TargetProfile.MY_DEVICES),
                )
            }.getOrNull()
        }
        if (revision == switchRevision) {
            ui = ui.copy(checks = checks, scope = ModuleScope.inspect(), readError = checks == null)
        } else {
            ui = ui.copy(checks = checks, readError = checks == null)
        }
    }

    private fun readVersion(pkg: String): String? = try {
        appContext.packageManager.getPackageInfo(pkg, 0).versionName
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    private suspend fun refreshScope(force: Boolean) {
        val revision = switchRevision
        val scopeView = suspendCancellableCoroutine { continuation ->
            ModuleScope.refresh(appContext, force) { view ->
                if (continuation.isActive) continuation.resume(view)
            }
        }
        if (revision == switchRevision) {
            ui = ui.copy(scope = scopeView)
        }
    }

    fun requestScope() {
        scope.launch {
            val scopeView = withContext(Dispatchers.IO) {
                ModuleScope.request(appContext)
                ModuleScope.inspect()
            }
            ui = ui.copy(scope = scopeView)
        }
    }

    fun requestHostScope(target: TargetProfile) {
        scope.launch {
            val scopeView = withContext(Dispatchers.IO) {
                ModuleScope.requestTarget(appContext, target)
                ModuleScope.inspect()
            }
            ui = ui.copy(scope = scopeView)
        }
    }

    fun requestAllScopes() {
        scope.launch {
            val scopeView = withContext(Dispatchers.IO) {
                ModuleScope.requestAll(appContext)
                ModuleScope.inspect()
            }
            ui = ui.copy(scope = scopeView)
        }
    }

    fun requestCalendarScope() {
        scope.launch {
            val scopeView = withContext(Dispatchers.IO) {
                ModuleScope.requestCalendar(appContext)
                ModuleScope.inspect()
            }
            ui = ui.copy(scope = scopeView)
        }
    }

    fun requestWirelessScope() {
        scope.launch {
            val scopeView = withContext(Dispatchers.IO) {
                ModuleScope.requestWirelessSettings(appContext)
                ModuleScope.inspect()
            }
            ui = ui.copy(scope = scopeView)
        }
    }

    fun requestUmsScope() {
        scope.launch {
            val scopeView = withContext(Dispatchers.IO) {
                ModuleScope.requestUms(appContext)
                ModuleScope.inspect()
            }
            ui = ui.copy(scope = scopeView)
        }
    }

    fun requestMyDevicesScope() {
        scope.launch {
            val scopeView = withContext(Dispatchers.IO) {
                ModuleScope.requestMyDevices(appContext)
                ModuleScope.inspect()
            }
            ui = ui.copy(scope = scopeView)
        }
    }

    fun setLiveWindowEnabled(enable: Boolean) {
        if (ui.liveWindowSaving) return
        ++switchRevision
        ui = ui.copy(
            liveWindowSaving = true,
            pendingToggles = ui.pendingToggles + (WatchLinkPrefs.KEY_LIVE_WINDOW_ENABLED to enable),
            message = null,
        )
        scope.launch {
            val remoteOk = writeRemoteLiveWindowEnabled(enable)
            val healthAction = if (enable) HealthHostControl.ENABLE_LIVE_WINDOW else HealthHostControl.DISABLE_LIVE_WINDOW
            val healthReply = healthCommand(healthAction)
            val scopeNow = withContext(Dispatchers.IO) { ModuleScope.inspect() }
            val saved = remoteOk || (healthReply.reachable() && healthReply.liveWindowEnabled() == enable)
            ui = ui.copy(
                scope = scopeNow,
                healthHost = healthReply,
                liveWindowSaving = false,
                pendingToggles = ui.pendingToggles - WatchLinkPrefs.KEY_LIVE_WINDOW_ENABLED,
                message = when {
                    !saved -> "未能保存流体云 / 实况窗开关状态。请确认 LSPosed 已启用或运动健康在线后再试。"
                    enable && scopeNow.frameworkConnected() && !scopeNow.umsGranted() ->
                        "已开启实况窗同步（支持 Android 实况通知）。如需同步小程序取餐码、美团/饿了么等 ColorOS 流体云，请点击下方「申请智慧服务作用域」。"
                    else -> null
                },
            )
            readChecks()
        }
    }

    fun setIndependentDeliveryEnabled(enabled: Boolean) {
        if (!ui.canToggleIndependentDelivery || enabled && !ui.effectiveLiveWindowEnabled) return
        val key = WatchLinkPrefs.KEY_INDEPENDENT_DELIVERY
        ++switchRevision
        ui = ui.copy(liveWindowSaving = true, pendingToggles = ui.pendingToggles + (key to enabled), message = null)
        scope.launch {
            try {
                val saved = suspendCancellableCoroutine { continuation ->
                    ModuleScope.writeRemoteIndependentDeliveryEnabled(enabled) { ok ->
                        if (continuation.isActive) continuation.resume(ok)
                    }
                }
                val scopeNow = withContext(Dispatchers.IO) { ModuleScope.inspect() }
                ui = ui.copy(scope = scopeNow,
                    message = if (saved) null else "未能保存配送流体云设置，请检查 LSPosed 连接。")
            } finally {
                ui = ui.copy(liveWindowSaving = false, pendingToggles = ui.pendingToggles - key)
            }
        }
    }

    fun setNotifyRemovalSyncEnabled(enabled: Boolean) {
        if (ui.notifyRemovalSyncSaving) return
        val key = WatchLinkPrefs.KEY_NOTIFY_REMOVAL_SYNC_ENABLED
        ++switchRevision
        ui = ui.copy(notifyRemovalSyncSaving = true,
            pendingToggles = ui.pendingToggles + (key to enabled), message = null)
        scope.launch {
            try {
                val saved = suspendCancellableCoroutine { continuation ->
                    ModuleScope.writeNotifyRemovalSyncEnabled(enabled) { ok ->
                        if (continuation.isActive) continuation.resume(ok)
                    }
                }
                ui = ui.copy(scope = ModuleScope.inspect(),
                    message = if (saved) "已保存。通知清理仅对开启后同步的通知生效。" else "保存失败，请确认 LSPosed 远程配置可用。")
            } finally {
                ui = ui.copy(notifyRemovalSyncSaving = false, pendingToggles = ui.pendingToggles - key)
            }
        }
    }

    fun setPurificationSwitches(keys: List<String>, enabled: Boolean) {
        if (keys.isEmpty() || keys.any { !HealthPurificationConfig.SWITCH_KEYS.contains(it) }) return
        val successMessage = when {
            enabled && keys.size == HealthPurificationConfig.SWITCH_KEYS.size ->
                "已开启全部净化开关。需停止华为运动健康后生效，建议重启手机一次。"
            enabled ->
                "已保存。开关需停止华为运动健康后生效，建议全部开启后重启手机一次。"
            else ->
                "已保存。需停止华为运动健康并重新启动后恢复原生状态。"
        }
        savePurification(successMessage, keys.associateWith { enabled }) { callback ->
            ModuleScope.writePurificationSwitches(keys, enabled, callback)
        }
    }

    fun setPurificationHours(key: String, hours: Int) {
        if (!HealthPurificationConfig.isHoursKey(key) || !HealthPurificationConfig.validHours(hours)) return
        savePurification(null) { callback -> ModuleScope.writePurificationHours(key, hours, callback) }
    }

    private fun savePurification(
        successMessage: String?,
        pending: Map<String, Boolean> = emptyMap(),
        write: (java.util.function.Consumer<Boolean>) -> Unit,
    ) {
        if (ui.purificationSaving) return
        ++switchRevision
        ui = ui.copy(purificationSaving = true, pendingToggles = ui.pendingToggles + pending, message = null)
        scope.launch {
            try {
                val saved = suspendCancellableCoroutine { continuation ->
                    write(java.util.function.Consumer<Boolean> { ok ->
                        if (continuation.isActive) continuation.resume(ok)
                    })
                }
                ui = ui.copy(
                    scope = ModuleScope.inspect(),
                    message = if (saved) successMessage else "保存失败，请确认 LSPosed 远程配置可用。",
                )
            } finally {
                ui = ui.copy(purificationSaving = false, pendingToggles = ui.pendingToggles - pending.keys)
            }
        }
    }

    fun setGameFlashbackEnabled(enable: Boolean) {
        if (ui.gameFlashbackSaving) return
        ++switchRevision
        ui = ui.copy(
            gameFlashbackSaving = true,
            pendingToggles = ui.pendingToggles + (WatchLinkPrefs.KEY_GAME_FLASHBACK_ENABLED to enable),
            message = null,
        )
        scope.launch {
            val remoteOk = writeRemoteGameFlashbackEnabled(enable)
            val healthAction = if (enable) HealthHostControl.ENABLE_GAME_FLASHBACK else HealthHostControl.DISABLE_GAME_FLASHBACK
            val healthReply = healthCommand(healthAction)
            val scopeNow = withContext(Dispatchers.IO) { ModuleScope.inspect() }
            val saved = remoteOk || (healthReply.reachable() && healthReply.gameFlashbackEnabled() == enable)
            ui = ui.copy(
                scope = scopeNow,
                healthHost = healthReply,
                gameFlashbackSaving = false,
                pendingToggles = ui.pendingToggles - WatchLinkPrefs.KEY_GAME_FLASHBACK_ENABLED,
                message = when {
                    !saved -> "未能保存游戏闪回开关状态。请确认 LSPosed 已启用或运动健康在线后再试。"
                    enable && scopeNow.frameworkConnected() && !scopeNow.umsGranted() ->
                        "已开启游戏闪回同步。建议点击下方「申请智慧服务作用域」以完整读取 ColorOS 流体云闪回。"
                    else -> null
                },
            )
            readChecks()
        }
    }

    fun setGameFlashbackLeadSec(leadSec: Int) {
        if (ui.gameFlashbackSaving) return
        val clamped = WatchLinkPrefs.clampGameFlashbackLeadSec(leadSec)
        ++switchRevision
        ui = ui.copy(gameFlashbackSaving = true, message = null)
        scope.launch {
            val remoteOk = writeRemoteGameFlashbackLeadSec(clamped)
            val healthReply = healthCommand(HealthHostControl.setGameFlashbackLeadSecCommand(clamped))
            val scopeNow = withContext(Dispatchers.IO) { ModuleScope.inspect() }
            val saved = remoteOk || (healthReply.reachable() && healthReply.gameFlashbackLeadSec() == clamped)
            ui = ui.copy(
                scope = scopeNow,
                healthHost = healthReply,
                gameFlashbackSaving = false,
                message = if (!saved) "未能保存复活提前震动秒数。请确认 LSPosed 已启用或运动健康在线后再试。" else null,
            )
            readChecks()
        }
    }

    fun setNotifyMuteDndEnabled(enable: Boolean) {
        if (ui.notifyMuteDndSaving) return
        ++switchRevision
        ui = ui.copy(
            notifyMuteDndSaving = true,
            pendingToggles = ui.pendingToggles + (WatchLinkPrefs.KEY_NOTIFY_MUTE_DND_ENABLED to enable),
            message = null,
        )
        scope.launch {
            val remoteOk = writeRemoteNotifyMuteDndEnabled(enable)
            val healthAction = if (enable) HealthHostControl.ENABLE_NOTIFY_MUTE_DND
            else HealthHostControl.DISABLE_NOTIFY_MUTE_DND
            val healthReply = healthCommand(healthAction)
            val scopeNow = withContext(Dispatchers.IO) { ModuleScope.inspect() }
            val saved = remoteOk || (healthReply.reachable() && healthReply.notifyMuteDndEnabled() == enable)
            ui = ui.copy(
                scope = scopeNow,
                healthHost = healthReply,
                notifyMuteDndSaving = false,
                pendingToggles = ui.pendingToggles - WatchLinkPrefs.KEY_NOTIFY_MUTE_DND_ENABLED,
                message = if (!saved) "未能保存免打扰静默推送开关状态。请确认 LSPosed 已启用或运动健康在线后再试。" else null,
            )
            readChecks()
        }
    }

    fun setNotifySilentPushEnabled(enable: Boolean) {
        if (ui.notifySilentPushSaving) return
        ++switchRevision
        ui = ui.copy(
            notifySilentPushSaving = true,
            pendingToggles = ui.pendingToggles + (WatchLinkPrefs.KEY_NOTIFY_SILENT_PUSH_ENABLED to enable),
            message = null,
        )
        scope.launch {
            val remoteOk = writeRemoteNotifySilentPushEnabled(enable)
            val healthAction = if (enable) HealthHostControl.ENABLE_NOTIFY_SILENT_PUSH
            else HealthHostControl.DISABLE_NOTIFY_SILENT_PUSH
            val healthReply = healthCommand(healthAction)
            val scopeNow = withContext(Dispatchers.IO) { ModuleScope.inspect() }
            val saved = remoteOk || (healthReply.reachable() && healthReply.notifySilentPushEnabled() == enable)
            ui = ui.copy(
                scope = scopeNow,
                healthHost = healthReply,
                notifySilentPushSaving = false,
                pendingToggles = ui.pendingToggles - WatchLinkPrefs.KEY_NOTIFY_SILENT_PUSH_ENABLED,
                message = if (!saved) "未能保存手机静默通知推送开关状态。请确认 LSPosed 已启用或运动健康在线后再试。" else null,
            )
            readChecks()
        }
    }


    fun setNotifySilentFocusEnabled(enable: Boolean) {
        if (ui.notifySilentFocusSaving) return
        ++switchRevision
        ui = ui.copy(
            notifySilentFocusSaving = true,
            pendingToggles = ui.pendingToggles + (WatchLinkPrefs.KEY_NOTIFY_SILENT_FOCUS_ENABLED to enable),
            message = null,
        )
        scope.launch {
            val remoteOk = writeRemoteNotifySilentFocusEnabled(enable)
            val healthAction = if (enable) HealthHostControl.ENABLE_NOTIFY_SILENT_FOCUS
            else HealthHostControl.DISABLE_NOTIFY_SILENT_FOCUS
            val healthReply = healthCommand(healthAction)
            val scopeNow = withContext(Dispatchers.IO) { ModuleScope.inspect() }
            val saved = remoteOk || (healthReply.reachable() && healthReply.notifySilentFocusEnabled() == enable)
            ui = ui.copy(
                scope = scopeNow,
                healthHost = healthReply,
                notifySilentFocusSaving = false,
                pendingToggles = ui.pendingToggles - WatchLinkPrefs.KEY_NOTIFY_SILENT_FOCUS_ENABLED,
                message = if (!saved) "未能保存禅定与专注静默推送开关状态。请确认 LSPosed 已启用或运动健康在线后再试。" else null,
            )
            readChecks()
        }
    }

    fun setWechatSilentTakeoverEnabled(enable: Boolean) {
        if (ui.wechatSilentTakeoverSaving) return
        ++switchRevision
        val key = WatchLinkPrefs.KEY_WECHAT_SILENT_TAKEOVER_ENABLED
        ui = ui.copy(
            wechatSilentTakeoverSaving = true,
            pendingToggles = ui.pendingToggles + (key to enable),
            message = null,
        )
        scope.launch {
            val saved = suspendCancellableCoroutine { continuation ->
                ModuleScope.writeRemoteWechatSilentTakeoverEnabled(enable) {
                    if (continuation.isActive) continuation.resume(it)
                }
            }
            val scopeNow = withContext(Dispatchers.IO) { ModuleScope.inspect() }
            ui = ui.copy(
                wechatSilentTakeoverSaving = false,
                scope = scopeNow,
                pendingToggles = ui.pendingToggles - key,
                message = if (saved) null else "未能保存微信静默推送设置，请检查 LSPosed 连接。",
            )
        }
    }

    fun setNotifySilentGameEnabled(enable: Boolean) {
        if (ui.notifySilentGameSaving) return
        ++switchRevision
        ui = ui.copy(
            notifySilentGameSaving = true,
            pendingToggles = ui.pendingToggles + (WatchLinkPrefs.KEY_NOTIFY_SILENT_GAME_ENABLED to enable),
            message = null,
        )
        scope.launch {
            val remoteOk = writeRemoteNotifySilentGameEnabled(enable)
            val healthAction = if (enable) HealthHostControl.ENABLE_NOTIFY_SILENT_GAME
            else HealthHostControl.DISABLE_NOTIFY_SILENT_GAME
            val healthReply = healthCommand(healthAction)
            val scopeNow = withContext(Dispatchers.IO) { ModuleScope.inspect() }
            val saved = remoteOk || (healthReply.reachable() && healthReply.notifySilentGameEnabled() == enable)
            ui = ui.copy(
                scope = scopeNow,
                healthHost = healthReply,
                notifySilentGameSaving = false,
                pendingToggles = ui.pendingToggles - WatchLinkPrefs.KEY_NOTIFY_SILENT_GAME_ENABLED,
                message = if (!saved) "未能保存游戏前台静默推送开关状态。请确认 LSPosed 已启用或运动健康在线后再试。" else null,
            )
            readChecks()
        }
    }

    fun setNotifyDisconnectStageEnabled(enable: Boolean) {
        if (ui.notifyDisconnectStageSaving) return
        ++switchRevision
        ui = ui.copy(
            notifyDisconnectStageSaving = true,
            pendingToggles = ui.pendingToggles + (WatchLinkPrefs.KEY_NOTIFY_DISCONNECT_STAGE_ENABLED to enable),
            message = null,
        )
        scope.launch {
            val remoteOk = writeRemoteNotifyDisconnectStageEnabled(enable)
            val healthAction = if (enable) HealthHostControl.ENABLE_NOTIFY_DISCONNECT_STAGE
            else HealthHostControl.DISABLE_NOTIFY_DISCONNECT_STAGE
            val healthReply = healthCommand(healthAction)
            val scopeNow = withContext(Dispatchers.IO) { ModuleScope.inspect() }
            val saved = remoteOk || (healthReply.reachable() && healthReply.notifyDisconnectStageEnabled() == enable)
            ui = ui.copy(
                scope = scopeNow,
                healthHost = healthReply,
                notifyDisconnectStageSaving = false,
                pendingToggles = ui.pendingToggles - WatchLinkPrefs.KEY_NOTIFY_DISCONNECT_STAGE_ENABLED,
                message = if (!saved) "未能保存短时断连通知暂存开关状态。请确认 LSPosed 已启用或运动健康在线后再试。" else null,
            )
            readChecks()
        }
    }

    fun setNotifyBurstThrottleEnabled(enable: Boolean) {
        if (ui.notifyBurstThrottleSaving) return
        ++switchRevision
        ui = ui.copy(
            notifyBurstThrottleSaving = true,
            pendingToggles = ui.pendingToggles + (WatchLinkPrefs.KEY_NOTIFY_BURST_THROTTLE_ENABLED to enable),
            message = null,
        )
        scope.launch {
            val remoteOk = writeRemoteNotifyBurstThrottleEnabled(enable)
            val healthAction = if (enable) HealthHostControl.ENABLE_NOTIFY_BURST_THROTTLE
            else HealthHostControl.DISABLE_NOTIFY_BURST_THROTTLE
            val healthReply = healthCommand(healthAction)
            val scopeNow = withContext(Dispatchers.IO) { ModuleScope.inspect() }
            val saved = remoteOk || (healthReply.reachable() && healthReply.notifyBurstThrottleEnabled() == enable)
            ui = ui.copy(
                scope = scopeNow,
                healthHost = healthReply,
                notifyBurstThrottleSaving = false,
                pendingToggles = ui.pendingToggles - WatchLinkPrefs.KEY_NOTIFY_BURST_THROTTLE_ENABLED,
                message = if (!saved) "未能保存通知连发防轰炸开关状态。请确认 LSPosed 已启用或运动健康在线后再试。" else null,
            )
            readChecks()
        }
    }

    fun setNotifyBurstThrottleSec(sec: Int) {
        if (ui.notifyBurstThrottleSaving) return
        val clamped = WatchLinkPrefs.clampNotifyBurstThrottleSec(sec)
        ++switchRevision
        ui = ui.copy(notifyBurstThrottleSaving = true, message = null)
        scope.launch {
            val remoteOk = writeRemoteNotifyBurstThrottleSec(clamped)
            val healthReply = healthCommand(HealthHostControl.setNotifyBurstThrottleSecCommand(clamped))
            val scopeNow = withContext(Dispatchers.IO) { ModuleScope.inspect() }
            val saved = remoteOk || (healthReply.reachable() && healthReply.notifyBurstThrottleSec() == clamped)
            ui = ui.copy(
                scope = scopeNow,
                healthHost = healthReply,
                notifyBurstThrottleSaving = false,
                message = if (!saved) "未能保存通知防轰炸秒数。请确认 LSPosed 已启用或运动健康在线后再试。" else null,
            )
            readChecks()
        }
    }

    fun setBatteryPhoneFullWatchEnabled(enable: Boolean) {
        if (ui.batteryPhoneFullWatchSaving) return
        ++switchRevision
        ui = ui.copy(
            batteryPhoneFullWatchSaving = true,
            pendingToggles = ui.pendingToggles + (WatchLinkPrefs.KEY_BATTERY_PHONE_FULL_WATCH_ENABLED to enable),
            message = null,
        )
        scope.launch {
            val remoteOk = writeRemoteBatteryPhoneFullWatchEnabled(enable)
            val healthAction = if (enable) HealthHostControl.ENABLE_BATTERY_PHONE_FULL_WATCH
            else HealthHostControl.DISABLE_BATTERY_PHONE_FULL_WATCH
            val healthReply = healthCommand(healthAction)
            val scopeNow = withContext(Dispatchers.IO) { ModuleScope.inspect() }
            val saved = remoteOk || (healthReply.reachable() && healthReply.batteryPhoneFullWatchEnabled() == enable)
            ui = ui.copy(
                scope = scopeNow,
                healthHost = healthReply,
                batteryPhoneFullWatchSaving = false,
                pendingToggles = ui.pendingToggles - WatchLinkPrefs.KEY_BATTERY_PHONE_FULL_WATCH_ENABLED,
                message = if (!saved) "未能保存手机充满提醒手表开关状态。请确认 LSPosed 已启用或运动健康在线后再试。" else null,
            )
            readChecks()
        }
    }

    fun setBatteryPhoneLowWatchEnabled(enable: Boolean) {
        if (ui.batteryPhoneLowWatchSaving) return
        ++switchRevision
        ui = ui.copy(
            batteryPhoneLowWatchSaving = true,
            pendingToggles = ui.pendingToggles + (WatchLinkPrefs.KEY_BATTERY_PHONE_LOW_WATCH_ENABLED to enable),
            message = null,
        )
        scope.launch {
            val remoteOk = writeRemoteBatteryPhoneLowWatchEnabled(enable)
            val healthAction = if (enable) HealthHostControl.ENABLE_BATTERY_PHONE_LOW_WATCH
            else HealthHostControl.DISABLE_BATTERY_PHONE_LOW_WATCH
            val healthReply = healthCommand(healthAction)
            val scopeNow = withContext(Dispatchers.IO) { ModuleScope.inspect() }
            val saved = remoteOk || (healthReply.reachable() && healthReply.batteryPhoneLowWatchEnabled() == enable)
            ui = ui.copy(
                scope = scopeNow,
                healthHost = healthReply,
                batteryPhoneLowWatchSaving = false,
                pendingToggles = ui.pendingToggles - WatchLinkPrefs.KEY_BATTERY_PHONE_LOW_WATCH_ENABLED,
                message = if (!saved) "未能保存手机低电量提醒手表开关状态。请确认 LSPosed 已启用或运动健康在线后再试。" else null,
            )
            readChecks()
        }
    }

    fun setBatteryPhoneLowThreshold(percent: Int) {
        if (ui.batteryPhoneLowWatchSaving) return
        val clamped = WatchLinkPrefs.clampBatteryLowThreshold(percent)
        ++switchRevision
        ui = ui.copy(batteryPhoneLowWatchSaving = true, message = null)
        scope.launch {
            val remoteOk = writeRemoteBatteryPhoneLowThreshold(clamped)
            val healthReply = healthCommand(HealthHostControl.setBatteryPhoneLowThresholdCommand(clamped))
            val scopeNow = withContext(Dispatchers.IO) { ModuleScope.inspect() }
            val saved = remoteOk || (healthReply.reachable() && healthReply.batteryPhoneLowThreshold() == clamped)
            ui = ui.copy(
                scope = scopeNow,
                healthHost = healthReply,
                batteryPhoneLowWatchSaving = false,
                message = if (!saved) "未能保存手机低电量阈值。请确认 LSPosed 已启用或运动健康在线后再试。" else null,
            )
            readChecks()
        }
    }

    fun setBatteryWatchFullPhoneEnabled(enable: Boolean) {
        if (ui.batteryWatchFullPhoneSaving) return
        ++switchRevision
        ui = ui.copy(
            batteryWatchFullPhoneSaving = true,
            pendingToggles = ui.pendingToggles + (WatchLinkPrefs.KEY_BATTERY_WATCH_FULL_PHONE_ENABLED to enable),
            message = null,
        )
        scope.launch {
            val remoteOk = writeRemoteBatteryWatchFullPhoneEnabled(enable)
            val healthAction = if (enable) HealthHostControl.ENABLE_BATTERY_WATCH_FULL_PHONE
            else HealthHostControl.DISABLE_BATTERY_WATCH_FULL_PHONE
            val healthReply = healthCommand(healthAction)
            val scopeNow = withContext(Dispatchers.IO) { ModuleScope.inspect() }
            val saved = remoteOk || (healthReply.reachable() && healthReply.batteryWatchFullPhoneEnabled() == enable)
            ui = ui.copy(
                scope = scopeNow,
                healthHost = healthReply,
                batteryWatchFullPhoneSaving = false,
                pendingToggles = ui.pendingToggles - WatchLinkPrefs.KEY_BATTERY_WATCH_FULL_PHONE_ENABLED,
                message = if (!saved) "未能保存手表充电提醒手机开关状态。请确认 LSPosed 已启用或运动健康在线后再试。" else null,
            )
            readChecks()
        }
    }

    fun setBatteryWatchLowPhoneEnabled(enable: Boolean) {
        if (ui.batteryWatchLowPhoneSaving) return
        ++switchRevision
        ui = ui.copy(
            batteryWatchLowPhoneSaving = true,
            pendingToggles = ui.pendingToggles + (WatchLinkPrefs.KEY_BATTERY_WATCH_LOW_PHONE_ENABLED to enable),
            message = null,
        )
        scope.launch {
            val remoteOk = writeRemoteBatteryWatchLowPhoneEnabled(enable)
            val healthAction = if (enable) HealthHostControl.ENABLE_BATTERY_WATCH_LOW_PHONE
            else HealthHostControl.DISABLE_BATTERY_WATCH_LOW_PHONE
            val healthReply = healthCommand(healthAction)
            val scopeNow = withContext(Dispatchers.IO) { ModuleScope.inspect() }
            val saved = remoteOk || (healthReply.reachable() && healthReply.batteryWatchLowPhoneEnabled() == enable)
            ui = ui.copy(
                scope = scopeNow,
                healthHost = healthReply,
                batteryWatchLowPhoneSaving = false,
                pendingToggles = ui.pendingToggles - WatchLinkPrefs.KEY_BATTERY_WATCH_LOW_PHONE_ENABLED,
                message = if (!saved) "未能保存手表低电量提醒手机开关状态。请确认 LSPosed 已启用或运动健康在线后再试。" else null,
            )
            readChecks()
        }
    }

    fun setBatteryWatchLowThreshold(percent: Int) {
        if (ui.batteryWatchLowPhoneSaving) return
        val clamped = WatchLinkPrefs.clampBatteryLowThreshold(percent)
        ++switchRevision
        ui = ui.copy(batteryWatchLowPhoneSaving = true, message = null)
        scope.launch {
            val remoteOk = writeRemoteBatteryWatchLowThreshold(clamped)
            val healthReply = healthCommand(HealthHostControl.setBatteryWatchLowThresholdCommand(clamped))
            val scopeNow = withContext(Dispatchers.IO) { ModuleScope.inspect() }
            val saved = remoteOk || (healthReply.reachable() && healthReply.batteryWatchLowThreshold() == clamped)
            ui = ui.copy(
                scope = scopeNow,
                healthHost = healthReply,
                batteryWatchLowPhoneSaving = false,
                message = if (!saved) "未能保存手表低电量阈值。请确认 LSPosed 已启用或运动健康在线后再试。" else null,
            )
            readChecks()
        }
    }

    fun setBatteryWatchChargeThreshold(percent: Int) {
        if (ui.batteryWatchFullPhoneSaving) return
        val clamped = WatchLinkPrefs.clampBatteryChargeThreshold(percent)
        ++switchRevision
        ui = ui.copy(batteryWatchFullPhoneSaving = true, message = null)
        scope.launch {
            val remoteOk = writeRemoteBatteryWatchChargeThreshold(clamped)
            val healthReply = healthCommand(HealthHostControl.setBatteryWatchChargeThresholdCommand(clamped))
            val scopeNow = withContext(Dispatchers.IO) { ModuleScope.inspect() }
            val saved = remoteOk || (healthReply.reachable() && healthReply.batteryWatchChargeThreshold() == clamped)
            ui = ui.copy(
                scope = scopeNow,
                healthHost = healthReply,
                batteryWatchFullPhoneSaving = false,
                message = if (!saved) "未能保存手表充电提醒阈值。请确认 LSPosed 已启用或运动健康在线后再试。" else null,
            )
            readChecks()
        }
    }

    fun setSleepPauseMediaEnabled(enable: Boolean) {
        if (ui.sleepPauseMediaSaving) return
        ++switchRevision
        ui = ui.copy(
            sleepPauseMediaSaving = true,
            pendingToggles = ui.pendingToggles + (WatchLinkPrefs.KEY_SLEEP_PAUSE_MEDIA_ENABLED to enable),
            message = null,
        )
        scope.launch {
            val remoteOk = writeRemoteSleepPauseMediaEnabled(enable)
            val healthAction = if (enable) HealthHostControl.ENABLE_SLEEP_PAUSE_MEDIA
            else HealthHostControl.DISABLE_SLEEP_PAUSE_MEDIA
            val healthReply = healthCommand(healthAction)
            val scopeNow = withContext(Dispatchers.IO) { ModuleScope.inspect() }
            val saved = remoteOk || (healthReply.reachable() && healthReply.sleepPauseMediaEnabled() == enable)
            ui = ui.copy(
                scope = scopeNow,
                healthHost = healthReply,
                sleepPauseMediaSaving = false,
                pendingToggles = ui.pendingToggles - WatchLinkPrefs.KEY_SLEEP_PAUSE_MEDIA_ENABLED,
                message = if (!saved) "未能保存入睡暂停播放开关状态。请确认 LSPosed 已启用或运动健康在线后再试。" else null,
            )
            readChecks()
        }
    }

    fun setSleepStopVideoEnabled(enable: Boolean) {
        if (ui.sleepStopVideoSaving) return
        ++switchRevision
        ui = ui.copy(
            sleepStopVideoSaving = true,
            pendingToggles = ui.pendingToggles + (WatchLinkPrefs.KEY_SLEEP_STOP_VIDEO_ENABLED to enable),
            message = null,
        )
        scope.launch {
            val remoteOk = writeRemoteSleepStopVideoEnabled(enable)
            val healthAction = if (enable) HealthHostControl.ENABLE_SLEEP_STOP_VIDEO
            else HealthHostControl.DISABLE_SLEEP_STOP_VIDEO
            val healthReply = healthCommand(healthAction)
            val scopeNow = withContext(Dispatchers.IO) { ModuleScope.inspect() }
            val saved = remoteOk || (healthReply.reachable() && healthReply.sleepStopVideoEnabled() == enable)
            ui = ui.copy(
                scope = scopeNow,
                healthHost = healthReply,
                sleepStopVideoSaving = false,
                pendingToggles = ui.pendingToggles - WatchLinkPrefs.KEY_SLEEP_STOP_VIDEO_ENABLED,
                message = if (!saved) "未能保存入睡停止短视频开关状态。请确认 LSPosed 已启用或运动健康在线后再试。" else null,
            )
            readChecks()
        }
    }

    fun setSleepStopVideoCustomPkgs(raw: String) {
        if (ui.sleepStopVideoSaving) return
        val normalized = SleepVideoStopPolicy.serializeCustomPackages(
            SleepVideoStopPolicy.parseCustomPackages(raw),
        )
        ++switchRevision
        ui = ui.copy(sleepStopVideoSaving = true, message = null)
        scope.launch {
            val remoteOk = writeRemoteSleepStopVideoCustomPkgs(normalized)
            val healthReply = healthCommand(HealthHostControl.setSleepStopVideoCustomPkgsCommand(normalized))
            val scopeNow = withContext(Dispatchers.IO) { ModuleScope.inspect() }
            val saved = remoteOk || (healthReply.reachable() && healthReply.sleepStopVideoCustomPkgs() == normalized)
            ui = ui.copy(
                scope = scopeNow,
                healthHost = healthReply,
                sleepStopVideoSaving = false,
                message = if (!saved) "未能保存自定义短视频/直播包名列表。请确认 LSPosed 已启用或运动健康在线后再试。" else null,
            )
            readChecks()
        }
    }

    fun setMyDevicesControlOption(key: String, enable: Boolean) {
        if (ui.myDevicesCardSaving) return
        ++switchRevision
        ui = ui.copy(myDevicesCardSaving = true, pendingToggles = ui.pendingToggles + (key to enable))
        ModuleScope.writeMyDevicesControlOption(key, enable) { ok ->
            scope.launch {
                val snapshot = withContext(Dispatchers.IO) { ModuleScope.inspect() }
                ui = ui.copy(scope = snapshot, myDevicesCardSaving = false, pendingToggles = ui.pendingToggles - key,
                    message = if (ok) null else "设置未保存，请检查 LSPosed 连接")
            }
        }
    }

    fun setMyDevicesCardEnabled(enable: Boolean) {
        if (ui.myDevicesCardSaving) return
        ++switchRevision
        ui = ui.copy(
            myDevicesCardSaving = true,
            pendingToggles = ui.pendingToggles + (WatchLinkPrefs.KEY_MYDEVICES_CARD_ENABLED to enable),
            message = null,
        )
        scope.launch {
            val remoteOk = writeRemoteMyDevicesCardEnabled(enable)
            val healthAction = if (enable) HealthHostControl.ENABLE_MYDEVICES_CARD
            else HealthHostControl.DISABLE_MYDEVICES_CARD
            val healthReply = healthCommand(healthAction)
            val scopeNow = withContext(Dispatchers.IO) { ModuleScope.inspect() }
            val saved = remoteOk || (healthReply.reachable() && healthReply.myDevicesCardEnabled() == enable)
            ui = ui.copy(
                scope = scopeNow,
                healthHost = healthReply,
                myDevicesCardSaving = false,
                pendingToggles = ui.pendingToggles - WatchLinkPrefs.KEY_MYDEVICES_CARD_ENABLED,
                message = when {
                    !saved -> "未能保存设备空间卡片开关状态。请确认 LSPosed 已启用或运动健康在线后再试。"
                    enable && scopeNow.frameworkConnected() && !scopeNow.myDevicesGranted() ->
                        "已开启设备空间卡片，请点击下方「申请设备空间作用域」并在重启/重载设备空间后生效。"
                    else -> null
                },
            )
            readChecks()
        }
    }

    fun setMyDevicesTapTarget(target: String) {
        if (ui.myDevicesCardSaving) return
        val normalized = WatchLinkPrefs.normalizeTapTarget(target)
        ++switchRevision
        ui = ui.copy(myDevicesCardSaving = true, message = null)
        scope.launch {
            val remoteOk = writeRemoteMyDevicesTapTarget(normalized)
            val healthAction = if (normalized == WatchLinkPrefs.TAP_TARGET_WATCHLINK)
                HealthHostControl.SET_MYDEVICES_TAP_WATCHLINK
            else HealthHostControl.SET_MYDEVICES_TAP_HEALTH
            val healthReply = healthCommand(healthAction)
            val scopeNow = withContext(Dispatchers.IO) { ModuleScope.inspect() }
            val saved = remoteOk || (healthReply.reachable() && healthReply.myDevicesTapTarget() == normalized)
            ui = ui.copy(
                scope = scopeNow,
                healthHost = healthReply,
                myDevicesCardSaving = false,
                message = if (!saved) "未能保存卡片点击跳转目标。请确认 LSPosed 已启用或运动健康在线后再试。" else null,
            )
            readChecks()
        }
    }

    fun setSleepAutoDndEnabled(enable: Boolean) {
        if (ui.sleepAutoDndSaving) return
        ++switchRevision
        ui = ui.copy(
            sleepAutoDndSaving = true,
            pendingToggles = ui.pendingToggles + (WatchLinkPrefs.KEY_SLEEP_AUTO_DND_ENABLED to enable),
            message = null,
        )
        scope.launch {
            val remoteOk = writeRemoteSleepAutoDndEnabled(enable)
            val healthAction = if (enable) HealthHostControl.ENABLE_SLEEP_AUTO_DND
            else HealthHostControl.DISABLE_SLEEP_AUTO_DND
            val healthReply = healthCommand(healthAction)
            val scopeNow = withContext(Dispatchers.IO) { ModuleScope.inspect() }
            val saved = remoteOk || (healthReply.reachable() && healthReply.sleepAutoDndEnabled() == enable)
            ui = ui.copy(
                scope = scopeNow,
                healthHost = healthReply,
                sleepAutoDndSaving = false,
                pendingToggles = ui.pendingToggles - WatchLinkPrefs.KEY_SLEEP_AUTO_DND_ENABLED,
                message = when {
                    !saved -> "未能保存入睡开启免打扰开关状态。请确认 LSPosed 已启用或运动健康在线后再试。"
                    enable && healthReply.reachable() && !healthReply.dndPolicyAccess() ->
                        "已开启入睡开启免打扰。请在系统「勿扰权限」中允许华为运动健康控制免打扰。"
                    else -> null
                },
            )
            readChecks()
        }
    }

    fun setWakeExitDndEnabled(enable: Boolean) {
        if (ui.wakeExitDndSaving) return
        ++switchRevision
        ui = ui.copy(
            wakeExitDndSaving = true,
            pendingToggles = ui.pendingToggles + (WatchLinkPrefs.KEY_WAKE_EXIT_DND_ENABLED to enable),
            message = null,
        )
        scope.launch {
            val remoteOk = writeRemoteWakeExitDndEnabled(enable)
            val healthAction = if (enable) HealthHostControl.ENABLE_WAKE_EXIT_DND
            else HealthHostControl.DISABLE_WAKE_EXIT_DND
            val healthReply = healthCommand(healthAction)
            val scopeNow = withContext(Dispatchers.IO) { ModuleScope.inspect() }
            val saved = remoteOk || (healthReply.reachable() && healthReply.wakeExitDndEnabled() == enable)
            ui = ui.copy(
                scope = scopeNow,
                healthHost = healthReply,
                wakeExitDndSaving = false,
                pendingToggles = ui.pendingToggles - WatchLinkPrefs.KEY_WAKE_EXIT_DND_ENABLED,
                message = when {
                    !saved -> "未能保存醒来退出免打扰开关状态。请确认 LSPosed 已启用或运动健康在线后再试。"
                    enable && healthReply.reachable() && !healthReply.dndPolicyAccess() ->
                        "已开启醒来退出免打扰。请在系统「勿扰权限」中允许华为运动健康控制免打扰。"
                    else -> null
                },
            )
            readChecks()
        }
    }

    fun setRawCommandDebugEnabled(enable: Boolean) {
        if (ui.rawCommandDebugSaving) return
        ++switchRevision
        ui = ui.copy(
            rawCommandDebugSaving = true,
            pendingToggles = ui.pendingToggles + (WatchLinkPrefs.KEY_RAW_COMMAND_DEBUG to enable),
            message = null,
        )
        scope.launch {
            val remoteOk = writeRemoteRawCommandDebugEnabled(enable)
            val healthAction = if (enable) HealthHostControl.ENABLE_RAW_DEBUG else HealthHostControl.DISABLE_RAW_DEBUG
            val healthReply = healthCommand(healthAction)
            val scopeNow = withContext(Dispatchers.IO) { ModuleScope.inspect() }
            val saved = remoteOk || (healthReply.reachable() && healthReply.rawCommandDebugEnabled() == enable)
            ui = ui.copy(
                scope = scopeNow,
                healthHost = healthReply,
                rawCommandDebugSaving = false,
                pendingToggles = ui.pendingToggles - WatchLinkPrefs.KEY_RAW_COMMAND_DEBUG,
                message = if (!saved) "未能保存自定义指令调试开关状态。请确认 LSPosed 已启用或运动健康在线后再试。" else null,
            )
            readChecks()
        }
    }

    fun runLiveTest(command: String) {
        if (ui.liveTesting) return
        ui = ui.copy(liveTesting = true, message = null)
        scope.launch {
            val reply = healthCommand(command)
            ui = ui.copy(
                healthHost = reply,
                liveTesting = false,
                message = if (!reply.reachable()) "运动健康 :PhoneService 未应答。请先打开华为运动健康并确认手表已连接。" else null,
            )
            readChecks()
        }
    }

    fun setWifiAutoEnabled(enable: Boolean) {
        if (ui.wifiAutoSaving) return
        ++switchRevision
        ui = ui.copy(
            wifiAutoSaving = true,
            pendingToggles = ui.pendingToggles + (WatchLinkPrefs.KEY_WIFI_AUTO_SYNC_ENABLED to enable),
            message = null,
        )
        scope.launch {
            val remoteOk = writeRemoteWifiAutoSyncEnabled(enable)
            val healthAction = if (enable) HealthHostControl.ENABLE_WIFI_AUTO else HealthHostControl.DISABLE_WIFI_AUTO
            val healthReply = healthCommand(healthAction)
            val scopeNow = withContext(Dispatchers.IO) { ModuleScope.inspect() }
            val saved = remoteOk || (healthReply.reachable() && healthReply.wifiAutoSyncEnabled() == enable)
            ui = ui.copy(
                scope = scopeNow,
                healthHost = healthReply,
                wifiAutoSaving = false,
                pendingToggles = ui.pendingToggles - WatchLinkPrefs.KEY_WIFI_AUTO_SYNC_ENABLED,
                message = when {
                    !saved -> "未能保存 Wi-Fi 自动同步开关状态。请确认 LSPosed 已启用或运动健康在线后再试。"
                    enable && scopeNow.frameworkConnected() && !scopeNow.wirelessGranted() ->
                        "已开启新 Wi-Fi 自动同步，请点击下方「申请无线设置作用域」以实现免 Root、免定位自动同步。"
                    else -> null
                },
            )
            readChecks()
        }
    }

    fun syncCurrentWifi() {
        if (ui.wifiSyncingCurrent) return
        ui = ui.copy(wifiSyncingCurrent = true, message = null)
        scope.launch {
            val initial = healthCommand(HealthHostControl.SYNC_CURRENT_WIFI)
            if (!initial.reachable()) {
                ui = ui.copy(
                    healthHost = initial,
                    wifiSyncingCurrent = false,
                    message = "运动健康 :PhoneService 未应答，请先打开华为运动健康并确认手表已连接。",
                )
                return@launch
            }
            ui = ui.copy(healthHost = initial)
            var latest = initial
            repeat(4) {
                delay(1200L)
                latest = healthCommand(HealthHostControl.QUERY)
                ui = ui.copy(healthHost = latest)
                if (latest.wifiLastResult() != "SENDING") return@repeat
            }
            ui = ui.copy(wifiSyncingCurrent = false)
            refreshScope(force = true)
        }
    }

    fun wifiBulkSession(pageScope: CoroutineScope) = WifiBulkSession(
        pageScope,
        { runInterruptible(Dispatchers.IO) { RootWifiConfigReader.readSavedNetworks() } },
        ::syncOneWifi,
        ::queryHosts,
    )

    fun triggerHotReload(onlyStale: Boolean) {
        if (ui.reloading) return
        ui = ui.copy(reloading = true, message = null)
        scope.launch {
            val outcome = hotReloadTargets(onlyStale)
            ui = ui.copy(
                reloading = false,
                message = when (outcome.status()) {
                    "TIMED_OUT" -> "部分宿主未在 8 秒内回应，请刷新查看运行版本。"
                    "SUCCEEDED" -> "宿主已完成热重载，新版本模块已生效。"
                    "IN_PROGRESS" -> "宿主正在热重载，请稍后刷新查看结果。"
                    "UNSUPPORTED" -> "当前框架不支持热重载，请手动重启目标宿主应用。"
                    "DISCONNECTED" -> "未连接到 LSPosed 服务，请连接后重试热重载。"
                    "QUERY_FAILED" -> "读取 LSPosed 运行中宿主失败，请刷新后重试热重载。"
                    "NO_TARGETS" -> "当前没有需要热重载的运行中宿主。"
                    "PROCESS_DIED" -> "宿主进程已重启，请稍后刷新确认生效状态。"
                    else -> "热重载未完成，可稍后重试或手动重启宿主。"
                } + outcome.processes().entries.joinToString("") { (process, status) ->
                    val label = when (status) {
                        "SUCCEEDED" -> "已完成"
                        "TIMED_OUT" -> "未回应"
                        "IN_PROGRESS" -> "进行中"
                        "PROCESS_DIED" -> "进程已退出"
                        "UNSUPPORTED" -> "不支持"
                        else -> "未完成（$status）"
                    }
                    "\n$process · $label"
                }
            )
            delay(500L)
            refreshAll(forceScope = true)
        }
    }

    fun setEnabled(enable: Boolean) {
        if (ui.saving) return
        ++switchRevision
        ui = ui.copy(
            saving = true,
            pendingToggles = ui.pendingToggles + (WatchLinkPrefs.KEY_ENABLED to enable),
            message = null,
        )
        scope.launch {
            val remoteOk = writeRemoteEnabled(enable)
            val action = if (enable) ClockHostControl.ENABLE else ClockHostControl.DISABLE
            val healthAction = if (enable) HealthHostControl.ENABLE else HealthHostControl.DISABLE
            val (clockReply, healthReply) = coroutineScope {
                val clockJob = async { clockCommand(action) }
                val healthJob = async { healthCommand(healthAction) }
                clockJob.await() to healthJob.await()
            }
            val scopeNow = withContext(Dispatchers.IO) { ModuleScope.inspect() }
            val anyHostSaved = (clockReply.reachable() && clockReply.enabled() == enable)
                    || (healthReply.reachable() && healthReply.enabled() == enable)
            val saved = remoteOk || anyHostSaved
            ui = ui.copy(
                scope = scopeNow,
                clockHost = clockReply,
                healthHost = healthReply,
                saving = false,
                pendingToggles = ui.pendingToggles - WatchLinkPrefs.KEY_ENABLED,
                message = when {
                    !saved -> "未能保存开关状态。请确认 LSPosed 已启用，或先打开系统时钟和运动健康后再试。"
                    !remoteOk && (!clockReply.reachable() || !healthReply.reachable()) ->
                        "已保存到当前在线宿主；离线宿主打开后请重新核对。"
                    else -> null
                },
            )
            readChecks()
        }
    }

    fun setTimerOption(key: String, enabled: Boolean) {
        if (ui.timerSaving) return
        ++switchRevision
        ui = ui.copy(
            timerSaving = true,
            pendingToggles = ui.pendingToggles + (key to enabled),
        )
        scope.launch {
            val saved = suspendCancellableCoroutine { continuation ->
                ModuleScope.writeTimerOption(key, enabled) {
                    if (continuation.isActive) continuation.resume(it)
                }
            }
            val scopeNow = withContext(Dispatchers.IO) { ModuleScope.inspect() }
            ui = ui.copy(
                timerSaving = false,
                scope = scopeNow,
                pendingToggles = ui.pendingToggles - key,
                message = if (saved) null else "未能保存倒计时设置，请检查 LSPosed 连接。",
            )
        }
    }

    fun setCalendarEnabled(enable: Boolean) {
        if (ui.calendarSaving) return
        ++switchRevision
        ui = ui.copy(
            calendarSaving = true,
            pendingToggles = ui.pendingToggles + (WatchLinkPrefs.KEY_CALENDAR_ENABLED to enable),
            message = null,
        )
        scope.launch {
            val remoteOk = writeRemoteCalendarEnabled(enable)
            val calAction = if (enable) CalendarHostControl.ENABLE else CalendarHostControl.DISABLE
            val healthAction = if (enable) HealthHostControl.ENABLE_CALENDAR else HealthHostControl.DISABLE_CALENDAR
            val (calendarReply, healthReply) = coroutineScope {
                val calJob = async { calendarCommand(calAction) }
                val healthJob = async { healthCommand(healthAction) }
                calJob.await() to healthJob.await()
            }
            val scopeNow = withContext(Dispatchers.IO) { ModuleScope.inspect() }
            val anyHostSaved = (calendarReply.reachable() && calendarReply.enabled() == enable)
                    || (healthReply.reachable() && healthReply.calendarEnabled() == enable)
            val saved = remoteOk || anyHostSaved
            ui = ui.copy(
                scope = scopeNow,
                calendarHost = calendarReply,
                healthHost = healthReply,
                calendarSaving = false,
                pendingToggles = ui.pendingToggles - WatchLinkPrefs.KEY_CALENDAR_ENABLED,
                message = when {
                    !saved -> "未能保存日历强提醒开关状态。请确认 LSPosed 已启用，或先打开系统日历与运动健康后再试。"
                    enable && scopeNow.frameworkConnected() && !scopeNow.calendarGranted() ->
                        "已开启日历强提醒开关，请点击下方「申请系统日历作用域」完成授权。"
                    !remoteOk && (!calendarReply.reachable() || !healthReply.reachable()) ->
                        "已保存到当前在线宿主；离线宿主打开后请重新核对。"
                    else -> null
                },
            )
            readChecks()
        }
    }

    fun runHealthTest(command: String) {
        if (ui.testing) return
        ui = ui.copy(testing = true, message = null)
        scope.launch {
            val reply = healthCommand(command)
            ui = ui.copy(
                healthHost = reply,
                testing = false,
                message = if (!reply.reachable()) "运动健康 :PhoneService 未应答。请先打开华为运动健康并确认手表已连接。" else null,
            )
            readChecks()
        }
    }

    fun openDndAccessSettings(activity: Activity) {
        open(activity, Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
    }

    fun openWriteSettingsAccess(activity: Activity) {
        open(
            activity,
            Intent(
                Settings.ACTION_MANAGE_WRITE_SETTINGS,
                ("package:" + TargetProfile.HEALTH.packageName).toUri(),
            ),
        )
    }

    fun openClock(activity: Activity) {
        open(activity, Intent(AlarmClock.ACTION_SHOW_ALARMS).setPackage(TargetProfile.CLOCK.packageName))
    }

    fun openCalendar(activity: Activity) {
        open(activity, activity.packageManager.getLaunchIntentForPackage(TargetProfile.CALENDAR.packageName))
    }

    fun openHealth(activity: Activity) {
        open(activity, activity.packageManager.getLaunchIntentForPackage(TargetProfile.HEALTH.packageName))
    }

    fun openHealthDownload(activity: Activity) {
        open(activity, Intent(Intent.ACTION_VIEW, "https://consumer.huawei.com/cn/support/content/zh-cn15981770/".toUri()))
    }

    fun openCoolapk(activity: Activity) {
        val profile = "https://www.coolapk.com/u/1224931".toUri()
        if (!launchIfAvailable(activity, Intent(Intent.ACTION_VIEW, profile).setPackage("com.coolapk.market"))) {
            open(activity, Intent(Intent.ACTION_VIEW, profile))
        }
    }

    fun openGitHubRepo(activity: Activity) {
        open(activity, Intent(Intent.ACTION_VIEW, ReleaseUpdateModel.REPO_URL.toUri()))
    }

    fun openReleasePage(activity: Activity) {
        val url = ui.appUpdate.release?.htmlUrl()?.takeIf { it.isNotBlank() }
            ?: ReleaseUpdateModel.RELEASES_PAGE_URL
        open(activity, Intent(Intent.ACTION_VIEW, url.toUri()))
    }

    fun checkForUpdates() {
        val status = ui.appUpdate.status
        if (status == AppUpdateStatus.CHECKING || status == AppUpdateStatus.DOWNLOADING) return
        updateJob?.cancel()
        ui = ui.copy(
            appUpdate = AppUpdateUiState(status = AppUpdateStatus.CHECKING),
            message = null,
        )
        updateJob = scope.launch {
            try {
                val outcome = withContext(Dispatchers.IO) {
                    AppUpdater.checkLatestRelease(BuildConfig.VERSION_NAME)
                }
                ui = when (outcome) {
                    is AppUpdater.CheckOutcome.UpdateAvailable -> ui.copy(
                        appUpdate = AppUpdateUiState(
                            status = AppUpdateStatus.AVAILABLE,
                            release = outcome.release,
                            totalBytes = outcome.release.apkSizeBytes(),
                        ),
                    )
                    is AppUpdater.CheckOutcome.UpToDate -> ui.copy(
                        appUpdate = AppUpdateUiState(
                            status = AppUpdateStatus.UP_TO_DATE,
                            release = outcome.latest,
                        ),
                    )
                    is AppUpdater.CheckOutcome.Failed -> ui.copy(
                        appUpdate = AppUpdateUiState(
                            status = AppUpdateStatus.ERROR,
                            errorMessage = outcome.message,
                        ),
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ui = ui.copy(
                    appUpdate = AppUpdateUiState(
                        status = AppUpdateStatus.ERROR,
                        errorMessage = e.message ?: "检测更新失败，请稍后重试",
                    ),
                )
            }
        }
    }

    fun downloadAndInstallUpdate(activity: Activity) {
        val current = ui.appUpdate
        if (current.status == AppUpdateStatus.DOWNLOADING) return
        val existingPath = current.downloadedApkPath
        if (current.status == AppUpdateStatus.READY_TO_INSTALL && !existingPath.isNullOrBlank()) {
            val file = java.io.File(existingPath)
            if (file.isFile && file.length() > 0L) {
                launchInstaller(activity, file)
                return
            }
        }
        val release = current.release ?: return
        if (release.apkUrl().isNullOrBlank()) {
            openReleasePage(activity)
            return
        }
        updateJob?.cancel()
        ui = ui.copy(
            appUpdate = current.copy(
                status = AppUpdateStatus.DOWNLOADING,
                downloadedBytes = 0L,
                totalBytes = release.apkSizeBytes(),
                activeMirror = "",
                downloadedApkPath = null,
                errorMessage = null,
            ),
            message = null,
        )
        val activityRef = java.lang.ref.WeakReference(activity)
        updateJob = scope.launch {
            try {
                val apkFile = withContext(Dispatchers.IO) {
                    AppUpdater.downloadReleaseApk(appContext, release) { downloaded, total, mirror ->
                        scope.launch {
                            if (ui.appUpdate.status == AppUpdateStatus.DOWNLOADING) {
                                ui = ui.copy(
                                    appUpdate = ui.appUpdate.copy(
                                        downloadedBytes = downloaded,
                                        totalBytes = total,
                                        activeMirror = mirror,
                                    ),
                                )
                            }
                        }
                    }
                }
                ui = ui.copy(
                    appUpdate = ui.appUpdate.copy(
                        status = AppUpdateStatus.READY_TO_INSTALL,
                        downloadedBytes = apkFile.length(),
                        totalBytes = apkFile.length(),
                        downloadedApkPath = apkFile.absolutePath,
                        errorMessage = null,
                    ),
                )
                val targetActivity = activityRef.get()
                if (targetActivity != null && !targetActivity.isFinishing && !targetActivity.isDestroyed) {
                    launchInstaller(targetActivity, apkFile)
                }
            } catch (_: CancellationException) {
                ui = ui.copy(
                    appUpdate = ui.appUpdate.copy(
                        status = AppUpdateStatus.AVAILABLE,
                        downloadedBytes = 0L,
                        activeMirror = "",
                        errorMessage = null,
                    ),
                )
            } catch (e: Exception) {
                ui = ui.copy(
                    appUpdate = ui.appUpdate.copy(
                        status = AppUpdateStatus.AVAILABLE,
                        downloadedBytes = 0L,
                        activeMirror = "",
                        errorMessage = e.message ?: "下载失败，请重试或前往浏览器下载",
                    ),
                )
            }
        }
    }

    fun cancelUpdateDownload() {
        if (ui.appUpdate.status == AppUpdateStatus.DOWNLOADING) {
            updateJob?.cancel()
            updateJob = null
        }
    }

    private fun launchInstaller(activity: Activity, apkFile: java.io.File) {
        when (val outcome = AppUpdater.installApk(activity, apkFile)) {
            AppUpdater.InstallOutcome.Launched -> {
                ui = ui.copy(message = null)
            }
            AppUpdater.InstallOutcome.NeedsUnknownSourcesPermission -> {
                ui = ui.copy(message = "请先在系统设置中允许 WatchLink 安装未知应用，授权后返回点击「立即安装」。")
            }
            is AppUpdater.InstallOutcome.Failed -> {
                ui = ui.copy(message = outcome.message)
            }
        }
    }

    fun shareDiagnostics(activity: Activity) {
        if (ui.sharing) return
        ui = ui.copy(sharing = true)
        scope.launch {
            try {
                val chooser = withContext(Dispatchers.IO) { DiagnosticShare.prepare(appContext) }
                if (!activity.isFinishing && !activity.isDestroyed) {
                    open(activity, chooser)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ui = ui.copy(message = "未能准备诊断日志，请重试。")
            } finally {
                ui = ui.copy(sharing = false)
            }
        }
    }

    private fun launchIfAvailable(activity: Activity, intent: Intent): Boolean = try {
        activity.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }

    private fun open(activity: Activity, intent: Intent?) {
        if (intent == null || !launchIfAvailable(activity, intent)) {
            ui = ui.copy(message = "未找到可打开此页面的应用。")
        }
    }
}

package io.github.watchlink

import android.content.Intent
import io.github.watchlink.setup.SettingsPageRoute
import android.os.Build
import android.os.Bundle
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.SystemBarStyle
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import io.github.watchlink.ui.WatchLinkPage
import io.github.watchlink.ui.WatchLinkScreen
import io.github.watchlink.validation.HealthHostControl

class MainActivity : ComponentActivity() {
    private var targetPage by mutableStateOf(WatchLinkPage.HOME)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        WatchLinkController.attach(applicationContext)
        // Render external settings in this window: no trampoline or zero-duration transition.
        targetPage = savedInstanceState?.getString("target_page")?.let {
            SettingsPageRoute.accept(it)?.let(WatchLinkPage::valueOf)
        } ?: consumeDirectRoute(intent) ?: WatchLinkPage.HOME
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, R.anim.watchlink_enter, R.anim.watchlink_behind)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, R.anim.watchlink_reveal, R.anim.watchlink_exit)
        }
        intent.removeExtra(SettingsPageRoute.EXTRA)
        setContent {
            WatchLinkHostScreen(
                activity = this,
                page = targetPage,
            )
        }
    }

    private fun consumeDirectRoute(incoming: Intent): WatchLinkPage? {
        val target = runCatching { incoming.getStringExtra(SettingsPageRoute.EXTRA) }.getOrNull()
        incoming.removeExtra(SettingsPageRoute.EXTRA)
        return SettingsPageRoute.accept(target)?.let { WatchLinkPage.valueOf(it) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumeDirectRoute(intent)?.let {
            targetPage = it
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("target_page", targetPage.name)
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        WatchLinkController.onActivityResumed()
    }

    override fun onPause() {
        WatchLinkController.onActivityPaused()
        super.onPause()
    }

}

@Composable
internal fun WatchLinkHostScreen(
    activity: ComponentActivity,
    page: WatchLinkPage,
) {
    val state = WatchLinkController.ui
    val dark = state.appearanceMode.isDark(isSystemInDarkTheme())
    SideEffect {
        activity.enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT) { dark },
            navigationBarStyle = SystemBarStyle.auto(0xE6FFFFFF.toInt(), 0x801B1B1B.toInt()) { dark },
        )
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        DisposableEffect(activity, state.predictiveBackEnabled) {
            if (state.predictiveBackEnabled) {
                onDispose {}
            } else {
                val callback = OnBackInvokedCallback { activity.finish() }
                activity.onBackInvokedDispatcher.registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                    callback,
                )
                onDispose {
                    activity.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(callback)
                }
            }
        }
    }

    val wifiBulk = if (page == WatchLinkPage.WIFI_SYNC) {
        val pageScope = rememberCoroutineScope()
        remember(pageScope) { WatchLinkController.wifiBulkSession(pageScope) }.also { session ->
            DisposableEffect(session) { onDispose { session.close() } }
        }
    } else null

    WatchLinkScreen(
        page = page,
        state = state,
        onOpenPage = { next ->
            if (next != WatchLinkPage.HOME) {
                activity.startActivity(SubPageActivity.intent(activity, next))
            }
        },
        onBack = { activity.finish() },
        onEnable = WatchLinkController::setEnabled,
        onCalendarEnable = WatchLinkController::setCalendarEnabled,
        onTimerOption = WatchLinkController::setTimerOption,
        onLiveWindowEnable = WatchLinkController::setLiveWindowEnabled,
        onIndependentDeliveryEnable = WatchLinkController::setIndependentDeliveryEnabled,
        onGameFlashbackEnable = WatchLinkController::setGameFlashbackEnabled,
        onGameFlashbackLeadSec = WatchLinkController::setGameFlashbackLeadSec,
        onPurificationSwitches = WatchLinkController::setPurificationSwitches,
        onPurificationHours = WatchLinkController::setPurificationHours,
        onNotifyMuteDndEnable = WatchLinkController::setNotifyMuteDndEnabled,
        onNotifySilentPushEnable = WatchLinkController::setNotifySilentPushEnabled,
        onNotifySilentFocusEnable = WatchLinkController::setNotifySilentFocusEnabled,
        onNotifySilentGameEnable = WatchLinkController::setNotifySilentGameEnabled,
        onWechatSilentTakeoverEnable = WatchLinkController::setWechatSilentTakeoverEnabled,
        onNotifyRemovalSyncEnable = WatchLinkController::setNotifyRemovalSyncEnabled,
        onNotifyDisconnectStageEnable = WatchLinkController::setNotifyDisconnectStageEnabled,
        onNotifyBurstThrottleEnable = WatchLinkController::setNotifyBurstThrottleEnabled,
        onNotifyBurstThrottleSec = WatchLinkController::setNotifyBurstThrottleSec,
        onBatteryPhoneFullWatchEnable = WatchLinkController::setBatteryPhoneFullWatchEnabled,
        onBatteryPhoneLowWatchEnable = WatchLinkController::setBatteryPhoneLowWatchEnabled,
        onBatteryPhoneLowThreshold = WatchLinkController::setBatteryPhoneLowThreshold,
        onBatteryWatchFullPhoneEnable = WatchLinkController::setBatteryWatchFullPhoneEnabled,
        onBatteryWatchLowPhoneEnable = WatchLinkController::setBatteryWatchLowPhoneEnabled,
        onBatteryWatchLowThreshold = WatchLinkController::setBatteryWatchLowThreshold,
        onBatteryWatchChargeThreshold = WatchLinkController::setBatteryWatchChargeThreshold,
        onSleepAutoDndEnable = WatchLinkController::setSleepAutoDndEnabled,
        onWakeExitDndEnable = WatchLinkController::setWakeExitDndEnabled,
        onSleepPauseMediaEnable = WatchLinkController::setSleepPauseMediaEnabled,
        onSleepStopVideoEnable = WatchLinkController::setSleepStopVideoEnabled,
        onSleepStopVideoCustomPkgs = WatchLinkController::setSleepStopVideoCustomPkgs,
        onMyDevicesCardEnable = WatchLinkController::setMyDevicesCardEnabled,
        onMyDevicesTapTarget = WatchLinkController::setMyDevicesTapTarget,
        onMyDevicesControlOption = WatchLinkController::setMyDevicesControlOption,
        onOpenDndAccessSettings = { WatchLinkController.openDndAccessSettings(activity) },
        onOpenWriteSettingsAccess = { WatchLinkController.openWriteSettingsAccess(activity) },
        onWifiAutoEnable = WatchLinkController::setWifiAutoEnabled,
        onRawCommandDebugEnable = WatchLinkController::setRawCommandDebugEnabled,
        onDismissMessage = WatchLinkController::dismissMessage,
        onClock = { WatchLinkController.openClock(activity) },
        onCalendar = { WatchLinkController.openCalendar(activity) },
        onHealth = { WatchLinkController.openHealth(activity) },
        onRequestScope = WatchLinkController::requestScope,
        onRequestHostScope = WatchLinkController::requestHostScope,
        onRequestAllScopes = WatchLinkController::requestAllScopes,
        onRequestCalendarScope = WatchLinkController::requestCalendarScope,
        onRequestUmsScope = WatchLinkController::requestUmsScope,
        onRequestWirelessScope = WatchLinkController::requestWirelessScope,
        onRequestMyDevicesScope = WatchLinkController::requestMyDevicesScope,
        onSyncCurrentWifi = WatchLinkController::syncCurrentWifi,
        wifiBulkSession = wifiBulk,
        onHotReload = WatchLinkController::triggerHotReload,
        onRefresh = WatchLinkController::refreshNow,
        onHealthDownload = { WatchLinkController.openHealthDownload(activity) },
        onCoolapk = { WatchLinkController.openCoolapk(activity) },
        onGitHub = { WatchLinkController.openGitHubRepo(activity) },
        onCheckUpdate = WatchLinkController::checkForUpdates,
        onDownloadInstallUpdate = { WatchLinkController.downloadAndInstallUpdate(activity) },
        onCancelUpdateDownload = WatchLinkController::cancelUpdateDownload,
        onOpenReleasePage = { WatchLinkController.openReleasePage(activity) },
        onStartTest = { WatchLinkController.runHealthTest(HealthHostControl.TEST) },
        onCancelTest = { WatchLinkController.runHealthTest(HealthHostControl.CANCEL_TEST) },
        onStartLiveTest = { WatchLinkController.runLiveTest(HealthHostControl.TEST_LIVE_WINDOW) },
        onCancelLiveTest = { WatchLinkController.runLiveTest(HealthHostControl.CANCEL_LIVE_WINDOW) },
        onShare = { WatchLinkController.shareDiagnostics(activity) },
        onPredictiveBackEnable = WatchLinkController::setPredictiveBackEnabled,
        onInterfaceStyleChange = WatchLinkController::setInterfaceStyle,
        onAppearanceModeChange = WatchLinkController::setAppearanceMode,
    )
}

package io.github.watchlink

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.Process
import android.os.UserHandle
import io.github.watchlink.healthsync.HealthSyncConfig
import io.github.watchlink.setup.ModuleScope
import io.github.watchlink.setup.WatchLinkPrefs
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Consumer

/** Write-only IPC. The caller supplies neither a package name nor a preference group. */
class DeviceOptionsProvider : ContentProvider() {
    private val busy = AtomicBoolean()
    private val writers: Map<String, (Boolean, Consumer<Boolean>) -> Unit> = mapOf(
        WatchLinkPrefs.KEY_BATTERY_PHONE_FULL_WATCH_ENABLED to ModuleScope::writeRemoteBatteryPhoneFullWatchEnabled,
        WatchLinkPrefs.KEY_BATTERY_PHONE_LOW_WATCH_ENABLED to ModuleScope::writeRemoteBatteryPhoneLowWatchEnabled,
        WatchLinkPrefs.KEY_BATTERY_WATCH_FULL_PHONE_ENABLED to ModuleScope::writeRemoteBatteryWatchFullPhoneEnabled,
        WatchLinkPrefs.KEY_BATTERY_WATCH_LOW_PHONE_ENABLED to ModuleScope::writeRemoteBatteryWatchLowPhoneEnabled,
        WatchLinkPrefs.KEY_ENABLED to ModuleScope::writeRemoteEnabled,
        WatchLinkPrefs.KEY_CALENDAR_ENABLED to ModuleScope::writeRemoteCalendarEnabled,
        WatchLinkPrefs.KEY_LIVE_WINDOW_ENABLED to ModuleScope::writeRemoteLiveWindowEnabled,
        WatchLinkPrefs.KEY_NOTIFY_SILENT_PUSH_ENABLED to ModuleScope::writeRemoteNotifySilentPushEnabled,
        WatchLinkPrefs.KEY_NOTIFY_SILENT_FOCUS_ENABLED to ModuleScope::writeRemoteNotifySilentFocusEnabled,
        WatchLinkPrefs.KEY_NOTIFY_SILENT_GAME_ENABLED to ModuleScope::writeRemoteNotifySilentGameEnabled,
        WatchLinkPrefs.KEY_NOTIFY_DISCONNECT_STAGE_ENABLED to ModuleScope::writeRemoteNotifyDisconnectStageEnabled,
        WatchLinkPrefs.KEY_NOTIFY_BURST_THROTTLE_ENABLED to ModuleScope::writeRemoteNotifyBurstThrottleEnabled,
        WatchLinkPrefs.KEY_NOTIFY_REMOVAL_SYNC_ENABLED to ModuleScope::writeNotifyRemovalSyncEnabled,
        WatchLinkPrefs.KEY_NOTIFY_MUTE_DND_ENABLED to ModuleScope::writeRemoteNotifyMuteDndEnabled,
        WatchLinkPrefs.KEY_TIMER_ENABLED to { value: Boolean, done: Consumer<Boolean> ->
            ModuleScope.writeTimerOption(WatchLinkPrefs.KEY_TIMER_ENABLED, value, done)
        },
        WatchLinkPrefs.KEY_TIMER_LIVE to { value: Boolean, done: Consumer<Boolean> ->
            ModuleScope.writeTimerOption(WatchLinkPrefs.KEY_TIMER_LIVE, value, done)
        },
        WatchLinkPrefs.KEY_TIMER_RESTART to { value: Boolean, done: Consumer<Boolean> ->
            ModuleScope.writeTimerOption(WatchLinkPrefs.KEY_TIMER_RESTART, value, done)
        },
        WatchLinkPrefs.KEY_SLEEP_PAUSE_MEDIA_ENABLED to ModuleScope::writeRemoteSleepPauseMediaEnabled,
        WatchLinkPrefs.KEY_SLEEP_AUTO_DND_ENABLED to ModuleScope::writeRemoteSleepAutoDndEnabled,
        WatchLinkPrefs.KEY_WAKE_EXIT_DND_ENABLED to ModuleScope::writeRemoteWakeExitDndEnabled,
        WatchLinkPrefs.KEY_SLEEP_STOP_VIDEO_ENABLED to ModuleScope::writeRemoteSleepStopVideoEnabled,
        WatchLinkPrefs.KEY_GAME_FLASHBACK_ENABLED to ModuleScope::writeRemoteGameFlashbackEnabled,
    )

    private class NumberOption(
        val defaultValue: Int,
        val clamp: (Int) -> Int,
        val write: (Int, Consumer<Boolean>) -> Unit,
    )

    private val numbers = mapOf(
        WatchLinkPrefs.KEY_NOTIFY_BURST_THROTTLE_SEC to NumberOption(
            WatchLinkPrefs.DEFAULT_NOTIFY_BURST_THROTTLE_SEC, WatchLinkPrefs::clampNotifyBurstThrottleSec,
            ModuleScope::writeRemoteNotifyBurstThrottleSec),
        WatchLinkPrefs.KEY_GAME_FLASHBACK_LEAD_SEC to NumberOption(
            WatchLinkPrefs.DEFAULT_GAME_FLASHBACK_LEAD_SEC, WatchLinkPrefs::clampGameFlashbackLeadSec,
            ModuleScope::writeRemoteGameFlashbackLeadSec),
        WatchLinkPrefs.KEY_BATTERY_PHONE_LOW_THRESHOLD to NumberOption(
            WatchLinkPrefs.DEFAULT_BATTERY_LOW_THRESHOLD, WatchLinkPrefs::clampBatteryLowThreshold,
            ModuleScope::writeRemoteBatteryPhoneLowThreshold),
        WatchLinkPrefs.KEY_BATTERY_WATCH_LOW_THRESHOLD to NumberOption(
            WatchLinkPrefs.DEFAULT_BATTERY_LOW_THRESHOLD, WatchLinkPrefs::clampBatteryLowThreshold,
            ModuleScope::writeRemoteBatteryWatchLowThreshold),
        WatchLinkPrefs.KEY_BATTERY_WATCH_CHARGE_THRESHOLD to NumberOption(
            WatchLinkPrefs.DEFAULT_BATTERY_CHARGE_THRESHOLD, WatchLinkPrefs::clampBatteryChargeThreshold,
            ModuleScope::writeRemoteBatteryWatchChargeThreshold),
    )

    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val ok = try {
            (method == "set" || method == "check") && arg != null && extras != null &&
                trustedCaller() && handle(arg, extras, method == "check")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (_: Exception) {
            false
        }
        return Bundle().apply { putBoolean("ok", ok) }
    }

    @Suppress("DEPRECATION")
    private fun trustedCaller(): Boolean {
        val uid = Binder.getCallingUid()
        if (UserHandle.getUserHandleForUid(uid) != Process.myUserHandle() || callingPackage != HEALTH) return false
        val pm = context?.packageManager ?: return false
        if (pm.getPackagesForUid(uid)?.singleOrNull() != HEALTH) return false
        val modern = Build.VERSION.SDK_INT >= 28
        val info = pm.getPackageInfo(HEALTH, if (modern) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES)
        if (info.packageName != HEALTH || info.applicationInfo?.uid != uid || info.sharedUserId != null) return false
        val signers = if (modern) info.signingInfo?.apkContentsSigners else info.signatures
        val signer = signers?.singleOrNull() ?: return false
        val digest = MessageDigest.getInstance("SHA-256").digest(signer.toByteArray())
        val pin = if (Build.VERSION.SDK_INT >= 33) CURRENT_PIN else LEGACY_PIN
        return digest.joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') } == pin
    }

    @Suppress("DEPRECATION")
    private fun handle(key: String, extras: Bundle, checkOnly: Boolean): Boolean {
        if (extras.size() != 2) return false
        val number = numbers[key]
        if (number != null) {
            val expected = extras.get("expected") as? Int ?: return false
            val value = extras.get("value") as? Int ?: return false
            if (number.clamp(expected) != expected || number.clamp(value) != value) return false
            return commit(key, expected, value, checkOnly, number.write)
        }
        val write = writers[key] ?: return false
        val expected = extras.get("expected") as? Boolean ?: return false
        val value = extras.get("value") as? Boolean ?: return false
        return commit(key, expected, value, checkOnly, write)
    }

    private fun <T : Any> commit(key: String, expected: T, value: T, checkOnly: Boolean,
                                 write: (T, Consumer<Boolean>) -> Unit): Boolean {
        // ModuleScope dispatches commit callbacks on the main thread.
        if (Looper.myLooper() == Looper.getMainLooper() || !busy.compareAndSet(false, true)) return false
        var pending: CompletableFuture<Boolean>? = null
        try {
            if (read(key, initial = true) != expected) return false
            if (checkOnly || value == expected) return true
            val result = CompletableFuture<Boolean>()
            write(value, Consumer { result.complete(it) })
            pending = result
            return result.get(2, TimeUnit.SECONDS) && read(key, initial = false) == value
        } finally {
            // A timed-out commit can still complete. Don't admit another IPC until it does.
            val commit = pending
            if (commit == null) busy.set(false) else commit.whenComplete { _, _ -> busy.set(false) }
        }
    }

    private fun read(key: String, initial: Boolean): Any? {
        val owner = context ?: return null
        // The first refresh installs the listener; its bind task can be queued behind that refresh.
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(if (initial) 1800L else 1000L)
        while (true) {
            val result = CompletableFuture<ModuleScope.View>()
            ModuleScope.refresh(owner, false) { result.complete(it) }
            val view = result.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
            if (!view.frameworkConnected() || !view.remotePrefsSupported()) {
                if (!initial || deadline - System.nanoTime() <= TimeUnit.MILLISECONDS.toNanos(75)) return null
                Thread.sleep(75)
                continue
            }
            val settings = view.settings()
            if (!view.ohealthGranted() || !view.healthGranted() || settings.toggle(HealthSyncConfig.DEVICE) != true) return null
            when (key) {
                WatchLinkPrefs.KEY_ENABLED, WatchLinkPrefs.KEY_TIMER_ENABLED,
                WatchLinkPrefs.KEY_TIMER_LIVE, WatchLinkPrefs.KEY_TIMER_RESTART -> if (!view.clockGranted()) return null
                WatchLinkPrefs.KEY_CALENDAR_ENABLED -> if (!view.calendarGranted()) return null
            }
            // Defaults apply only to absent keys before writing, never to the verification read.
            val number = numbers[key]
            if (number != null) {
                settings.integer(key)?.let { return it }
                if (!initial || settings.toggle(key) != null || settings.string(key) != null) return null
                return number.defaultValue
            }
            settings.toggle(key)?.let { return it }
            if (!initial || settings.integer(key) != null || settings.string(key) != null) return null
            return false
        }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0

    private companion object {
        const val HEALTH = "com.heytap.health"
        // apksigner verify --print-certs, 6.13.2_002f743_261208. Pin only the active signer per SDK.
        const val CURRENT_PIN = "a1e80e14e2dcc6571f5799f4935efb1b655ed8a27cfbedce5db64edbfefcc47a"
        const val LEGACY_PIN = "38bd2bbfa86127bd03c11195b507321358fe2ba116c54a16c713b91e39fa393e"
    }
}

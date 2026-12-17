package io.github.watchlink.setup;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import io.github.libxposed.service.HookedTarget;
import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;
import io.github.watchlink.alarm.probe.ProbeLog;
import io.github.watchlink.alarm.probe.TargetProfile;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** Owner UI only. Manages LSPosed API 102 scope, running-target inspection, hot reload, and RemotePreferences. */
public final class ModuleScope {
    /** Publish a complete immutable image before changing its small preference pointer. Null restores defaults. */
    public static void writeWatchImage(byte[] image,Consumer<Boolean> callback) {
        byte[] copy=image==null?null:image.clone();
        worker.execute(()->{
            listen();boolean written=false;XposedService service=framework;
            String hash=copy==null?"":io.github.watchlink.appearance.WatchImageConfig.hash(copy);
            try {
                if(service!=null&&supportsRemote(service)&&(copy==null||io.github.watchlink.appearance.WatchImageProcessor.valid(copy))) {
                    var prefs=service.getRemotePreferences(WatchLinkPrefs.GROUP);
                    boolean stored=false;
                    if(copy!=null)try(var in=new android.os.ParcelFileDescriptor.AutoCloseInputStream(service.openRemoteFile(io.github.watchlink.appearance.WatchImageConfig.fileName(hash)))) {
                        io.github.watchlink.appearance.WatchImageConfig.read(in,hash);stored=true;
                    }catch(Exception missingOrPartial){ /* Complete a missing/interrupted file before publication. */ }
                    if(copy!=null&&!stored) {
                        String name=io.github.watchlink.appearance.WatchImageConfig.fileName(hash);
                        try(var out=new android.os.ParcelFileDescriptor.AutoCloseOutputStream(service.openRemoteFile(name))) {
                            out.getChannel().truncate(0);out.write(copy);out.flush();out.getFD().sync();
                        }
                    }
                    written=prefs.edit().putString(io.github.watchlink.appearance.WatchImageConfig.KEY,hash)
                            .putLong(WatchLinkPrefs.KEY_UPDATED_AT,System.currentTimeMillis()).commit();
                    if(written) {
                        remoteSettings=remoteSettings.withValues(Map.of(io.github.watchlink.appearance.WatchImageConfig.KEY,hash));publish();
                        // Only our content-addressed images are eligible; interrupted edits cannot accumulate blobs.
                        for(String name:service.listRemoteFiles())if(name.matches("watch_image_[0-9a-f]{64}\\.webp")
                                &&!name.equals(hash.isEmpty()?"":io.github.watchlink.appearance.WatchImageConfig.fileName(hash)))service.deleteRemoteFile(name);
                    }
                }
            }catch(Exception e){ProbeLog.failure("WATCH_IMAGE_SAVE_FAILED",e);}
            boolean ok=written;new Handler(Looper.getMainLooper()).post(()->callback.accept(ok));
        });
    }
    public static void readWatchImage(Consumer<byte[]> callback) {
        worker.execute(()->{
            byte[] result=null;XposedService service=framework;
            try {
                if(service!=null&&supportsRemote(service)) {
                    String hash=service.getRemotePreferences(WatchLinkPrefs.GROUP).getString(io.github.watchlink.appearance.WatchImageConfig.KEY,"");
                    if(io.github.watchlink.appearance.WatchImageConfig.validHash(hash))try(var in=new android.os.ParcelFileDescriptor.AutoCloseInputStream(service.openRemoteFile(io.github.watchlink.appearance.WatchImageConfig.fileName(hash)))) {
                        byte[] bytes=io.github.watchlink.appearance.WatchImageConfig.read(in,hash);
                        if(io.github.watchlink.appearance.WatchImageProcessor.valid(bytes))result=bytes;
                    }
                }
            }catch(Exception ignored){}
            byte[] value=result;new Handler(Looper.getMainLooper()).post(()->callback.accept(value));
        });
    }
    public static final List<String> REQUIRED_PACKAGES = List.of(
            TargetProfile.CLOCK.packageName, TargetProfile.HEALTH.packageName);
    public static final List<String> OPTIONAL_PACKAGES = List.of(
            TargetProfile.CALENDAR.packageName,
            TargetProfile.WIRELESS_SETTINGS.packageName,
            TargetProfile.UMS.packageName,
            TargetProfile.MY_DEVICES.packageName, "com.heytap.health");

    public record TargetRuntime(String state, long loadedVersionCode) {
        public static final TargetRuntime UNSUPPORTED = new TargetRuntime("UNSUPPORTED", 0);
        public static final TargetRuntime ABSENT = new TargetRuntime("ABSENT", 0);

        public boolean isStale() {
            return "STALE".equals(state) || "FAILED".equals(state);
        }

        public boolean isReloading() {
            return "RELOADING".equals(state);
        }

        public boolean isRunning() {
            return !"UNSUPPORTED".equals(state) && !"ABSENT".equals(state);
        }
    }

    public enum TargetQueryState {
        DISCONNECTED, UNSUPPORTED, QUERY_FAILED, READY;

        static TargetQueryState fromVersion(boolean connected, int api) {
            if (!connected) return DISCONNECTED;
            return api >= XposedService.API_102 ? READY : UNSUPPORTED;
        }
    }

    public record RunningProcess(String name, int pid, TargetRuntime runtime) {}

    public record View(boolean frameworkConnected,
                       String frameworkName,
                       String frameworkVersion,
                       int frameworkApiVersion,
                       boolean clockGranted, boolean healthGranted, boolean calendarGranted,
                       boolean wirelessGranted, boolean umsGranted,
                       boolean clockActive, boolean healthActive, boolean calendarActive,
                       boolean wirelessActive, boolean umsActive,
                       TargetRuntime clockRuntime, TargetRuntime healthRuntime,
                       TargetRuntime calendarRuntime, TargetRuntime wirelessRuntime,
                       TargetRuntime umsRuntime, TargetRuntime daemonRuntime,
                       boolean checking,
                       boolean requestPending, String requestResult,
                       boolean remotePrefsSupported,
                       boolean myDevicesGranted, boolean myDevicesActive, TargetRuntime myDevicesRuntime,
                       SettingsSnapshot settings,
                       boolean ohealthGranted, List<RunningProcess> runningProcesses, TargetQueryState targetQuery) {
        public View(boolean frameworkConnected,
                    String frameworkName,
                    String frameworkVersion,
                    int frameworkApiVersion,
                    boolean clockGranted, boolean healthGranted, boolean calendarGranted,
                    boolean wirelessGranted, boolean umsGranted,
                    boolean clockActive, boolean healthActive, boolean calendarActive,
                    boolean wirelessActive, boolean umsActive,
                    TargetRuntime clockRuntime, TargetRuntime healthRuntime,
                    TargetRuntime calendarRuntime, TargetRuntime wirelessRuntime,
                    TargetRuntime umsRuntime, TargetRuntime daemonRuntime,
                    boolean checking,
                    boolean requestPending, String requestResult,
                    boolean remotePrefsSupported,
                    boolean myDevicesGranted, boolean myDevicesActive, TargetRuntime myDevicesRuntime,
                    SettingsSnapshot settings) {
            this(frameworkConnected, frameworkName, frameworkVersion, frameworkApiVersion,
                    clockGranted, healthGranted, calendarGranted, wirelessGranted, umsGranted,
                    clockActive, healthActive, calendarActive, wirelessActive, umsActive,
                    clockRuntime, healthRuntime, calendarRuntime, wirelessRuntime,
                    umsRuntime, daemonRuntime, checking, requestPending, requestResult,
                    remotePrefsSupported, myDevicesGranted, myDevicesActive, myDevicesRuntime,
                    settings, false, Collections.emptyList(), TargetQueryState.fromVersion(frameworkConnected, frameworkApiVersion));
        }

        public View(boolean frameworkConnected, String frameworkName, String frameworkVersion,
                    int frameworkApiVersion, boolean clockGranted, boolean healthGranted, boolean calendarGranted,
                    boolean clockActive, boolean healthActive, boolean calendarActive,
                    TargetRuntime clockRuntime, TargetRuntime healthRuntime, TargetRuntime calendarRuntime,
                    boolean checking, boolean requestPending, String requestResult,
                    boolean remotePrefsSupported, Boolean remoteEnabled, Boolean remoteCalendarEnabled) {
            this(frameworkConnected, frameworkName, frameworkVersion, frameworkApiVersion,
                    clockGranted, healthGranted, calendarGranted, false, false,
                    clockActive, healthActive, calendarActive, false, false,
                    clockRuntime, healthRuntime, calendarRuntime, TargetRuntime.ABSENT,
                    TargetRuntime.ABSENT, TargetRuntime.ABSENT, checking, requestPending, requestResult,
                    remotePrefsSupported, false, false, TargetRuntime.ABSENT,
                    initialSettings(remoteEnabled, remoteCalendarEnabled), false, Collections.emptyList(),
                    TargetQueryState.fromVersion(frameworkConnected, frameworkApiVersion));
        }

        private static SettingsSnapshot initialSettings(Boolean enabled, Boolean calendar) {
            Map<String, Object> values = new HashMap<>();
            if (enabled != null) values.put(WatchLinkPrefs.KEY_ENABLED, enabled);
            if (calendar != null) values.put(WatchLinkPrefs.KEY_CALENDAR_ENABLED, calendar);
            return SettingsSnapshot.UNKNOWN.withValues(values);
        }

        public Boolean remoteEnabled() { return settings.toggle(WatchLinkPrefs.KEY_ENABLED); }
        public Boolean remoteCalendarEnabled() { return settings.toggle(WatchLinkPrefs.KEY_CALENDAR_ENABLED); }
        public Boolean remoteWifiAutoSyncEnabled() { return settings.toggle(WatchLinkPrefs.KEY_WIFI_AUTO_SYNC_ENABLED); }
        public Boolean remoteLiveWindowEnabled() { return settings.toggle(WatchLinkPrefs.KEY_LIVE_WINDOW_ENABLED); }
        public Boolean remoteGameFlashbackEnabled() { return settings.toggle(WatchLinkPrefs.KEY_GAME_FLASHBACK_ENABLED); }
        public Boolean remoteNotifyMuteDndEnabled() { return settings.toggle(WatchLinkPrefs.KEY_NOTIFY_MUTE_DND_ENABLED); }
        public Boolean remoteNotifySilentPushEnabled() { return settings.toggle(WatchLinkPrefs.KEY_NOTIFY_SILENT_PUSH_ENABLED); }
        public Boolean remoteNotifySilentFocusEnabled() { return settings.toggle(WatchLinkPrefs.KEY_NOTIFY_SILENT_FOCUS_ENABLED); }
        public Boolean remoteWechatSilentTakeoverEnabled() { return settings.toggle(WatchLinkPrefs.KEY_WECHAT_SILENT_TAKEOVER_ENABLED); }
        public Boolean remoteNotifySilentGameEnabled() { return settings.toggle(WatchLinkPrefs.KEY_NOTIFY_SILENT_GAME_ENABLED); }
        public Boolean remoteNotifyDisconnectStageEnabled() { return settings.toggle(WatchLinkPrefs.KEY_NOTIFY_DISCONNECT_STAGE_ENABLED); }
        public Boolean remoteNotifyBurstThrottleEnabled() { return settings.toggle(WatchLinkPrefs.KEY_NOTIFY_BURST_THROTTLE_ENABLED); }
        public Boolean remoteBatteryPhoneFullWatchEnabled() { return settings.toggle(WatchLinkPrefs.KEY_BATTERY_PHONE_FULL_WATCH_ENABLED); }
        public Boolean remoteBatteryPhoneLowWatchEnabled() { return settings.toggle(WatchLinkPrefs.KEY_BATTERY_PHONE_LOW_WATCH_ENABLED); }
        public Boolean remoteBatteryWatchFullPhoneEnabled() { return settings.toggle(WatchLinkPrefs.KEY_BATTERY_WATCH_FULL_PHONE_ENABLED); }
        public Boolean remoteBatteryWatchLowPhoneEnabled() { return settings.toggle(WatchLinkPrefs.KEY_BATTERY_WATCH_LOW_PHONE_ENABLED); }
        public Boolean remoteSleepAutoDndEnabled() { return settings.toggle(WatchLinkPrefs.KEY_SLEEP_AUTO_DND_ENABLED); }
        public Boolean remoteWakeExitDndEnabled() { return settings.toggle(WatchLinkPrefs.KEY_WAKE_EXIT_DND_ENABLED); }
        public Boolean remoteSleepPauseMediaEnabled() { return settings.toggle(WatchLinkPrefs.KEY_SLEEP_PAUSE_MEDIA_ENABLED); }
        public Boolean remoteSleepStopVideoEnabled() { return settings.toggle(WatchLinkPrefs.KEY_SLEEP_STOP_VIDEO_ENABLED); }
        public Boolean remoteMyDevicesCardEnabled() { return settings.toggle(WatchLinkPrefs.KEY_MYDEVICES_CARD_ENABLED); }
        public Boolean remoteRawCommandDebugEnabled() { return settings.toggle(WatchLinkPrefs.KEY_RAW_COMMAND_DEBUG); }
        public Integer remoteGameFlashbackLeadSec() {
            Integer value = settings.integer(WatchLinkPrefs.KEY_GAME_FLASHBACK_LEAD_SEC);
            return value == null ? null : WatchLinkPrefs.clampGameFlashbackLeadSec(value);
        }
        public Integer remoteNotifyBurstThrottleSec() {
            Integer value = settings.integer(WatchLinkPrefs.KEY_NOTIFY_BURST_THROTTLE_SEC);
            return value == null ? null : WatchLinkPrefs.clampNotifyBurstThrottleSec(value);
        }
        public Integer remoteBatteryPhoneLowThreshold() {
            Integer value = settings.integer(WatchLinkPrefs.KEY_BATTERY_PHONE_LOW_THRESHOLD);
            return value == null ? null : WatchLinkPrefs.clampBatteryLowThreshold(value);
        }
        public Integer remoteBatteryWatchLowThreshold() {
            Integer value = settings.integer(WatchLinkPrefs.KEY_BATTERY_WATCH_LOW_THRESHOLD);
            return value == null ? null : WatchLinkPrefs.clampBatteryLowThreshold(value);
        }
        public Integer remoteBatteryWatchChargeThreshold() {
            Integer value = settings.integer(WatchLinkPrefs.KEY_BATTERY_WATCH_CHARGE_THRESHOLD);
            return value == null ? null : WatchLinkPrefs.clampBatteryChargeThreshold(value);
        }
        public String remoteMyDevicesTapTarget() {
            String value = settings.string(WatchLinkPrefs.KEY_MYDEVICES_TAP_TARGET);
            return value == null ? null : WatchLinkPrefs.normalizeTapTarget(value);
        }
        public String remoteSleepStopVideoCustomPkgs() {
            String value = settings.string(WatchLinkPrefs.KEY_SLEEP_STOP_VIDEO_CUSTOM_PKGS);
            return value == null ? null : io.github.watchlink.notify.SleepVideoStopPolicy.serializeCustomPackages(
                    io.github.watchlink.notify.SleepVideoStopPolicy.parseCustomPackages(value));
        }

        public boolean configured() { return frameworkConnected && clockGranted && healthGranted; }

        public boolean active() {
            return clockActive && healthActive && (!frameworkConnected || configured());
        }

        public boolean calendarReady() {
            return calendarActive && (!frameworkConnected || calendarGranted);
        }

        public boolean wirelessReady() {
            return wirelessActive && (!frameworkConnected || wirelessGranted);
        }

        public boolean umsReady() {
            return umsActive && (!frameworkConnected || umsGranted);
        }

        public boolean supportsApi102() {
            return frameworkConnected && frameworkApiVersion >= XposedService.API_102;
        }

        public boolean hasStaleTarget() {
            return targetQuery == TargetQueryState.READY && (runningProcesses.stream().anyMatch(p -> p.runtime().isStale()) || clockRuntime.isStale() || healthRuntime.isStale()
                    || daemonRuntime.isStale()
                    || (calendarGranted && calendarRuntime.isStale())
                    || (wirelessGranted && wirelessRuntime.isStale())
                    || (umsGranted && umsRuntime.isStale())
                    || (myDevicesGranted && myDevicesRuntime.isStale()));
        }

        public boolean canHotReloadAny() {
            return targetQuery == TargetQueryState.READY
                    && (!runningProcesses.isEmpty() || clockRuntime.isRunning() || healthRuntime.isRunning() || daemonRuntime.isRunning()
                    || calendarRuntime.isRunning() || wirelessRuntime.isRunning() || umsRuntime.isRunning()
                    || myDevicesRuntime.isRunning());
        }
    }

    private static final long PROBE_TIMEOUT_MS = 4_000;
    private static final long REFRESH_INTERVAL_MS = 5_000;
    private static final long REQUEST_TIMEOUT_MS = 120_000;
    private static final long HOT_RELOAD_TIMEOUT_MS = 8_000;
    private static final TargetProfile[] TARGETS = {
            TargetProfile.CLOCK, TargetProfile.CALENDAR, TargetProfile.HEALTH,
            TargetProfile.WIRELESS_SETTINGS, TargetProfile.UMS, TargetProfile.MY_DEVICES
    };
    private static final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "WatchLink-scope");
        thread.setDaemon(true);
        return thread;
    });
    static {
        worker.setKeepAliveTime(15, TimeUnit.SECONDS);
        worker.allowCoreThreadTimeOut(true);
    }

    private static volatile View snapshot = new View(false, "", "", 0,
            false, false, false, false, false, false,
            TargetRuntime.UNSUPPORTED, TargetRuntime.UNSUPPORTED, TargetRuntime.UNSUPPORTED,
            false, false, "IDLE", false, null, null);
    private static SettingsSnapshot remoteSettings = SettingsSnapshot.UNKNOWN;
    private static boolean listening;
    private static XposedService framework;
    private static String frameworkName = "";
    private static String frameworkVersion = "";
    private static int frameworkApiVersion;
    private static TargetQueryState targetQuery = TargetQueryState.DISCONNECTED;
    private static List<String> grants;
    private static boolean remotePrefsSupported;
    public static void writeNotifyRemovalSyncEnabled(boolean enabled, Consumer<Boolean> callback) {
        writeRemoteBoolean(WatchLinkPrefs.KEY_NOTIFY_REMOVAL_SYNC_ENABLED, enabled, callback);
    }

    public static void writePurificationSwitch(String key, boolean enabled, Consumer<Boolean> callback) {
        if (!HealthPurificationConfig.SWITCH_KEYS.contains(key)) throw new IllegalArgumentException("Unknown purification switch");
        writePurificationSwitches(List.of(key), enabled, callback);
    }

    public static void writePurificationSwitches(List<String> keys, boolean enabled, Consumer<Boolean> callback) {
        if (keys == null || keys.isEmpty()) throw new IllegalArgumentException("Empty purification switches");
        List<String> copy = List.copyOf(keys);
        for (String key : copy) {
            if (!HealthPurificationConfig.SWITCH_KEYS.contains(key))
                throw new IllegalArgumentException("Unknown purification switch");
        }
        worker.execute(() -> {
            listen();
            boolean written = false;
            XposedService service = framework;
            if (service != null && supportsRemote(service)) {
                try {
                    SharedPreferences prefs = service.getRemotePreferences(WatchLinkPrefs.GROUP);
                    SharedPreferences.Editor editor = prefs.edit();
                    for (String key : copy) editor.putBoolean(key, enabled);
                    written = editor.putLong(WatchLinkPrefs.KEY_UPDATED_AT, System.currentTimeMillis()).commit();
                    if (written) {
                        remotePrefsSupported = true;
                        Map<String, Object> changes = new HashMap<>();
                        for (String key : copy) changes.put(key, enabled);
                        remoteSettings = remoteSettings.withValues(changes);
                        ProbeLog.info("REMOTE_PREFS_SAVED");
                        publish();
                    }
                } catch (RuntimeException error) {
                    ProbeLog.failure("REMOTE_PREFS_WRITE_FAILED", error);
                }
            }
            boolean ok = written;
            new Handler(Looper.getMainLooper()).post(() -> callback.accept(ok));
        });
    }

    public static void writePurificationHours(String key, int hours, Consumer<Boolean> callback) {
        if (!HealthPurificationConfig.isHoursKey(key) || !HealthPurificationConfig.validHours(hours))
            throw new IllegalArgumentException("Invalid purification interval");
        writeRemoteInt(key, hours, callback);
    }

    private static TargetRuntime clockRuntime = TargetRuntime.UNSUPPORTED;
    private static TargetRuntime healthRuntime = TargetRuntime.UNSUPPORTED;
    private static TargetRuntime calendarRuntime = TargetRuntime.UNSUPPORTED;
    private static TargetRuntime wirelessRuntime = TargetRuntime.UNSUPPORTED;
    private static TargetRuntime umsRuntime = TargetRuntime.UNSUPPORTED;
    private static TargetRuntime myDevicesRuntime = TargetRuntime.UNSUPPORTED;
    private static TargetRuntime daemonRuntime = TargetRuntime.UNSUPPORTED;
    private static final Map<RunningProcess, HookedTarget> runningTargets = new LinkedHashMap<>();
    private static final Set<String> awaiting = new HashSet<>();
    private static List<String> awaitingRequested = List.of();
    private static long requestId;
    private static boolean requestFailed;
    private static String result = "IDLE";
    private static long lastProbe = -REFRESH_INTERVAL_MS;
    private static Probe probe;
    private static boolean clockActive, healthActive, calendarActive, wirelessActive, umsActive, myDevicesActive;

    public static View inspect() { return snapshot; }

    public static void writeHealthSyncSwitch(String key, boolean enabled, Consumer<Boolean> callback) {
        if (!io.github.watchlink.healthsync.HealthSyncConfig.KEYS.contains(key)) throw new IllegalArgumentException("Unknown sync switch");
        writeRemoteBoolean(key, enabled, callback);
    }

    static List<String> missingFrom(List<String> granted) {
        return missingPackages(REQUIRED_PACKAGES, granted);
    }

    static List<String> missingPackages(List<String> wanted, List<String> granted) {
        List<String> missing = new ArrayList<>(wanted);
        if (granted != null) missing.removeAll(granted);
        return missing;
    }

    static TargetRuntime classifyState(String rawState, long versionCode) {
        if (rawState == null) return TargetRuntime.ABSENT;
        return switch (rawState) {
            case "UP_TO_DATE", "STALE", "RELOADING", "FAILED" ->
                    new TargetRuntime(rawState, Math.max(0L, versionCode));
            default -> TargetRuntime.ABSENT;
        };
    }

    public static void refresh(Context owner) {
        refresh(owner, false);
    }

    public static void refresh(Context owner, boolean force) {
        refresh(owner, force, null);
    }

    /** Completes after configuration has been read and published, never while it is being rebuilt. */
    public static void refresh(Context owner, boolean force, Consumer<View> callback) {
        Context app = owner.getApplicationContext();
        worker.execute(() -> {
            try {
                listen();
                readFrameworkState();
                long now = SystemClock.elapsedRealtime();
                if (force || now - lastProbe >= REFRESH_INTERVAL_MS) {
                    lastProbe = now;
                    probeHosts(app, now);
                }
            } finally {
                publish();
                if (callback != null) callback.accept(snapshot);
            }
        });
    }

    /** Persists the Clock alarm toggle to LSPosed RemotePreferences so hosts read it across reboots with zero owner process. */
    public static void writeRemoteEnabled(boolean enabled, Consumer<Boolean> callback) {
        writeRemoteBoolean(WatchLinkPrefs.KEY_ENABLED, enabled, callback);
    }

    /** Persists the Calendar strong-reminder toggle to LSPosed RemotePreferences. */
    public static void writeRemoteCalendarEnabled(boolean enabled, Consumer<Boolean> callback) {
        writeRemoteBoolean(WatchLinkPrefs.KEY_CALENDAR_ENABLED, enabled, callback);
    }

    /** Persists the Route 1B automatic Wi-Fi sync toggle to LSPosed RemotePreferences. */
    public static void writeRemoteWifiAutoSyncEnabled(boolean enabled, Consumer<Boolean> callback) {
        writeRemoteBoolean(WatchLinkPrefs.KEY_WIFI_AUTO_SYNC_ENABLED, enabled, callback);
    }

    /** Persists the Fluid Cloud / Live Window sync toggle to LSPosed RemotePreferences. */
    public static void writeRemoteLiveWindowEnabled(boolean enabled, Consumer<Boolean> callback) {
        writeRemoteBoolean(WatchLinkPrefs.KEY_LIVE_WINDOW_ENABLED, enabled, callback);
    }

    public static void writeRemoteIndependentDeliveryEnabled(boolean enabled, Consumer<Boolean> callback) {
        writeRemoteBoolean(WatchLinkPrefs.KEY_INDEPENDENT_DELIVERY, enabled, callback);
    }

    /** Persists the independent Game Flashback sync toggle to LSPosed RemotePreferences. */
    public static void writeRemoteGameFlashbackEnabled(boolean enabled, Consumer<Boolean> callback) {
        writeRemoteBoolean(WatchLinkPrefs.KEY_GAME_FLASHBACK_ENABLED, enabled, callback);
    }

    /** Persists the Game Flashback revive pre-alert lead seconds (0..30) to LSPosed RemotePreferences. */
    public static void writeRemoteGameFlashbackLeadSec(int leadSec, Consumer<Boolean> callback) {
        writeRemoteInt(WatchLinkPrefs.KEY_GAME_FLASHBACK_LEAD_SEC,
                WatchLinkPrefs.clampGameFlashbackLeadSec(leadSec), callback);
    }

    /** Persists the phone-DND watch notification silent-push toggle to LSPosed RemotePreferences. */
    public static void writeRemoteNotifyMuteDndEnabled(boolean enabled, Consumer<Boolean> callback) {
        writeRemoteBoolean(WatchLinkPrefs.KEY_NOTIFY_MUTE_DND_ENABLED, enabled, callback);
    }

    /** Persists the phone-silent-notification watch silent-push toggle to LSPosed RemotePreferences. */
    public static void writeRemoteNotifySilentPushEnabled(boolean enabled, Consumer<Boolean> callback) {
        writeRemoteBoolean(WatchLinkPrefs.KEY_NOTIFY_SILENT_PUSH_ENABLED, enabled, callback);
    }

    /** Persists the ZenSpace/Focus-mode watch silent-push toggle to LSPosed RemotePreferences. */
    public static void writeRemoteNotifySilentFocusEnabled(boolean enabled, Consumer<Boolean> callback) {
        writeRemoteBoolean(WatchLinkPrefs.KEY_NOTIFY_SILENT_FOCUS_ENABLED, enabled, callback);
    }

    /** Persists the opt-in WeChat silent takeover toggle to LSPosed RemotePreferences. */
    public static void writeRemoteWechatSilentTakeoverEnabled(boolean enabled, Consumer<Boolean> callback) {
        writeRemoteBoolean(WatchLinkPrefs.KEY_WECHAT_SILENT_TAKEOVER_ENABLED, enabled, callback);
    }

    /** Persists the game-foreground watch silent-push toggle to LSPosed RemotePreferences. */
    public static void writeRemoteNotifySilentGameEnabled(boolean enabled, Consumer<Boolean> callback) {
        writeRemoteBoolean(WatchLinkPrefs.KEY_NOTIFY_SILENT_GAME_ENABLED, enabled, callback);
    }

    /** Persists the short-disconnect notification staging toggle to LSPosed RemotePreferences. */
    public static void writeRemoteNotifyDisconnectStageEnabled(boolean enabled, Consumer<Boolean> callback) {
        writeRemoteBoolean(WatchLinkPrefs.KEY_NOTIFY_DISCONNECT_STAGE_ENABLED, enabled, callback);
    }

    /** Persists the same-app burst notification throttling toggle to LSPosed RemotePreferences. */
    public static void writeRemoteNotifyBurstThrottleEnabled(boolean enabled, Consumer<Boolean> callback) {
        writeRemoteBoolean(WatchLinkPrefs.KEY_NOTIFY_BURST_THROTTLE_ENABLED, enabled, callback);
    }

    /** Persists the same-app burst notification throttle interval (1..300s) to LSPosed RemotePreferences. */
    public static void writeRemoteNotifyBurstThrottleSec(int sec, Consumer<Boolean> callback) {
        writeRemoteInt(WatchLinkPrefs.KEY_NOTIFY_BURST_THROTTLE_SEC,
                WatchLinkPrefs.clampNotifyBurstThrottleSec(sec), callback);
    }

    /** Persists the phone-full -> watch alert toggle to LSPosed RemotePreferences. */
    public static void writeRemoteBatteryPhoneFullWatchEnabled(boolean enabled, Consumer<Boolean> callback) {
        writeRemoteBoolean(WatchLinkPrefs.KEY_BATTERY_PHONE_FULL_WATCH_ENABLED, enabled, callback);
    }

    /** Persists the phone-low -> watch alert toggle to LSPosed RemotePreferences. */
    public static void writeRemoteBatteryPhoneLowWatchEnabled(boolean enabled, Consumer<Boolean> callback) {
        writeRemoteBoolean(WatchLinkPrefs.KEY_BATTERY_PHONE_LOW_WATCH_ENABLED, enabled, callback);
    }

    /** Persists the phone low-battery alert threshold (1..80%) to LSPosed RemotePreferences. */
    public static void writeRemoteBatteryPhoneLowThreshold(int percent, Consumer<Boolean> callback) {
        writeRemoteInt(WatchLinkPrefs.KEY_BATTERY_PHONE_LOW_THRESHOLD,
                WatchLinkPrefs.clampBatteryLowThreshold(percent), callback);
    }

    /** Persists the watch-full -> phone alert toggle to LSPosed RemotePreferences. */
    public static void writeRemoteBatteryWatchFullPhoneEnabled(boolean enabled, Consumer<Boolean> callback) {
        writeRemoteBoolean(WatchLinkPrefs.KEY_BATTERY_WATCH_FULL_PHONE_ENABLED, enabled, callback);
    }

    /** Persists the watch-low -> phone alert toggle to LSPosed RemotePreferences. */
    public static void writeRemoteBatteryWatchLowPhoneEnabled(boolean enabled, Consumer<Boolean> callback) {
        writeRemoteBoolean(WatchLinkPrefs.KEY_BATTERY_WATCH_LOW_PHONE_ENABLED, enabled, callback);
    }

    /** Persists the watch low-battery alert threshold (1..80%) to LSPosed RemotePreferences. */
    public static void writeRemoteBatteryWatchLowThreshold(int percent, Consumer<Boolean> callback) {
        writeRemoteInt(WatchLinkPrefs.KEY_BATTERY_WATCH_LOW_THRESHOLD,
                WatchLinkPrefs.clampBatteryLowThreshold(percent), callback);
    }

    /** Persists the watch charging alert threshold (60..100%, default 100%). */
    public static void writeRemoteBatteryWatchChargeThreshold(int percent, Consumer<Boolean> callback) {
        writeRemoteInt(WatchLinkPrefs.KEY_BATTERY_WATCH_CHARGE_THRESHOLD,
                WatchLinkPrefs.clampBatteryChargeThreshold(percent), callback);
    }

    /** Persists the watch-sleep auto phone DND toggle to LSPosed RemotePreferences. */
    public static void writeRemoteSleepAutoDndEnabled(boolean enabled, Consumer<Boolean> callback) {
        writeRemoteBoolean(WatchLinkPrefs.KEY_SLEEP_AUTO_DND_ENABLED, enabled, callback);
    }

    /** Persists the watch-wake auto exit phone DND toggle to LSPosed RemotePreferences. */
    public static void writeRemoteWakeExitDndEnabled(boolean enabled, Consumer<Boolean> callback) {
        writeRemoteBoolean(WatchLinkPrefs.KEY_WAKE_EXIT_DND_ENABLED, enabled, callback);
    }

    /** Persists the watch-sleep auto pause phone media playback toggle to LSPosed RemotePreferences. */
    public static void writeRemoteSleepPauseMediaEnabled(boolean enabled, Consumer<Boolean> callback) {
        writeRemoteBoolean(WatchLinkPrefs.KEY_SLEEP_PAUSE_MEDIA_ENABLED, enabled, callback);
    }

    /** Persists the watch-sleep auto stop short-video/live apps toggle to LSPosed RemotePreferences. */
    public static void writeRemoteSleepStopVideoEnabled(boolean enabled, Consumer<Boolean> callback) {
        writeRemoteBoolean(WatchLinkPrefs.KEY_SLEEP_STOP_VIDEO_ENABLED, enabled, callback);
    }

    /** Persists user-added custom short-video/live app package names to LSPosed RemotePreferences. */
    public static void writeRemoteSleepStopVideoCustomPkgs(String raw, Consumer<Boolean> callback) {
        String normalized = io.github.watchlink.notify.SleepVideoStopPolicy.serializeCustomPackages(
                io.github.watchlink.notify.SleepVideoStopPolicy.parseCustomPackages(raw));
        worker.execute(() -> {
            listen();
            boolean written = false;
            XposedService service = framework;
            if (service != null && supportsRemote(service)) {
                try {
                    SharedPreferences prefs = service.getRemotePreferences(WatchLinkPrefs.GROUP);
                    written = prefs.edit()
                            .putString(WatchLinkPrefs.KEY_SLEEP_STOP_VIDEO_CUSTOM_PKGS, normalized)
                            .putLong(WatchLinkPrefs.KEY_UPDATED_AT, System.currentTimeMillis())
                            .commit();
                    if (written) {
                        remotePrefsSupported = true;
                        remoteSettings = remoteSettings.withValues(Map.of(WatchLinkPrefs.KEY_SLEEP_STOP_VIDEO_CUSTOM_PKGS, normalized));
                        ProbeLog.info("REMOTE_PREFS_SAVED");
                        publish();
                    }
                } catch (RuntimeException error) {
                    ProbeLog.failure("REMOTE_PREFS_WRITE_FAILED", error);
                }
            }
            boolean ok = written;
            new Handler(Looper.getMainLooper()).post(() -> callback.accept(ok));
        });
    }

    /** Persists the ColorOS MyDevices native card toggle to LSPosed RemotePreferences. */
    public static void writeMyDevicesControlOption(String key, boolean enabled, Consumer<Boolean> callback) {
        if (!WatchLinkPrefs.KEY_MYDEVICES_PIN.equals(key) && !WatchLinkPrefs.KEY_MYDEVICES_PULL_REFRESH.equals(key))
            throw new IllegalArgumentException("Unknown control option");
        writeRemoteBoolean(key, enabled, callback);
    }

    public static void writeRemoteMyDevicesCardEnabled(boolean enabled, Consumer<Boolean> callback) {
        writeRemoteBoolean(WatchLinkPrefs.KEY_MYDEVICES_CARD_ENABLED, enabled, callback);
    }

    /** Persists the ColorOS MyDevices card tap target ("HEALTH" or "WATCHLINK") to LSPosed RemotePreferences. */
    public static void writeRemoteMyDevicesTapTarget(String target, Consumer<Boolean> callback) {
        String normalized = WatchLinkPrefs.normalizeTapTarget(target);
        worker.execute(() -> {
            listen();
            boolean written = false;
            XposedService service = framework;
            if (service != null && supportsRemote(service)) {
                try {
                    SharedPreferences prefs = service.getRemotePreferences(WatchLinkPrefs.GROUP);
                    written = prefs.edit()
                            .putString(WatchLinkPrefs.KEY_MYDEVICES_TAP_TARGET, normalized)
                            .putLong(WatchLinkPrefs.KEY_UPDATED_AT, System.currentTimeMillis())
                            .commit();
                    if (written) {
                        remotePrefsSupported = true;
                        remoteSettings = remoteSettings.withValues(Map.of(WatchLinkPrefs.KEY_MYDEVICES_TAP_TARGET, normalized));
                        ProbeLog.info("REMOTE_PREFS_SAVED");
                        publish();
                    }
                } catch (RuntimeException error) {
                    ProbeLog.failure("REMOTE_PREFS_WRITE_FAILED", error);
                }
            }
            boolean ok = written;
            new Handler(Looper.getMainLooper()).post(() -> callback.accept(ok));
        });
    }

    /** Persists the opt-in ADB raw watch command debug toggle to LSPosed RemotePreferences. */
    public static void writeRemoteRawCommandDebugEnabled(boolean enabled, Consumer<Boolean> callback) {
        writeRemoteBoolean(WatchLinkPrefs.KEY_RAW_COMMAND_DEBUG, enabled, callback);
    }

    public static void writeTimerOption(String key, boolean enabled, Consumer<Boolean> callback) {
        if (!WatchLinkPrefs.timerKey(key)) throw new IllegalArgumentException("Unknown timer setting");
        writeRemoteBoolean(key, enabled, callback);
    }

    private static void writeRemoteInt(String key, int value, Consumer<Boolean> callback) {
        worker.execute(() -> {
            listen();
            boolean written = false;
            XposedService service = framework;
            if (service != null && supportsRemote(service)) {
                try {
                    SharedPreferences prefs = service.getRemotePreferences(WatchLinkPrefs.GROUP);
                    written = prefs.edit()
                            .putInt(key, value)
                            .putLong(WatchLinkPrefs.KEY_UPDATED_AT, System.currentTimeMillis())
                            .commit();
                    if (written) {
                        remotePrefsSupported = true;
                        remoteSettings = remoteSettings.withValues(Map.of(key, value));
                        ProbeLog.info("REMOTE_PREFS_SAVED");
                        publish();
                    }
                } catch (RuntimeException error) {
                    ProbeLog.failure("REMOTE_PREFS_WRITE_FAILED", error);
                }
            }
            boolean ok = written;
            new Handler(Looper.getMainLooper()).post(() -> callback.accept(ok));
        });
    }

    private static void writeRemoteBoolean(String key, boolean enabled, Consumer<Boolean> callback) {
        worker.execute(() -> {
            listen();
            boolean written = false;
            XposedService service = framework;
            if (service != null && supportsRemote(service)) {
                try {
                    SharedPreferences prefs = service.getRemotePreferences(WatchLinkPrefs.GROUP);
                    SharedPreferences.Editor editor = prefs.edit().putBoolean(key, enabled);
                    if (io.github.watchlink.healthsync.HealthSyncConfig.ENABLED.equals(key)) {
                        String grant = io.github.watchlink.healthsync.HealthSyncConfig.GRANT;
                        if (enabled) editor.putString(grant, java.util.UUID.randomUUID().toString());
                        else editor.remove(grant);
                        // Stop old per-metric readers during rolling host upgrades.
                        editor.putBoolean("health_sync_enabled", false);
                    }
                    written = editor.putLong(WatchLinkPrefs.KEY_UPDATED_AT, System.currentTimeMillis()).commit();
                    if (written) {
                        remotePrefsSupported = true;
                        remoteSettings = remoteSettings.withValues(Map.of(key, enabled));
                        ProbeLog.info("REMOTE_PREFS_SAVED");
                        publish();
                    }
                } catch (RuntimeException error) {
                    ProbeLog.failure("REMOTE_PREFS_WRITE_FAILED", error);
                }
            }
            boolean ok = written;
            new Handler(Looper.getMainLooper()).post(() -> callback.accept(ok));
        });
    }

    public record HotReloadResult(String status, Map<String,String> processes) {}

    /** Worker-thread state. A timeout reports each unanswered process independently. */
    static final class ReloadBatch {
        private final Map<String,String> outcomes = new LinkedHashMap<>();

        ReloadBatch(List<String> targets) {
            for (String target : targets) outcomes.put(target, "PENDING");
        }

        boolean reply(String target, String status) {
            if (!"PENDING".equals(outcomes.get(target))) return false;
            outcomes.put(target, status);
            return !outcomes.containsValue("PENDING");
        }

        HotReloadResult result() {
            Map<String,String> snapshot = new LinkedHashMap<>(outcomes);
            snapshot.replaceAll((key, value) -> "PENDING".equals(value) ? "TIMED_OUT" : value);
            return new HotReloadResult(summarizeHotReload(new HashSet<>(snapshot.values())),
                    Collections.unmodifiableMap(snapshot));
        }
    }

    /** Triggers LSPosed API 102 controlled hot reload on running hosts. */
    public static void hotReloadTargets(Context owner, boolean onlyStale, Consumer<HotReloadResult> callback) {
        Context app = owner.getApplicationContext();
        worker.execute(() -> {
            Consumer<HotReloadResult> deliver = report -> {
                if (report.processes().isEmpty()) ProbeLog.info("HOT_RELOAD_PREFLIGHT result=" + report.status());
                publish();
                postReloadResult(callback, report);
            };
            try {
                listen();
                startHotReload(app, framework, onlyStale, deliver);
            } catch (RuntimeException | LinkageError error) {
                ProbeLog.failure("HOT_RELOAD_QUERY_FAILED", error);
                deliver.accept(new HotReloadResult("QUERY_FAILED", Collections.emptyMap()));
            }
        });
    }

    // Worker only. A failed query must never dispatch a partial or cached set of targets.
    static void startHotReload(Context app, XposedService service, boolean onlyStale, Consumer<HotReloadResult> deliver) {
        targetQuery = readRunningTargets(service);
        if (targetQuery != TargetQueryState.READY) {
            deliver.accept(new HotReloadResult(targetQuery.name(), Collections.emptyMap()));
            return;
        }
        Map<String, HookedTarget> candidates = new LinkedHashMap<>();
        runningTargets.forEach((process, target) -> {
            if (!onlyStale || process.runtime().isStale()) {
                candidates.put(process.name() + " (PID " + process.pid() + ")", target);
            }
        });
        if (candidates.isEmpty()) {
            deliver.accept(new HotReloadResult("NO_TARGETS", Collections.emptyMap()));
            return;
        }

        // The SDK requires an API guard at the reload call site as well as the enumeration.
        try {
            dispatchReload(app, service, candidates, deliver);
        } catch (RuntimeException | LinkageError error) {
            clearTargets(TargetRuntime.UNSUPPORTED);
            targetQuery = TargetQueryState.QUERY_FAILED;
            deliver.accept(new HotReloadResult(targetQuery.name(), Collections.emptyMap()));
        }
    }

    private static void dispatchReload(Context app, XposedService service, Map<String, HookedTarget> candidates,
                                       Consumer<HotReloadResult> deliver) {
        if (service.getApiVersion() < XposedService.API_102) {
            clearTargets(TargetRuntime.UNSUPPORTED);
            targetQuery = TargetQueryState.UNSUPPORTED;
            deliver.accept(new HotReloadResult(targetQuery.name(), Collections.emptyMap()));
            return;
        }
        ProbeLog.info("HOT_RELOAD_REQUESTED");
        ReloadBatch batch = new ReloadBatch(new ArrayList<>(candidates.keySet()));
        AtomicBoolean finished = new AtomicBoolean();
        Runnable finish = () -> {
            if (!finished.compareAndSet(false, true)) return;
            HotReloadResult report = batch.result();
            ProbeLog.info("HOT_RELOAD_RESULT result=" + report.status());
            deliver.accept(report);
            refresh(app, true);
        };
        var timeout = worker.schedule(finish, HOT_RELOAD_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        java.util.function.BiConsumer<String,String> onResult = (key, status) -> {
            if (!finished.get() && batch.reply(key, status)) {
                timeout.cancel(false);
                finish.run();
            }
        };
        candidates.forEach((key, target) -> {
            try {
                service.hotReloadModule(target, null, (reloaded, res) -> worker.execute(() -> {
                    String status;
                    try {
                        status = res.status().name();
                    } catch (RuntimeException | LinkageError error) {
                        status = "FAILED";
                    }
                    onResult.accept(key, status);
                }));
            } catch (RuntimeException | LinkageError error) {
                onResult.accept(key, "FAILED");
            }
        });
    }

    static String summarizeHotReload(Set<String> outcomes) {
        if (outcomes == null || outcomes.isEmpty()) return "FAILED";
        if (outcomes.contains("TIMED_OUT")) return "TIMED_OUT";
        if (outcomes.contains("UNSUPPORTED")) return "UNSUPPORTED";
        if (outcomes.contains("FAILED")) return "FAILED";
        if (outcomes.contains("IN_PROGRESS")) return "IN_PROGRESS";
        if (outcomes.contains("PROCESS_DIED")) return "PROCESS_DIED";
        return outcomes.size() == 1 && outcomes.contains("SUCCEEDED") ? "SUCCEEDED" : "FAILED";
    }

    private static void postReloadResult(Consumer<HotReloadResult> callback, HotReloadResult result) {
        new Handler(Looper.getMainLooper()).post(() -> callback.accept(result));
    }

    /** Prompts LSPosed only for missing core Clock/Health scopes declared in scope.list. */
    public static void request(Context owner) {
        requestPackages(owner, REQUIRED_PACKAGES);
    }

    /** Prompts LSPosed for the optional ColorOS Calendar scope declared in scope.list. */
    public static void requestCalendar(Context owner) {
        requestPackages(owner, List.of(TargetProfile.CALENDAR.packageName));
    }

    /** Prompts LSPosed for the optional ColorOS WirelessSettings scope for Route 1B Wi-Fi auto-sync. */
    public static void requestWirelessSettings(Context owner) {
        requestPackages(owner, List.of(TargetProfile.WIRELESS_SETTINGS.packageName));
    }

    /** Prompts LSPosed for the optional ColorOS Pantanal UMS scope for Fluid Cloud live-window sync. */
    public static void requestUms(Context owner) {
        requestPackages(owner, List.of(TargetProfile.UMS.packageName));
    }

    /** Prompts LSPosed for the optional ColorOS MyDevices scope for native watch device-space card. */
    public static void requestMyDevices(Context owner) {
        requestPackages(owner, List.of(TargetProfile.MY_DEVICES.packageName));
    }

    public static void requestHealthSync(Context owner) {
        requestPackages(owner, List.of("com.heytap.health"));
    }

    public static void requestTarget(Context owner, TargetProfile target) {
        requestPackages(owner, List.of(target.packageName));
    }

    public static void requestAll(Context owner) {
        List<String> packages = new ArrayList<>(REQUIRED_PACKAGES);
        packages.addAll(OPTIONAL_PACKAGES);
        requestPackages(owner, packages);
    }

    private static void requestPackages(Context owner, List<String> wanted) {
        refresh(owner, true);
        worker.execute(() -> {
            if (!awaiting.isEmpty()) return;
            readFrameworkState();
            if (grants == null) {
                result = "UNAVAILABLE";
                publish();
                return;
            }
            List<String> missing = missingPackages(wanted, grants);
            if (missing.isEmpty()) {
                result = "ALREADY_GRANTED";
                publish();
                return;
            }
            XposedService service = framework;
            long attempt = ++requestId;
            requestFailed = false;
            awaitingRequested = List.copyOf(wanted);
            awaiting.addAll(missing);
            result = "PENDING";
            publish();
            for (String target : missing) {
                try {
                    service.requestScope(Collections.singletonList(target), new XposedService.OnScopeEventListener() {
                        @Override public void onScopeRequestApproved(List<String> packages) {
                            worker.execute(() -> answered(service, attempt, target, true));
                        }
                        @Override public void onScopeRequestFailed(String reason) {
                            worker.execute(() -> answered(service, attempt, target, false));
                        }
                    });
                } catch (RuntimeException error) {
                    ProbeLog.failure("SCOPE_REQUEST_FAILED", error);
                    answered(service, attempt, target, false);
                }
            }
            worker.schedule(() -> {
                if (service == framework && attempt == requestId && !awaiting.isEmpty()) {
                    readFrameworkState();
                    awaiting.clear();
                    result = grants != null && missingPackages(awaitingRequested, grants).isEmpty()
                            ? "GRANTED" : "UNAVAILABLE";
                    publish();
                }
            }, REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        });
    }

    private static void answered(XposedService service, long attempt, String target, boolean approved) {
        if (service != framework || attempt != requestId || !awaiting.remove(target)) return;
        requestFailed |= !approved;
        readFrameworkState();
        if (awaiting.isEmpty()) {
            if (grants != null && missingPackages(awaitingRequested, grants).isEmpty()) result = "GRANTED";
            else result = requestFailed ? "DENIED" : "UNAVAILABLE";
        }
        publish();
    }

    private static void listen() {
        if (listening) return;
        XposedServiceHelper.registerListener(new XposedServiceHelper.OnServiceListener() {
            @Override public void onServiceBind(XposedService service) {
                worker.execute(() -> {
                    changeService(service);
                    readFrameworkState();
                    publish();
                });
            }
            @Override public void onServiceDied(XposedService service) {
                worker.execute(() -> {
                    if (framework == service) {
                        changeService(null);
                        publish();
                    }
                });
            }
        });
        listening = true;
    }

    private static void changeService(XposedService service) {
        if (service == framework) return;
        framework = service;
        frameworkName = "";
        frameworkVersion = "";
        frameworkApiVersion = 0;
        grants = null;
        remotePrefsSupported = false;
        clearTargets(TargetRuntime.UNSUPPORTED);
        targetQuery = service == null ? TargetQueryState.DISCONNECTED : TargetQueryState.QUERY_FAILED;
        if (!awaiting.isEmpty()) result = "UNAVAILABLE";
        awaiting.clear();
        awaitingRequested = List.of();
    }

    private static boolean supportsRemote(XposedService service) {
        try {
            return (service.getFrameworkProperties() & XposedService.PROP_CAP_REMOTE) != 0L;
        } catch (RuntimeException error) {
            return false;
        }
    }

    private static String sanitizeLabel(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        return trimmed.matches("[A-Za-z0-9._ -]{1,36}") ? trimmed : "";
    }

    private static void readFrameworkState() {
        grants = null;
        remotePrefsSupported = false;
        XposedService service = framework;
        targetQuery = readRunningTargets(service);
        if (service == null) return;
        try {
            frameworkName = sanitizeLabel(service.getFrameworkName());
            frameworkVersion = sanitizeLabel(service.getFrameworkVersion());
        } catch (RuntimeException ignored) {
            frameworkName = "";
            frameworkVersion = "";
        }
        try {
            grants = service.getScope();
        } catch (RuntimeException error) {
            ProbeLog.failure("SCOPE_READ_FAILED", error);
        }
        if (supportsRemote(service)) {
            try {
                SharedPreferences prefs = service.getRemotePreferences(WatchLinkPrefs.GROUP);
                SettingsSnapshot next = SettingsSnapshot.read(prefs.getAll());
                remoteSettings = next;
                remotePrefsSupported = true;
            } catch (RuntimeException error) {
                ProbeLog.failure("REMOTE_PREFS_READ_FAILED", error);
            }
        }
    }

    private static void clearTargets(TargetRuntime fallback) {
        runningTargets.clear();
        clockRuntime = fallback;
        healthRuntime = fallback;
        calendarRuntime = fallback;
        wirelessRuntime = fallback;
        umsRuntime = fallback;
        myDevicesRuntime = fallback;
        daemonRuntime = fallback;
    }

    private static TargetQueryState readRunningTargets(XposedService service) {
        clearTargets(TargetRuntime.UNSUPPORTED);
        frameworkApiVersion = 0;
        if (service == null) return TargetQueryState.DISCONNECTED;
        try {
            final int apiVersion = service.getApiVersion();
            frameworkApiVersion = apiVersion;
            if (apiVersion >= XposedService.API_102) {
                List<HookedTarget> targets = service.getRunningTargets();
                if (targets == null) return TargetQueryState.QUERY_FAILED;
                clearTargets(TargetRuntime.ABSENT);
                for (HookedTarget target : targets) {
                    if (target == null || !TargetProfile.hostsModule(target.getProcessName())) continue;
                    String proc = target.getProcessName();
                    String state = target.getState() == null ? null : target.getState().name();
                    TargetRuntime runtime = classifyState(state, target.getLoadedVersionCode());
                    runningTargets.put(new RunningProcess(proc, target.getPid(), runtime), target);
                    if (TargetProfile.CLOCK.isReminderProcess(proc)) {
                        clockRuntime = runtime;
                    } else if (TargetProfile.HEALTH.isReminderProcess(proc)) {
                        healthRuntime = runtime;
                    } else if (TargetProfile.HEALTH.isHealthDaemonProcess(proc)) {
                        daemonRuntime = runtime;
                    } else if (TargetProfile.CALENDAR.isReminderProcess(proc)) {
                        calendarRuntime = runtime;
                    } else if (TargetProfile.WIRELESS_SETTINGS.isReminderProcess(proc)) {
                        wirelessRuntime = runtime;
                    } else if (TargetProfile.UMS.isReminderProcess(proc)) {
                        umsRuntime = runtime;
                    } else if (TargetProfile.MY_DEVICES.isReminderProcess(proc)) {
                        myDevicesRuntime = runtime;
                    }
                }
                return TargetQueryState.READY;
            }
            return TargetQueryState.UNSUPPORTED;
        } catch (RuntimeException | LinkageError error) {
            clearTargets(TargetRuntime.UNSUPPORTED);
            return TargetQueryState.QUERY_FAILED;
        }
    }

    private static final class Probe {
        final long deadline;
        Boolean clock, health, calendar, wireless, ums, myDevices;
        Probe(long deadline) { this.deadline = deadline; }
    }

    private static void probeHosts(Context app, long now) {
        if (Build.VERSION.SDK_INT < 34) {
            publish();
            return;
        }
        Probe current = new Probe(now + PROBE_TIMEOUT_MS);
        probe = current;
        publish();
        for (TargetProfile target : TARGETS) {
            try {
                ScopeWitness.query(app, target, ready -> worker.execute(() -> {
                    if (probe != current || SystemClock.elapsedRealtime() >= current.deadline) return;
                    if (target == TargetProfile.CLOCK) current.clock = ready;
                    else if (target == TargetProfile.HEALTH) current.health = ready;
                    else if (target == TargetProfile.CALENDAR) current.calendar = ready;
                    else if (target == TargetProfile.WIRELESS_SETTINGS) current.wireless = ready;
                    else if (target == TargetProfile.UMS) current.ums = ready;
                    else if (target == TargetProfile.MY_DEVICES) current.myDevices = ready;
                    if (current.clock != null && current.health != null
                            && current.calendar != null && current.wireless != null
                            && current.ums != null && current.myDevices != null) {
                        finish(current);
                    }
                }));
            } catch (RuntimeException unavailable) {
                ProbeLog.failure("SCOPE_HOST_READ_FAILED", unavailable);
            }
        }
        worker.schedule(() -> finish(current), Math.max(0, current.deadline - SystemClock.elapsedRealtime()),
                TimeUnit.MILLISECONDS);
    }

    private static void finish(Probe current) {
        if (probe != current) return;
        clockActive = Boolean.TRUE.equals(current.clock);
        healthActive = Boolean.TRUE.equals(current.health);
        calendarActive = Boolean.TRUE.equals(current.calendar);
        wirelessActive = Boolean.TRUE.equals(current.wireless);
        umsActive = Boolean.TRUE.equals(current.ums);
        myDevicesActive = Boolean.TRUE.equals(current.myDevices);
        probe = null;
        publish();
    }

    private static void publish() {
        snapshot = new View(
                grants != null,
                frameworkName,
                frameworkVersion,
                frameworkApiVersion,
                grants != null && grants.contains(TargetProfile.CLOCK.packageName),
                grants != null && grants.contains(TargetProfile.HEALTH.packageName),
                grants != null && grants.contains(TargetProfile.CALENDAR.packageName),
                grants != null && grants.contains(TargetProfile.WIRELESS_SETTINGS.packageName),
                grants != null && grants.contains(TargetProfile.UMS.packageName),
                clockActive, healthActive, calendarActive, wirelessActive, umsActive,
                clockRuntime, healthRuntime, calendarRuntime, wirelessRuntime, umsRuntime, daemonRuntime,
                probe != null,
                !awaiting.isEmpty(), result,
                remotePrefsSupported,
                grants != null && grants.contains(TargetProfile.MY_DEVICES.packageName),
                myDevicesActive, myDevicesRuntime, remoteSettings,
                grants != null && grants.contains(io.github.watchlink.healthsync.HealthSyncConfig.OHEALTH), Collections.unmodifiableList(new ArrayList<>(runningTargets.keySet())), targetQuery);
    }

    private ModuleScope() {}
}

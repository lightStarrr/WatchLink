package io.github.watchlink.xposed;

import android.app.ActivityManager;
import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.KeyEvent;
import androidx.annotation.RequiresApi;
import io.github.watchlink.BuildConfig;
import io.github.watchlink.alarm.probe.ProbeLog;
import io.github.watchlink.alarm.probe.TargetProfile;
import io.github.watchlink.notify.NotificationDndPolicy;
import io.github.watchlink.notify.SleepDndCoordinator;
import io.github.watchlink.notify.SleepVideoStopPolicy;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Huawei Health :PhoneService bridge linking real-time watch sleep/wake detection
 * (BtProxySleepStatusManager.dealDeviceSleepAction: action 16 = fall asleep, 4 = wake up)
 * to independent Android Do Not Disturb toggles and fall-asleep media playback pause,
 * plus 5.2.1 TLV 13 02 00 00 silent-push enforcement across DND, Focus/ZenSpace, Game foreground,
 * silent phone notifications.
 */
@RequiresApi(34)
final class HealthSleepDndBridge {
    static final String DAEMON_DND_ACTION = BuildConfig.APPLICATION_ID + ".notify.DAEMON_DND_V1";
    static final String EXTRA_FILTER = "filter";
    static final String EXTRA_WATCHLINK_SILENT_PUSH = "watchlink_silent_push";
    static final String EXTRA_WATCHLINK_SILENT_REASON = "watchlink_silent_reason";
    static final String EXTRA_WATCHLINK_FORCE_SILENT_STAGED = "watchlink_force_silent_staged";
    static final String EXTRA_WATCHLINK_FORCE_SILENT_BURST = "watchlink_force_silent_burst";
    private static final String EXTRA_REMINDER_STATUS = "data_extra_reminder_status";
    private static final int TLV_TAG_REMINDER = 0x13;
    private static final String TLV_SILENT_REMINDER_HEX = "13020000";
    private static final long SILENT_LOG_INTERVAL_MS = 10_000L;
    private static final long AUDIO_FOCUS_RELEASE_DELAY_MS = 1_500L;
    private static final long VIDEO_STOP_COOLDOWN_MS = 60_000L;
    private static final String HEALTH_NOTIFICATION_LISTENER =
            "com.huawei.bone.ui.setting.NotificationPushListener";

    private static final String PREFS_NAME = BuildConfig.APPLICATION_ID + ".sleep_dnd_state_v1";
    private static final String KEY_LAST_FALL_ASLEEP_AT = "last_fall_asleep_at";
    private static final String KEY_LAST_WAKE_UP_AT = "last_wake_up_at";
    private static final String KEY_SAVED_SCREEN_TIMEOUT = "pending_restore_screen_timeout";
    private static final long SCREEN_TIMEOUT_RETRY_MS = 60_000L;
    private static final long SCREEN_TIMEOUT_RESTORE_FALLBACK_MS = 15_000L;
    static final String SLEEP_CALLBACK_CLASS =
            "com.huawei.hwdevice.phoneprocess.mgr.btproxy.callback.BtProxySleepCallback";

    record StatusSnapshot(
            String watchSupport,
            boolean hookReady,
            boolean dndPolicyAccess,
            String lastEvent,
            long lastAt,
            long lastFallAsleepAt,
            long lastWakeUpAt,
            boolean writeSettingsAccess) {
        StatusSnapshot(String watchSupport, boolean hookReady, boolean dndPolicyAccess,
                       String lastEvent, long lastAt, long lastFallAsleepAt, long lastWakeUpAt) {
            this(watchSupport, hookReady, dndPolicyAccess, lastEvent, lastAt,
                    lastFallAsleepAt, lastWakeUpAt, false);
        }
    }

    private final Context app;
    private final HostSettings settings;
    private final ScheduledExecutorService worker;
    private final HealthCooperativeReadiness readiness;
    private final SharedPreferences statePrefs;
    private final PhoneModeObserver modeObserver;
    private final AudioFocusRelease audioFocus = new AudioFocusRelease();

    private volatile boolean installed;
    private volatile boolean hookReady;
    private volatile boolean silentPushHookReady;
    private volatile long lastSilentLogElapsedMs;
    private volatile long lastMediaPauseElapsedMs;
    private volatile long lastVideoStopElapsedMs;
    private volatile String lastEvent = "NONE";
    private volatile long lastAt;
    private long dndGeneration; // Accessed by the single Health worker.
    private volatile long lastFallAsleepAt;
    private volatile long lastWakeUpAt;
    private BroadcastReceiver screenOffRestoreReceiver;
    private ScheduledFuture<?> pendingScreenOff;
    private ScheduledFuture<?> screenOffRestoreTask;

    HealthSleepDndBridge(Context app, HostSettings settings, ScheduledExecutorService worker,
                         HealthCooperativeReadiness readiness) {
        this.app = app;
        this.settings = settings;
        this.worker = worker;
        this.readiness = readiness;
        this.statePrefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        this.modeObserver = new PhoneModeObserver(app, worker);
        this.lastFallAsleepAt = Math.max(0L, statePrefs.getLong(KEY_LAST_FALL_ASLEEP_AT, 0L));
        this.lastWakeUpAt = Math.max(0L, statePrefs.getLong(KEY_LAST_WAKE_UP_AT, 0L));
    }

    void install(AlarmObserverInstaller installer, HealthSymbolResolver.Symbols symbols, HostStartupCapture early) {
        modeObserver.start();
        settings.onSleepStopVideoChanged(enabled -> {
            if (!Boolean.TRUE.equals(enabled) && installed) worker.execute(this::cancelScreenOff);
        });
        hookReady = installSleepActionHook(installer, symbols, early);
        silentPushHookReady = installSilentReminderHook(installer, symbols);
        installed = true;
        restorePendingScreenTimeoutIfAny();
        if (startup != null) startup.attach((key, event) -> {
            if (event != null) worker.execute(() -> {
                if (installed && io.github.watchlink.validation.PhoneRingWire.fresh(event.at(), event.elapsed(),
                        System.currentTimeMillis(), SystemClock.elapsedRealtime())) handleSleepActionLocked((Integer) event.args()[0]);
            });
        });
        else if (early != null) early.close();
        ProbeLog.info((hookReady ? "HEALTH_SLEEP_DND_READY" : "HEALTH_SLEEP_DND_DEGRADED")
                + " source=HEALTH");
        ProbeLog.info((silentPushHookReady ? "HEALTH_NOTIFY_SILENT_READY" : "HEALTH_NOTIFY_SILENT_DEGRADED")
                + " source=HEALTH");
    }

    boolean holdLiveForQuiet() {
        return (settings.isNotifyMuteDndEnabled() && modeObserver.isDndActive())
                || (settings.isNotifySilentFocusEnabled() && modeObserver.isFocusActive());
    }

    synchronized void cancelScreenOff() {
        if (pendingScreenOff != null) pendingScreenOff.cancel(false);
        pendingScreenOff = null;
        restorePendingScreenTimeoutIfAny();
    }

    boolean isSilentPushReady() { return installed && silentPushHookReady; }

    void close() {
        installed = false;
        audioFocus.close();
        settings.onSleepStopVideoChanged(null);
        cancelScreenOff();
        modeObserver.close();
    }

    StatusSnapshot statusSnapshot() {
        String support = readiness == null ? "UNKNOWN" : readiness.readSleepWatchSupport();
        return new StatusSnapshot(support, hookReady, hasDirectPolicyAccess(), lastEvent, lastAt,
                lastFallAsleepAt, lastWakeUpAt, hasWriteSettingsAccess());
    }

    private HostStartupCapture startup;

    private boolean installSleepActionHook(AlarmObserverInstaller installer, HealthSymbolResolver.Symbols symbols, HostStartupCapture early) {
        String className = symbols != null ? symbols.sleepStatusMgrClass() : "";
        if (installer == null || className == null || className.isEmpty()) return false;
        try {
            Class<?> sleepMgr = installer.target(className);
            Class<?> cb = installer.target(SLEEP_CALLBACK_CLASS);
            Method dealAction = sleepAction(sleepMgr, cb);
            if (dealAction == null) return false;
            if (early != null && early.matches(dealAction, null)) { startup = early; return true; }
            installer.observeAround("health.sleep.action", dealAction, chain -> {
                Object rawAction = chain.getArg(1);
                if (installed && rawAction instanceof Integer action
                        && (action == SleepDndCoordinator.ACTION_FALL_ASLEEP
                        || action == SleepDndCoordinator.ACTION_WAKE_UP)) {
                    int code = action;
                    try {
                        worker.execute(() -> handleSleepActionLocked(code));
                    } catch (RuntimeException ignored) {}
                }
                return null;
            }, (chain, token, result) -> {});
            return true;
        } catch (Throwable unavailable) {
            return false;
        }
    }

    /**
     * Hooks NotifySendData.packagingReminderHex (Locp.j(int, Bundle)) — with unique-signature
     * fallback to packagingReminderHexOld (Locp.c(int, Bundle, int)) — so WatchLink's silent
     * watch notification flag emits TLV 13 02 00 00 directly without being dropped by Huawei's
     * bit-94 gate or overwritten to 0x000F inside packagingReminderHexOld.
     */
    private boolean installSilentReminderHook(AlarmObserverInstaller installer, HealthSymbolResolver.Symbols symbols) {
        String className = symbols != null ? symbols.notifySendDataClass() : "";
        if (installer == null || className == null || className.isEmpty()) return false;
        try {
            Class<?> notifySendCls = installer.target(className);
            Method primary = null;
            String methodName = symbols.notifyReminderMethod();
            if (methodName != null && !methodName.isEmpty()) {
                try {
                    Method m = notifySendCls.getDeclaredMethod(methodName, int.class, Bundle.class);
                    if (!Modifier.isStatic(m.getModifiers()) && m.getReturnType() == String.class) {
                        primary = m;
                    }
                } catch (NoSuchMethodException ignored) {}
            }
            if (primary != null) {
                installer.intercept("health.notify.reminder", primary, chain -> {
                    try {
                        String forced = maybeForceSilentReminderTlv(chain.getArg(0), chain.getArg(1));
                        if (forced != null) return forced;
                    } catch (RuntimeException | LinkageError err) {
                        ProbeLog.failure("HEALTH_NOTIFY_SILENT_DEGRADED", err);
                    }
                    return chain.proceed();
                });
                return true;
            }
            Method fallback = uniqueOldReminderMethod(notifySendCls);
            if (fallback != null) {
                installer.intercept("health.notify.reminder.old", fallback, chain -> {
                    try {
                        String forced = maybeForceSilentReminderTlv(chain.getArg(0), chain.getArg(1));
                        if (forced != null) return forced;
                    } catch (RuntimeException | LinkageError err) {
                        ProbeLog.failure("HEALTH_NOTIFY_SILENT_DEGRADED", err);
                    }
                    return chain.proceed();
                });
                return true;
            }
            return false;
        } catch (Throwable unavailable) {
            return false;
        }
    }

    static boolean isNativeCall(Bundle extras) {
        return NotificationDndPolicy.isCall(extras.getString("data_category"),
                extras.getBoolean("data_extra_send_call_wechat", false),
                extras.getBoolean("data_extra_send_call_no_wechat", false));
    }

    private String maybeForceSilentReminderTlv(Object rawTag, Object rawBundle) {
        if (!installed || !(rawTag instanceof Integer tag) || tag != TLV_TAG_REMINDER
                || !(rawBundle instanceof Bundle bundle) || isNativeCall(bundle)) {
            return null;
        }
        if (bundle.getBoolean(HealthWechatTakeover.PROXY, false)
                && bundle.getBoolean(HealthWechatTakeover.QUIET, false)) {
            return TLV_SILENT_REMINDER_HEX;
        }
        if (bundle.getBoolean(EXTRA_WATCHLINK_FORCE_SILENT_STAGED, false)) {
            long now = SystemClock.elapsedRealtime();
            if (now - lastSilentLogElapsedMs >= SILENT_LOG_INTERVAL_MS) {
                lastSilentLogElapsedMs = now;
                ProbeLog.info("HEALTH_NOTIFY_SILENT_PUSH source=HEALTH silent_reason="
                        + NotificationDndPolicy.REASON_DISCONNECT_STAGED);
            }
            return TLV_SILENT_REMINDER_HEX;
        }
        if (bundle.getBoolean(EXTRA_WATCHLINK_FORCE_SILENT_BURST, false)) {
            long now = SystemClock.elapsedRealtime();
            if (now - lastSilentLogElapsedMs >= SILENT_LOG_INTERVAL_MS) {
                lastSilentLogElapsedMs = now;
                ProbeLog.info("HEALTH_NOTIFY_SILENT_PUSH source=HEALTH silent_reason="
                        + NotificationDndPolicy.REASON_BURST_THROTTLE);
            }
            return TLV_SILENT_REMINDER_HEX;
        }
        String reason = evaluateModeSilentReason(bundle);
        if (reason == null) return null;

        long now = SystemClock.elapsedRealtime();
        if (now - lastSilentLogElapsedMs >= SILENT_LOG_INTERVAL_MS) {
            lastSilentLogElapsedMs = now;
            ProbeLog.info("HEALTH_NOTIFY_SILENT_PUSH source=HEALTH silent_reason=" + reason);
        }
        return TLV_SILENT_REMINDER_HEX;
    }

    /** Returns true when enabled 4-way silent-push rules would silence this notification bundle. */
    boolean wouldBeSilentByMode(Bundle bundle) {
        return installed && bundle != null && !isNativeCall(bundle) && (evaluateModeSilentReason(bundle) != null
                || (bundle.getBoolean(HealthWechatTakeover.PROXY, false)
                    && bundle.getBoolean(HealthWechatTakeover.QUIET, false)));
    }

    private String evaluateModeSilentReason(Bundle bundle) {
        boolean silentOnDnd = settings.isNotifyMuteDndEnabled();
        boolean silentOnFocus = settings.isNotifySilentFocusEnabled();
        boolean silentOnGame = settings.isNotifySilentGameEnabled();
        boolean silentOnPhoneSilent = settings.isNotifySilentPushEnabled();
        if (!silentOnDnd && !silentOnFocus && !silentOnGame && !silentOnPhoneSilent) {
            return null;
        }

        String pkg = bundle.getString("packagename");
        if (pkg == null || pkg.isEmpty()) pkg = bundle.getString("data_package_name");
        String category = bundle.getString("data_category");
        String daemonReason = bundle.getString(EXTRA_WATCHLINK_SILENT_REASON);
        boolean daemonTagged = bundle.getBoolean(EXTRA_WATCHLINK_SILENT_PUSH, false);

        boolean dndActive = modeObserver.isDndActive() || NotificationDndPolicy.REASON_DND.equals(daemonReason);
        boolean focusActive = modeObserver.isFocusActive() || NotificationDndPolicy.REASON_FOCUS.equals(daemonReason);
        boolean gameActive = modeObserver.isGameForeground() || NotificationDndPolicy.REASON_GAME.equals(daemonReason);
        boolean markedSilent = NotificationDndPolicy.REASON_PHONE_SILENT.equals(daemonReason)
                || (daemonTagged && daemonReason == null)
                || bundle.getInt(EXTRA_REMINDER_STATUS, 15) == 0;

        return NotificationDndPolicy.evaluateSilentReason(
                silentOnDnd, silentOnFocus, silentOnGame, silentOnPhoneSilent,
                dndActive, focusActive, gameActive, markedSilent,
                pkg, category);
    }

    private static Method uniqueOldReminderMethod(Class<?> cls) {
        Method found = null;
        for (Method m : cls.getDeclaredMethods()) {
            int mod = m.getModifiers();
            if (Modifier.isStatic(mod) || m.isSynthetic()) continue;
            if (m.getReturnType() != String.class || m.getParameterCount() != 3) continue;
            Class<?>[] p = m.getParameterTypes();
            if (p[0] == int.class && p[1] == Bundle.class && p[2] == int.class) {
                if (found != null) return null;
                found = m;
            }
        }
        return found;
    }

    private void handleSleepActionLocked(int action) {
        if (!installed) return;
        long nowWall = System.currentTimeMillis();
        if (action == SleepDndCoordinator.ACTION_WAKE_UP) cancelScreenOff();
        String actionName = action == SleepDndCoordinator.ACTION_FALL_ASLEEP ? "FALL_ASLEEP" : "WAKE_UP";
        recordSleepTimestamp(action, nowWall);
        ProbeLog.info("HEALTH_SLEEP_ACTION source=HEALTH sleep_action=" + actionName);

        boolean sleepEnableDnd = settings.isSleepAutoDndEnabled();
        boolean wakeExitDnd = settings.isWakeExitDndEnabled();
        long generation = ++dndGeneration;
        boolean previousRequestPending = "DND_REQUESTED".equals(lastEvent);
        if (previousRequestPending) lastEvent = "DND_UNCONFIRMED";
        // A previous request may still change the filter after this event.
        Boolean phoneDndActive = previousRequestPending ? null : modeObserver.refreshDnd();
        SleepDndCoordinator.Decision decision = SleepDndCoordinator.onSleepAction(
                sleepEnableDnd, wakeExitDnd, action, phoneDndActive);
        boolean dndUpdatedLastEvent = false;
        switch (decision) {
            case ENABLE_DND, DISABLE_DND -> {
                boolean enable = decision == SleepDndCoordinator.Decision.ENABLE_DND;
                int filter = enable ? NotificationManager.INTERRUPTION_FILTER_PRIORITY : NotificationManager.INTERRUPTION_FILTER_ALL;
                lastAt = nowWall;
                String result = applyDndFilter(filter);
                if ("REQUESTED".equals(result)) {
                    checkDndResult(generation, enable, 0);
                } else {
                    lastEvent = result;
                    ProbeLog.info("HEALTH_SLEEP_DND_APPLIED source=HEALTH dnd_result=" + result);
                }
                dndUpdatedLastEvent = true;
            }
            case SKIP_ALREADY_DND -> {
                lastEvent = "FALL_ASLEEP_SKIP_ALREADY_DND";
                lastAt = nowWall;
                dndUpdatedLastEvent = true;
                ProbeLog.info("HEALTH_SLEEP_DND_APPLIED source=HEALTH dnd_result=SKIP_ALREADY_DND");
            }
            case SKIP_ALREADY_OFF -> {
                lastEvent = "WAKE_UP_SKIP_ALREADY_OFF";
                lastAt = nowWall;
                dndUpdatedLastEvent = true;
                ProbeLog.info("HEALTH_SLEEP_DND_APPLIED source=HEALTH dnd_result=SKIP_ALREADY_OFF");
            }
            case DISABLED, IGNORE_ACTION -> {}
        }

        boolean mediaUpdated = handleSleepPauseMediaLocked(action, nowWall, !dndUpdatedLastEvent);
        handleSleepStopVideoLocked(action, nowWall, !dndUpdatedLastEvent && !mediaUpdated);
    }

    private boolean handleSleepPauseMediaLocked(int action, long nowWall, boolean updateLastEvent) {
        AudioManager am = null;
        boolean musicActive = false;
        boolean inCall = false;
        try {
            am = app.getSystemService(AudioManager.class);
            if (am != null) {
                int mode = am.getMode();
                inCall = mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION;
                musicActive = am.isMusicActive();
            }
        } catch (RuntimeException ignored) {}

        long nowElapsed = SystemClock.elapsedRealtime();
        SleepDndCoordinator.MediaPauseDecision mediaDecision = SleepDndCoordinator.onSleepMediaAction(
                settings.isSleepPauseMediaEnabled(), action, musicActive, inCall, nowElapsed, lastMediaPauseElapsedMs);
        switch (mediaDecision) {
            case PAUSE_MEDIA -> {
                boolean paused = pauseMediaPlayback(am);
                if (paused) {
                    lastMediaPauseElapsedMs = nowElapsed;
                    if (updateLastEvent) {
                        lastEvent = "FALL_ASLEEP_MEDIA_PAUSED";
                        lastAt = nowWall;
                    }
                    ProbeLog.info("HEALTH_SLEEP_MEDIA_PAUSED source=HEALTH media_result=PAUSED");
                    return true;
                } else {
                    ProbeLog.info("HEALTH_SLEEP_MEDIA_PAUSED source=HEALTH media_result=FAILED");
                }
            }
            case SKIP_IN_CALL -> ProbeLog.info("HEALTH_SLEEP_MEDIA_PAUSED source=HEALTH media_result=SKIP_IN_CALL");
            case SKIP_NOT_PLAYING -> ProbeLog.info("HEALTH_SLEEP_MEDIA_PAUSED source=HEALTH media_result=SKIP_NOT_PLAYING");
            case SKIP_COOLDOWN -> ProbeLog.info("HEALTH_SLEEP_MEDIA_PAUSED source=HEALTH media_result=SKIP_COOLDOWN");
            case DISABLED, IGNORE_ACTION -> {}
        }
        return false;
    }

    private void handleSleepStopVideoLocked(int action, long nowWall, boolean updateLastEvent) {
        if (!settings.isSleepStopVideoEnabled() || action != SleepDndCoordinator.ACTION_FALL_ASLEEP) return;
        long nowElapsed = SystemClock.elapsedRealtime();
        if (lastVideoStopElapsedMs > 0L && nowElapsed >= lastVideoStopElapsedMs
                && (nowElapsed - lastVideoStopElapsedMs) < VIDEO_STOP_COOLDOWN_MS) {
            ProbeLog.info("HEALTH_SLEEP_VIDEO_STOPPED source=HEALTH video_result=SKIP_COOLDOWN");
            return;
        }
        if (!mediaActionsAllowed()) {
            ProbeLog.info("HEALTH_SLEEP_VIDEO_STOPPED source=HEALTH video_result=SKIP_IN_CALL");
            return;
        }

        Set<String> targets = SleepVideoStopPolicy.combinedTargetPackages(settings.sleepStopVideoCustomPkgs());
        List<MediaController> playingTargets = new ArrayList<>();
        try {
            MediaSessionManager msm = app.getSystemService(MediaSessionManager.class);
            if (msm != null) {
                ComponentName listener = new ComponentName(app.getPackageName(), HEALTH_NOTIFICATION_LISTENER);
                for (MediaController controller : msm.getActiveSessions(listener)) {
                    if (controller == null || !targets.contains(controller.getPackageName())) continue;
                    PlaybackState ps = controller.getPlaybackState();
                    if (ps != null && (ps.getState() == PlaybackState.STATE_PLAYING
                            || ps.getState() == PlaybackState.STATE_BUFFERING)) playingTargets.add(controller);
                }
            }
        } catch (RuntimeException unavailable) { /* Foreground evidence can still permit exiting. */ }

        boolean targetInForeground = modeObserver.isScreenUnlocked() && visibleTarget(targets);
        SleepVideoStopPolicy.Decision decision = SleepVideoStopPolicy.evaluate(true, action, false,
                !playingTargets.isEmpty(), targetInForeground);
        if (decision == SleepVideoStopPolicy.Decision.SKIP_NO_TARGET || !mediaActionsAllowed()) return;
        boolean stopped = false;
        for (MediaController controller : playingTargets) {
            try {
                controller.getTransportControls().pause();
                controller.getTransportControls().stop();
                stopped = true;
            } catch (RuntimeException unavailable) { /* The session may have ended. */ }
        }
        boolean returnedHome = targetInForeground && visibleTarget(targets) && returnToHomeScreen();
        if (returnedHome) {
            if (pendingScreenOff != null) pendingScreenOff.cancel(false);
            pendingScreenOff = worker.schedule(this::triggerScreenOffViaTimeout, 400L, TimeUnit.MILLISECONDS);
        }
        if (returnedHome || stopped) {
            lastVideoStopElapsedMs = nowElapsed;
            if (updateLastEvent) {
                lastEvent = "FALL_ASLEEP_VIDEO_STOPPED";
                lastAt = nowWall;
            }
            ProbeLog.info("HEALTH_SLEEP_VIDEO_STOPPED source=HEALTH video_result=" + decision.name());
        }
    }

    private boolean mediaActionsAllowed() {
        try {
            AudioManager am = app.getSystemService(AudioManager.class);
            return am != null && am.getMode() == AudioManager.MODE_NORMAL;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    /** Android can restrict the tasks visible to Health. Missing foreground evidence skips HOME. */
    @SuppressWarnings("deprecation")
    private boolean visibleTarget(Set<String> targets) {
        try {
            ActivityManager am = app.getSystemService(ActivityManager.class);
            if (am == null) return false;
            // Reject split screen and PiP when more than one task is visible.
            List<ActivityManager.RunningTaskInfo> tasks = am.getRunningTasks(2);
            if (tasks.isEmpty() || (tasks.size() > 1 && tasks.get(1).isVisible())) return false;
            ActivityManager.RunningTaskInfo top = tasks.get(0);
            return top.isVisible() && top.topActivity != null && targets.contains(top.topActivity.getPackageName());
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private boolean returnToHomeScreen() {
        try {
            Intent home = new Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_HOME)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            app.startActivity(home);
            return true;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private boolean hasWriteSettingsAccess() {
        try {
            return Settings.System.canWrite(app);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /**
     * Turns off the screen cleanly via Android's public SCREEN_OFF_TIMEOUT setting when Health
     * holds WRITE_SETTINGS, then immediately restores the user's original timeout upon SCREEN_OFF
     * (or after a bounded safety timer).
     */
    private synchronized void triggerScreenOffViaTimeout() {
        pendingScreenOff = null;
        if (!installed || !settings.isSleepStopVideoEnabled() || !mediaActionsAllowed()
                || !modeObserver.isScreenUnlocked() || !hasWriteSettingsAccess()) return;
        try {
            unregisterScreenOffRestoreLocked();
            BroadcastReceiver r = new BroadcastReceiver() {
                @Override public void onReceive(Context context, Intent intent) {
                    if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                        try { worker.execute(HealthSleepDndBridge.this::restorePendingScreenTimeoutIfAny); }
                        catch (RuntimeException ignored) { restorePendingScreenTimeoutIfAny(); }
                    }
                }
            };
            app.registerReceiver(r, new IntentFilter(Intent.ACTION_SCREEN_OFF), Context.RECEIVER_NOT_EXPORTED);
            screenOffRestoreReceiver = r;
            screenOffRestoreTask = worker.schedule(
                    this::restorePendingScreenTimeoutIfAny,
                    SCREEN_TIMEOUT_RESTORE_FALLBACK_MS,
                    TimeUnit.MILLISECONDS);
            if (!ScreenTimeoutOverride.begin(timeoutSettings)) restorePendingScreenTimeoutIfAny();
        } catch (Exception unavailable) {
            restorePendingScreenTimeoutIfAny();
        }
    }

    private final ScreenTimeoutOverride.Settings timeoutSettings = new ScreenTimeoutOverride.Settings() {
        @Override public Integer pending() {
            return statePrefs.contains(KEY_SAVED_SCREEN_TIMEOUT) ? statePrefs.getInt(KEY_SAVED_SCREEN_TIMEOUT, 0) : null;
        }

        @Override public boolean save(int original) {
            return statePrefs.edit().putInt(KEY_SAVED_SCREEN_TIMEOUT, original).commit();
        }

        @Override public boolean clear() {
            return statePrefs.edit().remove(KEY_SAVED_SCREEN_TIMEOUT).commit();
        }

        @Override public int read() throws Settings.SettingNotFoundException {
            return Settings.System.getInt(app.getContentResolver(), Settings.System.SCREEN_OFF_TIMEOUT);
        }

        @Override public boolean write(int timeout) {
            return hasWriteSettingsAccess()
                    && Settings.System.putInt(app.getContentResolver(), Settings.System.SCREEN_OFF_TIMEOUT, timeout);
        }
    };

    private synchronized void restorePendingScreenTimeoutIfAny() {
        unregisterScreenOffRestoreLocked();
        try {
            if (ScreenTimeoutOverride.restore(timeoutSettings)) return;
        } catch (Exception unavailable) {
            ProbeLog.failure("HEALTH_SLEEP_TIMEOUT_RESTORE_PENDING", unavailable);
        }
        if (installed) {
            try {
                screenOffRestoreTask = worker.schedule(this::restorePendingScreenTimeoutIfAny,
                        SCREEN_TIMEOUT_RETRY_MS, TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.RejectedExecutionException stopping) { /* Retried at next install. */ }
        }
    }

    private void unregisterScreenOffRestoreLocked() {
        if (screenOffRestoreTask != null) {
            screenOffRestoreTask.cancel(false);
            screenOffRestoreTask = null;
        }
        if (screenOffRestoreReceiver != null) {
            try { app.unregisterReceiver(screenOffRestoreReceiver); } catch (RuntimeException ignored) {}
            screenOffRestoreReceiver = null;
        }
    }

    private boolean pauseMediaPlayback(AudioManager am) {
        if (am == null) return false;
        boolean dispatched = false;
        try {
            long eventTime = SystemClock.uptimeMillis();
            am.dispatchMediaKeyEvent(new KeyEvent(eventTime, eventTime, KeyEvent.ACTION_DOWN,
                    KeyEvent.KEYCODE_MEDIA_PAUSE, 0));
            am.dispatchMediaKeyEvent(new KeyEvent(eventTime, eventTime, KeyEvent.ACTION_UP,
                    KeyEvent.KEYCODE_MEDIA_PAUSE, 0));
            dispatched = true;
        } catch (RuntimeException ignored) {}

        // Permanent AUDIOFOCUS_GAIN grab (held briefly then abandoned) triggers AUDIOFOCUS_LOSS so
        // short-video / live players (Douyin, Bilibili, Hongguo, etc.) stop without auto-resuming.
        try {
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build();
            AudioFocusRequest req = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attrs)
                    .setOnAudioFocusChangeListener(change -> {})
                    .build();
            int focus = am.requestAudioFocus(req);
            if (focus == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                dispatched = true;
                audioFocus.acquired(() -> {
                    try { am.abandonAudioFocusRequest(req); } catch (RuntimeException ignored) {}
                }, release -> worker.schedule(release, AUDIO_FOCUS_RELEASE_DELAY_MS, TimeUnit.MILLISECONDS));
            }
        } catch (RuntimeException ignored) {}
        return dispatched;
    }

    private void checkDndResult(long generation, boolean enable, int attempt) {
        if (!installed || generation != dndGeneration) return;
        String event = SleepDndCoordinator.requestStatus(enable, modeObserver.refreshDnd(), attempt == 2);
        lastEvent = event;
        if ("DND_REQUESTED".equals(event)) {
            worker.schedule(() -> checkDndResult(generation, enable, attempt + 1),
                    attempt == 0 ? 350L : 2_000L, TimeUnit.MILLISECONDS);
            return;
        }
        String result = "DND_UNCONFIRMED".equals(event) ? "UNCONFIRMED" : enable ? "ENABLE_DND" : "DISABLE_DND";
        ProbeLog.info("HEALTH_SLEEP_DND_APPLIED source=HEALTH dnd_result=" + result);
    }

    private String applyDndFilter(int filter) {
        String failure = "NO_POLICY_ACCESS";
        try {
            NotificationManager nm = app.getSystemService(NotificationManager.class);
            if (nm != null && nm.isNotificationPolicyAccessGranted()) {
                nm.setInterruptionFilter(filter);
                return "REQUESTED";
            }
        } catch (SecurityException denied) {
            // The listener in the daemon can still request a filter.
        } catch (RuntimeException err) {
            failure = "FAILED";
        }
        return requestViaDaemon(filter) ? "REQUESTED" : failure;
    }

    private boolean requestViaDaemon(int filter) {
        try {
            Intent req = new Intent(DAEMON_DND_ACTION)
                    .setPackage(TargetProfile.HEALTH.packageName)
                    .addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY)
                    .putExtra(EXTRA_FILTER, filter);
            app.sendBroadcast(req);
            return true;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private boolean hasDirectPolicyAccess() {
        try {
            NotificationManager nm = app.getSystemService(NotificationManager.class);
            return nm != null && nm.isNotificationPolicyAccessGranted();
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private void recordSleepTimestamp(int action, long nowWall) {
        if (nowWall <= 0L) return;
        if (action == SleepDndCoordinator.ACTION_FALL_ASLEEP) {
            lastFallAsleepAt = nowWall;
            try { statePrefs.edit().putLong(KEY_LAST_FALL_ASLEEP_AT, nowWall).apply(); }
            catch (RuntimeException ignored) {}
        } else if (action == SleepDndCoordinator.ACTION_WAKE_UP) {
            lastWakeUpAt = nowWall;
            try { statePrefs.edit().putLong(KEY_LAST_WAKE_UP_AT, nowWall).apply(); }
            catch (RuntimeException ignored) {}
        }
    }

    private static boolean hasFieldOfType(Class<?> owner, Class<?> fieldType) {
        for (java.lang.reflect.Field f : owner.getDeclaredFields()) {
            if (f.getType() == fieldType && !Modifier.isStatic(f.getModifiers())) return true;
        }
        return false;
    }

    // Both supported builds also declare a private (String,int) helper.
    static Method sleepAction(Class<?> cls, Class<?> callback) {
        if (!hasFieldOfType(cls, callback)) return null;
        Method found = null;
        for (Method m : cls.getDeclaredMethods()) {
            int mod = m.getModifiers();
            if (!Modifier.isPublic(mod) || Modifier.isStatic(mod) || Modifier.isAbstract(mod)
                    || m.isSynthetic()) continue;
            if (m.getReturnType() != void.class || m.getParameterCount() != 2) continue;
            Class<?>[] p = m.getParameterTypes();
            if (p[0] == String.class && p[1] == int.class) {
                if (found != null) return null;
                found = m;
            }
        }
        return found;
    }
}

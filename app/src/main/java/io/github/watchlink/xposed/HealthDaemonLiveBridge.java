package io.github.watchlink.xposed;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import androidx.annotation.RequiresApi;
import io.github.libxposed.api.XposedInterface;
import io.github.watchlink.BuildConfig;
import io.github.watchlink.alarm.probe.ProbeLog;
import io.github.watchlink.alarm.probe.SenderVerifier;
import io.github.watchlink.alarm.probe.TargetProfile;
import io.github.watchlink.live.LiveWindowPayload;
import io.github.watchlink.live.LiveWindowWire;
import io.github.watchlink.live.LiveRefreshWire;
import io.github.watchlink.live.PantanalFluidParser;
import io.github.watchlink.notify.NotificationDndPolicy;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Channel A live-notification observer inside com.huawei.health:DaemonService.
 * Hooks unobfuscated NotificationPushListener to capture Android 16/17 promoted/live notifications,
 * forward them to :PhoneService via authenticated LiveWindowWire, and suppress duplicate ordinary
 * notification vibration on the watch in-place (zero cross-process race).
 */
@RequiresApi(34)
final class HealthDaemonLiveBridge {
    private static final String LISTENER_CLASS = "com.huawei.bone.ui.setting.NotificationPushListener";
    private static final int MAX_TRACKED_KEYS = 32;
    private static final long DND_MUTE_LOG_INTERVAL_MS = 10_000L;

    private final XposedInterface module;
    private final ClassLoader loader;
    private final Context app;
    private final SharedPreferences remotePrefs;
    private final List<XposedInterface.HookHandle> handles = new ArrayList<>();
    private final Set<String> activeKeys = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final Set<String> activeGameKeys = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final Map<String, String> appLabelCache = new ConcurrentHashMap<>();
    private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1, r -> {
        Thread t = new Thread(r, "WatchLink-daemon-live");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean closed = new AtomicBoolean();

    private HostSettings settings;
    private volatile HealthNotificationRemovalBridge.Capture removalCapture;
    private volatile HealthWechatTakeover.Capture wechatCapture;
    private BroadcastReceiver syncReceiver;
    private LiveRefreshEndpoint refreshEndpoint;
    private PhoneModeObserver modeObserver;
    private Method isPromotedMethod;
    private Method shortCriticalMethod;
    private volatile WeakReference<NotificationListenerService> listenerRef;
    private HealthListenerDiscovery listenerDiscovery;
    private HealthLiveHandoff liveHandoff;
    private volatile long lastDndMuteLogElapsedMs;
    private volatile boolean watchSupported = true;
    private volatile boolean active;
    private final ThreadLocal<Boolean> resumingNativeNotification = new ThreadLocal<>();

    HealthDaemonLiveBridge(XposedInterface module, ClassLoader loader, Context app, SharedPreferences remotePrefs) {
        this.module = module;
        this.loader = loader;
        this.app = app;
        this.remotePrefs = remotePrefs;
    }

    // Installation and teardown share this monitor, including partial-install failure cleanup.
    synchronized void install() {
        if (closed.get() || app == null || loader == null) return;
        if (!TargetProfile.HEALTH.packageName.equals(app.getPackageName())
                || !SenderVerifier.trustedReminderTarget(app, TargetProfile.HEALTH)) {
            return;
        }
        try {
            SharedPreferences local = app.getSharedPreferences(
                    BuildConfig.APPLICATION_ID + ".health_daemon_settings_v1", Context.MODE_PRIVATE);
            HostSettings hostSettings = new HostSettings(remotePrefs, local);
            settings = hostSettings;

            resolveOptionalNotificationMethods();
            liveHandoff = new HealthLiveHandoff(app, worker);
            registerSyncReceiver(hostSettings);
            PhoneModeObserver observer = new PhoneModeObserver(app, worker);
            modeObserver = observer;
            observer.start();

            Class<?> listenerCls = Class.forName(LISTENER_CLASS, false, loader);
            Method onPosted = listenerCls.getDeclaredMethod("onNotificationPosted", StatusBarNotification.class);
            Method onRemoved = listenerCls.getDeclaredMethod("onNotificationRemoved", StatusBarNotification.class);
            try {
                Method onConnected = listenerCls.getDeclaredMethod("onListenerConnected");
                handles.add(buildHook(onConnected, "health.daemon.live.connected").intercept(chain -> {
                    Object result = chain.proceed();
                    captureListener(chain.getThisObject());
                    if (active) {
                        try { worker.execute(() -> {
                            observer.refreshAll();
                            LiveRefreshWire.ready(app);
                        }); } catch (RuntimeException ignored) {}
                        HealthWechatTakeover.Capture capture = wechatCapture;
                        if (capture != null) capture.hello();
                    }
                    return result;
                }));
            } catch (NoSuchMethodException ignored) {}

            // Exact public declarations verified in Health 17.0.10.330 classes.dex.
            if (listenerCls.getClassLoader() != loader) throw new ClassNotFoundException("Listener defining loader");
            Method onBind = listenerCls.getDeclaredMethod("onBind", Intent.class);
            if (onBind.getReturnType() != android.os.IBinder.class) throw new NoSuchMethodException("Listener onBind shape");
            handles.add(buildHook(onBind, "health.daemon.live.bind").intercept(chain -> {
                Object result = chain.proceed();
                captureListener(chain.getThisObject());
                return result;
            }));
            Method onDestroy = listenerCls.getDeclaredMethod("onDestroy");
            handles.add(buildHook(onDestroy, "health.daemon.live.destroy").intercept(chain -> {
                try { return chain.proceed(); }
                finally {
                    var ref = listenerRef;
                    if (ref != null && ref.get() == chain.getThisObject()) listenerRef = null;
                }
            }));
            listenerDiscovery = new HealthListenerDiscovery(app,
                    () -> active && currentListener() == null);

            handles.add(buildHook(onPosted, "health.daemon.live.posted").intercept(chain -> {
                if (Boolean.TRUE.equals(resumingNativeNotification.get())) return chain.proceed();
                captureListener(chain.getThisObject());
                if (active) {
                    Object arg = chain.getArg(0);
                    if (arg instanceof StatusBarNotification sbn) {
                        if (liveHandoff != null) liveHandoff.cancel(sbn.getKey());
                        if (removalCapture != null) removalCapture.accept(sbn, false);
                        Notification n = sbn.getNotification();
                        if (TargetProfile.HEALTH.packageName.equals(sbn.getPackageName())
                                && n != null && n.extras != null
                                && n.extras.getBoolean(
                                        HealthBatteryAlertBridge.EXTRA_WATCHLINK_PHONE_LOCAL_BATTERY_ALERT, false)) {
                            // Never echo WatchLink's local watch-battery phone notification back to the watch.
                            return null;
                        }
                        if (PantanalFluidParser.isExcludedPackage(sbn.getPackageName())) {
                            closeIfTracked(sbn);
                            return chain.proceed();
                        }
                        String category = n == null ? null : n.category;
                        boolean silentOnDnd = hostSettings.isNotifyMuteDndEnabled();
                        boolean silentOnFocus = hostSettings.isNotifySilentFocusEnabled();
                        boolean dndActive = observer.isDndActive() || isListenerDndActive(chain.getThisObject());
                        boolean focusActive = observer.isFocusActive();
                        boolean holdLiveForQuiet = NotificationDndPolicy.evaluateSilentReason(
                                silentOnDnd, silentOnFocus, false, false,
                                dndActive, focusActive, false, false,
                                sbn.getPackageName(), category) != null;

                        HealthWechatTakeover.Capture capture = wechatCapture;
                        if (capture != null && HealthWechatTakeover.WECHAT.equals(sbn.getPackageName())) {
                            String wechatQuiet = NotificationDndPolicy.evaluateSilentReason(
                                    silentOnDnd, silentOnFocus, hostSettings.isNotifySilentGameEnabled(),
                                    hostSettings.isNotifySilentPushEnabled(), dndActive, focusActive,
                                    observer.isGameForeground(), isPhoneNotificationSilent(chain.getThisObject(), sbn),
                                    sbn.getPackageName(), category);
                            Object listener = chain.getThisObject();
                            if (capture.post(sbn, wechatQuiet,
                                    () -> resumeNativeNotification(onPosted, listener, sbn))) return null;
                        }

                        boolean regularEnabled = hostSettings.isLiveWindowEnabled();
                        boolean gameEnabled = hostSettings.isGameFlashbackEnabled();
                        if (watchSupported && (regularEnabled || gameEnabled)) {
                            LiveWindowPayload payload = extractLivePayload(sbn);
                            if (payload != null) {
                                boolean game = payload.isGameFlashback();
                                // Game flashback penetrates game-foreground silent mode and DND/Focus quiet hold.
                                boolean allowed = game ? gameEnabled : (regularEnabled && !holdLiveForQuiet);
                                if (allowed) {
                                    if (activeKeys.size() < MAX_TRACKED_KEYS || activeKeys.contains(sbn.getKey())) {
                                        activeKeys.add(sbn.getKey());
                                        if (game) {
                                            activeGameKeys.add(sbn.getKey());
                                        } else {
                                            activeGameKeys.remove(sbn.getKey());
                                        }
                                        if (game) { forwardAsync(payload, false); return null; }
                                        Object listener = chain.getThisObject();
                                        if (liveHandoff != null && liveHandoff.offer(sbn.getKey(), payload,
                                                () -> resumeNativeNotification(onPosted, listener, sbn))) return null;
                                        // Saturation or shutdown retains the native callback immediately.
                                        return chain.proceed();
                                    }
                                    if (!game && liveHandoff != null) liveHandoff.nativeOnly(sbn.getKey());
                                } else if (!holdLiveForQuiet) {
                                    closeIfTracked(sbn);
                                }
                            } else {
                                // A notification ID can be reused for an unrelated card.
                                closeIfTracked(sbn);
                            }
                        }
                    }
                }
                return chain.proceed();
            }));

            Method buildPushBundle = uniquePushBundleMethod(listenerCls);
            if (buildPushBundle != null) {
                handles.add(buildHook(buildPushBundle, "health.daemon.notify.bundle").intercept(chain -> {
                    Object res = chain.proceed();
                    if (active && res instanceof Bundle out && chain.getArg(1) instanceof StatusBarNotification sbn) {
                        boolean silentOnDnd = hostSettings.isNotifyMuteDndEnabled();
                        boolean silentOnFocus = hostSettings.isNotifySilentFocusEnabled();
                        boolean silentOnGame = hostSettings.isNotifySilentGameEnabled();
                        boolean silentOnPhoneSilent = hostSettings.isNotifySilentPushEnabled();
                        if ((silentOnDnd || silentOnFocus || silentOnGame || silentOnPhoneSilent)
                                && !HealthSleepDndBridge.isNativeCall(out)) {
                            Notification n = sbn.getNotification();
                            String category = n == null ? null : n.category;
                            boolean dndActive = observer.isDndActive() || isListenerDndActive(chain.getThisObject());
                            boolean phoneSilent = silentOnPhoneSilent
                                    && isPhoneNotificationSilent(chain.getThisObject(), sbn);
                            String reason = NotificationDndPolicy.evaluateSilentReason(
                                    silentOnDnd, silentOnFocus, silentOnGame, silentOnPhoneSilent,
                                    dndActive, observer.isFocusActive(), observer.isGameForeground(), phoneSilent,
                                    sbn.getPackageName(), category);
                            if (reason != null) {
                                // The native call flags are finalized downstream in PhoneService.
                                out.putBoolean(HealthSleepDndBridge.EXTRA_WATCHLINK_SILENT_PUSH, true);
                                out.putString(HealthSleepDndBridge.EXTRA_WATCHLINK_SILENT_REASON, reason);
                                logSilentPushThrottled(reason);
                            }
                        }
                    }
                    return res;
                }));
            }

            handles.add(buildHook(onRemoved, "health.daemon.live.removed").intercept(chain -> {
                captureListener(chain.getThisObject());
                if (active) {
                    Object arg = chain.getArg(0);
                    if (arg instanceof StatusBarNotification sbn) {
                        if (liveHandoff != null) liveHandoff.cancel(sbn.getKey());
                        if (removalCapture != null) removalCapture.accept(sbn, true);
                        closeIfTracked(sbn);
                        HealthWechatTakeover.Capture capture = wechatCapture;
                        if (capture != null) capture.remove(sbn);
                    }
                }
                return chain.proceed();
            }));

            hostSettings.onLiveWindowChanged(enabled -> {
                if (!Boolean.TRUE.equals(enabled)) {
                    activeKeys.removeIf(k -> !activeGameKeys.contains(k));
                    if (liveHandoff != null) liveHandoff.releaseAll();
                }
            });
            hostSettings.onGameFlashbackChanged(enabled -> {
                if (!Boolean.TRUE.equals(enabled)) {
                    activeKeys.removeAll(activeGameKeys);
                    activeGameKeys.clear();
                }
            });

            removalCapture = new HealthNotificationRemovalBridge.Capture(app, hostSettings, worker);
            wechatCapture = new HealthWechatTakeover.Capture(app, hostSettings, worker);
            try { wechatCapture.install(); }
            catch (RuntimeException err) { ProbeLog.failure("WECHAT_CAPTURE_UNAVAILABLE", err); }
            active = true;
            HealthNotificationRemovalBridge.requestStagingSetting(app);
            listenerDiscovery.request();
            LiveRefreshWire.ready(app);
            ProbeLog.info("DAEMON_LIVE_READY source=DAEMON");
        } catch (Throwable err) {
            ProbeLog.failure("DAEMON_LIVE_READY", err);
            close();
        }
    }

    /** Run on the notification listener's main thread; never retain or reuse an Xposed Chain. */
    private void resumeNativeNotification(Method posted, Object listener, StatusBarNotification original) {
        try {
            if (!(listener instanceof NotificationListenerService nls)) return;
            StatusBarNotification[] current = nls.getActiveNotifications(new String[]{original.getKey()});
            // A dismissal or newer update must not be resurrected by a delayed fallback.
            if (current == null || current.length != 1 || current[0].getPostTime() != original.getPostTime()) return;
            resumingNativeNotification.set(true);
            posted.invoke(listener, original);
            ProbeLog.info("NOTIFICATION_NATIVE_RESUMED source=DAEMON");
        } catch (Exception err) {
            ProbeLog.failure("NOTIFICATION_NATIVE_RESUME_FAILED", err);
        } finally { resumingNativeNotification.remove(); }
    }

    synchronized void close() {
        if (!closed.compareAndSet(false, true)) return;
        active = false;
        if (refreshEndpoint != null) { refreshEndpoint.close(); refreshEndpoint = null; }
        if (removalCapture != null) { removalCapture.close(); removalCapture = null; }
        if (wechatCapture != null) { wechatCapture.close(); wechatCapture = null; }
        activeKeys.clear();
        activeGameKeys.clear();
        if (liveHandoff != null) liveHandoff.close();
        if (listenerDiscovery != null) listenerDiscovery.close();
        listenerRef = null;
        if (modeObserver != null) {
            try { modeObserver.close(); } catch (RuntimeException ignored) {}
            modeObserver = null;
        }
        if (syncReceiver != null) {
            try { app.unregisterReceiver(syncReceiver); } catch (RuntimeException ignored) {}
            syncReceiver = null;
        }
        if (settings != null) {
            try { settings.close(); } catch (RuntimeException ignored) {}
            settings = null;
        }
        for (XposedInterface.HookHandle h : handles) {
            try { h.unhook(); } catch (RuntimeException ignored) {}
        }
        handles.clear();
        worker.shutdownNow();
    }

    private void registerSyncReceiver(HostSettings hostSettings) {
        refreshEndpoint = new LiveRefreshEndpoint(app, worker, this::captureLiveSnapshot);
        BroadcastReceiver r = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                if (intent == null) return;
                String action = intent.getAction();
                if (HealthNotificationRemovalBridge.STAGING_SETTING.equals(action)) {
                    if (getSentFromUid() != android.os.Process.myUid()
                            || !TargetProfile.HEALTH.packageName.equals(getSentFromPackage())
                            || !intent.hasExtra("enabled")) return;
                    boolean enabled = intent.getBooleanExtra("enabled", false);
                    hostSettings.mirrorDisconnectStage(enabled);
                } else if (HealthLiveWindowBridge.DAEMON_SYNC_ACTION.equals(action)) {
                    boolean enabled = intent.getBooleanExtra("enabled", false);
                    boolean gameEnabled = intent.getBooleanExtra("gameFlashbackEnabled", false);
                    watchSupported = intent.getBooleanExtra("watchSupported", true);
                    hostSettings.setLocalLiveWindowFallback(enabled);
                    hostSettings.setLocalGameFlashbackFallback(gameEnabled);
                    if (intent.hasExtra("notifyMuteDndEnabled")) {
                        hostSettings.setLocalNotifyMuteDndFallback(
                                intent.getBooleanExtra("notifyMuteDndEnabled", false));
                    }
                    if (intent.hasExtra("notifySilentPushEnabled")) {
                        hostSettings.setLocalNotifySilentPushFallback(
                                intent.getBooleanExtra("notifySilentPushEnabled", false));
                    }
                    if (intent.hasExtra("notifySilentFocusEnabled")) {
                        hostSettings.setLocalNotifySilentFocusFallback(
                                intent.getBooleanExtra("notifySilentFocusEnabled", false));
                    }
                    if (intent.hasExtra("notifySilentGameEnabled")) {
                        hostSettings.setLocalNotifySilentGameFallback(
                                intent.getBooleanExtra("notifySilentGameEnabled", false));
                    }
                    if (!enabled) {
                        if (liveHandoff != null) liveHandoff.releaseAll();
                        activeKeys.removeIf(k -> !activeGameKeys.contains(k));
                    }
                    if (!gameEnabled) {
                        activeKeys.removeAll(activeGameKeys);
                        activeGameKeys.clear();
                    }
                } else if (HealthSleepDndBridge.DAEMON_DND_ACTION.equals(action)) {
                    int filter = intent.getIntExtra(
                            HealthSleepDndBridge.EXTRA_FILTER,
                            NotificationDndPolicy.INTERRUPTION_FILTER_UNKNOWN);
                    if (filter == NotificationManager.INTERRUPTION_FILTER_PRIORITY
                            || filter == NotificationManager.INTERRUPTION_FILTER_ALL) {
                        try {
                            worker.execute(() -> applyListenerInterruptionFilter(filter));
                        } catch (RuntimeException ignored) {}
                    }
                }
            }
        };
        IntentFilter filter = new IntentFilter(HealthLiveWindowBridge.DAEMON_SYNC_ACTION);
        filter.addAction(HealthNotificationRemovalBridge.STAGING_SETTING);
        filter.addAction(HealthSleepDndBridge.DAEMON_DND_ACTION);
        app.registerReceiver(r, filter, Context.RECEIVER_NOT_EXPORTED);
        syncReceiver = r;
    }

    private void applyListenerInterruptionFilter(int filter) {
        if (!active) return;
        WeakReference<NotificationListenerService> ref = listenerRef;
        NotificationListenerService listener = ref == null ? null : ref.get();
        if (listener == null) {
            ProbeLog.info("DAEMON_DND_REQUEST source=DAEMON dnd_result=FAILED");
            return;
        }
        try {
            listener.requestInterruptionFilter(filter);
            PhoneModeObserver observer = modeObserver;
            if (observer != null) observer.refreshDnd();
            ProbeLog.info("DAEMON_DND_REQUEST source=DAEMON dnd_result=REQUESTED");
        } catch (RuntimeException err) {
            ProbeLog.failure("DAEMON_DND_REQUEST", err);
        }
    }

    private NotificationListenerService currentListener() {
        WeakReference<NotificationListenerService> ref = listenerRef;
        return ref == null ? null : ref.get();
    }

    private void captureListener(Object self) {
        if (!(self instanceof NotificationListenerService nls)) return;
        WeakReference<NotificationListenerService> existing = listenerRef;
        if (existing == null || existing.get() != nls) {
            listenerRef = new WeakReference<>(nls);
            if (listenerDiscovery != null) listenerDiscovery.captured();
            try { worker.execute(() -> { if (active) LiveRefreshWire.ready(app); }); }
            catch (RuntimeException ignored) {}
        }
    }

    private void captureLiveSnapshot(String token) {
        if (!active) return;
        List<LiveWindowPayload> payloads = new ArrayList<>();
        Set<String> retained = new HashSet<>();
        boolean complete = false;
        try {
            NotificationListenerService listener = currentListener();
            if (listener == null) {
                if (listenerDiscovery != null) listenerDiscovery.request();
                return;
            }
            if (settings == null || !settings.isLiveWindowEnabled()) return;
            if (liveHandoff != null && !liveHandoff.snapshotAllowed()) return;
            long observed = SystemClock.elapsedRealtime();
            StatusBarNotification[] current = listener.getActiveNotifications();
            if (current == null) return;
            complete = current.length <= 512;
            PhoneModeObserver observer = modeObserver;
            boolean dnd = isListenerDndActive(listener) || (observer != null && observer.isDndActive());
            boolean focus = observer != null && observer.isFocusActive();
            for (int i = 0; i < Math.min(current.length, 512); i++) {
                StatusBarNotification sbn = current[i];
                if (sbn == null) { complete = false; continue; }
                LiveWindowPayload p = extractLivePayload(sbn);
                if (p == null || p.isGameFlashback()) continue;
                if (liveHandoff != null) {
                    var route = liveHandoff.route(sbn.getKey());
                    if (route == io.github.watchlink.live.LiveNotificationRoutes.Route.NATIVE) continue;
                    if (route == io.github.watchlink.live.LiveNotificationRoutes.Route.PENDING) {
                        retained.add(p.stableKey()); continue;
                    }
                }
                String quiet = NotificationDndPolicy.evaluateSilentReason(
                        settings.isNotifyMuteDndEnabled(), settings.isNotifySilentFocusEnabled(), false, false,
                        dnd, focus, false, false, sbn.getPackageName(), sbn.getNotification().category);
                if (quiet != null) {
                    // Quiet hold is not evidence that the source card disappeared.
                    retained.add(p.stableKey());
                    continue;
                }
                if (payloads.size() >= 128) { complete = false; break; }
                payloads.add(p.withObservation(observed));
                if (activeKeys.size() < MAX_TRACKED_KEYS) activeKeys.add(sbn.getKey());
            }
        } catch (RuntimeException err) {
            complete = false;
            ProbeLog.failure("DAEMON_LIVE_SNAPSHOT", err);
        } finally {
            LiveRefreshWire.reply(app, token, payloads, retained, complete);
        }
    }

    private static boolean isListenerDndActive(Object listenerObj) {
        if (!(listenerObj instanceof NotificationListenerService nls)) return false;
        try {
            return NotificationDndPolicy.isPhoneDndActive(nls.getCurrentInterruptionFilter(), 0);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private boolean isPhoneNotificationSilent(Object listenerObj, StatusBarNotification sbn) {
        if (!(listenerObj instanceof NotificationListenerService nls) || sbn == null) return false;
        String key = sbn.getKey();
        if (key == null || key.isEmpty()) return false;
        try {
            NotificationListenerService.RankingMap map = nls.getCurrentRanking();
            if (map == null) return false;
            NotificationListenerService.Ranking ranking = new NotificationListenerService.Ranking();
            if (!map.getRanking(key, ranking)) return false;
            NotificationChannel ch = ranking.getChannel();
            boolean hasChannel = ch != null;
            int chImp = hasChannel ? ch.getImportance() : NotificationDndPolicy.IMPORTANCE_UNSPECIFIED;
            boolean hasSound = hasChannel && ch.getSound() != null && !Uri.EMPTY.equals(ch.getSound());
            boolean shouldVibrate = hasChannel && ch.shouldVibrate();
            return NotificationDndPolicy.isPhoneNotificationSilent(
                    ranking.getImportance(), ranking.isAmbient(), hasChannel, chImp, hasSound, shouldVibrate);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static Method uniquePushBundleMethod(Class<?> listenerCls) {
        Method found = null;
        for (Method m : listenerCls.getDeclaredMethods()) {
            int mod = m.getModifiers();
            if (Modifier.isStatic(mod) || m.isSynthetic()) continue;
            if (m.getReturnType() != Bundle.class || m.getParameterCount() != 2) continue;
            Class<?>[] p = m.getParameterTypes();
            if (p[0] == Bundle.class && p[1] == StatusBarNotification.class) {
                if (found != null) return null;
                found = m;
            }
        }
        return found;
    }

    private void logSilentPushThrottled(String reason) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastDndMuteLogElapsedMs >= DND_MUTE_LOG_INTERVAL_MS) {
            lastDndMuteLogElapsedMs = now;
            ProbeLog.info("DAEMON_NOTIFY_SILENT_PUSH source=DAEMON silent_reason=" + reason);
        }
    }

    private void resolveOptionalNotificationMethods() {
        try { isPromotedMethod = Notification.class.getMethod("isPromotedOngoing"); }
        catch (Throwable ignored) {}
        try { shortCriticalMethod = Notification.class.getMethod("getShortCriticalText"); }
        catch (Throwable ignored) {}
    }

    private LiveWindowPayload extractLivePayload(StatusBarNotification sbn) {
        try {
            if (TargetProfile.CLOCK.packageName.equals(sbn.getPackageName())) return null;
            Notification n = sbn.getNotification();
            if (n == null || !android.os.Process.myUserHandle().equals(sbn.getUser())
                    || n.visibility == Notification.VISIBILITY_SECRET || n.fullScreenIntent != null
                    || Notification.CATEGORY_CALL.equals(n.category) || Notification.CATEGORY_ALARM.equals(n.category)
                    || Notification.CATEGORY_MESSAGE.equals(n.category)) return null;
            Bundle extras = n.extras;
            boolean promoted = callBool(isPromotedMethod, n);
            String template = extras == null ? null : extras.getString(Notification.EXTRA_TEMPLATE);
            Object rawOplus = extras == null ? null : extras.get("oplusLiveAlertAppConfig");
            String oplusConfig = rawOplus instanceof String s ? s : null;
            String oplusCard = charSeq(extras, "oplus.livealert.card");
            String oplusCapsule = charSeq(extras, "oplus.livealert.capsule");
            boolean ongoing = (n.flags & Notification.FLAG_ONGOING_EVENT) != 0;
            String pkg = sbn.getPackageName();
            if (!promoted
                    && (template == null || !template.endsWith("ProgressStyle"))
                    && (oplusConfig == null || oplusConfig.isEmpty())
                    && oplusCard.isEmpty() && oplusCapsule.isEmpty()
                    && !ongoing) {
                return null;
            }
            String label = cachedAppLabel(pkg);
            String title = charSeq(extras, Notification.EXTRA_TITLE);
            String text = charSeq(extras, Notification.EXTRA_TEXT);
            String bigText = charSeq(extras, Notification.EXTRA_BIG_TEXT);
            String subText = charSeq(extras, Notification.EXTRA_SUB_TEXT);
            String shortCrit = callCharSeq(shortCriticalMethod, n);
            int progress = extras == null ? -1 : extras.getInt(Notification.EXTRA_PROGRESS, -1);
            int progressMax = extras == null ? 0 : extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0);
            boolean indet = extras != null && extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false);
            return PantanalFluidParser.parsePromotedNotification(
                    sbn.getKey(), pkg, label, n.flags, promoted, template, oplusConfig,
                    title, text, bigText, subText, shortCrit, progress, progressMax, indet,
                    charSeq(extras, Notification.EXTRA_TITLE_BIG), oplusCard, oplusCapsule);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void closeIfTracked(StatusBarNotification sbn) {
        String key = sbn.getKey();
        if (key == null || !activeKeys.remove(key)) return;
        boolean game = activeGameKeys.remove(key);
        String stableKey = (game ? LiveWindowPayload.GAME_FLASHBACK_KEY_PREFIX : "") + "daemon:" + key.trim();
        forwardAsync(new LiveWindowPayload(LiveWindowPayload.SOURCE_DAEMON, stableKey,
                sbn.getPackageName(), "", "", "", "",
                game ? LiveWindowPayload.EVENT_QUEUE : LiveWindowPayload.EVENT_PICK_UP,
                -1, LiveWindowPayload.OP_CLOSE), true);
    }

    private void forwardAsync(LiveWindowPayload payload, boolean removal) {
        LiveWindowPayload captured = payload.withObservation(SystemClock.elapsedRealtime());
        try {
            worker.execute(() -> {
                if (!active) return;
                try {
                    LiveWindowWire.sendToHealth(app, captured);
                    ProbeLog.info((removal ? "DAEMON_LIVE_REMOVE" : "DAEMON_LIVE_FORWARD")
                            + " source=DAEMON live_event=" + payload.eventType());
                } catch (RuntimeException err) {
                    ProbeLog.failure("DAEMON_LIVE_FORWARD", err);
                }
            });
        } catch (RuntimeException ignored) {}
    }

    private String cachedAppLabel(String pkg) {
        if (pkg == null || pkg.isEmpty()) return "";
        String cached = appLabelCache.get(pkg);
        if (cached != null) return cached;
        if (appLabelCache.size() > 64) appLabelCache.clear();
        String label = "";
        try {
            PackageManager pm = app.getPackageManager();
            ApplicationInfo info = pm.getApplicationInfo(pkg, 0);
            CharSequence cs = pm.getApplicationLabel(info);
            if (cs != null) label = cs.toString().trim();
        } catch (Throwable ignored) {}
        appLabelCache.put(pkg, label);
        return label;
    }

    private static boolean callBool(Method method, Object target) {
        if (method == null) return false;
        try { return Boolean.TRUE.equals(method.invoke(target)); }
        catch (Throwable ignored) { return false; }
    }

    private static String callCharSeq(Method method, Object target) {
        if (method == null) return "";
        try {
            Object v = method.invoke(target);
            return v instanceof CharSequence cs ? cs.toString() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String charSeq(Bundle extras, String key) {
        if (extras == null) return "";
        CharSequence cs = extras.getCharSequence(key);
        return cs == null ? "" : cs.toString();
    }

    private XposedInterface.HookBuilder buildHook(Method m, String id) {
        XposedInterface.HookBuilder b = module.hook(m);
        if (module.getApiVersion() >= XposedInterface.API_102) b.setId(id);
        return b;
    }
}

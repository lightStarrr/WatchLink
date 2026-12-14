package io.github.watchlink.xposed;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Bundle;
import android.os.SystemClock;
import androidx.annotation.RequiresApi;
import io.github.watchlink.alarm.probe.ProbeLog;
import io.github.watchlink.notify.DisconnectNotificationQueue;
import io.github.watchlink.notify.DisconnectNotificationQueue.Submission;
import io.github.watchlink.notify.NotificationBurstThrottlePolicy;
import io.github.watchlink.notify.NotificationBurstThrottlePolicy.Plan;
import java.lang.ref.WeakReference;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Huawei Health :PhoneService short-disconnect notification staging bridge.
 *
 * <p>Hooks unobfuscated {@code IntegratedServicesReceiver.onReceive(Context, Intent)} (plus an
 * optional {@code NotifySendData} send-failure race guard) so ordinary notifications arriving
 * while the watch is briefly disconnected are staged in memory for up to 1 minute (max 5 latest
 * deduplicated notifications). Dismissals on the phone remove matching staged items automatically.
 *
 * <p>Upon watch reconnect (after a short link-settle delay), valid staged notifications are
 * replayed in chronological order with paced spacing: at most ONE notification (the newest
 * non-silent message, pushed last) vibrates, while any additional staged notifications are forced
 * to silent watch delivery ({@code TLV 13 02 00 00}).
 */
@RequiresApi(34)
final class HealthDisconnectNotificationBridge {
    private static final String RECEIVER_CLASS =
            "com.huawei.hwdevice.phoneprocess.receiver.IntegratedServicesReceiver";
    private static final String LOCAL_BROADCAST_CLASS =
            "com.huawei.haf.localbroadcastmanager.LocalBroadcastManager";
    private static final String ACTION_NOTIFICATION_PUSH = "com.huawei.bone.ACTION_NOTIFICATION_PUSH";
    private static final String ACTION_NOTIFICATION_DELETE = "com.huawei.bone.ACTION_NOTIFICATION_DELETE";
    private static final String ACTION_CONNECTION_CHANGED = "com.huawei.bone.action.CONNECTION_STATE_CHANGED";
    private static final String EXTRA_WATCHLINK_REPLAY = "watchlink_disconnect_replay";
    private static final String EXTRA_ONLINE_REPLACEMENT = "watchlink_online_replacement";
    private static final String EXTRA_REMINDER_STATUS = "data_extra_reminder_status";
    private static final int CONNECT_STATE_CONNECTED = 2;
    private static final int CONNECT_STATE_DISCONNECTED = 3;
    private static final int CONNECT_STATE_FAILED = 4;
    private static final long RECONNECT_SETTLE_DELAY_MS = 1_500L;
    private static final long DELIVERY_SPACING_MS = 350L;

    private final Context app;
    private final HostSettings settings;
    private final ScheduledExecutorService worker;
    private final HealthCooperativeReadiness readiness;
    private final HealthSleepDndBridge sleepDndBridge;
    private final DisconnectNotificationQueue<Bundle> queue =
            new DisconnectNotificationQueue<>(HealthDisconnectNotificationBridge::postTime);
    private final NotificationBurstThrottlePolicy burstThrottle = new NotificationBurstThrottlePolicy();
    private record PendingSend(Bundle stageOnFailure, Plan burst) {}
    private final ThreadLocal<PendingSend> pendingSend = new ThreadLocal<>();

    // Native send runs inside the same onReceive call for ordinary notification replay.
    private final ThreadLocal<DispatchAttempt> dispatchAttempt = new ThreadLocal<>();
    static final class DispatchAttempt {
        final boolean replay;
        boolean accepted;
        boolean rejected;
        DispatchAttempt(boolean replay) { this.replay = replay; }
        Submission result(boolean invoked) {
            if (accepted) return Submission.ACCEPTED;
            return rejected || !invoked ? Submission.FAILED : Submission.UNKNOWN;
        }
    }

    boolean isReplaying() {
        DispatchAttempt attempt = dispatchAttempt.get();
        return attempt != null && attempt.replay;
    }

    private volatile java.util.function.Predicate<Intent> wechatNativeInterceptor;
    private volatile java.util.function.Predicate<Bundle> wechatReplayGuard;

    void setWechatNativeInterceptor(java.util.function.Predicate<Intent> interceptor) {
        wechatNativeInterceptor = interceptor;
    }

    void setWechatReplayGuard(java.util.function.Predicate<Bundle> guard) {
        wechatReplayGuard = guard;
    }

    private volatile java.util.function.Predicate<Bundle> removalGuard;
    private volatile java.util.function.Consumer<Boolean> removalConnectionObserver;

    void setRemovalConnectionObserver(java.util.function.Consumer<Boolean> observer) {
        removalConnectionObserver = observer;
    }

    private void updateWatchConnected(boolean connected) {
        boolean changed = watchConnected != connected;
        watchConnected = connected;
        java.util.function.Consumer<Boolean> observer = removalConnectionObserver;
        if (changed && observer != null) observer.accept(connected && bluetoothEnabled);
    }

    void setRemovalGuard(java.util.function.Predicate<Bundle> guard) { removalGuard = guard; }

    void cancelStaged(String key, long postTime) {
        queue.cancelPosted(key, postTime);
    }

    private boolean removalAllows(Bundle bundle) {
        java.util.function.Predicate<Bundle> guard = removalGuard;
        return guard == null || guard.test(bundle);
    }

    private BroadcastReceiver stateReceiver;
    private Class<?> receiverClass;
    private Method receiverOnReceive;
    private Method localBroadcastGetInstance;
    private Method localBroadcastSend;
    private Method deviceConnectStateMethod;
    private volatile WeakReference<Object> receiverRef;
    private volatile boolean installed;
    private volatile boolean hookReady;
    private volatile boolean watchConnected = true;
    private volatile boolean bluetoothEnabled = true;
    private ScheduledFuture<?> pendingFlush;
    private ScheduledFuture<?> pendingStep;
    private ScheduledFuture<?> expiry;

    HealthDisconnectNotificationBridge(Context app, HostSettings settings,
                                       ScheduledExecutorService worker,
                                       HealthCooperativeReadiness readiness,
                                       HealthSleepDndBridge sleepDndBridge) {
        this.app = app;
        this.settings = settings;
        this.worker = worker;
        this.readiness = readiness;
        this.sleepDndBridge = sleepDndBridge;
    }

    void install(AlarmObserverInstaller installer, HealthSymbolResolver.Symbols symbols) {
        resolveDeviceStateMethod(installer);
        resolveLocalBroadcastMethods(installer);
        hookReady = installReceiverHook(installer);
        boolean sendGuardReady = installSendFailureGuard(installer, symbols);
        registerStateReceiver();
        settings.onNotifyDisconnectStageChanged(enabled -> {
            try { worker.execute(() -> onSettingsFallbackChanged(Boolean.TRUE.equals(enabled))); }
            catch (RuntimeException ignored) { queue.confirmTarget(null); }
        });
        settings.onNotifyBurstThrottleChanged(enabled -> {
            if (!Boolean.TRUE.equals(enabled)) {
                burstThrottle.clear();
            }
        });
        installed = true;
        try {
            worker.execute(this::refreshInitialStateLocked);
        } catch (RuntimeException ignored) {}
        ProbeLog.info((hookReady ? "HEALTH_NOTIFY_DISCONNECT_READY" : "HEALTH_NOTIFY_DISCONNECT_DEGRADED")
                + " source=HEALTH send_guard=" + sendGuardReady);
    }

    void onSettingsFallbackChanged(boolean enabled) {
        if (!enabled) clearStagedLocked();
        else if (installed) refreshInitialStateLocked();
        if (installed) HealthNotificationRemovalBridge.publishStagingSetting(app, settings);
    }

    void onBurstThrottleFallbackChanged(boolean enabled) {
        if (!enabled) {
            burstThrottle.clear();
        }
    }

    boolean prepareHotReload() {
        return queue.freezeIfEmpty(SystemClock.elapsedRealtime());
    }

    boolean isSyntheticReady() { return installed && hookReady && receiverOnReceive != null; }

    boolean isWatchConnected() {
        return watchConnected && bluetoothEnabled;
    }

    /** A successful void receiver invocation alone cannot prove a native submission. */
    Submission dispatchWechat(Intent pushIntent) {
        DispatchAttempt attempt = new DispatchAttempt(false);
        dispatchAttempt.set(attempt);
        try {
            return attempt.result(dispatchSyntheticWatchNotification(pushIntent));
        } finally {
            dispatchAttempt.remove();
        }
    }

    private Object invokeDispatch(Method method, Object owner, Object... args) throws ReflectiveOperationException {
        try { return method.invoke(owner, args); }
        catch (InvocationTargetException uncertain) {
            // Health can throw after submission. A reserved WeChat callback must not retry
            // an uncertain delivery on another route. Other senders retain their prior policy.
            if (dispatchAttempt.get() == null) throw uncertain;
            ProbeLog.failure("HEALTH_NOTIFY_DISPATCH_UNCONFIRMED", uncertain);
            return true;
        }
    }

    /**
     * Dispatches a synthetic watch notification (e.g. WatchLink phone battery alert) through
     * Health's live IntegratedServicesReceiver:
     * 1) Captured live receiver instance -> direct onReceive invocation;
     * 2) Huawei's LocalBroadcastManager (where PhoneService registers IntegratedServicesReceiver);
     * 3) Fresh IntegratedServicesReceiver(Context) direct invocation fallback.
     */
    boolean dispatchSyntheticWatchNotification(Intent pushIntent) {
        if (!installed || pushIntent == null) return false;
        WeakReference<Object> ref = receiverRef;
        Object receiver = ref == null ? null : ref.get();
        Method onReceive = receiverOnReceive;
        if (receiver != null && onReceive != null) {
            try {
                invokeDispatch(onReceive, receiver, app, pushIntent);
                return true;
            } catch (Throwable err) {
                ProbeLog.failure("HEALTH_BATTERY_ALERT_DEGRADED", err);
            }
        }
        Method getInst = localBroadcastGetInstance;
        Method sendLocal = localBroadcastSend;
        if (getInst != null && sendLocal != null) {
            try {
                Object mgr = getInst.invoke(null);
                if (mgr != null && Boolean.TRUE.equals(invokeDispatch(sendLocal, mgr, pushIntent))) return true;
            } catch (Throwable err) {
                ProbeLog.failure("HEALTH_BATTERY_ALERT_DEGRADED", err);
            }
        }
        Class<?> cls = receiverClass;
        if (cls != null && onReceive != null) {
            try {
                Object fresh = cls.getDeclaredConstructor(Context.class).newInstance(app);
                invokeDispatch(onReceive, fresh, app, pushIntent);
                return true;
            } catch (Throwable err) {
                ProbeLog.failure("HEALTH_BATTERY_ALERT_DEGRADED", err);
            }
        }
        return false;
    }

    /** An asynchronously resumed native message hasn't reached the submission hook yet. */
    void resumeNativeNotification(Bundle extras, Runnable resume) {
        boolean stage = installed && settings.isNotifyDisconnectStageEnabled() && isEligibleBundle(extras);
        if (stage && (!watchConnected || !bluetoothEnabled) && stageBundle(extras)) return;
        // The native command race guard must still see its source Bundle on this worker thread.
        PendingSend previous = pendingSend.get();
        Plan plan = installed && isWatchConnected() ? applyBurst(extras) : Plan.SKIP;
        pendingSend.set(new PendingSend(stage ? extras : null, plan));
        try { resume.run(); }
        finally {
            if (previous == null) pendingSend.remove();
            else pendingSend.set(previous);
        }
    }

    /** Called on worker thread when HealthWatchStatusCollector observes a connection change. */
    void onWatchConnectionObserved(boolean connected) {
        if (!installed) return;
        boolean wasConnected = watchConnected;
        updateWatchConnected(connected);
        if (connected && bluetoothEnabled) confirmConnectedTarget();
        if (connected && !wasConnected) {
            scheduleFlushLocked();
        } else if (!connected) {
            cancelPendingFlushLocked();
        }
    }

    /** Worker only. A disconnect itself keeps the last confirmed route for short offline staging. */
    private boolean confirmConnectedTarget() {
        if (!installed || !settings.isNotifyDisconnectStageEnabled() || !isWatchConnected()) return false;
        String token = readiness == null ? null : readiness.connectedToken();
        synchronized (this) {
            return installed && isWatchConnected() && settings.isNotifyDisconnectStageEnabled()
                    && queue.confirmTarget(token);
        }
    }

    void close() {
        installed = false;
        settings.onNotifyDisconnectStageChanged(null);
        settings.onNotifyBurstThrottleChanged(null);
        clearStagedLocked();
        burstThrottle.clear();
        receiverRef = null;
        if (stateReceiver != null) {
            try { app.unregisterReceiver(stateReceiver); } catch (RuntimeException ignored) {}
            stateReceiver = null;
        }
    }

    private void resolveDeviceStateMethod(AlarmObserverInstaller installer) {
        if (installer == null) return;
        try {
            Class<?> deviceInfo = installer.target("com.huawei.health.devicemgr.business.entity.DeviceInfo");
            deviceConnectStateMethod = installer.method(deviceInfo, "getDeviceConnectState", int.class, false);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            deviceConnectStateMethod = null;
        }
    }

    private void resolveLocalBroadcastMethods(AlarmObserverInstaller installer) {
        if (installer == null) return;
        try {
            Class<?> lbm = installer.target(LOCAL_BROADCAST_CLASS);
            localBroadcastGetInstance = lbm.getMethod("getInstance");
            localBroadcastSend = lbm.getMethod("sendBroadcast", Intent.class);
        } catch (Throwable ignored) {
            localBroadcastGetInstance = null;
            localBroadcastSend = null;
        }
    }

    private boolean installReceiverHook(AlarmObserverInstaller installer) {
        if (installer == null) return false;
        try {
            Class<?> cls = installer.target(RECEIVER_CLASS);
            receiverClass = cls;
            Method onReceive = installer.method(cls, "onReceive", void.class, false, Context.class, Intent.class);
            receiverOnReceive = onReceive;
            installer.intercept("health.notify.disconnect.recv", onReceive, chain -> {
                captureReceiver(chain.getThisObject());
                if (!installed) return chain.proceed();
                Object rawIntent = chain.getArg(1);
                if (!(rawIntent instanceof Intent intent)) return chain.proceed();
                java.util.function.Predicate<Intent> interceptor = wechatNativeInterceptor;
                if (interceptor != null && interceptor.test(intent)) return null;
                String action = intent.getAction();
                if (ACTION_NOTIFICATION_DELETE.equals(action)) {
                    try {
                        String key = extractDeleteKey(intent);
                        if (key != null && !key.isEmpty()) {
                            cancelStaged(key, intent.getLongExtra("data_extra_noty_posttime", 0));
                        }
                    } catch (RuntimeException ignored) {}
                    return chain.proceed();
                }
                if (!ACTION_NOTIFICATION_PUSH.equals(action)) {
                    return chain.proceed();
                }
                if (intent.getBooleanExtra(EXTRA_WATCHLINK_REPLAY, false)) {
                    return chain.proceed();
                }
                Bundle extras;
                try {
                    extras = intent.getExtras();
                } catch (RuntimeException ignored) {
                    return chain.proceed();
                }
                if (extras == null) {
                    return chain.proceed();
                }
                if (extras.getBoolean(HealthSleepDndBridge.EXTRA_WATCHLINK_SILENT_PUSH, false)
                        && isEligibleBundle(extras)) {
                    intent.putExtra(EXTRA_REMINDER_STATUS, 0);
                }
                boolean stageEnabled = settings.isNotifyDisconnectStageEnabled();
                boolean eligibleForStage = stageEnabled && isEligibleBundle(extras);
                if (eligibleForStage && (!watchConnected || !bluetoothEnabled) && stageBundle(extras)) {
                    return null;
                }
                // Replacing a queued revision doesn't deliver it. Decide its cooldown at replay.
                if (eligibleForStage && replacePendingOnline(extras)) return null;
                Plan plan = isWatchConnected() ? applyBurst(extras) : Plan.SKIP;
                if (plan.silence()) intent.putExtras(extras);
                if (!eligibleForStage && plan == Plan.SKIP && pendingSend.get() == null) return chain.proceed();
                PendingSend previous = pendingSend.get();
                pendingSend.set(new PendingSend(eligibleForStage ? extras : null, plan));
                try {
                    return chain.proceed();
                } finally {
                    if (previous == null) pendingSend.remove();
                    else pendingSend.set(previous);
                }
            });
            return true;
        } catch (Throwable unavailable) {
            return false;
        }
    }

    /**
     * Optional race-window guard on NotifySendData.b(DeviceCommand, int): if a notification enters
     * IntegratedServicesReceiver milliseconds after Bluetooth drops (before CONNECTION_STATE_CHANGED
     * flips watchConnected to false), NotifySendData returns false and we immediately stage it.
     */
    private boolean installSendFailureGuard(AlarmObserverInstaller installer, HealthSymbolResolver.Symbols symbols) {
        String className = symbols != null ? symbols.notifySendDataClass() : "";
        if (installer == null || className == null || className.isEmpty()) return false;
        try {
            Class<?> cls = installer.target(className);
            Class<?> devCmd = installer.target("com.huawei.datatype.DeviceCommand");
            Method sendMethod = uniqueSendNotificationMethod(cls, devCmd);
            if (sendMethod == null) return false;
            installer.observeAround("health.notify.disconnect.send", sendMethod,
                    chain -> null,
                    (chain, token, result) -> {
                        if (!installed) return;
                        DispatchAttempt attempt = dispatchAttempt.get();
                        if (attempt != null) {
                            if (Boolean.TRUE.equals(result)) attempt.accepted = true;
                            if (Boolean.FALSE.equals(result)) attempt.rejected = true;
                            if (attempt.replay) {
                                if (attempt.rejected) updateWatchConnected(false);
                                return;
                            }
                        }
                        PendingSend pending = pendingSend.get();
                        if (pending == null) return;
                        if (Boolean.TRUE.equals(result)) {
                            burstThrottle.submitted(pending.burst(), SystemClock.elapsedRealtime());
                            return;
                        }
                        if (!settings.isNotifyDisconnectStageEnabled() || !Boolean.FALSE.equals(result)) return;
                        Bundle inflight = pending.stageOnFailure();
                        if (inflight != null && removalAllows(inflight)) {
                            pendingSend.remove();
                            updateWatchConnected(false);
                            stageBundle(inflight);
                        }
                    });
            return true;
        } catch (Throwable unavailable) {
            return false;
        }
    }

    private static Method uniqueSendNotificationMethod(Class<?> cls, Class<?> deviceCommandCls) {
        Method found = null;
        for (Method m : cls.getDeclaredMethods()) {
            int mod = m.getModifiers();
            if (!Modifier.isPublic(mod) || Modifier.isStatic(mod) || m.isSynthetic()) continue;
            if (m.getReturnType() != boolean.class || m.getParameterCount() != 2) continue;
            Class<?>[] p = m.getParameterTypes();
            if (p[0] == deviceCommandCls && p[1] == int.class) {
                if (found != null) return null;
                found = m;
            }
        }
        return found;
    }

    private void registerStateReceiver() {
        try {
            BroadcastReceiver r = new BroadcastReceiver() {
                @Override public void onReceive(Context context, Intent intent) {
                    if (!installed || intent == null) return;
                    String action = intent.getAction();
                    if (ACTION_CONNECTION_CHANGED.equals(action)) {
                        int state = readConnectStateFromIntent(intent);
                        if (state == CONNECT_STATE_CONNECTED) {
                            updateWatchConnected(true);
                            try {
                                worker.execute(() -> {
                                    if (!installed || !isWatchConnected()) return;
                                    if (queue.isEmpty(SystemClock.elapsedRealtime())) confirmConnectedTarget();
                                    else scheduleFlushLocked();
                                });
                            }
                            catch (RuntimeException ignored) {}
                        } else if (state == CONNECT_STATE_DISCONNECTED || state == CONNECT_STATE_FAILED) {
                            updateWatchConnected(false);
                            try { worker.execute(HealthDisconnectNotificationBridge.this::cancelPendingFlushLocked); }
                            catch (RuntimeException ignored) {}
                        } else {
                            try { worker.execute(HealthDisconnectNotificationBridge.this::refreshInitialStateLocked); }
                            catch (RuntimeException ignored) {}
                        }
                    } else if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
                        int btState = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
                        if (btState == BluetoothAdapter.STATE_OFF || btState == BluetoothAdapter.STATE_TURNING_OFF) {
                            bluetoothEnabled = false;
                            updateWatchConnected(false);
                            try { worker.execute(HealthDisconnectNotificationBridge.this::cancelPendingFlushLocked); }
                            catch (RuntimeException ignored) {}
                        } else if (btState == BluetoothAdapter.STATE_ON) {
                            bluetoothEnabled = true;
                        }
                    }
                }
            };
            IntentFilter filter = new IntentFilter(ACTION_CONNECTION_CHANGED);
            filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
            app.registerReceiver(r, filter, Context.RECEIVER_EXPORTED);
            stateReceiver = r;
        } catch (RuntimeException ignored) {}
    }

    private int readConnectStateFromIntent(Intent intent) {
        Method stateMethod = deviceConnectStateMethod;
        if (stateMethod == null) return -1;
        try {
            @SuppressWarnings("deprecation")
            Object info = intent.getParcelableExtra("deviceinfo");
            if (info == null) return -1;
            Object raw = stateMethod.invoke(info);
            return raw instanceof Integer s ? s : -1;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private void refreshInitialStateLocked() {
        if (!installed) return;
        try {
            BluetoothManager bm = app.getSystemService(BluetoothManager.class);
            BluetoothAdapter adapter = bm == null ? null : bm.getAdapter();
            if (adapter != null) {
                bluetoothEnabled = adapter.isEnabled();
            }
        } catch (RuntimeException ignored) {}
        if (readiness != null) {
            boolean connected = readiness.readWatchDeviceInfo().connected();
            boolean wasConnected = watchConnected;
            updateWatchConnected(connected);
            if (connected && bluetoothEnabled) confirmConnectedTarget();
            if (connected && !wasConnected) {
                scheduleFlushLocked();
            }
        }
    }

    private void captureReceiver(Object receiver) {
        if (receiver == null) return;
        WeakReference<Object> current = receiverRef;
        if (current == null || current.get() != receiver) {
            receiverRef = new WeakReference<>(receiver);
        }
    }

    private static boolean isEligibleBundle(Bundle extras) {
        String switchChangeType = extras.getString("notificationSwitchChangeType");
        String livePushType = extras.getString("LIVE_NOTIFICATION_PUSH_TYPE");
        boolean wechatCall = extras.getBoolean("data_extra_send_call_wechat", false);
        boolean noWechatCall = extras.getBoolean("data_extra_send_call_no_wechat", false);
        String pkg = extras.getString("packagename");
        if (pkg == null || pkg.isEmpty()) pkg = extras.getString("data_package_name");
        String category = extras.getString("data_category");
        return DisconnectNotificationQueue.isEligibleForStaging(
                switchChangeType, livePushType, wechatCall, noWechatCall, pkg, category);
    }

    private static String extractDeleteKey(Intent intent) {
        String key = intent.getStringExtra("data_extra_noty_key");
        if (key != null && !key.isEmpty()) return key;
        return intent.getStringExtra("notification_key");
    }

    private Plan applyBurst(Bundle extras) {
        Plan plan = planBurst(extras);
        if (plan.silence()) {
            extras.putInt(EXTRA_REMINDER_STATUS, 0);
            extras.putBoolean(HealthSleepDndBridge.EXTRA_WATCHLINK_FORCE_SILENT_BURST, true);
        }
        return plan;
    }

    private Plan planBurst(Bundle extras) {
        if (!settings.isNotifyBurstThrottleEnabled()) return Plan.SKIP;
        try {
            String switchChangeType = extras.getString("notificationSwitchChangeType");
            String livePushType = extras.getString("LIVE_NOTIFICATION_PUSH_TYPE");
            if ((switchChangeType != null && !switchChangeType.isEmpty())
                    || (livePushType != null && !livePushType.isEmpty())) {
                return Plan.SKIP;
            }
            String pkg = extras.getString("packagename");
            if (pkg == null || pkg.isEmpty()) pkg = extras.getString("data_package_name");
            String category = extras.getString("data_category");
            boolean wechatCall = extras.getBoolean("data_extra_send_call_wechat", false);
            boolean noWechatCall = extras.getBoolean("data_extra_send_call_no_wechat", false);
            boolean isBatteryAlert = extras.getBoolean(HealthBatteryAlertBridge.EXTRA_WATCHLINK_BATTERY_ALERT, false);
            boolean alreadySilent = extras.getBoolean(HealthSleepDndBridge.EXTRA_WATCHLINK_SILENT_PUSH, false)
                    || extras.getBoolean(HealthSleepDndBridge.EXTRA_WATCHLINK_FORCE_SILENT_STAGED, false)
                    || extras.getInt(EXTRA_REMINDER_STATUS, 15) == 0
                    || (sleepDndBridge != null && sleepDndBridge.wouldBeSilentByMode(extras));
            return burstThrottle.plan(
                    true,
                    settings.notifyBurstThrottleSec(),
                    pkg,
                    category,
                    wechatCall,
                    noWechatCall,
                    false,
                    isBatteryAlert,
                    alreadySilent,
                    SystemClock.elapsedRealtime());
        } catch (RuntimeException ignored) { return Plan.SKIP; }
    }

    static long postTime(Bundle extras) {
        return extras.getLong("data_extra_noty_posttime", 0);
    }

    static String sourceKey(Bundle extras) {
        if (extras.getBoolean(HealthWechatTakeover.PROXY, false)) {
            String key = extras.getString(HealthWechatTakeover.SOURCE_KEY);
            if (key != null && !key.isEmpty()) return key;
        }
        return extras.getString("data_extra_noty_key");
    }

    private static String stagingKey(Bundle extras) {
        String pkg = extras.getString("packagename");
        if (pkg == null || pkg.isEmpty()) pkg = extras.getString("data_package_name");
        return DisconnectNotificationQueue.dedupKey(sourceKey(extras),
                extras.getString("notification_key"), pkg, extras.getString("title"), extras.getString("text"));
    }

    private static boolean originallySilent(Bundle extras) {
        return extras.getBoolean(HealthSleepDndBridge.EXTRA_WATCHLINK_SILENT_PUSH, false)
                || extras.getInt(EXTRA_REMINDER_STATUS, 15) == 0;
    }

    private synchronized boolean replacePendingOnline(Bundle extras) {
        long now = SystemClock.elapsedRealtime();
        if (!installed || !queue.hasPendingDelivery(now)) return false;
        Bundle copy = new Bundle(extras);
        copy.putBoolean(EXTRA_ONLINE_REPLACEMENT, true);
        if (!queue.replacePending(stagingKey(copy), copy, now, originallySilent(copy))) return false;
        DispatchAttempt attempt = dispatchAttempt.get();
        if (attempt != null) attempt.accepted = true;
        // The pending reconnect callback will see the replacement. During paced delivery,
        // request one new snapshot on the single replay worker, after any in-flight native call.
        if (pendingFlush == null) {
            pendingFlush = worker.schedule(this::beginFlush, DELIVERY_SPACING_MS, TimeUnit.MILLISECONDS);
        }
        return true;
    }

    private boolean stageBundle(Bundle extras) {
        if (!removalAllows(extras)) return true;
        try {
            Bundle copy = new Bundle(extras);
            copy.remove(HealthSleepDndBridge.EXTRA_WATCHLINK_FORCE_SILENT_BURST);
            synchronized (this) {
                if (!installed || !settings.isNotifyDisconnectStageEnabled() || !queue.hasTarget()) return false;
                if (queue.stage(stagingKey(copy), copy, SystemClock.elapsedRealtime(), originallySilent(copy)) == 0) return false;
                DispatchAttempt attempt = dispatchAttempt.get();
                if (attempt != null) attempt.accepted = true;
                if (expiry == null) scheduleExpiryLocked();
            }
            ProbeLog.info("HEALTH_NOTIFY_DISCONNECT_STAGED source=HEALTH");
            return true;
        } catch (RuntimeException ignored) { return false; }
    }

    private synchronized void scheduleFlushLocked() {
        if (!installed || !settings.isNotifyDisconnectStageEnabled()) return;
        if (queue.isEmpty(SystemClock.elapsedRealtime())) return;
        cancelPendingFlushLocked();
        pendingFlush = worker.schedule(this::beginFlush, RECONNECT_SETTLE_DELAY_MS, TimeUnit.MILLISECONDS);
    }

    private void beginFlush() {
        synchronized (this) {
            pendingFlush = null;
            if (pendingStep != null) {
                pendingStep.cancel(false);
                pendingStep = null;
            }
        }
        flushStagedLocked();
    }

    private synchronized void cancelPendingFlushLocked() {
        if (pendingFlush != null) {
            pendingFlush.cancel(false);
            pendingFlush = null;
        }
        if (pendingStep != null) {
            pendingStep.cancel(false);
            pendingStep = null;
        }
    }

    private synchronized void scheduleExpiryLocked() {
        long delay = queue.nextExpiryDelay(SystemClock.elapsedRealtime());
        expiry = delay < 0 ? null : worker.schedule(this::scheduleExpiryLocked, delay, TimeUnit.MILLISECONDS);
    }

    private synchronized void clearStagedLocked() {
        cancelPendingFlushLocked();
        if (expiry != null) expiry.cancel(false);
        expiry = null;
        queue.confirmTarget(null);
    }

    private void flushStagedLocked() {
        if (!installed || !settings.isNotifyDisconnectStageEnabled()) return;
        if (!watchConnected || !bluetoothEnabled) return;
        WeakReference<Object> ref = receiverRef;
        Object receiver = ref == null ? null : ref.get();
        Method onReceive = receiverOnReceive;
        if (receiver == null || onReceive == null) return;

        List<DisconnectNotificationQueue.DeliveryItem<Bundle>> items =
                queue.snapshotForDelivery(SystemClock.elapsedRealtime(), item ->
                        item.getBoolean(EXTRA_ONLINE_REPLACEMENT, false) && planBurst(item).silence());
        if (items.isEmpty()) return;
        deliverNextLocked(receiver, onReceive, items, 0, 0, true);
    }

    private void deliverNextLocked(
            Object receiver,
            Method onReceive,
            List<DisconnectNotificationQueue.DeliveryItem<Bundle>> items,
            int index,
            int deliveredCount, boolean allowRetry) {
        if (!installed || !settings.isNotifyDisconnectStageEnabled() || index >= items.size()) {
            if (deliveredCount > 0) {
                ProbeLog.info("HEALTH_NOTIFY_DISCONNECT_FLUSHED source=HEALTH");
            }
            return;
        }
        if (!watchConnected || !bluetoothEnabled) {
            // Unsent items remain in the queue even if pendingStep was cancelled before here.
            if (deliveredCount > 0) {
                ProbeLog.info("HEALTH_NOTIFY_DISCONNECT_FLUSHED source=HEALTH");
            }
            return;
        }

        DisconnectNotificationQueue.DeliveryItem<Bundle> item = items.get(index);
        boolean retry = false;
        try {
            Bundle copy = new Bundle(item.payload());
            if (item.forceSilent()) {
                copy.putInt(EXTRA_REMINDER_STATUS, 0);
                copy.putBoolean(HealthSleepDndBridge.EXTRA_WATCHLINK_FORCE_SILENT_STAGED, true);
            }
            var result = queue.submitIfCurrent(item, SystemClock.elapsedRealtime(), () -> {
                if (!confirmConnectedTarget()) return Submission.FAILED;
                if (!removalAllows(copy)) return Submission.GONE;
                // Truly offline replays remain exempt. The final online replacement still
                // respects a live cooldown from another notification that actually went out.
                Plan burst = copy.getBoolean(EXTRA_ONLINE_REPLACEMENT, false) ? applyBurst(copy) : Plan.SKIP;
                copy.remove(EXTRA_ONLINE_REPLACEMENT);
                // Route WeChat on this worker before re-entering the native hook. A forced quiet
                // replay must not enqueue a second asynchronous send with a fresh 60 s lifetime.
                java.util.function.Predicate<Bundle> guard = wechatReplayGuard;
                if (guard == null) {
                    if (copy.getBoolean(HealthWechatTakeover.PROXY, false)) return Submission.GONE;
                } else {
                    boolean wechat = copy.getBoolean(HealthWechatTakeover.PROXY, false)
                            || HealthWechatTakeover.WECHAT.equals(copy.getString("packagename"))
                            || HealthWechatTakeover.WECHAT.equals(copy.getString("data_package_name"));
                    if (wechat && !guard.test(copy)) return Submission.GONE;
                    // WeChat presentation may have run a slow icon/provider lookup on this worker.
                    if (wechat && !confirmConnectedTarget()) return Submission.FAILED;
                }
                if (!installed || !settings.isNotifyDisconnectStageEnabled() || !isWatchConnected())
                    return Submission.FAILED;
                if (!queue.isCurrent(item, SystemClock.elapsedRealtime()) || !removalAllows(copy)) return Submission.GONE;
                Intent replay = new Intent(ACTION_NOTIFICATION_PUSH).putExtras(copy);
                replay.putExtra(EXTRA_WATCHLINK_REPLAY, true);
                Submission submitted = replayNotification(receiver, onReceive, replay);
                if (submitted == Submission.ACCEPTED && !originallySilent(copy))
                    burstThrottle.submitted(burst, SystemClock.elapsedRealtime());
                return submitted;
            });
            if (result == Submission.ACCEPTED) deliveredCount++;
            retry = result == Submission.FAILED && allowRetry && isWatchConnected();
        } catch (Throwable err) {
            ProbeLog.failure("HEALTH_NOTIFY_DISCONNECT_DEGRADED", err);
        }

        // Retry once for a transient receiver failure on a still-live link. Link loss waits for
        // the next connection signal; the same revision and original TTL remain in the queue.
        int nextIndex = retry ? index : index + 1;
        boolean allowNextRetry = !retry;
        int nextDelivered = deliveredCount;
        if (nextIndex < items.size()) {
            synchronized (this) {
                pendingStep = worker.schedule(
                        () -> deliverNextLocked(receiver, onReceive, items, nextIndex, nextDelivered, allowNextRetry),
                        DELIVERY_SPACING_MS,
                        TimeUnit.MILLISECONDS);
            }
        } else if (nextDelivered > 0) {
            ProbeLog.info("HEALTH_NOTIFY_DISCONNECT_FLUSHED source=HEALTH");
        }
    }

    private Submission replayNotification(Object receiver, Method onReceive, Intent intent) {
        DispatchAttempt attempt = new DispatchAttempt(true);
        dispatchAttempt.set(attempt);
        try {
            onReceive.invoke(receiver, app, intent);
            return attempt.result(true);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            ProbeLog.failure("HEALTH_NOTIFY_DISCONNECT_DEGRADED", error);
            return attempt.result(error instanceof InvocationTargetException);
        } finally {
            dispatchAttempt.remove();
        }
    }
}

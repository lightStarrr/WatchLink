package io.github.watchlink.xposed;

import android.app.Notification;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Bundle;
import android.os.Process;
import android.os.SystemClock;
import android.service.notification.StatusBarNotification;
import androidx.annotation.RequiresApi;
import io.github.watchlink.BuildConfig;
import io.github.watchlink.alarm.probe.ProbeLog;
import io.github.watchlink.alarm.probe.DeviceToken;
import io.github.watchlink.notify.NotificationRemovalLedger;
import io.github.watchlink.notify.NotificationDeleteFrame;
import io.github.watchlink.notify.NotificationWireIdentity;
import io.github.watchlink.notify.NotificationRemovalLedger.Identity;
import io.github.watchlink.validation.DailyAlarmWire;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** Native 2/6 deletion fallback, entirely inside Health's retained PhoneService/DaemonService. */
@RequiresApi(34)
final class HealthNotificationRemovalBridge implements AutoCloseable {
    private static final String HEALTH = "com.huawei.health";
    private static final String EVENT = BuildConfig.APPLICATION_ID + ".NOTIFICATION_REMOVAL_EVENT";
    private static final String STAGING_REQUEST = BuildConfig.APPLICATION_ID + ".NOTIFICATION_STAGING_REQUEST";
    static final String STAGING_SETTING = BuildConfig.APPLICATION_ID + ".NOTIFICATION_STAGING_SETTING";
    private static final long FRESH_MS = 15_000;
    private final Context app;
    private final HostSettings settings;
    private final ScheduledExecutorService worker;
    private final HealthCooperativeReadiness readiness;
    private final HealthDisconnectNotificationBridge transport;
    private final NotificationRemovalLedger ledger = new NotificationRemovalLedger();
    private record Command(Identity identity, String target, boolean delete, int type,
                           long sourceGeneration, long submissionRevision) {
        Command(Identity identity, String target, boolean delete, int type) { this(identity, target, delete, type, 0, -1); }
    }
    private final Map<Object, Command> commands = new IdentityHashMap<>();
    private final ThreadLocal<Command> fallback = new ThreadLocal<>();
    private final ThreadLocal<Command> inFlight = new ThreadLocal<>();
    private volatile BroadcastReceiver receiver;
    private ScheduledFuture<?> poll;
    private Method factory, deleteCommand, deleteIdentity, send, dataContent;
    private volatile boolean installed;
    private volatile long responseUntil;
    private final Map<Identity, NotificationWireIdentity> wireIdentities = new java.util.LinkedHashMap<>();
    private String lastCapabilities;

    boolean isAwaitingResponse() { return enabled() && now() < responseUntil; }

    void observeSdkFrame(boolean received, String rawDevice, byte[] frame) {
        if (!isAwaitingResponse() || frame == null || frame.length < 2 || frame[0] != 2 || frame[1] != 6) return;
        // A response has no demonstrated per-notification correlation contract: never call it deletion success.
        execute(() -> {
            try {
                if (!isAwaitingResponse() || rawDevice == null || !Objects.equals(DeviceToken.of(rawDevice), device)) return;
            } catch (Exception invalidDevice) { return; }
            ProbeLog.info("HEALTH_NOTIFY_REMOVAL_WIRE source=PHONE result=" + (received ? "RX_OBSERVED" : "SDK_OUTBOUND"));
        });
    }

    private volatile String device, target;
    private volatile long refreshed;
    private long epoch;
    private volatile long acceptEventsAfter;

    HealthNotificationRemovalBridge(Context app, HostSettings settings, ScheduledExecutorService worker,
                                    HealthCooperativeReadiness readiness, HealthDisconnectNotificationBridge transport) {
        this.app = app; this.settings = settings; this.worker = worker;
        this.readiness = readiness; this.transport = transport;
    }

    // The names changed between 17.0.10.330 and 17.0.11.300. Each operation still has a
    // unique descriptor on the DEX-resolved NotifySendData or the integrated receiver.
    static Method requireUnique(Class<?> owner, int access, Class<?> result, Class<?>... args)
            throws NoSuchMethodException {
        Method method = HostStartupCapture.unique(owner, result, Modifier.isStatic(access), args);
        if (method == null || (method.getModifiers() & access) != access || Modifier.isAbstract(method.getModifiers()))
            throw new NoSuchMethodException("Health notification method missing or ambiguous");
        return method;
    }

    void install(AlarmObserverInstaller installer, HealthSymbolResolver.Symbols symbols) {
        // Daemon removal metadata also cancels local staging. It must not depend on the
        // optional native 2/6 encoder or the remote removal toggle.
        try {
            registerSourceReceiver();
        } catch (RuntimeException unavailable) {
            ProbeLog.failure("HEALTH_NOTIFY_REMOVAL_UNAVAILABLE", unavailable);
            return;
        }
        // Resolve and validate the deletion contract independently of WeChat takeover.
        if (symbols == null || readiness == null || symbols.notifySendDataClass() == null
                || symbols.notifySendDataClass().isEmpty()) {
            ProbeLog.info("HEALTH_NOTIFY_REMOVAL_UNAVAILABLE source=PHONE reason=CONTRACT");
            return;
        }
        try {
            Class<?> owner = installer.target(symbols.notifySendDataClass());
            Class<?> command = installer.target("com.huawei.datatype.DeviceCommand");
            factory = requireUnique(owner, Modifier.PUBLIC | Modifier.STATIC, owner, Context.class);
            dataContent = installer.method(command, "getDataContent", byte[].class, false);
            deleteCommand = requireUnique(owner, Modifier.PUBLIC, command, int.class);
            deleteIdentity = requireUnique(owner, Modifier.PUBLIC, command, Bundle.class, command);
            send = requireUnique(owner, Modifier.PUBLIC, boolean.class, command, int.class);
            Method post = requireUnique(owner, Modifier.PUBLIC, command, Bundle.class, int.class, command);
            Class<?> integrated = installer.target("com.huawei.hwdevice.phoneprocess.receiver.IntegratedServicesReceiver");
            Method nativeMessage = requireUnique(integrated, Modifier.PRIVATE, void.class,
                    Bundle.class, boolean.class, boolean.class);
            Method nativeDelete = requireUnique(integrated, Modifier.PRIVATE, void.class,
                    java.util.List.class, Intent.class);
            // classes2.dex: the public sender selects DeviceInfo, then the private
            // overload submits the command via HwDeviceMgrInterface.
            Class<?> deviceInfo = installer.target("com.huawei.health.devicemgr.business.entity.DeviceInfo");
            Method nativeSend = requireUnique(owner, Modifier.PRIVATE, boolean.class, int.class, command, deviceInfo);
            Method identifyDevice = installer.method(deviceInfo, "getDeviceIdentify", String.class, false);
            installer.intercept("health.notify.removal.post", post, chain -> {
                Object result = chain.proceed();
                if (enabled() && chain.getArg(0) instanceof Bundle bundle) {
                    Identity identity = identity(bundle, (Integer) chain.getArg(1));
                    if (identity != null) {
                        // Phone's native encoder can beat the Daemon broadcast. Invalidate old deletion
                        // leases before the new command is sent, while retaining the last real delivery.
                        ledger.source(identity.key(), identity.id(), identity.postTime(), false, now());
                        remember(result, new Command(identity, null, false, identity.type(), 0,
                                ledger.submissionRevision()));
                    } else ProbeLog.info("HEALTH_NOTIFY_REMOVAL_CAPTURE_SKIPPED source=PHONE reason=MISSING_ID "
                            + sourceApp(bundle.getString("packagename")));
                }
                return result;
            });
            installer.intercept("health.notify.removal.delete_type", deleteCommand, chain -> {
                Object result = chain.proceed();
                String current = freshTarget();
                if (current != null) remember(result, new Command(null, current, true, (Integer) chain.getArg(0)));
                return result;
            });
            installer.intercept("health.notify.removal.delete_identity", deleteIdentity, chain -> {
                Command old = take(chain.getArg(1));
                Object result = chain.proceed();
                if (old != null && chain.getArg(0) instanceof Bundle b) {
                    Identity identity = ledger.nativeIdentity(b.getString("data_extra_noty_key"),
                            b.getString("packagename", ""), b.getInt("data_noty_id"), old.type(), old.target());
                    if (identity != null) remember(result, new Command(identity, old.target(), true, old.type()));
                }
                return result;
            });
            installer.intercept("health.notify.removal.send", send, chain -> {
                Command tracked = take(chain.getArg(0));
                Command requested = fallback.get();
                if (requested != null && (!Objects.equals(requested.target(), freshTarget())
                        || !ledger.canDelete(requested.identity(), requested.sourceGeneration(), requested.target(), now()))) return false;
                if (tracked != null && !tracked.delete() && enabled()
                        && ledger.removed(tracked.identity().key(), tracked.identity().postTime())) return false;
                Command previous = inFlight.get();
                inFlight.set(tracked);
                try {
                    Object result = chain.proceed();
                    if (Boolean.TRUE.equals(result) && tracked != null && tracked.delete()
                            && tracked.identity() != null && Objects.equals(tracked.target(), freshTarget())) {
                        // NotifySendData returns true immediately after void sendDeviceData, before any ACK.
                        if (requested == null) execute(() -> ProbeLog.info("HEALTH_NOTIFY_REMOVAL_NATIVE_SUBMITTED source=PHONE"));
                    }
                    return result;
                } finally {
                    if (previous == null) inFlight.remove(); else inFlight.set(previous);
                }
            });
            installer.intercept("health.notify.removal.native_send", nativeSend, chain -> {
                Command tracked = inFlight.get();
                // Read only this already-selected object's in-memory identity in the callback.
                String rawDevice = null;
                if (enabled() && tracked != null && !tracked.delete() && tracked.identity() != null) {
                    try { rawDevice = (String) identifyDevice.invoke(chain.getArg(2)); }
                    catch (ReflectiveOperationException | RuntimeException error) {
                        ProbeLog.failure("HEALTH_NOTIFY_REMOVAL_CAPTURE_FAILED", error);
                    }
                }
                byte[] payload = null;
                if (rawDevice != null) {
                    byte[] content = (byte[]) dataContent.invoke(chain.getArg(1));
                    if (content != null && content.length <= 8192) payload = content.clone();
                }
                Object result = chain.proceed();
                if (Boolean.TRUE.equals(result) && rawDevice != null && !rawDevice.isEmpty()) {
                    String selected = rawDevice;
                    byte[] snapshot = payload;
                    execute(() -> {
                        NotificationWireIdentity wire = NotificationWireIdentity.posted(snapshot);
                        synchronized (this) {
                            if (enabled() && tracked.submissionRevision() == ledger.submissionRevision() && wire != null) {
                                wireIdentities.put(tracked.identity(), wire);
                                while (wireIdentities.size() > NotificationRemovalLedger.LIMIT)
                                    wireIdentities.remove(wireIdentities.keySet().iterator().next());
                            }
                        }
                        submitted(tracked, selected);
                    });
                }
                return result;
            });
            // Prevent inlining from bypassing the encoder/send observation on warmed host code.
            installer.deoptimize(post);
            installer.deoptimize(deleteIdentity);
            installer.deoptimize(nativeMessage);
            installer.deoptimize(nativeDelete);
            installer.deoptimize(send);
            transport.setRemovalConnectionObserver(this::onConnectionChanged);
            installed = true;
            settings.onNotifyRemovalSyncChanged(value -> {
                // Invalidate synchronously; queued callbacks must not survive a disable/re-enable.
                invalidate();
                execute(this::configure);
            });
            execute(this::configure);
            ProbeLog.info("HEALTH_NOTIFY_REMOVAL_READY source=PHONE");
        } catch (ReflectiveOperationException | RuntimeException | LinkageError err) {
            disableRemoteRemoval();
            ProbeLog.failure("HEALTH_NOTIFY_REMOVAL_UNAVAILABLE", err);
        }
    }

    // The two Health processes use different fallback stores. Either may start or reload first.
    static void requestStagingSetting(Context app) {
        try { DailyAlarmWire.send(app, DailyAlarmWire.route(STAGING_REQUEST, HEALTH)); }
        catch (RuntimeException err) { ProbeLog.failure("HEALTH_NOTIFY_STAGE_SYNC_FAILED", err); }
    }

    static void publishStagingSetting(Context app, HostSettings settings) {
        try {
            DailyAlarmWire.send(app, DailyAlarmWire.route(STAGING_SETTING, HEALTH)
                    .putExtra("enabled", settings.isNotifyDisconnectStageEnabled()));
        } catch (RuntimeException err) { ProbeLog.failure("HEALTH_NOTIFY_STAGE_SYNC_FAILED", err); }
    }

    private void registerSourceReceiver() {
        BroadcastReceiver listener = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                if (intent == null || getSentFromUid() != Process.myUid() || !HEALTH.equals(getSentFromPackage())) return;
                if (STAGING_REQUEST.equals(intent.getAction())) {
                    execute(() -> { if (receiver != null) publishStagingSetting(app, settings); });
                    return;
                }
                if (!EVENT.equals(intent.getAction())
                        || !observeSource(intent.getBooleanExtra("removed", false))) return;
                long elapsed = intent.getLongExtra("elapsed", -1);
                if (elapsed < 0 || now() < elapsed || now() - elapsed >= FRESH_MS) return;
                Intent copy = new Intent(intent);
                execute(() -> source(copy));
            }
        };
        IntentFilter filter = new IntentFilter(EVENT);
        filter.addAction(STAGING_REQUEST);
        app.registerReceiver(listener, filter, Context.RECEIVER_NOT_EXPORTED);
        receiver = listener;
        transport.setRemovalGuard(this::allowBundle);
        execute(() -> { if (receiver != null) publishStagingSetting(app, settings); });
    }

    private boolean enabled() { return installed && settings.isNotifyRemovalSyncEnabled(); }
    private boolean observeSource(boolean removed) {
        return enabled() || (receiver != null && removed && settings.isNotifyDisconnectStageEnabled());
    }
    private static long now() { return SystemClock.elapsedRealtime(); }
    private String freshTarget() {
        return enabled() && refreshed > 0 && now() - refreshed < FRESH_MS && transport.isWatchConnected() ? target : null;
    }
    private synchronized void remember(Object key, Command value) {
        if (key == null) return;
        if (commands.size() >= 128) commands.clear();
        commands.put(key, value);
    }
    private synchronized Command take(Object key) { return commands.remove(key); }
    private synchronized void invalidate() {
        target = null; device = null; refreshed = 0;
        ledger.clear(); commands.clear(); wireIdentities.clear(); responseUntil = 0; epoch++; acceptEventsAfter = now();
    }
    private synchronized void disconnect() {
        target = null; device = null; refreshed = 0;
        ledger.target(null); commands.clear(); wireIdentities.clear(); responseUntil = 0; epoch++;
    }
    void onConnectionChanged(boolean connected) {
        if (!connected) disconnect();
        else execute(this::reconcile);
    }
    private void configure() {
        synchronized (this) {
            if (poll != null) { poll.cancel(false); poll = null; }
        }
        if (!enabled()) return;
        reconcile();
        synchronized (this) {
            if (enabled()) poll = worker.scheduleWithFixedDelay(this::reconcile, 5, 5, TimeUnit.SECONDS);
        }
    }
    private void reconcile() {
        refresh();
        String current = freshTarget();
        if (current == null) return;
        // A source removal that raced temporary catalog unavailability must not
        // be lost forever. Real disconnects have already invalidated its sends.
        for (var pending : ledger.pendingRemovals(current, now()).entrySet()) {
            remove(pending.getKey(), pending.getValue(), current);
        }
    }
    private void refresh() {
        long before;
        synchronized (this) { before = epoch; }
        if (!enabled() || !transport.isWatchConnected()) { disconnect(); return; }
        // Do not hold the hook-side command-map lock while consulting the native catalog.
        String next = readiness.notificationRemovalTarget();
        String capabilities = readiness.notificationRemovalCapabilities();
        if (!Objects.equals(lastCapabilities, capabilities)) {
            lastCapabilities = capabilities;
            ProbeLog.info("HEALTH_NOTIFY_REMOVAL_CAPABILITY source=PHONE " + capabilities);
        }
        synchronized (this) {
            if (before != epoch || !enabled()) return;
            if (!transport.isWatchConnected()) { disconnect(); return; }
            if (next == null) {
                // A temporarily unavailable/ambiguous catalog is not a disconnect.
                // Suspend deletion until it recovers; keep the witnessed deliveries.
                refreshed = 0;
                return;
            }
            if (!next.equals(device)) {
                device = next;
                target = next + ':' + (++epoch);
                ledger.target(target);
            }
            refreshed = now();
        }
    }
    private boolean allowBundle(Bundle bundle) {
        return !observeSource(true) || !ledger.removed(HealthDisconnectNotificationBridge.sourceKey(bundle),
                HealthDisconnectNotificationBridge.postTime(bundle));
    }
    /** Record an actual native submission even when the periodic capability snapshot was stale. */
    private void submitted(Command sent, String rawDevice) {
        try { recordSubmission(sent, DeviceToken.of(rawDevice), 0); }
        catch (Exception error) { ProbeLog.failure("HEALTH_NOTIFY_REMOVAL_CAPTURE_FAILED", error); }
    }

    private void recordSubmission(Command sent, String selected, int retry) {
        if (!enabled() || sent.submissionRevision() != ledger.submissionRevision()) return;
        refresh();
        String current = freshTarget();
        if (current == null) {
            // The first successful native send may race catalog initialization.
            // Only metadata is retained, with the original disconnect/config fence.
            if (retry < 2 && enabled() && sent.submissionRevision() == ledger.submissionRevision()) {
                worker.schedule(() -> recordSubmission(sent, selected, retry + 1), 1_000, TimeUnit.MILLISECONDS);
            } else ProbeLog.info("HEALTH_NOTIFY_REMOVAL_CAPTURE_SKIPPED source=PHONE reason=NO_FRESH_TARGET");
            return;
        }
        if (!Objects.equals(selected, device)
                || !ledger.submitted(sent.identity(), current, sent.submissionRevision(), now())) {
            ProbeLog.info("HEALTH_NOTIFY_REMOVAL_CAPTURE_SKIPPED source=PHONE reason=TARGET_CHANGED");
            return;
        }
        ProbeLog.info("HEALTH_NOTIFY_REMOVAL_CAPTURED source=PHONE " + sourceApp(sent.identity().pkg()));
        long removedGeneration = ledger.removedGeneration(sent.identity().key());
        if (removedGeneration > 0) {
            // Source removal can reach the worker before the successful native send returns.
            remove(sent.identity().key(), removedGeneration, current);
        }
    }

    private static String sourceApp(String pkg) {
        return "source_app=" + (isDingTalk(pkg) ? "DINGTALK" : "OTHER");
    }

    private static boolean isDingTalk(String pkg) {
        return "com.alibaba.android.rimet".equals(pkg) || "com.alibaba.android.rimet.aliding".equals(pkg);
    }

    private void source(Intent intent) {
        boolean removed = intent.getBooleanExtra("removed", false);
        if (!observeSource(removed) || intent.getLongExtra("elapsed", 0) < acceptEventsAfter
                || now() - intent.getLongExtra("elapsed", 0) >= FRESH_MS) return;
        long session = intent.getLongExtra("session", 0);
        if (!ledger.sourceSession(session)) return;
        String key = intent.getStringExtra("key");
        long postTime = intent.getLongExtra("post", 0);
        if (!ledger.source(key, intent.getIntExtra("id", 0), postTime, removed, now()) || !removed) return;
        // The host DELETE omits postTime. Match the daemon's SBN generation even when remote
        // deletion is disabled. Never submit a remote withdrawal on the staging toggle alone.
        transport.cancelStaged(key, postTime);
        if (!enabled()) return;
        String sourceApp = "source_app=" + (intent.getBooleanExtra("dingTalk", false) ? "DINGTALK" : "OTHER");
        ProbeLog.info("HEALTH_NOTIFY_REMOVAL_SOURCE_REMOVED source=PHONE " + sourceApp);
        refresh(); // Notification activity can resume before the periodic worker after deep sleep.
        String current = freshTarget();
        if (current == null) {
            ProbeLog.info("HEALTH_NOTIFY_REMOVAL_SKIPPED source=PHONE reason=NO_FRESH_TARGET " + sourceApp);
            return; // Never queue remote deletion across reconnects.
        }
        if (ledger.pending(key, postTime, current, now()).isEmpty()) {
            ProbeLog.info("HEALTH_NOTIFY_REMOVAL_SKIPPED source=PHONE reason=NO_DELIVERY_RECORD " + sourceApp);
        }
        // Native submission alone does not confirm deletion; perform a precise bounded fallback.
        worker.schedule(() -> remove(key, postTime, current), 200, TimeUnit.MILLISECONDS);
    }
    private void remove(String key, long postTime, String expectedTarget) {
        if (!enabled()) return;
        refresh(); // Native catalog query stays on the worker, never in a hook callback.
        if (!expectedTarget.equals(freshTarget())) return;
        boolean attempted = false;
        for (Identity identity : ledger.pending(key, postTime, expectedTarget, now())) {
            if (!ledger.beginAttempt(identity, postTime, expectedTarget, now())) continue;
            attempted = true;
            try {
                Object sender = factory.invoke(null, app);
                Bundle bundle = new Bundle();
                bundle.putString("packagename", identity.pkg());
                bundle.putString("data_extra_noty_key", identity.key());
                bundle.putInt("data_noty_id", identity.id());
                bundle.putString("data_channel_id", identity.channel());
                bundle.putString("data_category", identity.category());
                fallback.set(new Command(identity, expectedTarget, true, identity.type(), postTime, -1));
                Object command = deleteCommand.invoke(sender, identity.type());
                command = deleteIdentity.invoke(sender, bundle, command);
                if (!ledger.canDelete(identity, postTime, expectedTarget, now())) continue;
                if (command == null || !NotificationDeleteFrame.hasIdentity(
                        (byte[]) dataContent.invoke(command), identity.type())) {
                    ProbeLog.info("HEALTH_NOTIFY_REMOVAL_UNAVAILABLE source=PHONE reason=MISSING_ID");
                    continue;
                }
                NotificationWireIdentity posted;
                synchronized (this) { posted = wireIdentities.get(identity); }
                NotificationWireIdentity deletion = NotificationWireIdentity.deleted((byte[]) dataContent.invoke(command));
                String match = posted == null ? "UNKNOWN" : posted.comparison(deletion);
                ProbeLog.info("HEALTH_NOTIFY_REMOVAL_IDENTITY source=PHONE " + sourceApp(identity.pkg()) + " result=" + match);
                if (posted == null || !posted.matches(deletion)) continue;
                responseUntil = now() + FRESH_MS;
                if (Boolean.TRUE.equals(send.invoke(sender, command, 2))) {
                    ProbeLog.info("HEALTH_NOTIFY_REMOVAL_SUBMITTED source=PHONE " + sourceApp(identity.pkg()));
                } else ProbeLog.info("HEALTH_NOTIFY_REMOVAL_FAILED source=PHONE");
            } catch (ReflectiveOperationException | RuntimeException err) {
                ProbeLog.failure("HEALTH_NOTIFY_REMOVAL_FAILED", err);
            } finally { fallback.remove(); }
        }
        if (attempted && enabled()) {
            // Idempotent key/ID deletion, revalidated against the latest source generation and connection.
            worker.schedule(() -> remove(key, postTime, expectedTarget), 1_000, TimeUnit.MILLISECONDS);
        }
    }
    private static Identity identity(Bundle b, int type) {
        String key = b.getString("data_extra_noty_key", "");
        String pkg = b.getString("packagename", "");
        String category = b.getString("data_category", "");
        long post = b.getLong("data_extra_noty_posttime", 0);
        if (key.isEmpty() || key.length() > 1024 || key.startsWith("watchlink:") || pkg.isEmpty()
                || post <= 0 || !b.containsKey("data_noty_id") || type <= 0 || type >= 128
                || b.getBoolean(HealthWechatTakeover.PROXY, false)
                || "call".equals(category) || "imcall".equals(category) || "alarm".equals(category)
                || b.getBoolean("data_extra_send_call_wechat", false)
                || b.getBoolean("data_extra_send_call_no_wechat", false)) return null;
        return new Identity(key, pkg, b.getInt("data_noty_id"), post, type,
                b.getString("data_channel_id", ""), category);
    }
    private void execute(Runnable runnable) {
        try { worker.execute(runnable); } catch (RuntimeException ignored) {}
    }
    private synchronized void disableRemoteRemoval() {
        installed = false;
        settings.onNotifyRemovalSyncChanged(null);
        if (poll != null) { poll.cancel(false); poll = null; }
        transport.setRemovalConnectionObserver(null);
        invalidate();
    }
    @Override public synchronized void close() {
        disableRemoteRemoval();
        if (receiver != null) {
            try { app.unregisterReceiver(receiver); } catch (RuntimeException ignored) {}
            receiver = null;
        }
        transport.setRemovalGuard(null);
    }

    /** Daemon-side capture: metadata only, registered receivers only, no component/process startup. */
    static final class Capture {
        private final Context app;
        private final HostSettings settings;
        private final ScheduledExecutorService worker;
        private final long session = now();
        private volatile boolean closed;
        Capture(Context app, HostSettings settings, ScheduledExecutorService worker) {
            this.app = app; this.settings = settings; this.worker = worker;
        }
        private boolean observeSource(boolean removed) {
            return !closed && settings.shouldCaptureNotificationEvent(removed);
        }
        void accept(StatusBarNotification sbn, boolean removed) {
            if (!observeSource(removed) || sbn == null
                    || !Process.myUserHandle().equals(sbn.getUser())) return;
            Notification n = sbn.getNotification();
            if (n == null || "call".equals(n.category) || "imcall".equals(n.category)
                    || "alarm".equals(n.category)) return;
            Intent intent = DailyAlarmWire.route(EVENT, HEALTH)
                    .putExtra("session", session).putExtra("elapsed", now())
                    .putExtra("dingTalk", isDingTalk(sbn.getPackageName()))
                    .putExtra("key", sbn.getKey()).putExtra("id", sbn.getId())
                    .putExtra("post", sbn.getPostTime()).putExtra("removed", removed);
            try { worker.execute(() -> {
                if (observeSource(removed)) {
                    try { DailyAlarmWire.send(app, intent); }
                    catch (RuntimeException err) { ProbeLog.failure("HEALTH_NOTIFY_REMOVAL_FAILED", err); }
                }
            }); } catch (RuntimeException ignored) {}
        }
        void close() { closed = true; }
    }
}

package io.github.watchlink.xposed;

import android.app.BackgroundServiceStartNotAllowedException;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.SystemClock;
import androidx.annotation.RequiresApi;
import io.github.watchlink.BuildConfig;
import io.github.watchlink.alarm.probe.ProbeLog;
import io.github.watchlink.alarm.probe.SenderVerifier;
import io.github.watchlink.alarm.probe.TargetProfile;
import io.github.watchlink.live.GameReviveCoordinator;
import io.github.watchlink.live.LiveWindowPayload;
import io.github.watchlink.live.LiveDeliveryRefresh;
import io.github.watchlink.live.LiveWindowTracker;
import io.github.watchlink.live.LiveWindowFlush;
import io.github.watchlink.live.PantanalFluidParser;
import io.github.watchlink.live.LiveWindowWire;
import io.github.watchlink.live.LiveWindowDelivery;
import io.github.watchlink.live.LiveRefreshSession;
import io.github.watchlink.live.LiveRefreshWire;
import io.github.watchlink.live.LivePickupSources;
import io.github.watchlink.live.LiveDeliverySources;
import io.github.watchlink.live.LiveTaskSources;
import java.util.UUID;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import io.github.watchlink.timer.TimerCards;
import io.github.watchlink.validation.DailyAlarmWire;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Huawei Health :PhoneService SmartEdge live-window dispatcher.
 * Receives authenticated live-window updates from Channel B (com.oplus.pantanal.ums) and
 * Channel A (com.huawei.health:DaemonService), deduplicates/throttles, and dispatches via
 * unobfuscated HandleIntentService with automatic in-process HwNotificationLiveMgr (oca) fallback.
 */
@RequiresApi(34)
final class HealthLiveWindowBridge {
    static final String DAEMON_SYNC_ACTION = BuildConfig.APPLICATION_ID + ".live.DAEMON_SYNC_V1";

    private static final String HANDLE_INTENT_SERVICE = "com.huawei.hwdevice.phoneprocess.service.HandleIntentService";
    private static final String ACTION_NOTIFICATION_PUSH = "com.huawei.bone.ACTION_NOTIFICATION_PUSH";
    private static final String EXTRA_LIVE_TYPE = "LIVE_NOTIFICATION_PUSH_TYPE";
    private static final String EXTRA_LIVE_TYPE_VAL = "LIVE_NOTIFICATION_PUSH";
    private static final String EXTRA_LIVE_JSON = "LIVE_NOTIFICATION_PUSH_JSON_STRING";
    private static final String DATA_RECEIVE_CALLBACK = "com.huawei.health.devicemgr.business.callback.DataReceiveCallback";

    private static final String TEST_STABLE_KEY = "watchlink:live-self-test";
    private static final long CLEANUP_INTERVAL_MS = 5 * 60_000L;
    private static final long TEST_UPDATE_DELAY_MS = 6_000L;
    private static final long TEST_CLOSE_DELAY_MS = 14_000L;
    private static final long GAME_DONE_ALERT_CLOSE_MS = 3_500L;

    record StatusSnapshot(
            String watchSupport,
            int activeCount,
            String lastResult,
            String lastSource,
            String dispatchMode,
            String testState) {}

    private final Context app;
    private final HostSettings settings;
    private java.util.function.BooleanSupplier quietMode = () -> false;
    void setQuietMode(java.util.function.BooleanSupplier quiet) { quietMode = quiet; }
    private final ScheduledExecutorService worker;
    private HealthCooperativeReadiness readiness;
    private HealthLiveIconSync iconSync;
    private record PendingLive(Intent intent, String source) {}
    private final StartupEventBuffer<String, PendingLive> startupEvents =
            new StartupEventBuffer<>(64, LiveWindowWire.MAX_AGE_MS);
    private volatile boolean receiving;
    // Only opaque occurrence keys survive a Health restart. A missed CLOSE can then be replayed.
    private final SharedPreferences timerLedger;
    private final io.github.watchlink.live.LiveCardJournal cardJournal;
    private String deliveryDevice;
    private static final String PUBLISHED = "publishedKeys";
    private final LiveWindowTracker tracker = new LiveWindowTracker();
    private final LiveWindowFlush pendingUpdates;
    private final LiveDeliveryRefresh activeDeliveryRefresh;
    private final LiveWindowDelivery delivery = new LiveWindowDelivery();
    private final LivePickupSources pickupSources = new LivePickupSources();
    private final io.github.watchlink.live.LiveObservationOrder observationOrder = new io.github.watchlink.live.LiveObservationOrder();
    private final LiveTaskSources taskSources = new LiveTaskSources();
    private final LiveDeliverySources deliverySources = new LiveDeliverySources();
    private final Map<String, LiveRefreshSession> refreshSessions = new HashMap<>();
    private final Set<String> refreshWaiting = new HashSet<>();
    private ScheduledFuture<?> deliveryFuture;
    private ScheduledFuture<?> refreshFuture;
    private int refreshRound;
    private Boolean watchConnected;
    private long lastReadyRefresh;
    private final GameReviveCoordinator gameRevive = new GameReviveCoordinator();
    private final Map<String, ScheduledFuture<?>> reviveTimers = new HashMap<>();
    private final Map<String, ScheduledFuture<?>> doneCloseTimers = new HashMap<>();
    private final Map<String, io.github.watchlink.live.LiveCardJournal.Card> doneCards = new HashMap<>();
    private record DaemonState(boolean enabled, boolean game, boolean supported,
                               boolean dnd, boolean silent, boolean focus, boolean gameSilent) {}
    private DaemonState lastDaemonState;

    private BroadcastReceiver wireReceiver;
    private HealthLiveAccess liveAccess;
    private Method liveMgrSingleton;
    private Method liveMgrSendJson;
    private boolean handleIntentReady;
    private ScheduledFuture<?> cleanupFuture;
    private ScheduledFuture<?> testUpdateFuture;
    private ScheduledFuture<?> testCloseFuture;
    private LiveWindowPayload activeTestPayload;

    private volatile boolean installed;
    private volatile String lastResult = "NONE";
    private volatile String lastSource = "NONE";
    private volatile String lastDispatchMode = "NONE";
    private volatile String testState = "IDLE";

    HealthLiveWindowBridge(Context app, HostSettings settings, ScheduledExecutorService worker) {
        this.app = app;
        this.settings = settings;
        this.timerLedger = app.getSharedPreferences(BuildConfig.APPLICATION_ID + ".timer_cards", Context.MODE_PRIVATE);
        SharedPreferences cards = app.getSharedPreferences(BuildConfig.APPLICATION_ID + ".live_cards_v1", Context.MODE_PRIVATE);
        this.cardJournal = new io.github.watchlink.live.LiveCardJournal(cards.getStringSet("cards", Set.of()),
                values -> cards.edit().putStringSet("cards", values).commit());
        this.worker = worker;
        this.pendingUpdates = new LiveWindowFlush(tracker, worker, SystemClock::elapsedRealtime, payload -> {
            if (installed) dispatchTracked(payload);
        });
        this.activeDeliveryRefresh = new LiveDeliveryRefresh(worker,
                () -> installed && settings.isLiveWindowEnabled()
                        && !Boolean.FALSE.equals(watchConnected) && tracker.hasActiveDelivery(),
                this::requestSourceRefresh);
    }

    void receiveEarly() {
        BroadcastReceiver r = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                if (!receiving || intent == null) return;
                boolean event = LiveWindowWire.ACTION.equals(intent.getAction());
                if (!event && !LiveRefreshWire.SNAPSHOT.equals(intent.getAction())
                        && !LiveRefreshWire.READY.equals(intent.getAction())) return;
                int uid = getSentFromUid();
                String pkg = getSentFromPackage();
                TargetProfile senderProfile = TargetProfile.fromPackage(pkg);
                if (uid < 0 || (senderProfile != TargetProfile.UMS && senderProfile != TargetProfile.HEALTH && senderProfile != TargetProfile.CLOCK)
                        || (!event && senderProfile == TargetProfile.CLOCK) || intent.getComponent() != null
                        || !TargetProfile.HEALTH.packageName.equals(intent.getPackage())
                        || (intent.getFlags() & Intent.FLAG_RECEIVER_REGISTERED_ONLY) == 0) {
                    return;
                }
                PendingResult pending = goAsync();
                try {
                    worker.execute(() -> {
                        try {
                            if (!receiving || !SenderVerifier.verifyReminderSender(app, senderProfile, uid, pkg)) return;
                            String expectedSource = senderProfile == TargetProfile.CLOCK ? LiveWindowPayload.SOURCE_CLOCK_TIMER
                                    : senderProfile == TargetProfile.UMS
                                    ? LiveWindowPayload.SOURCE_UMS : LiveWindowPayload.SOURCE_DAEMON;
                            if (!event) { handleRefreshMessage(intent, expectedSource); return; }
                            LiveWindowPayload payload = LiveWindowWire.fromIntent(intent, expectedSource);
                            if (HealthLiveHandoff.present(intent)) {
                                LiveAdmission admission = payload != null && LiveWindowPayload.SOURCE_DAEMON.equals(expectedSource)
                                        ? prepareNotificationAdmission(payload) : null;
                                boolean claimed = HealthLiveHandoff.finish(intent, admission != null);
                                if (claimed || installed && payload != null && LiveWindowPayload.SOURCE_DAEMON.equals(expectedSource)) {
                                    // Native fallback takes this source out of the live card immediately.
                                    // Source ordering prevents a late rejection from closing a newer generation.
                                    LiveWindowPayload update = claimed ? payload : payload.withOperation(LiveWindowPayload.OP_CLOSE);
                                    LiveRefreshSession session = refreshSessions.get(expectedSource);
                                    if (session != null) session.changed(update);
                                    handleIncomingLocked(update);
                                }
                                if (!claimed && admission != null && admission.added()) cardJournal.closed(admission.identity());
                                return;
                            }
                            if (payload != null) {
                                LiveRefreshSession session = refreshSessions.get(expectedSource);
                                if (session != null) session.changed(payload);
                                startupEvents.put(payload.source() + ":" + payload.stableKey(),
                                    new PendingLive(new Intent(intent), expectedSource),
                                    intent.getLongExtra(LiveWindowWire.EXTRA_AT, 0L),
                                    intent.getLongExtra(LiveWindowWire.EXTRA_ELAPSED, -1L));
                            }
                        } catch (RuntimeException | LinkageError err) {
                            ProbeLog.failure("HEALTH_LIVE_DISPATCH", err);
                        } finally {
                            pending.finish();
                        }
                    });
                } catch (RuntimeException shuttingDown) {
                    pending.finish();
                }
            }
        };
        wireReceiver = r;
        receiving = true;
        IntentFilter filter = new IntentFilter(LiveWindowWire.ACTION);
        filter.addAction(LiveRefreshWire.SNAPSHOT);
        filter.addAction(LiveRefreshWire.READY);
        app.registerReceiver(r, filter, Context.RECEIVER_EXPORTED);
    }

    void install(AlarmObserverInstaller installer, HealthSymbolResolver.Symbols symbols,
                 HealthCooperativeReadiness readiness) {
        this.readiness = readiness;
        liveAccess = HealthLiveAccess.resolve(installer, symbols);
        handleIntentReady = checkHandleIntentService();
        resolveDirectFallback(installer, symbols);
        iconSync = new HealthLiveIconSync(app, worker, installer, symbols);
        iconSync.enabled(settings.isLiveWindowEnabled());

        settings.onIndependentDeliveryChanged(enabled ->
                worker.execute(() -> onIndependentDeliveryChanged(Boolean.TRUE.equals(enabled))));
        settings.onLiveWindowChanged(enabled -> worker.execute(() -> {
            if (iconSync != null) iconSync.enabled(Boolean.TRUE.equals(enabled));
            syncDaemonFromSettings(Boolean.TRUE.equals(enabled), settings.isGameFlashbackEnabled(),
                    settings.isNotifyMuteDndEnabled(), settings.isNotifySilentPushEnabled(),
                    settings.isNotifySilentFocusEnabled(),
                    settings.isNotifySilentGameEnabled());
            if (!Boolean.TRUE.equals(enabled)) {
                closeGroupLocked(false);
            }
        }));
        settings.onGameFlashbackChanged(enabled -> worker.execute(() -> {
            syncDaemonFromSettings(settings.isLiveWindowEnabled(), Boolean.TRUE.equals(enabled),
                    settings.isNotifyMuteDndEnabled(), settings.isNotifySilentPushEnabled(),
                    settings.isNotifySilentFocusEnabled(),
                    settings.isNotifySilentGameEnabled());
            if (!Boolean.TRUE.equals(enabled)) {
                closeGameFlashbackLocked();
            }
        }));
        settings.onGameFlashbackLeadSecChanged(leadSec -> worker.execute(() -> {
            if (installed && settings.isGameFlashbackEnabled() && leadSec != null) {
                rescheduleGameReviveLocked(leadSec);
            }
        }));
        settings.onNotifyMuteDndChanged(enabled -> worker.execute(() ->
                syncDaemonFromSettings(settings.isLiveWindowEnabled(), settings.isGameFlashbackEnabled(),
                        Boolean.TRUE.equals(enabled), settings.isNotifySilentPushEnabled(),
                        settings.isNotifySilentFocusEnabled(),
                        settings.isNotifySilentGameEnabled())));
        settings.onNotifySilentPushChanged(enabled -> worker.execute(() ->
                syncDaemonFromSettings(settings.isLiveWindowEnabled(), settings.isGameFlashbackEnabled(),
                        settings.isNotifyMuteDndEnabled(), Boolean.TRUE.equals(enabled),
                        settings.isNotifySilentFocusEnabled(),
                        settings.isNotifySilentGameEnabled())));
        settings.onNotifySilentFocusChanged(enabled -> worker.execute(() ->
                syncDaemonFromSettings(settings.isLiveWindowEnabled(), settings.isGameFlashbackEnabled(),
                        settings.isNotifyMuteDndEnabled(), settings.isNotifySilentPushEnabled(),
                        Boolean.TRUE.equals(enabled),
                        settings.isNotifySilentGameEnabled())));
        settings.onNotifySilentGameChanged(enabled -> worker.execute(() ->
                syncDaemonFromSettings(settings.isLiveWindowEnabled(), settings.isGameFlashbackEnabled(),
                        settings.isNotifyMuteDndEnabled(), settings.isNotifySilentPushEnabled(),
                        settings.isNotifySilentFocusEnabled(),
                        Boolean.TRUE.equals(enabled))));

        cleanupFuture = worker.scheduleWithFixedDelay(
                this::expireOrphansLocked, CLEANUP_INTERVAL_MS, CLEANUP_INTERVAL_MS, TimeUnit.MILLISECONDS);
        installed = true;
        worker.execute(this::closeForgottenTimers);
        syncDaemonCurrent();
        ProbeLog.info("HEALTH_LIVE_READY source=HEALTH");
    }

    void startDispatch() {
        startupEvents.attach((key, pending) -> worker.execute(() -> {
            try {
                if (!installed) return;
                // Recheck the original wire time after resolution; never renew freshness.
                LiveWindowPayload payload = LiveWindowWire.fromIntent(pending.intent(), pending.source());
                if (payload != null) handleIncomingLocked(payload);
            } catch (RuntimeException | LinkageError error) {
                ProbeLog.failure("HEALTH_LIVE_DISPATCH", error);
            }
        }), System.currentTimeMillis(), SystemClock.elapsedRealtime());
        pumpDelivery(); // Startup compensation runs even with no current source cards or a disabled toggle.
        requestSourceRefresh();
    }

    boolean isBusy() {
        return activeTestPayload != null
                || gameRevive.hasPendingAlert(SystemClock.elapsedRealtime())
                || startupEvents.pending(System.currentTimeMillis(), SystemClock.elapsedRealtime());
    }

    void onWatchConnectionObserved(boolean connected) {
        if (!installed) return;
        boolean changed = watchConnected == null || watchConnected != connected;
        watchConnected = connected;
        if (changed && iconSync != null) iconSync.reset();
        delivery.connection(connected, SystemClock.elapsedRealtime());
        if (connected) {
            // Capability can change on a watch handover even when connection stays true.
            notifyDaemonState(settings.isLiveWindowEnabled(), settings.isGameFlashbackEnabled(),
                    isWatchCapableOrUnknown(), settings.isNotifyMuteDndEnabled(), settings.isNotifySilentPushEnabled(),
                    settings.isNotifySilentFocusEnabled(), settings.isNotifySilentGameEnabled());
        }
        if (!connected) {
            lastDaemonState = null;
            pickupSources.disconnected(); deliverySources.disconnected(); taskSources.disconnected();
            refreshSessions.clear(); refreshWaiting.clear();
            if (refreshFuture != null) { refreshFuture.cancel(false); refreshFuture = null; }
        } else if (changed) {
            cardJournal.reconnect();
            // Only CLOSE may resume from memory. Opens require a fresh source event/snapshot.
            pumpDelivery();
            requestSourceRefresh();
            if (settings.isTimerEnabled() && settings.isTimerLiveWindowEnabled()) {
                try { DailyAlarmWire.requestTimerCards(app); }
                catch (RuntimeException failure) { ProbeLog.failure("HEALTH_LIVE_REFRESH", failure); }
            }
        }
        scheduleDelivery();
        activeDeliveryRefresh.update();
    }

    private void requestSourceRefresh() {
        if (!installed || !settings.isLiveWindowEnabled() || Boolean.FALSE.equals(watchConnected)) return;
        refreshWaiting.add(LiveWindowPayload.SOURCE_DAEMON);
        refreshWaiting.add(LiveWindowPayload.SOURCE_UMS);
        if (refreshFuture != null && !refreshFuture.isDone()) return;
        refreshRound = 0;
        refreshFuture = worker.schedule(this::refreshSources, 500L, TimeUnit.MILLISECONDS);
    }

    private void refreshSources() {
        refreshFuture = null;
        if (!installed || !settings.isLiveWindowEnabled() || Boolean.FALSE.equals(watchConnected)) return;
        for (String source : Set.copyOf(refreshWaiting)) {
            String token = UUID.randomUUID().toString();
            refreshSessions.put(source, new LiveRefreshSession(token, SystemClock.elapsedRealtime()));
            try {
                LiveRefreshWire.request(app, LiveWindowPayload.SOURCE_UMS.equals(source)
                        ? TargetProfile.UMS.packageName : TargetProfile.HEALTH.packageName, token);
            } catch (RuntimeException err) { ProbeLog.failure("HEALTH_LIVE_REFRESH", err); }
        }
        if (!refreshWaiting.isEmpty() && refreshRound < 3) {
            refreshFuture = worker.schedule(this::refreshSources, 1_000L << refreshRound++, TimeUnit.MILLISECONDS);
        }
    }

    private void handleRefreshMessage(Intent intent, String source) {
        if (!installed || !LiveRefreshWire.fresh(intent)) return;
        long now = SystemClock.elapsedRealtime();
        if (LiveRefreshWire.READY.equals(intent.getAction())) {
            if (LiveWindowPayload.SOURCE_DAEMON.equals(source)) {
                lastDaemonState = null;
                syncDaemonCurrent();
            }
            if (now - lastReadyRefresh >= 2_000L) { lastReadyRefresh = now; syncDaemonCurrent(); requestSourceRefresh(); }
            return;
        }
        LiveRefreshSession session = refreshSessions.get(source);
        if (session == null || !session.accepts(intent.getStringExtra("token"), now)
                || !settings.isLiveWindowEnabled() || Boolean.FALSE.equals(watchConnected)) return;
        LiveRefreshSession.Snapshot snapshot = LiveRefreshWire.decode(intent, source);
        if (snapshot == null) return;
        snapshot = session.collect(snapshot);
        if (snapshot == null) return;
        // Consume the token before processing; repeated replies cannot replay a snapshot.
        refreshSessions.remove(source);
        if (snapshot.complete()) refreshWaiting.remove(source);
        Set<String> present = new HashSet<>(snapshot.retained());
        present.addAll(session.changedKeys());
        // Count parsed cards before policy checks and deduplication, across all pages.
        int deliveryCount = 0;
        for (LiveWindowPayload payload : snapshot.payloads()) {
            present.add(payload.stableKey());
            if (LiveDeliverySources.eligible(payload)) deliveryCount++;
        }
        if (snapshot.complete()) observationOrder.snapshot(source, present, session.started());
        String prefix = LiveWindowPayload.SOURCE_UMS.equals(source) ? "ums:" : "daemon:";
        for (LiveWindowPayload close : tracker.reconcilePrefix(prefix, present, snapshot.complete())) dispatchCard(close);
        for (String key : snapshot.retained()) if (session.untouched(key)) tracker.touch(taskSources.touch(deliverySources.touch(pickupSources.touch(key, now), now), now), now);
        for (LiveWindowPayload payload : snapshot.payloads()) {
            if (session.mayApply(payload)) handleIncomingLocked(payload);
        }
        // Attach replacement aliases before removing missing ones, preserving a task across key changes.
        for (LiveWindowPayload change : pickupSources.reconcile(prefix, present, snapshot.complete()))
            handleCanonicalIncomingLocked(change);
        for (LiveWindowPayload change : taskSources.reconcile(prefix, present, snapshot.complete()))
            handleCanonicalIncomingLocked(change);
        for (LiveWindowPayload change : deliverySources.reconcile(prefix, present, snapshot.complete()))
            handleCanonicalIncomingLocked(change);
        pendingUpdates.schedule();
        activeDeliveryRefresh.update();
        ProbeLog.info("HEALTH_LIVE_SNAPSHOT source=" + source + " complete=" + snapshot.complete()
                + " count=" + snapshot.payloads().size() + " delivery_count=" + deliveryCount);
    }

    private static boolean reliableCard(LiveWindowPayload p) {
        return !p.isGameFlashback() && (LiveWindowPayload.SOURCE_UMS.equals(p.source())
                || LiveWindowPayload.SOURCE_DAEMON.equals(p.source()));
    }

    private void scheduleDelivery() {
        if (deliveryFuture != null) { deliveryFuture.cancel(false); deliveryFuture = null; }
        if (!installed) return;
        long now = SystemClock.elapsedRealtime();
        String target = readiness == null ? null : readiness.connectedToken();
        long delay = delivery.nextDelay(now);
        long recoveryDelay = cardJournal.nextDelay(target, now);
        if (recoveryDelay >= 0) delay = recoveryDelay;
        // Unknown/ambiguous routing must never spin a ready queue or close another watch's card.
        if ((target == null || "UNSUPPORTED".equals(readWatchSupport()))
                && (delay >= 0 || cardJournal.size() > 0)) delay = 30_000L;
        if (delay >= 0) deliveryFuture = worker.schedule(this::pumpDelivery, delay, TimeUnit.MILLISECONDS);
    }

    private void pumpDelivery() {
        if (!installed) return;
        long now = SystemClock.elapsedRealtime();
        String support = readWatchSupport();
        if ("WATCH_DISCONNECTED".equals(support)) {
            onWatchConnectionObserved(false);
            return;
        }
        String target = readiness == null ? null : readiness.connectedToken();
        if (target == null || "UNSUPPORTED".equals(support)) { scheduleDelivery(); return; }
        if (deliveryDevice != null && !deliveryDevice.equals(target)) {
            cardJournal.requireRecovery(deliveryDevice);
            // A queued close belongs to the old watch. Its durable identity will follow that watch.
            delivery.clear();
            tracker.closeSourceGroup(false);
            pickupSources.clear(); deliverySources.clear(); taskSources.clear();
            requestSourceRefresh();
        }
        deliveryDevice = target;
        if (!recoverCards(target, now)) { scheduleDelivery(); return; }
        for (LiveWindowDelivery.Attempt attempt : delivery.due(now)) {
            if (attempt.payload().operation() != LiveWindowPayload.OP_CLOSE
                    && (!settings.isLiveWindowEnabled() || !accessAllowed(attempt.payload()))) {
                tracker.onRemove(attempt.key());
                delivery.offer(attempt.payload().withOperation(LiveWindowPayload.OP_CLOSE), now);
                continue;
            }
            // A queued retry or throttled update can outlive the original quiet-mode check.
            // Hold it until a fresh observation. Removals must still get through.
            if (attempt.payload().operation() != LiveWindowPayload.OP_CLOSE
                    && LiveWindowPayload.SOURCE_UMS.equals(attempt.payload().source())
                    && heldForQuiet(attempt.payload())) {
                delivery.requireConfirmation(attempt.key());
                continue;
            }
            var identity = io.github.watchlink.live.LiveCardJournal.Card.of(target, attempt.payload());
            boolean closing = attempt.payload().operation() == LiveWindowPayload.OP_CLOSE;
            // Persist before submitting: a crash after send still leaves the close identity on disk.
            boolean prepared = closing || cardJournal.beforeOpen(identity);
            String mode = prepared ? dispatchJson(attempt.payload().toSmartEdgeJson()) : "JOURNAL_BLOCKED";
            boolean submitted = isDispatchSuccess(mode);
            if (submitted && closing) cardJournal.closed(identity);
            if (submitted && iconSync != null) iconSync.submitted(attempt.payload());
            delivery.complete(attempt, submitted, SystemClock.elapsedRealtime());
            lastDispatchMode = mode;
            lastSource = attempt.payload().source();
            lastResult = submitted ? "SUBMITTED" : "PENDING_RETRY";
            ProbeLog.info("HEALTH_LIVE_SUBMISSION source=" + lastSource
                    + " live_event=" + attempt.payload().eventType()
                    + " live_op=" + LiveWindowPayload.opName(attempt.payload().operation())
                    + " result=" + lastResult + " mode=" + mode);
        }
        for (LiveWindowDelivery.Attempt close : delivery.exhaustedClosures()) {
            var identity = io.github.watchlink.live.LiveCardJournal.Card.of(target, close.payload());
            if (cardJournal.requireClose(identity)) delivery.complete(close, true, now);
        }
        scheduleDelivery();
    }

    private boolean recoverCards(String target, long now) {
        return cardJournal.recover(target, now, card -> {
            boolean sent = isDispatchSuccess(dispatchJson(card.closeJson()));
            ProbeLog.info("HEALTH_LIVE_RECOVERY result=" + (sent ? "SUBMITTED" : "PENDING_RETRY"));
            return sent;
        });
    }

    void onSettingsFallbackChanged(boolean enabled) {
        if (iconSync != null) iconSync.enabled(enabled);
        syncDaemonFromSettings(enabled, settings.isGameFlashbackEnabled(),
                settings.isNotifyMuteDndEnabled(), settings.isNotifySilentPushEnabled(),
                settings.isNotifySilentFocusEnabled(),
                settings.isNotifySilentGameEnabled());
        if (!enabled) {
            closeGroupLocked(false);
        }
    }

    void onGameFlashbackFallbackChanged(boolean enabled) {
        syncDaemonFromSettings(settings.isLiveWindowEnabled(), enabled,
                settings.isNotifyMuteDndEnabled(), settings.isNotifySilentPushEnabled(),
                settings.isNotifySilentFocusEnabled(),
                settings.isNotifySilentGameEnabled());
        if (!enabled) {
            closeGameFlashbackLocked();
        }
    }

    void onNotifyMuteDndFallbackChanged(boolean enabled) {
        syncDaemonFromSettings(settings.isLiveWindowEnabled(), settings.isGameFlashbackEnabled(),
                enabled, settings.isNotifySilentPushEnabled(),
                settings.isNotifySilentFocusEnabled(),
                settings.isNotifySilentGameEnabled());
    }

    void onNotifySilentPushFallbackChanged(boolean enabled) {
        syncDaemonFromSettings(settings.isLiveWindowEnabled(), settings.isGameFlashbackEnabled(),
                settings.isNotifyMuteDndEnabled(), enabled,
                settings.isNotifySilentFocusEnabled(),
                settings.isNotifySilentGameEnabled());
    }


    void onNotifySilentFocusFallbackChanged(boolean enabled) {
        syncDaemonFromSettings(settings.isLiveWindowEnabled(), settings.isGameFlashbackEnabled(),
                settings.isNotifyMuteDndEnabled(), settings.isNotifySilentPushEnabled(),
                enabled,
                settings.isNotifySilentGameEnabled());
    }

    void onNotifySilentGameFallbackChanged(boolean enabled) {
        syncDaemonFromSettings(settings.isLiveWindowEnabled(), settings.isGameFlashbackEnabled(),
                settings.isNotifyMuteDndEnabled(), settings.isNotifySilentPushEnabled(),
                settings.isNotifySilentFocusEnabled(),
                enabled);
    }

    void onGameFlashbackLeadSecChanged(int leadSec) {
        if (installed && settings.isGameFlashbackEnabled()) {
            rescheduleGameReviveLocked(leadSec);
        }
    }

    void close() {
        installed = false;
        if (iconSync != null) iconSync.close();
        receiving = false;
        startupEvents.close();
        pendingUpdates.close();
        activeDeliveryRefresh.close();
        if (deliveryFuture != null) deliveryFuture.cancel(false);
        if (refreshFuture != null) refreshFuture.cancel(false);
        observationOrder.clear(); delivery.clear(); pickupSources.clear(); deliverySources.clear(); taskSources.clear(); refreshSessions.clear(); refreshWaiting.clear();
        settings.onLiveWindowChanged(null);
        settings.onIndependentDeliveryChanged(null);
        settings.onGameFlashbackChanged(null);
        settings.onGameFlashbackLeadSecChanged(null);
        settings.onNotifyMuteDndChanged(null);
        settings.onNotifySilentPushChanged(null);
        settings.onNotifySilentFocusChanged(null);
        settings.onNotifySilentGameChanged(null);
        cancelTestFutures();
        cancelAllReviveTimersLocked();
        gameRevive.clear();
        activeTestPayload = null;
        if (cleanupFuture != null) {
            cleanupFuture.cancel(false);
            cleanupFuture = null;
        }
        if (wireReceiver != null) {
            try { app.unregisterReceiver(wireReceiver); } catch (RuntimeException ignored) {}
            wireReceiver = null;
        }
    }

    StatusSnapshot statusSnapshot() {
        String support = readWatchSupport();
        return new StatusSnapshot(support, tracker.activeCount(), lastResult, lastSource, lastDispatchMode, testState);
    }

    void startLiveTest() {
        cancelTestFutures();
        String support = readWatchSupport();
        if ("WATCH_DISCONNECTED".equals(support) || "UNSUPPORTED".equals(support)) {
            testState = "WATCH_UNAVAILABLE";
            lastResult = "WATCH_DISCONNECTED".equals(support) ? "WATCH_DISCONNECTED" : "UNSUPPORTED_WATCH";
            lastSource = LiveWindowPayload.SOURCE_TEST;
            ProbeLog.info("HEALTH_LIVE_TEST source=TEST result=WATCH_UNAVAILABLE");
            return;
        }

        LiveWindowPayload open = new LiveWindowPayload(
                LiveWindowPayload.SOURCE_TEST,
                TEST_STABLE_KEY,
                BuildConfig.APPLICATION_ID,
                "WatchLink 实况测试",
                "模拟骑手正在配送，预计10分钟（测试）",
                "模拟配送",
                "预计10分钟",
                LiveWindowPayload.EVENT_DELIVERY,
                35,
                LiveWindowPayload.OP_CREATE);

        String mode = dispatchJson(open.toSmartEdgeJson());
        lastDispatchMode = mode;
        lastSource = LiveWindowPayload.SOURCE_TEST;
        if (!isDispatchSuccess(mode)) {
            testState = "FAILED";
            lastResult = "BG_RESTRICTED".equals(mode) ? "BG_RESTRICTED" : "FAILED";
            ProbeLog.info("HEALTH_LIVE_TEST source=TEST result=FAILED");
            return;
        }

        activeTestPayload = open;
        testState = "OPENED";
        lastResult = "OPENED";
        ProbeLog.info("HEALTH_LIVE_TEST source=TEST live_op=CREATE mode=" + mode);

        testUpdateFuture = worker.schedule(() -> {
            if (!installed || activeTestPayload == null) return;
            LiveWindowPayload update = new LiveWindowPayload(
                    LiveWindowPayload.SOURCE_TEST,
                    TEST_STABLE_KEY,
                    BuildConfig.APPLICATION_ID,
                    "WatchLink 实况测试",
                    "模拟骑手即将到达，预计2分钟（测试）",
                    "模拟配送",
                    "预计2分钟",
                    LiveWindowPayload.EVENT_DELIVERY,
                    80,
                    LiveWindowPayload.OP_UPDATE);
            String updMode = dispatchJson(update.toSmartEdgeJson());
            lastDispatchMode = updMode;
            if (isDispatchSuccess(updMode)) {
                activeTestPayload = update;
                testState = "UPDATED";
                lastResult = "UPDATED";
                ProbeLog.info("HEALTH_LIVE_TEST source=TEST live_op=UPDATE mode=" + updMode);
            } else {
                lastResult = testState = "FAILED";
            }
        }, TEST_UPDATE_DELAY_MS, TimeUnit.MILLISECONDS);

        testCloseFuture = worker.schedule(() -> {
            if (!installed || activeTestPayload == null) return;
            finishLiveTestLocked();
        }, TEST_CLOSE_DELAY_MS, TimeUnit.MILLISECONDS);
    }

    void cancelLiveTest() {
        cancelTestFutures();
        if (activeTestPayload != null) {
            finishLiveTestLocked();
        } else {
            testState = "IDLE";
        }
    }

    private void finishLiveTestLocked() {
        LiveWindowPayload current = activeTestPayload;
        activeTestPayload = null;
        if (current != null) {
            String mode = dispatchJson(current.withOperation(LiveWindowPayload.OP_CLOSE).toSmartEdgeJson());
            lastDispatchMode = mode;
            if (!isDispatchSuccess(mode) || "FAILED".equals(testState)) {
                lastResult = testState = "FAILED";
                return;
            }
        }
        testState = "CLOSED";
        lastResult = "CLOSED";
        lastSource = LiveWindowPayload.SOURCE_TEST;
        ProbeLog.info("HEALTH_LIVE_TEST source=TEST live_op=CLOSE result=CLOSED");
    }

    private void cancelTestFutures() {
        if (testUpdateFuture != null) {
            testUpdateFuture.cancel(false);
            testUpdateFuture = null;
        }
        if (testCloseFuture != null) {
            testCloseFuture.cancel(false);
            testCloseFuture = null;
        }
    }

    private void onIndependentDeliveryChanged(boolean enabled) {
        if (!installed || !settings.isLiveWindowEnabled()) return;
        if (!enabled) {
            // Only re-check affected packages once on this worker, including the displayed
            // card when the latest capture is still throttled or the watch disconnected.
            record Publisher(String pkg, String origin) {}
            Map<Publisher, Boolean> decisions = new HashMap<>();
            java.util.function.Predicate<LiveWindowPayload> revoked = p -> HealthLiveAccess.independentCandidate(p)
                    && decisions.computeIfAbsent(new Publisher(p.packageName(), p.originPackage()),
                            ignored -> liveAccess == null || liveAccess.evaluate(p) != HealthLiveAccess.Decision.ALLOWED);
            deliverySources.forgetRevoked(revoked);
            for (LiveWindowPayload close : tracker.closeMatching(revoked)) dispatchCard(close);
            pendingUpdates.schedule();
            activeDeliveryRefresh.update();
        }
        requestSourceRefresh();
    }

    private HealthLiveAccess.Decision decision(LiveWindowPayload card) {
        return liveAccess == null ? HealthLiveAccess.Decision.ACCESS_UNAVAILABLE
                : liveAccess.evaluate(card, LiveWindowPayload.SOURCE_UMS.equals(card.source())
                        && settings.isIndependentDeliveryEnabled());
    }

    private boolean accessAllowed(LiveWindowPayload card) {
        HealthLiveAccess.Decision result = decision(card);
        if (result == HealthLiveAccess.Decision.ALLOWED) return true;
        logLiveSkip(card, result.name());
        return false;
    }

    private boolean heldForQuiet(LiveWindowPayload card) {
        if (!quietMode.getAsBoolean()) return false;
        logLiveSkip(card, "QUIET");
        return true;
    }

    private void logLiveSkip(LiveWindowPayload card, String reason) {
        lastResult = reason;
        lastSource = card.source();
        lastDispatchMode = "NONE";
        // Fixed categories allow ProbeLog to fold repeats across orders for two minutes.
        ProbeLog.info("HEALTH_LIVE_SKIPPED source=" + card.source()
                + " live_event=" + card.eventType() + " reason=" + reason);
    }

    private record LiveAdmission(io.github.watchlink.live.LiveCardJournal.Card identity, boolean added) {}
    private LiveAdmission prepareNotificationAdmission(LiveWindowPayload p) {
        if (!installed || !settings.isLiveWindowEnabled() || heldForQuiet(p) || p.isGameFlashback()
                || p.operation() == LiveWindowPayload.OP_CLOSE || !observationOrder.isCurrent(p)) return null;
        if (!accessAllowed(p)) return null;
        String support = readWatchSupport();
        if ("WATCH_DISCONNECTED".equals(support) || "UNSUPPORTED".equals(support)) return null;
        pumpDelivery(); // Establish target routing before accepting ownership of this notification.
        String target = readiness == null ? null : readiness.connectedToken();
        if (target == null || !recoverCards(target, SystemClock.elapsedRealtime())) { scheduleDelivery(); return null; }
        String key = LiveDeliverySources.eligible(p) ? LiveDeliverySources.keyFor(p)
                : LivePickupSources.eligible(p) ? LivePickupSources.keyFor(p)
                : LiveTaskSources.eligible(p) ? LiveTaskSources.keyFor(p) : p.stableKey();
        boolean aliasCapacity = LiveDeliverySources.eligible(p) ? deliverySources.canTrack(p.stableKey())
                : LivePickupSources.eligible(p) ? pickupSources.canTrack(p.stableKey())
                : !LiveTaskSources.eligible(p) || taskSources.canTrack(p.stableKey());
        // Reserve a card plus the two possible old-package retirement entries before claiming.
        if (!aliasCapacity || !tracker.isActive(key) && tracker.activeCount() >= LiveWindowTracker.MAX_ACTIVE
                || !delivery.canAdmit(key, 3, SystemClock.elapsedRealtime())) return null;
        var identity = io.github.watchlink.live.LiveCardJournal.Card.of(target, p.withStableKey(key));
        boolean added = !cardJournal.contains(identity);
        return cardJournal.beforeOpen(identity) ? new LiveAdmission(identity, added) : null;
    }

    private void handleIncomingLocked(LiveWindowPayload incoming) {
        if (incoming.operation() != LiveWindowPayload.OP_CLOSE && !incoming.isGameFlashback()
                && "UMS".equals(incoming.source()) && heldForQuiet(incoming)) return;
        if (!observationOrder.accept(incoming)) return;
        try {
            var result = incoming.operation() != LiveWindowPayload.OP_CLOSE && reliableCard(incoming)
                    ? decision(incoming) : HealthLiveAccess.Decision.ALLOWED;
            if (result == HealthLiveAccess.Decision.ALLOWED) {
                handleSourceIncomingLocked(incoming);
            } else {
                // A synthetic close must not hide the rejection from the diagnostics screen.
                handleSourceIncomingLocked(incoming.withOperation(LiveWindowPayload.OP_CLOSE));
                logLiveSkip(incoming, result.name());
            }
        } finally {
            activeDeliveryRefresh.update();
        }
    }

    private void retireDeliveryCard(LiveWindowPayload card) {
        delivery.offerRetirement(card, SystemClock.elapsedRealtime());
        pumpDelivery();
    }

    private void handleSourceIncomingLocked(LiveWindowPayload incoming) {
        if (incoming.operation() != LiveWindowPayload.OP_CLOSE) {
            // A notification/source key can be reused for a different business kind.
            if (taskSources.contains(incoming.stableKey()) && !LiveTaskSources.eligible(incoming))
                for (LiveWindowPayload close : taskSources.remove(incoming.stableKey())) handleCanonicalIncomingLocked(close);
            if (deliverySources.contains(incoming.stableKey()) && !LiveDeliverySources.eligible(incoming))
                for (LiveWindowPayload close : deliverySources.remove(incoming.stableKey())) handleCanonicalIncomingLocked(close);
            if (pickupSources.contains(incoming.stableKey()) && !LivePickupSources.eligible(incoming))
                for (LiveWindowPayload close : pickupSources.remove(incoming.stableKey())) handleCanonicalIncomingLocked(close);
        }
        if (incoming.operation() == LiveWindowPayload.OP_CLOSE && taskSources.contains(incoming.stableKey())) {
            for (LiveWindowPayload change : taskSources.remove(incoming.stableKey())) handleCanonicalIncomingLocked(change);
            return;
        }
        if (incoming.operation() != LiveWindowPayload.OP_CLOSE && settings.isLiveWindowEnabled()
                && !PantanalFluidParser.isExcludedPackage(incoming.packageName())
                && (LiveTaskSources.eligible(incoming) || taskSources.contains(incoming.stableKey()))) {
            if (!taskSources.contains(incoming.stableKey())) {
                LiveWindowPayload previous = tracker.onRemove(incoming.stableKey());
                retireDeliveryCard(previous != null ? previous : incoming);
            }
            for (LiveWindowPayload change : taskSources.upsert(incoming, SystemClock.elapsedRealtime())) handleCanonicalIncomingLocked(change);
            return;
        }
        if (incoming.operation() == LiveWindowPayload.OP_CLOSE && deliverySources.contains(incoming.stableKey())) {
            for (LiveWindowPayload change : deliverySources.remove(incoming.stableKey())) handleCanonicalIncomingLocked(change);
            return;
        }
        if (incoming.operation() != LiveWindowPayload.OP_CLOSE && settings.isLiveWindowEnabled()
                && !PantanalFluidParser.isExcludedPackage(incoming.packageName())
                && (LiveDeliverySources.eligible(incoming) || deliverySources.contains(incoming.stableKey()))) {
            if (!deliverySources.contains(incoming.stableKey())) {
                // Retire only the exact legacy source ID reconstructed from this authenticated capture.
                LiveWindowPayload previous = tracker.onRemove(incoming.stableKey());
                retireDeliveryCard(previous != null ? previous : incoming);
                if (previous == null && !incoming.originPackage().equals(incoming.packageName())) {
                    retireDeliveryCard(incoming.withPackageName(incoming.originPackage()));
                }
            }
            for (LiveWindowPayload change : deliverySources.upsert(incoming, SystemClock.elapsedRealtime()))
                handleCanonicalIncomingLocked(change);
            ProbeLog.info("HEALTH_LIVE_DELIVERY_SOURCE source=" + incoming.source() + " result=CORRELATED");
            return;
        }
        if (incoming.operation() == LiveWindowPayload.OP_CLOSE && pickupSources.contains(incoming.stableKey())) {
            for (LiveWindowPayload change : pickupSources.remove(incoming.stableKey())) handleCanonicalIncomingLocked(change);
            return;
        }
        if (incoming.operation() != LiveWindowPayload.OP_CLOSE && settings.isLiveWindowEnabled()
                && !PantanalFluidParser.isExcludedPackage(incoming.packageName())
                && (LivePickupSources.eligible(incoming) || pickupSources.contains(incoming.stableKey()))) {
            // Retire the exact legacy source-key ID, including cards left by a previous host process.
            // Only IDs reconstructed from a current authenticated source are addressed.
            if (!pickupSources.contains(incoming.stableKey()) && LivePickupSources.eligible(incoming)
                    && !incoming.stableKey().equals(LivePickupSources.keyFor(incoming))) {
                LiveWindowPayload previous = tracker.onRemove(incoming.stableKey());
                dispatchCard(previous != null ? previous : incoming.withOperation(LiveWindowPayload.OP_CLOSE));
            }
            int before = pickupSources.groupCount();
            for (LiveWindowPayload change : pickupSources.upsert(incoming, SystemClock.elapsedRealtime()))
                handleCanonicalIncomingLocked(change);
            ProbeLog.info("HEALTH_LIVE_PICKUP source=" + incoming.source()
                    + " result=" + (pickupSources.groupCount() > before ? "TRACKED" : "CORRELATED"));
            return;
        }
        handleCanonicalIncomingLocked(incoming);
    }

    private void handleCanonicalIncomingLocked(LiveWindowPayload incoming) {
        boolean timer = LiveWindowPayload.SOURCE_CLOCK_TIMER.equals(incoming.source());
        boolean gameFlashback = incoming.isGameFlashback();
        boolean featureEnabled = timer
                ? (settings.isTimerEnabled() && settings.isTimerLiveWindowEnabled())
                : (gameFlashback ? settings.isGameFlashbackEnabled() : settings.isLiveWindowEnabled());
        if (incoming.operation() != LiveWindowPayload.OP_CLOSE
                && PantanalFluidParser.isExcludedPackage(incoming.packageName())) {
            for (LiveWindowPayload close : tracker.closePackage(incoming.packageName())) dispatchCard(close);
            pendingUpdates.schedule();
            lastResult = "EXCLUDED_SOURCE";
            lastSource = incoming.source();
            return;
        }
        if (incoming.operation() != LiveWindowPayload.OP_CLOSE && !featureEnabled) {
            lastResult = "DISABLED";
            lastSource = incoming.source();
            return;
        }
        if (incoming.operation() == LiveWindowPayload.OP_CLOSE) {
            LiveWindowPayload closed = tracker.onRemove(incoming.stableKey());
            pendingUpdates.schedule();
            if (gameFlashback) {
                cancelReviveTimerLocked(incoming.stableKey());
                GameReviveCoordinator.AlertAction edgeAlert = gameRevive.onRemove(
                        incoming.stableKey(), SystemClock.elapsedRealtime(), settings.gameFlashbackLeadSec());
                if (closed != null) {
                    String mode = dispatchCard(closed);
                    lastDispatchMode = mode;
                    lastSource = closed.source();
                    lastResult = isDispatchSuccess(mode) ? "CLOSED" : ("BG_RESTRICTED".equals(mode) ? "BG_RESTRICTED" : "FAILED");
                    ProbeLog.info("HEALTH_LIVE_DISPATCH source=" + closed.source() + " live_op=CLOSE mode=" + mode);
                }
                if (edgeAlert != null && settings.isGameFlashbackEnabled()) {
                    fireGameReviveAlertLocked(edgeAlert, closed != null ? closed.source() : incoming.source(), true);
                }
                return;
            }
            if (closed == null) {
                if (reliableCard(incoming) && delivery.pending(incoming.stableKey())) {
                    dispatchCard(incoming);
                    return;
                }
                if (!timer || !publishedTimerKeys().contains(incoming.stableKey())) return;
                closed = TimerCards.close(incoming.stableKey());
            }
            String mode = dispatchCard(closed);
            lastDispatchMode = mode;
            lastSource = closed.source();
            lastResult = reliableCard(closed) ? mode
                    : isDispatchSuccess(mode) ? "CLOSED" : ("BG_RESTRICTED".equals(mode) ? "BG_RESTRICTED" : "FAILED");
            ProbeLog.info("HEALTH_LIVE_DISPATCH source=" + closed.source() + " live_op=CLOSE mode=" + mode);
            return;
        }

        String support = readWatchSupport();
        boolean supported = !"UNSUPPORTED".equals(support);
        if (!timer) {
            notifyDaemonState(settings.isLiveWindowEnabled(), settings.isGameFlashbackEnabled(),
                    supported, settings.isNotifyMuteDndEnabled(), settings.isNotifySilentPushEnabled(),
                    settings.isNotifySilentFocusEnabled(),
                    settings.isNotifySilentGameEnabled());
        }
        if ("WATCH_DISCONNECTED".equals(support)) {
            onWatchConnectionObserved(false);
            if (reliableCard(incoming)) {
                // A disconnect can race handoff admission. Keep ownership, but require a fresh
                // source confirmation on reconnect before replaying the queued open.
                delivery.offer(incoming, SystemClock.elapsedRealtime());
                delivery.requireConfirmation(incoming.stableKey());
            }
            lastResult = "WATCH_DISCONNECTED";
            lastSource = incoming.source();
            return;
        }
        if (!supported) {
            lastResult = "UNSUPPORTED_WATCH";
            lastSource = incoming.source();
            return;
        }

        // Delivery notifications and Fluid Cloud can have different update cadences and orders.
        // An old notification must not veto the entire app's current Fluid Cloud stream.
        if (tracker.suppressOtherSource(incoming)) {
            return;
        }
        long nowElapsed = SystemClock.elapsedRealtime();
        if (reliableCard(incoming)) {
            if (Boolean.FALSE.equals(watchConnected)) onWatchConnectionObserved(true);
            delivery.confirm(incoming, nowElapsed);
        }
        LiveWindowPayload toSend = tracker.onUpsert(incoming, nowElapsed);
        pendingUpdates.schedule();
        if (toSend != null && !dispatchTracked(toSend)) return;
        if (toSend == null && reliableCard(incoming)) pumpDelivery();
        if (gameFlashback) {
            GameReviveCoordinator.UpsertPlan plan = gameRevive.onUpsert(
                    incoming, nowElapsed, settings.gameFlashbackLeadSec());
            applyRevivePlanLocked(incoming.stableKey(), incoming.source(), plan, nowElapsed);
        }
    }

    private boolean dispatchTracked(LiveWindowPayload toSend) {
        String mode = dispatchCard(toSend);
        if (reliableCard(toSend)) {
            lastResult = "SUBMITTED".equals(mode) ? "SUBMITTED" : mode;
            lastSource = toSend.source();
            return true;
        }
        lastDispatchMode = mode;
        lastSource = toSend.source();
        if (isDispatchSuccess(mode)) {
            lastResult = toSend.operation() == LiveWindowPayload.OP_CREATE ? "OPENED" : "UPDATED";
            ProbeLog.info("HEALTH_LIVE_DISPATCH source=" + toSend.source()
                    + " live_op=" + LiveWindowPayload.opName(toSend.operation())
                    + " live_event=" + toSend.eventType()
                    + " mode=" + mode);
        } else {
            if (toSend.operation() == LiveWindowPayload.OP_CREATE) {
                tracker.onRemove(toSend.stableKey());
            }
            lastResult = "BG_RESTRICTED".equals(mode) ? "BG_RESTRICTED" : "FAILED";
            ProbeLog.info("HEALTH_LIVE_DISPATCH source=" + toSend.source() + " result=" + lastResult);
            return false;
        }
        return true;
    }

    void closeGroupLocked(boolean timers) {
        if (!timers) { pickupSources.clear(); deliverySources.clear(); taskSources.clear(); }
        List<LiveWindowPayload> closures = tracker.closeSourceGroup(timers);
        activeDeliveryRefresh.update();
        for (LiveWindowPayload close : closures) {
            String mode = dispatchCard(close);
            lastDispatchMode = mode;
        }
        if (!closures.isEmpty()) {
            lastResult = "DISABLED";
        }
    }

    void closeGameFlashbackLocked() {
        cancelAllReviveTimersLocked();
        gameRevive.clear();
        List<LiveWindowPayload> closures = tracker.closeGameFlashback();
        for (LiveWindowPayload close : closures) {
            String mode = dispatchCard(close);
            lastDispatchMode = mode;
        }
        if (!closures.isEmpty()) {
            lastResult = "DISABLED";
        }
    }

    private void rescheduleGameReviveLocked(int leadSec) {
        long nowElapsed = SystemClock.elapsedRealtime();
        Map<String, GameReviveCoordinator.UpsertPlan> plans = gameRevive.onLeadSecChanged(nowElapsed, leadSec);
        for (Map.Entry<String, GameReviveCoordinator.UpsertPlan> entry : plans.entrySet()) {
            applyRevivePlanLocked(entry.getKey(), LiveWindowPayload.SOURCE_UMS, entry.getValue(), nowElapsed);
        }
    }

    private void applyRevivePlanLocked(
            String stableKey, String source, GameReviveCoordinator.UpsertPlan plan, long nowElapsed) {
        if (plan == null || !plan.changesTimer()) return;
        cancelReviveTimerLocked(stableKey);
        if (plan.immediateAlert() != null) {
            fireGameReviveAlertLocked(plan.immediateAlert(), source, false);
            return;
        }
        if (plan.scheduleAtElapsedMs() != null) {
            long delayMs = Math.max(0L, plan.scheduleAtElapsedMs() - nowElapsed);
            long generation = plan.generation();
            ScheduledFuture<?> future = worker.schedule(() -> {
                if (!installed || !settings.isGameFlashbackEnabled()) return;
                reviveTimers.remove(stableKey);
                GameReviveCoordinator.AlertAction alert = gameRevive.onTimerFired(
                        stableKey, generation, SystemClock.elapsedRealtime(), settings.gameFlashbackLeadSec());
                if (alert != null) {
                    fireGameReviveAlertLocked(alert, source, false);
                }
            }, delayMs, TimeUnit.MILLISECONDS);
            reviveTimers.put(stableKey, future);
        }
    }

    private void fireGameReviveAlertLocked(
            GameReviveCoordinator.AlertAction alert, String source, boolean cardAlreadyClosed) {
        if (alert == null || !installed) return;
        String support = readWatchSupport();
        if ("WATCH_DISCONNECTED".equals(support) || "UNSUPPORTED".equals(support)) return;

        boolean useStandalone = cardAlreadyClosed || alert.completionAlert();
        LiveWindowPayload payload = useStandalone
                ? alert.toStandaloneCompletionPayload(source)
                : alert.toInPlaceRemindPayload(source);
        io.github.watchlink.live.LiveCardJournal.Card doneIdentity = null;
        if (useStandalone) {
            String target = readiness == null ? null : readiness.connectedToken();
            if (target == null || !recoverCards(target, SystemClock.elapsedRealtime())) return;
            doneIdentity = io.github.watchlink.live.LiveCardJournal.Card.of(target, payload);
            if (!cardJournal.beforeOpen(doneIdentity)) return;
        }
        String mode = dispatchJson(payload.toSmartEdgeJson(true));
        lastDispatchMode = mode;
        lastSource = source;
        ProbeLog.info("HEALTH_GAME_REVIVE_ALERT lead_sec=" + settings.gameFlashbackLeadSec()
                + " remaining_sec=" + alert.remainingSec()
                + " standalone=" + useStandalone
                + " mode=" + mode);

        if (useStandalone) {
            String doneKey = payload.stableKey();
            var previousIdentity = doneCards.put(doneKey, doneIdentity);
            if (previousIdentity != null && !previousIdentity.equals(doneIdentity))
                cardJournal.requireClose(previousIdentity);
            ScheduledFuture<?> oldDone = doneCloseTimers.remove(doneKey);
            if (oldDone != null) oldDone.cancel(false);
            ScheduledFuture<?> closeDone = worker.schedule(() -> {
                doneCloseTimers.remove(doneKey);
                if (!installed) return;
                var identity = doneCards.remove(doneKey);
                if (identity != null) cardJournal.requireClose(identity);
                pumpDelivery();
            }, GAME_DONE_ALERT_CLOSE_MS, TimeUnit.MILLISECONDS);
            doneCloseTimers.put(doneKey, closeDone);
        }
    }

    private void cancelReviveTimerLocked(String stableKey) {
        ScheduledFuture<?> future = reviveTimers.remove(stableKey);
        if (future != null) future.cancel(false);
    }

    private void cancelAllReviveTimersLocked() {
        for (ScheduledFuture<?> future : reviveTimers.values()) {
            future.cancel(false);
        }
        reviveTimers.clear();
        for (ScheduledFuture<?> future : doneCloseTimers.values()) {
            future.cancel(false);
        }
        doneCloseTimers.clear();
        for (var identity : doneCards.values()) cardJournal.requireClose(identity);
        doneCards.clear();
        if (installed) pumpDelivery();
    }

    private void expireOrphansLocked() {
        if (!installed) return;
        delivery.prune(SystemClock.elapsedRealtime());
        pumpDelivery();
        requestSourceRefresh();
        for (LiveWindowPayload change : pickupSources.expire(SystemClock.elapsedRealtime(), LiveWindowTracker.DEFAULT_ORPHAN_TIMEOUT_MS))
            handleCanonicalIncomingLocked(change);
        for (LiveWindowPayload change : taskSources.expire(SystemClock.elapsedRealtime(), LiveWindowTracker.DEFAULT_ORPHAN_TIMEOUT_MS))
            handleCanonicalIncomingLocked(change);
        for (LiveWindowPayload change : deliverySources.expire(SystemClock.elapsedRealtime(), LiveWindowTracker.DEFAULT_ORPHAN_TIMEOUT_MS))
            handleCanonicalIncomingLocked(change);
        List<LiveWindowPayload> stale = tracker.expireStale(
                SystemClock.elapsedRealtime(), LiveWindowTracker.DEFAULT_ORPHAN_TIMEOUT_MS);
        for (LiveWindowPayload close : stale) {
            if (close.isGameFlashback()) {
                cancelReviveTimerLocked(close.stableKey());
                gameRevive.onRemove(close.stableKey(), 0L, settings.gameFlashbackLeadSec());
            }
            dispatchCard(close);
        }
        closeForgottenTimers();
        activeDeliveryRefresh.update();
    }

    private Set<String> publishedTimerKeys() {
        return timerLedger.getStringSet(PUBLISHED, Set.of());
    }

    private void closeForgottenTimers() {
        if (!installed) return;
        for (String key : publishedTimerKeys()) {
            if (!tracker.isActive(key)) dispatchCard(TimerCards.close(key));
        }
    }

    private String dispatchCard(LiveWindowPayload card) {
        if (reliableCard(card)) {
            if (!delivery.offer(card, SystemClock.elapsedRealtime())) {
                ProbeLog.info("HEALTH_LIVE_SUBMISSION source=" + card.source()
                        + " live_event=" + card.eventType() + " result=CAPACITY");
                if (card.operation() == LiveWindowPayload.OP_CREATE) tracker.onRemove(card.stableKey());
                return "FAILED";
            }
            pumpDelivery();
            return delivery.pending(card.stableKey()) ? "PENDING_RETRY" : "SUBMITTED";
        }
        if (!LiveWindowPayload.SOURCE_CLOCK_TIMER.equals(card.source())) {
            String mode = dispatchJson(card.toSmartEdgeJson());
            if (isDispatchSuccess(mode) && iconSync != null) iconSync.submitted(card);
            return mode;
        }
        boolean closing = card.operation() == LiveWindowPayload.OP_CLOSE;
        if (closing && "WATCH_DISCONNECTED".equals(readWatchSupport())) return "FAILED";
        String mode = dispatchJson(card.toSmartEdgeJson());
        if (isDispatchSuccess(mode) && (closing || card.operation() == LiveWindowPayload.OP_CREATE)) {
            Set<String> keys = new HashSet<>(publishedTimerKeys());
            boolean changed = closing ? keys.remove(card.stableKey()) : keys.add(card.stableKey());
            if (changed) timerLedger.edit().putStringSet(PUBLISHED, keys).apply();
        }
        return mode;
    }

    private String dispatchJson(String json) {
        if (json == null || json.isEmpty()) return "FAILED";
        String mode = sendViaHandleIntentService(json);
        if ("START_SERVICE".equals(mode)) return mode;
        String fallback = sendDirectLiveMgr(json);
        if ("DIRECT_SDK".equals(fallback)) return fallback;
        return "BG_RESTRICTED".equals(mode) ? "BG_RESTRICTED" : "FAILED";
    }

    private String sendViaHandleIntentService(String json) {
        if (!handleIntentReady) return "FAILED";
        try {
            Intent intent = new Intent();
            intent.setComponent(new ComponentName(TargetProfile.HEALTH.packageName, HANDLE_INTENT_SERVICE));
            intent.setAction(ACTION_NOTIFICATION_PUSH);
            intent.putExtra(EXTRA_LIVE_TYPE, EXTRA_LIVE_TYPE_VAL);
            intent.putExtra(EXTRA_LIVE_JSON, json);
            ComponentName started = app.startService(intent);
            return started != null ? "START_SERVICE" : "FAILED";
        } catch (RuntimeException err) {
            if (err instanceof BackgroundServiceStartNotAllowedException) return "BG_RESTRICTED";
            return "FAILED";
        }
    }

    private String sendDirectLiveMgr(String json) {
        Method singleton = liveMgrSingleton;
        Method send = liveMgrSendJson;
        if (singleton == null || send == null) return "FAILED";
        try {
            Object mgr = singleton.invoke(null);
            if (mgr == null) return "FAILED";
            send.invoke(mgr, json);
            return "DIRECT_SDK";
        } catch (Throwable ignored) {
            return "FAILED";
        }
    }

    private static boolean isDispatchSuccess(String mode) {
        return "START_SERVICE".equals(mode) || "DIRECT_SDK".equals(mode) || "SUBMITTED".equals(mode);
    }

    private boolean checkHandleIntentService() {
        try {
            ComponentName cn = new ComponentName(TargetProfile.HEALTH.packageName, HANDLE_INTENT_SERVICE);
            ServiceInfo info = app.getPackageManager().getServiceInfo(cn, 0);
            return info != null && !info.exported && TargetProfile.HEALTH.isReminderProcess(info.processName);
        } catch (Exception unavailable) {
            return false;
        }
    }

    private void resolveDirectFallback(AlarmObserverInstaller installer, HealthSymbolResolver.Symbols symbols) {
        String className = symbols != null ? symbols.liveNotifyMgrClass() : "";
        if (className == null || className.isEmpty()) return;
        try {
            Class<?> cb = installer.target(DATA_RECEIVE_CALLBACK);
            Class<?> mgrCls = installer.target(className);
            if (!cb.isAssignableFrom(mgrCls)) return;
            Method singleton = null;
            Method send = null;
            for (Method m : mgrCls.getDeclaredMethods()) {
                int mod = m.getModifiers();
                if (!Modifier.isPublic(mod) || m.isSynthetic()) continue;
                if (Modifier.isStatic(mod) && m.getReturnType() == mgrCls && m.getParameterCount() == 0) {
                    singleton = m;
                } else if (!Modifier.isStatic(mod) && m.getReturnType() == void.class
                        && m.getParameterCount() == 1 && m.getParameterTypes()[0] == String.class) {
                    send = m;
                }
            }
            if (singleton != null && send != null) {
                liveMgrSingleton = singleton;
                liveMgrSendJson = send;
            }
        } catch (Throwable ignored) {
            liveMgrSingleton = null;
            liveMgrSendJson = null;
        }
    }

    private String readWatchSupport() {
        if (readiness == null) return "UNKNOWN";
        HealthCooperativeReadiness.LiveDeviceSnapshot snap = readiness.readLiveSnapshot();
        if (!snap.connected()) return "WATCH_DISCONNECTED";
        if (Boolean.FALSE.equals(snap.bit84())) return "UNSUPPORTED";
        if (Boolean.TRUE.equals(snap.bit84())) {
            return Boolean.TRUE.equals(snap.bit219()) ? "SUPPORTED_LIVE_LEVEL" : "SUPPORTED_BASIC";
        }
        return "UNKNOWN";
    }

    private boolean isWatchCapableOrUnknown() {
        return !"UNSUPPORTED".equals(readWatchSupport());
    }

    private void syncDaemonCurrent() {
        syncDaemonFromSettings(settings.isLiveWindowEnabled(), settings.isGameFlashbackEnabled(),
                settings.isNotifyMuteDndEnabled(), settings.isNotifySilentPushEnabled(),
                settings.isNotifySilentFocusEnabled(),
                settings.isNotifySilentGameEnabled());
    }

    private void syncDaemonFromSettings(boolean enabled, boolean gameFlashbackEnabled,
                                        boolean notifyMuteDndEnabled, boolean notifySilentPushEnabled,
                                        boolean notifySilentFocusEnabled,
                                        boolean notifySilentGameEnabled) {
        notifyDaemonState(enabled, gameFlashbackEnabled, isWatchCapableOrUnknown(),
                notifyMuteDndEnabled, notifySilentPushEnabled,
                notifySilentFocusEnabled, notifySilentGameEnabled);
        if (enabled) requestSourceRefresh();
    }

    /** Same-package non-exported notification to Health :DaemonService for local fallback sync. */
    private void notifyDaemonState(boolean enabled, boolean gameFlashbackEnabled,
                                   boolean watchSupported, boolean notifyMuteDndEnabled,
                                   boolean notifySilentPushEnabled,
                                   boolean notifySilentFocusEnabled,
                                   boolean notifySilentGameEnabled) {
        DaemonState state = new DaemonState(enabled, gameFlashbackEnabled, watchSupported,
                notifyMuteDndEnabled, notifySilentPushEnabled, notifySilentFocusEnabled, notifySilentGameEnabled);
        if (state.equals(lastDaemonState)) return;
        try {
            Intent sync = new Intent(DAEMON_SYNC_ACTION)
                    .setPackage(TargetProfile.HEALTH.packageName)
                    .addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY)
                    .putExtra("enabled", enabled)
                    .putExtra("gameFlashbackEnabled", gameFlashbackEnabled)
                    .putExtra("watchSupported", watchSupported)
                    .putExtra("notifyMuteDndEnabled", notifyMuteDndEnabled)
                    .putExtra("notifySilentPushEnabled", notifySilentPushEnabled)
                    .putExtra("notifySilentFocusEnabled", notifySilentFocusEnabled)
                    .putExtra("notifySilentGameEnabled", notifySilentGameEnabled);
            app.sendBroadcast(sync);
            lastDaemonState = state;
        } catch (RuntimeException ignored) {}
    }
}

package io.github.watchlink.xposed;

import android.content.Context;
import android.database.ContentObserver;
import android.database.Cursor;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import androidx.annotation.RequiresApi;
import io.github.watchlink.alarm.probe.ProbeLog;
import io.github.watchlink.live.LiveWindowPayload;
import io.github.watchlink.live.UmsSourceState;
import io.github.watchlink.live.LiveWindowTracker;
import io.github.watchlink.live.LiveWindowFlush;
import io.github.watchlink.live.LiveRefreshScheduler;
import io.github.watchlink.live.LiveWindowWire;
import io.github.watchlink.live.LiveRefreshWire;
import io.github.watchlink.live.PantanalFluidParser;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ScheduledThreadPoolExecutor;

/**
 * Channel B Fluid Cloud observer inside com.oplus.pantanal.ums (ColorOS Pantanal UMS).
 * Captures active Pantanal Fluid Cloud cards via:
 *   1. Decision ContentProvider (content://com.oplus.pantanal.ums.decision/systemui/services) + ContentObserver
 *   2. Real-time strategy push/remove hooks (dynamically resolved via UmsSymbolResolver)
 * Explicitly excludes Clock timer/stopwatch cards and never hooks SystemUI.
 */
@RequiresApi(34)
final class UmsFluidBridge {
    private static final Uri DECISION_SYSUI_URI =
            Uri.parse("content://com.oplus.pantanal.ums.decision/systemui/services");
    private static final String DECISION_KEY_PREFIX = "ums:";
    private static final long DEBOUNCE_SYNC_MS = 280L;

    private final Context app;
    private final HostSettings settings;
    private final String[] sources;
    private final LiveWindowTracker tracker = new LiveWindowTracker();
    private final UmsSourceState sourcesState = new UmsSourceState();
    private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1, r -> {
        Thread t = new Thread(r, "WatchLink-ums-fluid");
        t.setDaemon(true);
        return t;
    });

    private final LiveWindowFlush pendingUpdates = new LiveWindowFlush(
            tracker, worker, SystemClock::elapsedRealtime, payload -> {
                if (this.installed && isPayloadEnabled(payload)) sendToHealth(payload, false);
            });
    private int incompleteSnapshotRetries;
    private java.util.concurrent.ScheduledFuture<?> pushVisibilityCheck;
    private static final int MAX_SNAPSHOT_RETRIES = 3;
    private ContentObserver decisionObserver;
    private final LiveRefreshScheduler decisionSync = new LiveRefreshScheduler(worker,
            this::syncDecisionSnapshotOnWorker);
    private Method parseClientProto;
    private Method parseUiProto;
    private volatile boolean installed;
    private HostStartupCapture startup;
    private LiveRefreshEndpoint refreshEndpoint;

    UmsFluidBridge(Context app, HostSettings settings, String[] sources) {
        this.app = app;
        this.settings = settings;
        this.sources = sources;
        worker.setRemoveOnCancelPolicy(true);
    }

    void install(AlarmObserverInstaller installer, HostStartupCapture early) {
        startup = early;
        resolveProtoParsers(installer);

        ApkSymbolCache cache = new ApkSymbolCache(app, "ums");
        UmsSymbolResolver.Symbols symbols = UmsSymbolResolver.resolve(installer, cache, sources);
        String resolverSource = symbols != null && symbols.complete() ? symbols.source() : "DEGRADED";
        ProbeLog.info("UMS_SYMBOLS_RESOLVED source=UMS resolver=" + resolverSource);

        boolean strategyHooked = symbols != null && symbols.complete() && installStrategyHooks(installer, symbols);
        if (!strategyHooked && startup != null) { startup.close(); startup = null; }
        installPolicyUnobserveHook(installer);
        registerDecisionObserver();

        settings.onLiveWindowChanged(enabled -> {
            if (Boolean.TRUE.equals(enabled)) {
                scheduleDecisionSync(100L);
            } else {
                worker.execute(() -> {
                    tracker.closeSourceGroup(false);
                    sourcesState.clearGroup(false);
                });
            }
        });
        settings.onGameFlashbackChanged(enabled -> {
            if (Boolean.TRUE.equals(enabled)) {
                scheduleDecisionSync(100L);
            } else {
                worker.execute(() -> {
                    tracker.closeGameFlashback();
                    sourcesState.clearGroup(true);
                });
            }
        });

        installed = true;
        refreshEndpoint = new LiveRefreshEndpoint(app, worker, this::syncDecisionSnapshotOnWorker);
        LiveRefreshWire.ready(app);
        if (startup != null) {
            startup.captureWhen(this::anyLiveFeatureEnabled);
            startup.attach((key, event) -> worker.execute(() -> {
                if (event == null || !io.github.watchlink.validation.PhoneRingWire.fresh(event.at(), event.elapsed(),
                        System.currentTimeMillis(), SystemClock.elapsedRealtime())) return;
                if (event.args().length == 2)
                    handleRemoveOnWorker((Integer) event.args()[0], (String) event.args()[1]);
                else handlePushOnWorker((Integer) event.args()[0], (String) event.args()[1], (byte[]) event.args()[2]);
            }));
        }
        ProbeLog.info("UMS_LIVE_READY source=UMS resolver=" + (strategyHooked ? resolverSource : "DEGRADED"));
        if (anyLiveFeatureEnabled()) {
            scheduleDecisionSync(1_000L);
        }
    }

    private boolean anyLiveFeatureEnabled() {
        return settings.isLiveWindowEnabled() || settings.isGameFlashbackEnabled();
    }

    private boolean isPayloadEnabled(LiveWindowPayload payload) {
        if (payload == null) return false;
        return payload.isGameFlashback() ? settings.isGameFlashbackEnabled() : settings.isLiveWindowEnabled();
    }

    void close() {
        installed = false;
        if (refreshEndpoint != null) { refreshEndpoint.close(); refreshEndpoint = null; }
        settings.onLiveWindowChanged(null);
        settings.onGameFlashbackChanged(null);
        decisionSync.close();
        if (decisionObserver != null) {
            try { app.getContentResolver().unregisterContentObserver(decisionObserver); }
            catch (RuntimeException ignored) {}
            decisionObserver = null;
        }
        if (startup != null) { startup.close(); startup = null; }
        pendingUpdates.close();
        tracker.closeAll();
        sourcesState.clear();
        worker.shutdownNow();
    }

    private void resolveProtoParsers(AlarmObserverInstaller installer) {
        try {
            Class<?> c = installer.target("com.oplus.pantanal.ums.cardservice.valueobject.model.UIDataClientProto");
            parseClientProto = c.getMethod("parseFrom", byte[].class);
        } catch (Throwable ignored) {}
        try {
            Class<?> c = installer.target("com.oplus.pantanal.ums.cardservice.valueobject.model.UIDataProto");
            parseUiProto = c.getMethod("parseFrom", byte[].class);
        } catch (Throwable ignored) {}
    }

    private boolean installStrategyHooks(AlarmObserverInstaller installer, UmsSymbolResolver.Symbols symbols) {
        try {
            Class<?> strategyCls = installer.target(symbols.strategyClass());
            Class<?> idCls = installer.target(UmsSymbolResolver.CARD_IDENTIFY);
            Method pushMethod = null;
            Method removeMethod = null;
            for (Method m : strategyCls.getDeclaredMethods()) {
                Class<?>[] p = m.getParameterTypes();
                if (symbols.pushMethod().equals(m.getName()) && p.length == 3
                        && p[0] == idCls && p[1] == byte[].class) {
                    pushMethod = m;
                } else if (symbols.removeMethod().equals(m.getName()) && p.length == 1 && p[0] == idCls) {
                    removeMethod = m;
                }
            }
            if (pushMethod == null || removeMethod == null) return false;
            if (startup != null && startup.matches(pushMethod, removeMethod)) return true;
            if (startup != null) { startup.close(); startup = null; }

            installer.observe("ums.fluid.push", pushMethod, (chain, result) -> {
                if (!installed || !anyLiveFeatureEnabled()) return;
                Object cardIdObj = chain.getArg(0);
                Object rawArg = chain.getArg(1);
                if (cardIdObj == null || !(rawArg instanceof byte[] bytes) || bytes.length == 0 || bytes.length > UmsPushDecoder.MAX_BYTES) {
                    return;
                }
                int cardType = callInt(cardIdObj, "getCardType", -1);
                String widgetCode = callStr(cardIdObj, "getWidgetCode");
                byte[] copy = bytes.clone();
                worker.execute(() -> handlePushOnWorker(cardType, widgetCode, copy));
            });

            installer.observe("ums.fluid.remove", removeMethod, (chain, result) -> {
                if (!installed || !anyLiveFeatureEnabled()) return;
                Object cardIdObj = chain.getArg(0);
                int cardType = cardIdObj == null ? -1 : callInt(cardIdObj, "getCardType", -1);
                String widget = cardIdObj == null ? "" : callStr(cardIdObj, "getWidgetCode");
                worker.execute(() -> handleRemoveOnWorker(cardType, widget));
            });
            return true;
        } catch (Throwable err) {
            ProbeLog.failure("UMS_LIVE_READY", err);
            return false;
        }
    }

    private void installPolicyUnobserveHook(AlarmObserverInstaller installer) {
        try {
            Class<?> policyCls = installer.target("com.oplus.pantanal.ums.cardservice.valueobject.policy.UiDataChannelPolicy");
            Method unObserve = policyCls.getDeclaredMethod("unObserve", String.class);
            installer.observe("ums.fluid.unobserve", unObserve, (chain, result) -> {
                if (installed && anyLiveFeatureEnabled()) {
                    scheduleDecisionSync(DEBOUNCE_SYNC_MS);
                }
            });
        } catch (Throwable ignored) {}
    }

    private void registerDecisionObserver() {
        try {
            ContentObserver observer = new ContentObserver(new Handler(Looper.getMainLooper())) {
                @Override public void onChange(boolean selfChange) {
                    if (installed && anyLiveFeatureEnabled()) {
                        scheduleDecisionSync(DEBOUNCE_SYNC_MS);
                    }
                }
            };
            app.getContentResolver().registerContentObserver(DECISION_SYSUI_URI, true, observer);
            decisionObserver = observer;
        } catch (RuntimeException err) {
            ProbeLog.failure("UMS_LIVE_READY", err);
        }
    }

    private void scheduleDecisionSync(long delayMs) {
        scheduleDecisionSync(delayMs, true);
    }

    private void scheduleDecisionSync(long delayMs, boolean newObservation) {
        if (!installed) return;
        try {
            synchronized (this) {
                if (newObservation) incompleteSnapshotRetries = 0;
                decisionSync.request(delayMs);
            }
        } catch (RuntimeException ignored) {}
    }

    private synchronized void retryIncompleteSnapshot() {
        if (incompleteSnapshotRetries >= MAX_SNAPSHOT_RETRIES || !installed || !anyLiveFeatureEnabled()) return;
        long delay = 1_000L << incompleteSnapshotRetries++;
        scheduleDecisionSync(delay, false);
    }

    private void closeCapturedKey(String key) {
        if (key == null || key.isEmpty()) return;
        LiveWindowPayload close = tracker.onRemove(key);
        if (close != null) sendToHealth(close, true);
        if (!key.startsWith(LiveWindowPayload.GAME_FLASHBACK_KEY_PREFIX)) {
            close = tracker.onRemove(LiveWindowPayload.GAME_FLASHBACK_KEY_PREFIX + key);
            if (close != null) sendToHealth(close, true);
        }
        pendingUpdates.schedule();
    }

    private void syncDecisionSnapshotOnWorker() {
        syncDecisionSnapshotOnWorker(null);
    }

    private void syncDecisionSnapshotOnWorker(String requestToken) {
        if (!installed || !anyLiveFeatureEnabled()) return;
        io.github.watchlink.live.UmsDecisionScan collector = new io.github.watchlink.live.UmsDecisionScan(this::isPayloadEnabled,
                key -> tracker.isActive(key) || sourcesState.known(key));
        long now = SystemClock.elapsedRealtime();
        boolean complete = false;
        try (Cursor c = app.getContentResolver().query(DECISION_SYSUI_URI, null, null, null, null)) {
            if (c != null) {
                int service = colIndex(c, "serviceId", "service_id");
                int instance = colIndex(c, "serviceInstanceId", "service_instance_id");
                int host = colIndex(c, "hostPackage", "host_package");
                int domain = colIndex(c, "domain"), subDomain = colIndex(c, "subDomain", "sub_domain");
                int business = colIndex(c, "businessData", "business_data"), param = colIndex(c, "param");
                int available = colIndex(c, "available");
                if (service >= 0 && instance >= 0) {
                    complete = true;
                    // Scan the entire cursor. Historical/unrelated rows consume no card capacity.
                    while (c.moveToNext()) {
                        if (readLong(c, available) == 0) continue;
                        PantanalFluidParser.Capture capture = PantanalFluidParser.captureDecisionRow(
                                readLong(c, service), readString(c, instance), readString(c, host),
                                readString(c, domain), readString(c, subDomain), readString(c, business), readString(c, param));
                        if (capture.payload() != null) capture = new PantanalFluidParser.Capture(capture.stableKey(),
                                capture.payload().withObservation(now), capture.excluded());
                        collector.accept(capture);
                    }
                }
            }
        } catch (RuntimeException err) {
            complete = false;
            ProbeLog.failure("UMS_LIVE_FORWARD", err);
        }
        UmsSourceState.Snapshot captured = collector.finish(complete);
        UmsSourceState.Snapshot scan = sourcesState.scan(captured.payloads(), new HashSet<>(captured.retained()), captured.complete(), now);
        if (!scan.complete()) retryIncompleteSnapshot();
        else synchronized (this) { incompleteSnapshotRetries = 0; }
        if (requestToken != null) {
            // A read is not an acknowledgement: do not mutate the live sender's tracker or flush.
            Set<String> retained = new HashSet<>(scan.retained());
            retained.removeIf(k -> !k.startsWith(DECISION_KEY_PREFIX));
            LiveRefreshWire.reply(app, requestToken,
                    scan.payloads().stream().filter(p -> !p.isGameFlashback() && isPayloadEnabled(p)).toList(),
                    retained, scan.complete() && settings.isLiveWindowEnabled());
            return;
        }
        for (LiveWindowPayload p : scan.payloads()) {
            if (!isPayloadEnabled(p)) continue;
            LiveWindowPayload outbound = tracker.onUpsert(p, now);
            if (outbound != null) sendToHealth(outbound, false);
        }
        // Add the decision alias before retiring its push so Health keeps the same order open.
        for (String key : sourcesState.takeRetired()) closeCapturedKey(key);
        for (LiveWindowPayload close : tracker.reconcilePrefix(DECISION_KEY_PREFIX, scan.retained(), scan.complete()))
            sendToHealth(close, true);
        for (LiveWindowPayload close : tracker.reconcilePrefix(LiveWindowPayload.GAME_FLASHBACK_KEY_PREFIX + DECISION_KEY_PREFIX,
                scan.retained(), scan.complete())) sendToHealth(close, true);
        long expiryDelay = sourcesState.nextOrderExpiryDelay(SystemClock.elapsedRealtime());
        if (expiryDelay >= 0) scheduleDecisionSync(expiryDelay, false);
        pendingUpdates.schedule();
    }

    private void handlePushOnWorker(int cardType, String widgetCode, byte[] raw) {
        if (!installed || !anyLiveFeatureEnabled()) return;
        // A push invalidates the decision even when this UI template cannot be decoded or classified.
        scheduleDecisionSync(DEBOUNCE_SYNC_MS);
        UmsPushDecoder.Data decoded = UmsPushDecoder.decode(raw, parseClientProto, parseUiProto);
        if (decoded == null) return;

        PantanalFluidParser.Capture capture = PantanalFluidParser.capturePushData(
                cardType, decoded.cardId(), widgetCode, decoded.layoutName(), decoded.cardName(),
                decoded.json(), "", "");
        if (capture.excluded()) {
            closeCapturedKey(capture.stableKey());
            for (String key : sourcesState.remove(new UmsSourceState.Selector(cardType, widgetCode),
                    capture.stableKey(), SystemClock.elapsedRealtime())) closeCapturedKey(key);
            return;
        }
        LiveWindowPayload parsed = capture.payload();
        if (!isPayloadEnabled(parsed)) return;
        parsed = parsed.withObservation(SystemClock.elapsedRealtime());
        parsed = sourcesState.push(new UmsSourceState.Selector(cardType, widgetCode), parsed, SystemClock.elapsedRealtime());
        if (parsed == null) return;
        LiveWindowPayload outbound = tracker.onUpsert(parsed, SystemClock.elapsedRealtime());
        if (outbound != null) {
            sendToHealth(outbound, false);
        }
        for (String key : sourcesState.takeRetired()) closeCapturedKey(key);
        pendingUpdates.schedule();
        if (pushVisibilityCheck != null) pushVisibilityCheck.cancel(false);
        pushVisibilityCheck = worker.schedule(() -> {
            pushVisibilityCheck = null;
            if (installed && anyLiveFeatureEnabled()) syncDecisionSnapshotOnWorker();
        }, 5_000L, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    private void handleRemoveOnWorker(int cardType, String widget) {
        if (!installed) return;
        for (String key : sourcesState.remove(new UmsSourceState.Selector(cardType, widget), SystemClock.elapsedRealtime())) closeCapturedKey(key);
        scheduleDecisionSync(DEBOUNCE_SYNC_MS);
    }

    private void sendToHealth(LiveWindowPayload payload, boolean removal) {
        try {
            LiveWindowWire.sendToHealth(app, removal ? payload.withObservation(SystemClock.elapsedRealtime()) : payload);
            ProbeLog.info((removal ? "UMS_LIVE_REMOVE" : "UMS_LIVE_FORWARD")
                    + " source=UMS live_event=" + payload.eventType());
        } catch (RuntimeException err) {
            ProbeLog.failure("UMS_LIVE_FORWARD", err);
        }
    }

    private static int colIndex(Cursor c, String... names) {
        for (String name : names) {
            int idx = c.getColumnIndex(name);
            if (idx >= 0) return idx;
        }
        return -1;
    }

    private static long readLong(Cursor c, int idx) {
        if (idx < 0 || c.isNull(idx)) return -1L;
        if (c.getType(idx) == Cursor.FIELD_TYPE_INTEGER) return c.getLong(idx);
        if (c.getType(idx) == Cursor.FIELD_TYPE_STRING) {
            try { return Long.parseLong(c.getString(idx).trim()); }
            catch (NumberFormatException ignored) { return -1L; }
        }
        return -1L;
    }

    private static String readString(Cursor c, int idx) {
        if (idx < 0 || c.isNull(idx)) return "";
        int t = c.getType(idx);
        if (t == Cursor.FIELD_TYPE_STRING) return c.getString(idx);
        if (t == Cursor.FIELD_TYPE_INTEGER) return Long.toString(c.getLong(idx));
        return "";
    }

    private static String callStr(Object obj, String method) {
        try {
            Object v = obj.getClass().getMethod(method).invoke(obj);
            return v instanceof String s ? s : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static int callInt(Object obj, String method, int fallback) {
        try {
            Object v = obj.getClass().getMethod(method).invoke(obj);
            return v instanceof Integer n ? n : fallback;
        } catch (Throwable ignored) {
            return fallback;
        }
    }
}

package io.github.watchlink.xposed;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import androidx.annotation.RequiresApi;
import io.github.watchlink.alarm.probe.NativeUuid;
import io.github.watchlink.alarm.probe.ProbeLog;
import io.github.watchlink.validation.PhoneRingWire;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** Binds native Clock events to a single occurrence and verifies its terminal state on a worker. */
@RequiresApi(34)
final class ClockNovemberLive implements ClockLiveActions.Reader {
    private final ClockValueAccessor schedule, parent, time, snoozes, model, uuid;
    private final Field serviceInstance;
    final ClockLiveActions actions;
    private final AtomicLong revision = new AtomicLong();
    private final AtomicReference<ClockNovemberOccurrence> current = new AtomicReference<>();
    private final ThreadLocal<Acceptance> accepts = ThreadLocal.withInitial(() -> new Acceptance(0, 0));
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(16), job -> {
                Thread t = new Thread(job, "WatchLink-clock-live");
                t.setDaemon(true);
                return t;
            });
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ClockRingEnd endings = new ClockRingEnd(worker, main::postDelayed);
    private final ClockRingConfirmation confirmation = new ClockRingConfirmation(worker,
            (job, delay) -> main.postDelayed(job, delay), System::currentTimeMillis, SystemClock::elapsedRealtime);
    private ClockEarlyCapture early;
    private volatile ClockRingInbox.Entry<Service, Object> earlyEntry;
    private volatile boolean closed;

    record Acceptance(long dismiss, long snooze) {
        Acceptance after(String action) {
            if ("com.oplus.alarmclock.ALARM_DISMISS_SERVICE_ACTION".equals(action))
                return new Acceptance(dismiss + 1, snooze);
            if ("com.oplus.alarmclock.ALARM_SNOOZE_OR_DISMISS_SERVICE_ACTION".equals(action))
                return new Acceptance(dismiss, snooze + 1);
            return this;
        }

        boolean exactlyOneSince(Acceptance before, boolean dismissed) {
            if (dismissed) return dismiss == before.dismiss + 1 && snooze == before.snooze;
            return snooze == before.snooze + 1 && dismiss == before.dismiss;
        }
    }

    ClockNovemberLive(AlarmObserverInstaller i, Class<?> occurrence, Class<?> alarmModel,
                      Class<?> service, ClockSymbolResolver.Symbols symbols) throws ReflectiveOperationException {
        schedule = ClockValueAccessor.bind(occurrence, symbols.scheduleGetter(), long.class, false);
        parent = ClockValueAccessor.bind(occurrence, symbols.parentGetter(), long.class, false);
        time = ClockValueAccessor.bind(occurrence, symbols.timeGetter(), long.class, false);
        snoozes = ClockValueAccessor.bind(occurrence, symbols.snoozesGetter(), int.class, false);
        model = ClockValueAccessor.bind(occurrence, symbols.modelGetter(), alarmModel, false);
        uuid = ClockValueAccessor.bind(alarmModel, symbols.uuidGetter(), String.class, false);
        serviceInstance = service.getDeclaredField(symbols.serviceInstanceField());
        if (!Modifier.isPublic(serviceInstance.getModifiers()) || Modifier.isStatic(serviceInstance.getModifiers())
                || serviceInstance.getType() != occurrence) {
            throw new NoSuchFieldException("Clock service occurrence shape");
        }
        ClockLiveActions candidate = null;
        try {
            candidate = new ClockLiveActions(i, this, worker, serviceInstance, occurrence, alarmModel, model, symbols);
        } catch (ReflectiveOperationException unavailable) {
            ProbeLog.failure("REMINDER_CLOCK_ACTION_SHAPE_UNAVAILABLE", unavailable);
        }
        actions = candidate;
        worker.allowCoreThreadTimeOut(true);
    }

    void install(AlarmObserverInstaller i, Class<?> occurrence, Class<?> service,
                 ClockSymbolResolver.Symbols symbols, ClockEarlyCapture earlyCapture) throws ReflectiveOperationException {
        Class<?> provider = i.target(ClockSymbolResolver.PROVIDER);
        if (!android.content.ContentProvider.class.isAssignableFrom(provider))
            throw new NoSuchMethodException("Clock provider shape");
        i.observe("clock.provider.notify",
                i.method(provider, symbols.providerNotifyMethod(), void.class, true, Uri.class),
                (chain, ignored) -> {
                    Uri uri = (Uri) chain.getArg(0);
                    if (uri != null && "com.coloros.alarmclock.alarmclock".equals(uri.getAuthority()))
                        revision.incrementAndGet();
                });
        Method start = i.staticMethod(i.target(ClockSymbolResolver.KLAXON), "start",
                void.class, Context.class, occurrence, Boolean.class);
        Method accepted = i.method(service, symbols.serviceAcceptMethod(), void.class, false, String.class);
        Method command = i.method(service, "onStartCommand", int.class, false, Intent.class, int.class, int.class);
        if (earlyCapture != null && earlyCapture.matches(start)) early = earlyCapture;
        else {
            if (earlyCapture != null) earlyCapture.close();
            // Compatibility fallback only; the supported contract uses the synchronous early hook.
            i.observe("clock.klaxon.start", start, (chain, ignored) ->
                    captured(((Context) chain.getArg(0)).getApplicationContext(), chain.getArg(1),
                            System.currentTimeMillis(), SystemClock.elapsedRealtime(), null));
        }
        i.observe("clock.service.accept", accepted,
                (chain, ignored) -> accepts.set(accepts.get().after((String) chain.getArg(0))));
        i.observeAround("clock.service.command", command,
                chain -> before((Service) chain.getThisObject(), (Intent) chain.getArg(0)),
                (chain, token, result) -> {
                    if (!(token instanceof Stop stop)) return;
                    Context c = ((Service) chain.getThisObject()).getApplicationContext();
                    if (!stop.matches || !accepts.get().exactlyOneSince(stop.previousAccept, stop.dismissed)
                            || !current.compareAndSet(stop.ring, null)) {
                        ProbeLog.info("CLOCK_TERMINAL_UNCONFIRMED");
                        return;
                    }
                    endings.submit(() -> finish(c, stop));
                });
    }

    void attachEarly() {
        if (early == null) return;
        early.attach(entry -> {
            if (actions != null) actions.service(entry.service());
            captured(entry.service().getApplicationContext(), entry.instance(), entry.at(), entry.elapsed(), entry);
        });
    }

    private void captured(Context context, Object instance, long at, long elapsed,
                          ClockRingInbox.Entry<Service, Object> entry) {
        if (closed || actions == null) return;
        confirmation.cancel();
        try {
            ClockNovemberOccurrence ring = capture(instance);
            earlyEntry = entry;
            current.set(ring);
            if (actions != null) actions.started(ring, instance);
            if (ring == null) return;
            confirmation.start(at, elapsed, () -> isCurrent(ring),
                    () -> confirmStart(context, ring, at, elapsed), failure -> {
                        if (failure != null) ProbeLog.failure("CLOCK_RING_SNAPSHOT_FAILED", failure);
                        ProbeLog.info("CLOCK_RING_SNAPSHOT_UNCONFIRMED");
                    });
        } catch (ReflectiveOperationException | RuntimeException failure) {
            current.set(null);
            ProbeLog.failure("CLOCK_EARLY_CAPTURE_FAILED", failure);
        }
    }

    @Override public void destroyed(ClockNovemberOccurrence ring) {
        if (current.compareAndSet(ring, null)) {
            confirmation.cancel();
            earlyEntry = null;
        }
        // STOP revokes action authority immediately, even when its DB readback later fails.
        // Destruction independently proves this service is no longer ringing.
        endings.submit(() -> {
            var end = endings.take(ring, System.currentTimeMillis(), SystemClock.elapsedRealtime());
            if (end != null) actions.occurrence(end);
        });
    }

    boolean hasActiveRing() {
        return current.get() != null || (actions != null && actions.hasActiveRing());
    }

    void close() {
        closed = true;
        confirmation.cancel();
        endings.close();
        main.removeCallbacksAndMessages(null);
        if (actions != null) actions.close();
        worker.shutdownNow();
    }

    private boolean confirmStart(Context c, ClockNovemberOccurrence ring, long started, long elapsed) throws Exception {
        if (!isCurrent(ring) || actions == null) return false;
        if (!actions.capturedInstanceCurrent(ring)) return waiting(ClockRingBinding.INSTANCE_CHANGED);
        ClockInventory read = stable(c, ring);
        ClockRingBinding binding = ClockRingBinding.check(ring, read, started);
        if (binding != ClockRingBinding.VERIFIED) {
            // Give the provider one polling interval to settle before giving up reverse control.
            if (!binding.reminderOnly() || SystemClock.elapsedRealtime() - elapsed < ClockRingConfirmation.INTERVAL)
                return waiting(binding);
        }
        if (!isCurrent(ring) || !actions.capturedInstanceCurrent(ring)
                || !DailyOpenTime.clockFresh(started, elapsed, System.currentTimeMillis(), SystemClock.elapsedRealtime())) return false;
        int configured = read.rows.get(ring.parent).snooze;
        PhoneRingWire.Event start = binding.reminderOnly()
                ? PhoneRingWire.Event.reminderOnly(ClockRingBinding.key(ring, read), started, elapsed)
                : PhoneRingWire.Event.ring(ring.key(), started, elapsed, ring.snoozes,
                        configured, actions.nativeAllowsSnooze(ring, configured), actions.actionsResolved());
        endings.bind(ring, start);
        actions.bound(ring, start);
        ProbeLog.info("CLOCK_RING_BOUND binding=" + binding.name());
        actions.occurrence(start);
        return true;
    }

    private static boolean waiting(ClockRingBinding binding) {
        ProbeLog.info("CLOCK_RING_WAIT binding=" + binding.name());
        return false;
    }

    @Override public ClockNovemberOccurrence capture(Object occurrence) throws ReflectiveOperationException {
        if (occurrence == null) return null;
        Object alarm = model.read(occurrence);
        if (alarm == null) return null;
        return new ClockNovemberOccurrence((Long) schedule.read(occurrence), (Long) parent.read(occurrence),
                (Long) time.read(occurrence), (Integer) snoozes.read(occurrence), (String) uuid.read(alarm));
    }

    @Override public boolean isCurrent(ClockNovemberOccurrence ring) {
        return !closed && ring != null && current.get() == ring && (early == null || early.isCurrent(earlyEntry));
    }

    private record Stop(ClockNovemberOccurrence ring, boolean dismissed, boolean matches,
                        Acceptance previousAccept, long at, long elapsed, ClockLiveClaim claim) {}

    private Stop before(Service service, Intent intent) throws ReflectiveOperationException {
        if (actions != null) actions.service(service);
        if (intent == null || !"STOP_ALARM".equals(intent.getAction())) return null;
        ClockNovemberOccurrence ring = current.get();
        ClockNovemberOccurrence active = capture(serviceInstance.get(service));
        Uri uri = intent.getData();
        Bundle extras = intent.getExtras();
        Object flag = extras == null ? null : extras.get("IS_ALARM_DISMISSED");
        boolean matches = flag instanceof Boolean && active != null && ring != null
                && ring.matches(active.schedule, active.parent, active.uuid)
                && uri != null && "content".equals(uri.getScheme())
                && "com.coloros.alarmclock.alarmclock".equals(uri.getAuthority());
        if (matches) {
            List<String> path = uri.getPathSegments();
            matches = path.size() == 2 && "schedules".equals(path.get(0))
                    && Long.toString(ring.schedule).equals(path.get(1));
        }
        return new Stop(ring, Boolean.TRUE.equals(flag), matches, accepts.get(), System.currentTimeMillis(),
                SystemClock.elapsedRealtime(), actions == null ? null : actions.claimFor(ring));
    }

    private boolean sameParent(ClockInventory read, ClockNovemberOccurrence ring) throws Exception {
        ClockInventory.Row row = read.rows.get(ring.parent);
        String token = NativeUuid.digest(ring.uuid);
        if (row == null || token == null || !token.equals(row.token)) return false;
        int matches = 0;
        for (ClockInventory.Row other : read.rows.values()) if (token.equals(other.token)) matches++;
        return matches == 1;
    }

    @Override public boolean stillRinging(Context app, ClockNovemberOccurrence ring) throws Exception {
        PhoneRingWire.Event start = endings.startFor(ring);
        if (!isCurrent(ring) || start == null || actions == null || !actions.capturedInstanceCurrent(ring)) return false;
        ClockInventory read = stable(app, ring);
        return ClockRingBinding.check(ring, read, start.at()).confirms(start, ring, read)
                && isCurrent(ring) && actions.capturedInstanceCurrent(ring);
    }

    private ClockInventory stable(Context app, ClockNovemberOccurrence ring) throws Exception {
        long before = revision.get();
        long legacy = ring.time == 0 ? ring.schedule : 0;
        ClockInventory first = ClockInventory.readLive(app, legacy);
        ClockInventory second = ClockInventory.readLive(app, legacy);
        if (before != revision.get() || !first.same(second)) throw new IllegalStateException("PHONE_LIVE_CHANGED");
        return second;
    }

    private boolean terminalParent(ClockInventory read, Stop stop) throws Exception {
        if (sameParent(read, stop.ring)) return true;
        if (!stop.dismissed || read.rows.containsKey(stop.ring.parent) || !read.scheduleIds(stop.ring.parent).isEmpty())
            return false;
        String token = NativeUuid.digest(stop.ring.uuid);
        return token != null && read.rows.values().stream().noneMatch(row -> token.equals(row.token));
    }

    private void finish(Context c, Stop stop) {
        // The service has already accepted the exact STOP. A reminder-only session
        // has no phone action to verify and must not linger on a non-native parent ID.
        var start = endings.startFor(stop.ring);
        if (start != null && start.forwardOnly()) {
            actions.occurrence(endings.take(stop.ring, stop.at, stop.elapsed));
            ProbeLog.info("CLOCK_RING_FORWARD_END");
            return;
        }
        var end = endings.verifiedStop(stop.ring, stop.at, stop.elapsed, () -> {
            ClockInventory read = stable(c, stop.ring);
            return terminalParent(read, stop)
                    && stop.ring.terminal(stop.dismissed, read.schedules.get(stop.ring.schedule), stop.at);
        });
        if (actions != null) actions.terminal(stop.claim, stop.dismissed, end != null);
        if (end == null) {
            ProbeLog.info("CLOCK_TERMINAL_UNCONFIRMED");
            return;
        }
        ProbeLog.info(stop.dismissed ? "CLOCK_DISMISS_BOUND" : "CLOCK_SNOOZE_BOUND");
        if (actions != null) actions.occurrence(end);
    }
}

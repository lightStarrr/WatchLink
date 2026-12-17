package io.github.watchlink.xposed;

import io.github.watchlink.validation.PhoneRingWire;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/** Retries confirmation without sleeping on the Clock action/delivery worker. */
final class ClockRingConfirmation {
    static final long INTERVAL = 500;
    interface Check { boolean confirm() throws Exception; }
    interface Delay { void post(Runnable job, long delay); }
    private final Executor worker;
    private final Delay delay;
    private final LongSupplier wall, elapsed;
    private volatile Attempt current;

    ClockRingConfirmation(Executor worker, Delay delay, LongSupplier wall, LongSupplier elapsed) {
        this.worker = worker; this.delay = delay; this.wall = wall; this.elapsed = elapsed;
    }

    void start(long at, long start, BooleanSupplier valid, Check check, Consumer<Exception> expired) {
        Attempt attempt = new Attempt(at, start, valid, check, expired);
        current = attempt;
        attempt.enqueue();
    }

    void cancel() { current = null; }

    private final class Attempt {
        final long at, start;
        final BooleanSupplier valid;
        final Check check;
        final Consumer<Exception> expired;
        Exception lastFailure;
        Attempt(long at, long start, BooleanSupplier valid, Check check, Consumer<Exception> expired) {
            this.at = at; this.start = start; this.valid = valid; this.check = check; this.expired = expired;
        }
        boolean live() { return current == this && valid.getAsBoolean(); }
        void enqueue() {
            if (!live()) return;
            try { worker.execute(this::run); }
            catch (RejectedExecutionException busy) { lastFailure = busy; retry(); }
        }
        void run() {
            if (!live()) return;
            if (!DailyOpenTime.clockFresh(at, start, wall.getAsLong(), elapsed.getAsLong())) { expire(); return; }
            try { if (check.confirm()) return; }
            catch (Exception failure) { lastFailure = failure; }
            retry();
        }
        void retry() {
            if (!live()) return;
            long now = wall.getAsLong(), monotonic = elapsed.getAsLong();
            if (!DailyOpenTime.clockFresh(at, start, now, monotonic)) { expire(); return; }
            long age = Math.max(now - at, monotonic - start);
            // A stable snapshot reads the provider twice. Back off for prolonged cold starts.
            long interval = age < PhoneRingWire.MAX_AGE ? INTERVAL : AlarmDeliveryRetry.INTERVAL;
            delay.post(this::enqueue, Math.min(interval, DailyOpenTime.CLOCK_WINDOW - age));
        }
        void expire() { if (live()) expired.accept(lastFailure); }
    }
}

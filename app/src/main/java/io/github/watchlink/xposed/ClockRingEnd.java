package io.github.watchlink.xposed;

import io.github.watchlink.validation.PhoneRingWire;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/** The worker owns the bound occurrence until readback or the matching service's destruction. */
final class ClockRingEnd {
    interface Readback { boolean confirmed() throws Exception; }
    private final Executor worker;
    private final ClockRingConfirmation.Delay delay;
    private volatile boolean closed;
    private ClockNovemberOccurrence bound;
    private PhoneRingWire.Event start;

    ClockRingEnd(Executor worker, ClockRingConfirmation.Delay delay) {
        this.worker = worker;
        this.delay = delay;
    }

    void submit(Runnable task) {
        if (closed) return;
        try { worker.execute(task); }
        catch (RejectedExecutionException busy) {
            delay.post(() -> submit(task), 250);
        }
    }

    void bind(ClockNovemberOccurrence ring, PhoneRingWire.Event start) {
        bound = ring;
        this.start = start;
    }

    boolean owns(ClockNovemberOccurrence ring) { return ring != null && bound == ring; }

    PhoneRingWire.Event startFor(ClockNovemberOccurrence ring) { return owns(ring) ? start : null; }

    PhoneRingWire.Event verifiedStop(ClockNovemberOccurrence ring, long at, long elapsed, Readback readback) {
        if (!owns(ring)) return null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                if (attempt != 0) Thread.sleep(150L * attempt);
                if (readback.confirmed()) return take(ring, at, elapsed);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception unavailable) {
                // A racing provider snapshot does not release the service destruction fallback.
            }
        }
        return null;
    }

    PhoneRingWire.Event take(ClockNovemberOccurrence ring, long at, long elapsed) {
        if (!owns(ring)) return null;
        var end = new PhoneRingWire.Event(start.key(), false, at, elapsed, 0);
        bound = null;
        start = null;
        return end;
    }

    void close() { closed = true; }
}

package io.github.watchlink.xposed;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** A granted focus request must be abandoned even when the host worker stops mid-pause. */
final class AudioFocusRelease implements AutoCloseable {
    private record Grant(Runnable abandon) {}
    private static final Grant CLOSED = new Grant(() -> {});
    private final AtomicReference<Grant> current = new AtomicReference<>();

    void acquired(Runnable abandon, Consumer<Runnable> schedule) {
        Grant grant = new Grant(abandon);
        Grant previous = current.getAndUpdate(held -> held == CLOSED ? CLOSED : grant);
        if (previous == CLOSED) {
            abandon.run();
            return;
        }
        if (previous != null) previous.abandon().run();
        Runnable release = () -> {
            if (current.compareAndSet(grant, null)) abandon.run();
        };
        try { schedule.accept(release); }
        catch (RuntimeException stopping) { release.run(); }
    }

    @Override public void close() {
        Grant grant = current.getAndSet(CLOSED);
        if (grant != null && grant != CLOSED) grant.abandon().run();
    }
}

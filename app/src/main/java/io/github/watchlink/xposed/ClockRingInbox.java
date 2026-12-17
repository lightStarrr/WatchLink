package io.github.watchlink.xposed;

import java.util.function.Consumer;

/** One in-process native start, retained across asynchronous adapter installation. */
final class ClockRingInbox<S, I> {
    record Entry<S, I>(S service, I instance, long at, long elapsed) {}
    private Entry<S, I> latest;
    private Consumer<Entry<S, I>> listener;
    private boolean ready, closed;

    synchronized Entry<S, I> begin(S service, I instance, long at, long elapsed) {
        if (closed) return null;
        latest = null;
        ready = false;
        if (service == null || instance == null) return null;
        return latest = new Entry<>(service, instance, at, elapsed);
    }

    synchronized void complete(Entry<S, I> entry) {
        if (closed || ready || entry == null || latest != entry) return;
        ready = true;
        if (listener != null) listener.accept(entry);
    }

    synchronized void cancel(Entry<S, I> entry) { if (latest == entry) latest = null; }

    synchronized void invalidate(S service) {
        if (latest != null && latest.service() == service) latest = null;
    }

    synchronized void attach(Consumer<Entry<S, I>> target, long wall, long elapsed) {
        if (closed) return;
        if (listener != null) throw new IllegalStateException("Clock listener already attached");
        listener = target;
        if (latest != null && !DailyOpenTime.clockFresh(latest.at(), latest.elapsed(), wall, elapsed)) latest = null;
        if (ready && latest != null) listener.accept(latest);
    }

    synchronized boolean isCurrent(Entry<S, I> entry) { return !closed && ready && entry != null && latest == entry; }
    synchronized boolean busy(long wall, long elapsed) {
        return !closed && latest != null && DailyOpenTime.clockFresh(latest.at(), latest.elapsed(), wall, elapsed);
    }
    synchronized void close() { closed = true; latest = null; listener = null; }
}

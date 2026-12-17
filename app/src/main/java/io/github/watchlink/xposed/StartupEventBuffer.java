package io.github.watchlink.xposed;

import java.util.LinkedHashMap;
import java.util.function.BiConsumer;

/** Bounded in-memory latest state, atomically handed to its installed consumer. */
final class StartupEventBuffer<K, V> {
    private record Pending<V>(V value, long at, long elapsed, boolean terminal) {}
    private final int capacity;
    private final long age;
    private final LinkedHashMap<K, Pending<V>> pending = new LinkedHashMap<>();
    private BiConsumer<K, V> listener;
    private boolean closed;
    StartupEventBuffer(int capacity, long age) { this.capacity = capacity; this.age = age; }
    synchronized void put(K key, V value, long at, long elapsed) {
        put(key, value, at, elapsed, false);
    }
    synchronized void put(K key, V value, long at, long elapsed, boolean terminal) {
        if (closed) return;
        Pending<V> previous = pending.get(key);
        if (previous != null && (previous.terminal || elapsed < previous.elapsed
                || (elapsed == previous.elapsed && at < previous.at))) return;
        pending.remove(key);
        pending.put(key, new Pending<>(listener == null ? value : null, at, elapsed, terminal));
        while (pending.size() > capacity) pending.remove(pending.keySet().iterator().next());
        if (listener != null) listener.accept(key, value);
    }
    synchronized void attach(BiConsumer<K, V> target, long wall, long elapsed) {
        if (closed) return;
        if (listener != null) throw new IllegalStateException("Startup consumer already attached");
        listener = target;
        for (var item : pending.entrySet()) {
            Pending<V> p = item.getValue();
            if (p.value != null && wall >= p.at && wall - p.at < age && elapsed >= p.elapsed && elapsed - p.elapsed < age)
                listener.accept(item.getKey(), p.value);
        }
        pending.replaceAll((key, p) -> new Pending<>(null, p.at, p.elapsed, p.terminal));
    }
    /** An END can arrive between handing an OPEN to the worker and that worker running it. */
    synchronized boolean terminated(K key) {
        Pending<V> latest = pending.get(key);
        return latest != null && latest.terminal;
    }
    synchronized boolean pending(long wall, long elapsed) {
        return !closed && pending.values().stream().anyMatch(p -> p.value != null && wall >= p.at && wall - p.at < age
                && elapsed >= p.elapsed && elapsed - p.elapsed < age);
    }
    synchronized void close() { closed = true; pending.clear(); listener = null; }
}

package io.github.watchlink.live;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure-Java stateful tracker for active live windows.
 * Handles CREATE / UPDATE / CLOSE lifecycle, content deduplication, rapid-update throttling,
 * active-set reconciliation, max concurrency cap, and orphan expiration.
 */
public final class LiveWindowTracker {
    public static final int MAX_ACTIVE = 8;
    public static final long MIN_UPDATE_INTERVAL_MS = 2_500L;
    public static final long GAME_UPDATE_INTERVAL_MS = 900L;
    public static final long DEFAULT_ORPHAN_TIMEOUT_MS = 30 * 60_000L;

    private static final class Entry {
        LiveWindowPayload payload;
        String fingerprint;
        long lastSentElapsedMs;
        long lastSeenElapsedMs;
        LiveWindowPayload pendingLatest;

        Entry(LiveWindowPayload payload, String fingerprint, long lastSentElapsedMs) {
            this.payload = payload;
            this.fingerprint = fingerprint;
            this.lastSentElapsedMs = lastSentElapsedMs;
            this.lastSeenElapsedMs = lastSentElapsedMs;
        }
    }

    private final Map<String, Entry> active = new LinkedHashMap<>();

    public synchronized int activeCount() {
        return active.size();
    }

    public synchronized boolean hasActiveDelivery() {
        return active.values().stream().anyMatch(e -> "DELIVERY".equals(e.payload.businessKind())
                && (LiveWindowPayload.SOURCE_UMS.equals(e.payload.source())
                    || LiveWindowPayload.SOURCE_DAEMON.equals(e.payload.source())));
    }

    /** Task/source coordinators perform identity-based correlation; app-wide vetoes lose orders. */
    public synchronized boolean suppressOtherSource(LiveWindowPayload incoming) { return false; }

    public synchronized boolean isActive(String stableKey) {
        return stableKey != null && active.containsKey(stableKey);
    }

    /** Presence confirmation is not a display update and must not renew throttling. */
    public synchronized void touch(String key, long now) {
        Entry e = active.get(key);
        if (e != null) e.lastSeenElapsedMs = Math.max(e.lastSeenElapsedMs, now);
    }

    /**
     * Evaluates an incoming payload and returns the outbound CREATE/UPDATE payload to emit,
     * or {@code null} if suppressed by deduplication, throttling, or concurrency cap.
     */
    public synchronized LiveWindowPayload onUpsert(LiveWindowPayload incoming, long nowElapsedMs) {
        if (incoming == null) return null;
        if (incoming.operation() == LiveWindowPayload.OP_CLOSE) return onRemove(incoming.stableKey());
        if (!incoming.isValidForOpenOrUpdate()) return null;
        String key = incoming.stableKey();
        String fp = incoming.contentFingerprint();
        Entry existing = active.get(key);
        if (existing == null) {
            if (active.size() >= MAX_ACTIVE) return null;
            LiveWindowPayload created = incoming.withOperation(LiveWindowPayload.OP_CREATE);
            active.put(key, new Entry(created, fp, nowElapsedMs));
            return created;
        }
        existing.lastSeenElapsedMs = Math.max(existing.lastSeenElapsedMs, nowElapsedMs);
        if (fp.equals(existing.fingerprint)) {
            // The source reverted to the displayed state: cancel an obsolete pending update.
            existing.pendingLatest = null;
            return null;
        }
        boolean gameFlashback = incoming.isGameFlashback();
        boolean majorChange = LiveSemanticThrottle.immediate(existing.payload, incoming);
        long minInterval = gameFlashback ? GAME_UPDATE_INTERVAL_MS : MIN_UPDATE_INTERVAL_MS;
        if (!majorChange && nowElapsedMs - existing.lastSentElapsedMs < minInterval) {
            existing.pendingLatest = incoming;
            return null;
        }
        return update(existing, incoming, nowElapsedMs);
    }

    private static LiveWindowPayload update(Entry entry, LiveWindowPayload incoming, long now) {
        entry.payload = incoming.withOperation(LiveWindowPayload.OP_UPDATE);
        entry.fingerprint = incoming.contentFingerprint();
        entry.lastSentElapsedMs = now;
        entry.pendingLatest = null;
        return entry.payload;
    }

    /** Next one-shot flush delay, or -1 when no work remains. Duplicate capture never postpones it. */
    public synchronized long nextPendingDelay(long now) {
        long delay = Long.MAX_VALUE;
        for (Entry entry : active.values()) {
            if (entry.pendingLatest == null) continue;
            long interval = entry.pendingLatest.isGameFlashback() ? GAME_UPDATE_INTERVAL_MS : MIN_UPDATE_INTERVAL_MS;
            delay = Math.min(delay, Math.max(0L, entry.lastSentElapsedMs + interval - now));
        }
        return delay == Long.MAX_VALUE ? -1L : delay;
    }

    public synchronized List<LiveWindowPayload> drainPending(long now) {
        List<LiveWindowPayload> updates = new ArrayList<>();
        for (Entry entry : active.values()) {
            LiveWindowPayload pending = entry.pendingLatest;
            if (pending == null) continue;
            long interval = pending.isGameFlashback() ? GAME_UPDATE_INTERVAL_MS : MIN_UPDATE_INTERVAL_MS;
            if (now - entry.lastSentElapsedMs >= interval) updates.add(update(entry, pending, now));
        }
        return updates;
    }

    public synchronized List<LiveWindowPayload> closePackage(String packageName) {
        return closeMatching(card -> card.packageName().equals(packageName));
    }

    public synchronized List<LiveWindowPayload> closeMatching(java.util.function.Predicate<LiveWindowPayload> revoke) {
        List<LiveWindowPayload> closures = new ArrayList<>();
        active.values().removeIf(entry -> {
            if (!revoke.test(entry.payload)) return false;
            closures.add(entry.payload.withOperation(LiveWindowPayload.OP_CLOSE));
            return true;
        });
        return closures;
    }

    /** Removes a key if active and returns its OP_CLOSE payload (or null if not active). */
    public synchronized LiveWindowPayload onRemove(String stableKey) {
        if (stableKey == null || stableKey.isEmpty()) return null;
        Entry removed = active.remove(stableKey);
        return removed == null ? null : removed.payload.withOperation(LiveWindowPayload.OP_CLOSE);
    }

    /** Closes any active entries matching {@code keyPrefix} that are no longer in {@code presentKeys}. */
    public synchronized List<LiveWindowPayload> reconcilePrefix(String keyPrefix, Set<String> presentKeys) {
        return reconcilePrefix(keyPrefix, presentKeys, true);
    }

    /** A failed/truncated scan is not evidence of removal. Explicit source removals remain valid. */
    public synchronized List<LiveWindowPayload> reconcilePrefix(String keyPrefix, Set<String> presentKeys, boolean complete) {
        List<LiveWindowPayload> closures = new ArrayList<>();
        if (!complete) return closures;
        Iterator<Map.Entry<String, Entry>> it = active.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Entry> entry = it.next();
            String key = entry.getKey();
            if (key.startsWith(keyPrefix) && (presentKeys == null || !presentKeys.contains(key))) {
                closures.add(entry.getValue().payload.withOperation(LiveWindowPayload.OP_CLOSE));
                it.remove();
            }
        }
        return closures;
    }

    /** Closes any active entries untouched longer than {@code maxAgeMs}. */
    public synchronized List<LiveWindowPayload> expireStale(long nowElapsedMs, long maxAgeMs) {
        List<LiveWindowPayload> closures = new ArrayList<>();
        Iterator<Map.Entry<String, Entry>> it = active.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Entry> entry = it.next();
            if (nowElapsedMs - entry.getValue().lastSeenElapsedMs >= maxAgeMs) {
                closures.add(entry.getValue().payload.withOperation(LiveWindowPayload.OP_CLOSE));
                it.remove();
            }
        }
        return closures;
    }

    public synchronized List<LiveWindowPayload> closeSourceGroup(boolean timers) {
        List<LiveWindowPayload> closures = new ArrayList<>();
        active.values().removeIf(entry -> {
            LiveWindowPayload p = entry.payload;
            boolean isTimer = LiveWindowPayload.SOURCE_CLOCK_TIMER.equals(p.source());
            if (timers) {
                if (!isTimer) return false;
            } else {
                if (isTimer || p.isGameFlashback()) return false;
            }
            closures.add(p.withOperation(LiveWindowPayload.OP_CLOSE));
            return true;
        });
        return closures;
    }

    /** Closes and removes only active game-flashback live windows. */
    public synchronized List<LiveWindowPayload> closeGameFlashback() {
        List<LiveWindowPayload> closures = new ArrayList<>();
        active.values().removeIf(entry -> {
            if (!entry.payload.isGameFlashback()) return false;
            closures.add(entry.payload.withOperation(LiveWindowPayload.OP_CLOSE));
            return true;
        });
        return closures;
    }

    /** Closes and removes all active live windows (e.g., when the user disables the feature). */
    public synchronized List<LiveWindowPayload> closeAll() {
        List<LiveWindowPayload> closures = new ArrayList<>(active.size());
        for (Entry entry : active.values()) {
            closures.add(entry.payload.withOperation(LiveWindowPayload.OP_CLOSE));
        }
        active.clear();
        return closures;
    }

    /** Returns true if another channel already tracks an active card for this concrete app package and event. */
    public synchronized boolean hasOtherSourceForPackage(String packageName, String eventType, String excludeSource) {
        if (packageName == null || packageName.isEmpty()
                || LiveWindowPayload.DEFAULT_PACKAGE.equals(packageName)
                || "com.tencent.mm".equals(packageName)) {
            return false;
        }
        for (Entry entry : active.values()) {
            LiveWindowPayload p = entry.payload;
            if (!p.source().equals(excludeSource)
                    && packageName.equals(p.packageName())
                    && eventType.equals(p.eventType())) {
                return true;
            }
        }
        return false;
    }
}

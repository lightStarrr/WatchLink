package io.github.watchlink.notify;

import io.github.watchlink.alarm.probe.TargetProfile;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;

/**
 * Pure-Java bounded staging queue for phone notifications that arrive during brief watch
 * disconnects. Retains at most {@link #MAX_STAGED} newest unique notifications within
 * {@link #TTL_MS} (1 minute). On reconnect delivery, at most 1 notification is allowed to
 * vibrate (specifically the newest non-silent notification, pushed last so watch shade order
 * stays chronological with the latest message on top); all remaining staged notifications are
 * marked {@code forceSilent = true} for silent watch delivery (TLV 13 02 00 00).
 */
public final class DisconnectNotificationQueue<T> {
    public static final long TTL_MS = 60_000L;
    public static final int MAX_STAGED = 5;

    public enum Submission { GONE, ACCEPTED, FAILED, UNKNOWN }

    public record DeliveryItem<T>(
            String dedupKey,
            T payload,
            long stagedAtElapsedMs,
            boolean originallySilent,
            boolean forceSilent,
            long revision) {}

    private record Entry<T>(
            String dedupKey,
            T payload,
            long stagedAtElapsedMs,
            boolean originallySilent,
            long revision) {}

    private final long ttlMs;
    private final int maxStaged;
    private final ToLongFunction<T> postTime;
    private final LinkedHashMap<String, Entry<T>> entries = new LinkedHashMap<>();
    private long revision;
    private String inFlightKey;
    private boolean frozen;
    private String target;

    /** Seal an empty queue as the final reload check so a racing push can take the native path. */
    public synchronized boolean freezeIfEmpty(long now) {
        if (hasPendingDelivery(now)) return false;
        frozen = true;
        return true;
    }

    public DisconnectNotificationQueue() {
        this(TTL_MS, MAX_STAGED);
    }

    public DisconnectNotificationQueue(long ttlMs, int maxStaged) {
        this(ttlMs, maxStaged, ignored -> 0);
    }

    public DisconnectNotificationQueue(ToLongFunction<T> postTime) {
        this(TTL_MS, MAX_STAGED, postTime);
    }

    private DisconnectNotificationQueue(long ttlMs, int maxStaged, ToLongFunction<T> postTime) {
        if (ttlMs <= 0L) throw new IllegalArgumentException("ttlMs must be positive");
        if (maxStaged <= 0) throw new IllegalArgumentException("maxStaged must be positive");
        this.ttlMs = ttlMs;
        this.maxStaged = maxStaged;
        this.postTime = postTime;
    }

    /** Keep the last confirmed target while offline. Only the worker may confirm a live route. */
    public synchronized boolean confirmTarget(String token) {
        if (token == null || token.isBlank() || !token.equals(target)) {
            entries.clear();
            target = token == null || token.isBlank() ? null : token;
            return false;
        }
        return true;
    }

    public synchronized boolean hasTarget() { return target != null; }

    /**
     * Evaluates whether an incoming ACTION_NOTIFICATION_PUSH bundle represents an ordinary user
     * notification eligible for short-disconnect staging. Excludes switch-change control intents,
     * SmartEdge live notifications, VoIP/call ringing, alarms, and system clock reminders.
     */
    public static boolean isEligibleForStaging(
            String switchChangeType,
            String livePushType,
            boolean wechatCall,
            boolean noWechatCall,
            String packageName,
            String category) {
        if (switchChangeType != null && !switchChangeType.isEmpty()) return false;
        if ("LIVE_NOTIFICATION_PUSH".equals(livePushType)) return false;
        if (NotificationDndPolicy.isCall(category, wechatCall, noWechatCall)) return false;
        if (TargetProfile.CLOCK.packageName.equals(packageName)) return false;
        if (NotificationDndPolicy.CATEGORY_ALARM.equals(category)) {
            return false;
        }
        return true;
    }

    /**
     * Derives a stable deduplication key from Huawei Health notification bundle fields.
     * Prefers Android's StatusBarNotification key when present so updates replace in-place
     * and phone-side removals match accurately.
     */
    public static String dedupKey(
            String notyKey,
            String altKey,
            String packageName,
            String title,
            String text) {
        if (notyKey != null && !notyKey.isEmpty()) return notyKey;
        if (altKey != null && !altKey.isEmpty()) return altKey;
        String pkg = packageName == null ? "" : packageName;
        String t = title == null ? "" : title;
        String body = text == null ? "" : text;
        return pkg + "|" + t + "|" + body;
    }

    /**
     * Stages a notification, pruning expired entries first. If {@code dedupKey} is already
     * staged, replaces it and refreshes its position/timestamp. If capacity exceeds
     * {@code maxStaged}, evicts the oldest entry.
     */
    public synchronized int stage(String dedupKey, T payload, long nowElapsedMs, boolean originallySilent) {
        if (frozen || dedupKey == null || dedupKey.isEmpty() || payload == null) return entries.size();
        pruneExpiredLocked(nowElapsedMs);
        Entry<T> previous = entries.get(dedupKey);
        if (previous != null && postTime.applyAsLong(previous.payload()) > postTime.applyAsLong(payload)) {
            return entries.size(); // Delayed native post cannot replace a newer silent proxy (or vice versa).
        }
        entries.remove(dedupKey);
        entries.put(dedupKey, new Entry<>(dedupKey, payload, nowElapsedMs, originallySilent, ++revision));
        while (entries.size() > maxStaged) {
            Iterator<Map.Entry<String, Entry<T>>> it = entries.entrySet().iterator();
            if (it.hasNext()) {
                it.next();
                it.remove();
            }
        }
        return entries.size();
    }

    public synchronized boolean hasPendingDelivery(long now) {
        pruneExpiredLocked(now);
        return inFlightKey != null || !entries.isEmpty();
    }

    /** Serializes an online replacement with any still-queued or in-flight replay of its key. */
    public synchronized boolean replacePending(String key, T payload, long now, boolean originallySilent) {
        pruneExpiredLocked(now);
        if (key == null || payload == null || (!entries.containsKey(key) && !key.equals(inFlightKey))) return false;
        stage(key, payload, now, originallySilent);
        return true;
    }

    /**
     * Re-stages an unsent item (e.g. if the watch disconnects mid-flush), preserving its
     * original timestamp so the 1-minute TTL is never artificially extended.
     */
    public synchronized boolean restageIfFresh(
            String dedupKey, T payload, long originalStagedAtElapsedMs, boolean originallySilent, long nowElapsedMs) {
        if (frozen || dedupKey == null || dedupKey.isEmpty() || payload == null) return false;
        pruneExpiredLocked(nowElapsedMs);
        if (isExpired(originalStagedAtElapsedMs, nowElapsedMs)) return false;
        if (entries.containsKey(dedupKey)) return false;
        entries.put(dedupKey, new Entry<>(dedupKey, payload, originalStagedAtElapsedMs, originallySilent, ++revision));
        while (entries.size() > maxStaged) {
            Iterator<Map.Entry<String, Entry<T>>> it = entries.entrySet().iterator();
            if (it.hasNext()) {
                it.next();
                it.remove();
            }
        }
        return true;
    }

    /** Removes a staged notification when dismissed on the phone before watch reconnect. */
    public synchronized boolean removeByKey(String dedupKey) {
        if (dedupKey == null || dedupKey.isEmpty()) return false;
        return entries.remove(dedupKey) != null;
    }

    /** An unversioned host DELETE cannot cancel a versioned post. The listener has the real post time. */
    public synchronized boolean cancelPosted(String key, long removedPostTime) {
        return removeMatching(key, payload -> {
            long posted = postTime.applyAsLong(payload);
            return posted > 0 && removedPostTime >= posted;
        });
    }

    /** Generation-aware cancellation: an old removal must not erase a newer replacement. */
    public synchronized boolean removeMatching(String key, java.util.function.Predicate<T> predicate) {
        Entry<T> entry = entries.get(key);
        if (entry == null || !predicate.test(entry.payload())) return false;
        entries.remove(key);
        return true;
    }

    /** Clears all staged notifications (e.g., when toggle is disabled or bridge closes). */
    public synchronized void clear() {
        entries.clear();
    }

    public synchronized int size(long nowElapsedMs) {
        pruneExpiredLocked(nowElapsedMs);
        return entries.size();
    }

    public synchronized boolean isEmpty(long nowElapsedMs) {
        pruneExpiredLocked(nowElapsedMs);
        return entries.isEmpty();
    }

    /**
     * Drains all non-expired staged notifications in chronological order (oldest -> newest)
     * and assigns vibration flags:
     * - At most ONE notification is allowed to vibrate ({@code forceSilent = false}), chosen as
     *   the newest notification that was not already originally silent.
     * - All other staged notifications are marked {@code forceSilent = true}.
     * - If all staged notifications were already originally silent, all remain silent.
     */
    public synchronized List<DeliveryItem<T>> drainForDelivery(long nowElapsedMs) {
        List<DeliveryItem<T>> out = snapshotForDelivery(nowElapsedMs);
        entries.clear();
        return out;
    }

    /**
     * Plans paced delivery without removing unsent items. Cancelling a timer on disconnect
     * therefore retains the original timestamp, deletion identity and capacity limit.
     */
    public List<DeliveryItem<T>> snapshotForDelivery(long nowElapsedMs) {
        return snapshotForDelivery(nowElapsedMs, ignored -> false);
    }

    /** An online replacement under a real cooldown must leave the vibration slot to another app. */
    public List<DeliveryItem<T>> snapshotForDelivery(long nowElapsedMs,
                                                    java.util.function.Predicate<T> quietNow) {
        List<Entry<T>> snapshot;
        synchronized (this) {
            pruneExpiredLocked(nowElapsedMs);
            if (entries.isEmpty()) return List.of();
            snapshot = new ArrayList<>(entries.values());
        }

        int vibratingIndex = -1;
        for (int i = snapshot.size() - 1; i >= 0; i--) {
            if (!snapshot.get(i).originallySilent() && !quietNow.test(snapshot.get(i).payload())) {
                vibratingIndex = i;
                break;
            }
        }

        List<DeliveryItem<T>> out = new ArrayList<>(snapshot.size());
        for (int i = 0; i < snapshot.size(); i++) {
            Entry<T> e = snapshot.get(i);
            boolean forceSilent = (i != vibratingIndex);
            out.add(new DeliveryItem<>(e.dedupKey(), e.payload(), e.stagedAtElapsedMs(),
                    e.originallySilent(), forceSilent, e.revision()));
        }
        return out;
    }

    /**
     * Invoked by the single delivery worker. Keep the entry available to cancellation or
     * replacement during the host call. Only a successful submission consumes its revision.
     */
    public Submission deliverIfCurrent(DeliveryItem<T> item, long nowElapsedMs,
                                    java.util.function.BooleanSupplier submit) {
        return submitIfCurrent(item, nowElapsedMs, () -> submit.getAsBoolean() ? Submission.ACCEPTED : Submission.FAILED);
    }

    /** Unobserved submissions must not be retried or counted as successful deliveries. */
    public Submission submitIfCurrent(DeliveryItem<T> item, long nowElapsedMs, Supplier<Submission> submit) {
        synchronized (this) {
            pruneExpiredLocked(nowElapsedMs);
            Entry<T> current = entries.get(item.dedupKey());
            if (current == null || current.revision() != item.revision()) return Submission.GONE;
            inFlightKey = item.dedupKey();
        }
        Submission result = Submission.FAILED;
        try {
            result = submit.get();
            return result;
        } finally {
            synchronized (this) {
                inFlightKey = null;
                Entry<T> current = entries.get(item.dedupKey());
                if (result != Submission.FAILED && current != null && current.revision() == item.revision())
                    entries.remove(item.dedupKey());
            }
        }
    }

    /** Drops expired payloads and returns the delay until the next one must be released. */
    public synchronized long nextExpiryDelay(long nowElapsedMs) {
        pruneExpiredLocked(nowElapsedMs);
        long delay = Long.MAX_VALUE;
        for (Entry<T> entry : entries.values()) {
            long age = nowElapsedMs - entry.stagedAtElapsedMs();
            delay = Math.min(delay, ttlMs - age + 1);
        }
        return entries.isEmpty() ? -1 : delay;
    }

    /** Atomically claims only the still-current item immediately before dispatch. */
    public synchronized boolean takeForDelivery(DeliveryItem<T> item, long nowElapsedMs) {
        if (!isCurrent(item, nowElapsedMs)) return false;
        entries.remove(item.dedupKey());
        return true;
    }

    public synchronized boolean isCurrent(DeliveryItem<T> item, long nowElapsedMs) {
        pruneExpiredLocked(nowElapsedMs);
        Entry<T> current = entries.get(item.dedupKey());
        return current != null && current.revision() == item.revision();
    }

    private void pruneExpiredLocked(long nowElapsedMs) {
        Iterator<Map.Entry<String, Entry<T>>> it = entries.entrySet().iterator();
        while (it.hasNext()) {
            Entry<T> e = it.next().getValue();
            if (isExpired(e.stagedAtElapsedMs(), nowElapsedMs)) {
                it.remove();
            }
        }
    }

    private boolean isExpired(long stagedAtElapsedMs, long nowElapsedMs) {
        long age = nowElapsedMs - stagedAtElapsedMs;
        return age < 0L || age > ttlMs;
    }
}

package io.github.watchlink.live;

import java.util.*;

/** Worker-confined UMS identities. A type is a category, never an instance identifier. */
public final class UmsSourceState {
    public record Selector(int type, String widget) {
        public Selector { widget = widget == null ? "" : widget; }
    }
    public record Snapshot(List<LiveWindowPayload> payloads, Set<String> retained, boolean complete) {}
    private static final int LIMIT = 128;
    private static final class Push {
        Selector selector;
        LiveWindowPayload payload;
        String decision;
        String decisionAtPush;
        long seen;
        boolean observedInDecision;
        Push(Selector selector, LiveWindowPayload payload, long now) {
            this.selector = selector; this.payload = payload; seen = now;
        }
    }
    private final Map<String, Push> pushes = new LinkedHashMap<>();
    private final Map<String, LiveWindowPayload> decisions = new LinkedHashMap<>();
    private record Tombstone(LiveWindowPayload removed, long until) {}
    private final Map<String, Tombstone> tombstones = new LinkedHashMap<>();
    private static final long PUSH_VISIBILITY_GRACE_MS = 5_000L;
    // Only a new, identified push can renew this lease. Re-reading an empty provider cannot.
    static final long ORDER_PUSH_TIMEOUT_MS = 5 * 60_000L;
    private static final long DELETE_HOLD_MS = 30_000L;
    public boolean known(String key) {
        return tombstones.containsKey(key) || decisions.containsKey(key) || pushes.containsKey(key)
                || pushes.values().stream().anyMatch(p -> key.equals(p.decision));
    }
    private static boolean sameGeneration(LiveWindowPayload a, LiveWindowPayload b) {
        return a.packageName().equals(b.packageName()) && a.businessKind().equals(b.businessKind())
                && a.taskIdentity().equals(b.taskIdentity()) && a.deliveryIdentity().equals(b.deliveryIdentity())
                && a.pickupIdentity().equals(b.pickupIdentity());
    }
    private final Set<String> retired = new HashSet<>();

    private static boolean standaloneOrder(LiveWindowPayload p) {
        return p.stableKey().startsWith("ums:push:order:") && LiveDeliverySources.eligible(p)
                && DeliveryIdentity.valid(p.deliveryIdentity()) && PantanalFluidParser.isConcretePackage(p.packageName());
    }

    public long nextOrderExpiryDelay(long now) {
        long delay = Long.MAX_VALUE;
        for (Push p : pushes.values()) {
            if (p.decision == null && standaloneOrder(p.payload))
                delay = Math.min(delay, ORDER_PUSH_TIMEOUT_MS - (now - p.seen));
        }
        return delay == Long.MAX_VALUE ? -1L : Math.max(0, delay);
    }

    public LiveWindowPayload push(Selector selector, LiveWindowPayload payload, long now) {
        // A real subsequent push is a new observation, unlike a reread of an unchanged database row.
        tombstones.remove(payload.stableKey());
        retired.remove(payload.stableKey());
        if (DeliveryIdentity.valid(payload.deliveryIdentity()))
            tombstones.remove("ums:push:order:" + payload.deliveryIdentity());
        Push p = pushes.get(payload.stableKey());
        if (p == null) {
            if (pushes.size() >= LIMIT) return null;
            p = new Push(selector, payload, now); pushes.put(payload.stableKey(), p);
        } else {
            if (!p.payload.taskIdentity().equals(payload.taskIdentity())) p.decision = null;
            p.selector = selector; p.payload = payload; p.seen = now;
        }
        // Fully identified decisions can be forwarded immediately; unidentified UI templates only
        // invalidate the provider snapshot. They must not create a second, uncloseable watch card.
        if (!payload.stableKey().contains("ums:push:")) p.decision = payload.stableKey();
        bind(p);
        if (p.decision != null) tombstones.remove(p.decision);
        if (p.decision == null && !payload.isGameFlashback() && !standaloneOrder(payload)) return null;
        LiveWindowPayload baseline = decisions.get(p.decision);
        p.observedInDecision = baseline != null;
        p.decisionAtPush = baseline == null ? null : baseline.contentFingerprint();
        return payload.withStableKey(p.decision == null ? payload.stableKey() : p.decision);
    }

    private void bind(Push push) {
        if (decisions.containsKey(push.payload.stableKey())) { push.decision = push.payload.stableKey(); return; }
        if (push.decision != null) return;
        LiveWindowPayload match = null;
        for (LiveWindowPayload row : decisions.values()) {
            if (!sameTask(push.payload, row)) continue;
            if (match != null) return; // Ambiguity is not evidence for merging two orders.
            match = row;
        }
        if (match != null) {
            push.decision = match.stableKey();
            retired.add(push.payload.stableKey());
        }
    }
    public static boolean sameTask(LiveWindowPayload a, LiveWindowPayload b) {
        if (!a.packageName().equals(b.packageName()) || !a.businessKind().equals(b.businessKind())) return false;
        if (!a.taskIdentity().isEmpty() || !b.taskIdentity().isEmpty())
            return !a.taskIdentity().isEmpty() && a.taskIdentity().equals(b.taskIdentity());
        if (!a.pickupIdentity().isEmpty() || !b.pickupIdentity().isEmpty())
            return !a.pickupIdentity().isEmpty() && a.pickupIdentity().equals(b.pickupIdentity());
        // Text/ETA similarity alone cannot establish that two simultaneous orders are the same.
        return a.stableKey().equals(b.stableKey());
    }
    public Snapshot scan(List<LiveWindowPayload> rows, Set<String> unknown, boolean complete, long now) {
        Set<String> unknownKeys = new HashSet<>(unknown);
        Set<String> present = new HashSet<>();
        for (LiveWindowPayload p : rows) present.add(p.stableKey());
        boolean authoritative = complete;
        tombstones.entrySet().removeIf(e -> now >= e.getValue().until
                || authoritative && !standaloneOrder(e.getValue().removed)
                && !present.contains(e.getKey()) && !unknownKeys.contains(e.getKey()));
        List<LiveWindowPayload> accepted = new ArrayList<>();
        for (LiveWindowPayload p : rows) {
            Tombstone t = tombstones.get(p.stableKey());
            // A withdrawn push can still arrive in the next provider result under the service key.
            if (t == null && DeliveryIdentity.valid(p.deliveryIdentity()))
                t = tombstones.get("ums:push:order:" + p.deliveryIdentity());
            if (t != null && sameGeneration(t.removed, p)) { unknownKeys.remove(p.stableKey()); continue; }
            tombstones.remove(p.stableKey()); accepted.add(p);
        }
        unknownKeys.removeAll(tombstones.keySet());
        rows = accepted;
        if (complete) decisions.keySet().removeIf(key -> !unknownKeys.contains(key));
        for (LiveWindowPayload p : rows) {
            if (decisions.size() < LIMIT || decisions.containsKey(p.stableKey())) decisions.put(p.stableKey(), p);
            else complete = false;
        }
        Map<String, LiveWindowPayload> result = new LinkedHashMap<>();
        for (LiveWindowPayload p : rows) result.put(p.stableKey(), p);
        Map<String, Long> selectedPushTimes = new HashMap<>();
        Iterator<Push> it = pushes.values().iterator();
        while (it.hasNext()) {
            Push p = it.next();
            if (p.decision == null && standaloneOrder(p.payload) && now - p.seen >= ORDER_PUSH_TIMEOUT_MS) {
                retired.add(p.payload.stableKey());
                it.remove();
                continue;
            }
            bind(p);
            LiveWindowPayload current = decisions.get(p.decision);
            if (result.containsKey(p.decision)) p.observedInDecision = true;
            if (complete && p.decision != null && !result.containsKey(p.decision)
                    && !unknownKeys.contains(p.decision) && !p.observedInDecision
                    && now - p.seen < PUSH_VISIBILITY_GRACE_MS) {
                result.put(p.decision, p.payload.withStableKey(p.decision));
                continue;
            }
            if (current != null && !sameTask(p.payload, current)) { it.remove(); continue; }
            if (now - p.seen >= LiveWindowTracker.DEFAULT_ORPHAN_TIMEOUT_MS
                    || (complete && p.decision != null && !result.containsKey(p.decision) && !unknownKeys.contains(p.decision))) {
                it.remove(); continue;
            }
            // A live push can precede the provider update. Re-reading the unchanged row is not
            // evidence that its old template is newer; a genuinely changed row ends this hold.
            LiveWindowPayload row = decisions.get(p.decision);
            if (p.decisionAtPush != null && row != null) {
                if (!p.decisionAtPush.equals(row.contentFingerprint())) p.decisionAtPush = null;
                else if (result.containsKey(p.decision) && p.seen >= selectedPushTimes.getOrDefault(p.decision, Long.MIN_VALUE)) {
                    result.put(p.decision, p.payload.withStableKey(p.decision));
                    selectedPushTimes.put(p.decision, p.seen);
                }
            }
            // A mapped push is represented by its authoritative decision row, including its removal.
            if (p.decision == null && (p.payload.isGameFlashback() || standaloneOrder(p.payload)))
                result.putIfAbsent(p.payload.stableKey(), p.payload);
            else if (p.decision != null && !result.containsKey(p.decision) && !complete) unknownKeys.add(p.decision);
        }
        Set<String> retained = new HashSet<>(unknownKeys);
        retained.addAll(result.keySet());
        return new Snapshot(List.copyOf(result.values()), Set.copyOf(retained), complete);
    }
    public Set<String> remove(Selector selector) { return remove(selector, 0); }
    public Set<String> remove(Selector selector, long now) {
        return remove(selector, "", now);
    }
    public Set<String> remove(Selector selector, String capturedKey, long now) {
        List<Push> matches = new ArrayList<>();
        for (Push p : pushes.values()) {
            if (!p.selector.equals(selector)) continue;
            String key = !capturedKey.isEmpty() && p.payload.isGameFlashback()
                    ? LiveWindowPayload.GAME_FLASHBACK_KEY_PREFIX + capturedKey : capturedKey;
            if (!key.isEmpty() && !key.equals(p.payload.stableKey()) && !key.equals(p.decision)) continue;
            matches.add(p);
        }
        if (matches.size() != 1) return Set.of(); // Removal lacks cardId; a shared type/widget must be reconciled.
        Push p = matches.get(0); pushes.remove(p.payload.stableKey());
        String key = p.decision == null ? p.payload.stableKey() : p.decision;
        if (tombstones.size() >= LIMIT) tombstones.remove(tombstones.keySet().iterator().next());
        tombstones.put(key, new Tombstone(decisions.getOrDefault(key, p.payload), now + DELETE_HOLD_MS));
        decisions.remove(key);
        return Set.of(key);
    }
    public Set<String> takeRetired() { Set<String> keys = Set.copyOf(retired); retired.clear(); return keys; }
    public void clearGroup(boolean games) {
        pushes.values().removeIf(p -> p.payload.isGameFlashback() == games);
        decisions.values().removeIf(p -> p.isGameFlashback() == games);
        tombstones.values().removeIf(t -> t.removed.isGameFlashback() == games);
        retired.removeIf(key -> key.startsWith(LiveWindowPayload.GAME_FLASHBACK_KEY_PREFIX) == games);
    }
    public void clear() { pushes.clear(); decisions.clear(); tombstones.clear(); retired.clear(); }
}

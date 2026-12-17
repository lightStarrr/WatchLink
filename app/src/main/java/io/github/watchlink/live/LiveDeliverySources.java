package io.github.watchlink.live;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/** Worker-confined delivery correlation. Presence refresh is not a new business state. */
public final class LiveDeliverySources {
    private static final int MAX_ALIASES = 128;
    private static final class Alias {
        final Group group;
        final String key;
        LiveWindowPayload payload;
        long seen;
        Alias(Group group, LiveWindowPayload p, long now) {
            this.group = group; key = p.stableKey(); payload = p; seen = now;
        }
    }
    private static final class Group {
        final String identity;
        final String canonical;
        final Map<String, Alias> members = new LinkedHashMap<>();
        LiveWindowPayload last;
        int stage;
        boolean awaitingFresh;
        Group(String identity) { this.identity = identity; canonical = "delivery:" + identity; }
    }
    private final Map<String, Alias> aliases = new HashMap<>();
    private final Map<String, Group> groups = new HashMap<>();

    public static boolean eligible(LiveWindowPayload p) {
        return "DELIVERY".equals(p.businessKind()) && !p.isGameFlashback()
                && ("UMS".equals(p.source()) || "DAEMON".equals(p.source()));
    }
    private static String identity(LiveWindowPayload p) {
        // Namespacing also prevents a supplied order token from colliding across business packages.
        return DeliveryIdentity.digest(p.packageName() + '\0' +
                (DeliveryIdentity.valid(p.deliveryIdentity()) ? "order:" + p.deliveryIdentity() : "source:" + p.stableKey()));
    }
    public static String keyFor(LiveWindowPayload p) { return "delivery:" + identity(p); }
    public boolean canTrack(String key) { return aliases.containsKey(key) || aliases.size() < 128; }
    public boolean contains(String key) { return aliases.containsKey(key); }
    public int groupCount() { return groups.size(); }

    public List<LiveWindowPayload> upsert(LiveWindowPayload p, long now) {
        List<LiveWindowPayload> result = new ArrayList<>();
        Alias a = aliases.get(p.stableKey());
        String identity = identity(p);
        if (a != null && (!eligible(p) || !a.group.identity.equals(identity))) {
            result.addAll(remove(p.stableKey())); a = null;
        }
        if (!eligible(p) || (a == null && aliases.size() >= MAX_ALIASES)) {
            result.add(p); return result;
        }
        boolean first = a == null;
        boolean changed = first || !a.payload.contentFingerprint().equals(p.contentFingerprint());
        Group g;
        if (first) {
            g = groups.computeIfAbsent(identity, Group::new);
            a = new Alias(g, p, now); aliases.put(a.key, a); g.members.put(a.key, a);
        } else { g = a.group; a.payload = p; a.seen = now; }
        int stage = DeliveryStage.of(p);
        boolean newer = g.last == null || p.observedElapsed() > g.last.observedElapsed();
        boolean late = g.last != null && p.observedElapsed() >= 0 && p.observedElapsed() < g.last.observedElapsed();
        // A terminal order without an ID cannot pin a reused notification to "delivered" forever.
        if (!late && !DeliveryIdentity.valid(p.deliveryIdentity()) && changed && g.stage == 6
                && (stage == 1 || stage == 2)) g.stage = 0;
        boolean olderStage = stage > 0 && stage < g.stage;
        boolean preferUms = g.last != null && "UMS".equals(p.source()) && !"UMS".equals(g.last.source());
        boolean select = !late && !olderStage && (g.last == null || g.awaitingFresh || stage > g.stage
                || changed && (!first || newer || preferUms));
        if (select) {
            g.stage = Math.max(g.stage, stage);
            g.last = p.withStableKey(g.canonical);
            g.awaitingFresh = false;
        }
        if (g.last != null && !g.awaitingFresh) result.add(g.last);
        return result;
    }

    public List<LiveWindowPayload> remove(String key) { return removeMatching(a -> a.key.equals(key)); }
    /** Forget a revoked display even when an older, still authorized alias exists.
     * Only a fresh source observation may select a replacement. */
    public void forgetRevoked(Predicate<LiveWindowPayload> revoked) {
        for (Group group : groups.values()) {
            if (group.last != null && revoked.test(group.last)) {
                group.last = null;
                group.stage = 0;
                group.awaitingFresh = true;
            }
        }
        removeMatching(a -> revoked.test(a.payload));
    }
    public List<LiveWindowPayload> reconcile(String prefix, Set<String> present, boolean complete) {
        return complete ? removeMatching(a -> a.key.startsWith(prefix) && !present.contains(a.key)) : List.of();
    }
    public List<LiveWindowPayload> expire(long now, long maxAge) { return removeMatching(a -> now - a.seen >= maxAge); }
    private List<LiveWindowPayload> removeMatching(Predicate<Alias> predicate) {
        Map<String, Group> affected = new LinkedHashMap<>();
        aliases.values().removeIf(a -> {
            if (!predicate.test(a)) return false;
            a.group.members.remove(a.key); affected.put(a.group.identity, a.group); return true;
        });
        List<LiveWindowPayload> result = new ArrayList<>();
        for (Group g : affected.values()) {
            if (g.members.isEmpty()) {
                groups.remove(g.identity);
                if (g.last != null) result.add(g.last.withOperation(LiveWindowPayload.OP_CLOSE));
            } else if (!g.awaitingFresh && g.last != null) {
                // Do not roll back to an old preparation snapshot when the newer notification closes.
                result.add(g.last);
            }
        }
        return result;
    }
    public String touch(String key, long now) {
        Alias a = aliases.get(key);
        if (a == null) return key;
        a.seen = Math.max(a.seen, now); return a.group.canonical;
    }
    public void disconnected() { for (Group g : groups.values()) g.awaitingFresh = true; }
    public void clear() { aliases.clear(); groups.clear(); }
}

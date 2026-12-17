package io.github.watchlink.xposed;

import io.github.watchlink.alarm.probe.DeviceToken;
import io.github.watchlink.alarm.probe.TargetProfile;
import io.github.watchlink.timer.TimerRing;
import io.github.watchlink.validation.DailyAlarmWire;
import io.github.watchlink.validation.HuaweiReminderService;
import io.github.watchlink.validation.PhoneRingWire;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;

/**
 * Health-side single active reminder state machine supporting both Clock and Calendar sources.
 * Correlates both the unobfuscated ExternalPhoneService Intent path and optional SDK wire observation,
 * guaranteeing at-most-once SNOOZE/DISMISS delivery routed strictly back to the originating host.
 */
final class DailyAlarmObservation {
    static final long WINDOW = DailyAlarmWire.MAX_WINDOW;
    private static final long CLOSE_WAIT = 5_000;
    private static final int MAX_RECENT = 128;

    record Evidence(TargetProfile source, String run, int reminder, String kind,
                    long wall, long elapsed, String actionSource) {
        Evidence(TargetProfile source, String run, int reminder, String kind, long wall, long elapsed) {
            this(source, run, reminder, kind, wall, elapsed, "");
        }

        @Override public String toString() { return kind; }
    }

    private static final class Seen {
        final int reminder;
        final long expires;
        Session retry;
        Seen(int reminder, long expires) { this.reminder = reminder; this.expires = expires; }
    }

    // A clock DB snapshot can delay an alarm past an unrelated calendar or countdown OPEN.
    private enum Stream { ALARM, CALENDAR, TIMER }
    private final Map<Stream, Long> lastArm = new EnumMap<>(Stream.class);
    private final Map<String, Seen> recent = new HashMap<>();
    private Session current;
    // Separate from active(): expiration must not erase the safety-close obligation.
    private Session safetyClose;

    record Owner(TargetProfile source, String run, int reminder, String device, long start) {
        boolean matches(TargetProfile source, String run, int reminder) {
            return this.source == source && this.reminder == reminder && this.run.equals(run);
        }

        long remaining(long now) { return Math.max(0L, WINDOW - (now - start)); }

        boolean matchesRoute(String connectedToken) {
            if (device == null) return true; // The degraded service-only path has no SDK device ID.
            if (connectedToken == null) return false;
            try { return DeviceToken.of(device).equals(connectedToken); }
            catch (Exception unavailable) { return false; }
        }

        @Override public String toString() { return "ReminderOwner(" + source + ")"; }
    }

    private static final class Session {
        final Owner owner;
        final TargetProfile source;
        final String run;
        final int reminder;
        final DailyOpenTime time;
        final String openIdentifier;
        final CooperativeSessionMatch open, close;
        final boolean sdkAvailable, snoozeOffered;
        long end;
        boolean ending, closed, serviceReceived, directDispatched, outbound;
        String answeredAction;
        boolean sdkAnswered, intentAnswered, accepted;
        String dispatchStatus = "SENT";

        Session(TargetProfile source, String run, int reminder, String device, String openIdentifier,
                DailyOpenTime time, boolean sdkAvailable) {
            this.owner = new Owner(source, run, reminder, device, time.start());
            this.source = source;
            this.run = run;
            this.reminder = reminder;
            this.openIdentifier = openIdentifier;
            this.snoozeOffered = !openIdentifier.equals(HuaweiReminderService.dailyIdentifier(run, reminder, 0));
            this.time = time;
            this.end = time.start() + WINDOW;
            this.sdkAvailable = sdkAvailable && device != null && !device.isEmpty();
            this.open = this.sdkAvailable ? new CooperativeSessionMatch(device, reminder, false) : null;
            this.close = this.sdkAvailable ? new CooperativeSessionMatch(device, reminder, true) : null;
        }

        boolean dispatched() {
            return serviceReceived || directDispatched;
        }

        boolean matches(TargetProfile source, String run, int reminder) {
            return owner.matches(source, run, reminder);
        }
    }

    synchronized boolean active(long wall, long elapsed) {
        if (current != null && (elapsed < current.time.start() || elapsed >= current.end
                || wall < current.time.at() || wall - current.time.at() >= WINDOW)) {
            current = null;
        }
        return current != null;
    }

    synchronized String arm(String run, int reminder, long at, long start, String device,
                            String identifier, long wall, long elapsed, boolean sdkAvailable) {
        return arm(TargetProfile.CLOCK, run, reminder, at, start, device, identifier, wall, elapsed, sdkAvailable);
    }

    synchronized String arm(TargetProfile source, String run, int reminder, long at, long start, String device,
                            String identifier, long wall, long elapsed, boolean sdkAvailable) {
        return arm(source, run, reminder, new DailyOpenTime(at, start), device, identifier, wall, elapsed, sdkAvailable);
    }

    synchronized String arm(TargetProfile source, String run, int reminder, DailyOpenTime time, String device,
                            String identifier, long wall, long elapsed, boolean sdkAvailable) {
        if (source == null || !source.isAlertSource() || reminder <= 0
                || !validOpenIdentifier(run, reminder, identifier)
                || !time.fresh(source, reminder, wall, elapsed)) {
            return "UNAVAILABLE";
        }
        long at = time.at(), start = time.start();
        active(wall, elapsed);
        recent.values().removeIf(item -> item.expires <= elapsed);
        Seen seen = recent.get(run);
        boolean retry = seen != null && seen.retry != null
                && sameOpen(seen.retry, source, run, reminder, at, start, identifier);
        if (seen != null && !retry) return null;
        Stream stream = source == TargetProfile.CALENDAR ? Stream.CALENDAR
                : TimerRing.timerNotice(reminder) ? Stream.TIMER : Stream.ALARM;
        if ((!retry && recent.size() >= MAX_RECENT) || start < lastArm.getOrDefault(stream, -1L))
            return "UNAVAILABLE";
        boolean usedId = recent.values().stream().anyMatch(item -> item != seen && item.reminder == reminder);
        // Only the worker may consume a pending close. An SDK callback expiring current
        // between the worker's check and arm() must never let us overwrite its owner.
        if (!usedId && safetyClose != null && !safetyClose.ending && !safetyClose.closed) return "BUSY";
        recent.put(run, new Seen(reminder, elapsed + WINDOW));
        if (usedId || (sdkAvailable && (device == null || device.isEmpty()))) {
            return "UNAVAILABLE";
        }
        lastArm.put(stream, start);
        current = new Session(source, run, reminder, device, identifier, time, sdkAvailable);
        safetyClose = current;
        return "READY";
    }

    private static boolean sameOpen(Session session, TargetProfile source, String run, int reminder,
                                    long at, long start, String identifier) {
        return session.matches(source, run, reminder) && session.time.at() == at && session.time.start() == start
                && session.openIdentifier.equals(identifier);
    }

    synchronized String deliveryStatus(TargetProfile source, String run, int reminder, long at, long start,
                                       String identifier, long wall, long elapsed) {
        if (!active(wall, elapsed) || !sameOpen(current, source, run, reminder, at, start, identifier)) return null;
        if (current.closed || current.ending) return "ENDED";
        if (current.outbound) return "OUTBOUND";
        if (current.serviceReceived) return "SERVICE_RECEIVED";
        return current.dispatchStatus;
    }

    synchronized void dispatched(String run, int reminder, String status) {
        if (current != null && current.matches(current.source, run, reminder)) {
            current.accepted = true;
            current.dispatchStatus = status;
        }
    }

    /** Only a request which never entered either delivery path may be sent again. */
    synchronized boolean releaseUndispatched(String run, int reminder) {
        if (current == null || current.reminder != reminder || !current.run.equals(run)
                || current.accepted || current.dispatched() || current.outbound) return false;
        Seen seen = recent.get(run);
        if (seen == null) return false;
        seen.retry = current;
        if (safetyClose == current) safetyClose = null;
        current = null;
        return true;
    }

    /** Called only by the deadline/END path; remains usable even after active() expires the session. */
    synchronized boolean claimExpiredClose(TargetProfile source, String run, int reminder, long elapsed) {
        Session pending = safetyClose;
        if (pending == null || !pending.matches(source, run, reminder)
                || elapsed - pending.time.start() < WINDOW) return false;
        safetyClose = null;
        boolean close = !pending.closed && !pending.ending;
        pending.ending = true;
        if (current == pending) current = null;
        return close;
    }

    synchronized Owner owner() { return safetyClose == null ? null : safetyClose.owner; }

    /** Drain an expired owner before admitting another request, including after a wall clock jump. */
    synchronized Owner takeExpired(long wall, long elapsed) {
        if (active(wall, elapsed) || safetyClose == null) return null;
        Owner old = safetyClose.owner;
        return end(old.source(), old.run(), old.reminder(), wall, elapsed) ? old : null;
    }

    private static boolean validOpenIdentifier(String run, int reminder, String identifier) {
        if (identifier == null) return false;
        for (int variant = 0; variant <= 6; variant++) {
            if (identifier.equals(HuaweiReminderService.dailyIdentifier(run, reminder, variant))) return true;
        }
        return false;
    }

    synchronized void markDirectDispatched(String run, int reminder) {
        if (current != null && current.reminder == reminder && current.run.equals(run)
                && !current.ending && !current.closed) {
            current.directDispatched = true;
        }
    }

    synchronized void abort(String run, int reminder) {
        if (current != null && current.reminder == reminder && current.run.equals(run)) {
            if (safetyClose == current) safetyClose = null;
            current = null;
        }
    }

    synchronized boolean end(String run, int reminder, long wall, long elapsed) {
        return end(current == null ? TargetProfile.CLOCK : current.source, run, reminder, wall, elapsed);
    }

    /** Authenticated END may claim its own pending close even after a wall-clock correction. */
    synchronized boolean end(TargetProfile source, String run, int reminder, long wall, long elapsed) {
        recent.values().removeIf(item -> item.expires <= elapsed);
        if (!recent.containsKey(run) && recent.size() < MAX_RECENT) {
            recent.put(run, new Seen(reminder, elapsed + WINDOW));
        }
        Seen seen = recent.get(run);
        if (seen != null && seen.retry != null && seen.retry.matches(source, run, reminder)) seen.retry = null;
        active(wall, elapsed);
        Session pending = safetyClose;
        if (pending == null || !pending.matches(source, run, reminder) || elapsed < pending.time.start()) return false;
        safetyClose = null;
        boolean close = !pending.closed && !pending.ending;
        pending.ending = true;
        pending.end = Math.min(pending.end, elapsed + CLOSE_WAIT);
        return close;
    }

    synchronized Evidence serviceReceived(int reminder, String identifier, long wall, long elapsed) {
        if (!active(wall, elapsed) || current.ending || current.closed || current.serviceReceived
                // A timely OPEN may cross the admission deadline inside startService.
                || !PhoneRingWire.fresh(current.time.verifiedAt(), current.time.verifiedElapsed(), wall, elapsed)
                || current.reminder != reminder || !current.openIdentifier.equals(identifier)) {
            return null;
        }
        current.serviceReceived = true;
        return new Evidence(current.source, current.run, reminder, "SERVICE_RECEIVED", wall, elapsed);
    }

    /** Called from ExternalPhoneService.onStartCommand when action == "alarm_clock_msg_from_device". */
    synchronized Evidence serviceAction(int reminder, int actionCode, long wall, long elapsed) {
        if (!active(wall, elapsed) || !current.dispatched() || current.ending || current.closed
                || current.reminder != reminder) {
            return null;
        }
        String action = actionCode == 1 ? "SNOOZE" : actionCode == 2 ? "DISMISS" : null;
        if (action == null || (actionCode == 1 && !current.snoozeOffered)) return null;
        if (current.answeredAction != null) {
            if (!current.intentAnswered && current.sdkAnswered && action.equals(current.answeredAction)) {
                current.intentAnswered = true;
                return new Evidence(current.source, current.run, reminder, "ACTION_DUAL_CONFIRMED",
                        wall, elapsed, "SDK_AND_INTENT");
            }
            return null;
        }
        // When SDK hooks are active and haven't observed outbound 8/9 yet, wait for verified outbound.
        if (current.sdkAvailable && !current.outbound) return null;
        current.answeredAction = action;
        current.intentAnswered = true;
        return new Evidence(current.source, current.run, reminder, action, wall, elapsed, "INTENT_ONLY");
    }

    /** Called from optional SDK hooks (zcj.sendCommand outbound / DevicesManagementService$8 inbound). */
    synchronized Evidence observe(boolean received, String device, byte[] frame, long wall, long elapsed) {
        if (!active(wall, elapsed) || !current.dispatched() || !current.sdkAvailable) return null;
        String closeKind = current.close.observe(received, device, frame);
        if (closeKind != null) {
            current.closed = true;
            if (safetyClose == current) safetyClose = null;
            current.end = Math.min(current.end, elapsed + CLOSE_WAIT);
            return new Evidence(current.source, current.run, current.reminder, closeKind, wall, elapsed);
        }
        if (current.ending || current.closed) return null;
        if (received && !current.snoozeOffered && WatchCooperativeReport.action(frame) == 1) return null;
        String kind = current.open.observe(received, device, frame);
        if (kind == null) return null;
        if ("OUTBOUND".equals(kind)) {
            current.outbound = true;
            return new Evidence(current.source, current.run, current.reminder, kind, wall, elapsed);
        }
        if ("SNOOZE".equals(kind) || "DISMISS".equals(kind)) {
            if (current.answeredAction != null) {
                if (!current.sdkAnswered && current.intentAnswered && kind.equals(current.answeredAction)) {
                    current.sdkAnswered = true;
                    return new Evidence(current.source, current.run, current.reminder, "ACTION_DUAL_CONFIRMED",
                            wall, elapsed, "SDK_AND_INTENT");
                }
                return null;
            }
            current.answeredAction = kind;
            current.sdkAnswered = true;
            return new Evidence(current.source, current.run, current.reminder, kind, wall, elapsed, "SDK_ONLY");
        }
        return null;
    }

    synchronized void stop() { current = null; safetyClose = null; }
}

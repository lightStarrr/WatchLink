package io.github.watchlink.xposed;

/** Worker-owned schedule for one native ring, including its status-only queries after acceptance. */
final class AlarmDeliveryRetry {
    static final long INTERVAL = 2_000;
    enum Step { SEND, WAIT, EXPIRED, COMPLETE }
    private final long at, start;
    private long last = -1;
    private long lastSentAt, lastSentElapsed;
    private boolean readySeen, accepted, complete;
    private int attempts;
    private String failure;

    AlarmDeliveryRetry(long at, long start) { this.at = at; this.start = start; }

    void sent(long wall, long elapsed) {
        attempts++;
        lastSentAt = wall;
        lastSentElapsed = elapsed;
    }
    int attempts() { return attempts; }
    void accepted() { accepted = true; }
    boolean queryOnly() { return accepted; }
    void confirmed() { accepted = complete = true; }
    void failed(String kind) { if (!accepted) failure = kind; }

    String timeoutResult() {
        if (accepted) return "DELIVERY_UNCONFIRMED";
        if (failure != null) return failure;
        return attempts == 0 ? "FAILED" : "HEALTH_UNANSWERED";
    }

    Step poll(long wall, long elapsed, boolean healthReady) {
        if (complete) return Step.COMPLETE;
        if (!DailyOpenTime.clockFresh(at, start, wall, elapsed))
            return receiptWait(wall, elapsed) > 0 ? Step.WAIT : Step.EXPIRED;
        // One authenticated READY can catch a late receiver. It must not move the regular
        // retry slot, and a burst of READY signals must not cause repeated extra OPENs.
        boolean catchUp = healthReady && !readySeen && !accepted;
        if (healthReady) readySeen = true;
        if (last >= 0 && elapsed - last < INTERVAL) return catchUp ? Step.SEND : Step.WAIT;
        last = elapsed;
        return Step.SEND;
    }

    long nextDelay(long wall, long elapsed) {
        if (!DailyOpenTime.clockFresh(at, start, wall, elapsed)) return receiptWait(wall, elapsed);
        long left = DailyOpenTime.CLOCK_WINDOW - Math.max(wall - at, elapsed - start);
        return Math.max(0, Math.min(INTERVAL - (elapsed - last), left));
    }

    // A very late OPEN may be in flight. Allow one interval for its receipt before sending END.
    // Nothing, including READY, can trigger another send beyond the original deadline.
    private long receiptWait(long wall, long elapsed) {
        if (attempts == 0 || accepted || wall < lastSentAt || elapsed < lastSentElapsed) return 0;
        return Math.max(0, INTERVAL - Math.max(wall - lastSentAt, elapsed - lastSentElapsed));
    }
}

package io.github.watchlink.xposed;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import static org.junit.Assert.*;

public class StartupEventBufferTest {
    @Test public void stoppedCalendarOrTimerIsNotReplayed() {
        var buffer = new StartupEventBuffer<String, String>(4, 15000);
        buffer.put("ring", "start", 1000, 500);
        buffer.put("ring", null, 1001, 501);
        var seen = new ArrayList<String>();
        buffer.attach((key, value) -> seen.add(value), 1002, 502);
        assertTrue(seen.isEmpty());
        assertFalse(buffer.pending(1002, 502));
    }

    @Test public void inFlightOldShowCannotResurrectAStoppedReminder() {
        var buffer = new StartupEventBuffer<String, String>(4, 15000);
        buffer.put("ring", null, 1100, 600);
        // Original show began earlier, but returned after the stop.
        buffer.put("ring", "late completion", 1000, 500);
        var seen = new ArrayList<String>();
        buffer.attach((key, value) -> seen.add(value), 1101, 601);
        assertTrue(seen.isEmpty());
        buffer.put("ring", "new occurrence", 1102, 602);
        assertEquals(List.of("new occurrence"), seen);
    }

    @Test public void latestCardWinsAndRemovedCardStaysRemoved() {
        var buffer = new StartupEventBuffer<String, String>(4, 15000);
        buffer.put("card1", "old", 1000, 500);
        buffer.put("card2", "removed", 1001, 501);
        buffer.put("card1", "latest", 1002, 502);
        buffer.put("card2", null, 1003, 503);
        var seen = new ArrayList<String>();
        buffer.attach((key, value) -> seen.add(key + ":" + value), 1004, 504);
        assertEquals(List.of("card1:latest"), seen);
        buffer.put("card1", null, 1005, 505);
        assertEquals(List.of("card1:latest", "card1:null"), seen);
    }

    @Test public void wakeSupersedesSleepDuringSymbolResolution() {
        var buffer = new StartupEventBuffer<String, String>(4, 15000);
        buffer.put("sleep", "asleep", 1000, 500);
        buffer.put("sleep", "awake", 1005, 505);
        var seen = new ArrayList<String>();
        buffer.attach((key, value) -> seen.add(value), 1006, 506);
        assertEquals(List.of("awake"), seen);
    }

    @Test public void healthEndWinsOverPendingAndDelayedDuplicateOpen() {
        var buffer = new StartupEventBuffer<String, String>(4, 15000);
        buffer.put("source:run", "OPEN", 1000, 500);
        buffer.put("source:run", "END", 1002, 502, true);
        buffer.put("source:run", "OPEN", 1003, 503);
        var seen = new ArrayList<String>();
        buffer.attach((key, value) -> seen.add(value), 1004, 504);
        assertEquals(List.of("END"), seen);
        buffer.put("source:run", "OPEN", 1005, 505);
        assertEquals(List.of("END"), seen);
        buffer.put("source:next", "OPEN", 1006, 506);
        assertEquals(List.of("END", "OPEN"), seen);
    }

    @Test public void terminalCanCancelAnOpenAlreadyQueuedOnTheWorker() {
        var buffer = new StartupEventBuffer<String, String>(4, 15000);
        var queued = new ArrayList<Runnable>();
        var seen = new ArrayList<String>();
        buffer.attach((key, value) -> queued.add(() -> {
            if (value.equals("END") || !buffer.terminated(key)) seen.add(value);
        }), 1000, 500);
        buffer.put("run", "OPEN", 1000, 500);
        buffer.put("run", "END", 1001, 501, true);
        buffer.put("other", "OPEN", 1002, 502);
        queued.forEach(Runnable::run);
        assertEquals(List.of("END", "OPEN"), seen);
    }

    @Test public void originalFreshnessIsCheckedOnBothClocks() {
        for (long[] clocks : new long[][]{{16000, 501}, {1001, 15500}, {999, 501}, {1001, 499}}) {
            var buffer = new StartupEventBuffer<String, String>(4, 15000);
            buffer.put("key", "expired", 1000, 500);
            var seen = new ArrayList<String>();
            buffer.attach((key, value) -> seen.add(value), clocks[0], clocks[1]);
            assertTrue(seen.isEmpty());
        }
    }

    @Test public void capacityIsBoundedAndCloseDropsAllReferences() {
        var buffer = new StartupEventBuffer<String, String>(2, 15000);
        buffer.put("1", "one", 1000, 500);
        buffer.put("2", "two", 1001, 501);
        buffer.put("3", "three", 1002, 502);
        var seen = new ArrayList<String>();
        buffer.attach((key, value) -> seen.add(value), 1003, 503);
        assertEquals(List.of("two", "three"), seen);
        buffer.close();
        buffer.put("4", "four", 1004, 504);
        assertEquals(2, seen.size());
        assertFalse(buffer.pending(1004, 504));
    }

    @Test public void attachAndLiveUpdateHaveAnAtomicHandoff() throws Exception {
        var buffer = new StartupEventBuffer<String, String>(4, 15000);
        buffer.put("card", "initial", 1000, 500);
        var seen = new ArrayList<String>();
        CountDownLatch inReplay = new CountDownLatch(1), updateStarted = new CountDownLatch(1);
        Thread update = new Thread(() -> {
            try {
                if (!inReplay.await(2, TimeUnit.SECONDS)) return;
                updateStarted.countDown();
                buffer.put("card", "update", 1002, 502);
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        update.start();
        buffer.attach((key, value) -> {
            seen.add(value);
            inReplay.countDown();
            try { assertTrue(updateStarted.await(2, TimeUnit.SECONDS)); }
            catch (InterruptedException e) { throw new AssertionError(e); }
        }, 1001, 501);
        update.join(2000);
        assertFalse(update.isAlive());
        assertEquals(List.of("initial", "update"), seen);
    }
}

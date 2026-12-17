package io.github.watchlink.xposed;

import java.util.PriorityQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import static org.junit.Assert.*;

public class ClockRingConfirmationTest {
    static final class Time implements ClockRingConfirmation.Delay {
        record Task(long at, Runnable run) implements Comparable<Task> {
            public int compareTo(Task other) { return Long.compare(at, other.at); }
        }
        long now;
        final PriorityQueue<Task> jobs = new PriorityQueue<>();
        public void post(Runnable job, long delay) { jobs.add(new Task(now + delay, job)); }
        void advance(long until) {
            while (!jobs.isEmpty() && jobs.peek().at() <= until) {
                Task task = jobs.remove(); now = task.at(); task.run().run();
            }
            now = until;
        }
        ClockRingConfirmation create(Executor worker) {
            return new ClockRingConfirmation(worker, this, () -> 1000 + now, () -> 500 + now);
        }
    }

    @Test public void databaseRacesBeyondOldThreeAttemptsRecoverOnce() {
        Time time = new Time();
        var retry = time.create(Runnable::run);
        AtomicInteger attempts = new AtomicInteger(), delivered = new AtomicInteger(), expired = new AtomicInteger();
        retry.start(1000, 500, () -> true, () -> {
            if (attempts.incrementAndGet() <= 4) throw new IllegalStateException("snapshot changed");
            delivered.incrementAndGet(); return true;
        }, error -> expired.incrementAndGet());
        time.advance(15000);
        assertEquals(5, attempts.get());
        assertEquals(1, delivered.get());
        assertEquals(0, expired.get());
        assertTrue(time.jobs.isEmpty());
    }

    @Test public void persistentMismatchExpiresWithoutDeliveringOrRenewingTimestamp() {
        Time time = new Time();
        var retry = time.create(Runnable::run);
        AtomicInteger attempts = new AtomicInteger(), expired = new AtomicInteger();
        retry.start(1000, 500, () -> true, () -> { attempts.incrementAndGet(); return false; },
                error -> expired.incrementAndGet());
        time.advance(30000);
        assertEquals(38, attempts.get());
        assertEquals(1, expired.get());
        assertTrue(time.jobs.isEmpty());
    }

    @Test public void stoppedOrReplacedOccurrenceCannotResumeOldConfirmation() {
        Time time = new Time();
        var retry = time.create(Runnable::run);
        AtomicBoolean current = new AtomicBoolean(true);
        AtomicInteger old = new AtomicInteger(), fresh = new AtomicInteger();
        retry.start(1000, 500, current::get, () -> { old.incrementAndGet(); return false; }, error -> fail());
        current.set(false);
        time.advance(500);
        assertEquals(1, old.get());
        retry.start(1500, 1000, () -> true, () -> { fresh.incrementAndGet(); return true; }, error -> fail());
        time.advance(20000);
        assertEquals(1, old.get());
        assertEquals(1, fresh.get());
    }

    @Test public void replacementCancelsPendingOldAttemptEvenWhenPredicateStillTrue() {
        Time time = new Time();
        var retry = time.create(Runnable::run);
        AtomicInteger old = new AtomicInteger();
        retry.start(1000, 500, () -> true, () -> { old.incrementAndGet(); return false; }, error -> fail());
        retry.start(1000, 500, () -> true, () -> true, error -> fail());
        time.advance(20000);
        assertEquals(1, old.get());
    }

    @Test public void fullWorkerQueueRetriesWithoutBlockingAndCloseCancelsRetry() {
        Time time = new Time();
        AtomicInteger submissions = new AtomicInteger(), delivered = new AtomicInteger();
        var retry = time.create(job -> {
            if (submissions.incrementAndGet() <= 2) throw new RejectedExecutionException();
            job.run();
        });
        retry.start(1000, 500, () -> true, () -> { delivered.incrementAndGet(); return true; }, error -> fail());
        assertEquals(0, delivered.get());
        time.advance(1000);
        assertEquals(1, delivered.get());
        retry.start(2000, 1500, () -> true, () -> false, error -> fail());
        retry.cancel();
        time.advance(20000);
        assertEquals(4, submissions.get());
    }

    @Test public void coldCaptureAndDatabaseRetriesShareOriginalDeadline() {
        Time time = new Time();
        var inbox = new ClockRingInbox<Object, Object>();
        var entry = inbox.begin(new Object(), new Object(), 1000, 500);
        inbox.complete(entry);
        time.advance(12000);
        var retry = time.create(Runnable::run);
        AtomicInteger attempts = new AtomicInteger(), expired = new AtomicInteger();
        inbox.attach(ring -> retry.start(ring.at(), ring.elapsed(), () -> inbox.isCurrent(ring),
                () -> { attempts.incrementAndGet(); return false; }, error -> expired.incrementAndGet()), 13000, 12500);
        time.advance(30000);
        assertEquals(14, attempts.get());
        assertEquals(1, expired.get());
    }

    @Test public void coldCaptureCanRecoverAfterFifteenSecondsOnlyWhileStillCurrent() {
        for (boolean stopped : new boolean[]{true, false}) {
            Time time = new Time();
            var inbox = new ClockRingInbox<Object, Object>();
            var entry = inbox.begin(new Object(), new Object(), 1000, 500);
            inbox.complete(entry);
            time.advance(18000);
            var retry = time.create(Runnable::run);
            AtomicInteger attempts = new AtomicInteger();
            inbox.attach(ring -> retry.start(ring.at(), ring.elapsed(), () -> inbox.isCurrent(ring),
                    () -> attempts.incrementAndGet() == 2, error -> fail()), 19000, 18500);
            if (stopped) inbox.invalidate(entry.service());
            time.advance(31000);
            assertEquals(stopped ? 1 : 2, attempts.get());
            assertTrue(time.jobs.isEmpty());
        }
    }
}

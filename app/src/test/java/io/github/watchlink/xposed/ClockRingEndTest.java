package io.github.watchlink.xposed;

import io.github.watchlink.validation.PhoneRingWire;
import java.util.ArrayDeque;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import static org.junit.Assert.*;

public class ClockRingEndTest {
    private final ClockNovemberOccurrence ring = new ClockNovemberOccurrence(1, 2, 1000, 0, "fixture");
    private final PhoneRingWire.Event start = new PhoneRingWire.Event("a".repeat(64), true, 1000, 500, 5);
    private final ArrayDeque<Runnable> delayed = new ArrayDeque<>();
    private final AtomicInteger rejections = new AtomicInteger();
    private final ClockRingEnd ends = new ClockRingEnd(job -> {
        if (rejections.getAndDecrement() > 0) throw new RejectedExecutionException();
        job.run();
    }, (task, delay) -> delayed.add(task));

    @Test public void failedReadbackKeepsTheSameBindingForLateDestruction() {
        ends.bind(ring, start);
        AtomicInteger attempts = new AtomicInteger();
        assertNull(ends.verifiedStop(ring, 2000, 1500, () -> {
            if (attempts.incrementAndGet() == 1) throw new IllegalStateException("snapshot changed");
            return false;
        }));
        assertEquals(3, attempts.get());
        var end = ends.take(ring, 3000, 2500);
        assertNotNull(end);
        assertFalse(end.ringing());
        assertEquals(start.key(), end.key());
        assertNull(ends.take(ring, 3100, 2600));
    }

    @Test public void rejectedStopRetriesAndDoesNotDuplicateDestroy() {
        ends.bind(ring, start);
        rejections.set(2);
        AtomicInteger count = new AtomicInteger();
        ends.submit(() -> {
            if (ends.verifiedStop(ring, 3000, 2500, () -> true) != null) count.incrementAndGet();
        });
        ends.submit(() -> {
            if (ends.take(ring, 3100, 2600) != null) count.incrementAndGet();
        });
        assertEquals(0, count.get());
        delayed.remove().run();
        delayed.remove().run();
        assertEquals(1, count.get());
    }

    @Test public void delayedStopAndDestroyCannotTakeReplacementEvenIfScheduleIsReused() {
        ends.bind(ring, start);
        rejections.set(1);
        ends.submit(() -> assertNull(ends.verifiedStop(ring, 2000, 1500, () -> true)));
        var next = new ClockNovemberOccurrence(1, 2, 4000, 1, "fixture");
        ends.bind(next, new PhoneRingWire.Event("b".repeat(64), true, 4000, 3500, 5));
        delayed.remove().run();
        assertNull(ends.take(ring, 4100, 3600));
        assertEquals("b".repeat(64), ends.take(next, 4200, 3700).key());
    }

    @Test public void teardownCancelsRejectedWork() {
        rejections.set(1);
        ends.submit(() -> fail("closed"));
        ends.close();
        delayed.remove().run();
        assertTrue(delayed.isEmpty());
    }
}

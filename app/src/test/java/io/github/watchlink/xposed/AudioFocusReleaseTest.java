package io.github.watchlink.xposed;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

public class AudioFocusReleaseTest {
    @Test public void timeoutAndRejectedSchedulingEachAbandonOnce() {
        var release = new AudioFocusRelease();
        var count = new AtomicInteger();
        var task = new AtomicReference<Runnable>();
        release.acquired(count::incrementAndGet, task::set);
        assertEquals(0, count.get());
        task.get().run();
        task.get().run();
        assertEquals(1, count.get());
        release.acquired(count::incrementAndGet, ignored -> { throw new RejectedExecutionException(); });
        release.close();
        assertEquals(2, count.get());
    }

    @Test public void closeReleasesPendingAndLateGrantsAndIgnoresAnOlderTimer() {
        var release = new AudioFocusRelease();
        var count = new AtomicInteger();
        var task = new AtomicReference<Runnable>();
        release.acquired(count::incrementAndGet, task::set);
        Runnable old = task.get();
        release.acquired(count::incrementAndGet, task::set);
        old.run();
        assertEquals(1, count.get());
        release.close();
        release.close();
        task.get().run();
        assertEquals(2, count.get());
        release.acquired(count::incrementAndGet, ignored -> fail("closed"));
        assertEquals(3, count.get());
    }

    @Test public void teardownAndTimerCannotBothReleaseTheSameGrant() throws Exception {
        var release = new AudioFocusRelease();
        var count = new AtomicInteger();
        var task = new AtomicReference<Runnable>();
        release.acquired(count::incrementAndGet, task::set);
        var timer = new Thread(task.get());
        timer.start();
        release.close();
        timer.join();
        assertEquals(1, count.get());
    }
}

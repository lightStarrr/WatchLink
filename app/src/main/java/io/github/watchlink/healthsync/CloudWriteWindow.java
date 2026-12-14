package io.github.watchlink.healthsync;

import java.util.List;
import java.util.function.BooleanSupplier;

/** One import window. Once local-only is requested, every later write in this window keeps it. */
final class CloudWriteWindow {
    interface Publisher {
        void protect(SyncBatch batch) throws Exception;
    }

    interface Task {
        void run() throws Exception;
    }

    interface Transaction {
        void run(Task task) throws Exception;
    }

    private static final class ProtectionRequired extends RuntimeException {}

    private final SyncBatch base;
    private final String source;
    private SyncBatch workout;
    private Task recheck;
    private boolean localOnly;
    private boolean basePublished, workoutPublished;

    CloudWriteWindow(SyncBatch batch) {
        source = batch.source();
        // Workouts can be skipped even after decoding, including when an unrelated
        // wearable owns the interval. Never reserve their shared day totals up front.
        if (batch.workouts().isEmpty()) base = batch;
        else if (batch.records().isEmpty() && batch.scales().isEmpty() && batch.ecgs().isEmpty()) base = null;
        else base = new SyncBatch(source, batch.from(), batch.until(), batch.records(),
                    List.of(), batch.scales(), batch.ecgs());
    }

    void withWorkout(WorkoutRecord row, Task verify, Task work) throws Exception {
        verify.run();
        workout = new SyncBatch(source, row.start(), row.end(), List.of(), List.of(row));
        recheck = verify;
        try {
            work.run();
        } finally {
            workout = null;
            recheck = null;
            workoutPublished = false;
        }
    }

    // A failed native invocation can already have committed in another process.
    // Only discard unpublished candidates, never retract a prior protection.
    void beforeWrite(boolean uploadsAllowed, SyncBatch additionalRows, Publisher policy) throws Exception {
        if (!uploadsAllowed) localOnly = true;
        if (recheck != null) recheck.run();
        if (!localOnly) return;
        if (workout != null && !workoutPublished) {
            policy.protect(workout);
            workoutPublished = true;
        } else if (workout == null && base != null && !basePublished) {
            policy.protect(base);
            basePublished = true;
        }
        if (additionalRows != null) policy.protect(additionalRows);
    }

    void inTransaction(BooleanSupplier uploadsAllowed, SyncBatch additionalRows, Publisher policy,
            Transaction transaction, Task guard, Task write) throws Exception {
        while (true) {
            guard.run();
            beforeWrite(uploadsAllowed.getAsBoolean(), additionalRows, policy);
            try {
                transaction.run(() -> {
                    guard.run();
                    requirePublishedIfDisabled(uploadsAllowed);
                    write.run();
                    guard.run();
                    requirePublishedIfDisabled(uploadsAllowed);
                });
                return;
            } catch (ProtectionRequired rolledBack) {
                // The Room lock has been released. The latched opt-out makes the next attempt
                // publish every affected row before taking the lock again.
            }
        }
    }

    private void requirePublishedIfDisabled(BooleanSupplier uploadsAllowed) {
        boolean protectedRows = workout != null ? workoutPublished : base == null || basePublished;
        if (!protectedRows && !uploadsAllowed.getAsBoolean()) {
            localOnly = true;
            throw new ProtectionRequired();
        }
    }
}

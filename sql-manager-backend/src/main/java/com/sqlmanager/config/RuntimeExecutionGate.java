package com.sqlmanager.config;

import java.util.EnumSet;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** Startup facts are not ownership. A failed/expired owner proof is a one-way latch. */
public class RuntimeExecutionGate {
    public enum Stage {
        SQL_INITIALIZED, SCHEMA_VALIDATED, TASK_RECOVERY_COMPLETE, VALIDATION_RECOVERY_COMPLETE
    }

    private final EnumSet<Stage> completed = EnumSet.noneOf(Stage.class);
    private final LongSupplier monotonicClock;
    private final long validityNanos;
    private boolean ownershipConfirmed;
    private long lastProof;
    private String failure;

    public RuntimeExecutionGate(long proofValidityMillis) {
        this(proofValidityMillis, System::nanoTime);
    }

    public RuntimeExecutionGate(long proofValidityMillis, LongSupplier monotonicClock) {
        if (proofValidityMillis <= 0 || proofValidityMillis > 60000L) {
            throw new IllegalArgumentException("management guard proof validity must be 1..60000 ms");
        }
        this.validityNanos = TimeUnit.MILLISECONDS.toNanos(proofValidityMillis);
        this.monotonicClock = Objects.requireNonNull(monotonicClock, "monotonicClock");
    }

    public synchronized void complete(Stage stage) {
        expireIfNecessary();
        completed.add(Objects.requireNonNull(stage, "stage"));
    }

    /** Only the management lock holder may call this after an actual server-side proof. */
    synchronized void confirmOwnership() {
        expireIfNecessary();
        if (failure != null) { throw unavailable(); }
        lastProof = monotonicClock.getAsLong();
        ownershipConfirmed = true;
    }

    public synchronized void failClosed(String reasonCode) {
        if (failure == null) {
            failure = reasonCode != null && reasonCode.matches("[A-Z0-9_]{1,80}")
                    ? reasonCode : "OWNERSHIP_FAILURE";
        }
    }

    public synchronized void assertOwnershipHeld() {
        expireIfNecessary();
        if (failure != null || !ownershipConfirmed) { throw unavailable(); }
    }

    public synchronized void assertReady() {
        if (!isReady()) { throw unavailable(); }
    }

    public synchronized boolean isReady() {
        expireIfNecessary();
        return failure == null && ownershipConfirmed && completed.size() == Stage.values().length;
    }

    public synchronized String getStateDescription() {
        expireIfNecessary();
        if (failure != null) { return "CLOSED:" + failure; }
        if (!ownershipConfirmed) { return "CLOSED:OWNERSHIP_NOT_CONFIRMED"; }
        EnumSet<Stage> pending = EnumSet.allOf(Stage.class);
        pending.removeAll(completed);
        return pending.isEmpty() ? "READY" : "STARTING:" + pending;
    }

    private void expireIfNecessary() {
        if (ownershipConfirmed && failure == null) {
            long elapsed = monotonicClock.getAsLong() - lastProof;
            if (elapsed < 0L || elapsed >= validityNanos) {
                failure = "OWNERSHIP_PROOF_EXPIRED";
            }
        }
    }

    private IllegalStateException unavailable() {
        return new IllegalStateException("Runtime execution unavailable (" + getStateDescription() + ")");
    }
}

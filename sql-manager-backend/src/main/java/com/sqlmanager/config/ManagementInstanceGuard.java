package com.sqlmanager.config;

import javax.annotation.PreDestroy;
import java.sql.SQLException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** One physical lock session for this JVM; it is never replaced or reacquired. */
public final class ManagementInstanceGuard implements AutoCloseable {
    @FunctionalInterface
    public interface SessionFactory { ManagementLockSession open() throws SQLException; }

    private final RuntimeExecutionGate gate;
    private final SessionFactory factory;
    private final long proofIntervalMillis;
    private final ScheduledExecutorService monitor;
    private ManagementLockSession session;
    private boolean attempted;
    private boolean started;
    private boolean closed;

    public ManagementInstanceGuard(RuntimeExecutionGate gate, SessionFactory factory, long proofIntervalMillis) {
        if (proofIntervalMillis <= 0) { throw new IllegalArgumentException("proof interval must be positive"); }
        this.gate = java.util.Objects.requireNonNull(gate, "gate");
        this.factory = java.util.Objects.requireNonNull(factory, "factory");
        this.proofIntervalMillis = proofIntervalMillis;
        this.monitor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "management-ownership-proof");
            thread.setDaemon(true);
            return thread;
        });
    }

    public synchronized void start() {
        if (started && !closed) { gate.assertOwnershipHeld(); return; }
        if (attempted || closed) { throw new IllegalStateException("Management guard cannot restart in this JVM"); }
        attempted = true;
        try {
            session = factory.open();
            if (!session.acquire()) {
                gate.failClosed("MANAGEMENT_INSTANCE_ALREADY_RUNNING");
                throw new SQLException("session lock refused");
            }
            if (!session.proveHeld()) { throw new SQLException("initial lock proof failed"); }
            // The durable UNCLEAN latch is deliberately claimed BEFORE any business DDL/recovery.
            session.claimOwner();
            if (!session.proveHeld()) { throw new SQLException("post-claim lock proof failed"); }
            gate.confirmOwnership();
            started = true;
            monitor.scheduleWithFixedDelay(this::proveNow, proofIntervalMillis,
                    proofIntervalMillis, TimeUnit.MILLISECONDS);
        } catch (Exception failure) {
            gate.failClosed("MANAGEMENT_GUARD_START_FAILED");
            releaseSession();
            monitor.shutdownNow();
            // Driver messages/causes may contain URL, passwords or tokens. Do not propagate them.
            throw new IllegalStateException("Management guard refused startup: " + gate.getStateDescription()
                    + ". Verify the offline owner initialization/UNCLEAN reconciliation procedure; "
                    + "never automatically clear an owner on startup.");
        }
    }

    synchronized void proveNow() {
        if (!started || closed) { return; }
        try {
            gate.assertOwnershipHeld();
            if (!session.proveHeld()) { throw new SQLException("lock no longer held"); }
            gate.confirmOwnership();
        } catch (Exception failure) {
            gate.failClosed("MANAGEMENT_OWNERSHIP_LOST");
            closed = true;
            releaseSession();
            monitor.shutdown();
        }
    }

    public void assertOwnershipHeld() { gate.assertOwnershipHeld(); }

    @PreDestroy
    @Override
    public synchronized void close() {
        if (closed) { return; }
        closed = true;
        gate.failClosed("MANAGEMENT_GUARD_SHUTDOWN");
        monitor.shutdownNow();
        releaseSession();
        // NO CLEAN write: closing the context does not prove all target JDBC commits drained.
    }

    private void releaseSession() {
        if (session != null) {
            try { session.close(); } catch (SQLException ignored) { }
            session = null;
        }
    }
}

package com.sqlmanager.etl.runtime;

import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.TypedRecord;

import java.io.IOException;
import java.sql.SQLTimeoutException;

/**
 * Single-use synchronous decorator. Filtering never substitutes for source EOF or source close.
 * The executor still owns closing this source and all transaction/commit-ambiguity decisions.
 */
final class ChainRecordSource implements RecordSource {
    private final RecordSource source;
    @FunctionalInterface
    interface Routing { void accept(TypedRecord row, RowConsumer consumer) throws Exception; }
    /** Completion runs only after normal EOF, inside the same failure/cancellation gate. */
    @FunctionalInterface
    interface Completion { void finish(RowConsumer consumer) throws Exception; }

    private final Routing routing;
    private final Completion completion;
    private final Runnable release;
    private final ExecutionHooks hooks;
    private final long startedNanos;
    private final long timeoutNanos;
    private final Object gate = new Object();
    // All lifecycle and failure state is guarded by gate; arbitrary delegate/sink code runs outside it.
    private boolean attempted;
    private boolean reading;
    private boolean inCallback;
    private boolean closing;
    private boolean closed;
    private boolean closeAttempted;
    private Thread reader;
    private Throwable firstFailure;
    private Throwable reportedReadFailure;
    private Throwable closeFailure;

    ChainRecordSource(RecordSource source, TransformChain chain, ExecutionHooks hooks, long startedNanos, int timeoutSeconds) {
        this(source, chain, hooks, startedNanos, timeoutSeconds, null);
    }

    ChainRecordSource(RecordSource source, TransformChain chain, ExecutionHooks hooks, long startedNanos, int timeoutSeconds,
                      NodeMetrics metrics) {
        this(source, chain == null ? null : chain.execution(metrics), hooks, startedNanos, timeoutSeconds);
    }

    private ChainRecordSource(RecordSource source, TransformChain.Execution execution, ExecutionHooks hooks,
                              long startedNanos, int timeoutSeconds) {
        this(source, execution == null ? null : execution::accept,
                execution == null ? null : execution::finish, execution == null ? null : execution::discard,
                hooks, startedNanos, timeoutSeconds);
    }

    static ChainRecordSource route(RecordSource source, Routing routing, ExecutionHooks hooks, long startedNanos, int timeoutSeconds) {
        return route(source, routing, consumer -> { }, hooks, startedNanos, timeoutSeconds);
    }

    static ChainRecordSource route(RecordSource source, Routing routing, Completion completion,
                                   ExecutionHooks hooks, long startedNanos, int timeoutSeconds) {
        // Completion belongs to normal EOF, behind the same failure/cancellation gate as routing.
        // Closing or abandoning a partial input must never evaluate a final quality denominator.
        return new ChainRecordSource(source, routing, completion, null, hooks, startedNanos, timeoutSeconds);
    }

    private ChainRecordSource(RecordSource source, Routing routing, Completion completion, Runnable release,
                              ExecutionHooks hooks, long startedNanos, int timeoutSeconds) {
        if (source == null || routing == null || completion == null || hooks == null || timeoutSeconds < 1) {
            throw new IllegalArgumentException("CHAIN_SOURCE_ARGUMENT");
        }
        this.source = source;
        this.routing = routing;
        this.completion = completion;
        this.release = release;
        this.hooks = hooks;
        this.startedNanos = startedNanos;
        this.timeoutNanos = timeoutSeconds * 1_000_000_000L;
    }

    @Override
    public void read(RowConsumer consumer) throws Exception {
        synchronized (gate) {
            if (firstFailure != null) rejectRead(firstFailure);
            if (attempted || closed || closing) rejectRead(remember(state()));
            attempted = true;
            if (consumer == null) rejectRead(remember(new IllegalArgumentException("CHAIN_SOURCE_ARGUMENT")));
            reading = true;
            reader = Thread.currentThread();
        }
        try {
            checkpoint();
            source.read(row -> accept(row, consumer));
            checkpoint();
            synchronized (gate) {
                if (firstFailure != null) raise(firstFailure);
            }
            // Buffered stages flush here, still before the executor can reach its commit boundary.
            completion.finish(transformed -> {
                synchronized (gate) {
                    if (firstFailure != null) raise(firstFailure);
                    if (!reading || closing || closed || Thread.currentThread() != reader) throw state();
                }
                checkpoint();
                consumer.accept(transformed);
                synchronized (gate) {
                    if (firstFailure != null) raise(firstFailure);
                }
            });
            checkpoint();
        } catch (Throwable failure) {
            remember(failure);
        } finally {
            synchronized (gate) {
                reading = false;
                reader = null;
            }
        }
        synchronized (gate) {
            if (firstFailure != null) {
                reportedReadFailure = firstFailure;
                raise(firstFailure);
            }
        }
    }

    private void accept(TypedRecord row, RowConsumer consumer) throws Exception {
        boolean entered = false;
        try {
            synchronized (gate) {
                if (firstFailure != null) raise(firstFailure);
                if (!reading || closing || closed || Thread.currentThread() != reader || inCallback) throw state();
                inCallback = true;
                entered = true;
            }
            // These checks apply to EVERY raw input, including inputs discarded by FILTER.
            checkpoint();
            try { hooks.checkMayWrite(); }
            catch (ExecutionHooks.Halt halt) { throw halt; }
            catch (Exception failure) { throw new IOException("HOOK_FAILED"); }
            checkpoint();
            routing.accept(row, transformed -> {
                synchronized (gate) {
                    if (firstFailure != null) raise(firstFailure);
                    if (!reading || closing || closed || Thread.currentThread() != reader) throw state();
                }
                checkpoint();
                consumer.accept(transformed);
                synchronized (gate) {
                    if (firstFailure != null) raise(firstFailure);
                }
            });
            checkpoint();
            synchronized (gate) {
                if (firstFailure != null) raise(firstFailure);
                if (!reading || closing || closed || Thread.currentThread() != reader) throw state();
            }
        } catch (Throwable failure) {
            raise(remember(failure));
        } finally {
            if (entered) synchronized (gate) { inCallback = false; }
        }
    }

    @Override
    public void close() throws Exception {
        synchronized (gate) {
            // A rejected overlapping close does not consume the one real close attempt.
            if (reading || closing) raise(remember(state()));
            if (closeAttempted) {
                Throwable failure = closeProblem();
                if (failure != null) raise(failure);
                return;
            }
            closeAttempted = true;
            closing = true;
        }
        try {
            // Never skip resource cleanup because read, cancellation, timeout or a callback failed.
            source.close();
            checkpoint();
        } catch (Throwable failure) {
            synchronized (gate) {
                remember(failure);
                // A delegate may itself replay the exact read exception. Re-throwing that object
                // from close would break try-with-resources with "Self-suppression not permitted".
                closeFailure = failure == reportedReadFailure ? new IOException("CHAIN_SOURCE_CLOSE_FAILED") : failure;
            }
        } finally {
            synchronized (gate) {
                closing = false;
                closed = true;
            }
        }
        // A closed or abandoned run must release every buffered row without emitting it.
        if (release != null) release.run();
        synchronized (gate) {
            Throwable failure = closeProblem();
            if (failure != null) raise(failure);
        }
    }

    private void rejectRead(Throwable failure) throws Exception {
        reportedReadFailure = failure;
        raise(failure);
    }

    private Throwable closeProblem() {
        // A read error already delivered to the owner stays primary; successful cleanup must not
        // throw that same object again. New/late callback failures must still veto a successful close.
        if (firstFailure != null && firstFailure != reportedReadFailure) return firstFailure;
        return closeFailure;
    }

    private Throwable remember(Throwable failure) {
        synchronized (gate) {
            if (firstFailure == null) firstFailure = failure;
            return firstFailure;
        }
    }

    private void checkpoint() throws Exception {
        if (Thread.currentThread().isInterrupted()) throw new ExecutionHooks.Halt(FailureCode.CANCELLED);
        // Subtraction, not an absolute addition, also handles nanoTime's signed wraparound.
        if (System.nanoTime() - startedNanos >= timeoutNanos) throw new SQLTimeoutException("TIMEOUT");
    }

    private static IllegalStateException state() { return new IllegalStateException("CHAIN_SOURCE_STATE"); }
    @SuppressWarnings("unchecked")
    private static <T extends Throwable> void raise(Throwable failure) throws T {
        // Preserve even a delegate's non-Exception Throwable without attaching unsafe diagnostics.
        throw (T) failure;
    }
}

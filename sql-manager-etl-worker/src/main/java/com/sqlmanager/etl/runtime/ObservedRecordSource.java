package com.sqlmanager.etl.runtime;

import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.connector.jdbc.PreviewLimitReached;
import com.sqlmanager.etl.connector.jdbc.RecordSource;

/** Counts typed source deliveries before transforms; downstream rejection is never a source error. */
final class ObservedRecordSource implements RecordSource {
    private final RecordSource delegate;
    private final NodeMetrics metrics;
    private final String nodeId;
    private final Object gate = new Object();
    private boolean attempted, reading, inCallback, closing, closed, closeAttempted;
    private Thread reader;
    private Throwable firstFailure, reportedReadFailure, closeFailure;
    private Throwable downstreamFailure;
    private boolean errorLogged;

    private ObservedRecordSource(RecordSource delegate, NodeMetrics metrics, String id, String kind) {
        this.delegate = java.util.Objects.requireNonNull(delegate);
        this.metrics = metrics; this.nodeId = id; metrics.register(id,kind);
    }

    static RecordSource wrap(RecordSource source, NodeMetrics metrics, String id, String kind) {
        return metrics == null ? source : new ObservedRecordSource(source,metrics,id,kind);
    }

    @Override public void read(RowConsumer consumer) throws Exception {
        synchronized (gate) {
            if (firstFailure != null) raise(firstFailure);
            if (attempted || closing || closed) raise(remember(state()));
            attempted = true;
            if (consumer == null) raise(remember(new IllegalArgumentException("SOURCE_OBSERVATION_ARGUMENT")));
            reading = true;
            reader = Thread.currentThread();
        }
        try {
            delegate.read(row -> accept(row, consumer));
        } catch (Throwable failure) {
            synchronized (gate) {
                if (firstFailure == null) log(failure);
                remember(failure);
            }
        } finally {
            synchronized (gate) { reading = false; reader = null; }
        }
        synchronized (gate) {
            if (firstFailure != null) { reportedReadFailure = firstFailure; raise(firstFailure); }
        }
    }

    private void accept(com.sqlmanager.etl.core.TypedRecord row, RowConsumer consumer) throws Exception {
        boolean entered = false;
        try {
            synchronized (gate) {
                if (firstFailure != null) raise(firstFailure);
                if (!reading || closing || closed || inCallback || Thread.currentThread() != reader) throw state();
                inCallback = true;
                entered = true;
                // Raw delegates may retain, reenter or call this callback from another thread.
                // Admission and counting share the gate, before any downstream user code runs.
                metrics.record(nodeId, NodeMetrics.Outcome.OUTPUT, 1, null);
            }
            consumer.accept(row);
            synchronized (gate) { if (firstFailure != null) raise(firstFailure); }
        } catch (Throwable failure) {
            synchronized (gate) {
                Throwable primary = remember(failure);
                if (entered) downstreamFailure = primary;
                raise(primary);
            }
        } finally {
            if (entered) synchronized (gate) { inCallback = false; }
        }
    }

    @Override public void close() throws Exception {
        synchronized (gate) {
            if (reading || closing) raise(remember(state()));
            if (closeAttempted) { raiseCloseFailure(); return; }
            closeAttempted = true;
            closing = true;
        }
        try { delegate.close(); }
        catch (Throwable failure) {
            // A source may replay the callback exception during cleanup. A distinct late IO
            // failure is still a source observation even when downstream already failed.
            synchronized (gate) {
                if (failure != downstreamFailure && failure != firstFailure) log(failure);
                remember(failure);
                closeFailure = failure;
            }
        } finally {
            synchronized (gate) { closing = false; closed = true; }
        }
        synchronized (gate) { raiseCloseFailure(); }
    }

    private void raiseCloseFailure() throws Exception {
        if (firstFailure != null && firstFailure != reportedReadFailure) raise(firstFailure);
        if (closeFailure != null) raise(closeFailure);
    }

    private Throwable remember(Throwable failure) {
        if (firstFailure == null) firstFailure = failure;
        return firstFailure;
    }

    private static IllegalStateException state() { return new IllegalStateException("SOURCE_OBSERVATION_STATE"); }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> void raise(Throwable failure) throws T {
        throw (T) failure;
    }

    private void log(Throwable failure) {
        if (errorLogged || failure instanceof PreviewLimitReached) return;
        errorLogged = true;
        NodeMetrics.ErrorCode code = failure instanceof ExecutionHooks.Halt halt && halt.code() == FailureCode.CANCELLED
                ? NodeMetrics.ErrorCode.CANCELLED : failure instanceof java.sql.SQLTimeoutException
                ? NodeMetrics.ErrorCode.TIMEOUT : NodeMetrics.ErrorCode.SOURCE_READ_FAILED;
        metrics.log(code,nodeId,null,null);
    }
}

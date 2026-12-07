package com.sqlmanager.etl.runtime;

import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.connector.jdbc.RecordSource;

/** Counts typed source deliveries before transforms; downstream rejection is never a source error. */
final class ObservedRecordSource implements RecordSource {
    private final RecordSource delegate;
    private final NodeMetrics metrics;
    private final String nodeId;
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
        try {
            delegate.read(row -> {
                metrics.record(nodeId,NodeMetrics.Outcome.OUTPUT,1,null);
                try { consumer.accept(row); }
                catch (Exception | Error failure) { downstreamFailure = failure; throw failure; }
            });
        } catch (Exception | Error failure) {
            if (downstreamFailure == null) log(failure);
            throw failure;
        }
    }

    @Override public void close() throws Exception {
        try { delegate.close(); }
        catch (Exception | Error failure) {
            // A source may replay the callback exception during cleanup. A distinct late IO
            // failure is still a source observation even when downstream already failed.
            if (failure != downstreamFailure) log(failure);
            throw failure;
        }
    }

    private void log(Throwable failure) {
        if (errorLogged) return;
        errorLogged = true;
        NodeMetrics.ErrorCode code = failure instanceof ExecutionHooks.Halt halt && halt.code() == FailureCode.CANCELLED
                ? NodeMetrics.ErrorCode.CANCELLED : failure instanceof java.sql.SQLTimeoutException
                ? NodeMetrics.ErrorCode.TIMEOUT : NodeMetrics.ErrorCode.SOURCE_READ_FAILED;
        metrics.log(code,nodeId,null,null);
    }
}

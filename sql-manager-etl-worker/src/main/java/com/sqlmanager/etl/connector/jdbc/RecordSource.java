package com.sqlmanager.etl.connector.jdbc;

import com.sqlmanager.etl.core.TypedRecord;

/**
 * Single-use, synchronous record stream. read must propagate consumer failures, must not retain
 * the consumer, and must not return until parsing and integrity/size checks are complete.
 * The executor calls read at most once and owns close, including when target preflight fails.
 * close may perform final integrity/IO checks; its success is required before any commit ACK.
 * Implementations must bound their own parsing buffers and cooperate with interruption/deadlines:
 * the sink cannot forcibly interrupt a source blocked inside read or close.
 */
public interface RecordSource extends AutoCloseable {
    void read(RowConsumer consumer) throws Exception;
    @Override void close() throws Exception;

    final class LimitExceeded extends Exception {
        private final FailureCode code;
        public LimitExceeded(FailureCode code) {
            super("SOURCE_LIMIT_EXCEEDED");
            if (code != FailureCode.ROW_LIMIT_EXCEEDED && code != FailureCode.BATCH_LIMIT_EXCEEDED) {
                throw new IllegalArgumentException("INVALID_SOURCE_LIMIT");
            }
            this.code = code;
        }
        public FailureCode code() { return code; }
    }

    @FunctionalInterface
    interface RowConsumer {
        void accept(TypedRecord row) throws Exception;
    }
}

package com.sqlmanager.etl.connector.jdbc;

/**
 * Implemented only by the authenticated process adapter, NOT an in-memory fencing lock.
 * No default/no-op implementation is provided. Each check must re-prove ownership/admission.
 * beforeCommit returns ACKNOWLEDGED only AFTER durable COMMITTING ACK; REJECTED proves no ACK.
 * An exception/missing ACK is ambiguous and retains the target lock via outcomeUnknown.
 * afterCommit/afterRollback return only after the corresponding durable control-plane ACK.
 */
public interface ExecutionHooks {
    enum CommitDecision { ACKNOWLEDGED, REJECTED }

    void checkMayWrite() throws Exception;
    CommitDecision beforeCommit() throws Exception;
    void afterCommit() throws Exception;
    void afterRollback() throws Exception;
    void outcomeUnknown() throws Exception;

    /** A safe, intentional stop. No row, URL or credential may appear in its message. */
    final class Halt extends Exception {
        private final FailureCode code;
        public Halt(FailureCode code) {
            super(validate(code).name());
            this.code = code;
        }
        private static FailureCode validate(FailureCode code) {
            if (code != FailureCode.CANCELLED && code != FailureCode.LEASE_LOST
                    && code != FailureCode.ADMISSION_DENIED) throw new IllegalArgumentException("INVALID_HALT");
            return code;
        }
        public FailureCode code() { return code; }
    }
}

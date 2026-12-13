package com.sqlmanager.etl.connector.jdbc;

/**
 * Data-free result, safe to serialize. Counts are attempts except committedRows on SUCCEEDED.
 * FAILED means commit was never invoked AND either the target transaction was never started,
 * or both rollback and its durable afterRollback ACK were confirmed. A preflight failure must
 * not be described as a performed rollback. Unknown results never authorize releasing a lock.
 */
public record ExecutionResult(Status status, FailureCode code, TargetState targetState,
                              long readRows, long batchedRows, long valueBytes, long elapsedMillis) {
    public enum Status { SUCCEEDED, FAILED, ROLLBACK_OUTCOME_UNKNOWN, COMMIT_OUTCOME_UNKNOWN }
    public enum TargetState { NOT_STARTED, ROLLED_BACK, COMMITTED, UNKNOWN, PARTIALLY_COMMITTED }
    public ExecutionResult {
        java.util.Objects.requireNonNull(status);
        java.util.Objects.requireNonNull(code);
        java.util.Objects.requireNonNull(targetState);
        boolean validState = switch (status) {
            case SUCCEEDED -> targetState == TargetState.COMMITTED && code == FailureCode.NONE;
            case FAILED -> (targetState == TargetState.NOT_STARTED || targetState == TargetState.ROLLED_BACK
                    || targetState == TargetState.PARTIALLY_COMMITTED) && code != FailureCode.NONE;
            case ROLLBACK_OUTCOME_UNKNOWN, COMMIT_OUTCOME_UNKNOWN -> targetState == TargetState.UNKNOWN && code != FailureCode.NONE;
        };
        if (!validState || readRows < 0 || batchedRows < 0 || valueBytes < 0 || elapsedMillis < 0) {
            throw new IllegalArgumentException("invalid execution result");
        }
    }
    public long committedRows() { return status == Status.SUCCEEDED ? batchedRows : 0; }
}

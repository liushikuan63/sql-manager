package com.sqlmanager.engine.migration;

/**
 * A durable checkpoint cannot be resumed or reset without first reconciling
 * the already-written target rows. Unlike an unknown commit, the current
 * transaction may still be rolled back normally; only automatic retry is
 * forbidden.
 */
public class CheckpointReconciliationRequiredException extends RuntimeException {

    public CheckpointReconciliationRequiredException(String message) {
        super(message);
    }

    public CheckpointReconciliationRequiredException(String message, Throwable cause) {
        super(message, cause);
    }
}

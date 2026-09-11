package com.sqlmanager.engine.migration;

import java.sql.SQLException;

/**
 * Raised when the system cannot prove that a target batch and its durable
 * checkpoint are in a replay-safe state. Callers must not automatically replay
 * the batch; some causes also prohibit rollback on the same target connection.
 */
public final class CommitOutcomeUnknownException extends SQLException {

    private static final long serialVersionUID = 1L;

    public CommitOutcomeUnknownException(String message, Throwable cause) {
        super(message,
                cause instanceof SQLException ? ((SQLException) cause).getSQLState() : null,
                cause instanceof SQLException ? ((SQLException) cause).getErrorCode() : 0,
                cause);
    }
}

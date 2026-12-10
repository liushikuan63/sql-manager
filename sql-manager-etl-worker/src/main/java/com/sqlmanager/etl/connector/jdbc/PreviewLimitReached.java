package com.sqlmanager.etl.connector.jdbc;

/**
 * Controlled early-stop signal for bounded node sample preview.
 * Suppresses stack trace generation and never counts as a source or transform failure.
 */
public final class PreviewLimitReached extends RuntimeException {
    public enum Reason {
        NONE,
        READ_ROW_LIMIT,
        SAMPLE_ROW_LIMIT,
        HTTP_PAGE_LIMIT
    }

    private final Reason reason;

    public PreviewLimitReached(Reason reason) {
        super(reason == null ? "PREVIEW_LIMIT" : reason.name(), null, false, false);
        if (reason == null || reason == Reason.NONE) {
            throw new IllegalArgumentException("PREVIEW_LIMIT_REASON");
        }
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}

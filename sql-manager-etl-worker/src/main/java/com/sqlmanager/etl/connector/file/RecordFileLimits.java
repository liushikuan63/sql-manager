package com.sqlmanager.etl.connector.file;

public record RecordFileLimits(long maxBytes, long maxRows, int maxFieldBytes, int maxRecordBytes) {
    public static final long MAX_BYTES = 64L * 1024 * 1024;
    public static final long MAX_ROWS = 100_000;
    public static final int MAX_FIELD_BYTES = 1024 * 1024;
    public static final int MAX_RECORD_BYTES = 8 * 1024 * 1024;

    public RecordFileLimits {
        if (maxBytes <= 0 || maxBytes > MAX_BYTES || maxRows <= 0 || maxRows > MAX_ROWS
                || maxFieldBytes <= 0 || maxFieldBytes > MAX_FIELD_BYTES
                || maxRecordBytes <= 0 || maxRecordBytes > MAX_RECORD_BYTES
                || maxFieldBytes > maxRecordBytes || maxRecordBytes > maxBytes) {
            throw new IllegalArgumentException("LIMIT_CONFIG");
        }
    }

    public static RecordFileLimits defaults() {
        return new RecordFileLimits(MAX_BYTES, MAX_ROWS, MAX_FIELD_BYTES, MAX_RECORD_BYTES);
    }
}

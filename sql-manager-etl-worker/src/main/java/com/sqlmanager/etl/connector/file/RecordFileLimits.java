package com.sqlmanager.etl.connector.file;

public record RecordFileLimits(long maxBytes, long maxRows, int maxFieldBytes, int maxRecordBytes,
                               boolean allowExtendedRows) {
    public static final long MAX_BYTES = 64L * 1024 * 1024;
    public static final long EXTENDED_MAX_BYTES = 2L * 1024 * 1024 * 1024;
    public static final long MAX_ROWS = 100_000;
    public static final long EXTENDED_MAX_ROWS = 5_000_000;
    public static final int MAX_FIELD_BYTES = 1024 * 1024;
    public static final int MAX_RECORD_BYTES = 8 * 1024 * 1024;

    public RecordFileLimits(long maxBytes, long maxRows, int maxFieldBytes, int maxRecordBytes) {
        this(maxBytes, maxRows, maxFieldBytes, maxRecordBytes, false);
    }

    public RecordFileLimits {
        long bytesCeiling = allowExtendedRows ? EXTENDED_MAX_BYTES : MAX_BYTES;
        long rowsCeiling = allowExtendedRows ? EXTENDED_MAX_ROWS : MAX_ROWS;
        if (maxBytes <= 0 || maxBytes > bytesCeiling || maxRows <= 0 || maxRows > rowsCeiling
                || maxFieldBytes <= 0 || maxFieldBytes > MAX_FIELD_BYTES
                || maxRecordBytes <= 0 || maxRecordBytes > MAX_RECORD_BYTES
                || maxFieldBytes > maxRecordBytes || maxRecordBytes > maxBytes) {
            throw new IllegalArgumentException("LIMIT_CONFIG");
        }
    }

    public static RecordFileLimits defaults() {
        return new RecordFileLimits(MAX_BYTES, MAX_ROWS, MAX_FIELD_BYTES, MAX_RECORD_BYTES, false);
    }

    /** R8-B8 explicit bounded file limit supporting up to 5,000,000 rows. */
    public static RecordFileLimits extended(long maxBytes, long maxRows, int maxFieldBytes, int maxRecordBytes) {
        return new RecordFileLimits(maxBytes, maxRows, maxFieldBytes, maxRecordBytes, true);
    }
}

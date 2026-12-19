package com.sqlmanager.etl.connector.jdbc;

/** Hard upper bounds; batch bytes cover the logical encoded values of all queued rows. */
public record JdbcBudgets(int batchSize, long maxRows, int timeoutSeconds, int maxValueBytes,
                          long maxBatchBytes, int fetchSize, boolean allowExtendedRows) {
    public static final long DEFAULT_BATCH_BYTES = 8L * 1024 * 1024;
    public static final long LEGACY_MAX_ROWS = 100_000L;
    public static final long EXTENDED_MAX_ROWS = 5_000_000L;

    public JdbcBudgets(int batchSize, long maxRows, int timeoutSeconds, int maxValueBytes,
                       long maxBatchBytes, int fetchSize) {
        this(batchSize, maxRows, timeoutSeconds, maxValueBytes, maxBatchBytes, fetchSize, false);
    }

    public JdbcBudgets {
        long rowCeiling = allowExtendedRows ? EXTENDED_MAX_ROWS : LEGACY_MAX_ROWS;
        if (batchSize < 1 || batchSize > 500 || maxRows < 0 || maxRows > rowCeiling
                || timeoutSeconds < 1 || timeoutSeconds > 600 || maxValueBytes < 1
                || maxValueBytes > 1_048_576 || maxBatchBytes < 1 || maxBatchBytes > DEFAULT_BATCH_BYTES
                || fetchSize < 1 || fetchSize > 500) throw new IllegalArgumentException("INVALID_BUDGET");
    }

    public static JdbcBudgets defaults() { return new JdbcBudgets(200, 10_000, 300, 65_536, DEFAULT_BATCH_BYTES, 200, false); }

    /** R8-B8 explicit bounded budget permitting up to 5,000,000 rows per run. */
    public static JdbcBudgets extended(int batchSize, long maxRows, int timeoutSeconds, int maxValueBytes,
                                       long maxBatchBytes, int fetchSize) {
        return new JdbcBudgets(batchSize, maxRows, timeoutSeconds, maxValueBytes, maxBatchBytes, fetchSize, true);
    }
}

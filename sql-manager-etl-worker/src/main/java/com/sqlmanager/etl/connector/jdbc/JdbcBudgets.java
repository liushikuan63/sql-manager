package com.sqlmanager.etl.connector.jdbc;

/** Hard upper bounds; batch bytes cover the logical encoded values of all queued rows. */
public record JdbcBudgets(int batchSize, long maxRows, int timeoutSeconds, int maxValueBytes,
                          long maxBatchBytes, int fetchSize) {
    public static final long DEFAULT_BATCH_BYTES = 8L * 1024 * 1024;

    public JdbcBudgets {
        if (batchSize < 1 || batchSize > 500 || maxRows < 0 || maxRows > 100_000
                || timeoutSeconds < 1 || timeoutSeconds > 600 || maxValueBytes < 1
                || maxValueBytes > 1_048_576 || maxBatchBytes < 1 || maxBatchBytes > DEFAULT_BATCH_BYTES
                || fetchSize < 1 || fetchSize > 500) throw new IllegalArgumentException("INVALID_BUDGET");
    }

    public static JdbcBudgets defaults() { return new JdbcBudgets(200, 10_000, 300, 65_536, DEFAULT_BATCH_BYTES, 200); }
}

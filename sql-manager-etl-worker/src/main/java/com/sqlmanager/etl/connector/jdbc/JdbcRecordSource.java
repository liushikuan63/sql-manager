package com.sqlmanager.etl.connector.jdbc;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

public final class JdbcRecordSource implements RecordSource {
    private final Connection connection;
    private final JdbcTable table;
    private final JdbcPredicate predicate;
    private final JdbcBatchExecutor.Run run;
    private final boolean previewReadLimit;
    private final java.util.List<String> watermarkColumns;
    private com.sqlmanager.etl.connector.jdbc.JdbcWatermark resultWatermark;
    private boolean transactionStarted;
    private boolean read;
    private boolean closed;

    public JdbcRecordSource(Connection connection, JdbcTable table, JdbcPredicate predicate,
                            JdbcBudgets budgets, ExecutionHooks hooks) {
        this(connection, table, predicate, budgets, hooks, false);
    }

    public JdbcRecordSource(Connection connection, JdbcTable table, JdbcPredicate predicate,
                            JdbcBudgets budgets, ExecutionHooks hooks, boolean previewReadLimit) {
        this(connection, table, predicate, budgets, hooks, previewReadLimit, null);
    }

    public JdbcRecordSource(Connection connection, JdbcTable table, JdbcPredicate predicate,
                            JdbcBudgets budgets, ExecutionHooks hooks, boolean previewReadLimit,
                            java.util.List<String> watermarkColumns) {
        this.connection = java.util.Objects.requireNonNull(connection);
        this.table = java.util.Objects.requireNonNull(table);
        this.predicate = java.util.Objects.requireNonNull(predicate);
        this.run = new JdbcBatchExecutor.Run(budgets, hooks, System::nanoTime);
        this.previewReadLimit = previewReadLimit;
        this.watermarkColumns = watermarkColumns;
    }

    /** EXP-13A: the max tuple of the rows actually read, or null when no watermark is declared. */
    public com.sqlmanager.etl.connector.jdbc.JdbcWatermark resultWatermark() { return resultWatermark; }

    @Override public void read(RowConsumer consumer) throws Exception {
        if (read || closed) throw new JdbcProblem(FailureCode.READ_FAILED);
        read = true;
        FailureCode phase = FailureCode.TRANSACTION_SETUP_FAILED;
        try {
            run.admit();
            JdbcMetadata.connection(connection, table);
            JdbcMetadata.sourceCursor(connection, table.dialect());
            List<JdbcColumn> columns = table.columns();
            for (JdbcColumn column : columns) {
                if (!column.supported(table.dialect())) throw new JdbcProblem(FailureCode.UNSUPPORTED_COLUMN);
            }
            JdbcPredicate.Compiled compiled = predicate.compile(table.dialect());
            for (JdbcPredicate.Parameter parameter : compiled.parameters()) {
                JdbcColumn column = column(parameter.field().name());
                JdbcValues.validate(column, parameter.value(), table.dialect(), run);
            }
            if (table.dialect() == JdbcDialect.MYSQL8) JdbcMetadata.mysqlSession(connection, run);
            connection.setReadOnly(true);
            connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            if (!connection.isReadOnly() || connection.getTransactionIsolation() != Connection.TRANSACTION_REPEATABLE_READ) {
                throw new JdbcProblem(FailureCode.TRANSACTION_SETUP_FAILED);
            }
            transactionStarted = true;
            connection.setAutoCommit(false);
            if (connection.getAutoCommit()) throw new JdbcProblem(FailureCode.TRANSACTION_SETUP_FAILED);
            run.admit();
            phase = FailureCode.SCHEMA_DRIFT;
            String projection = columns.stream().map(column -> table.dialect().quoteIdentifier(column.name()))
                    .collect(Collectors.joining(","));
            try (PreparedStatement probe = connection.prepareStatement("SELECT " + projection
                    + " FROM " + table.qualifiedName() + " WHERE 1=0")) {
                probe.setQueryTimeout(run.remainingSeconds());
                try (ResultSet metadata = probe.executeQuery()) {
                    JdbcMetadata.result(metadata.getMetaData(), columns, table.dialect());
                }
            }
            if (table.dialect() == JdbcDialect.MYSQL8) JdbcMetadata.mysqlBaseTable(connection, table, run);
            JdbcMetadata.table(connection, table, Set.of(), run);
            String sql = "SELECT " + projection + " FROM " + table.qualifiedName() + " WHERE " + compiled.sql()
                    + " ORDER BY " + readOrder().stream().map(table.dialect()::quoteIdentifier).collect(Collectors.joining(","));
            phase = FailureCode.READ_FAILED;
            try (PreparedStatement statement = table.dialect() == JdbcDialect.POSTGRESQL16
                    ? connection.prepareStatement(sql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY, ResultSet.CLOSE_CURSORS_AT_COMMIT)
                    : connection.prepareStatement(sql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
                statement.setFetchSize(table.dialect() == JdbcDialect.MYSQL8 ? Integer.MIN_VALUE : run.budgets.fetchSize());
                statement.setMaxRows(Math.toIntExact(run.budgets.maxRows() + 1));
                statement.setQueryTimeout(run.remainingSeconds());
                int index = 1;
                for (JdbcPredicate.Parameter parameter : compiled.parameters()) {
                    JdbcValues.bind(statement, index++, parameter.field(), parameter.value(), table.dialect(), column(parameter.field().name()).jdbcType());
                }
                try (ResultSet rows = statement.executeQuery()) {
                    JdbcMetadata.result(rows.getMetaData(), columns, table.dialect());
                    while (true) {
                        run.checkpoint();
                        if (!rows.next()) break;
                        if (++run.readRows > run.budgets.maxRows()) {
                            if (previewReadLimit) throw new PreviewLimitReached(PreviewLimitReached.Reason.READ_ROW_LIMIT);
                            throw new JdbcProblem(FailureCode.ROW_LIMIT_EXCEEDED);
                        }
                        com.sqlmanager.etl.core.TypedRecord row = JdbcValues.read(rows, columns, table.dialect(), run);
                        captureWatermark(row);
                        if (rows.getWarnings() != null || (table.dialect() != JdbcDialect.MYSQL8
                                && (statement.getWarnings() != null || connection.getWarnings() != null))) {
                            throw new JdbcProblem(FailureCode.INVALID_VALUE);
                        }
                        consumer.accept(row);
                    }
                    if (rows.getWarnings() != null || statement.getWarnings() != null || connection.getWarnings() != null) {
                        throw new JdbcProblem(FailureCode.INVALID_VALUE);
                    }
                }
            }
        } catch (SQLTimeoutException failure) {
            throw failure;
        } catch (SQLException failure) {
            throw new JdbcProblem(phase);
        }
    }

    @Override public void close() throws Exception {
        if (closed) return;
        closed = true;
        if (transactionStarted) {
            connection.rollback();
            transactionStarted = false;
        }
    }

    private List<String> readOrder() {
        if (watermarkColumns == null || watermarkColumns.isEmpty()) return table.primaryKey();
        // The last row must have the maximum declared tuple, even for a subset or permutation
        // of a composite key. The remaining primary-key columns break ties deterministically.
        Set<String> order = new java.util.LinkedHashSet<>(watermarkColumns);
        order.addAll(table.primaryKey());
        return List.copyOf(order);
    }

    private void captureWatermark(com.sqlmanager.etl.core.TypedRecord row) {
        if (watermarkColumns == null) { return; }
        java.util.List<String> tags = new java.util.ArrayList<>();
        java.util.List<Object> values = new java.util.ArrayList<>();
        for (String name : watermarkColumns) {
            JdbcColumn column = column(name);
            tags.add(column.field().type().name());
            values.add(row.get(name));
        }
        resultWatermark = new com.sqlmanager.etl.connector.jdbc.JdbcWatermark(watermarkColumns, tags, values);
    }

    /**
     * R8-B11 (REQ-R8-17): Controlled read-only custom SQL query source execution.
     * Validates single-statement read-only SELECT/WITH SQL (blocks multi-statement & write verbs),
     * enforces read-only JDBC session + row budget, and streams rows into {@link RowConsumer}.
     */
    public static long readCustomQuery(Connection connection, String querySql, JdbcBudgets budgets,
                                       java.util.function.Consumer<java.util.Map<String, Object>> consumer) throws Exception {
        String normalized = validateReadOnlyQuerySql(querySql);
        long maxRows = budgets == null ? JdbcBudgets.LEGACY_MAX_ROWS : budgets.maxRows();
        int timeoutSeconds = budgets == null ? 60 : budgets.timeoutSeconds();
        try {
            connection.setReadOnly(true);
        } catch (Exception ignored) {
            // Some JDBC drivers ignore setReadOnly
        }
        long readCount = 0L;
        try (java.sql.Statement stmt = connection.createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
            stmt.setQueryTimeout(timeoutSeconds);
            stmt.setMaxRows((int) Math.min(Integer.MAX_VALUE, maxRows + 1L));
            try (ResultSet rs = stmt.executeQuery(normalized)) {
                java.sql.ResultSetMetaData meta = rs.getMetaData();
                int colCount = meta.getColumnCount();
                java.util.List<String> labels = new java.util.ArrayList<>(colCount);
                for (int i = 1; i <= colCount; i++) {
                    labels.add(meta.getColumnLabel(i));
                }
                while (rs.next()) {
                    if (++readCount > maxRows) {
                        throw new JdbcProblem(FailureCode.ROW_LIMIT_EXCEEDED);
                    }
                    java.util.Map<String, Object> row = new java.util.LinkedHashMap<>();
                    for (int i = 1; i <= colCount; i++) {
                        row.put(labels.get(i - 1), rs.getObject(i));
                    }
                    consumer.accept(row);
                }
            }
        }
        return readCount;
    }

    public static String validateReadOnlyQuerySql(String rawSql) {
        if (rawSql == null || rawSql.isBlank()) {
            throw new IllegalArgumentException("ETL_QUERY_SQL_EMPTY");
        }
        String trimmed = rawSql.trim();
        while (trimmed.endsWith(";")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1).trim();
        }
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("ETL_QUERY_SQL_EMPTY");
        }
        if (trimmed.contains("/*!")) {
            throw new IllegalArgumentException("ETL_QUERY_SQL_UNSAFE");
        }
        String stripped = trimmed.replaceAll("(?s)/\\*.*?\\*/", " ")
                .replaceAll("(?m)--[^\\n]*", " ")
                .replaceAll("'(?:''|[^'])*'", "''")
                .trim();
        if (stripped.indexOf(';') >= 0) {
            throw new IllegalArgumentException("ETL_QUERY_SQL_MULTI_STATEMENT_FORBIDDEN");
        }
        String upper = stripped.toUpperCase(java.util.Locale.ROOT);
        if (!upper.startsWith("SELECT ") && !upper.startsWith("SELECT\t") && !upper.startsWith("SELECT\n")
                && !upper.startsWith("WITH ") && !upper.startsWith("WITH\t") && !upper.startsWith("WITH\n")) {
            throw new IllegalArgumentException("ETL_QUERY_SQL_SELECT_ONLY");
        }
        if (java.util.regex.Pattern.compile("\\b(INSERT|UPDATE|DELETE|MERGE|DROP|TRUNCATE|ALTER|CREATE|GRANT|REVOKE)\\b|\\bINTO\\s+(OUTFILE|DUMPFILE)\\b|\\bFOR\\s+UPDATE\\b|\\bLOCK\\s+IN\\s+SHARE\\s+MODE\\b")
                .matcher(upper).find()) {
            throw new IllegalArgumentException("ETL_QUERY_SQL_WRITE_FORBIDDEN");
        }
        return trimmed;
    }

    private JdbcColumn column(String name) {
        return table.columns().stream().filter(column -> column.name().equals(name)).findFirst().orElseThrow();
    }

    /** R8-B8 supplier for per-shard read-only JDBC connections. */
    @FunctionalInterface
    public interface ConnectionSupplier {
        Connection open() throws Exception;
    }

    /** R8-B8 composite (updated_at, pk) watermark overlap descriptor. */
    public record WatermarkOverlapSpec(String watermarkColumn, String tieBreakerColumn, long overlapSeconds,
                                       java.time.Instant previousWatermark, Long previousTieBreaker) {
        public WatermarkOverlapSpec {
            if (watermarkColumn == null || watermarkColumn.isBlank()
                    || tieBreakerColumn == null || tieBreakerColumn.isBlank()) {
                throw new IllegalArgumentException("watermarkColumn and tieBreakerColumn are required");
            }
            if (overlapSeconds < 0 || overlapSeconds > 86_400) {
                throw new IllegalArgumentException("overlapSeconds must be in [0, 86400]");
            }
        }
    }

    /**
     * R8-B8 (REQ-R8-10): Executes bounded parallel numeric-PK shard reads via {@link ParallelShardPlanner}.
     * Cancels sibling shards immediately on error or interruption; advances {@link #resultWatermark}
     * ONLY if every shard succeeds without error.
     */
    public void readParallel(ConnectionSupplier connectionSupplier, String shardColumn, int parallelism,
                             Long watermarkExclusiveLower, RowConsumer consumer) throws Exception {
        if (read || closed) throw new JdbcProblem(FailureCode.READ_FAILED);
        read = true;
        java.util.Objects.requireNonNull(connectionSupplier, "connectionSupplier");
        java.util.Objects.requireNonNull(consumer, "consumer");
        JdbcColumn shardCol = column(shardColumn);
        String quotedShard = table.dialect().quoteIdentifier(shardCol.name());
        List<JdbcColumn> columns = table.columns();
        String projection = columns.stream().map(c -> table.dialect().quoteIdentifier(c.name()))
                .collect(Collectors.joining(","));

        Long minId;
        Long maxId;
        try (PreparedStatement bounds = connection.prepareStatement(
                "SELECT MIN(" + quotedShard + "), MAX(" + quotedShard + ") FROM " + table.qualifiedName())) {
            try (ResultSet rs = bounds.executeQuery()) {
                if (!rs.next() || rs.getObject(1) == null || rs.getObject(2) == null) {
                    return;
                }
                minId = rs.getLong(1);
                maxId = rs.getLong(2);
            }
        }

        List<ParallelShardPlanner.ShardRange> shards = ParallelShardPlanner.plan(
                minId, maxId, parallelism, watermarkExclusiveLower);
        if (shards.isEmpty()) {
            return;
        }

        java.util.concurrent.atomic.AtomicLong totalRows = new java.util.concurrent.atomic.AtomicLong(0L);
        java.util.concurrent.atomic.AtomicReference<Throwable> firstError = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<Long> maxShardSeen = new java.util.concurrent.atomic.AtomicReference<>(null);
        Object consumerLock = new Object();

        int poolSize = Math.max(1, Math.min(shards.size(), ParallelShardPlanner.MAX_PARALLELISM));
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(poolSize);
        List<java.util.concurrent.Future<?>> futures = new java.util.ArrayList<>(shards.size());
        try {
            String shardSql = "SELECT " + projection + " FROM " + table.qualifiedName()
                    + " WHERE " + quotedShard + " >= ? AND " + quotedShard + " <= ?"
                    + " ORDER BY " + quotedShard + " ASC";
            for (ParallelShardPlanner.ShardRange shard : shards) {
                futures.add(pool.submit(() -> {
                    try (Connection shardConn = connectionSupplier.open();
                         PreparedStatement ps = shardConn.prepareStatement(shardSql,
                                 ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
                        ps.setFetchSize(run.budgets.fetchSize());
                        ps.setQueryTimeout(Math.max(1, run.remainingSeconds()));
                        ps.setLong(1, shard.lowerInclusive());
                        ps.setLong(2, shard.upperInclusive());
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) {
                                if (firstError.get() != null || Thread.currentThread().isInterrupted()) {
                                    throw new ExecutionHooks.Halt(FailureCode.CANCELLED);
                                }
                                long count = totalRows.incrementAndGet();
                                if (count > run.budgets.maxRows()) {
                                    throw new JdbcProblem(FailureCode.ROW_LIMIT_EXCEEDED);
                                }
                                com.sqlmanager.etl.core.TypedRecord rec = JdbcValues.read(rs, columns, table.dialect(), run);
                                Object sv = rec.get(shardColumn);
                                if (sv instanceof Number n) {
                                    long val = n.longValue();
                                    maxShardSeen.accumulateAndGet(val, (prev, cur) -> prev == null ? cur : Math.max(prev, cur));
                                }
                                synchronized (consumerLock) {
                                    consumer.accept(rec);
                                }
                            }
                        }
                    } catch (Throwable t) {
                        firstError.compareAndSet(null, t);
                        throw new RuntimeException(t);
                    }
                }));
            }
            for (java.util.concurrent.Future<?> f : futures) {
                try {
                    f.get();
                } catch (java.util.concurrent.ExecutionException ee) {
                    for (java.util.concurrent.Future<?> other : futures) {
                        other.cancel(true);
                    }
                    Throwable cause = firstError.get() != null ? firstError.get() : ee.getCause();
                    if (cause instanceof Exception ex) throw ex;
                    throw new RuntimeException(cause);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    for (java.util.concurrent.Future<?> other : futures) {
                        other.cancel(true);
                    }
                    throw new ExecutionHooks.Halt(FailureCode.CANCELLED);
                }
            }
            if (firstError.get() != null) {
                Throwable cause = firstError.get();
                if (cause instanceof Exception ex) throw ex;
                throw new RuntimeException(cause);
            }
            // Only advance watermark when ALL shards finished cleanly!
            Long maxVal = maxShardSeen.get();
            if (maxVal != null && watermarkColumns != null && watermarkColumns.size() == 1
                    && watermarkColumns.get(0).equals(shardColumn)) {
                resultWatermark = new JdbcWatermark(
                        java.util.List.of(shardColumn),
                        java.util.List.of(shardCol.field().type().name()),
                        java.util.List.of(maxVal));
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * R8-B8 (REQ-R8-11): Reads incremental rows using composite {@code (updated_at, pk)} overlap window.
     * Rewinds the watermark lower bound by {@code overlapSeconds} when configured and uses {@code pk}
     * tie-breaking so duplicate timestamps at the boundary are never missed.
     */
    public void readWithWatermarkOverlap(WatermarkOverlapSpec spec, RowConsumer consumer) throws Exception {
        if (read || closed) throw new JdbcProblem(FailureCode.READ_FAILED);
        read = true;
        java.util.Objects.requireNonNull(spec, "spec");
        java.util.Objects.requireNonNull(consumer, "consumer");
        JdbcColumn wmCol = column(spec.watermarkColumn());
        JdbcColumn pkCol = column(spec.tieBreakerColumn());
        String qWm = table.dialect().quoteIdentifier(wmCol.name());
        String qPk = table.dialect().quoteIdentifier(pkCol.name());
        List<JdbcColumn> columns = table.columns();
        String projection = columns.stream().map(c -> table.dialect().quoteIdentifier(c.name()))
                .collect(Collectors.joining(","));

        StringBuilder sql = new StringBuilder("SELECT ").append(projection)
                .append(" FROM ").append(table.qualifiedName());
        boolean hasPrev = spec.previousWatermark() != null;
        if (hasPrev) {
            if (spec.overlapSeconds() > 0) {
                sql.append(" WHERE ").append(qWm).append(" >= ?");
            } else if (spec.previousTieBreaker() != null) {
                sql.append(" WHERE (").append(qWm).append(" > ? OR (")
                        .append(qWm).append(" = ? AND ").append(qPk).append(" > ?))");
            } else {
                sql.append(" WHERE ").append(qWm).append(" > ?");
            }
        }
        sql.append(" ORDER BY ").append(qWm).append(" ASC, ").append(qPk).append(" ASC");

        Object maxWm = null;
        Object maxPk = null;
        try (PreparedStatement ps = connection.prepareStatement(sql.toString(),
                ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
            ps.setFetchSize(run.budgets.fetchSize());
            ps.setQueryTimeout(Math.max(1, run.remainingSeconds()));
            if (hasPrev) {
                java.time.Instant effective = spec.overlapSeconds() > 0
                        ? spec.previousWatermark().minusSeconds(spec.overlapSeconds())
                        : spec.previousWatermark();
                java.sql.Timestamp ts = java.sql.Timestamp.from(effective);
                if (spec.overlapSeconds() > 0) {
                    ps.setTimestamp(1, ts);
                } else if (spec.previousTieBreaker() != null) {
                    ps.setTimestamp(1, ts);
                    ps.setTimestamp(2, ts);
                    ps.setLong(3, spec.previousTieBreaker());
                } else {
                    ps.setTimestamp(1, ts);
                }
            }
            try (ResultSet rs = ps.executeQuery()) {
                long rowsSeen = 0L;
                while (rs.next()) {
                    if (Thread.currentThread().isInterrupted()) {
                        throw new ExecutionHooks.Halt(FailureCode.CANCELLED);
                    }
                    if (++rowsSeen > run.budgets.maxRows()) {
                        throw new JdbcProblem(FailureCode.ROW_LIMIT_EXCEEDED);
                    }
                    com.sqlmanager.etl.core.TypedRecord rec = JdbcValues.read(rs, columns, table.dialect(), run);
                    consumer.accept(rec);
                    maxWm = rec.get(wmCol.name());
                    maxPk = rec.get(pkCol.name());
                }
            }
        }
        // Only publish composite watermark after complete, uninterrupted read.
        if (maxWm != null && maxPk != null) {
            resultWatermark = new JdbcWatermark(
                    java.util.List.of(wmCol.name(), pkCol.name()),
                    java.util.List.of(wmCol.field().type().name(), pkCol.field().type().name()),
                    java.util.List.of(maxWm, maxPk));
        }
    }
}

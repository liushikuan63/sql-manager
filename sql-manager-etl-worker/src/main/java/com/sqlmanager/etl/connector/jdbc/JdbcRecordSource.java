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
                try (ResultSet metadata = probe.executeQuery()) { JdbcMetadata.result(metadata.getMetaData(), columns); }
            }
            if (table.dialect() == JdbcDialect.MYSQL8) JdbcMetadata.mysqlBaseTable(connection, table, run);
            JdbcMetadata.table(connection, table, Set.of(), run);
            String sql = "SELECT " + projection + " FROM " + table.qualifiedName() + " WHERE " + compiled.sql()
                    + " ORDER BY " + table.primaryKey().stream().map(table.dialect()::quoteIdentifier).collect(Collectors.joining(","));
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
                    JdbcMetadata.result(rows.getMetaData(), columns);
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

    private JdbcColumn column(String name) {
        return table.columns().stream().filter(column -> column.name().equals(name)).findFirst().orElseThrow();
    }
}

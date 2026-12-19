package com.sqlmanager.etl.connector.jdbc;

import com.sqlmanager.etl.core.FieldDefinition;
import com.sqlmanager.etl.core.TypedRecord;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.Types;
import java.util.List;

/**
 * Read-only JDBC query source with an explicit projection contract. It is a single-use streaming
 * RecordSource so the normal Worker transform and transactional sink remain the only execution path.
 */
public final class JdbcQueryRecordSource implements RecordSource {
    private final Connection connection;
    private final String querySql;
    private final JdbcBudgets budgets;
    public record Binding(int type, Object value) {
        void bind(PreparedStatement statement, int index) throws SQLException {
            if (value == null) { statement.setNull(index, type); return; }
            switch (type) {
                case Types.BIGINT -> statement.setLong(index, (Long) value);
                case Types.DECIMAL -> statement.setBigDecimal(index, (java.math.BigDecimal) value);
                case Types.BOOLEAN -> statement.setBoolean(index, (Boolean) value);
                case Types.VARCHAR -> statement.setString(index, (String) value);
                default -> throw new SQLException("UNSUPPORTED_QUERY_BIND");
            }
        }
        @Override public String toString() { return "Binding[type=" + type + "]"; }
    }
    private final List<Binding> bindings;
    private final List<JdbcColumn> columns;
    private final JdbcDialect dialect;
    private final JdbcBatchExecutor.Run run;
    private boolean read;
    private boolean closed;
    private boolean transactionStarted;

    public JdbcQueryRecordSource(Connection connection, String querySql, JdbcBudgets budgets,
                                 List<FieldDefinition> fields, List<JdbcColumn> columns,
                                 JdbcDialect dialect, ExecutionHooks hooks) {
        this(connection, querySql, budgets, columns, dialect, hooks, List.of());
        if (!fields.equals(columns.stream().map(JdbcColumn::field).toList())) throw new IllegalArgumentException("INVALID_QUERY_SCHEMA");
    }

    public JdbcQueryRecordSource(Connection connection, String querySql, JdbcBudgets budgets,
                                 List<JdbcColumn> columns, JdbcDialect dialect, ExecutionHooks hooks,
                                 List<Binding> bindings) {
        this.connection = java.util.Objects.requireNonNull(connection);
        this.querySql = java.util.Objects.requireNonNull(querySql);
        this.budgets = budgets == null ? JdbcBudgets.defaults() : budgets;
        this.bindings = List.copyOf(bindings);
        this.columns = List.copyOf(java.util.Objects.requireNonNull(columns));
        this.dialect = java.util.Objects.requireNonNull(dialect);
        this.run = new JdbcBatchExecutor.Run(this.budgets,
                java.util.Objects.requireNonNull(hooks), System::nanoTime);
        if (this.columns.isEmpty() || this.columns.stream().anyMatch(c -> !c.supported(dialect))) {
            throw new IllegalArgumentException("INVALID_QUERY_SCHEMA");
        }
    }

    @Override public void read(RowConsumer consumer) throws Exception {
        if (read || closed) throw new JdbcProblem(FailureCode.READ_FAILED);
        read = true;
        java.util.Objects.requireNonNull(consumer, "consumer");
        FailureCode phase = FailureCode.TRANSACTION_SETUP_FAILED;
        try {
            run.admit();
            if (connection.isClosed() || !connection.getAutoCommit() || !connection.getMetaData().supportsTransactions()) {
                throw new JdbcProblem(FailureCode.TRANSACTION_SETUP_FAILED);
            }
            if (dialect == JdbcDialect.MYSQL8) JdbcMetadata.mysqlSession(connection, run);
            connection.setReadOnly(true);
            connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            if (!connection.isReadOnly() || connection.getTransactionIsolation() != Connection.TRANSACTION_REPEATABLE_READ) {
                throw new JdbcProblem(FailureCode.TRANSACTION_SETUP_FAILED);
            }
            connection.setAutoCommit(false);
            transactionStarted = true;
            if (connection.getAutoCommit()) throw new JdbcProblem(FailureCode.TRANSACTION_SETUP_FAILED);
            run.admit();
            phase = FailureCode.READ_FAILED;
            try (PreparedStatement statement = connection.prepareStatement(querySql,
                    ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
                for (int i = 0; i < bindings.size(); i++) bindings.get(i).bind(statement, i + 1);
                statement.setFetchSize(dialect == JdbcDialect.MYSQL8 ? Integer.MIN_VALUE : budgets.fetchSize());
                statement.setMaxRows(Math.toIntExact(budgets.maxRows() + 1L));
                statement.setQueryTimeout(run.remainingSeconds());
                try (ResultSet result = statement.executeQuery()) {
                    phase = FailureCode.SCHEMA_DRIFT;
                    JdbcMetadata.result(result.getMetaData(), columns);
                    phase = FailureCode.READ_FAILED;
                    while (true) {
                        run.checkpoint();
                        if (!result.next()) break;
                        if (++run.readRows > budgets.maxRows()) throw new JdbcProblem(FailureCode.ROW_LIMIT_EXCEEDED);
                        TypedRecord row = JdbcValues.read(result, columns, dialect, run);
                        for (int i = 0; i < row.size(); i++) run.valueBytes = Math.addExact(run.valueBytes, JdbcValues.bytes(row.get(i)));
                        if (run.valueBytes > budgets.maxBatchBytes()) throw new JdbcProblem(FailureCode.BATCH_LIMIT_EXCEEDED);
                        run.checkpoint();
                        consumer.accept(row);
                    }
                    if (result.getWarnings() != null || statement.getWarnings() != null || connection.getWarnings() != null) {
                        throw new JdbcProblem(FailureCode.READ_FAILED);
                    }
                    run.admit();
                }
            }
        } catch (SQLTimeoutException timeout) {
            throw timeout;
        } catch (SQLException failure) {
            throw new JdbcProblem(phase);
        }
    }

    @Override public void close() throws Exception {
        if (closed) return;
        closed = true;
        if (transactionStarted) {
            transactionStarted = false;
            connection.rollback();
        }
    }
}

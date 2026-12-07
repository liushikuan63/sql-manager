package com.sqlmanager.engine.migration;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collections;
import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MigrationExecutorCommitOutcomeTest {

    @Test
    void ownershipLostBeforeWriteRefusesAllTargetIo() {
        MigrationExecutor executor = new MigrationExecutor();
        com.sqlmanager.config.RuntimeExecutionGate gate = com.sqlmanager.config.TestExecutionGate.ready();
        ReflectionTestUtils.setField(executor, "executionGate", gate);
        gate.failClosed("TEST_LOST_LOCK");
        BatchWriter writer = mock(BatchWriter.class);
        Connection connection = mock(Connection.class);
        assertThrows(IllegalStateException.class, () -> executor.writeAndCommit(writer, connection,
                MigrationContext.builder().taskId(20L).build(), Collections.singletonList(new Object[]{1L}), "lost-before-write"));
        org.mockito.Mockito.verifyNoInteractions(writer, connection);
    }

    @Test
    void ownershipLostDuringWriteRefusesCommitAndAllowsRollback() throws Exception {
        MigrationExecutor executor = new MigrationExecutor();
        com.sqlmanager.config.RuntimeExecutionGate gate = com.sqlmanager.config.TestExecutionGate.ready();
        ReflectionTestUtils.setField(executor, "executionGate", gate);
        BatchWriter writer = mock(BatchWriter.class);
        Connection connection = mock(Connection.class);
        org.mockito.Mockito.doAnswer(call -> { gate.failClosed("TEST_LOST_LOCK"); return null; })
                .when(writer).writeBatch(any(), any(), any());
        assertThrows(IllegalStateException.class, () -> executor.writeAndCommit(writer, connection,
                MigrationContext.builder().taskId(20L).build(), Collections.singletonList(new Object[]{1L}), "lost-during-write"));
        verify(connection).rollback();
        verify(connection, never()).commit();
    }

    @Test
    void ownershipLostWithUnknownRollbackRemainsCommitOutcomeUnknown() throws Exception {
        MigrationExecutor executor = new MigrationExecutor();
        com.sqlmanager.config.RuntimeExecutionGate gate = com.sqlmanager.config.TestExecutionGate.ready();
        ReflectionTestUtils.setField(executor, "executionGate", gate);
        BatchWriter writer = mock(BatchWriter.class);
        Connection connection = mock(Connection.class);
        org.mockito.Mockito.doAnswer(call -> { gate.failClosed("TEST_LOST_LOCK"); return null; })
                .when(writer).writeBatch(any(), any(), any());
        doThrow(new SQLException("rollback acknowledgement lost", "08006")).when(connection).rollback();
        assertThrows(CommitOutcomeUnknownException.class, () -> executor.writeAndCommit(writer, connection,
                MigrationContext.builder().taskId(20L).build(), Collections.singletonList(new Object[]{1L}), "lost-rollback"));
        verify(connection, never()).commit();
    }

    @Test
    void mysqlModeRestoreFailureRollsBackBeforeCommit() throws Exception {
        Connection connection = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        PreparedStatement modeQuery = mock(PreparedStatement.class);
        PreparedStatement modeEnable = mock(PreparedStatement.class);
        PreparedStatement modeRestore = mock(PreparedStatement.class);
        PreparedStatement insert = mock(PreparedStatement.class);
        ResultSet modeResult = mock(ResultSet.class);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductName()).thenReturn("MySQL");
        when(connection.prepareStatement("SELECT @@SESSION.sql_mode"))
                .thenReturn(modeQuery);
        when(connection.prepareStatement("SET SESSION sql_mode = ?"))
                .thenReturn(modeEnable, modeRestore);
        when(connection.prepareStatement("INSERT INTO `orders` (`id`) VALUES (?)"))
                .thenReturn(insert);
        when(modeQuery.executeQuery()).thenReturn(modeResult);
        when(modeResult.next()).thenReturn(true);
        when(modeResult.getString(1)).thenReturn("STRICT_TRANS_TABLES");
        SQLException restoreFailure = new SQLException("connection reset while restoring mode", "08006");
        doThrow(restoreFailure).when(modeRestore).executeUpdate();
        MigrationContext context = MigrationContext.builder()
                .taskId(20L)
                .destDbType("MYSQL")
                .destTable("orders")
                .columnMappings(Collections.singletonList(
                        MigrationContext.ColumnMapping.builder().destColumnName("id").build()))
                .build();

        SQLException failure = assertThrows(SQLException.class,
                () -> com.sqlmanager.config.TestExecutionGate.wire(new MigrationExecutor()).writeAndCommit(new BatchWriter(), connection, context,
                        Collections.singletonList(new Object[]{0L}), "mysql-zero"));

        assertSame(restoreFailure, failure);
        verify(modeEnable).setString(1, "STRICT_TRANS_TABLES,NO_AUTO_VALUE_ON_ZERO");
        verify(modeRestore).setString(1, "STRICT_TRANS_TABLES");
        verify(connection).rollback();
        verify(connection, never()).commit();
    }

    @Test
    void commitFailureIsOutcomeUnknownAndNeverRollsBackSharedWritePrimitive() throws Exception {
        BatchWriter writer = mock(BatchWriter.class);
        Connection connection = mock(Connection.class);
        SQLException commitFailure = new SQLException("Connection reset", "08006", 10054);
        doThrow(commitFailure).when(connection).commit();
        MigrationContext context = MigrationContext.builder().taskId(21L).build();
        List<Object[]> rows = Collections.singletonList(new Object[]{1L});

        CommitOutcomeUnknownException failure = assertThrows(
                CommitOutcomeUnknownException.class,
                () -> com.sqlmanager.config.TestExecutionGate.wire(new MigrationExecutor()).writeAndCommit(writer, connection, context, rows, "batch-1"));

        assertSame(commitFailure, failure.getCause());
        assertEquals("08006", failure.getSQLState());
        assertEquals(10054, failure.getErrorCode());
        assertTrue(failure.getMessage().contains("禁止自动重试"));
        verify(connection, never()).rollback();
    }

    @Test
    void writeFailureRollsBackBeforeItCanReachCommit() throws Exception {
        BatchWriter writer = mock(BatchWriter.class);
        Connection connection = mock(Connection.class);
        SQLException writeFailure = new SQLException("duplicate key", "23505");
        doThrow(writeFailure).when(writer).writeBatch(any(), any(), any());
        MigrationContext context = MigrationContext.builder().taskId(22L).build();

        SQLException actual = assertThrows(SQLException.class,
                () -> com.sqlmanager.config.TestExecutionGate.wire(new MigrationExecutor()).writeAndCommit(writer, connection, context,
                        Collections.singletonList(new Object[]{1L}), "batch-2"));

        assertSame(writeFailure, actual);
        verify(connection).rollback();
        verify(connection, never()).commit();
    }

    @Test
    void rollbackFailurePreservesWriteFailureAndBecomesOutcomeUnknown() throws Exception {
        BatchWriter writer = mock(BatchWriter.class);
        Connection connection = mock(Connection.class);
        SQLException writeFailure = new SQLException("partial batch failure", "23505", 7);
        SQLException rollbackFailure = new SQLException("connection lost during rollback", "08006", 10054);
        doThrow(writeFailure).when(writer).writeBatch(any(), any(), any());
        doThrow(rollbackFailure).when(connection).rollback();
        MigrationContext context = MigrationContext.builder().taskId(25L).build();

        CommitOutcomeUnknownException failure = assertThrows(CommitOutcomeUnknownException.class,
                () -> com.sqlmanager.config.TestExecutionGate.wire(new MigrationExecutor()).writeAndCommit(writer, connection, context,
                        Collections.singletonList(new Object[]{1L}), "batch-rollback"));

        assertSame(rollbackFailure, failure.getCause());
        assertEquals("08006", failure.getSQLState());
        assertEquals(1, failure.getSuppressed().length);
        assertSame(writeFailure, failure.getSuppressed()[0]);
        verify(connection, never()).commit();
    }

    @Test
    void commitOutcomeUnknownBypassesIoRetryEvenWhenMessageLooksLikeConnectionReset() throws Exception {
        MigrationExecutor executor = executorWithWriter(mock(BatchWriter.class), 3);
        Connection connection = mock(Connection.class);
        SQLException commitFailure = new SQLException("Connection reset", "08006");
        doThrow(commitFailure).when(connection).commit();
        @SuppressWarnings("unchecked")
        Supplier<Connection> supplier = mock(Supplier.class);
        MigrationContext context = MigrationContext.builder()
                .taskId(23L)
                .destDbType("MYSQL")
                .targetConnection(connection)
                .destConnSupplier(supplier)
                .build();

        assertThrows(CommitOutcomeUnknownException.class,
                () -> executor.writeBatchWithRetry(context,
                        Collections.singletonList(new Object[]{1L}), "batch-3"));

        verify(connection, never()).rollback();
        verify(supplier, never()).get();
    }

    @Test
    void ordinaryIoWriteFailureStillRollsBackAndRetriesOnReplacementConnection() throws Exception {
        BatchWriter writer = mock(BatchWriter.class);
        SQLException writeFailure = new SQLException("Connection reset", "08006");
        doThrow(writeFailure).doNothing().when(writer).writeBatch(any(), any(), any());
        MigrationExecutor executor = executorWithWriter(writer, 1);
        Connection initial = mock(Connection.class);
        Connection replacement = mock(Connection.class);
        @SuppressWarnings("unchecked")
        Supplier<Connection> supplier = mock(Supplier.class);
        when(supplier.get()).thenReturn(replacement);
        MigrationContext context = MigrationContext.builder()
                .taskId(24L)
                .destDbType("MYSQL")
                .targetConnection(initial)
                .destConnSupplier(supplier)
                .build();
        List<Object[]> rows = Collections.singletonList(new Object[]{1L});

        executor.writeBatchWithRetry(context, rows, "batch-4");

        verify(initial).rollback();
        verify(supplier).get();
        verify(replacement).setAutoCommit(false);
        verify(replacement).commit();
        verify(writer, times(2)).writeBatch(any(), eq(context), eq(rows));
        assertSame(replacement, context.getTargetConnection());
    }

    @Test
    void cancelledContextNeverStartsOrRetriesAWrite() throws Exception {
        BatchWriter writer = mock(BatchWriter.class);
        MigrationExecutor executor = executorWithWriter(writer, 3);
        Connection connection = mock(Connection.class);
        MigrationContext context = MigrationContext.builder()
                .taskId(26L)
                .targetConnection(connection)
                .cancelled(true)
                .build();

        SQLException failure = assertThrows(SQLException.class,
                () -> executor.writeBatchWithRetry(context,
                        Collections.singletonList(new Object[]{1L}), "cancelled-batch"));

        assertTrue(failure.getMessage().contains("未重试"), failure.getMessage());
        verify(writer, never()).writeBatch(any(), any(), any());
        verify(connection, never()).commit();
    }

    @Test
    void reconnectFailureAfterKnownRollbackRemainsARegularSqlFailure() throws Exception {
        BatchWriter writer = mock(BatchWriter.class);
        doThrow(new SQLException("Connection reset", "08006"))
                .when(writer).writeBatch(any(), any(), any());
        MigrationExecutor executor = executorWithWriter(writer, 1);
        Connection initial = mock(Connection.class);
        @SuppressWarnings("unchecked")
        Supplier<Connection> supplier = mock(Supplier.class);
        when(supplier.get()).thenThrow(new IllegalStateException("pool unavailable"));
        MigrationContext context = MigrationContext.builder()
                .taskId(27L)
                .targetConnection(initial)
                .destConnSupplier(supplier)
                .build();

        SQLException failure = assertThrows(SQLException.class,
                () -> executor.writeBatchWithRetry(context,
                        Collections.singletonList(new Object[]{1L}), "reconnect-batch"));

        assertTrue(!(failure instanceof CommitOutcomeUnknownException));
        assertTrue(failure.getMessage().contains("已确认回滚"), failure.getMessage());
        verify(initial).rollback();
        verify(writer, times(1)).writeBatch(any(), eq(context), any());
    }

    private MigrationExecutor executorWithWriter(BatchWriter writer, int retryCount) {
        MigrationExecutor executor = com.sqlmanager.config.TestExecutionGate.wire(new MigrationExecutor());
        ReflectionTestUtils.setField(executor, "batchWriter", writer);
        ReflectionTestUtils.setField(executor, "writeIoRetryMax", retryCount);
        ReflectionTestUtils.setField(executor, "writeIoRetryDelayMs", 0L);
        return executor;
    }
}

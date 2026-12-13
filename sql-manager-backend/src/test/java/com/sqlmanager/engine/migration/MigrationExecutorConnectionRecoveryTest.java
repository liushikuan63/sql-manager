package com.sqlmanager.engine.migration;

import com.sqlmanager.mapper.MigrationTaskMapper;
import com.sqlmanager.mapper.MigrationShardCkptMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class MigrationExecutorConnectionRecoveryTest {

    @Test
    void fullyInitializesReplacementBeforePublishingAndClosingPreviousConnection() throws Exception {
        MigrationExecutor executor = com.sqlmanager.config.TestExecutionGate.wire(new MigrationExecutor());
        Connection previous = mock(Connection.class);
        Connection replacement = mock(Connection.class);
        MigrationContext context = MigrationContext.builder()
                .taskId(7L)
                .destDbType("MYSQL")
                .targetConnection(previous)
                .destConnSupplier(() -> replacement)
                .build();

        executor.reopenTargetConnection(context);

        verify(replacement).setAutoCommit(false);
        assertSame(replacement, context.getTargetConnection());
        verify(previous).close();
    }

    @Test
    void closesRejectedReplacementAndKeepsPreviousConnectionPublished() throws Exception {
        MigrationExecutor executor = com.sqlmanager.config.TestExecutionGate.wire(new MigrationExecutor());
        Connection previous = mock(Connection.class);
        Connection replacement = mock(Connection.class);
        doThrow(new SQLException("cannot disable autocommit"))
                .when(replacement).setAutoCommit(false);
        MigrationContext context = MigrationContext.builder()
                .taskId(8L)
                .destDbType("MYSQL")
                .targetConnection(previous)
                .destConnSupplier(() -> replacement)
                .build();

        assertThrows(IllegalStateException.class, () -> executor.reopenTargetConnection(context));

        assertSame(previous, context.getTargetConnection());
        verify(replacement).close();
        verify(previous, never()).close();
    }

    @Test
    void closesReplacementWhenIdentitySessionInitializationFails() throws Exception {
        MigrationExecutor executor = com.sqlmanager.config.TestExecutionGate.wire(new MigrationExecutor());
        Connection previous = mock(Connection.class);
        Connection replacement = mock(Connection.class);
        when(replacement.prepareStatement(anyString()))
                .thenThrow(new SQLException("identity metadata unavailable"));
        MigrationContext context = MigrationContext.builder()
                .taskId(10L)
                .destDbType("SQLSERVER")
                .destSchema("dbo")
                .destTable("orders")
                .columnMappings(Collections.singletonList(MigrationContext.ColumnMapping.builder()
                        .destColumnName("id")
                        .build()))
                .targetConnection(previous)
                .destConnSupplier(() -> replacement)
                .build();

        assertThrows(IllegalStateException.class, () -> executor.reopenTargetConnection(context));

        assertSame(previous, context.getTargetConnection());
        verify(replacement).setAutoCommit(false);
        verify(replacement).close();
        verify(previous, never()).close();
    }

    @Test
    void shardSourceReconnectDoesNotReplaceOrCloseTheSharedTaskConnection() throws Exception {
        MigrationExecutor executor = com.sqlmanager.config.TestExecutionGate.wire(new MigrationExecutor());
        Connection sharedTaskConnection = mock(Connection.class);
        Connection previousShardConnection = mock(Connection.class);
        Connection replacementShardConnection = mock(Connection.class);
        MigrationContext context = MigrationContext.builder()
                .taskId(11L)
                .sourceConnection(sharedTaskConnection)
                .srcConnSupplier(() -> replacementShardConnection)
                .build();
        MigrationExecutor.SourceConnectionHandle shard =
                new MigrationExecutor.SourceConnectionHandle(previousShardConnection, false);

        executor.reopenSourceConnection(shard, context);

        assertSame(replacementShardConnection, shard.connection);
        assertSame(sharedTaskConnection, context.getSourceConnection());
        verify(previousShardConnection).close();
        verify(sharedTaskConnection, never()).close();
    }

    @Test
    void successfulExecutorReturnLeavesFinalCheckpointForController() throws Exception {
        MigrationExecutor executor = com.sqlmanager.config.TestExecutionGate.wire(new MigrationExecutor());
        CheckpointManager checkpointManager = mock(CheckpointManager.class);
        ReflectionTestUtils.setField(executor, "checkpointManager", checkpointManager);
        ReflectionTestUtils.setField(executor, "taskMapper", mock(MigrationTaskMapper.class));

        Connection source = mock(Connection.class);
        Connection target = mock(Connection.class);
        Statement countStatement = mock(Statement.class);
        ResultSet countResult = mock(ResultSet.class);
        when(source.createStatement()).thenReturn(countStatement);
        when(countStatement.executeQuery(anyString())).thenReturn(countResult);
        when(countResult.next()).thenReturn(true);
        when(countResult.getLong(1)).thenReturn(0L);
        MigrationContext context = MigrationContext.builder()
                .taskId(9L)
                .sourceConnection(source)
                .targetConnection(target)
                .srcDbType("MYSQL")
                .destDbType("MYSQL")
                .srcTable("empty_source")
                .destTable("empty_target")
                .primaryKeyColumns(Collections.singletonList("id"))
                .columnMappings(Collections.emptyList())
                .build();

        executor.execute(context);

        verify(checkpointManager, never()).clearCheckpoint(anyLong());
    }

    @Test
    void unboundedTimeFieldUsesFullTableCountAndClearsStaleTimeCursorState() throws Exception {
        MigrationExecutor executor = com.sqlmanager.config.TestExecutionGate.wire(new MigrationExecutor());
        BatchReader batchReader = mock(BatchReader.class);
        ReflectionTestUtils.setField(executor, "batchReader", batchReader);
        ReflectionTestUtils.setField(executor, "checkpointManager", mock(CheckpointManager.class));
        ReflectionTestUtils.setField(executor, "taskMapper", mock(MigrationTaskMapper.class));
        ReflectionTestUtils.setField(executor, "shardCkptMapper", mock(MigrationShardCkptMapper.class));
        MigrationContext context = MigrationContext.builder()
                .taskId(12L)
                .sourceConnection(mock(Connection.class))
                .targetConnection(mock(Connection.class))
                .srcDbType("ORACLE")
                .destDbType("MYSQL")
                .srcTable("source_records")
                .destTable("target_records")
                .timeField("CREATED_AT")
                .timeCursorIndexed(true)
                .timeCursorIndexName("IDX_CREATED_AT")
                .totalRows(42L)
                .cancelled(true)
                .columnMappings(Collections.emptyList())
                .build();

        executor.execute(context);

        assertFalse(context.isTimeCursorIndexed());
        assertNull(context.getTimeCursorIndexName());
        verify(batchReader, never()).countTotalRows(context.getSourceConnection(), context);
    }

    @Test
    void executorRejectsUnsupportedNoPrimaryKeySourcesBeforeOpeningConnections() {
        for (String dbType : Arrays.asList("MYSQL", "POSTGRESQL", "HIGHGO", "SQLSERVER", "UNKNOWN")) {
            MigrationExecutor executor = com.sqlmanager.config.TestExecutionGate.wire(new MigrationExecutor());
            Connection source = mock(Connection.class);
            Connection target = mock(Connection.class);
            MigrationContext context = MigrationContext.builder()
                    .taskId(13L)
                    .sourceConnection(source)
                    .targetConnection(target)
                    .srcDbType(dbType)
                    .destDbType("MYSQL")
                    .srcTable("source_without_pk")
                    .destTable("target_table")
                    .columnMappings(Collections.emptyList())
                    .build();

            RuntimeException failure = assertThrows(RuntimeException.class, () -> executor.execute(context));

            assertTrue(failure.getMessage().contains("稳定物理游标"), failure.getMessage());
            assertTrue(failure.getMessage().contains("结构迁移"), failure.getMessage());
            verifyNoInteractions(source, target);
        }
    }

    @Test
    void interruptedBatchDelayCannotCompleteWhenCountFailedAndSourceWasNotExhausted() throws Exception {
        MigrationExecutor executor = com.sqlmanager.config.TestExecutionGate.wire(new MigrationExecutor());
        BatchReader batchReader = mock(BatchReader.class);
        BatchWriter batchWriter = mock(BatchWriter.class);
        DataConverter dataConverter = mock(DataConverter.class);
        CheckpointManager checkpointManager = mock(CheckpointManager.class);
        MigrationTaskMapper taskMapper = mock(MigrationTaskMapper.class);
        MigrationShardCkptMapper shardMapper = mock(MigrationShardCkptMapper.class);
        ReflectionTestUtils.setField(executor, "batchReader", batchReader);
        ReflectionTestUtils.setField(executor, "batchWriter", batchWriter);
        ReflectionTestUtils.setField(executor, "dataConverter", dataConverter);
        ReflectionTestUtils.setField(executor, "checkpointManager", checkpointManager);
        ReflectionTestUtils.setField(executor, "taskMapper", taskMapper);
        ReflectionTestUtils.setField(executor, "shardCkptMapper", shardMapper);

        Connection source = mock(Connection.class);
        Connection target = mock(Connection.class);
        MigrationContext context = MigrationContext.builder()
                .taskId(14L)
                .sourceConnection(source)
                .targetConnection(target)
                .srcDbType("MYSQL")
                .destDbType("MYSQL")
                .srcTable("source_records")
                .destTable("target_records")
                .primaryKeyColumns(Collections.singletonList("id"))
                .columnMappings(Collections.singletonList(MigrationContext.ColumnMapping.builder()
                        .srcColumnName("id")
                        .destColumnName("id")
                        .srcJdbcType(Types.BIGINT)
                        .destJdbcType(Types.BIGINT)
                        .destTypeName("BIGINT")
                        .build()))
                .readBatchSize(1)
                .batchSize(1)
                .batchIntervalMs(1_000)
                .build();
        when(batchReader.countTotalRows(source, context))
                .thenThrow(new SQLException("count timeout"));
        when(batchReader.readBatch(source, context, null))
                .thenReturn(new BatchReader.BatchResult(
                        new java.util.ArrayList<>(Collections.singletonList(new Object[]{1L})), 1L, true));
        when(dataConverter.convertRow(org.mockito.ArgumentMatchers.any(Object[].class),
                org.mockito.ArgumentMatchers.eq(context)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        Thread.currentThread().interrupt();
        try {
            RuntimeException failure = assertThrows(RuntimeException.class, () -> executor.execute(context));

            assertTrue(failure.getMessage().contains("未观察到源游标耗尽"), failure.getMessage());
            assertEquals(1L, context.getMigratedRows());
            verify(checkpointManager).completeCommittedBatch(14L, 1L, 1L);
        } finally {
            Thread.interrupted();
        }
    }
}

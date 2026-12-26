package com.sqlmanager.engine.migration;

import com.sqlmanager.mapper.MigrationTaskMapper;
import com.sqlmanager.mapper.MigrationShardCkptMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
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

    @ParameterizedTest
    @CsvSource({"ORACLE,false", "ORACLE,true", "DAMENG,false", "DAMENG,true"})
    void parallelHintResumesRowidWithinIndexedTimeWindow(String dbType, boolean ignoreDup) throws Exception {
        IndexedWindowResume resume = new IndexedWindowResume(dbType, 4, IndexedWindowResume.ROWID);
        resume.context.setIgnoreDup(ignoreDup);

        resume.executor.execute(resume.context);

        assertFalse(resume.context.isTimeCursorIndexed());
        assertNull(resume.context.getTimeCursorIndexName());
        assertEquals(12L, resume.context.getMigratedRows());
        verify(resume.checkpoints, never()).clearCheckpoint(anyLong());
        verify(resume.source, never()).prepareStatement(contains("dba_ind_columns"));
        verify(resume.source).prepareStatement(contains("PARALLEL(4)"));
        verify(resume.source).prepareStatement(contains("WHERE ROWID > ?"));
        verify(resume.source).prepareStatement(contains("CREATED_AT >= TO_DATE('2024-01-01 00:00:00'"));
        verify(resume.source).prepareStatement(contains("ORDER BY ROWID"));
        verify(resume.read).setString(1, IndexedWindowResume.ROWID);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ORACLE", "DAMENG"})
    void parallelHintRejectsTimeCheckpointBeforeReadingWhenTargetHasData(String dbType) throws Exception {
        IndexedWindowResume resume = new IndexedWindowResume(dbType, 4, IndexedWindowResume.TIME_CURSOR);

        RuntimeException failure = assertThrows(RuntimeException.class, () -> resume.executor.execute(resume.context));

        assertTrue(failure.getMessage().contains("与当前迁移游标模式不兼容"), failure.getMessage());
        verify(resume.checkpoints, never()).clearCheckpoint(anyLong());
        verifyNoInteractions(resume.read);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ORACLE", "DAMENG"})
    void disabledParallelHintResumesIndexedTimeCheckpoint(String dbType) throws Exception {
        IndexedWindowResume resume = new IndexedWindowResume(dbType, 0, IndexedWindowResume.TIME_CURSOR);

        resume.executor.execute(resume.context);

        assertEquals("IDX_CREATED_AT", resume.context.getTimeCursorIndexName());
        assertEquals(12L, resume.context.getMigratedRows());
        verify(resume.checkpoints, never()).clearCheckpoint(anyLong());
        verify(resume.source).prepareStatement(contains("ORDER BY \"CREATED_AT\", ROWID"));
        verify(resume.read).setString(3, IndexedWindowResume.ROWID);
    }

    private static class IndexedWindowResume {
        static final String ROWID = "AAABbbAACAAABCDAAA";
        static final String TIME_CURSOR = "TS2|1710000000|987654321|" + ROWID;
        final MigrationExecutor executor = com.sqlmanager.config.TestExecutionGate.wire(new MigrationExecutor());
        final CheckpointManager checkpoints = mock(CheckpointManager.class);
        final Connection source = mock(Connection.class);
        final PreparedStatement read = mock(PreparedStatement.class);
        final MigrationContext context;

        IndexedWindowResume(String dbType, int parallelHint, String checkpoint) throws SQLException {
            ReflectionTestUtils.setField(executor, "checkpointManager", checkpoints);
            ReflectionTestUtils.setField(executor, "taskMapper", mock(MigrationTaskMapper.class));
            ReflectionTestUtils.setField(executor, "shardCkptMapper", mock(MigrationShardCkptMapper.class));
            ReflectionTestUtils.setField(executor, "timeCursorEnabled", true);
            ReflectionTestUtils.setField(executor, "parallelHint", parallelHint);
            executor.init();
            when(checkpoints.loadCheckpoint(15L)).thenReturn(CheckpointManager.CheckpointInfo.builder()
                    .taskId(15L).lastPkValue(checkpoint).migratedRows(12L).build());

            PreparedStatement probe = mock(PreparedStatement.class);
            ResultSet indexes = mock(ResultSet.class);
            when(source.prepareStatement(contains("dba_ind_columns"))).thenReturn(probe);
            when(probe.executeQuery()).thenReturn(indexes);
            when(indexes.next()).thenReturn(true);
            when(indexes.getString(1)).thenReturn("IDX_CREATED_AT");
            ResultSet exhausted = mock(ResultSet.class);
            when(source.prepareStatement(contains("ORDER BY"))).thenReturn(read);
            when(read.executeQuery()).thenReturn(exhausted);
            Connection target = mock(Connection.class);
            for (Connection connection : Arrays.asList(source, target)) {
                Statement count = mock(Statement.class);
                ResultSet result = mock(ResultSet.class);
                when(connection.createStatement()).thenReturn(count);
                when(count.executeQuery(anyString())).thenReturn(result);
                when(result.next()).thenReturn(true);
                when(result.getLong(1)).thenReturn(12L);
            }
            context = MigrationContext.builder()
                    .taskId(15L).sourceConnection(source).targetConnection(target)
                    .srcDbType(dbType).destDbType("MYSQL")
                    .srcTable("SOURCE_RECORDS").destTable("target_records")
                    .timeField("CREATED_AT").timeStart("2024-01-01 00:00:00")
                    .timeCursorIndexed(true).timeCursorIndexName("OLD_INDEX")
                    .columnMappings(Collections.singletonList(MigrationContext.ColumnMapping.builder()
                            .srcColumnName("ID").build()))
                    .readBatchSize(50)
                    .build();
        }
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

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void batchDelayHonorsTheGreaterOfTaskAndAdaptiveMinimum(boolean adaptiveHigher) {
        MigrationExecutor executor = new MigrationExecutor();
        MigrationContext context = MigrationContext.builder().batchIntervalMs(adaptiveHigher ? 0 : 30).build();
        long started = System.nanoTime();
        boolean ready = ReflectionTestUtils.invokeMethod(executor, "awaitNextBatch", context, adaptiveHigher ? 30L : 0L);
        assertTrue(ready);
        assertTrue(System.nanoTime() - started >= TimeUnit.MILLISECONDS.toNanos(30));
    }

    @Test
    void longBatchDelayRechecksThePauseOrCancelFlag() {
        MigrationExecutor executor = new MigrationExecutor();
        MigrationContext context = mock(MigrationContext.class);
        when(context.getBatchIntervalMs()).thenReturn(Integer.MAX_VALUE);
        when(context.isCancelled()).thenReturn(false, true);
        assertTimeoutPreemptively(Duration.ofSeconds(3), () -> {
            boolean ready = ReflectionTestUtils.invokeMethod(executor, "awaitNextBatch", context, 0L);
            assertFalse(ready);
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void interruptedBatchDelayCannotCompleteWhenCountFailedAndSourceWasNotExhausted(boolean adaptive) throws Exception {
        MigrationExecutor executor = com.sqlmanager.config.TestExecutionGate.wire(new MigrationExecutor());
        ReflectionTestUtils.setField(executor, "adaptiveIntervalEnabled", adaptive);
        ReflectionTestUtils.setField(executor, "adaptiveIntervalTracker",
                new MigrationExecutor.AdaptiveBatchIntervalTracker(0, 0, 1, 100));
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
            assertTrue(Thread.currentThread().isInterrupted());
            assertEquals(1L, context.getMigratedRows());
            verify(checkpointManager).completeCommittedBatch(14L, 1L, 1L);
        } finally {
            Thread.interrupted();
        }
    }
}

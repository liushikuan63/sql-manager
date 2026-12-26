package com.sqlmanager.engine.migration;

import com.sqlmanager.config.TestExecutionGate;
import com.sqlmanager.mapper.MigrationShardCkptMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.sql.SQLTimeoutException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MigrationExecutorAdaptiveBatchTest {
    private final MigrationExecutor executor = TestExecutionGate.wire(new MigrationExecutor());
    private final MigrationContext context = MigrationContext.builder()
            .taskId(1L).srcDbType("POSTGRESQL").destDbType("POSTGRESQL")
            .primaryKeyColumns(Collections.singletonList("id"))
            .sourceConnection(mock(Connection.class)).targetConnection(mock(Connection.class))
            .readBatchSize(8).batchSize(8).lobReadBatchSize(2)
            .adaptiveReadBatchEnabled(true).minAdaptiveReadBatchSize(1).maxAdaptiveReadBatchSize(100)
            .adaptiveWriteBatchEnabled(true).minAdaptiveWriteBatchSize(1).maxAdaptiveWriteBatchSize(100)
            .adaptiveFastThresholdCount(1).adaptiveWriteFastThresholdCount(1)
            .adaptiveSlowThresholdCount(1).adaptiveWriteSlowThresholdCount(1)
            .adaptiveFastThresholdMs(Long.MAX_VALUE).adaptiveWriteFastThresholdMs(Long.MAX_VALUE)
            .build();

    @ParameterizedTest
    @CsvSource({"true,8,8,12", "false,8,8,4", "true,1,1,2", "true,8,3,8", "false,8,3,8"})
    void adaptsOnlyFullBatchesFromConfiguredSize(boolean fast, int configured, int actual, int expected) throws Exception {
        if (!fast) {
            context.setAdaptiveFastThresholdMs(-1);
            context.setAdaptiveSlowThresholdMs(-1);
            context.setAdaptiveWriteFastThresholdMs(-1);
            context.setAdaptiveWriteSlowThresholdMs(-1);
        }
        context.setReadBatchSize(configured);
        context.setBatchSize(configured);
        context.setTotalRows(actual);
        BatchReader reader = mock(BatchReader.class);
        when(reader.readBatch(any(), any(), any())).thenReturn(new BatchReader.BatchResult(
                new ArrayList<>(Collections.nCopies(actual, new Object[]{1})), actual, false));
        wireExecution(reader, mock(CheckpointManager.class));

        executor.execute(context);

        assertEquals(actual, context.getMigratedRows());
        assertEquals(expected, context.effectiveReadBatchSize());
        assertEquals(expected, context.effectiveWriteBatchSize());
    }

    @Test
    void excludesTheWaitBetweenReadsFromBothWriteFeedbackLoopsButKeepsItInThroughput() throws Exception {
        context.setTotalRows(2L);
        context.setReadBatchSize(1);
        context.setAdaptiveReadBatchEnabled(false);
        context.setBatchSize(2);
        context.setBatchIntervalMs(50);
        doAnswer(call -> {
            TimeUnit.MILLISECONDS.sleep(20);
            return null;
        }).when(context.getTargetConnection()).commit();
        MigrationContext observed = spy(context);
        // Use the measured wall time as the threshold so a busy test host cannot make a fast write look slow.
        doAnswer(call -> observed.getLastBatchMs()).when(observed).getAdaptiveWriteFastThresholdMs();
        MigrationExecutor.AdaptiveBatchIntervalTracker tracker = mock(MigrationExecutor.AdaptiveBatchIntervalTracker.class);
        ReflectionTestUtils.setField(executor, "adaptiveIntervalEnabled", true);
        ReflectionTestUtils.setField(executor, "adaptiveIntervalTracker", tracker);
        BatchReader reader = mock(BatchReader.class);
        when(reader.readBatch(any(), any(), any()))
                .thenReturn(new BatchReader.BatchResult(new ArrayList<>(Collections.singletonList(new Object[]{1})), 1, true))
                .thenReturn(new BatchReader.BatchResult(new ArrayList<>(Collections.singletonList(new Object[]{2})), 2, true))
                .thenReturn(new BatchReader.BatchResult(Collections.emptyList(), 2, false));
        wireExecution(reader, mock(CheckpointManager.class));

        executor.execute(observed);

        assertEquals(3, observed.effectiveWriteBatchSize());
        assertEquals(2L, observed.getLastBatchRows());
        ArgumentCaptor<Long> writeTimes = ArgumentCaptor.forClass(Long.class);
        verify(tracker, times(2)).reportBatch(anyLong(), writeTimes.capture());
        assertEquals(0L, writeTimes.getAllValues().get(0));
        assertTrue(writeTimes.getValue() >= 10L, "The write sample must include commit");
        assertTrue(observed.getLastBatchMs() - writeTimes.getValue() >= 20L);
    }

    @Test
    void lobBatchCommitsBeforeReadingLargerBatchAndRespectsItsOwnLimit() throws Exception {
        context.setLobTable(true);
        context.setCurrentReadBatchSize(1);
        context.setTotalRows(3L);
        BatchReader reader = mock(BatchReader.class);
        CheckpointManager checkpoints = mock(CheckpointManager.class);
        wireExecution(reader, checkpoints);
        when(reader.readBatch(any(), any(), any())).thenReturn(new BatchReader.BatchResult(
                new ArrayList<>(Collections.singletonList(new Object[]{1})), 1, true)).thenAnswer(call -> {
            verify(checkpoints).completeCommittedBatch(1L, 1, 1L);
            assertEquals(2, context.effectiveReadBatchSize());
            return new BatchReader.BatchResult(new ArrayList<>(Collections.nCopies(2, new Object[]{2})), 3, false);
        });

        executor.execute(context);

        assertEquals(2, context.effectiveReadBatchSize());
        verify(checkpoints).completeCommittedBatch(1L, 3, 3L);
    }

    private void wireExecution(BatchReader reader, CheckpointManager checkpoints) {
        ReflectionTestUtils.setField(executor, "batchReader", reader);
        ReflectionTestUtils.setField(executor, "batchWriter", mock(BatchWriter.class));
        ReflectionTestUtils.setField(executor, "dataConverter", mock(DataConverter.class));
        ReflectionTestUtils.setField(executor, "checkpointManager", checkpoints);
        ReflectionTestUtils.setField(executor, "shardCkptMapper", mock(MigrationShardCkptMapper.class));
    }

    @Test
    void firstReadTimeoutReducesRetrySizeBeforeTheNextAttempt() throws Exception {
        ReflectionTestUtils.setField(executor, "readTimeoutRetryMax", 1);
        BatchReader reader = mock(BatchReader.class);
        when(reader.readBatch(any(), any(), any())).thenThrow(new SQLTimeoutException()).thenAnswer(call -> {
            assertEquals(4, context.effectiveReadBatchSize());
            return new BatchReader.BatchResult(Collections.emptyList(), null, false);
        });
        readWithRetry(reader, false);
    }

    @ParameterizedTest
    @CsvSource({"false,0,8", "false,24,24", "true,0,2"})
    void readGateReservesTimeForEffectiveBatch(boolean lob, int currentSize, int expectedRows) {
        context.setLobTable(lob);
        context.setCurrentReadBatchSize(currentSize);
        String group = lob ? "Lob" : "Normal";
        ReflectionTestUtils.setField(executor, "sourceRowsPerSecond" + group, 1);
        long before = System.nanoTime();
        assertEquals(Boolean.TRUE, ReflectionTestUtils.invokeMethod(executor, "acquireSourceReadGate", context));
        long after = System.nanoTime();
        long next = (long) ReflectionTestUtils.getField(executor, "sourceNextAllowedNanos" + group);
        long reservation = TimeUnit.SECONDS.toNanos(expectedRows);
        assertTrue(next >= before + reservation && next <= after + reservation);
    }

    @Test
    void cancellationDuringAcquireReturnsThePermit() {
        AdjustableSemaphore permits = new AdjustableSemaphore(1) {
            @Override
            public boolean tryAcquire(long timeout, TimeUnit unit) throws InterruptedException {
                boolean acquired = super.tryAcquire(timeout, unit);
                context.setCancelled(true);
                return acquired;
            }
        };
        ReflectionTestUtils.setField(executor, "sourceReadSemaphoreNormal", permits);
        assertEquals(Boolean.FALSE, ReflectionTestUtils.invokeMethod(executor, "acquireSourceReadGate", context));
        assertEquals(1, permits.availablePermits());
    }

    @Test
    void shardUsesAndReleasesTheSameReadPermit() throws Exception {
        AdjustableSemaphore permits = new AdjustableSemaphore(1);
        ReflectionTestUtils.setField(executor, "sourceReadSemaphoreNormal", permits);
        BatchReader reader = mock(BatchReader.class);
        when(reader.readBatchShard(any(), any(), any(), anyLong(), anyLong())).thenAnswer(call -> {
            assertEquals(0, permits.availablePermits());
            return new BatchReader.BatchResult(Collections.emptyList(), null, false);
        });
        readWithRetry(reader, true);
        assertEquals(1, permits.availablePermits());
    }

    private void readWithRetry(BatchReader reader, boolean shard) {
        MigrationExecutor.SourceConnectionHandle source =
                new MigrationExecutor.SourceConnectionHandle(context.getSourceConnection(), !shard);
        ReflectionTestUtils.invokeMethod(executor, "readBatchWithRetry", reader, source, context, null, shard, 1L, 9L);
    }
}

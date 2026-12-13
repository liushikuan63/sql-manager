package com.sqlmanager.engine.migration;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.entity.MigrationShardCkpt;
import com.sqlmanager.mapper.MigrationShardCkptMapper;
import com.sqlmanager.mapper.MigrationTaskMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CheckpointCommitIntentTest {

    private static final Pattern PARAMETER_NAME = Pattern.compile("(MPGENVAL\\d+)");

    @BeforeAll
    static void initializeMybatisPlusLambdaMetadata() {
        if (TableInfoHelper.getTableInfo(MigrationTask.class) == null) {
            TableInfoHelper.initTableInfo(
                    new MapperBuilderAssistant(new Configuration(), "checkpoint-commit-intent-test"),
                    MigrationTask.class);
        }
        if (TableInfoHelper.getTableInfo(MigrationShardCkpt.class) == null) {
            TableInfoHelper.initTableInfo(
                    new MapperBuilderAssistant(new Configuration(), "checkpoint-shard-intent-test"),
                    MigrationShardCkpt.class);
        }
    }

    @Test
    void markCommitPendingUsesRunningStatusCompareAndSet() {
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        when(mapper.update(isNull(), any())).thenReturn(1);
        CheckpointManager manager = managerWith(mapper);

        manager.markCommitPending(17L, 250L, "rows-201-250");

        LambdaUpdateWrapper<MigrationTask> update = captureOnlyUpdate(mapper);
        String where = normalize(update.getSqlSegment());
        assertTrue(where.contains("id="), where);
        assertTrue(where.contains("status="), where);
        assertTrue(update.getParamNameValuePairs().containsValue(17L));
        assertTrue(update.getParamNameValuePairs().containsValue(2));
        assertEquals(CheckpointManager.COMMIT_PENDING_CODE, assignedValue(update, "failure_code"));
        assertEquals("batch=rows-201-250,nextMigratedRows=250",
                assignedValue(update, "failure_args"));
    }

    @Test
    void markCommitPendingRejectsCompareAndSetMissBeforeTargetWrite() {
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        when(mapper.update(isNull(), any())).thenReturn(0);
        CheckpointManager manager = managerWith(mapper);

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> manager.markCommitPending(18L, 300L, "rows-251-300"));

        assertTrue(failure.getMessage().contains("目标库尚未写入"), failure.getMessage());
        verify(mapper, times(1)).update(isNull(), any());
    }

    @Test
    void completeCommittedBatchPersistsCheckpointAndClearsIntentInOneUpdate() throws Exception {
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        when(mapper.update(isNull(), any())).thenReturn(1);
        CheckpointManager manager = managerWith(mapper);

        manager.completeCommittedBatch(19L, "pk-250", 250L);

        LambdaUpdateWrapper<MigrationTask> update = captureOnlyUpdate(mapper);
        String where = normalize(update.getSqlSegment());
        assertTrue(where.contains("id="), where);
        assertTrue(where.contains("statusin("), where);
        assertTrue(where.contains("failurecode="), where);
        assertTrue(update.getParamNameValuePairs().containsValue(19L));
        assertTrue(update.getParamNameValuePairs().containsValue(2));
        assertTrue(update.getParamNameValuePairs().containsValue(CheckpointManager.COMMIT_PENDING_CODE));
        assertEquals(250L, assignedValue(update, "migrated_rows"));
        assertEquals("pk-250", assignedValue(update, "last_pk_value"));
        assertTrue(assignedValue(update, "checkpoint_time") != null);
        assertNull(assignedValue(update, "failure_code"));
        assertNull(assignedValue(update, "failure_args"));
        verify(mapper, never()).updateById(any(MigrationTask.class));
    }

    @Test
    void completeCommittedBatchTreatsCompareAndSetMissAsUnknownCommitOutcome() {
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        when(mapper.update(isNull(), any())).thenReturn(0);
        CheckpointManager manager = managerWith(mapper);

        CommitOutcomeUnknownException failure = assertThrows(CommitOutcomeUnknownException.class,
                () -> manager.completeCommittedBatch(20L, "pk-300", 300L));

        assertTrue(failure.getMessage().contains("禁止自动重试"), failure.getMessage());
        assertTrue(failure.getCause() instanceof IllegalStateException);
        verify(mapper, times(1)).update(isNull(), any());
    }

    @Test
    void completeCommittedBatchTreatsPersistenceFailureAsUnknownCommitOutcome() {
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        IllegalStateException persistenceFailure = new IllegalStateException("management database unavailable");
        when(mapper.update(isNull(), any())).thenThrow(persistenceFailure);
        CheckpointManager manager = managerWith(mapper);

        CommitOutcomeUnknownException failure = assertThrows(CommitOutcomeUnknownException.class,
                () -> manager.completeCommittedBatch(21L, "pk-350", 350L));

        assertSame(persistenceFailure, failure.getCause());
        verify(mapper, times(1)).update(isNull(), any());
    }

    @Test
    void checkpointSerializationFailureAfterTargetCommitIsOutcomeUnknown() {
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        CheckpointManager manager = managerWith(mapper);
        Object invalidKey = new Object() {
            @Override
            public String toString() {
                throw new IllegalStateException("vendor key cannot be serialized");
            }
        };

        CommitOutcomeUnknownException failure = assertThrows(CommitOutcomeUnknownException.class,
                () -> manager.completeCommittedBatch(24L, invalidKey, 400L));

        assertTrue(failure.getMessage().contains("禁止自动重试"), failure.getMessage());
        assertTrue(failure.getCause() instanceof IllegalStateException);
        verify(mapper, never()).update(isNull(), any());
    }

    @Test
    void nullCursorAfterTargetCommitKeepsThePendingIntentForReconciliation() {
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        CheckpointManager manager = managerWith(mapper);

        CommitOutcomeUnknownException failure = assertThrows(CommitOutcomeUnknownException.class,
                () -> manager.completeCommittedBatch(241L, null, 400L));

        assertTrue(failure.getMessage().contains("禁止自动重试"), failure.getMessage());
        assertTrue(failure.getCause().getMessage().contains("缺少稳定游标"));
        verify(mapper, never()).update(isNull(), any());
    }

    @Test
    void knownRollbackClearsOnlyThePendingIntent() throws Exception {
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        when(mapper.update(isNull(), any())).thenReturn(1);
        CheckpointManager manager = managerWith(mapper);

        manager.clearCommitPendingAfterKnownRollback(22L);

        LambdaUpdateWrapper<MigrationTask> update = captureOnlyUpdate(mapper);
        String where = normalize(update.getSqlSegment());
        assertTrue(where.contains("id="), where);
        assertTrue(where.contains("failurecode="), where);
        assertTrue(update.getParamNameValuePairs().containsValue(22L));
        assertTrue(update.getParamNameValuePairs().containsValue(CheckpointManager.COMMIT_PENDING_CODE));
        assertNull(assignedValue(update, "failure_code"));
        assertNull(assignedValue(update, "failure_args"));
    }

    @Test
    void knownRollbackKeepsFailClosedMarkerWhenManagementUpdateFails() {
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        when(mapper.update(isNull(), any())).thenThrow(new IllegalStateException("management unavailable"));
        CheckpointManager manager = managerWith(mapper);

        CommitOutcomeUnknownException failure = assertThrows(CommitOutcomeUnknownException.class,
                () -> manager.clearCommitPendingAfterKnownRollback(23L));

        assertTrue(failure.getMessage().contains("禁止自动重试"), failure.getMessage());
        assertTrue(failure.getCause() instanceof IllegalStateException);
        verify(mapper, times(1)).update(isNull(), any());
    }

    @Test
    void knownRollbackFailsClosedWhenPendingIntentCompareAndSetMisses() {
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        when(mapper.update(isNull(), any())).thenReturn(0);
        CheckpointManager manager = managerWith(mapper);

        CommitOutcomeUnknownException failure = assertThrows(CommitOutcomeUnknownException.class,
                () -> manager.clearCommitPendingAfterKnownRollback(26L));

        assertTrue(failure.getMessage().contains("禁止自动重试"), failure.getMessage());
        assertTrue(failure.getCause() instanceof IllegalStateException);
        verify(mapper, times(1)).update(isNull(), any());
    }

    @Test
    void retryRefusesToDeleteAnUnresolvedShardCommitIntent() {
        MigrationTaskMapper taskMapper = mock(MigrationTaskMapper.class);
        MigrationShardCkptMapper shardMapper = mock(MigrationShardCkptMapper.class);
        when(shardMapper.selectCount(any())).thenReturn(1L);
        CheckpointManager manager = managerWith(taskMapper, shardMapper);

        assertTrue(!manager.resetFailedTaskForRetry(25L));

        verify(taskMapper, never()).update(isNull(), any());
        verify(shardMapper, never()).delete(any());
    }

    @Test
    void clearCannotEraseAnUnresolvedShardIntent() {
        MigrationTaskMapper tasks = mock(MigrationTaskMapper.class);
        MigrationShardCkptMapper shards = mock(MigrationShardCkptMapper.class);
        when(shards.selectCount(any())).thenReturn(1L);
        when(tasks.update(isNull(), any())).thenReturn(1);
        CheckpointManager manager = managerWith(tasks, shards);

        assertThrows(CheckpointReconciliationRequiredException.class, () -> manager.clearCheckpoint(25L));

        verify(tasks, never()).update(isNull(), any());
        verify(shards, never()).delete(any());
    }

    @Test
    void retryPreservesDurableMainAndShardProgress() {
        MigrationTaskMapper taskMapper = mock(MigrationTaskMapper.class);
        MigrationShardCkptMapper shardMapper = mock(MigrationShardCkptMapper.class);
        when(shardMapper.selectCount(any())).thenReturn(0L);
        when(taskMapper.update(isNull(), any())).thenReturn(1);
        CheckpointManager manager = managerWith(taskMapper, shardMapper);

        assertTrue(manager.resetFailedTaskForRetry(27L));

        LambdaUpdateWrapper<MigrationTask> update = captureOnlyUpdate(taskMapper);
        String assignments = normalize(update.getSqlSet());
        String where = normalize(update.getSqlSegment());
        for (String code : java.util.Arrays.asList("commitPending", "commitOutcomeUnknown", "targetRowMismatch",
                "checkpointReconciliationRequired", "task.commitPending", "task.commitOutcomeUnknown",
                "task.targetRowMismatch", "task.checkpointReconciliationRequired")) {
            assertTrue(update.getParamNameValuePairs().containsValue(code), code);
        }
        assertTrue(where.contains("idnotin(selecttaskidfromtmigrationshardckptwherestatus=3)"), where);
        assertFalse(assignments.contains("migratedrows"), assignments);
        assertFalse(assignments.contains("lastpkvalue"), assignments);
        assertFalse(assignments.contains("checkpointtime"), assignments);
        assertEquals(1, assignedValue(update, "status"));
        verify(shardMapper, never()).delete(any());
    }

    @Test
    void checkpointReadFailureCannotMasqueradeAsANewTask() {
        MigrationTaskMapper taskMapper = mock(MigrationTaskMapper.class);
        when(taskMapper.selectById(28L)).thenThrow(new IllegalStateException("management unavailable"));
        CheckpointManager manager = managerWith(taskMapper);

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> manager.loadCheckpoint(28L));

        assertTrue(failure.getMessage().contains("拒绝按无断点任务从头执行"), failure.getMessage());
    }

    @Test
    void inconsistentDurableCheckpointFailsClosed() {
        MigrationTaskMapper taskMapper = mock(MigrationTaskMapper.class);
        MigrationTask task = new MigrationTask();
        task.setId(29L);
        task.setMigratedRows(100L);
        task.setLastPkValue(null);
        when(taskMapper.selectById(29L)).thenReturn(task);
        CheckpointManager manager = managerWith(taskMapper);

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> manager.loadCheckpoint(29L));

        assertTrue(failure.getMessage().contains("断点状态不完整"), failure.getMessage());
    }

    @Test
    void completionAndCheckpointRemovalUseOneConditionalUpdate() throws Exception {
        MigrationTaskMapper taskMapper = mock(MigrationTaskMapper.class);
        MigrationShardCkptMapper shardMapper = mock(MigrationShardCkptMapper.class);
        when(taskMapper.update(isNull(), any())).thenReturn(1);
        CheckpointManager manager = managerWith(taskMapper, shardMapper);
        java.time.LocalDateTime endedAt = java.time.LocalDateTime.of(2026, 9, 11, 10, 30);

        assertTrue(manager.completeTaskAndClearCheckpoint(30L, 500L, 500L, endedAt));

        LambdaUpdateWrapper<MigrationTask> update = captureOnlyUpdate(taskMapper);
        String where = normalize(update.getSqlSegment());
        assertTrue(where.contains("status="), where);
        assertTrue(where.contains("failurecodeisnull"), where);
        assertTrue(where.contains("idnotin"), where);
        assertTrue(update.getParamNameValuePairs().containsValue(2));
        assertEquals(3, assignedValue(update, "status"));
        assertEquals(500L, assignedValue(update, "migrated_rows"));
        assertEquals(500L, assignedValue(update, "total_rows"));
        assertNull(assignedValue(update, "last_pk_value"));
        assertNull(assignedValue(update, "checkpoint_time"));
        assertNull(assignedValue(update, "failure_code"));
        assertNull(assignedValue(update, "failure_args"));
        assertNull(assignedValue(update, "last_error"));
        verify(shardMapper).delete(any());
    }

    @Test
    void unfinishedShardPreventsCompletionAndPreservesItsEvidence() {
        MigrationTaskMapper taskMapper = mock(MigrationTaskMapper.class);
        MigrationShardCkptMapper shardMapper = mock(MigrationShardCkptMapper.class);
        when(shardMapper.selectCount(any())).thenReturn(1L);
        CheckpointManager manager = managerWith(taskMapper, shardMapper);

        CommitOutcomeUnknownException failure = assertThrows(CommitOutcomeUnknownException.class,
                () -> manager.completeTaskAndClearCheckpoint(301L, 500L, 500L,
                        java.time.LocalDateTime.of(2026, 9, 11, 10, 45)));

        assertTrue(failure.getMessage().contains("未完成或待确认的分片"), failure.getMessage());
        verify(taskMapper, never()).update(isNull(), any());
        verify(shardMapper, never()).delete(any());
    }

    @Test
    void completedTaskFinalRowCountIsNotAReplayCheckpoint() {
        MigrationTaskMapper taskMapper = mock(MigrationTaskMapper.class);
        MigrationTask task = new MigrationTask();
        task.setId(302L);
        task.setStatus(3);
        task.setMigratedRows(500L);
        when(taskMapper.selectById(302L)).thenReturn(task);
        CheckpointManager manager = managerWith(taskMapper);

        assertNull(manager.loadCheckpoint(302L));
    }

    @Test
    void clearCheckpointAcceptsChangedRowSemanticsWhenStateIsAlreadyClear() {
        MigrationTaskMapper taskMapper = mock(MigrationTaskMapper.class);
        MigrationShardCkptMapper shardMapper = mock(MigrationShardCkptMapper.class);
        MigrationTask task = new MigrationTask();
        task.setId(303L);
        task.setMigratedRows(0L);
        when(taskMapper.update(isNull(), any())).thenReturn(0);
        when(taskMapper.selectById(303L)).thenReturn(task);
        CheckpointManager manager = managerWith(taskMapper, shardMapper);

        manager.clearCheckpoint(303L);

        verify(shardMapper).delete(any());
    }

    @Test
    void checkpointClearFailureIsNotReportedAsSuccess() {
        MigrationTaskMapper taskMapper = mock(MigrationTaskMapper.class);
        MigrationShardCkptMapper shardMapper = mock(MigrationShardCkptMapper.class);
        when(taskMapper.update(isNull(), any())).thenThrow(
                new IllegalStateException("management unavailable"));
        CheckpointManager manager = managerWith(taskMapper, shardMapper);

        assertThrows(IllegalStateException.class, () -> manager.clearCheckpoint(31L));

        verify(shardMapper, never()).delete(any());
    }

    private CheckpointManager managerWith(MigrationTaskMapper mapper) {
        CheckpointManager manager = new CheckpointManager();
        ReflectionTestUtils.setField(manager, "taskMapper", mapper);
        return manager;
    }

    private CheckpointManager managerWith(MigrationTaskMapper taskMapper,
                                          MigrationShardCkptMapper shardMapper) {
        CheckpointManager manager = managerWith(taskMapper);
        ReflectionTestUtils.setField(manager, "shardCkptMapper", shardMapper);
        return manager;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private LambdaUpdateWrapper<MigrationTask> captureOnlyUpdate(MigrationTaskMapper mapper) {
        ArgumentCaptor<Wrapper<MigrationTask>> captor =
                (ArgumentCaptor) ArgumentCaptor.forClass(Wrapper.class);
        verify(mapper, times(1)).update(isNull(), captor.capture());
        assertTrue(captor.getValue() instanceof LambdaUpdateWrapper);
        return (LambdaUpdateWrapper<MigrationTask>) captor.getValue();
    }

    private Object assignedValue(LambdaUpdateWrapper<MigrationTask> update, String column) {
        String sqlSet = update.getSqlSet();
        String normalizedColumn = normalize(column);
        for (String assignment : sqlSet.split(",")) {
            if (!normalize(assignment).startsWith(normalizedColumn + "=")) {
                continue;
            }
            Matcher matcher = PARAMETER_NAME.matcher(assignment);
            if (!matcher.find()) {
                fail("No parameter placeholder found for assignment: " + assignment);
            }
            Map<String, Object> parameters = update.getParamNameValuePairs();
            assertTrue(parameters.containsKey(matcher.group(1)), assignment);
            return parameters.get(matcher.group(1));
        }
        fail("No assignment found for column " + column + " in " + sqlSet);
        return null;
    }

    private String normalize(String sql) {
        return sql.replace("`", "")
                .replace("\"", "")
                .replace("_", "")
                .replaceAll("\\s+", "")
                .toLowerCase(Locale.ROOT);
    }
}

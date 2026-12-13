package com.sqlmanager.service;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sqlmanager.config.WsEventEndpoint;
import com.sqlmanager.controller.TaskController;
import com.sqlmanager.engine.migration.CheckpointManager;
import com.sqlmanager.entity.MigrationShardCkpt;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.mapper.MigrationShardCkptMapper;
import com.sqlmanager.mapper.MigrationTaskMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class TaskRecoveryCommitIntentTest {

    private static final String COMMIT_UNKNOWN_ERROR =
            "系统在目标库批次提交与断点确认之间中断，提交结果需要人工核对，禁止自动重试";
    private static final Pattern PARAMETER_NAME = Pattern.compile("(MPGENVAL\\d+)");

    @BeforeAll
    static void initializeMybatisPlusLambdaMetadata() {
        if (TableInfoHelper.getTableInfo(MigrationTask.class) == null) {
            TableInfoHelper.initTableInfo(
                    new MapperBuilderAssistant(new Configuration(), "task-recovery-commit-intent-test"),
                    MigrationTask.class);
        }
        if (TableInfoHelper.getTableInfo(MigrationShardCkpt.class) == null) {
            TableInfoHelper.initTableInfo(
                    new MapperBuilderAssistant(new Configuration(), "shard-recovery-commit-intent-test"),
                    MigrationShardCkpt.class);
        }
    }

    @Test
    void taskCommitPendingIntentBecomesCommitOutcomeUnknownAndIsBroadcast() {
        MigrationTask task = task(31L, "task_intent");
        task.setFailureCode(CheckpointManager.COMMIT_PENDING_CODE);

        RecoveryRun run = recover(task, Collections.<MigrationShardCkpt>emptyList());

        assertRecoveryUpdate(run.taskMapper, 4, CheckpointManager.COMMIT_OUTCOME_UNKNOWN_CODE);
        verify(run.endpoint).publishTaskStatus(
                31L, 901L, "task_intent", 4, 120L, 200L,
                COMMIT_UNKNOWN_ERROR, CheckpointManager.COMMIT_OUTCOME_UNKNOWN_CODE, null);
    }

    @Test
    void shardCommitPendingIntentBecomesCommitOutcomeUnknownAndIsBroadcast() {
        MigrationTask task = task(32L, "shard_intent");
        MigrationShardCkpt shard = new MigrationShardCkpt();
        shard.setTaskId(32L);
        shard.setShardNo(1);
        shard.setStatus(3);

        RecoveryRun run = recover(task, Collections.singletonList(shard));

        assertShardCommitPendingQuery(run.shardMapper);
        assertRecoveryUpdate(run.taskMapper, 4, CheckpointManager.COMMIT_OUTCOME_UNKNOWN_CODE);
        verify(run.endpoint).publishTaskStatus(
                32L, 901L, "shard_intent", 4, 120L, 200L,
                COMMIT_UNKNOWN_ERROR, CheckpointManager.COMMIT_OUTCOME_UNKNOWN_CODE, null);
    }

    @Test
    void ordinaryInterruptedTaskRemainsRestartableAndIsBroadcast() {
        MigrationTask task = task(33L, "ordinary_interrupt");

        RecoveryRun run = recover(task, Collections.<MigrationShardCkpt>emptyList());

        assertRecoveryUpdate(run.taskMapper, 1, "restartInterrupted");
        verify(run.endpoint).publishTaskStatus(
                33L, 901L, "ordinary_interrupt", 1, 120L, 200L,
                null, "restartInterrupted", null);
    }

    @Test
    void pausedMainCommitIntentIsIsolatedBeforeResume() {
        MigrationTask task = task(34L, "paused_main_intent");
        task.setStatus(5);
        task.setFailureCode(CheckpointManager.COMMIT_PENDING_CODE);

        RecoveryRun run = recover(task, Collections.<MigrationShardCkpt>emptyList());

        assertNonRunningIsolationUpdate(run.taskMapper, false, 34L);
        assertCancellationFinalizationFailsClosed(run.taskMapper, null);
    }

    @Test
    void pausedShardCommitIntentIsIsolatedBeforeResume() {
        MigrationTask task = task(35L, "paused_shard_intent");
        task.setStatus(5);
        MigrationShardCkpt shard = new MigrationShardCkpt();
        shard.setTaskId(35L);
        shard.setShardNo(0);
        shard.setStatus(3);

        RecoveryRun run = recover(task, Collections.singletonList(shard));

        assertNonRunningIsolationUpdate(run.taskMapper, true, 35L);
        assertCancellationFinalizationFailsClosed(run.taskMapper, 35L);
    }

    @Test
    void missingShardTableStopsRecoveryBeforeAnyTaskMutation() {
        MigrationTaskMapper taskMapper = mock(MigrationTaskMapper.class);
        MigrationShardCkptMapper shardMapper = mock(MigrationShardCkptMapper.class);
        WsEventEndpoint endpoint = mock(WsEventEndpoint.class);
        when(shardMapper.selectList(any())).thenThrow(new IllegalStateException("legacy schema",
                new SQLException("Table t_migration_shard_ckpt not found", "42S02", 42102)));

        TaskRecoveryService service = service(taskMapper, shardMapper, endpoint);
        assertThrows(IllegalStateException.class, service::recoverOrphanTasks);

        verify(taskMapper, never()).update(isNull(), any());
        verify(taskMapper, never()).selectList(any());
        verifyNoInteractions(endpoint);
    }

    @Test
    void shardIntentQueryPermissionFailureStopsRecoveryWithoutMutatingTasks() {
        MigrationTaskMapper taskMapper = mock(MigrationTaskMapper.class);
        MigrationShardCkptMapper shardMapper = mock(MigrationShardCkptMapper.class);
        WsEventEndpoint endpoint = mock(WsEventEndpoint.class);
        when(shardMapper.selectList(any())).thenThrow(new IllegalStateException("query failed",
                new SQLException("permission denied", "42501", 0)));

        assertThrows(IllegalStateException.class,
                () -> service(taskMapper, shardMapper, endpoint).recoverOrphanTasks());

        verify(taskMapper, never()).update(isNull(), any());
        verify(taskMapper, never()).selectList(any());
    }

    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void markerWrittenAndTaskCancelledAfterInitialSweepIsNotFinalized() {
        MigrationTaskMapper taskMapper = mock(MigrationTaskMapper.class);
        MigrationShardCkptMapper shardMapper = mock(MigrationShardCkptMapper.class);
        WsEventEndpoint endpoint = mock(WsEventEndpoint.class);
        when(shardMapper.selectList(any())).thenReturn(Collections.<MigrationShardCkpt>emptyList());
        when(taskMapper.selectList(any())).thenReturn(Collections.<MigrationTask>emptyList());

        AtomicInteger taskStatus = new AtomicInteger(2);
        AtomicReference<String> failureCode = new AtomicReference<>();
        List<LambdaUpdateWrapper<MigrationTask>> updates = new ArrayList<>();
        when(taskMapper.update(isNull(), any())).thenAnswer(invocation -> {
            LambdaUpdateWrapper<MigrationTask> update =
                    (LambdaUpdateWrapper<MigrationTask>) invocation.getArgument(1);
            updates.add(update);
            if (updates.size() == 1) {
                // The initial sweep saw no marker. A worker then persisted its
                // commit intent and a concurrent cancel won the status CAS.
                failureCode.set(CheckpointManager.COMMIT_PENDING_CODE);
                taskStatus.set(8);
                return 0;
            }
            if (Integer.valueOf(6).equals(assignedValueOrNull(update, "status"))
                    && taskStatus.get() == 8) {
                String where = normalize(update.getSqlSegment());
                boolean excludesPending = where.contains("failurecodeisnull")
                        && where.contains("failurecodenotin")
                        && update.getParamNameValuePairs().containsValue(
                                CheckpointManager.COMMIT_PENDING_CODE)
                        && update.getParamNameValuePairs().containsValue(
                                CheckpointManager.COMMIT_OUTCOME_UNKNOWN_CODE);
                if (!excludesPending) {
                    taskStatus.set(6);
                    failureCode.set(null);
                    return 1;
                }
            }
            return 0;
        });

        service(taskMapper, shardMapper, endpoint).recoverOrphanTasks();

        assertEquals(8, taskStatus.get());
        assertEquals(CheckpointManager.COMMIT_PENDING_CODE, failureCode.get());
        assertTrue(updates.size() >= 2);
        assertEquals(new LinkedHashSet<>(Arrays.asList(1, 2, 4, 5, 6, 7, 8)),
                whereValuesForIn(updates.get(0), "status"));
        assertEquals(6, assignedValueOrNull(updates.get(1), "status"));
    }

    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void shardMarkerWrittenAndTaskCancelledAfterInitialScanIsIsolated() {
        MigrationTaskMapper taskMapper = mock(MigrationTaskMapper.class);
        MigrationShardCkptMapper shardMapper = mock(MigrationShardCkptMapper.class);
        WsEventEndpoint endpoint = mock(WsEventEndpoint.class);
        when(shardMapper.selectList(any())).thenReturn(Collections.<MigrationShardCkpt>emptyList());
        when(taskMapper.selectList(any())).thenReturn(Collections.<MigrationTask>emptyList());

        AtomicInteger taskStatus = new AtomicInteger(2);
        AtomicReference<String> failureCode = new AtomicReference<>();
        AtomicReference<Boolean> shardPending = new AtomicReference<>(false);
        List<LambdaUpdateWrapper<MigrationTask>> updates = new ArrayList<>();
        when(taskMapper.update(isNull(), any())).thenAnswer(invocation -> {
            LambdaUpdateWrapper<MigrationTask> update =
                    (LambdaUpdateWrapper<MigrationTask>) invocation.getArgument(1);
            updates.add(update);
            if (updates.size() == 1) {
                shardPending.set(true);
                taskStatus.set(8);
                return 0;
            }
            String where = normalize(update.getSqlSegment());
            Integer assignedStatus = (Integer) assignedValueOrNull(update, "status");
            if (Integer.valueOf(6).equals(assignedStatus) && taskStatus.get() == 8) {
                boolean excludesDynamicShardIntent = where.contains(
                        "idnotin(selecttaskidfromtmigrationshardckptwherestatus=3)");
                if (!excludesDynamicShardIntent || !shardPending.get()) {
                    taskStatus.set(6);
                    return 1;
                }
                return 0;
            }
            if (Integer.valueOf(4).equals(assignedStatus)
                    && where.contains("idin(selecttaskidfromtmigrationshardckptwherestatus=3)")
                    && shardPending.get()) {
                taskStatus.set(4);
                failureCode.set((String) assignedValueOrNull(update, "failure_code"));
                return 1;
            }
            return 0;
        });

        service(taskMapper, shardMapper, endpoint).recoverOrphanTasks();

        assertEquals(4, taskStatus.get());
        assertEquals(CheckpointManager.COMMIT_OUTCOME_UNKNOWN_CODE, failureCode.get());
        assertTrue(updates.size() >= 3);
        assertEquals(6, assignedValueOrNull(updates.get(1), "status"));
        assertTrue(normalize(updates.get(1).getSqlSegment()).contains(
                "idnotin(selecttaskidfromtmigrationshardckptwherestatus=3)"));
    }

    private RecoveryRun recover(MigrationTask task, List<MigrationShardCkpt> pendingShards) {
        MigrationTaskMapper taskMapper = mock(MigrationTaskMapper.class);
        MigrationShardCkptMapper shardMapper = mock(MigrationShardCkptMapper.class);
        WsEventEndpoint endpoint = mock(WsEventEndpoint.class);

        when(shardMapper.selectList(any())).thenReturn(pendingShards);
        when(taskMapper.selectList(any()))
                .thenReturn(Collections.singletonList(task))
                .thenReturn(Collections.<MigrationTask>emptyList())
                .thenReturn(Collections.<MigrationTask>emptyList());
        when(taskMapper.update(isNull(), any())).thenReturn(1);

        TaskRecoveryService service = service(taskMapper, shardMapper, endpoint);

        service.recoverOrphanTasks();
        return new RecoveryRun(taskMapper, shardMapper, endpoint);
    }

    private TaskRecoveryService service(MigrationTaskMapper taskMapper,
                                        MigrationShardCkptMapper shardMapper,
                                        WsEventEndpoint endpoint) {
        TaskRecoveryService service = com.sqlmanager.config.TestExecutionGate.wire(new TaskRecoveryService());
        ReflectionTestUtils.setField(service, "taskMapper", taskMapper);
        ReflectionTestUtils.setField(service, "shardCkptMapper", shardMapper);
        ReflectionTestUtils.setField(service, "wsEventEndpoint", endpoint);
        ReflectionTestUtils.setField(service, "rowCountPrefetchService", mock(RowCountPrefetchService.class));
        ReflectionTestUtils.setField(service, "taskController", mock(TaskController.class));
        ReflectionTestUtils.setField(service, "autoResumePendingOnStartup", false);
        return service;
    }

    private MigrationTask task(long id, String table) {
        MigrationTask task = new MigrationTask();
        task.setId(id);
        task.setProjectId(901L);
        task.setSrcTable(table);
        task.setStatus(2);
        task.setMigratedRows(120L);
        task.setTotalRows(200L);
        return task;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private void assertRecoveryUpdate(MigrationTaskMapper mapper, int expectedStatus, String expectedFailureCode) {
        ArgumentCaptor<Wrapper<MigrationTask>> captor =
                (ArgumentCaptor) ArgumentCaptor.forClass(Wrapper.class);
        verify(mapper, atLeastOnce()).update(isNull(), captor.capture());
        LambdaUpdateWrapper<MigrationTask> update = null;
        for (Wrapper<MigrationTask> captured : captor.getAllValues()) {
            if (!(captured instanceof LambdaUpdateWrapper)) {
                continue;
            }
            LambdaUpdateWrapper<MigrationTask> candidate = (LambdaUpdateWrapper<MigrationTask>) captured;
            String candidateWhere = normalize(candidate.getSqlSegment());
            if (candidateWhere.contains("id=") && candidateWhere.contains("statusin")) {
                if (update != null) {
                    fail("Multiple interrupted-task recovery updates were issued");
                }
                update = candidate;
            }
        }
        assertTrue(update != null, "Interrupted-task recovery update was not issued");

        String where = normalize(update.getSqlSegment());
        assertTrue(where.contains("id="), where);
        assertTrue(where.contains("statusin"), where);
        assertEquals(expectedStatus, assignedValue(update, "status"));
        assertEquals(expectedFailureCode, assignedValue(update, "failure_code"));
        if (expectedStatus == 1) {
            assertTrue(where.contains("failurecodenotin"), where);
            assertTrue(update.getParamNameValuePairs().containsValue(
                    CheckpointManager.COMMIT_PENDING_CODE));
            assertTrue(update.getParamNameValuePairs().containsValue(
                    CheckpointManager.COMMIT_OUTCOME_UNKNOWN_CODE));
        }
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private void assertShardCommitPendingQuery(MigrationShardCkptMapper mapper) {
        ArgumentCaptor<Wrapper<MigrationShardCkpt>> captor =
                (ArgumentCaptor) ArgumentCaptor.forClass(Wrapper.class);
        verify(mapper).selectList(captor.capture());
        assertTrue(captor.getValue() instanceof LambdaQueryWrapper);
        LambdaQueryWrapper<MigrationShardCkpt> query =
                (LambdaQueryWrapper<MigrationShardCkpt>) captor.getValue();
        String where = normalize(query.getSqlSegment());
        assertTrue(where.contains("status="), where);
        assertTrue(query.getParamNameValuePairs().containsValue(3));
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private void assertNonRunningIsolationUpdate(MigrationTaskMapper mapper,
                                                 boolean shardIntent, long taskId) {
        ArgumentCaptor<Wrapper<MigrationTask>> captor =
                (ArgumentCaptor) ArgumentCaptor.forClass(Wrapper.class);
        verify(mapper, atLeastOnce()).update(isNull(), captor.capture());
        for (Wrapper<MigrationTask> captured : captor.getAllValues()) {
            if (!(captured instanceof LambdaUpdateWrapper)) {
                continue;
            }
            LambdaUpdateWrapper<MigrationTask> update = (LambdaUpdateWrapper<MigrationTask>) captured;
            String where = normalize(update.getSqlSegment());
            if (!where.contains("statusin") || (shardIntent
                    ? !where.contains("idin")
                    : !where.contains("failurecode="))) {
                continue;
            }
            assertEquals(4, assignedValue(update, "status"));
            assertEquals(CheckpointManager.COMMIT_OUTCOME_UNKNOWN_CODE,
                    assignedValue(update, "failure_code"));
            assertEquals(new LinkedHashSet<>(Arrays.asList(1, 2, 4, 5, 6, 7, 8)),
                    whereValuesForIn(update, "status"));
            if (shardIntent) {
                assertTrue(update.getParamNameValuePairs().containsValue(taskId));
            } else {
                assertTrue(update.getParamNameValuePairs().containsValue(
                        CheckpointManager.COMMIT_PENDING_CODE));
            }
            return;
        }
        fail("Non-running commit intent isolation update was not issued");
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private void assertCancellationFinalizationFailsClosed(MigrationTaskMapper mapper,
                                                            Long pendingShardTaskId) {
        ArgumentCaptor<Wrapper<MigrationTask>> captor =
                (ArgumentCaptor) ArgumentCaptor.forClass(Wrapper.class);
        verify(mapper, atLeastOnce()).update(isNull(), captor.capture());
        for (Wrapper<MigrationTask> captured : captor.getAllValues()) {
            if (!(captured instanceof LambdaUpdateWrapper)) {
                continue;
            }
            LambdaUpdateWrapper<MigrationTask> update = (LambdaUpdateWrapper<MigrationTask>) captured;
            if (!Integer.valueOf(6).equals(assignedValueOrNull(update, "status"))) {
                continue;
            }
            String where = normalize(update.getSqlSegment());
            assertTrue(where.contains("status="), where);
            assertTrue(where.contains("failurecodeisnull"), where);
            assertTrue(where.contains("failurecodenotin"), where);
            assertTrue(update.getParamNameValuePairs().containsValue(
                    CheckpointManager.COMMIT_PENDING_CODE));
            assertTrue(update.getParamNameValuePairs().containsValue(
                    CheckpointManager.COMMIT_OUTCOME_UNKNOWN_CODE));
            assertTrue(where.contains(
                    "idnotin(selecttaskidfromtmigrationshardckptwherestatus=3)"), where);
            if (pendingShardTaskId != null) {
                assertTrue(where.contains("idnotin"), where);
                assertTrue(update.getParamNameValuePairs().containsValue(pendingShardTaskId));
            }
            return;
        }
        fail("Cancellation finalization update was not issued");
    }

    private Set<Object> whereValuesForIn(LambdaUpdateWrapper<MigrationTask> update,
                                         String column) {
        Pattern inClause = Pattern.compile("(?i)(?:`|\\\")?" + Pattern.quote(column)
                + "(?:`|\\\")?\\s+IN\\s*\\(([^)]*)\\)");
        Matcher clause = inClause.matcher(update.getSqlSegment());
        if (!clause.find()) {
            fail("No IN clause found for column " + column + " in " + update.getSqlSegment());
        }
        Set<Object> values = new LinkedHashSet<>();
        Matcher parameters = PARAMETER_NAME.matcher(clause.group(1));
        while (parameters.find()) {
            values.add(update.getParamNameValuePairs().get(parameters.group(1)));
        }
        return values;
    }

    private Object assignedValueOrNull(LambdaUpdateWrapper<MigrationTask> update, String column) {
        String sqlSet = update.getSqlSet();
        String normalizedColumn = normalize(column);
        for (String assignment : sqlSet.split(",")) {
            if (!normalize(assignment).startsWith(normalizedColumn + "=")) {
                continue;
            }
            Matcher matcher = PARAMETER_NAME.matcher(assignment);
            if (!matcher.find()) {
                return null;
            }
            return update.getParamNameValuePairs().get(matcher.group(1));
        }
        return null;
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

    private static final class RecoveryRun {
        private final MigrationTaskMapper taskMapper;
        private final MigrationShardCkptMapper shardMapper;
        private final WsEventEndpoint endpoint;

        private RecoveryRun(MigrationTaskMapper taskMapper, MigrationShardCkptMapper shardMapper,
                            WsEventEndpoint endpoint) {
            this.taskMapper = taskMapper;
            this.shardMapper = shardMapper;
            this.endpoint = endpoint;
        }
    }
}

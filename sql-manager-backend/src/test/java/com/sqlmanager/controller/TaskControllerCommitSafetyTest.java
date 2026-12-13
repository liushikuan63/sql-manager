package com.sqlmanager.controller;

import com.sqlmanager.common.result.Result;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sqlmanager.engine.ddl.DDLGenerator;
import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.engine.migration.CheckpointManager;
import com.sqlmanager.engine.migration.CommitOutcomeUnknownException;
import com.sqlmanager.engine.migration.MigrationContext;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.mapper.MigrationTaskMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.Collections;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TaskControllerCommitSafetyTest {

    @BeforeAll
    static void initializeMybatisPlusLambdaMetadata() {
        if (TableInfoHelper.getTableInfo(MigrationTask.class) == null) {
            TableInfoHelper.initTableInfo(
                    new MapperBuilderAssistant(new Configuration(), "task-controller-commit-safety-test"),
                    MigrationTask.class);
        }
    }

    @Test
    void startRejectsCommitOutcomeUnknownWithoutUpdatingTask() {
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        when(mapper.selectById(41L)).thenReturn(commitOutcomeUnknownTask(41L));
        TaskController controller = controllerWith(mapper);

        Result<?> result = controller.action(41L, "start");

        assertEquals(409, result.getCode());
        assertEquals("task.commitReconciliation.startRequired", result.getMessageKey());
        assertTrue(result.getMessage().contains("人工核对"), result.getMessage());
        verify(mapper, never()).update(any(), any());
        verify(mapper, never()).updateById(any(MigrationTask.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"commitPending", "commitOutcomeUnknown", "targetRowMismatch", "checkpointReconciliationRequired",
            "task.commitPending", "task.commitOutcomeUnknown", "task.targetRowMismatch", "task.checkpointReconciliationRequired"})
    void retryRejectsCommitOutcomeUnknownWithoutClearingCheckpoint(String code) {
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        MigrationTask task = commitOutcomeUnknownTask(42L);
        task.setFailureCode(code);
        when(mapper.selectById(42L)).thenReturn(task);
        CheckpointManager checkpoints = mock(CheckpointManager.class);
        when(checkpoints.resetFailedTaskForRetry(42L)).thenReturn(true);
        TaskController controller = controllerWith(mapper);
        ReflectionTestUtils.setField(controller, "checkpointManager", checkpoints);
        ReflectionTestUtils.setField(controller, "wsEventEndpoint", mock(com.sqlmanager.config.WsEventEndpoint.class));

        Result<?> result = controller.action(42L, "retry");

        assertEquals(409, result.getCode());
        assertEquals("task.commitReconciliation.retryRequired", result.getMessageKey());
        assertTrue(result.getMessage().contains("禁止重试"), result.getMessage());
        verify(checkpoints, never()).resetFailedTaskForRetry(42L);
        verify(mapper, never()).update(any(), any());
        verify(mapper, never()).updateById(any(MigrationTask.class));
    }

    @Test
    void retryPreservesTheDurableCheckpointProgressInPublishedState() {
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        CheckpointManager checkpointManager = mock(CheckpointManager.class);
        MigrationTask task = new MigrationTask();
        task.setId(46L);
        task.setStatus(4);
        task.setMigratedRows(120L);
        task.setLastPkValue("pk-120");
        task.setCheckpointTime(java.time.LocalDateTime.of(2026, 9, 11, 11, 0));
        when(mapper.selectById(46L)).thenReturn(task);
        when(checkpointManager.resetFailedTaskForRetry(46L)).thenReturn(true);
        TaskController controller = controllerWith(mapper);
        ReflectionTestUtils.setField(controller, "checkpointManager", checkpointManager);
        ReflectionTestUtils.setField(controller, "wsEventEndpoint", mock(com.sqlmanager.config.WsEventEndpoint.class));

        Result<?> result = controller.action(46L, "retry");

        assertEquals(0, result.getCode());
        assertEquals(1, task.getStatus());
        assertEquals(120L, task.getMigratedRows());
        assertEquals("pk-120", task.getLastPkValue());
        assertEquals(java.time.LocalDateTime.of(2026, 9, 11, 11, 0), task.getCheckpointTime());
        verify(checkpointManager).resetFailedTaskForRetry(46L);
    }

    @Test
    void targetRowMismatchRequiresManualReconciliation() {
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        MigrationTask task = commitOutcomeUnknownTask(47L);
        task.setFailureCode(CheckpointManager.TARGET_ROW_MISMATCH_CODE);
        when(mapper.selectById(47L)).thenReturn(task);
        TaskController controller = controllerWith(mapper);

        Result<?> result = controller.action(47L, "retry");

        assertEquals(409, result.getCode());
        assertEquals("task.commitReconciliation.retryRequired", result.getMessageKey());
        verify(mapper, never()).update(any(), any());
    }

    @Test
    void incompatibleCheckpointRequiresManualReconciliation() {
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        MigrationTask task = commitOutcomeUnknownTask(48L);
        task.setFailureCode(CheckpointManager.CHECKPOINT_RECONCILIATION_CODE);
        when(mapper.selectById(48L)).thenReturn(task);
        TaskController controller = controllerWith(mapper);

        Result<?> result = controller.action(48L, "retry");

        assertEquals(409, result.getCode());
        assertEquals("task.commitReconciliation.retryRequired", result.getMessageKey());
        verify(mapper, never()).update(any(), any());
    }

    @Test
    void structureDdlCommitFailureIsUnknownAndDoesNotRollback() throws Exception {
        TaskController controller = com.sqlmanager.config.TestExecutionGate.wire(new TaskController());
        Connection connection = mock(Connection.class);
        SQLException commitFailure = new SQLException("structure commit acknowledgement lost", "08006", 57);
        doThrow(commitFailure).when(connection).commit();

        InvocationTargetException invocation = assertThrows(InvocationTargetException.class,
                () -> invokeCommit(controller, connection, 43L, "目标结构"));

        assertTrue(invocation.getCause() instanceof CommitOutcomeUnknownException);
        CommitOutcomeUnknownException failure = (CommitOutcomeUnknownException) invocation.getCause();
        assertSame(commitFailure, failure.getCause());
        assertEquals("08006", failure.getSQLState());
        assertEquals(57, failure.getErrorCode());
        assertTrue(failure.getMessage().contains("目标结构提交结果未知"), failure.getMessage());
        verify(connection, never()).rollback();
        verify(connection, never()).rollback(any(Savepoint.class));
    }

    @Test
    void indexCommitFailureIsUnknownAndDoesNotRollback() throws Exception {
        TaskController controller = com.sqlmanager.config.TestExecutionGate.wire(new TaskController());
        Connection connection = mock(Connection.class);
        DDLGenerator generator = mock(DDLGenerator.class);
        Statement statement = mock(Statement.class);
        Savepoint savepoint = mock(Savepoint.class);
        TableMeta table = TableMeta.builder().tableName("events").build();
        String sql = "CREATE INDEX idx_events_created_at ON events (created_at)";
        SQLException commitFailure = new SQLException("index commit acknowledgement lost", "08006", 58);

        when(generator.getDbType()).thenReturn("POSTGRESQL");
        when(generator.generateCreateIndexes(table)).thenReturn(Collections.singletonList(sql));
        when(connection.getAutoCommit()).thenReturn(false);
        when(connection.setSavepoint()).thenReturn(savepoint);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.execute(sql)).thenReturn(true);
        doThrow(commitFailure).when(connection).commit();

        CommitOutcomeUnknownException failure = assertThrows(CommitOutcomeUnknownException.class,
                () -> controller.executeIndexDdl(connection, generator, table));

        assertSame(commitFailure, failure.getCause());
        assertEquals("08006", failure.getSQLState());
        assertEquals(58, failure.getErrorCode());
        assertTrue(failure.getMessage().contains("目标索引提交结果未知"), failure.getMessage());
        verify(connection).releaseSavepoint(savepoint);
        verify(connection, never()).rollback();
        verify(connection, never()).rollback(any(Savepoint.class));
    }

    @Test
    void unknownCommitClosePathSkipsRollbackAndClosesCurrentAndInitialConnections() throws Exception {
        TaskController controller = com.sqlmanager.config.TestExecutionGate.wire(new TaskController());
        Connection initialSource = mock(Connection.class);
        Connection initialTarget = mock(Connection.class);
        Connection currentSource = mock(Connection.class);
        Connection currentTarget = mock(Connection.class);
        MigrationContext context = MigrationContext.builder()
                .sourceConnection(currentSource)
                .targetConnection(currentTarget)
                .build();

        invokeCloseTaskConnections(controller, initialSource, initialTarget, context, 44L, true);

        verify(currentTarget, never()).rollback();
        verify(initialTarget, never()).rollback();
        verify(currentTarget).close();
        verify(initialTarget).close();
        verify(currentSource).close();
        verify(initialSource).close();
    }

    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void cancellationFinalizationExcludesMainAndShardCommitIntents() {
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        ArgumentCaptor<Wrapper<MigrationTask>> wrapperCaptor = ArgumentCaptor.forClass(Wrapper.class);
        when(mapper.update(isNull(), wrapperCaptor.capture())).thenReturn(0);
        TaskController controller = controllerWith(mapper);

        ReflectionTestUtils.invokeMethod(controller, "finishCancellationAfterCleanup", 45L);

        LambdaUpdateWrapper<MigrationTask> update =
                (LambdaUpdateWrapper<MigrationTask>) wrapperCaptor.getValue();
        String where = update.getSqlSegment().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
        assertTrue(where.contains("status"), where);
        String failureColumn = TableInfoHelper.getTableInfo(MigrationTask.class).getFieldList().stream()
                .filter(field -> "failureCode".equals(field.getProperty())).findFirst()
                .orElseThrow(AssertionError::new).getColumn();
        assertTrue(where.contains(failureColumn.toLowerCase(Locale.ROOT)), where);
        assertTrue(update.getParamNameValuePairs().containsValue(
                CheckpointManager.COMMIT_PENDING_CODE), update.getParamNameValuePairs().toString());
        assertTrue(update.getParamNameValuePairs().containsValue(
                CheckpointManager.COMMIT_OUTCOME_UNKNOWN_CODE), update.getParamNameValuePairs().toString());
        assertTrue(where.contains("select task_id from t_migration_shard_ckpt where status = 3"), where);
    }

    private TaskController controllerWith(MigrationTaskMapper mapper) {
        TaskController controller = com.sqlmanager.config.TestExecutionGate.wire(new TaskController());
        ReflectionTestUtils.setField(controller, "taskMapper", mapper);
        return controller;
    }

    private MigrationTask commitOutcomeUnknownTask(long id) {
        MigrationTask task = new MigrationTask();
        task.setId(id);
        task.setStatus(4);
        task.setFailureCode(CheckpointManager.COMMIT_OUTCOME_UNKNOWN_CODE);
        task.setLastPkValue("pk-100");
        task.setMigratedRows(100L);
        return task;
    }

    private void invokeCommit(TaskController controller, Connection connection, Long taskId, String phase)
            throws Exception {
        Method method = TaskController.class.getDeclaredMethod(
                "commitTargetOrThrow", Connection.class, Long.class, String.class);
        method.setAccessible(true);
        method.invoke(controller, connection, taskId, phase);
    }

    private void invokeCloseTaskConnections(TaskController controller,
                                            Connection initialSource,
                                            Connection initialTarget,
                                            MigrationContext context,
                                            Long taskId,
                                            boolean skipTargetRollback) throws Exception {
        Method method = TaskController.class.getDeclaredMethod(
                "closeTaskConnections", Connection.class, Connection.class,
                MigrationContext.class, Long.class, boolean.class);
        method.setAccessible(true);
        method.invoke(controller, initialSource, initialTarget, context, taskId, skipTargetRollback);
    }
}

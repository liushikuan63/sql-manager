package com.sqlmanager.service;

import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.sqlmanager.config.WsEventEndpoint;
import com.sqlmanager.controller.TaskController;
import com.sqlmanager.engine.migration.CheckpointManager;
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
import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TaskRecoveryServiceTest {

    @BeforeAll
    static void initializeMybatisPlusLambdaMetadata() {
        if (TableInfoHelper.getTableInfo(MigrationTask.class) == null) {
            TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new Configuration(), "migration-task-test"),
                    MigrationTask.class);
        }
    }

    @Test
    void broadcastsOnlyTasksWhoseCompareAndSetRecoverySucceeded() {
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        WsEventEndpoint endpoint = mock(WsEventEndpoint.class);
        MigrationTask recovered = task(11L, 101L, "recovered_table");
        MigrationTask claimedByAnotherNode = task(12L, 101L, "claimed_table");

        when(mapper.selectList(any()))
                .thenReturn(Arrays.asList(recovered, claimedByAnotherNode))
                .thenReturn(Collections.emptyList())
                .thenReturn(Collections.emptyList());
        // Startup intent sweep, CANCELLING finalization, and the dynamic shard-intent
        // sweep precede the two per-task CAS updates.
        when(mapper.update(isNull(), any())).thenReturn(0, 0, 0, 1, 0);

        TaskRecoveryService service = com.sqlmanager.config.TestExecutionGate.wire(new TaskRecoveryService());
        ReflectionTestUtils.setField(service, "taskMapper", mapper);
        ReflectionTestUtils.setField(service, "shardCkptMapper", mock(MigrationShardCkptMapper.class));
        ReflectionTestUtils.setField(service, "wsEventEndpoint", endpoint);
        ReflectionTestUtils.setField(service, "rowCountPrefetchService", mock(RowCountPrefetchService.class));
        ReflectionTestUtils.setField(service, "taskController", mock(TaskController.class));
        ReflectionTestUtils.setField(service, "autoResumePendingOnStartup", false);

        service.recoverOrphanTasks();

        verify(endpoint).publishTaskStatus(11L, 101L, "recovered_table", 1,
                null, null, null, "restartInterrupted", null);
        verify(endpoint, never()).publishTaskStatus(12L, 101L, "claimed_table", 1,
                null, null, null, "restartInterrupted", null);
    }

    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void historicalFalseCompletionRequiresManualReconciliation() {
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        WsEventEndpoint endpoint = mock(WsEventEndpoint.class);
        MigrationTask task = task(13L, 101L, "partial_table");
        task.setStatus(3);
        task.setMigratedRows(50L);
        task.setTotalRows(100L);
        when(mapper.selectList(any())).thenReturn(Collections.singletonList(task));
        when(mapper.update(isNull(), any())).thenReturn(1);
        TaskRecoveryService service = service(mapper, mock(MigrationShardCkptMapper.class), endpoint,
                mock(RowCountPrefetchService.class), mock(TaskController.class));

        ReflectionTestUtils.invokeMethod(service, "auditFakeCompletedTasks");

        ArgumentCaptor<Wrapper<MigrationTask>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(mapper).update(isNull(), captor.capture());
        LambdaUpdateWrapper<MigrationTask> update = (LambdaUpdateWrapper<MigrationTask>) captor.getValue();
        assertTrue(update.getParamNameValuePairs().containsValue(
                CheckpointManager.COMMIT_OUTCOME_UNKNOWN_CODE));
        verify(endpoint).publishTaskStatus(org.mockito.ArgumentMatchers.eq(13L),
                org.mockito.ArgumentMatchers.eq(101L),
                org.mockito.ArgumentMatchers.eq("partial_table"),
                org.mockito.ArgumentMatchers.eq(4),
                org.mockito.ArgumentMatchers.eq(50L),
                org.mockito.ArgumentMatchers.eq(100L),
                org.mockito.ArgumentMatchers.contains("禁止自动重试"),
                org.mockito.ArgumentMatchers.eq(CheckpointManager.COMMIT_OUTCOME_UNKNOWN_CODE),
                org.mockito.ArgumentMatchers.eq("migratedRows=50,totalRows=100"));
    }

    @Test
    void historicalCompletionAuditFailureStopsStartup() {
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        when(mapper.selectList(any())).thenThrow(new IllegalStateException("management unavailable"));
        TaskRecoveryService service = service(mapper, mock(MigrationShardCkptMapper.class),
                mock(WsEventEndpoint.class), mock(RowCountPrefetchService.class), mock(TaskController.class));

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> ReflectionTestUtils.invokeMethod(service, "auditFakeCompletedTasks"));

        assertTrue(failure.getMessage().contains("无法确认历史完成任务"));
    }

    @Test
    void missingShardCheckpointTableStopsStartupUntilExplicitSchemaUpgrade() {
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        MigrationShardCkptMapper shardMapper = mock(MigrationShardCkptMapper.class);
        WsEventEndpoint endpoint = mock(WsEventEndpoint.class);
        when(shardMapper.selectList(any())).thenThrow(new IllegalStateException("legacy schema",
                new SQLException("Table t_migration_shard_ckpt not found", "42S02", 42102)));

        TaskRecoveryService service = service(mapper, shardMapper, endpoint,
                mock(RowCountPrefetchService.class), mock(TaskController.class));

        IllegalStateException failure = assertThrows(IllegalStateException.class, service::recoverOrphanTasks);
        assertTrue(failure.getCause() instanceof IllegalStateException);
        assertTrue(failure.getCause().getMessage().contains("APP_SCHEMA_MIGRATION_ENABLED"));
        verifyNoInteractions(mapper, endpoint);
    }

    @Test
    void shardCheckpointPermissionFailureStopsStartupRecovery() {
        assertShardCheckpointQueryFailsClosed(
                new SQLException("permission denied for table t_migration_shard_ckpt", "42501", 0));
    }

    @Test
    void shardCheckpointConnectionFailureStopsStartupRecovery() {
        assertShardCheckpointQueryFailsClosed(
                new SQLException("connection reset while reading t_migration_shard_ckpt", "08006", 0));
    }

    @Test
    void shardCheckpointTimeoutStopsStartupRecovery() {
        assertShardCheckpointQueryFailsClosed(
                new SQLException("query timeout while reading t_migration_shard_ckpt", "HYT00", 0));
    }

    @Test
    void missingObjectCodeForAnotherTableDoesNotEnableLegacyFallback() {
        assertShardCheckpointQueryFailsClosed(
                new SQLException("Table unrelated_checkpoint not found", "42S02", 1146));
    }

    @Test
    void permissionFailureCannotBorrowMissingCodeFromAnotherChainedException() {
        SQLException permissionFailure = new SQLException(
                "permission denied for table t_migration_shard_ckpt", "42501", 0);
        permissionFailure.setNextException(
                new SQLException("Table unrelated_checkpoint not found", "42S02", 1146));

        assertShardCheckpointQueryFailsClosed(permissionFailure);
    }

    private void assertShardCheckpointQueryFailsClosed(SQLException sqlFailure) {
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        MigrationShardCkptMapper shardMapper = mock(MigrationShardCkptMapper.class);
        WsEventEndpoint endpoint = mock(WsEventEndpoint.class);
        RowCountPrefetchService prefetchService = mock(RowCountPrefetchService.class);
        TaskController taskController = mock(TaskController.class);
        when(shardMapper.selectList(any())).thenThrow(new IllegalStateException("shard query failed", sqlFailure));

        TaskRecoveryService service = service(mapper, shardMapper, endpoint, prefetchService, taskController);
        IllegalStateException failure = assertThrows(IllegalStateException.class, service::recoverOrphanTasks);

        assertTrue(failure.getMessage().contains("拒绝进入可执行状态"));
        verifyNoInteractions(mapper, endpoint, prefetchService, taskController);
    }

    private TaskRecoveryService service(MigrationTaskMapper mapper,
                                        MigrationShardCkptMapper shardMapper,
                                        WsEventEndpoint endpoint,
                                        RowCountPrefetchService prefetchService,
                                        TaskController taskController) {
        TaskRecoveryService service = com.sqlmanager.config.TestExecutionGate.wire(new TaskRecoveryService());
        ReflectionTestUtils.setField(service, "taskMapper", mapper);
        ReflectionTestUtils.setField(service, "shardCkptMapper", shardMapper);
        ReflectionTestUtils.setField(service, "wsEventEndpoint", endpoint);
        ReflectionTestUtils.setField(service, "rowCountPrefetchService", prefetchService);
        ReflectionTestUtils.setField(service, "taskController", taskController);
        ReflectionTestUtils.setField(service, "autoResumePendingOnStartup", false);
        return service;
    }

    private MigrationTask task(long id, long projectId, String table) {
        MigrationTask task = new MigrationTask();
        task.setId(id);
        task.setProjectId(projectId);
        task.setSrcTable(table);
        return task;
    }
}

package com.sqlmanager.config;

import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.controller.TaskController;
import com.sqlmanager.mapper.*;
import com.sqlmanager.service.RowCountPrefetchService;
import com.sqlmanager.service.TaskRecoveryService;
import com.sqlmanager.service.validation.ValidationJobService;
import com.sqlmanager.service.validation.ValidationServiceTestSupport;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Collections;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ManagementRecoveryGateTest {
    @org.junit.jupiter.api.BeforeAll
    static void initializeMapperMetadata() {
        for (Class<?> entity : new Class<?>[]{com.sqlmanager.entity.MigrationTask.class,
                com.sqlmanager.entity.MigrationShardCkpt.class}) {
            if (com.baomidou.mybatisplus.core.metadata.TableInfoHelper.getTableInfo(entity) == null) {
                com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
                        new org.apache.ibatis.builder.MapperBuilderAssistant(
                                new org.apache.ibatis.session.Configuration(), "management-recovery-gate-test"), entity);
            }
        }
    }

    @Test
    void bothRecoveriesRunWithOwnershipBeforeReadyAndDuplicateEventsDoNotRepeatCas() {
        RuntimeExecutionGate gate = ownedStartingGate();
        MigrationTaskMapper tasks = mock(MigrationTaskMapper.class);
        MigrationShardCkptMapper shards = mock(MigrationShardCkptMapper.class);
        when(tasks.selectList(any())).thenReturn(Collections.emptyList());
        when(shards.selectList(any())).thenReturn(Collections.emptyList());
        TaskRecoveryService recovery = recovery(gate, tasks, shards);
        recovery.recoverOrphanTasks();
        assertFalse(gate.isReady());
        int taskCalls = mockingDetails(tasks).getInvocations().size();
        int shardCalls = mockingDetails(shards).getInvocations().size();
        recovery.recoverOrphanTasks();
        assertEquals(taskCalls, mockingDetails(tasks).getInvocations().size());
        assertEquals(shardCalls, mockingDetails(shards).getInvocations().size());

        ValidationReportMapper reports = mock(ValidationReportMapper.class);
        when(reports.selectList(any())).thenReturn(Collections.emptyList());
        ValidationJobService validation = validation(gate, reports);
        try {
            validation.initialize();
            assertTrue(gate.isReady());
            validation.initialize();
            verify(reports, times(1)).selectList(any());
            recovery.resumeRecoveredWork();
            int scheduledCalls = mockingDetails(tasks).getInvocations().size();
            recovery.resumeRecoveredWork();
            assertEquals(scheduledCalls, mockingDetails(tasks).getInvocations().size());
        } finally { validation.shutdown(); }
    }

    @Test
    void recoveryWithoutOwnerCannotReadOrRewriteAnyTask() {
        RuntimeExecutionGate gate = new RuntimeExecutionGate(5000);
        for (RuntimeExecutionGate.Stage stage : RuntimeExecutionGate.Stage.values()) gate.complete(stage);
        MigrationTaskMapper tasks = mock(MigrationTaskMapper.class);
        MigrationShardCkptMapper shards = mock(MigrationShardCkptMapper.class);
        assertThrows(IllegalStateException.class, () -> recovery(gate, tasks, shards).recoverOrphanTasks());
        verifyNoInteractions(tasks, shards);
        assertFalse(gate.isReady());
    }

    @Test
    void taskRecoveryFailureLatchesClosedEvenIfAllLateStagesComplete() {
        RuntimeExecutionGate gate = ownedStartingGate();
        MigrationTaskMapper tasks = mock(MigrationTaskMapper.class);
        MigrationShardCkptMapper shards = mock(MigrationShardCkptMapper.class);
        when(shards.selectList(any())).thenThrow(new IllegalStateException("isolated database failure"));
        assertThrows(IllegalStateException.class, () -> recovery(gate, tasks, shards).recoverOrphanTasks());
        for (RuntimeExecutionGate.Stage stage : RuntimeExecutionGate.Stage.values()) gate.complete(stage);
        assertFalse(gate.isReady());
        assertTrue(gate.getStateDescription().contains("TASK_RECOVERY_FAILED"));
    }

    @Test
    void validationRecoveryFailureCannotBeConvertedToReadyByTaskRecovery() {
        RuntimeExecutionGate gate = ownedStartingGate();
        ValidationReportMapper reports = mock(ValidationReportMapper.class);
        when(reports.selectList(any())).thenThrow(new IllegalStateException("isolated report failure"));
        ValidationJobService validation = validation(gate, reports);
        assertThrows(IllegalStateException.class, validation::initialize);
        for (RuntimeExecutionGate.Stage stage : RuntimeExecutionGate.Stage.values()) gate.complete(stage);
        assertFalse(gate.isReady());
        assertTrue(gate.getStateDescription().contains("VALIDATION_RECOVERY_FAILED"));
        assertEquals(503, validation.submit(1L, Collections.emptyMap()).getCode());
        validation.shutdown();
    }

    private static RuntimeExecutionGate ownedStartingGate() {
        RuntimeExecutionGate gate = new RuntimeExecutionGate(60000, () -> 0L);
        gate.confirmOwnership();
        gate.complete(RuntimeExecutionGate.Stage.SQL_INITIALIZED);
        gate.complete(RuntimeExecutionGate.Stage.SCHEMA_VALIDATED);
        return gate;
    }

    private static TaskRecoveryService recovery(RuntimeExecutionGate gate, MigrationTaskMapper tasks,
                                                MigrationShardCkptMapper shards) {
        TaskRecoveryService service = new TaskRecoveryService();
        ReflectionTestUtils.setField(service, "executionGate", gate);
        ReflectionTestUtils.setField(service, "taskMapper", tasks);
        ReflectionTestUtils.setField(service, "shardCkptMapper", shards);
        ReflectionTestUtils.setField(service, "wsEventEndpoint", mock(WsEventEndpoint.class));
        ReflectionTestUtils.setField(service, "rowCountPrefetchService", mock(RowCountPrefetchService.class));
        ReflectionTestUtils.setField(service, "taskController", mock(TaskController.class));
        return service;
    }

    private static ValidationJobService validation(RuntimeExecutionGate gate, ValidationReportMapper reports) {
        ValidationJobService service = ValidationServiceTestSupport.wire(mock(MigrationTaskMapper.class),
                mock(MigrationProjectMapper.class), mock(DataSourceMapper.class), reports, mock(JdbcConnectionFactory.class));
        ReflectionTestUtils.setField(service, "executionGate", gate);
        return service;
    }
}

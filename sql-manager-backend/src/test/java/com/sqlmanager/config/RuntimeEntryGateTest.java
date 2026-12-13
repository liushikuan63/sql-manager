package com.sqlmanager.config;

import com.sqlmanager.controller.TaskController;
import com.sqlmanager.mapper.MigrationProjectMapper;
import com.sqlmanager.mapper.MigrationTaskMapper;
import com.sqlmanager.service.TaskSchedulingService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class RuntimeEntryGateTest {
    @Test
    void closedGateRejectsDirectRunResumeRetryResetBatchAndAutomaticEntryPointsBeforeSql() {
        RuntimeExecutionGate gate = TestExecutionGate.ready();
        gate.failClosed("TEST_LOST_LOCK");
        TaskController controller = new TaskController();
        MigrationTaskMapper tasks = mock(MigrationTaskMapper.class);
        ReflectionTestUtils.setField(controller, "executionGate", gate);
        ReflectionTestUtils.setField(controller, "taskMapper", tasks);
        for (String action : new String[]{"start", "resume", "retry", "reset", "clone", "cancel"}) {
            assertThrows(IllegalStateException.class, () -> controller.action(1L, action));
        }
        assertThrows(IllegalStateException.class, () -> controller.batchAction(Collections.emptyMap(), 1L, "ADMIN"));
        assertThrows(IllegalStateException.class, () -> controller.executeAll(1L, 1L, "ADMIN"));
        assertThrows(IllegalStateException.class, controller::autoResumePendingTasks);
        verifyNoInteractions(tasks);
    }

    @Test
    void queueServiceRequiresAllStartupPhasesNotMerelyAnOwnershipProof() {
        RuntimeExecutionGate gate = new RuntimeExecutionGate(60000, () -> 0L);
        gate.confirmOwnership();
        MigrationTaskMapper tasks = mock(MigrationTaskMapper.class);
        MigrationProjectMapper projects = mock(MigrationProjectMapper.class);
        TaskSchedulingService scheduler = new TaskSchedulingService(tasks, projects, gate,
                mock(com.sqlmanager.mapper.DataSourceMapper.class),
                mock(com.sqlmanager.service.validation.ValidationRepairGuard.class));
        assertThrows(IllegalStateException.class, () -> scheduler.markQueued(1L, 2L, 1));
        assertThrows(IllegalStateException.class, () -> scheduler.markDependencyGroupQueued(2L, Collections.emptyList()));
        verifyNoInteractions(tasks, projects);
    }
}

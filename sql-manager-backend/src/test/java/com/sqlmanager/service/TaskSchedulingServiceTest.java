package com.sqlmanager.service;

import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.sqlmanager.engine.migration.CheckpointManager;
import com.sqlmanager.entity.MigrationProject;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.service.validation.ValidationRepairException;
import com.sqlmanager.service.validation.ValidationRepairGuard;
import com.sqlmanager.mapper.MigrationProjectMapper;
import com.sqlmanager.mapper.MigrationTaskMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;

class TaskSchedulingServiceTest {

    @BeforeAll
    static void initializeMybatisPlusLambdaMetadata() {
        if (TableInfoHelper.getTableInfo(MigrationTask.class) == null) {
            TableInfoHelper.initTableInfo(
                    new MapperBuilderAssistant(new Configuration(), "task-scheduling-service-test"),
                    MigrationTask.class);
        }
    }

    @Test
    void dependencyGroupFailureThrowsFromTheTransactionBoundary() {
        MigrationTaskMapper taskMapper = mock(MigrationTaskMapper.class);
        MigrationProjectMapper projectMapper = mock(MigrationProjectMapper.class);
        when(projectMapper.selectActiveByIdForUpdate(10L)).thenReturn(project());
        when(taskMapper.update(isNull(), any())).thenReturn(1, 0);
        TaskSchedulingService service = service(taskMapper, projectMapper, mock(ValidationRepairGuard.class));

        assertThrows(TaskSchedulingService.QueueGroupRejectedException.class,
                () -> service.markDependencyGroupQueued(10L,
                        Arrays.asList(task(1L), task(2L))));

        verify(projectMapper).selectActiveByIdForUpdate(10L);
        verify(taskMapper, times(2)).update(isNull(), any());
    }

    @Test
    void dependencyGroupMethodRollsBackForEveryException() throws Exception {
        Method method = TaskSchedulingService.class.getMethod(
                "markDependencyGroupQueued", Long.class, java.util.List.class);
        Transactional transactional = method.getAnnotation(Transactional.class);

        assertTrue(transactional != null);
        assertArrayEquals(new Class<?>[]{Exception.class}, transactional.rollbackFor());
    }

    @Test
    void dependencyGroupRestoreSkipsConcurrentUserChangeAndRestoresOtherQueuedRows() {
        MigrationTaskMapper taskMapper = mock(MigrationTaskMapper.class);
        MigrationProjectMapper projectMapper = mock(MigrationProjectMapper.class);
        when(projectMapper.selectActiveByIdForUpdate(10L)).thenReturn(project());
        // The middle row was paused or cancelled after queueing, so its CAS no
        // longer matches status 7. The other rows must not be stranded.
        when(taskMapper.update(isNull(), any())).thenReturn(1, 0, 1);
        TaskSchedulingService service = service(taskMapper, projectMapper, mock(ValidationRepairGuard.class));

        Set<Long> restored = service.restoreDependencyGroupQueued(10L, Arrays.asList(
                restoreState(1L, 1), restoreState(2L, 4), restoreState(3L, 5)));

        assertEquals(new java.util.LinkedHashSet<>(Arrays.asList(1L, 3L)), restored);
        verify(taskMapper, times(3)).update(isNull(), any());
    }

    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void queueCompareAndSetCannotEraseConcurrentTargetRowMismatch() {
        MigrationTaskMapper taskMapper = mock(MigrationTaskMapper.class);
        MigrationProjectMapper projectMapper = mock(MigrationProjectMapper.class);
        when(projectMapper.selectActiveByIdForUpdate(10L)).thenReturn(project());
        when(taskMapper.update(isNull(), any())).thenReturn(0);
        TaskSchedulingService service = service(taskMapper, projectMapper, mock(ValidationRepairGuard.class));

        assertFalse(service.markQueued(9L, 10L, 4));

        ArgumentCaptor<Wrapper<MigrationTask>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(taskMapper).update(isNull(), captor.capture());
        LambdaUpdateWrapper<MigrationTask> update = (LambdaUpdateWrapper<MigrationTask>) captor.getValue();
        String where = update.getSqlSegment().replace("_", "")
                .replaceAll("\\s+", "").toLowerCase(java.util.Locale.ROOT);
        assertTrue(where.contains("failurecodenotin"), where);
        for (String code : Arrays.asList("commitPending", "commitOutcomeUnknown", "targetRowMismatch",
                "checkpointReconciliationRequired", "task.commitPending", "task.commitOutcomeUnknown",
                "task.targetRowMismatch", "task.checkpointReconciliationRequired")) {
            assertTrue(update.getParamNameValuePairs().containsValue(code), code);
        }
        assertTrue(where.contains("idnotin(selecttaskidfromtmigrationshardckptwherestatus=3)"), where);
    }

    @Test
    void unresolvedRepairPreventsSingleTaskAndDependencyGroupFromQueueing() {
        MigrationTaskMapper tasks = mock(MigrationTaskMapper.class);
        MigrationProjectMapper projects = mock(MigrationProjectMapper.class);
        ValidationRepairGuard repairs = mock(ValidationRepairGuard.class);
        when(projects.selectActiveByIdForUpdate(10L)).thenReturn(project());
        doThrow(new ValidationRepairException(409, "protected")).when(repairs).assertProjectSafe(10L);
        TaskSchedulingService service = service(tasks, projects, repairs);

        assertThrows(ValidationRepairException.class, () -> service.markQueued(1L, 10L, 1));
        assertThrows(ValidationRepairException.class,
                () -> service.markDependencyGroupQueued(10L, Arrays.asList(task(1L), task(2L))));

        verify(tasks, never()).update(isNull(), any());
    }

    @Test
    void targetLeaseStaysHeldUntilTheQueueTransactionCompletes() throws Exception {
        MigrationTaskMapper tasks = mock(MigrationTaskMapper.class);
        MigrationProjectMapper projects = mock(MigrationProjectMapper.class);
        when(projects.selectActiveByIdForUpdate(10L)).thenReturn(project());
        when(tasks.update(isNull(), any())).thenReturn(1);
        TaskSchedulingService service = service(tasks, projects, mock(ValidationRepairGuard.class));
        java.util.concurrent.ExecutorService otherThread = java.util.concurrent.Executors.newSingleThreadExecutor();
        TransactionSynchronizationManager.initSynchronization();
        try {
            assertTrue(service.markQueued(1L, 10L, 1));
            assertFalse(otherThread.submit(this::canAcquireDestination).get());
            for (TransactionSynchronization callback : TransactionSynchronizationManager.getSynchronizations()) {
                callback.afterCompletion(TransactionSynchronization.STATUS_COMMITTED);
            }
            assertTrue(otherThread.submit(this::canAcquireDestination).get());
        } finally {
            for (TransactionSynchronization callback : TransactionSynchronizationManager.getSynchronizations()) {
                callback.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
            }
            TransactionSynchronizationManager.clearSynchronization();
            otherThread.shutdownNow();
        }
    }

    private boolean canAcquireDestination() {
        try (DestinationIdentityGuard.Lease lease = DestinationIdentityGuard.tryAcquire(destination())) {
            return lease != null;
        }
    }

    private TaskSchedulingService service(MigrationTaskMapper tasks, MigrationProjectMapper projects,
                                          ValidationRepairGuard repairs) {
        when(projects.selectById(10L)).thenReturn(project());
        DataSourceMapper sources = mock(DataSourceMapper.class);
        when(sources.selectById(20L)).thenReturn(destination());
        return new TaskSchedulingService(tasks, projects, com.sqlmanager.config.TestExecutionGate.ready(), sources, repairs);
    }

    private MigrationProject project() {
        MigrationProject project = new MigrationProject();
        project.setId(10L);
        project.setDestSourceId(20L);
        return project;
    }

    private DataSource destination() {
        DataSource destination = new DataSource();
        destination.setId(20L);
        destination.setDbType("POSTGRESQL");
        destination.setHost("scheduling-test.internal");
        destination.setPort(5432);
        destination.setDbName("scheduling-test");
        return destination;
    }

    private MigrationTask task(long id) {
        MigrationTask task = new MigrationTask();
        task.setId(id);
        task.setProjectId(10L);
        task.setStatus(1);
        return task;
    }

    private TaskSchedulingService.QueueRestoreState restoreState(long id, int status) {
        return new TaskSchedulingService.QueueRestoreState(
                id, 10L, status, "previous-error", "previous-code", "previous-args");
    }
}

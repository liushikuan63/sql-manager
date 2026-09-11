package com.sqlmanager.service;

import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.sqlmanager.engine.migration.CheckpointManager;
import com.sqlmanager.entity.MigrationProject;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.mapper.MigrationProjectMapper;
import com.sqlmanager.mapper.MigrationTaskMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.annotation.Transactional;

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
        when(projectMapper.selectActiveByIdForUpdate(10L)).thenReturn(new MigrationProject());
        when(taskMapper.update(isNull(), any())).thenReturn(1, 0);
        TaskSchedulingService service = new TaskSchedulingService(taskMapper, projectMapper);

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
        when(projectMapper.selectActiveByIdForUpdate(10L)).thenReturn(new MigrationProject());
        // The middle row was paused or cancelled after queueing, so its CAS no
        // longer matches status 7. The other rows must not be stranded.
        when(taskMapper.update(isNull(), any())).thenReturn(1, 0, 1);
        TaskSchedulingService service = new TaskSchedulingService(taskMapper, projectMapper);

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
        when(projectMapper.selectActiveByIdForUpdate(10L)).thenReturn(new MigrationProject());
        when(taskMapper.update(isNull(), any())).thenReturn(0);
        TaskSchedulingService service = new TaskSchedulingService(taskMapper, projectMapper);

        assertFalse(service.markQueued(9L, 10L, 4));

        ArgumentCaptor<Wrapper<MigrationTask>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(taskMapper).update(isNull(), captor.capture());
        LambdaUpdateWrapper<MigrationTask> update = (LambdaUpdateWrapper<MigrationTask>) captor.getValue();
        String where = update.getSqlSegment().replace("_", "")
                .replaceAll("\\s+", "").toLowerCase(java.util.Locale.ROOT);
        assertTrue(where.contains("failurecodenotin"), where);
        assertTrue(update.getParamNameValuePairs().containsValue(
                CheckpointManager.TARGET_ROW_MISMATCH_CODE));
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

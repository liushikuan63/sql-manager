package com.sqlmanager.controller;

import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.mapper.MigrationTaskMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 在线孤儿排队巡检：只有连续两个周期都无人认领的 QUEUED(7) 任务才会被判为孤儿，
 * 这样既能兜住“协调器消失但任务仍排队”，又不会误伤刚入队、尚未建立认领的窗口。
 */
class TaskControllerOrphanQueuedScanTest {

    @BeforeAll
    static void initializeMyBatisMetadata() {
        if (TableInfoHelper.getTableInfo(MigrationTask.class) == null) {
            TableInfoHelper.initTableInfo(
                    new MapperBuilderAssistant(new Configuration(), "orphan-queued-scan-test"),
                    MigrationTask.class);
        }
    }

    @Test
    void recoversQueuedTaskThatStaysUnownedForTwoConsecutiveScans() {
        MigrationTask queued = task(31L, 7);
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        when(mapper.selectList(any())).thenReturn(Collections.singletonList(queued));
        when(mapper.update(isNull(), any())).thenReturn(1);
        TaskController controller = controllerWith(mapper);

        controller.sweepOrphanQueuedTasks();
        verify(mapper, never()).update(isNull(), any());

        controller.sweepOrphanQueuedTasks();
        verify(mapper).update(isNull(), any());
        assertEquals(4, queued.getStatus());
        assertEquals("executionFailed", queued.getFailureCode());
    }

    @Test
    @SuppressWarnings("unchecked")
    void keepsQueuedTaskThatStillHasAnOwner() {
        MigrationTask queued = task(41L, 7);
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        when(mapper.selectList(any())).thenReturn(Collections.singletonList(queued));
        TaskController controller = controllerWith(mapper);
        Map<Long, String> owners = (Map<Long, String>) ReflectionTestUtils.getField(
                controller, "dependencyRecoveryTaskOwners");
        owners.put(41L, "plan:test");

        controller.sweepOrphanQueuedTasks();
        controller.sweepOrphanQueuedTasks();

        verify(mapper, never()).update(isNull(), any());
        assertEquals(7, queued.getStatus());
    }

    @Test
    void resetsCandidatesWhenNoQueuedTaskRemains() {
        MigrationTask queued = task(51L, 7);
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        when(mapper.selectList(any())).thenReturn(Collections.singletonList(queued));
        TaskController controller = controllerWith(mapper);

        controller.sweepOrphanQueuedTasks();
        when(mapper.selectList(any())).thenReturn(Collections.<MigrationTask>emptyList());
        controller.sweepOrphanQueuedTasks();
        when(mapper.selectList(any())).thenReturn(Collections.singletonList(queued));
        controller.sweepOrphanQueuedTasks();

        verify(mapper, never()).update(isNull(), any());
    }

    @Test
    void ignoresNonQueuedRowsReturnedByTheQuery() {
        MigrationTask running = task(61L, 2);
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        List<MigrationTask> rows = Collections.singletonList(running);
        when(mapper.selectList(any())).thenReturn(rows);
        TaskController controller = controllerWith(mapper);

        controller.sweepOrphanQueuedTasks();
        controller.sweepOrphanQueuedTasks();
        controller.sweepOrphanQueuedTasks();

        verify(mapper, times(3)).selectList(any());
        verify(mapper, never()).update(isNull(), any());
    }

    private TaskController controllerWith(MigrationTaskMapper mapper) {
        TaskController controller = com.sqlmanager.config.TestExecutionGate.wire(new TaskController());
        ReflectionTestUtils.setField(controller, "taskMapper", mapper);
        return controller;
    }

    private MigrationTask task(Long id, int status) {
        MigrationTask task = new MigrationTask();
        task.setId(id);
        task.setProjectId(10L);
        task.setSrcSchema("public");
        task.setSrcTable("orders");
        task.setDestSchema("public");
        task.setDestTable("orders");
        task.setStatus(status);
        task.setExecutionGeneration(0L);
        return task;
    }
}

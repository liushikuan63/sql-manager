package com.sqlmanager.controller;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sqlmanager.engine.migration.MigrationContext;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.mapper.MigrationTaskMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 执行代次是 pause→resume 竞态的唯一持久判据：状态会被新一代重新置回 RUNNING(2)，
 * 只有 execution_generation 能区分“同一次认领”与“新一代执行”。
 */
class TaskControllerExecutionGenerationTest {

    @BeforeAll
    static void initializeMyBatisMetadata() {
        if (TableInfoHelper.getTableInfo(MigrationTask.class) == null) {
            TableInfoHelper.initTableInfo(
                    new MapperBuilderAssistant(new Configuration(), "execution-generation-test"),
                    MigrationTask.class);
        }
    }

    @Test
    void stopsWorkerWhenDurableGenerationMovedPastItsClaim() {
        TaskController controller = controllerFor(task(7L, 2, 5L));
        MigrationContext context = MigrationContext.builder()
                .taskId(7L)
                .projectId(10L)
                .executionGeneration(4L)
                .build();

        RuntimeException failure = assertThrows(RuntimeException.class, () ->
                ReflectionTestUtils.invokeMethod(controller, "assertTaskStillRunnable",
                        7L, context));

        assertTrue(failure.getMessage().contains("新一代执行认领"), failure.getMessage());
    }

    @Test
    void keepsWorkerRunningWhileItsOwnGenerationStillOwnsTheTask() {
        TaskController controller = controllerFor(task(7L, 2, 5L));
        MigrationContext context = MigrationContext.builder()
                .taskId(7L)
                .projectId(10L)
                .executionGeneration(5L)
                .build();

        assertDoesNotThrow(() -> ReflectionTestUtils.invokeMethod(
                controller, "assertTaskStillRunnable", 7L, context));
    }

    @Test
    void stopsWorkerWhenTaskLeftRunningRegardlessOfGeneration() {
        TaskController controller = controllerFor(task(7L, 5, 5L));
        MigrationContext context = MigrationContext.builder()
                .taskId(7L)
                .projectId(10L)
                .executionGeneration(5L)
                .build();

        RuntimeException failure = assertThrows(RuntimeException.class, () ->
                ReflectionTestUtils.invokeMethod(controller, "assertTaskStillRunnable",
                        7L, context));

        assertTrue(failure.getMessage().contains("任务状态已变化"), failure.getMessage());
    }

    @Test
    @SuppressWarnings("unchecked")
    void queueClaimCasAdvancesExecutionGeneration() {
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        when(mapper.update(isNull(), any())).thenReturn(1);
        when(mapper.selectById(7L)).thenReturn(task(7L, 2, 6L));
        TaskController controller = com.sqlmanager.config.TestExecutionGate.wire(new TaskController());
        ReflectionTestUtils.setField(controller, "taskMapper", mapper);

        MigrationTask claimed = controller.claimAndLoadQueuedTask(task(7L, 7, 5L));

        assertNotNull(claimed);
        assertEquals(2, claimed.getStatus());
        ArgumentCaptor<LambdaUpdateWrapper<MigrationTask>> captor =
                ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(mapper).update(isNull(), captor.capture());
        String sqlSet = captor.getValue().getSqlSet();
        assertTrue(sqlSet.contains("execution_generation = execution_generation + 1"), sqlSet);
    }

    private TaskController controllerFor(MigrationTask durable) {
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        when(mapper.selectById(durable.getId())).thenReturn(durable);
        TaskController controller = com.sqlmanager.config.TestExecutionGate.wire(new TaskController());
        ReflectionTestUtils.setField(controller, "taskMapper", mapper);
        return controller;
    }

    private MigrationTask task(Long id, int status, Long generation) {
        MigrationTask task = new MigrationTask();
        task.setId(id);
        task.setProjectId(10L);
        task.setSrcSchema("public");
        task.setSrcTable("orders");
        task.setStatus(status);
        task.setExecutionGeneration(generation);
        return task;
    }
}

package com.sqlmanager.controller;

import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.entity.MigrationProject;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.engine.migration.MigrationContext;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.mapper.MigrationProjectMapper;
import com.sqlmanager.mapper.MigrationTaskMapper;
import com.sqlmanager.service.ProjectDependencyPlanner;
import com.sqlmanager.service.TaskSchedulingService;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TaskControllerDependencySchedulingTest {

    @BeforeAll
    static void initializeMyBatisMetadata() {
        if (TableInfoHelper.getTableInfo(MigrationTask.class) == null) {
            TableInfoHelper.initTableInfo(
                    new MapperBuilderAssistant(new Configuration(), "dependency-scheduling-test"),
                    MigrationTask.class);
        }
    }

    @Test
    void startsChildOnlyAfterParentCompletes() throws Exception {
        MigrationTask parent = task(1L, "orders");
        MigrationTask child = task(2L, "order_items");
        ProjectDependencyPlanner.DependencyPlan plan = plan(parent, child);
        Map<Long, MigrationTask> state = state(parent, child);
        MigrationTaskMapper mapper = mapper(state);
        TaskController controller = spy(com.sqlmanager.config.TestExecutionGate.wire(new TaskController()));
        ReflectionTestUtils.setField(controller, "taskMapper", mapper);
        List<Long> executionOrder = new ArrayList<>();
        doAnswer(invocation -> {
            MigrationTask task = invocation.getArgument(0);
            executionOrder.add(task.getId());
            task.setStatus(3);
            return null;
        }).when(controller).executeMigration(any(MigrationTask.class));

        controller.executeDependencyPlan(plan);

        assertEquals(Arrays.asList(1L, 2L), executionOrder);
    }

    @Test
    void marksChildBlockedInsteadOfExecutingAfterParentFailure() throws Exception {
        MigrationTask parent = task(1L, "orders");
        MigrationTask child = task(2L, "order_items");
        ProjectDependencyPlanner.DependencyPlan plan = plan(parent, child);
        Map<Long, MigrationTask> state = state(parent, child);
        MigrationTaskMapper mapper = mapper(state);
        when(mapper.update(any(), any())).thenReturn(1);
        TaskController controller = spy(com.sqlmanager.config.TestExecutionGate.wire(new TaskController()));
        ReflectionTestUtils.setField(controller, "taskMapper", mapper);
        List<Long> executed = new ArrayList<>();
        doAnswer(invocation -> {
            MigrationTask task = invocation.getArgument(0);
            executed.add(task.getId());
            task.setStatus(4);
            return null;
        }).when(controller).executeMigration(any(MigrationTask.class));

        controller.executeDependencyPlan(plan);

        assertEquals(Collections.singletonList(1L), executed);
        assertEquals(4, child.getStatus());
        assertEquals("dependencyBlocked", child.getFailureCode());
        assertEquals("1", child.getFailureArgs());
    }

    @Test
    void retriesDependencyCoordinatorAfterTransientManagementReadFailure() throws Exception {
        MigrationTask parent = task(11L, "orders");
        MigrationTask child = task(12L, "order_items");
        ProjectDependencyPlanner.DependencyPlan plan = plan(parent, child);
        Map<Long, MigrationTask> state = state(parent, child);
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        AtomicInteger parentReads = new AtomicInteger();
        when(mapper.selectById(any())).thenAnswer(invocation -> {
            Long id = invocation.getArgument(0);
            if (id.equals(parent.getId()) && parentReads.getAndIncrement() == 0) {
                throw new IllegalStateException("temporary management outage");
            }
            return state.get(id);
        });
        TaskController controller = spy(com.sqlmanager.config.TestExecutionGate.wire(new TaskController()));
        ReflectionTestUtils.setField(controller, "taskMapper", mapper);
        List<Long> executionOrder = new ArrayList<>();
        doAnswer(invocation -> {
            MigrationTask current = invocation.getArgument(0);
            executionOrder.add(current.getId());
            current.setStatus(3);
            return null;
        }).when(controller).executeMigration(any(MigrationTask.class));

        controller.executeDependencyPlan(plan);

        assertEquals(Arrays.asList(11L, 12L), executionOrder);
        // 2 次为协调器重试（瞬时失败 + 成功），1 次为子任务前置完成检查，
        // 1 次为组执行结束后的延迟外键补建前置校验。
        verify(mapper, times(4)).selectById(11L);
    }

    @Test
    void failsStillQueuedMembersWhenDependencyCoordinatorRetriesAreExhausted() throws Exception {
        MigrationTask parent = task(21L, "orders");
        MigrationTask child = task(22L, "order_items");
        ProjectDependencyPlanner.DependencyPlan plan = plan(parent, child);
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        when(mapper.selectById(21L)).thenThrow(new IllegalStateException("management database offline"));
        when(mapper.update(isNull(), any())).thenReturn(1);
        TaskController controller = com.sqlmanager.config.TestExecutionGate.wire(new TaskController());
        ReflectionTestUtils.setField(controller, "taskMapper", mapper);

        controller.executeDependencyPlan(plan);

        assertEquals(4, parent.getStatus());
        assertEquals(4, child.getStatus());
        assertEquals("executionFailed", parent.getFailureCode());
        assertEquals("executionFailed", child.getFailureCode());
        assertTrue(parent.getLastError().contains("management database offline"));
        verify(mapper, times(3)).selectById(21L);
        verify(mapper, times(2)).update(isNull(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void retriesFailedDependencyCleanupOnlineUntilQueuedTasksConverge() throws Exception {
        MigrationTask parent = task(25L, "orders");
        MigrationTask child = task(26L, "order_items");
        ProjectDependencyPlanner.DependencyPlan plan = plan(parent, child);
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        ScheduledFuture future = mock(ScheduledFuture.class);
        AtomicInteger cleanupWrites = new AtomicInteger();
        when(mapper.selectById(25L)).thenThrow(new IllegalStateException("management database offline"));
        when(mapper.update(isNull(), any())).thenAnswer(invocation -> {
            if (cleanupWrites.incrementAndGet() == 1) {
                throw new IllegalStateException("cleanup write unavailable");
            }
            return 1;
        });
        when(scheduler.isShutdown()).thenReturn(false);
        when(scheduler.schedule(any(Runnable.class), anyLong(), eq(TimeUnit.MILLISECONDS)))
                .thenReturn(future);
        TaskController controller = com.sqlmanager.config.TestExecutionGate.wire(new TaskController());
        ReflectionTestUtils.setField(controller, "taskMapper", mapper);
        ReflectionTestUtils.setField(controller, "dependencyRecoveryExecutor", scheduler);

        controller.executeDependencyPlan(plan);

        assertEquals(7, parent.getStatus());
        assertEquals(4, child.getStatus());
        Map<Long, String> owners = (ConcurrentHashMap<Long, String>)
                ReflectionTestUtils.getField(controller, "dependencyRecoveryTaskOwners");
        assertEquals(Collections.singletonMap(25L, "10:[25, 26]"), owners);
        ArgumentCaptor<Runnable> retry = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).schedule(retry.capture(), eq(5_000L), eq(TimeUnit.MILLISECONDS));

        retry.getValue().run();

        assertEquals(4, parent.getStatus());
        assertEquals("executionFailed", parent.getFailureCode());
        assertTrue(owners.isEmpty());
        Map<String, Object> pending = (ConcurrentHashMap<String, Object>)
                ReflectionTestUtils.getField(controller, "pendingDependencyRecoveries");
        assertTrue(pending.isEmpty());
        verify(scheduler, times(1)).schedule(any(Runnable.class), anyLong(), eq(TimeUnit.MILLISECONDS));
    }

    @Test
    void shutdownStopsDependencyRecoveryExecutor() {
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        TaskController controller = com.sqlmanager.config.TestExecutionGate.wire(new TaskController());
        ReflectionTestUtils.setField(controller, "dependencyRecoveryExecutor", scheduler);

        controller.shutdownExecutor();

        verify(scheduler).shutdownNow();
    }

    @Test
    @SuppressWarnings("unchecked")
    void liveWorkerBlocksSingleTaskRequeueForEveryRestartableStatus() {
        for (int status : Arrays.asList(1, 4, 5)) {
            MigrationTask task = task(30L + status, "orders_" + status);
            task.setStatus(status);
            TaskSchedulingService schedulingService = mock(TaskSchedulingService.class);
            TaskController controller = com.sqlmanager.config.TestExecutionGate.wire(new TaskController());
            ReflectionTestUtils.setField(controller, "taskSchedulingService", schedulingService);
            Map<Long, Object> claims = (ConcurrentHashMap<Long, Object>)
                    ReflectionTestUtils.getField(controller, "workerClaims");
            claims.put(task.getId(), new Object());

            assertFalse(ReflectionTestUtils.<Boolean>invokeMethod(
                            controller, "enqueueMigration", task, status),
                    "status=" + status + " 不得在旧 worker 释放前重新排队");
            assertEquals(status, task.getStatus());
            verify(schedulingService, never()).markQueued(any(), any(), any(Integer.class));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void liveWorkerBlocksWholeDependencyPlanForEveryRestartableStatus() throws Exception {
        for (int status : Arrays.asList(1, 4, 5)) {
            MigrationTask parent = task(40L + status, "orders");
            MigrationTask child = task(50L + status, "order_items");
            parent.setStatus(status);
            child.setStatus(1);
            ProjectDependencyPlanner.DependencyPlan plan = plan(parent, child);
            MigrationTaskMapper mapper = mapper(state(parent, child));
            TaskSchedulingService schedulingService = mock(TaskSchedulingService.class);
            TaskController controller = com.sqlmanager.config.TestExecutionGate.wire(new TaskController());
            ReflectionTestUtils.setField(controller, "taskMapper", mapper);
            ReflectionTestUtils.setField(controller, "taskSchedulingService", schedulingService);
            Map<Long, Object> claims = (ConcurrentHashMap<Long, Object>)
                    ReflectionTestUtils.getField(controller, "workerClaims");
            claims.put(parent.getId(), new Object());

            assertEquals(0, ReflectionTestUtils.<Integer>invokeMethod(
                            controller, "enqueueDependencyPlan", plan),
                    "status=" + status + " 的关联组不得在旧 worker 释放前重新排队");
            assertEquals(status, parent.getStatus());
            assertEquals(1, child.getStatus());
            verify(schedulingService, never()).markDependencyGroupQueued(any(), any());
        }
    }

    @Test
    void currentWorkerContinuesWhenQueueClaimCommitAcknowledgementIsLost() {
        MigrationTask task = task(61L, "orders");
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        when(mapper.update(isNull(), any())).thenAnswer(invocation -> {
            task.setStatus(2);
            throw new IllegalStateException("commit acknowledgement lost");
        });
        when(mapper.selectById(task.getId())).thenReturn(task);
        TaskController controller = com.sqlmanager.config.TestExecutionGate.wire(new TaskController());
        ReflectionTestUtils.setField(controller, "taskMapper", mapper);

        MigrationTask claimed = controller.claimAndLoadQueuedTask(task);

        assertSame(task, claimed);
        assertEquals(2, claimed.getStatus());
        verify(mapper).update(isNull(), any());
        verify(mapper).selectById(task.getId());
    }

    @Test
    void currentWorkerRetriesReloadAfterSuccessfulQueueClaim() {
        MigrationTask task = task(63L, "orders");
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        when(mapper.update(isNull(), any())).thenAnswer(invocation -> {
            task.setStatus(2);
            return 1;
        });
        when(mapper.selectById(task.getId()))
                .thenThrow(new IllegalStateException("temporary read outage"))
                .thenReturn(task);
        TaskController controller = com.sqlmanager.config.TestExecutionGate.wire(new TaskController());
        ReflectionTestUtils.setField(controller, "taskMapper", mapper);

        MigrationTask claimed = controller.claimAndLoadQueuedTask(task);

        assertSame(task, claimed);
        assertEquals(2, claimed.getStatus());
        verify(mapper).update(isNull(), any());
        verify(mapper, times(2)).selectById(task.getId());
    }

    @Test
    void currentWorkerContinuesWhenPriorAmbiguousClaimCommitsDuringRetry() {
        MigrationTask task = task(65L, "orders");
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        AtomicInteger updates = new AtomicInteger();
        when(mapper.update(isNull(), any())).thenAnswer(invocation -> {
            if (updates.incrementAndGet() == 1) {
                throw new IllegalStateException("first commit acknowledgement lost");
            }
            task.setStatus(2);
            return 0;
        });
        when(mapper.selectById(task.getId())).thenReturn(task);
        TaskController controller = com.sqlmanager.config.TestExecutionGate.wire(new TaskController());
        ReflectionTestUtils.setField(controller, "taskMapper", mapper);

        MigrationTask claimed = controller.claimAndLoadQueuedTask(task);

        assertSame(task, claimed);
        assertEquals(2, claimed.getStatus());
        verify(mapper, times(2)).update(isNull(), any());
        verify(mapper, times(2)).selectById(task.getId());
    }

    @Test
    @SuppressWarnings("unchecked")
    void duplicateInitializationKeepsExistingRunningContextAndReleasesOnlyItsClaim() {
        MigrationTask task = task(64L, "orders");
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        when(mapper.update(isNull(), any())).thenAnswer(invocation -> {
            task.setStatus(2);
            return 1;
        });
        when(mapper.selectById(task.getId())).thenReturn(task);
        TaskController controller = com.sqlmanager.config.TestExecutionGate.wire(new TaskController());
        ReflectionTestUtils.setField(controller, "taskMapper", mapper);
        Map<Long, MigrationContext> contexts = (ConcurrentHashMap<Long, MigrationContext>)
                ReflectionTestUtils.getField(controller, "runningContexts");
        MigrationContext existing = MigrationContext.builder()
                .taskId(task.getId())
                .projectId(task.getProjectId())
                .build();
        contexts.put(task.getId(), existing);

        controller.executeMigration(task);

        assertSame(existing, contexts.get(task.getId()));
        assertEquals(2, task.getStatus());
        Map<Long, Object> claims = (ConcurrentHashMap<Long, Object>)
                ReflectionTestUtils.getField(controller, "workerClaims");
        assertTrue(claims.isEmpty());
    }

    @Test
    @SuppressWarnings("unchecked")
    void recoversSingleTaskOnlineWhenQueueCommitAcknowledgementIsLost() {
        MigrationTask task = task(62L, "orders");
        task.setStatus(1);
        MigrationTaskMapper mapper = mapper(state(task));
        when(mapper.update(isNull(), any())).thenReturn(1);
        TaskSchedulingService schedulingService = mock(TaskSchedulingService.class);
        when(schedulingService.markQueued(task.getId(), task.getProjectId(), 1)).thenAnswer(invocation -> {
            task.setStatus(7);
            throw new IllegalStateException("commit acknowledgement lost");
        });
        TaskController controller = com.sqlmanager.config.TestExecutionGate.wire(new TaskController());
        ReflectionTestUtils.setField(controller, "taskMapper", mapper);
        ReflectionTestUtils.setField(controller, "taskSchedulingService", schedulingService);

        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> ReflectionTestUtils.invokeMethod(controller, "enqueueMigration", task, 1));

        assertTrue(failure.getMessage().contains("commit acknowledgement lost"));
        assertEquals(4, task.getStatus());
        assertEquals("executionFailed", task.getFailureCode());
        Map<Long, String> owners = (ConcurrentHashMap<Long, String>)
                ReflectionTestUtils.getField(controller, "dependencyRecoveryTaskOwners");
        assertTrue(owners.isEmpty());
        Map<String, Object> pending = (ConcurrentHashMap<String, Object>)
                ReflectionTestUtils.getField(controller, "pendingDependencyRecoveries");
        assertTrue(pending.isEmpty());
        verify(mapper).update(isNull(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void rejectedExecutorReconcilesLostRestoreCommitAcknowledgement() {
        MigrationTask task = task(68L, "orders");
        task.setStatus(1);
        MigrationTaskMapper mapper = mapper(state(task));
        when(mapper.update(isNull(), any())).thenReturn(0);
        TaskSchedulingService schedulingService = mock(TaskSchedulingService.class);
        when(schedulingService.markQueued(task.getId(), task.getProjectId(), 1)).thenReturn(true);
        when(schedulingService.restoreRejectedQueue(
                task.getId(), 1, null, null, null)).thenAnswer(invocation -> {
            task.setStatus(1);
            throw new IllegalStateException("restore commit acknowledgement lost");
        });
        ThreadPoolExecutor executor = mock(ThreadPoolExecutor.class);
        when(executor.isShutdown()).thenReturn(true);
        TaskController controller = com.sqlmanager.config.TestExecutionGate.wire(new TaskController());
        ReflectionTestUtils.setField(controller, "taskMapper", mapper);
        ReflectionTestUtils.setField(controller, "taskSchedulingService", schedulingService);
        ReflectionTestUtils.setField(controller, "executorService", executor);

        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> ReflectionTestUtils.invokeMethod(controller, "enqueueMigration", task, 1));

        assertTrue(failure.getMessage().contains("restore commit acknowledgement lost"));
        assertEquals(1, task.getStatus());
        Map<Long, String> owners = (ConcurrentHashMap<Long, String>)
                ReflectionTestUtils.getField(controller, "dependencyRecoveryTaskOwners");
        assertTrue(owners.isEmpty());
        Map<String, Object> pending = (ConcurrentHashMap<String, Object>)
                ReflectionTestUtils.getField(controller, "pendingDependencyRecoveries");
        assertTrue(pending.isEmpty());
        verify(mapper).update(isNull(), any());
        verify(mapper).selectById(task.getId());
    }

    @Test
    void workerFailurePersistenceConvergesAfterCommitAcknowledgementIsLost() {
        MigrationTask task = task(66L, "orders");
        task.setStatus(2);
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        when(mapper.selectById(task.getId())).thenReturn(task);
        when(mapper.update(isNull(), any())).thenAnswer(invocation -> {
            task.setStatus(4);
            task.setFailureCode("executionFailed");
            task.setLastError("source read failed");
            task.setMigratedRows(12L);
            task.setTotalRows(20L);
            throw new IllegalStateException("failure commit acknowledgement lost");
        });
        TaskController controller = com.sqlmanager.config.TestExecutionGate.wire(new TaskController());
        ReflectionTestUtils.setField(controller, "taskMapper", mapper);

        ReflectionTestUtils.invokeMethod(controller, "persistWorkerFailureWithRecovery",
                task.getId(), "executionFailed", "source read failed",
                false, false, null, 12L, 20L);

        assertEquals(4, task.getStatus());
        assertEquals("executionFailed", task.getFailureCode());
        assertEquals("source read failed", task.getLastError());
        assertEquals(12L, task.getMigratedRows());
        assertEquals(20L, task.getTotalRows());
        verify(mapper).update(isNull(), any());
        verify(mapper, times(2)).selectById(task.getId());
    }

    @Test
    void cancellationFinalizationConvergesAfterCommitAcknowledgementIsLost() {
        MigrationTask task = task(67L, "orders");
        task.setStatus(8);
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        when(mapper.selectById(task.getId())).thenReturn(task);
        when(mapper.update(isNull(), any())).thenAnswer(invocation -> {
            task.setStatus(6);
            throw new IllegalStateException("cancellation commit acknowledgement lost");
        });
        TaskController controller = com.sqlmanager.config.TestExecutionGate.wire(new TaskController());
        ReflectionTestUtils.setField(controller, "taskMapper", mapper);

        ReflectionTestUtils.invokeMethod(controller, "finishCancellationAfterCleanup", task.getId());

        assertEquals(6, task.getStatus());
        verify(mapper).update(isNull(), any());
        verify(mapper).selectById(task.getId());
    }

    @Test
    void targetWriteConflictDetectionNormalizesCaseAndDefaultSchemaConservatively() {
        MigrationTask exactLeft = targetTask(801L, 10L, "sales", "orders");
        MigrationTask exactRight = targetTask(802L, 11L, "sales", "orders");
        MigrationTask caseVariant = targetTask(803L, 12L, " SALES ", " Orders ");
        MigrationTask defaultSchema = targetTask(804L, 13L, " ", "orders");

        assertFalse(TaskController.findTargetWriteConflicts(
                Arrays.asList(exactLeft, exactRight)).isEmpty());
        assertFalse(TaskController.findTargetWriteConflicts(
                Arrays.asList(exactLeft, caseVariant)).isEmpty());
        assertFalse(TaskController.findTargetWriteConflicts(
                Arrays.asList(exactLeft, defaultSchema)).isEmpty());
        assertTrue(TaskController.findTargetWriteConflicts(Arrays.asList(
                targetTask(805L, 10L, "sales", "orders"),
                targetTask(806L, 11L, "archive", "orders"))).isEmpty());
    }

    @Test
    @SuppressWarnings("unchecked")
    void cancellationAfterInnerCleanupStillFinalizesAfterWorkerClaimRemoval() throws Exception {
        MigrationTask task = task(807L, "orders");
        task.setStatus(7);
        MigrationTask stoppedView = task(807L, "orders");
        stoppedView.setStatus(5);
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        AtomicInteger reads = new AtomicInteger();
        when(mapper.selectById(task.getId())).thenAnswer(invocation ->
                reads.incrementAndGet() == 1 ? task : stoppedView);
        AtomicInteger writes = new AtomicInteger();
        when(mapper.update(isNull(), any())).thenAnswer(invocation -> {
            int write = writes.incrementAndGet();
            if (write == 1) {
                task.setStatus(2);
                return 1;
            }
            if (write == 2) {
                return 0;
            }
            if (write == 3) {
                task.setStatus(8);
                return 1;
            }
            if (write == 4 && task.getStatus() == 8) {
                task.setStatus(6);
                return 1;
            }
            return 0;
        });
        CountDownLatch claimRemovalEntered = new CountDownLatch(1);
        CountDownLatch allowClaimRemoval = new CountDownLatch(1);
        BlockingWorkerClaims claims = new BlockingWorkerClaims(
                claimRemovalEntered, allowClaimRemoval);
        TaskController controller = com.sqlmanager.config.TestExecutionGate.wire(new TaskController());
        ReflectionTestUtils.setField(controller, "taskMapper", mapper);
        ReflectionTestUtils.setField(controller, "workerClaims", claims);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                controller.executeMigration(task);
            } catch (Throwable throwable) {
                failure.set(throwable);
            }
        }, "cancel-after-inner-cleanup");
        worker.setDaemon(true);
        worker.start();

        try {
            assertTrue(claimRemovalEntered.await(2, TimeUnit.SECONDS));
            assertTrue(ReflectionTestUtils.<Boolean>invokeMethod(controller, "cancelTask", task));
            assertEquals(8, task.getStatus());
        } finally {
            allowClaimRemoval.countDown();
            worker.join(2000);
        }

        assertFalse(worker.isAlive());
        assertNull(failure.get());
        assertEquals(6, task.getStatus());
        assertTrue(claims.isEmpty());
        assertEquals(4, writes.get());
    }

    @Test
    @SuppressWarnings("unchecked")
    void recoversDependencyGroupOnlineWhenAtomicQueueCommitAcknowledgementIsLost() throws Exception {
        MigrationTask parent = task(71L, "orders");
        MigrationTask child = task(72L, "order_items");
        parent.setStatus(1);
        child.setStatus(1);
        ProjectDependencyPlanner.DependencyPlan plan = plan(parent, child);
        MigrationTaskMapper mapper = mapper(state(parent, child));
        when(mapper.update(isNull(), any())).thenReturn(1);
        TaskSchedulingService schedulingService = mock(TaskSchedulingService.class);
        doAnswer(invocation -> {
            parent.setStatus(7);
            child.setStatus(7);
            throw new IllegalStateException("commit acknowledgement lost");
        }).when(schedulingService).markDependencyGroupQueued(eq(10L), any());
        TaskController controller = com.sqlmanager.config.TestExecutionGate.wire(new TaskController());
        ReflectionTestUtils.setField(controller, "taskMapper", mapper);
        ReflectionTestUtils.setField(controller, "taskSchedulingService", schedulingService);

        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> ReflectionTestUtils.invokeMethod(controller, "enqueueDependencyPlan", plan));

        assertTrue(failure.getMessage().contains("commit acknowledgement lost"));
        assertEquals(4, parent.getStatus());
        assertEquals(4, child.getStatus());
        assertEquals("executionFailed", parent.getFailureCode());
        assertEquals("executionFailed", child.getFailureCode());
        Map<Long, String> owners = (ConcurrentHashMap<Long, String>)
                ReflectionTestUtils.getField(controller, "dependencyRecoveryTaskOwners");
        assertTrue(owners.isEmpty());
        Map<String, Object> pending = (ConcurrentHashMap<String, Object>)
                ReflectionTestUtils.getField(controller, "pendingDependencyRecoveries");
        assertTrue(pending.isEmpty());
        verify(mapper, times(2)).update(isNull(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void pauseResumeCannotAdmitSecondWorkerDuringQueueClaimInitialization() throws Exception {
        MigrationTask task = task(31L, "orders");
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        TaskSchedulingService schedulingService = mock(TaskSchedulingService.class);
        CountDownLatch queueClaimed = new CountDownLatch(1);
        CountDownLatch releaseClaim = new CountDownLatch(1);
        AtomicInteger updates = new AtomicInteger();
        when(mapper.update(isNull(), any())).thenAnswer(invocation -> {
            if (updates.incrementAndGet() == 1) {
                task.setStatus(2);
                queueClaimed.countDown();
                releaseClaim.await(5, TimeUnit.SECONDS);
            }
            return 1;
        });
        when(mapper.selectById(31L)).thenReturn(task);
        TaskController controller = com.sqlmanager.config.TestExecutionGate.wire(new TaskController());
        ReflectionTestUtils.setField(controller, "taskMapper", mapper);
        ReflectionTestUtils.setField(controller, "taskSchedulingService", schedulingService);
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                controller.executeMigration(task);
            } catch (Throwable failure) {
                workerFailure.set(failure);
            }
        }, "claim-window-test");
        worker.setDaemon(true);
        worker.start();

        try {
            assertTrue(queueClaimed.await(2, TimeUnit.SECONDS));
            assertTrue(ReflectionTestUtils.<Boolean>invokeMethod(controller, "pauseTask", task));
            assertEquals(5, task.getStatus());

            Map<Long, Object> claims = (ConcurrentHashMap<Long, Object>)
                    ReflectionTestUtils.getField(controller, "workerClaims");
            assertEquals(1, claims.size());
            assertFalse(ReflectionTestUtils.<Boolean>invokeMethod(
                    controller, "enqueueMigration", task, 5));

            controller.executeMigration(task);
            assertEquals(2, updates.get());
            assertEquals(1, claims.size());
            verify(schedulingService, never()).markQueued(any(), any(), any(Integer.class));
        } finally {
            releaseClaim.countDown();
            worker.join(2000);
        }

        assertFalse(worker.isAlive());
        assertNull(workerFailure.get());
        Map<Long, Object> claims = (ConcurrentHashMap<Long, Object>)
                ReflectionTestUtils.getField(controller, "workerClaims");
        assertTrue(claims.isEmpty());
    }

    @Test
    void returnsStableLocalizedErrorWhenSingleStartCannotInspectDependencies() throws Exception {
        TaskController controller = dependencyInspectionFailureController();

        Result<?> result = controller.action(1L, "start");

        assertEquals(409, result.getCode());
        assertEquals("task.dependencyPlan.inspectFailed", result.getMessageKey());
        assertEquals("metadata offline", result.getMessageArgs()[0]);
    }

    @Test
    void rejectsBatchInsteadOfReportingSuccessWhenEveryDependencyGroupIsUnsafe() throws Exception {
        TaskController controller = dependencyInspectionFailureController();
        Map<String, Object> params = new HashMap<>();
        params.put("taskIds", Collections.singletonList(1));
        params.put("action", "start");

        Result<?> result = controller.batchAction(params, 1L, "ADMIN");

        assertEquals(409, result.getCode());
        assertEquals("task.dependencyPlan.inspectFailed", result.getMessageKey());
        assertEquals("metadata offline", result.getMessageArgs()[0]);
    }

    private ProjectDependencyPlanner.DependencyPlan plan(MigrationTask parent,
                                                         MigrationTask child) throws Exception {
        Connection connection = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        ResultSet noImportedKeys = mock(ResultSet.class);
        ResultSet noParentExportedKeys = mock(ResultSet.class);
        ResultSet noChildExportedKeys = mock(ResultSet.class);
        ResultSet childKey = mock(ResultSet.class);
        when(connection.getSchema()).thenReturn("public");
        when(connection.getCatalog()).thenReturn("app");
        when(connection.getMetaData()).thenReturn(metadata);
        when(noImportedKeys.next()).thenReturn(false);
        when(noParentExportedKeys.next()).thenReturn(false);
        when(noChildExportedKeys.next()).thenReturn(false);
        when(childKey.next()).thenReturn(true, false);
        when(childKey.getString("PKTABLE_NAME")).thenReturn("orders");
        when(childKey.getString("PKTABLE_SCHEM")).thenReturn("public");
        when(childKey.getString("FK_NAME")).thenReturn("fk_order_items_orders");
        when(childKey.getString("FKCOLUMN_NAME")).thenReturn("order_id");
        when(childKey.getString("PKCOLUMN_NAME")).thenReturn("id");
        when(childKey.getShort("KEY_SEQ")).thenReturn((short) 1);
        when(childKey.getShort("UPDATE_RULE"))
                .thenReturn((short) DatabaseMetaData.importedKeyNoAction);
        when(childKey.getShort("DELETE_RULE"))
                .thenReturn((short) DatabaseMetaData.importedKeyRestrict);
        when(childKey.getShort("DEFERRABILITY"))
                .thenReturn((short) DatabaseMetaData.importedKeyNotDeferrable);
        when(metadata.getImportedKeys(eq("app"), eq("public"), eq("orders")))
                .thenReturn(noImportedKeys);
        when(metadata.getImportedKeys(eq("app"), eq("public"), eq("order_items"))).thenReturn(childKey);
        when(metadata.getExportedKeys(eq("app"), eq("public"), eq("orders")))
                .thenReturn(noParentExportedKeys);
        when(metadata.getExportedKeys(eq("app"), eq("public"), eq("order_items")))
                .thenReturn(noChildExportedKeys);
        return new ProjectDependencyPlanner().inspect(connection, "POSTGRESQL",
                Arrays.asList(parent, child), new HashSet<>(Arrays.asList(parent.getId(), child.getId())));
    }

    private MigrationTaskMapper mapper(Map<Long, MigrationTask> state) {
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        when(mapper.selectById(any())).thenAnswer(invocation -> state.get(invocation.getArgument(0)));
        return mapper;
    }

    private TaskController dependencyInspectionFailureController() throws Exception {
        MigrationTask task = task(1L, "orders");
        task.setStatus(1);
        MigrationTaskMapper taskMapper = mock(MigrationTaskMapper.class);
        when(taskMapper.selectById(1L)).thenReturn(task);
        when(taskMapper.selectList(any())).thenReturn(Collections.singletonList(task));

        MigrationProject project = new MigrationProject();
        project.setId(10L);
        project.setSrcSourceId(20L);
        project.setDestSourceId(21L);
        MigrationProjectMapper projectMapper = mock(MigrationProjectMapper.class);
        when(projectMapper.selectById(10L)).thenReturn(project);

        DataSource source = new DataSource();
        source.setId(20L);
        source.setDbType("POSTGRESQL");
        DataSource destination = new DataSource();
        destination.setId(21L);
        destination.setDbType("POSTGRESQL");
        destination.setHost("db.example.test");
        destination.setPort(5432);
        destination.setDbName("application");
        DataSourceMapper dataSourceMapper = mock(DataSourceMapper.class);
        when(dataSourceMapper.selectById(20L)).thenReturn(source);
        when(dataSourceMapper.selectById(21L)).thenReturn(destination);

        Connection connection = mock(Connection.class);
        JdbcConnectionFactory connectionFactory = mock(JdbcConnectionFactory.class);
        when(connectionFactory.getConnection(source)).thenReturn(connection);
        ProjectDependencyPlanner planner = mock(ProjectDependencyPlanner.class);
        when(planner.inspect(eq(connection), eq("POSTGRESQL"), any(), any()))
                .thenThrow(new java.sql.SQLException("metadata offline"));

        TaskController controller = com.sqlmanager.config.TestExecutionGate.wire(new TaskController());
        ReflectionTestUtils.setField(controller, "projectAccess", new com.sqlmanager.service.ProjectAccessService(null));
        ReflectionTestUtils.setField(controller, "taskMapper", taskMapper);
        ReflectionTestUtils.setField(controller, "projectMapper", projectMapper);
        ReflectionTestUtils.setField(controller, "dataSourceMapper", dataSourceMapper);
        ReflectionTestUtils.setField(controller, "jdbcConnectionFactory", connectionFactory);
        ReflectionTestUtils.setField(controller, "projectDependencyPlanner", planner);
        return controller;
    }

    private Map<Long, MigrationTask> state(MigrationTask... tasks) {
        Map<Long, MigrationTask> result = new HashMap<>();
        for (MigrationTask task : tasks) {
            result.put(task.getId(), task);
        }
        return result;
    }

    private MigrationTask task(Long id, String table) {
        MigrationTask task = new MigrationTask();
        task.setId(id);
        task.setProjectId(10L);
        task.setSrcSchema("public");
        task.setSrcTable(table);
        task.setStatus(7);
        task.setTotalRows(1L);
        return task;
    }

    private MigrationTask targetTask(Long id, Long projectId, String schema, String table) {
        MigrationTask task = task(id, "source_" + id);
        task.setProjectId(projectId);
        task.setDestSchema(schema);
        task.setDestTable(table);
        return task;
    }

    private static final class BlockingWorkerClaims extends ConcurrentHashMap<Long, Object> {
        private final CountDownLatch removalEntered;
        private final CountDownLatch allowRemoval;

        private BlockingWorkerClaims(CountDownLatch removalEntered,
                                     CountDownLatch allowRemoval) {
            this.removalEntered = removalEntered;
            this.allowRemoval = allowRemoval;
        }

        @Override
        public boolean remove(Object key, Object value) {
            removalEntered.countDown();
            try {
                assertTrue(allowRemoval.await(2, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
            return super.remove(key, value);
        }
    }
}

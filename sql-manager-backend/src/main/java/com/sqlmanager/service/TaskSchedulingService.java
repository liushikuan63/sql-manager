package com.sqlmanager.service;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.sqlmanager.entity.MigrationProject;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.engine.migration.CheckpointManager;
import com.sqlmanager.mapper.MigrationProjectMapper;
import com.sqlmanager.mapper.MigrationTaskMapper;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.service.validation.ValidationRepairException;
import com.sqlmanager.service.validation.ValidationRepairGuard;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Persists task queue transitions before a worker is submitted.
 *
 * <p>Project deletion obtains the same project row lock. This prevents a task
 * from being queued after its project has passed the active-task deletion check.
 */
@Service
public class TaskSchedulingService {

    private final MigrationTaskMapper taskMapper;
    private final MigrationProjectMapper projectMapper;
    private final com.sqlmanager.config.RuntimeExecutionGate executionGate;
    private final DataSourceMapper dataSourceMapper;
    private final ValidationRepairGuard repairGuard;

    public TaskSchedulingService(MigrationTaskMapper taskMapper,
                                 MigrationProjectMapper projectMapper,
                                 com.sqlmanager.config.RuntimeExecutionGate executionGate,
                                 DataSourceMapper dataSourceMapper,
                                 ValidationRepairGuard repairGuard) {
        this.taskMapper = taskMapper;
        this.projectMapper = projectMapper;
        this.executionGate = executionGate;
        this.dataSourceMapper = dataSourceMapper;
        this.repairGuard = repairGuard;
    }

    /** Returns true only when an active project owns a task transitioned to queued. */
    @Transactional
    public boolean markQueued(Long taskId, Long projectId, int expectedStatus) {
        executionGate.assertReady();
        MigrationProject observed = projectMapper.selectById(projectId);
        if (observed == null) {
            return false;
        }
        try (DestinationIdentityGuard.Lease lease = admissionLease(observed)) {
            lease.releaseAfterTransaction();
            MigrationProject project = projectMapper.selectActiveByIdForUpdate(projectId);
            if (project == null) {
                return false;
            }
            assertSameDestination(observed, project);
            repairGuard.assertProjectSafe(projectId);
            repairGuard.assertTaskSafe(taskId);
            return updateQueued(taskId, projectId, expectedStatus) == 1;
        }
    }

    /**
     * Queues one dependency plan in a single management-database transaction.
     * Any stale task or persistence failure rolls the whole group back, so a
     * coordinator is never omitted while an earlier subset remains queued.
     */
    @Transactional(rollbackFor = Exception.class)
    public void markDependencyGroupQueued(Long projectId, List<MigrationTask> tasks) {
        executionGate.assertReady();
        MigrationProject observed = projectMapper.selectById(projectId);
        if (observed == null) {
            throw new QueueGroupRejectedException("迁移项目已删除或不可用");
        }
        try (DestinationIdentityGuard.Lease lease = admissionLease(observed)) {
            lease.releaseAfterTransaction();
            MigrationProject project = projectMapper.selectActiveByIdForUpdate(projectId);
            if (project == null) {
                throw new QueueGroupRejectedException("迁移项目已删除或不可用");
            }
            assertSameDestination(observed, project);
            repairGuard.assertProjectSafe(projectId);
            for (MigrationTask task : tasks) {
                if (task == null || task.getId() == null || task.getStatus() == null
                        || !projectId.equals(task.getProjectId())
                        || updateQueued(task.getId(), projectId, task.getStatus()) != 1) {
                    throw new QueueGroupRejectedException("依赖任务状态已变化，整组排队已回滚");
                }
            }
        }
    }

    private DestinationIdentityGuard.Lease admissionLease(MigrationProject project) {
        DataSource destination = dataSourceMapper.selectById(project.getDestSourceId());
        if (destination == null) {
            throw new QueueGroupRejectedException("目标数据源已删除或不可用");
        }
        DestinationIdentityGuard.Lease lease = DestinationIdentityGuard.tryAcquire(destination);
        if (lease == null) {
            throw new ValidationRepairException(409, "protected");
        }
        return lease;
    }

    private void assertSameDestination(MigrationProject observed, MigrationProject current) {
        if (!java.util.Objects.equals(observed.getDestSourceId(), current.getDestSourceId())) {
            throw new QueueGroupRejectedException("项目目标已变化，请刷新后重新排队");
        }
    }

    /**
     * Restores members of an executor-rejected dependency group that are still
     * queued. A concurrent pause or cancellation wins for that member without
     * preventing the remaining orphaned queued rows from being restored.
     */
    @Transactional(rollbackFor = Exception.class)
    public Set<Long> restoreDependencyGroupQueued(Long projectId, List<QueueRestoreState> states) {
        for (QueueRestoreState state : states) {
            if (state == null || state.getTaskId() == null || state.getProjectId() == null
                    || state.getRestoreStatus() == null
                    || !projectId.equals(state.getProjectId())
                    || (state.getRestoreStatus() != 1 && state.getRestoreStatus() != 4
                    && state.getRestoreStatus() != 5)) {
                throw new QueueGroupRejectedException("依赖任务原状态快照无效，无法恢复排队状态");
            }
        }
        MigrationProject project = projectMapper.selectActiveByIdForUpdate(projectId);
        if (project == null) {
            throw new QueueGroupRejectedException("迁移项目已删除或不可用，依赖任务组原状态恢复失败");
        }
        Set<Long> restoredTaskIds = new LinkedHashSet<>();
        for (QueueRestoreState state : states) {
            if (restoreQueued(state) == 1) {
                restoredTaskIds.add(state.getTaskId());
            }
        }
        return restoredTaskIds;
    }

    private int updateQueued(Long taskId, Long projectId, int expectedStatus) {
        executionGate.assertReady();
        return taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                .eq(MigrationTask::getId, taskId)
                .eq(MigrationTask::getProjectId, projectId)
                .eq(MigrationTask::getStatus, expectedStatus)
                .and(w -> w.isNull(MigrationTask::getFailureCode)
                        .or().notIn(MigrationTask::getFailureCode, CheckpointManager.UNRESOLVED_FAILURE_CODES))
                .notInSql(MigrationTask::getId,
                        "SELECT task_id FROM t_migration_shard_ckpt WHERE status = 3")
                .set(MigrationTask::getStatus, 7)
                .set(MigrationTask::getFailureCode, null)
                .set(MigrationTask::getFailureArgs, null)
                .set(MigrationTask::getLastError, null));
    }

    private int restoreQueued(QueueRestoreState state) {
        return taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                .eq(MigrationTask::getId, state.getTaskId())
                .eq(MigrationTask::getProjectId, state.getProjectId())
                .eq(MigrationTask::getStatus, 7)
                .set(MigrationTask::getStatus, state.getRestoreStatus())
                .set(MigrationTask::getFailureCode, state.getFailureCode())
                .set(MigrationTask::getFailureArgs, state.getFailureArgs())
                .set(MigrationTask::getLastError, state.getLastError()));
    }

    /** Restores a rejected queued task only while no worker has claimed it. */
    @Transactional
    public boolean restoreRejectedQueue(Long taskId, int restoreStatus, String lastError,
                                        String failureCode, String failureArgs) {
        return taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                .eq(MigrationTask::getId, taskId)
                .eq(MigrationTask::getStatus, 7)
                .set(MigrationTask::getStatus, restoreStatus)
                .set(MigrationTask::getFailureCode, failureCode)
                .set(MigrationTask::getFailureArgs, failureArgs)
                .set(MigrationTask::getLastError, lastError)) == 1;
    }

    public static final class QueueGroupRejectedException extends RuntimeException {
        public QueueGroupRejectedException(String message) {
            super(message);
        }
    }

    public static final class QueueRestoreState {
        private final Long taskId;
        private final Long projectId;
        private final Integer restoreStatus;
        private final String lastError;
        private final String failureCode;
        private final String failureArgs;

        public QueueRestoreState(Long taskId, Long projectId, Integer restoreStatus,
                                 String lastError, String failureCode, String failureArgs) {
            this.taskId = taskId;
            this.projectId = projectId;
            this.restoreStatus = restoreStatus;
            this.lastError = lastError;
            this.failureCode = failureCode;
            this.failureArgs = failureArgs;
        }

        public Long getTaskId() {
            return taskId;
        }

        public Long getProjectId() {
            return projectId;
        }

        public Integer getRestoreStatus() {
            return restoreStatus;
        }

        public String getLastError() {
            return lastError;
        }

        public String getFailureCode() {
            return failureCode;
        }

        public String getFailureArgs() {
            return failureArgs;
        }
    }
}

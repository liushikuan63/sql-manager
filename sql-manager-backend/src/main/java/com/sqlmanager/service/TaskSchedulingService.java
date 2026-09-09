package com.sqlmanager.service;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.sqlmanager.entity.MigrationProject;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.mapper.MigrationProjectMapper;
import com.sqlmanager.mapper.MigrationTaskMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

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

    public TaskSchedulingService(MigrationTaskMapper taskMapper,
                                 MigrationProjectMapper projectMapper) {
        this.taskMapper = taskMapper;
        this.projectMapper = projectMapper;
    }

    /** Returns true only when an active project owns a task transitioned to queued. */
    @Transactional
    public boolean markQueued(Long taskId, Long projectId, int expectedStatus) {
        MigrationProject project = projectMapper.selectActiveByIdForUpdate(projectId);
        if (project == null) {
            return false;
        }
        return taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                .eq(MigrationTask::getId, taskId)
                .eq(MigrationTask::getProjectId, projectId)
                .eq(MigrationTask::getStatus, expectedStatus)
                .set(MigrationTask::getStatus, 7)
                .set(MigrationTask::getFailureCode, null)
                .set(MigrationTask::getFailureArgs, null)
                .set(MigrationTask::getLastError, null)) == 1;
    }

    /** Restores a rejected queued task only while no worker has claimed it. */
    @Transactional
    public void restoreRejectedQueue(Long taskId, int restoreStatus, String lastError,
                                     String failureCode, String failureArgs) {
        taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                .eq(MigrationTask::getId, taskId)
                .eq(MigrationTask::getStatus, 7)
                .set(MigrationTask::getStatus, restoreStatus)
                .set(MigrationTask::getFailureCode, failureCode)
                .set(MigrationTask::getFailureArgs, failureArgs)
                .set(MigrationTask::getLastError, lastError));
    }
}

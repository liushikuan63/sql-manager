/**
 * 迁移任务管理 API
 * 对应后端接口：/api/tasks
 */
import request from '@/utils/request'

export function getTaskPhases(taskId) {
  return request({ url: `/tasks/${taskId}/phases`, method: 'get' })
}

export function getTaskDiagnostics(taskId) {
  return request({ url: `/tasks/${taskId}/diagnostics`, method: 'get' })
}

export function retryTaskConstraints(taskId, expectedExecutionGeneration) {
  return request({ url: `/tasks/${taskId}/constraints/retry`, method: 'post',
    data: { expectedExecutionGeneration } })
}

/** 查询项目下的任务列表（支持分页） */
export function getTaskList(projectId, params, { silent = false, timeout = 30000 } = {}) {
  return request({
    url: `/projects/${projectId}/tasks`,
    method: 'get',
    params,
    silent,
    timeout
  })
}

/**
 * 获取任务实时进度（含速率/ETA/批次/断点）
 * 轮询高频调用，配置 silent 跳过全局错误弹窗，由调用方静默重试
 * @param {number} taskId 任务 ID
 * @returns {Promise<{ status, totalRows, migratedRows, progress, speed, estimatedRemainingSec, currentBatch, lastPkValue, checkpointTime }>}
 */
export function getTaskProgress(taskId, { timeout = 30000 } = {}) {
  return request({
    url: `/tasks/${taskId}/progress`,
    method: 'get',
    silent: true,
    timeout
  })
}

/**
 * 查询任务断点详情（断点位置、续传状态）
 * @param {number} taskId 任务 ID
 * @returns {Promise<{ hasCheckpoint, lastPkValue, migratedRows, totalRows, checkpointTime, isRunning }>}
 */
export function getTaskCheckpoint(taskId) {
  return request({
    url: `/tasks/${taskId}/checkpoint`,
    method: 'get'
  })
}

/**
 * 任务操作（启动/暂停/继续/取消/重试）
 * @param {number} taskId 任务 ID
 * @param {string} action 操作类型：start / pause / resume / cancel / retry
 */
export function taskAction(taskId, action) {
  return request({
    url: `/tasks/${taskId}/${action}`,
    method: 'post'
  })
}

/**
 * 批量任务操作（启动/暂停/取消）
 * @param {number[]} taskIds 任务 ID 列表
 * @param {string} action 操作类型：start / pause / cancel
 */
export function batchTaskAction(taskIds, action) {
  return request({
    url: '/tasks/batch-action',
    method: 'post',
    data: { taskIds, action }
  })
}

/**
 * 一键执行项目下所有待执行任务
 * @param {number} projectId 项目 ID
 */
export function executeProjectTasks(projectId) {
  return request({
    url: `/tasks/project/${projectId}/execute-all`,
    method: 'post'
  })
}

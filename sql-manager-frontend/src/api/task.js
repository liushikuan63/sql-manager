/**
 * 迁移任务管理 API
 * 对应后端接口：/api/tasks
 */
import request from '@/utils/request'

/** 查询项目下的任务列表 */
export function getTaskList(projectId) {
  return request({
    url: `/projects/${projectId}/tasks`,
    method: 'get'
  })
}

/**
 * 获取任务实时进度（含速率/ETA/批次/断点）
 * @param {number} taskId 任务 ID
 * @returns {Promise<{ status, totalRows, migratedRows, progress, speed, estimatedRemainingSec, currentBatch, lastPkValue, checkpointTime }>}
 */
export function getTaskProgress(taskId) {
  return request({
    url: `/tasks/${taskId}/progress`,
    method: 'get'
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

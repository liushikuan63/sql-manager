/**
 * 数据校验 API
 * 对应后端接口：/api/tasks/{id}/validate 和 /api/validation
 */
import request from '@/utils/request'

/**
 * 发起数据校验
 * @param {number} taskId 任务 ID
 * @param {Object} data - 新界面发送 { checkType: 1|2|3, async: true, sampleSize? }。
 * 每次作业只使用一种策略；源/目标范围由服务端读取持久化任务，不接受客户端覆盖。
 */
export function startValidation(taskId, data) {
  return request({
    url: `/tasks/${taskId}/validate`,
    method: 'post',
    data
  })
}

/** 获取校验报告 */
export function getValidationReport(taskId) {
  return request({
    url: `/validation/${taskId}`,
    method: 'get'
  })
}

/** 分页读取任务的历史报告，每条记录均为独立的报告/作业。 */
export function getValidationReports(taskId, params, { silent = false } = {}) {
  return request({
    url: `/validation/tasks/${taskId}/reports`,
    method: 'get',
    params,
    silent
  })
}

/** 按精确报告 ID 读取状态，不让“最新报告”替换用户选中的历史报告。 */
export function getValidationReportById(reportId, { silent = false } = {}) {
  return request({
    url: `/validation/reports/${reportId}`,
    method: 'get',
    silent
  })
}

/** 请求取消并返回该报告最新 DTO；CANCELLING 仍是不完整状态。 */
export function cancelValidationReport(reportId) {
  return request({
    url: `/validation/reports/${reportId}/cancel`,
    method: 'post'
  })
}

/**
 * 差异修复
 * @param {number} reportId 校验报告 ID
 */
export function repairDiff(reportId) {
  return request({
    url: `/validation/${reportId}/repair`,
    method: 'post'
  })
}

/** Creates a bounded typed manifest from current server-side source/target snapshots. */
export function previewValidationRepair(reportId) {
  return request({ url: `/validation/reports/${reportId}/repairs/preview`, method: 'post', data: {} })
}

/** The server persists the UUID and consumes its manifest at most once. */
export function applyValidationRepair(repairId, confirmDedicatedTarget) {
  return request({ url: `/validation/repairs/${repairId}/apply`, method: 'post', data: { confirmDedicatedTarget } })
}

export function getValidationRepairs(reportId, { silent = false } = {}) {
  return request({ url: `/validation/reports/${reportId}/repairs`, method: 'get', silent })
}

export function getValidationRepair(repairId, { silent = false } = {}) {
  return request({ url: `/validation/repairs/${repairId}`, method: 'get', silent })
}

/** R8-B12: Free dual-table validation decoupled from migration tasks. */
export function runStandaloneValidation(data) {
  return request({ url: '/validation/standalone', method: 'post', data })
}

/** R8-B12: Export read-only repair SQL artifact (never auto-applied). */
export function getValidationRepairSql(jobId) {
  return request({ url: `/validation/jobs/${encodeURIComponent(jobId)}/repair-sql`, method: 'get' })
}

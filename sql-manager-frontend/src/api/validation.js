/**
 * 数据校验 API
 * 对应后端接口：/api/tasks/{id}/validate 和 /api/validation
 */
import request from '@/utils/request'

/**
 * 发起数据校验
 * @param {number} taskId 任务 ID
 * @param {Object} data - { checkTypes: [1,2,3] } 校验方式（1=行数 2=主键哈希 3=抽样字段）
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

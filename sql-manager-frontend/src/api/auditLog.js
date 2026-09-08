/**
 * 审计日志 API
 * 对应后端接口：/api/audit-logs
 */
import request from '@/utils/request'

/**
 * 分页查询审计日志
 * @param {Object} params - { userId, action, startTime, endTime, page, size }
 */
export function getAuditLogList(params, { silent = false } = {}) {
  return request({
    url: '/audit-logs',
    method: 'get',
    params,
    silent
  })
}

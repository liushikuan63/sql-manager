/**
 * 审计日志与不可变安全事件哈希链 API
 * 对应后端接口：/api/audit-logs、/api/audit-logs/events、/api/audit-logs/events/verify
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

/**
 * 分页查询不可变安全事件哈希链
 */
export function getAuditEvents(params, { silent = false } = {}) {
  return request({
    url: '/audit-logs/events',
    method: 'get',
    params,
    silent
  })
}

/**
 * 触发后端权威 SHA-256 哈希链全量验签
 */
export function verifyAuditEventChain() {
  return request({
    url: '/audit-logs/events/verify',
    method: 'post'
  })
}

import request from '@/utils/request'

function nextIdempotencyKey(prefix) {
  const suffix = typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function'
    ? crypto.randomUUID()
    : `${Date.now()}-${Math.random().toString(36).slice(2, 10)}`
  return `${prefix}-${suffix}`
}

export const projectMemberApi = {
  list(projectId) {
    return request.get(`/projects/${projectId}/members`)
  },

  add(projectId, data) {
    return request.post(`/projects/${projectId}/members`, data, {
      headers: { 'Idempotency-Key': nextIdempotencyKey('member-add') }
    })
  },

  update(projectId, memberId, data) {
    return request.put(`/projects/${projectId}/members/${memberId}`, data, {
      headers: { 'Idempotency-Key': nextIdempotencyKey('member-update') }
    })
  },

  remove(projectId, memberId, expectedRevision) {
    return request.delete(`/projects/${projectId}/members/${memberId}`, {
      params: { expectedRevision },
      headers: { 'Idempotency-Key': nextIdempotencyKey('member-remove') }
    })
  }
}

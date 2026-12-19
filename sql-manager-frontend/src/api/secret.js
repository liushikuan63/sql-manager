import request from '@/utils/request'

function nextIdempotencyKey(prefix) {
  const suffix = typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function'
    ? crypto.randomUUID()
    : `${Date.now()}-${Math.random().toString(36).slice(2, 10)}`
  return `${prefix}-${suffix}`
}

export const secretApi = {
  list(params, config = {}) {
    return request.get('/secrets', { params, ...config })
  },

  detail(secretId) {
    return request.get(`/secrets/${encodeURIComponent(secretId)}`)
  },

  versions(secretId) {
    return request.get(`/secrets/${encodeURIComponent(secretId)}/versions`)
  },

  create(data) {
    return request.post('/secrets', data, {
      headers: { 'Idempotency-Key': nextIdempotencyKey('secret-create') }
    })
  },

  rotate(secretId, data) {
    return request.post(`/secrets/${encodeURIComponent(secretId)}/versions`, data, {
      headers: { 'Idempotency-Key': nextIdempotencyKey('secret-rotate') }
    })
  },

  disable(secretId, expectedRevision) {
    return request.post(`/secrets/${encodeURIComponent(secretId)}/disable`, { expectedRevision }, {
      headers: { 'Idempotency-Key': nextIdempotencyKey('secret-disable') }
    })
  },

  restore(secretId, expectedRevision) {
    return request.post(`/secrets/${encodeURIComponent(secretId)}/restore`, { expectedRevision }, {
      headers: { 'Idempotency-Key': nextIdempotencyKey('secret-restore') }
    })
  },

  remove(secretId, expectedRevision) {
    return request.delete(`/secrets/${encodeURIComponent(secretId)}`, {
      params: { expectedRevision },
      headers: { 'Idempotency-Key': nextIdempotencyKey('secret-delete') }
    })
  }
}

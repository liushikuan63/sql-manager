import request from '@/utils/request'

function nextIdempotencyKey(prefix) {
  const suffix = typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function'
    ? crypto.randomUUID()
    : `${Date.now()}-${Math.random().toString(36).slice(2, 10)}`
  return `${prefix}-${suffix}`
}

export const etlAssetApi = {
  list(params) {
    return request.get('/etl/assets', { params })
  },

  detail(assetId) {
    return request.get(`/etl/assets/${encodeURIComponent(assetId)}`)
  },

  versions(assetId) {
    return request.get(`/etl/assets/${encodeURIComponent(assetId)}/versions`)
  },

  create(data) {
    return request.post('/etl/assets', data, {
      headers: { 'Idempotency-Key': nextIdempotencyKey('asset-create') }
    })
  },

  saveDraft(assetId, data) {
    return request.post(`/etl/assets/${encodeURIComponent(assetId)}/draft`, data, {
      headers: { 'Idempotency-Key': nextIdempotencyKey('asset-draft') }
    })
  },

  publish(assetId, expectedRevision) {
    return request.post(`/etl/assets/${encodeURIComponent(assetId)}/publish`, { expectedRevision }, {
      headers: { 'Idempotency-Key': nextIdempotencyKey('asset-publish') }
    })
  },

  archive(assetId, expectedRevision) {
    return request.post(`/etl/assets/${encodeURIComponent(assetId)}/archive`, { expectedRevision }, {
      headers: { 'Idempotency-Key': nextIdempotencyKey('asset-archive') }
    })
  },

  unarchive(assetId, expectedRevision) {
    return request.post(`/etl/assets/${encodeURIComponent(assetId)}/unarchive`, { expectedRevision }, {
      headers: { 'Idempotency-Key': nextIdempotencyKey('asset-unarchive') }
    })
  }
}

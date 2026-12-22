import request from '@/utils/request'

function nextIdempotencyKey(prefix) {
  const suffix = typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function'
    ? crypto.randomUUID()
    : `${Date.now()}-${Math.random().toString(36).slice(2, 10)}`
  return `${prefix}-${suffix}`
}

function flowRefsPath(flowId, flowVersionNo) {
  return `/etl/assets/flows/${encodeURIComponent(flowId)}/versions/${encodeURIComponent(flowVersionNo)}/refs`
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
  },

  catalog(params) {
    return request.get('/etl/assets/catalog', { params })
  },

  listShares(assetId) {
    return request.get(`/etl/assets/${encodeURIComponent(assetId)}/shares`)
  },

  grantShare(assetId, data) {
    return request.post(`/etl/assets/${encodeURIComponent(assetId)}/shares`, data, {
      headers: { 'Idempotency-Key': nextIdempotencyKey('asset-share-grant') }
    })
  },

  revokeShare(assetId, targetProjectId) {
    return request.delete(`/etl/assets/${encodeURIComponent(assetId)}/shares/${encodeURIComponent(targetProjectId)}`)
  },

  listConsumers(assetId) {
    return request.get(`/etl/assets/${encodeURIComponent(assetId)}/consumers`)
  },

  getFlowScope(flowId) {
    return request.get(`/etl/assets/flows/${encodeURIComponent(flowId)}/scope`, { silent: true })
  },

  getFlowVersionRefs(flowId, flowVersionNo) {
    return request.get(flowRefsPath(flowId, flowVersionNo), { silent: true })
  },

  setFlowVersionRefs(flowId, flowVersionNo, body, key) {
    return request.put(flowRefsPath(flowId, flowVersionNo), body, {
      silent: true, headers: { 'Idempotency-Key': key }
    })
  }
}

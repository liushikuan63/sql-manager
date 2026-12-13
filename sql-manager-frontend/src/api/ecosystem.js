import request from '@/utils/request'

/**
 * P7 Ecosystem & Reject Replay API
 */
export const ecosystemApi = {
  getCapabilities() {
    return request.get('/api/ecosystem/capabilities')
  },
  listRejects(runId, params = {}) {
    return request.get(`/api/ecosystem/runs/${runId}/rejects`, { params })
  },
  replayRejects(runId, payload = {}) {
    return request.post(`/api/ecosystem/runs/${runId}/rejects/replay`, payload)
  }
}

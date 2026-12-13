import request from '@/utils/request'

/**
 * P7 Ecosystem & Reject Replay API
 */
export const ecosystemApi = {
  getCapabilities() {
    return request.get('/ecosystem/capabilities')
  },
  listRejects(runId, params = {}) {
    return request.get(`/ecosystem/runs/${runId}/rejects`, { params })
  },
  replayRejects(runId, payload = {}) {
    return request.post(`/ecosystem/runs/${runId}/rejects/replay`, payload)
  }
}

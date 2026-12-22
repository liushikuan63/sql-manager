import request from '@/utils/request'
import { parseEtlJson } from '@/utils/etlJson'

/**
 * P7 Ecosystem & Reject Replay API
 */
export const ecosystemApi = {
  getCapabilities() {
    return request.get('/ecosystem/capabilities')
  },
  listRejects(runId, params = {}, signal) {
    return request.get(`/ecosystem/runs/${runId}/rejects`, { params, signal, silent: true, transformResponse: [parseEtlJson] })
  },
  replayRejects(runId, payload = {}, idempotencyKey) {
    return request.post(`/ecosystem/runs/${runId}/rejects/replay`, payload,
      { silent: true, headers: idempotencyKey ? { 'Idempotency-Key': idempotencyKey } : {} })
  },
  listReplayReceipts(runId, signal) {
    return request.get(`/ecosystem/runs/${runId}/rejects/receipts`, { signal, silent: true })
  },
  resolveReplayReceipt(runId, replayId, payload = {}) {
    return request.post(`/ecosystem/runs/${runId}/rejects/receipts/${replayId}/resolve`, payload, { silent: true })
  }
}

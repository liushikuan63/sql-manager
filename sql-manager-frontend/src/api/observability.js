import request from '@/utils/request'

export const alertApi = {
  listChannels: () => request.get('/alerts/channels'),
  saveChannel: (data) => request.post('/alerts/channels', data),
  deleteChannel: (id) => request.delete(`/alerts/channels/${id}`),
  testChannel: (id, message) => request.post(`/alerts/channels/${id}/test`, { message }),
  listRules: () => request.get('/alerts/rules'),
  saveRule: (data) => request.post('/alerts/rules', data),
  deleteRule: (id) => request.delete(`/alerts/rules/${id}`),
  listDeliveries: (limit = 50) => request.get('/alerts/deliveries', { params: { limit } })
}

export const observabilityApi = {
  getRunLogs: (runId) => request.get(`/observability/runs/${runId}/logs`),
  publishRunLog: (runId, data) => request.post(`/observability/runs/${runId}/logs`, data),
  getPrometheusMetrics: () => request.get('/observability/metrics/prometheus', { responseType: 'text' }),
  getDashboardTrends: () => request.get('/observability/dashboard/trends'),
  getScheduleDag: () => request.get('/observability/schedules/dag'),
  issueStreamTicket: () => request.post('/auth/ws-ticket'),
  getRunLogsStreamUrl: (runId, ticket) => {
    const base = `/api/observability/runs/${encodeURIComponent(runId)}/logs/stream`
    return ticket ? `${base}?ticket=${encodeURIComponent(ticket)}` : base
  }
}

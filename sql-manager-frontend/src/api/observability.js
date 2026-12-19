import request from '@/utils/request'

export const alertApi = {
  listChannels: (config = {}) => request.get('/alerts/channels', config),
  saveChannel: (data, config = {}) => request.post('/alerts/channels', data, config),
  deleteChannel: (id, config = {}) => request.delete(`/alerts/channels/${id}`, config),
  testChannel: (id, message, config = {}) => request.post(`/alerts/channels/${id}/test`, { message }, config),
  listRules: (config = {}) => request.get('/alerts/rules', config),
  saveRule: (data, config = {}) => request.post('/alerts/rules', data, config),
  deleteRule: (id, config = {}) => request.delete(`/alerts/rules/${id}`, config),
  listDeliveries: (limit = 50, config = {}) => request.get('/alerts/deliveries', { params: { limit }, ...config })
}

export const observabilityApi = {
  getRunLogs: (runId) => request.get(`/observability/runs/${runId}/logs`),
  publishRunLog: (runId, data) => request.post(`/observability/runs/${runId}/logs`, data),
  getPrometheusMetrics: () => request.get('/observability/metrics/prometheus', { responseType: 'text' }),
  getDashboardTrends: () => request.get('/observability/dashboard/trends'),
  getTimeseriesTrends: (range = '24h', bucket = '1h') =>
    request.get('/observability/trends/timeseries', { params: { range, bucket } }),
  getScheduleDag: () => request.get('/observability/schedules/dag'),
  issueStreamTicket: () => request.post('/auth/ws-ticket'),
  getRunLogsStreamUrl: (runId, ticket) => {
    const base = `/sql-manager/api/observability/runs/${encodeURIComponent(runId)}/logs/stream`
    return ticket ? `${base}?ticket=${encodeURIComponent(ticket)}` : base
  }
}

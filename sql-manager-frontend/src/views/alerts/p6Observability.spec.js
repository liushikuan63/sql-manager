import { describe, expect, it } from 'vitest'
import router from '@/router'
import { alertApi, observabilityApi } from '@/api/observability'

describe('P6 Alert Center and Observability routes & API', () => {
  it('registers /alerts and /observability routes', () => {
    const paths = router.getRoutes().map((r) => r.path)
    expect(paths).toContain('/alerts')
    expect(paths).toContain('/observability')
  })

  it('exports alert and observability API methods', () => {
    expect(typeof alertApi.listChannels).toBe('function')
    expect(typeof alertApi.testChannel).toBe('function')
    expect(typeof alertApi.listRules).toBe('function')
    expect(typeof alertApi.listDeliveries).toBe('function')
    expect(typeof observabilityApi.getDashboardTrends).toBe('function')
    expect(typeof observabilityApi.getScheduleDag).toBe('function')
    expect(typeof observabilityApi.getPrometheusMetrics).toBe('function')
    expect(observabilityApi.getRunLogsStreamUrl('run-1')).toBe('/sql-manager/api/observability/runs/run-1/logs/stream')
  })
})

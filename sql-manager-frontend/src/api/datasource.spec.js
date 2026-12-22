import { afterEach, describe, expect, it, vi } from 'vitest'
import { ElMessage } from 'element-plus'
import service from '@/utils/request'
import { getSourceColumns, getSourceSchemas, getSourceTables } from './datasource'

vi.mock('@/router', () => ({ default: {} }))
vi.mock('@/stores/user', () => ({ useUserStore: () => null }))
vi.mock('element-plus', () => ({ ElMessage: { error: vi.fn() } }))

const originalAdapter = service.defaults.adapter
afterEach(() => {
  service.defaults.adapter = originalAdapter
  vi.clearAllMocks()
})

const ok = config => ({ config, status: 200, data: { code: 0, data: [] } })

describe('JDBC 元数据请求选项', () => {
  it('只接受 signal 和 silent，不允许改写请求路径、方法或库表参数', async () => {
    const adapter = vi.fn(async config => ok(config))
    service.defaults.adapter = adapter
    const { signal } = new AbortController()
    const options = { signal, silent: true, method: 'post', url: '/unrelated', params: { schema: 'other' }, timeout: 1 }
    await getSourceSchemas(7, options)
    await getSourceTables(7, 'Public', options)
    await getSourceColumns(7, 'Public', 'Ledger', options)
    expect(adapter.mock.calls.map(([config]) => [config.url, config.params])).toEqual([
      ['/sources/7/schemas', undefined], ['/sources/7/tables', { schema: 'Public' }],
      ['/sources/7/columns', { schema: 'Public', table: 'Ledger' }]
    ])
    for (const [config] of adapter.mock.calls) {
      expect(config).toMatchObject({ method: 'get', silent: true, timeout: service.defaults.timeout })
      expect(config.signal).toBe(signal)
    }
  })

  it('实际 Axios 拦截器不弹出取消和静默错误，旧调用仍保留错误提示', async () => {
    const controller = new AbortController()
    service.defaults.adapter = async config => {
      controller.abort()
      return ok(config)
    }
    await expect(getSourceColumns(1, 'A', 'B', { silent: true, signal: controller.signal }))
      .rejects.toMatchObject({ code: 'ERR_CANCELED' })
    service.defaults.adapter = async config => ({ ...ok(config), data: { code: 403, message: 'denied' } })
    await expect(getSourceTables(1, 'A', { silent: true })).rejects.toMatchObject({ code: 403 })
    expect(ElMessage.error).not.toHaveBeenCalled()
    await expect(getSourceSchemas(1)).rejects.toMatchObject({ code: 403 })
    expect(ElMessage.error.mock.calls).toEqual([['denied']])
  })
})

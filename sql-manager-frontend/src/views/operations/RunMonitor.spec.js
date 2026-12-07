import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { nextTick, reactive } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import { createMemoryHistory, createRouter } from 'vue-router'
import ElementPlus from 'element-plus'
import RunMonitor from './RunMonitor.vue'
import zh from '@/i18n/locales/zh-CN'
import en from '@/i18n/locales/en-US'

const api = vi.hoisted(() => ({ getEtlRuns: vi.fn(), user: null }))
vi.mock('@/api/etl', () => ({ getEtlRuns: api.getEtlRuns }))
vi.mock('@/stores/user', () => ({ useUserStore: () => api.user }))

const flowId = 'f0b9850b-1101-435d-8cd2-94e7ca0bfe01'
const runId = '0d161abc-6641-452f-9f7b-fc62ed84ee39'
const run = (overrides = {}) => ({
  id: runId, flowId, flowName: 'Orders export', versionNo: 3, createBy: 7, status: 'SUCCEEDED',
  createTime: '2026-12-07T01:00:00Z', startTime: '2026-12-07T01:00:01Z', endTime: '2026-12-07T01:01:02Z',
  ...overrides
})
const response = (records = [], overrides = {}) => ({ page: 1, pageSize: 20, total: records.length, records, ...overrides })
const deferred = () => {
  let resolve, reject
  const promise = new Promise((yes, no) => { resolve = yes; reject = no })
  return { promise, resolve, reject }
}
let wrapper
let router
let i18n

async function render(locale = 'zh-CN') {
  i18n = createI18n({ legacy: false, locale, messages: { 'zh-CN': zh, 'en-US': en } })
  router = createRouter({ history: createMemoryHistory(), routes: [
    { path: '/operations', component: { template: '<div />' } },
    { path: '/jobs/:id', name: 'FlowDesigner', component: { template: '<div />' } }
  ] })
  await router.push('/operations')
  await router.isReady()
  wrapper = mount(RunMonitor, { attachTo: document.body, global: { plugins: [i18n, router, ElementPlus] } })
  await flushPromises()
  return wrapper
}

async function search(value) {
  await wrapper.get('#monitor-query').setValue(value)
  await wrapper.get('form').trigger('submit')
  await flushPromises()
}

async function refresh() {
  await wrapper.get('.monitor-heading button').trigger('click')
  await flushPromises()
}

async function openPage(value) {
  const button = wrapper.findAll('.el-pager li.number').find(item => item.text() === String(value))
  expect(button, `page ${value} exists`).toBeTruthy()
  await button.trigger('click')
  await flushPromises()
}

beforeEach(() => {
  api.getEtlRuns.mockReset()
  api.getEtlRuns.mockResolvedValue(response([run()]))
  localStorage.clear()
  localStorage.setItem('token', 'session-A')
  api.user = reactive({ token: 'session-A', sessionRevision: 1, userInfo: { id: 7 }, userRole: 'DBA', isIdentityReady: true })
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} })
  vi.stubGlobal('matchMedia', () => ({ matches: false, addEventListener: vi.fn(), removeEventListener: vi.fn() }))
})

afterEach(() => {
  wrapper?.unmount()
  wrapper = null
  vi.useRealTimers()
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
  document.body.innerHTML = ''
})

describe('global ETL run monitor', () => {
  it('loads global metadata for a VIEWER and creates a real link to the selected run', async () => {
    api.user.userRole = 'VIEWER'
    await render()
    expect(api.getEtlRuns).toHaveBeenCalledWith({ page: 1, pageSize: 20 })
    const row = wrapper.get('tbody tr')
    expect(row.text()).toContain('Orders export')
    expect(row.text()).toContain('v3')
    expect(row.text()).toContain('7')
    expect(row.text()).toContain('00:01:01')
    expect(row.get('code').text()).toBe('0d161abc…ee39')
    expect(row.get('code').attributes('title')).toBe(runId)
    expect(row.get('a').attributes('href')).toBe(`/jobs/${flowId}?tab=runs&run=${runId}`)
    expect(row.get('time').attributes('datetime')).toBe('2026-12-07T01:00:00Z')
    expect(row.get('time').attributes('title')).toBe('2026-12-07T01:00:00Z')
    expect(wrapper.findAll('th[scope="col"]')).toHaveLength(7)
    expect(wrapper.get('label[for="monitor-query"]').text()).toBe(zh.operations.query)
    expect(wrapper.get('label[for="monitor-status"]').text()).toBe(zh.common.status)
    expect(wrapper.get('[role="region"]').attributes('tabindex')).toBe('0')
    await row.get('a').trigger('click')
    await flushPromises()
    expect(router.currentRoute.value.fullPath).toBe(`/jobs/${flowId}?tab=runs&run=${runId}`)
  })

  it('offers exactly the backend nine statuses and localizes warning states in both languages', async () => {
    const statuses = ['QUEUED', 'STARTING', 'RUNNING', 'COMMITTING', 'CANCEL_REQUESTED', 'SUCCEEDED', 'FAILED', 'CANCELLED', 'COMMIT_OUTCOME_UNKNOWN']
    api.getEtlRuns.mockResolvedValue(response(statuses.map((status, index) => run({ id: `${runId}-${index}`, status }))))
    await render()
    expect(wrapper.findAll('#monitor-status option').map(option => option.element.value)).toEqual(['', ...statuses])
    for (const status of statuses) expect(wrapper.get('tbody').text()).toContain(zh.jobs.status[status])
    const uncertain = wrapper.findAll('tbody tr').at(-1)
    expect(uncertain.get('.el-tag').classes()).toContain('el-tag--warning')
    i18n.global.locale.value = 'en-US'
    await nextTick()
    expect(wrapper.get('h1').text()).toBe(en.operations.title)
    for (const status of statuses) expect(wrapper.get('tbody').text()).toContain(en.jobs.status[status])
    expect(wrapper.get('[role="search"]').attributes('aria-label')).toBe(en.operations.filters)
  })

  it('uses real pagination controls and applies trimmed search and status filters from page one', async () => {
    api.getEtlRuns.mockImplementation(params => Promise.resolve(response([run({ flowName: `Page ${params.page}` })], { page: params.page, total: 45 })))
    await render()
    await openPage(2)
    expect(api.getEtlRuns).toHaveBeenLastCalledWith({ page: 2, pageSize: 20 })
    expect(wrapper.get('tbody').text()).toContain('Page 2')
    await search('  Orders  ')
    expect(api.getEtlRuns).toHaveBeenLastCalledWith({ page: 1, pageSize: 20, query: 'Orders' })
    await openPage(2)
    await wrapper.get('#monitor-status').setValue('FAILED')
    await flushPromises()
    expect(api.getEtlRuns).toHaveBeenLastCalledWith({ page: 1, pageSize: 20, query: 'Orders', status: 'FAILED' })
    await wrapper.get('#monitor-query').setValue('not yet submitted')
    await refresh()
    expect(api.getEtlRuns).toHaveBeenLastCalledWith({ page: 1, pageSize: 20, query: 'Orders', status: 'FAILED' })
    await search('   ')
    expect(api.getEtlRuns).toHaveBeenLastCalledWith({ page: 1, pageSize: 20, status: 'FAILED' })
  })

  it('ignores a late success after the user changes the status filter', async () => {
    const old = deferred()
    api.getEtlRuns.mockReturnValueOnce(old.promise)
    await render()
    expect(wrapper.get('.monitor-table-panel').attributes('aria-busy')).toBe('true')
    api.getEtlRuns.mockResolvedValue(response([run({ flowName: 'Current failure', status: 'FAILED' })]))
    await wrapper.get('#monitor-status').setValue('FAILED')
    await flushPromises()
    old.resolve(response([run({ flowName: 'Stale successful run' })]))
    await flushPromises()
    expect(wrapper.get('tbody').text()).toContain('Current failure')
    expect(wrapper.text()).not.toContain('Stale successful run')
    expect(wrapper.get('.monitor-table-panel').attributes('aria-busy')).toBe('false')
  })

  it('ignores a late error after a newer filter request succeeds', async () => {
    const old = deferred()
    api.getEtlRuns.mockReturnValueOnce(old.promise)
    await render()
    await wrapper.get('#monitor-status').setValue('SUCCEEDED')
    await flushPromises()
    old.reject(new Error('Obsolete request failed'))
    await flushPromises()
    expect(wrapper.find('[role="alert"]').exists()).toBe(false)
    expect(wrapper.get('tbody').text()).toContain('Orders export')
  })

  it('clears records and controls when identity is revoked, then loads only the new ready identity', async () => {
    await render()
    await search('Orders')
    await wrapper.get('#monitor-status').setValue('SUCCEEDED')
    await flushPromises()
    api.user.isIdentityReady = false
    await nextTick()
    expect(wrapper.text()).not.toContain('Orders export')
    expect(wrapper.get('#monitor-query').element.value).toBe('')
    expect(wrapper.get('#monitor-status').element.value).toBe('')
    const callsBeforeReady = api.getEtlRuns.mock.calls.length
    localStorage.setItem('token', 'session-B')
    api.user.token = 'session-B'
    api.user.sessionRevision++
    api.user.userInfo.id = 8
    api.user.userRole = 'VIEWER'
    await flushPromises()
    expect(api.getEtlRuns).toHaveBeenCalledTimes(callsBeforeReady)
    api.getEtlRuns.mockResolvedValue(response([run({ flowName: 'B visible' })]))
    api.user.isIdentityReady = true
    await flushPromises()
    expect(api.getEtlRuns).toHaveBeenLastCalledWith({ page: 1, pageSize: 20 })
    expect(wrapper.get('tbody').text()).toContain('B visible')
  })

  it('rejects an old response after an A to B to A session revision change', async () => {
    const original = deferred()
    api.getEtlRuns.mockReturnValueOnce(original.promise)
    await render()
    api.user.isIdentityReady = false
    localStorage.setItem('token', 'session-B')
    api.user.token = 'session-B'
    api.user.sessionRevision++
    api.user.userInfo.id = 8
    api.user.isIdentityReady = true
    await flushPromises()
    api.user.isIdentityReady = false
    localStorage.setItem('token', 'session-A')
    api.user.token = 'session-A'
    api.user.sessionRevision++
    api.user.userInfo.id = 7
    api.getEtlRuns.mockResolvedValue(response([run({ flowName: 'A current session' })]))
    api.user.isIdentityReady = true
    await flushPromises()
    original.resolve(response([run({ flowName: 'A previous session' })]))
    await flushPromises()
    expect(wrapper.get('tbody').text()).toContain('A current session')
    expect(wrapper.text()).not.toContain('A previous session')
  })

  it('does not load before identity readiness or while the stored token differs', async () => {
    api.user.isIdentityReady = false
    await render()
    expect(api.getEtlRuns).not.toHaveBeenCalled()
    localStorage.setItem('token', 'different-session')
    api.user.isIdentityReady = true
    await flushPromises()
    expect(api.getEtlRuns).not.toHaveBeenCalled()
    expect(wrapper.get('.monitor-table-panel').attributes('aria-busy')).toBe('false')
  })

  it('discards a late response when localStorage changed before the store syncs', async () => {
    const pending = deferred()
    api.getEtlRuns.mockReturnValueOnce(pending.promise)
    await render()
    localStorage.setItem('token', 'session-B')
    pending.resolve(response([run({ flowName: 'Forbidden A metadata' })]))
    await flushPromises()
    expect(wrapper.text()).not.toContain('Forbidden A metadata')
    expect(wrapper.get('.monitor-table-panel').attributes('aria-busy')).toBe('false')
  })

  it('clears already visible data when another tab changes the token', async () => {
    await render()
    localStorage.setItem('token', 'session-B')
    window.dispatchEvent(new StorageEvent('storage', { key: 'token', oldValue: 'session-A', newValue: 'session-B' }))
    await nextTick()
    expect(wrapper.text()).not.toContain('Orders export')
    expect(api.getEtlRuns).toHaveBeenCalledTimes(1)
    expect(wrapper.get('.monitor-table-panel').attributes('aria-busy')).toBe('false')
  })

  it('shows an API failure, clears prior rows and recovers to an empty result on refresh', async () => {
    await render()
    api.getEtlRuns.mockRejectedValueOnce(Object.assign(new Error('request failed'), { response: { data: { message: 'ETL_STORAGE_UNAVAILABLE' } } }))
    await refresh()
    expect(wrapper.get('[role="alert"]').text()).toContain('ETL_STORAGE_UNAVAILABLE')
    expect(wrapper.text()).not.toContain('Orders export')
    expect(wrapper.get('[role="status"]').text()).toBe(zh.common.loadingFailed)
    api.getEtlRuns.mockResolvedValueOnce(response())
    await refresh()
    expect(wrapper.find('[role="alert"]').exists()).toBe(false)
    expect(wrapper.get('[role="status"]').text()).toBe(zh.operations.empty)
    expect(wrapper.get('.monitor-pagination').text()).toContain('0')
  })

  it.each([
    ['non-array records', { records: {} }],
    ['non-integer total', { total: '1' }],
    ['negative total', { total: -1 }],
    ['wrong page', { page: 2 }],
    ['wrong page size', { pageSize: 10 }]
  ])('rejects a malformed pagination envelope with %s', async (_name, overrides) => {
    api.getEtlRuns.mockResolvedValue(response([run()], overrides))
    await render()
    expect(wrapper.get('[role="alert"]').text()).toContain(zh.jobs.invalidResponse)
    expect(wrapper.text()).not.toContain('Orders export')
  })

  it('moves to the last available page after a refreshed total shrinks', async () => {
    api.getEtlRuns.mockImplementation(params => Promise.resolve(response([run()], { page: params.page, total: 45 })))
    await render()
    await openPage(3)
    api.getEtlRuns.mockImplementation(params => Promise.resolve(response(params.page === 1 ? [run({ flowName: 'Remaining run' })] : [], { page: params.page, total: 1 })))
    await refresh()
    expect(api.getEtlRuns).toHaveBeenLastCalledWith({ page: 1, pageSize: 20 })
    expect(wrapper.get('tbody').text()).toContain('Remaining run')
    expect(wrapper.get('.el-pager li.is-active').text()).toBe('1')
  })

  it('handles null times, zero duration, long durations and unknown states without invalid date text', async () => {
    api.getEtlRuns.mockResolvedValue(response([
      run({ id: 'zero', startTime: '2026-12-07T01:00:00Z', endTime: '2026-12-07T01:00:00Z', createBy: 0 }),
      run({ id: 'long', startTime: '2026-12-01T00:00:00Z', endTime: '2026-12-07T01:01:02Z' }),
      run({ id: 'queued', status: 'QUEUED', startTime: null, endTime: null, createTime: 'invalid' }),
      run({ id: 'unknown', status: 'FUTURE_STATUS', startTime: null, endTime: null }),
      run({ id: 'damaged-terminal', startTime: '2026-12-07T01:00:01Z', endTime: null })
    ]))
    await render()
    const rows = wrapper.findAll('tbody tr')
    expect(rows[0].get('.monitor-duration').text()).toBe('00:00:00')
    expect(rows[0].findAll('td')[3].text()).toBe('0')
    expect(rows[1].get('.monitor-duration').text()).toBe('145:01:02')
    expect(rows[2].get('.monitor-duration').text()).toBe('—')
    expect(rows[3].text()).toContain('FUTURE_STATUS')
    expect(rows[4].get('.monitor-duration').text()).toBe('—')
    expect(wrapper.text()).not.toContain('Invalid Date')
  })

  it('updates active elapsed time and releases its timer when identity changes or the component unmounts', async () => {
    vi.useFakeTimers({ toFake: ['Date', 'setInterval', 'clearInterval'] })
    vi.setSystemTime(new Date('2026-12-07T01:00:03Z'))
    api.getEtlRuns.mockResolvedValue(response([run({ status: 'RUNNING', startTime: '2026-12-07T01:00:01Z', endTime: null })]))
    await render()
    expect(wrapper.get('.monitor-duration').text()).toBe('00:00:02')
    await vi.advanceTimersByTimeAsync(3000)
    expect(wrapper.get('.monitor-duration').text()).toBe('00:00:05')
    api.user.isIdentityReady = false
    await nextTick()
    expect(vi.getTimerCount()).toBe(0)
    api.user.isIdentityReady = true
    await flushPromises()
    expect(vi.getTimerCount()).toBe(1)
    wrapper.unmount()
    wrapper = null
    expect(vi.getTimerCount()).toBe(0)
  })

  it('ignores a pending response after unmount and removes its storage listener', async () => {
    const pending = deferred()
    api.getEtlRuns.mockReturnValueOnce(pending.promise)
    await render()
    const removeListener = vi.spyOn(window, 'removeEventListener')
    wrapper.unmount()
    wrapper = null
    expect(removeListener.mock.calls.some(([name]) => name === 'storage')).toBe(true)
    pending.resolve(response([run({ flowName: 'Unmounted response' })]))
    await flushPromises()
    expect(document.body.textContent).not.toContain('Unmounted response')
    window.dispatchEvent(new StorageEvent('storage', { key: 'token' }))
    expect(api.getEtlRuns).toHaveBeenCalledTimes(1)
  })
})

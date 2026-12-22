import { captureAiPage, connectAiAssistant, sameAiPage } from '@/components/ai/aiBridge'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { nextTick, reactive } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import { createMemoryHistory, createRouter } from 'vue-router'
import ElementPlus from 'element-plus'
import RunMonitor from './RunMonitor.vue'
import zh from '@/i18n/locales/zh-CN'
import en from '@/i18n/locales/en-US'

const api = vi.hoisted(() => ({ getEtlRuns: vi.fn(), getEtlRun: vi.fn(), cancelEtlRun: vi.fn(), user: null }))
vi.mock('@/api/etl', () => ({ getEtlRuns: api.getEtlRuns, getEtlRun: api.getEtlRun, cancelEtlRun: api.cancelEtlRun }))
vi.mock('@/stores/user', () => ({ useUserStore: () => api.user }))

const flowId = 'f0b9850b-1101-435d-8cd2-94e7ca0bfe01'
const runId = '0d161abc-6641-452f-9f7b-fc62ed84ee39'
const run = (overrides = {}) => ({
  id: runId, flowId, flowName: 'Orders export', versionId: 'v3', versionNo: 3, executionGeneration: 1, createBy: 7, status: 'SUCCEEDED',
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
  api.getEtlRun.mockReset().mockImplementation(async id => run({ id, status: 'CANCELLED' }))
  api.cancelEtlRun.mockReset().mockImplementation(async id => run({ id, status: 'CANCEL_REQUESTED' }))
  api.getEtlRuns.mockResolvedValue(response([run()]))
  localStorage.clear()
  localStorage.setItem('token', 'session-A')
  api.user = reactive({
    token: 'session-A', sessionRevision: 1, userInfo: { id: 7 }, userRole: 'DBA', isIdentityReady: true,
    get canOperate() { return this.isIdentityReady && ['ADMIN', 'DBA'].includes(this.userRole) }
  })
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

it.each([[0, '0 runs'], [1, '1 run'], [2, '2 runs']])('uses the English run count for %i results', async (total, label) => {
  api.getEtlRuns.mockResolvedValue(response(Array.from({ length: total }, (_, i) => run({ id: `run-${i}` }))))
  await render('en-US')
  expect(wrapper.get('.monitor-pagination > span').text()).toBe(label)
  i18n.global.locale.value = 'zh-CN'
  await nextTick()
  expect(wrapper.get('.monitor-pagination > span').text()).toBe(`共 ${total} 次运行`)
})

describe('page-scoped cancellation', () => {
  const active = (id, status = 'RUNNING') => run({ id, status, endTime: null })
  const runtimeUnavailable = { code: 503, messageKey: 'etl.error.ETL_RUNTIME_UNAVAILABLE', message: 'ETL 运行环境当前不可用。' }
  const bar = '[data-testid="run-batch-bar"]'
  const action = '[data-testid="run-batch-cancel-btn"]'
  const confirm = '[data-testid="run-batch-confirm"]'
  const receipt = id => wrapper.get(`[data-run-result="${id}"]`)
  const check = index => wrapper.findAll('.monitor-row-check')[index].setValue(true)
  const cancel = async () => {
    await wrapper.get(action).trigger('click')
    await wrapper.get(confirm).trigger('click')
    await flushPromises()
  }

  it('resets selection on page change, even before new rows arrive; submits only page two', async () => {
    const second = deferred()
    api.getEtlRuns.mockResolvedValueOnce(response([active('A')], { total: 21 })).mockReturnValueOnce(second.promise)
    await render()
    await check(0)
    expect(wrapper.get(bar).text()).toContain('1')
    await openPage(2)
    expect(wrapper.find(bar).exists()).toBe(false)
    second.resolve(response([active('B', 'QUEUED')], { page: 2, total: 21 }))
    await flushPromises()
    await check(0)
    expect(wrapper.get(bar).text()).toContain(i18n.global.t('dfMonitor.selected', { count: 1 }))
    api.getEtlRuns.mockResolvedValue(response([], { page: 2, total: 21 }))
    await cancel()
    expect(api.cancelEtlRun.mock.calls).toEqual([['B']])
    expect(receipt('B').text()).toContain(zh.jobs.status.CANCELLED)
    expect(wrapper.find(bar).exists()).toBe(false)
  })

  it('clears selection on filter, refresh and identity changes even if the same ID reappears', async () => {
    api.getEtlRuns.mockResolvedValue(response([active('A')]))
    await render()
    for (const change of [() => search('Orders'), () => wrapper.get('#monitor-status').setValue('RUNNING'),
      refresh, () => { api.user.sessionRevision++ }, () => { api.user.userInfo.id++ }]) {
      await check(0)
      expect(wrapper.find(bar).exists()).toBe(true)
      await change()
      await flushPromises()
      expect(wrapper.find(bar).exists()).toBe(false)
      expect(wrapper.get('.monitor-row-check').element.checked).toBe(false)
    }
    await check(0)
    api.user.userRole = 'VIEWER'
    await flushPromises()
    expect(wrapper.find(bar).exists()).toBe(false)
    expect(wrapper.find('.monitor-row-check').exists()).toBe(false)
    expect(api.cancelEtlRun).not.toHaveBeenCalled()
  })

  it('names rows by full ID in both languages and returns focus on Escape without writing', async () => {
    const ids = ['abcdefgh-1-12345678', 'abcdefgh-2-12345678']
    api.getEtlRuns.mockResolvedValue(response(ids.map(id => active(id))))
    await render()
    for (const locale of ['zh-CN', 'en-US']) {
      i18n.global.locale.value = locale
      await nextTick()
      const labels = wrapper.findAll('.monitor-row-check').map(input => input.attributes('aria-label'))
      expect(labels).toEqual(ids.map(id => i18n.global.t('dfMonitor.select', { name: 'Orders export', id })))
      ids.forEach((id, index) => expect(labels[index]).toContain(id))
    }
    await check(0)
    await check(1)
    expect(wrapper.get(bar).text()).toContain('2')
    await wrapper.get(action).trigger('click')
    await nextTick()
    expect(document.activeElement).toBe(wrapper.get(confirm).element)
    await wrapper.get(confirm).trigger('keydown', { key: 'Escape' })
    await nextTick()
    expect(document.activeElement).toBe(wrapper.get(action).element)
    expect(api.cancelEtlRun).not.toHaveBeenCalled()
    await wrapper.get(action).trigger('click')
    await wrapper.findAll('.monitor-row-check')[1].setValue(false)
    expect(wrapper.find(confirm).exists()).toBe(false)
  })

  it('distinguishes request responses from refreshed outcomes even when filtering removes all rows', async () => {
    api.getEtlRuns.mockResolvedValueOnce(response([active('A'), active('B', 'STARTING'), active('C')])).mockResolvedValue(response())
    api.cancelEtlRun.mockResolvedValueOnce(run({ id: 'A', status: 'SUCCEEDED' }))
    api.getEtlRun.mockResolvedValueOnce(run({ id: 'A', status: 'SUCCEEDED' }))
      .mockResolvedValueOnce(active('B', 'CANCEL_REQUESTED')).mockResolvedValueOnce(run({ id: 'C', status: 'FAILED' }))
    await render()
    for (let i = 0; i < 3; i++) await check(i)
    await cancel()
    expect(api.cancelEtlRun.mock.calls).toEqual([['A'], ['B'], ['C']])
    expect(api.getEtlRun.mock.calls).toEqual([['A'], ['B'], ['C']])
    expect(receipt('A').get('.request-result').text()).toContain(zh.jobs.status.SUCCEEDED)
    expect(receipt('C').get('.request-result').text()).toContain(zh.jobs.status.CANCEL_REQUESTED)
    expect(receipt('A').get('.run-outcome').text()).toContain(zh.jobs.status.SUCCEEDED)
    expect(receipt('B').text()).toContain(zh.dfMonitor.wait)
    expect(receipt('C').get('.run-outcome').text()).toContain(zh.jobs.status.FAILED)
    expect(wrapper.findAll('.run-outcome .el-tag').map(tag => tag.text())).toEqual([
      zh.jobs.status.SUCCEEDED, zh.jobs.status.CANCEL_REQUESTED, zh.jobs.status.FAILED
    ])
    expect(wrapper.find('.retry-cancel').exists()).toBe(false)
    await refresh()
    expect(receipt('B').get('.run-outcome').text()).toContain(zh.jobs.status.CANCELLED)
    expect(receipt('B').text()).not.toContain(zh.dfMonitor.wait)
    expect(api.cancelEtlRun).toHaveBeenCalledTimes(3)
  })

  it.each([
    ['COMMITTING', 'wait'], ['COMMIT_OUTCOME_UNKNOWN', 'review'], ['PARTIALLY_COMMITTED', 'review'], ['RUNNING', 'conflict']
  ])('refreshes after a 409 and does not retry %s', async (status, hint) => {
    api.getEtlRuns.mockResolvedValueOnce(response([active('A')])).mockResolvedValue(response([active('A', status)]))
    api.cancelEtlRun.mockRejectedValueOnce(status === 'COMMITTING' ? { payload: { code: 409 } } : { response: { status: 409 } })
    api.getEtlRun.mockResolvedValueOnce(active('A', status))
    await render()
    await check(0)
    await cancel()
    expect(api.getEtlRun).toHaveBeenCalledWith('A')
    expect(receipt('A').get('.request-result').text()).toContain('409')
    expect(receipt('A').get('.run-outcome').text()).toContain(zh.jobs.status[status])
    expect(receipt('A').text()).toContain(zh.dfMonitor[hint])
    expect(wrapper.find('.retry-cancel').exists()).toBe(false)
    expect(wrapper.get('.monitor-row-check').element.disabled).toBe(true)
    expect(api.cancelEtlRun.mock.calls).toEqual([['A']])
    i18n.global.locale.value = 'en-US'
    await nextTick()
    expect(receipt('A').text()).toContain(en.dfMonitor[hint])
    if (hint === 'review') expect(receipt('A').get('.monitor-review').attributes('href')).toBe(`/jobs/${flowId}?tab=runs&run=A`)
  })

  it('continues after failures but retries only the explicitly chosen recoverable item', async () => {
    const rows = ['A', 'B', 'C', 'D', 'E'].map(id => active(id))
    api.getEtlRuns.mockResolvedValueOnce(response(rows)).mockResolvedValue(response())
    api.cancelEtlRun.mockRejectedValueOnce({ response: { status: 403 } }).mockRejectedValueOnce({ payload: runtimeUnavailable })
      .mockRejectedValueOnce({ code: 'ERR_NETWORK' }).mockRejectedValueOnce({ code: 'ECONNABORTED' })
    api.getEtlRun.mockImplementation(async id => ['D', 'E'].includes(id) ? run({ id, status: 'CANCELLED' }) : active(id))
    await render('en-US')
    for (let i = 0; i < rows.length; i++) await check(i)
    await cancel()
    expect(api.cancelEtlRun.mock.calls).toEqual(rows.map(row => [row.id]))
    expect(receipt('A').text()).toContain(en.http.forbidden)
    expect(receipt('B').text()).toContain('503')
    expect(wrapper.findAll('.retry-cancel')).toHaveLength(2)
    expect(receipt('C').get('.retry-cancel').attributes('aria-label')).toContain('C')
    expect(receipt('D').get('.run-outcome').text()).toContain(en.jobs.status.CANCELLED)
    await receipt('B').get('.retry-cancel').trigger('click')
    await flushPromises()
    expect(api.cancelEtlRun.mock.calls).toEqual([['A'], ['B'], ['C'], ['D'], ['E'], ['B']])
    expect(receipt('B').find('.retry-cancel').exists()).toBe(false)
    expect(receipt('C').find('.retry-cancel').exists()).toBe(true)
  })

  it('rechecks immediately before retry and suppresses a second write when status changed', async () => {
    api.getEtlRuns.mockResolvedValue(response([active('A')]))
    api.cancelEtlRun.mockRejectedValueOnce({ response: { status: 503, data: runtimeUnavailable } })
    api.getEtlRun.mockResolvedValueOnce(active('A')).mockResolvedValue(active('A', 'COMMITTING'))
    await render()
    await check(0)
    await cancel()
    await receipt('A').get('.retry-cancel').trigger('click')
    await flushPromises()
    expect(api.cancelEtlRun).toHaveBeenCalledTimes(1)
    expect(receipt('A').text()).toContain(zh.dfMonitor.wait)
    expect(wrapper.find('.retry-cancel').exists()).toBe(false)
  })

  it.each([null, { id: 'other' }, { flowId: 'other' }, { executionGeneration: 2 }, { status: 'FUTURE' }])(
    'never retries on failed or mismatched refresh: %j', async mismatch => {
      api.getEtlRuns.mockResolvedValueOnce(response([active('A')])).mockRejectedValue(new Error('list failed'))
      api.cancelEtlRun.mockRejectedValueOnce({ payload: runtimeUnavailable })
      if (mismatch) api.getEtlRun.mockResolvedValueOnce({ ...active('A'), ...mismatch })
      else api.getEtlRun.mockRejectedValueOnce(new Error('detail failed'))
      await render()
      await check(0)
      await cancel()
      expect(receipt('A').text()).toContain('503')
      expect(receipt('A').text()).toContain(zh.dfMonitor.unverified)
      expect(wrapper.get('[role="alert"]').text()).toContain('list failed')
      expect(wrapper.find('.retry-cancel').exists()).toBe(false)
      expect(api.cancelEtlRun).toHaveBeenCalledTimes(1)
    })

  it('shows sending, verifying and unknown separately, then checks again without a second POST', async () => {
    const post = deferred()
    const detail = deferred()
    api.getEtlRuns.mockResolvedValueOnce(response([active('A')])).mockResolvedValue(response())
    api.cancelEtlRun.mockReturnValueOnce(post.promise)
    api.getEtlRun.mockReturnValueOnce(detail.promise)
    await render()
    await check(0)
    await cancel()
    expect(receipt('A').text()).toContain(zh.dfMonitor.sending)
    expect(document.activeElement).toBe(wrapper.get('#monitor-results-title').element)
    expect(wrapper.get('#monitor-status').element.disabled).toBe(true)
    expect(wrapper.get('.monitor-row-check').element.disabled).toBe(true)
    post.reject({ code: 'ECONNABORTED' })
    await flushPromises()
    expect(receipt('A').text()).toContain(zh.dfMonitor.uncertain)
    expect(receipt('A').text()).toContain(zh.dfMonitor.checking)
    expect(receipt('A').find('.retry-cancel').exists()).toBe(false)
    detail.reject({ code: 403 })
    await flushPromises()
    expect(receipt('A').get('.run-outcome').text()).toContain(zh.http.forbidden)
    expect(receipt('A').get('.run-outcome').text()).toContain(zh.dfMonitor.unverified)
    expect(wrapper.get('#monitor-status').element.disabled).toBe(false)
    await refresh()
    expect(receipt('A').get('.run-outcome').text()).toContain(zh.jobs.status.CANCELLED)
    expect(api.cancelEtlRun.mock.calls).toEqual([['A']])
  })

  it('does not offer retry when the later page already reports a terminal or manual outcome', async () => {
    api.getEtlRuns.mockResolvedValueOnce(response([active('A'), active('B')]))
      .mockResolvedValue(response([run({ id: 'A', status: 'FAILED' }), run({ id: 'B', status: 'PARTIALLY_COMMITTED' })]))
    api.cancelEtlRun.mockRejectedValue({ payload: runtimeUnavailable })
    api.getEtlRun.mockImplementation(async id => active(id))
    await render()
    await check(0)
    await check(1)
    await cancel()
    expect(receipt('A').get('.run-outcome').text()).toContain(zh.jobs.status.FAILED)
    expect(receipt('B').text()).toContain(zh.dfMonitor.review)
    expect(receipt('B').get('.run-outcome').text()).toContain(zh.dfMonitor.final)
    expect(wrapper.find('.retry-cancel').exists()).toBe(false)
    await refresh()
    expect(api.getEtlRun).toHaveBeenCalledTimes(2)
    expect(receipt('B').text()).toContain(zh.jobs.status.PARTIALLY_COMMITTED)
  })

  it.each([
    ['HTTP zh-CN', { response: { status: 503, data: {
      code: 503, messageKey: 'etl.error.ETL_SNAPSHOT_CORRUPT', message: '已发布的运行上下文无效，已拒绝访问。'
    } } }, false],
    ['payload en-US', { payload: {
      code: 503, messageKey: 'etl.error.ETL_SNAPSHOT_CORRUPT', message: 'The published run context is invalid. Access was refused.'
    } }, false],
    ['structured key over fallback text', { response: { status: 503, data: {
      messageKey: 'etl.error.ETL_SNAPSHOT_CORRUPT', message: 'ETL_RUNTIME_UNAVAILABLE'
    } } }, false],
    ['unrecognized key', { payload: { code: 503, messageKey: 'etl.error.ETL_FUTURE_FAILURE' } }, false],
    ['missing diagnostic', { code: 503 }, false],
    ['HTTP runtime unavailable', { response: { status: 503, data: runtimeUnavailable } }, true],
    ['payload runtime unavailable', { payload: { ...runtimeUnavailable, message: 'The ETL runtime is currently unavailable.' } }, true],
    ['legacy raw store code', { code: 503, message: 'ETL_STORE_UNAVAILABLE' }, true]
  ])('classifies cancellation 503 by stable diagnostic: %s', async (_scenario, failure, retryable) => {
    api.getEtlRuns.mockResolvedValue(response([active('A')]))
    api.cancelEtlRun.mockRejectedValueOnce(failure)
    api.getEtlRun.mockResolvedValue(active('A'))
    await render()
    await check(0)
    await cancel()
    expect(receipt('A').get('.request-result').text()).toContain('503')
    expect(receipt('A').get('.run-outcome').text()).toContain(zh.jobs.status.RUNNING)
    expect(api.cancelEtlRun.mock.calls).toEqual([['A']])
    expect(receipt('A').find('.retry-cancel').exists()).toBe(retryable)
    if (retryable) {
      await receipt('A').get('.retry-cancel').trigger('click')
      await flushPromises()
      expect(api.cancelEtlRun.mock.calls).toEqual([['A'], ['A']])
    } else {
      await refresh()
      expect(wrapper.find('.retry-cancel').exists()).toBe(false)
      expect(wrapper.get('.monitor-row-check').element.disabled).toBe(true)
      expect(api.cancelEtlRun.mock.calls).toEqual([['A']])
    }
  })

  it('recognizes a claimed queued run and never retries a non-transient 503', async () => {
    api.getEtlRuns.mockResolvedValueOnce(response([active('A', 'QUEUED')])).mockResolvedValue(response())
    api.cancelEtlRun.mockRejectedValue({ response: { status: 503, data: { message: 'ETL_SNAPSHOT_CORRUPT' } } })
    api.getEtlRun.mockResolvedValueOnce(run({ id: 'A', status: 'RUNNING', executionGeneration: 2 }))
    await render()
    await check(0)
    await cancel()
    expect(receipt('A').get('.run-outcome').text()).toContain(zh.jobs.status.RUNNING)
    expect(wrapper.find('.retry-cancel').exists()).toBe(false)
  })

  it('removes even final receipts on refresh if storage changes before the store observer', async () => {
    api.getEtlRuns.mockResolvedValueOnce(response([active('A')]))
    await render()
    await check(0)
    await cancel()
    expect(receipt('A').text()).toContain(zh.jobs.status.CANCELLED)
    localStorage.setItem('token', 'session-B')
    await refresh()
    expect(wrapper.find('[data-run-result]').exists()).toBe(false)
    expect(api.getEtlRuns).toHaveBeenCalledTimes(2)
  })

  it('removes retry permission if the operator changes during the last read before dispatch', async () => {
    const pending = deferred()
    api.getEtlRuns.mockResolvedValueOnce(response([active('A')]))
    api.cancelEtlRun.mockRejectedValueOnce({ code: 'ERR_NETWORK' })
    api.getEtlRun.mockResolvedValueOnce(active('A')).mockReturnValueOnce(pending.promise)
    await render()
    await check(0)
    await cancel()
    await receipt('A').get('.retry-cancel').trigger('click')
    await flushPromises()
    expect(api.getEtlRun).toHaveBeenCalledTimes(2)
    api.user.userRole = 'VIEWER'
    pending.resolve(active('A'))
    await flushPromises()
    expect(wrapper.find('[data-run-result]').exists()).toBe(false)
    expect(api.cancelEtlRun.mock.calls).toEqual([['A']])
  })

  it.each(['session', 'storage', 'unmount'])('stops queued writes and discards old receipts after %s changes', async change => {
    const pending = deferred()
    api.getEtlRuns.mockResolvedValueOnce(response([active('A'), active('B')]))
    api.cancelEtlRun.mockReturnValueOnce(pending.promise)
    await render()
    await check(0)
    await check(1)
    await cancel()
    expect(api.cancelEtlRun.mock.calls).toEqual([['A']])
    if (change === 'session') api.user.sessionRevision++
    if (change === 'storage') {
      localStorage.setItem('token', 'session-B')
      window.dispatchEvent(new StorageEvent('storage', { key: 'token' }))
    }
    if (change === 'unmount') {
      wrapper.unmount()
      wrapper = null
    }
    pending.resolve(active('A', 'CANCEL_REQUESTED'))
    await flushPromises()
    expect(api.cancelEtlRun.mock.calls).toEqual([['A']])
    expect(api.getEtlRun).not.toHaveBeenCalled()
    expect(document.querySelector('[data-run-result]')).toBeNull()
    expect(document.querySelector(bar)).toBeNull()
  })
})

describe('global ETL run monitor', () => {
  it('loads global metadata for a VIEWER and creates a real link to the selected run', async () => {
    api.user.userRole = 'VIEWER'
    await render()
    expect(api.getEtlRuns).toHaveBeenCalledWith({ page: 1, pageSize: 20 })
    expect(wrapper.find('.monitor-row-check').exists()).toBe(false)
    const row = wrapper.get('tbody tr')
    expect(row.text()).toContain('Orders export')
    expect(row.text()).toContain('v3')
    expect(row.text()).toContain('7')
    expect(row.text()).toContain('00:01:01')
    expect(row.get('code').text()).toBe(runId)
    expect(row.get('code').attributes('title')).toBeUndefined()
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

  it('offers exactly the backend ten statuses and localizes warning states in both languages', async () => {
    const statuses = ['QUEUED', 'STARTING', 'RUNNING', 'COMMITTING', 'CANCEL_REQUESTED', 'SUCCEEDED', 'FAILED', 'CANCELLED', 'COMMIT_OUTCOME_UNKNOWN', 'PARTIALLY_COMMITTED']
    api.getEtlRuns.mockResolvedValue(response(statuses.map((status, index) => run({ id: `${runId}-${index}`, status }))))
    await render()
    expect(wrapper.findAll('#monitor-status option').map(option => option.element.value)).toEqual(['', ...statuses])
    for (const status of statuses) expect(wrapper.get('tbody').text()).toContain(zh.jobs.status[status])
    const uncertain = wrapper.findAll('tbody tr').at(-2)
    expect(uncertain.get('.el-tag').classes()).toContain('el-tag--warning')
    const partial = wrapper.findAll('tbody tr').at(-1)
    expect(partial.get('.el-tag').classes()).toContain('el-tag--warning')
    expect(partial.get('.monitor-review').text()).toContain(zh.dfMonitor.review)
    expect(partial.get('.monitor-run-id').text()).toBe(`${runId}-9`)
    expect(uncertain.get('.monitor-run-id').text()).toBe(`${runId}-8`)
    expect(partial.get('.monitor-review').text()).toMatch(/DBA.*逐个目标/)
    expect(partial.get('.monitor-review').attributes('href')).toBe(`/jobs/${flowId}?tab=runs&run=${runId}-9`)
    expect(wrapper.findAll('.monitor-row-check').map(input => input.element.disabled)).toEqual([
      false, false, false, true, true, true, true, true, true, true
    ])
    i18n.global.locale.value = 'en-US'
    await nextTick()
    expect(wrapper.get('h1').text()).toBe(en.operations.title)
    for (const status of statuses) expect(wrapper.get('tbody').text()).toContain(en.jobs.status[status])
    expect(wrapper.get('[role="search"]').attributes('aria-label')).toBe(en.operations.filters)
    expect(partial.get('.monitor-review').text()).toContain(en.dfMonitor.review)
    await wrapper.get('#monitor-status').setValue('PARTIALLY_COMMITTED')
    await flushPromises()
    expect(api.getEtlRuns).toHaveBeenLastCalledWith({ page: 1, pageSize: 20, status: 'PARTIALLY_COMMITTED' })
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
    ['wrong page size', { pageSize: 10 }],
    ['a blank run id', { records: [run({ id: '' })] }],
    ['duplicate run ids', { records: [run(), run()] }]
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

describe('AI business bridge', () => {
  it('selects the exact run generation independently of cancellation, then clears on refresh', async () => {
    const launch = vi.fn(() => true)
    const disconnect = connectAiAssistant(launch)
    try {
      await render()
      const route = { name: 'RunMonitor' }
      expect(captureAiPage(route).refs).toEqual({})
      await wrapper.get('[data-testid="ai-diagnose-run"]').trigger('click')
      expect(launch).toHaveBeenCalledWith('DIAGNOSE')
      const selected = captureAiPage(route)
      expect(selected.refs).toEqual({ runId, flowId, generation: 1 })
      expect(selected.handle.provider.apply).toBeUndefined()
      expect(api.cancelEtlRun).not.toHaveBeenCalled()
      await refresh()
      expect(sameAiPage(selected, route)).toBe(false)
      expect(captureAiPage(route).refs).toEqual({})
    } finally { disconnect() }
  })
})

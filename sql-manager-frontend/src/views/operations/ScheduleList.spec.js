import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { reactive } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import { createMemoryHistory, createRouter } from 'vue-router'
import ElementPlus from 'element-plus'
import ScheduleList from './ScheduleList.vue'
import zh from '@/i18n/locales/zh-CN'
import en from '@/i18n/locales/en-US'

const api = vi.hoisted(() => ({
  getSchedules: vi.fn(),
  createSchedule: vi.fn(),
  enableSchedule: vi.fn(),
  disableSchedule: vi.fn(),
  getScheduleDependencies: vi.fn(),
  request: vi.fn(),
  replaceScheduleDependencies: vi.fn(),
  backfillSchedule: vi.fn(),
  getFlows: vi.fn(),
  getFlowVersions: vi.fn(),
  user: null
}))
vi.mock('@/api/schedule', () => ({
  getSchedules: api.getSchedules,
  createSchedule: api.createSchedule,
  enableSchedule: api.enableSchedule,
  disableSchedule: api.disableSchedule,
  getScheduleDependencies: api.getScheduleDependencies,
  replaceScheduleDependencies: api.replaceScheduleDependencies,
  backfillSchedule: api.backfillSchedule
}))
vi.mock('@/utils/request', () => ({ default: api.request }))
vi.mock('@/api/etl', () => ({
  getFlows: api.getFlows,
  getFlowVersions: api.getFlowVersions
}))
vi.mock('@/stores/user', () => ({ useUserStore: () => api.user }))

const schedule = (overrides = {}) => ({
  id: '30000000-0000-0000-0000-000000000001',
  name: 'Daily orders',
  flowId: '10000000-0000-0000-0000-000000000001',
  flowName: 'Orders export',
  versionId: '20000000-0000-0000-0000-000000000001',
  versionNo: 3,
  cronExpr: '0 0 2 * * *',
  timezone: 'Asia/Shanghai',
  enabled: true,
  misfirePolicy: 'SKIP',
  overlapPolicy: 'SKIP',
  updateTime: '2026-12-10T09:00:00Z',
  ...overrides
})
const snapshot = (overrides = {}) => ({
  scheduleId: schedule().id,
  enabled: true,
  upstream: [],
  dependencyVersion: 'V'.repeat(43),
  impact: { ordinary: 40, paused: 23, frozen: 2, releaseLimit: 20 },
  ...overrides
})
const response = (records = [], overrides = {}) => ({ page: 1, pageSize: 20, total: records.length, records, ...overrides })
let wrapper

async function render(locale = 'zh-CN') {
  const i18n = createI18n({ legacy: false, locale, messages: { 'zh-CN': zh, 'en-US': en } })
  const router = createRouter({ history: createMemoryHistory(), routes: [{ path: '/operations/schedules', component: { template: '<div />' } }] })
  await router.push('/operations/schedules')
  await router.isReady()
  wrapper = mount(ScheduleList, { attachTo: document.body, global: { plugins: [i18n, router, ElementPlus] } })
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  api.getSchedules.mockReset()
  api.createSchedule.mockReset()
  api.enableSchedule.mockReset()
  api.disableSchedule.mockReset()
  api.getSchedules.mockResolvedValue(response([schedule()]))
  api.createSchedule.mockResolvedValue(schedule())
  api.enableSchedule.mockResolvedValue(schedule())
  api.disableSchedule.mockResolvedValue(schedule({ enabled: false }))
  api.request.mockReset()
  api.getScheduleDependencies.mockReset().mockResolvedValue(snapshot())
  api.replaceScheduleDependencies.mockResolvedValue({ upstream: [] })
  api.backfillSchedule.mockResolvedValue({ dryRun: true, considered: 2, wouldCreate: 2, created: 0, existing: 0, skippedGap: 0, slots: [] })
  api.getFlows.mockResolvedValue({ records: [] })
  api.getFlowVersions.mockResolvedValue({ records: [] })
  localStorage.clear()
  localStorage.setItem('token', 'session-A')
  api.user = reactive({ token: 'session-A', sessionRevision: 1, userInfo: { id: 7 }, userRole: 'DBA', isIdentityReady: true, canOperate: true })
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} })
  vi.stubGlobal('matchMedia', () => ({ matches: false, addEventListener: vi.fn(), removeEventListener: vi.fn() }))
})

afterEach(() => {
  wrapper?.unmount()
  wrapper = null
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
  document.body.innerHTML = ''
})

describe('ETL schedule list', () => {
  it('loads schedules for an operator and renders fixed version and policies', async () => {
    await render()
    expect(api.getSchedules).toHaveBeenCalledWith({ page: 1, pageSize: 20 })
    const text = wrapper.get('.el-table').text()
    expect(text).toContain('Daily orders')
    expect(text).toContain('Orders export')
    expect(text).toContain('v3')
    expect(text).toContain('0 0 2 * * *')
    expect(text).toContain(zh.schedules.policies.SKIP)
  })

  it('creates a schedule with parsed JSON parameters from the dialog', async () => {
    await render()
    await wrapper.get('.schedule-actions button:last-child').trigger('click')
    await flushPromises()
    const inputs = wrapper.findAll('.el-dialog input')
    await inputs[0].setValue('Nightly orders')
    await inputs[1].setValue('10000000-0000-0000-0000-000000000001')
    await inputs[2].setValue('20000000-0000-0000-0000-000000000001')
    await wrapper.get('.el-dialog textarea').setValue('{"window":"2026-12-01"}')
    const dialogButtons = wrapper.findAll('.el-dialog__footer button')
    await dialogButtons.at(-1).trigger('click')
    await flushPromises()
    expect(api.createSchedule).toHaveBeenCalledWith(expect.objectContaining({
      name: 'Nightly orders',
      flowId: '10000000-0000-0000-0000-000000000001',
      versionId: '20000000-0000-0000-0000-000000000001',
      parameters: { window: '2026-12-01' }
    }))
    expect(api.createSchedule.mock.calls[0][0].retryPolicy).toEqual({ maxRetries: 0 })
    expect(api.getSchedules).toHaveBeenCalledTimes(2)
  })

  it('submits admission retries independently of a business parameter named retryPolicy', async () => {
    await render()
    await wrapper.get('.schedule-actions button:last-child').trigger('click')
    await flushPromises()
    const inputs = wrapper.findAll('.el-dialog input')
    await inputs[0].setValue('Nightly orders')
    await inputs[1].setValue(schedule().flowId)
    await inputs[2].setValue(schedule().versionId)
    await wrapper.findAll('.el-dialog .el-input-number input').at(-1).setValue('2')
    await wrapper.get('.el-dialog textarea').setValue('[]')
    await wrapper.findAll('.el-dialog__footer button').at(-1).trigger('click')
    await flushPromises()
    expect(api.createSchedule).not.toHaveBeenCalled()
    expect(wrapper.get('.el-dialog').text()).toContain(zh.schedules.invalidParameters)
    await wrapper.get('.el-dialog textarea').setValue('{"retryPolicy":"shipping"}')
    await wrapper.findAll('.el-dialog__footer button').at(-1).trigger('click')
    await flushPromises()
    expect(api.createSchedule).toHaveBeenCalledWith(expect.objectContaining({
      parameters: { retryPolicy: 'shipping' },
      retryPolicy: { maxRetries: 2, backoffMode: 'EXPONENTIAL', initialDelayMs: 5000, maxDelayMs: 300000 }
    }))
  })

  it('detaches a version when the flow changes and ignores a delayed previous selection', async () => {
    let finish
    api.getFlowVersions.mockResolvedValueOnce({ records: [{ id: 'old', versionNo: 1 }] })
      .mockReturnValueOnce(new Promise(resolve => { finish = resolve }))
      .mockResolvedValueOnce({ records: [{ id: 'new', versionNo: 2 }] })
    await render()
    await wrapper.get('.schedule-actions button:last-child').trigger('click')
    await flushPromises()
    const flow = wrapper.get('input[list="schedule-flow-options"]')
    const version = wrapper.get('input[list="schedule-version-options"]')
    await flow.setValue('first')
    await flushPromises()
    expect(version.element.value).toBe('old')
    await flow.setValue('second')
    await flushPromises()
    expect(version.element.value).toBe('')
    await flow.setValue('third')
    await flushPromises()
    expect(version.element.value).toBe('new')
    finish({ records: [{ id: 'stale', versionNo: 4 }] })
    await flushPromises()
    expect(wrapper.get('#schedule-version-options option').element.value).toBe('new')
    expect(version.element.value).toBe('new')
    await flow.setValue('')
    expect(version.element.value).toBe('')
  })

  it('refreshes version candidates on reopening while a prior lookup is pending', async () => {
    let finish
    api.getFlowVersions.mockReturnValueOnce(new Promise(resolve => { finish = resolve }))
      .mockResolvedValueOnce({ records: [{ id: 'current', versionNo: 3 }] })
    await render()
    const open = () => wrapper.get('.schedule-actions button:last-child').trigger('click')
    await open()
    await flushPromises()
    await wrapper.get('input[list="schedule-flow-options"]').setValue('A')
    await flushPromises()
    await wrapper.get('.el-dialog__footer button').trigger('click')
    await flushPromises()
    await open()
    await flushPromises()
    finish({ records: [{ id: 'obsolete', versionNo: 2 }] })
    await flushPromises()
    expect(wrapper.get('input[list="schedule-version-options"]').element.value).toBe('current')
    expect(wrapper.get('#schedule-version-options option').element.value).toBe('current')
  })

  it('reconciles partial batch changes and identifies the unattempted items', async () => {
    const items = ['one', 'two', 'three'].map(id => schedule({ id, name: id }))
    api.getSchedules.mockResolvedValueOnce(response(items)).mockResolvedValueOnce(response([schedule({ id: 'one', enabled: false }), ...items.slice(1)]))
    api.disableSchedule.mockResolvedValueOnce({}).mockRejectedValueOnce(new Error('conflict'))
    await render()
    wrapper.getComponent({ name: 'ElTable' }).vm.$emit('selection-change', items)
    await flushPromises()
    await wrapper.get('[data-testid="schedule-batch-disable-btn"]').trigger('click')
    await flushPromises()
    expect(api.disableSchedule.mock.calls).toEqual([['one'], ['two']])
    expect(api.getSchedules).toHaveBeenCalledTimes(2)
    expect(wrapper.get('[role="alert"]').text()).toContain('已完成 1')
    expect(wrapper.get('[role="alert"]').text()).toContain('未尝试 1')
    expect(wrapper.get('[role="alert"]').text()).toContain('two')
    expect(wrapper.find('[data-testid="schedule-batch-bar"]').exists()).toBe(false)
  })

  it('toggles a schedule through the dedicated enable endpoint', async () => {
    await render()
    await wrapper.get('.el-table__body .el-button').trigger('click')
    await flushPromises()
    expect(api.disableSchedule).toHaveBeenCalledWith('30000000-0000-0000-0000-000000000001')
    expect(api.getSchedules).toHaveBeenCalledTimes(2)
  })

  it('never permits an empty replacement on a failed load, and defaults to a versioned pause', async () => {
    api.getScheduleDependencies.mockRejectedValueOnce(new Error('offline'))
    await render()
    await wrapper.get('[data-testid="schedule-deps-btn"]').trigger('click')
    await flushPromises()
    const save = () => wrapper.get('[data-testid="save-deps-btn"]')
    expect(save().element.disabled).toBe(true)
    await wrapper.get('[data-testid="reload-deps-btn"]').trigger('click')
    await flushPromises()
    expect(wrapper.get('[data-testid="deps-impact"]').text()).toContain('23')
    expect(wrapper.get('[data-testid="deps-impact"]').text()).toContain('2')
    expect(wrapper.get('input[value="PAUSE"]').element.checked).toBe(true)
    api.request.mockResolvedValue(snapshot({ decision: { action: 'PAUSE', affected: 23, paused: 23, cancelled: 0, released: 0, frozen: 2 } }))
    await save().trigger('click')
    await flushPromises()
    expect(api.request).toHaveBeenCalledWith({
      url: `/etl/schedules/${schedule().id}/dependencies`, method: 'put', silent: true,
      data: { upstreamScheduleIds: [], existingSlotAction: 'PAUSE', expectedVersion: 'V'.repeat(43) }
    })
    expect(wrapper.get('[data-testid="deps-result"]').text()).toContain('23')
  })

  it('resets consent on edits, requires a fresh preview on conflict and bounds explicit releases', async () => {
    const previous = '30000000-0000-0000-0000-000000000002'
    api.getScheduleDependencies.mockResolvedValueOnce(snapshot({ upstream: [previous] }))
    await render('en-US')
    await wrapper.get('[data-testid="schedule-deps-btn"]').trigger('click')
    await flushPromises()
    const save = () => wrapper.get('[data-testid="save-deps-btn"]')
    const release = () => wrapper.get('input[value="RELEASE"]')
    const confirm = () => wrapper.get('[data-testid="deps-confirm"]')
    await release().setValue()
    expect(save().element.disabled).toBe(true)
    await confirm().setValue(true)
    expect(save().element.disabled).toBe(false)
    await wrapper.get('.el-dialog .el-tag__close').trigger('click')
    await flushPromises()
    expect(wrapper.get('[data-testid="deps-impact"]').text()).toContain('40')
    expect(wrapper.get('input[value="PAUSE"]').element.checked).toBe(true)
    await wrapper.get('input[value="CANCEL"]').setValue()
    expect(confirm().element.checked).toBe(false)
    await confirm().setValue(true)
    api.request.mockRejectedValueOnce({ response: { status: 409 } })
    await save().trigger('click')
    await flushPromises()
    expect(api.request.mock.calls[0][0].data.existingSlotAction).toBe('CANCEL')
    expect(save().element.disabled).toBe(true)
    expect(wrapper.text()).toContain(en.dfSchedule.stale)
    api.getScheduleDependencies.mockResolvedValueOnce(snapshot({ dependencyVersion: 'A'.repeat(43) }))
    await wrapper.get('[data-testid="reload-deps-btn"]').trigger('click')
    await flushPromises()
    expect(wrapper.get('input[value="PAUSE"]').element.checked).toBe(true)
    await release().setValue()
    await confirm().setValue(true)
    api.request.mockResolvedValueOnce(snapshot({ decision: { action: 'RELEASE', affected: 23, paused: 3, cancelled: 0, released: 20, frozen: 2 } }))
    await save().trigger('click')
    await flushPromises()
    expect(api.request).toHaveBeenCalledTimes(2)
    expect(api.request.mock.calls[1][0].data).toEqual({ upstreamScheduleIds: [], existingSlotAction: 'RELEASE', expectedVersion: 'A'.repeat(43) })
    expect(wrapper.get('[data-testid="deps-result"]').text()).toContain('20')
  })

  it('blocks release while disabled and discards the dialog on an identity change', async () => {
    api.getScheduleDependencies.mockResolvedValueOnce(snapshot({ enabled: false }))
    await render()
    await wrapper.get('[data-testid="schedule-deps-btn"]').trigger('click')
    await flushPromises()
    expect(wrapper.get('input[value="RELEASE"]').element.disabled).toBe(true)
    api.user.canOperate = false
    await flushPromises()
    expect(wrapper.find('[data-testid="schedule-deps-btn"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="deps-impact"]').exists()).toBe(false)
    expect(api.request).not.toHaveBeenCalled()
  })

  it('does not load before identity readiness and shows the localized title in English', async () => {
    api.user.isIdentityReady = false
    await render('en-US')
    expect(api.getSchedules).not.toHaveBeenCalled()
    expect(wrapper.get('h1').text()).toBe(en.schedules.title)
  })
})

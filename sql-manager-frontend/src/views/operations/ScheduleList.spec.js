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
  replaceScheduleDependencies: vi.fn(),
  backfillSchedule: vi.fn(),
  getEtlFlows: vi.fn(),
  getEtlFlowVersions: vi.fn(),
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
vi.mock('@/api/etl', () => ({
  getEtlFlows: api.getEtlFlows,
  getEtlFlowVersions: api.getEtlFlowVersions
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
  api.getScheduleDependencies.mockResolvedValue({ upstream: [] })
  api.replaceScheduleDependencies.mockResolvedValue({ upstream: [] })
  api.backfillSchedule.mockResolvedValue({ dryRun: true, considered: 2, wouldCreate: 2, created: 0, existing: 0, skippedGap: 0, slots: [] })
  api.getEtlFlows.mockResolvedValue({ records: [] })
  api.getEtlFlowVersions.mockResolvedValue({ records: [] })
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
    expect(api.getSchedules).toHaveBeenCalledTimes(2)
  })

  it('toggles a schedule through the dedicated enable endpoint', async () => {
    await render()
    await wrapper.get('.el-table__body .el-button').trigger('click')
    await flushPromises()
    expect(api.disableSchedule).toHaveBeenCalledWith('30000000-0000-0000-0000-000000000001')
    expect(api.getSchedules).toHaveBeenCalledTimes(2)
  })

  it('does not load before identity readiness and shows the localized title in English', async () => {
    api.user.isIdentityReady = false
    await render('en-US')
    expect(api.getSchedules).not.toHaveBeenCalled()
    expect(wrapper.get('h1').text()).toBe(en.schedules.title)
  })
})

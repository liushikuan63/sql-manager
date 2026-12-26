import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { reactive } from 'vue'
import ElementPlus from 'element-plus'
import i18n, { setLocale, translate } from '@/i18n'
import ValidationReport from './ValidationReport.vue'

const api = vi.hoisted(() => ({
  latest: vi.fn(), history: vi.fn(), detail: vi.fn(), start: vi.fn(), cancel: vi.fn(), repair: vi.fn(),
  repairs: vi.fn(), repairDetail: vi.fn(), preview: vi.fn(), apply: vi.fn(),
  user: { canOperate: true }, route: { params: { taskId: '11' }, query: {} }
}))
vi.mock('@/api/validation', () => ({
  getValidationReport: api.latest, getValidationReports: api.history,
  getValidationReportById: api.detail, startValidation: api.start,
  cancelValidationReport: api.cancel, repairDiff: api.repair,
  getValidationRepairs: api.repairs, getValidationRepair: api.repairDetail,
  previewValidationRepair: api.preview, applyValidationRepair: api.apply
}))
vi.mock('@/stores/user', () => ({ useUserStore: () => api.user }))
vi.mock('vue-router', () => ({ useRoute: () => api.route }))

function reportFixture(overrides = {}) {
  return {
    id: 7, reportId: 7, jobId: 7, taskId: 11, checkType: 1,
    result: 1, status: 'SUCCEEDED', srcCount: 10, destCount: 10, diffCount: 0,
    durationMs: 12, createTime: '2026-10-31 12:00:00', details: [],
    scope: {
      source: { dataSourceId: 1, dbType: 'MYSQL', schema: 'source_db', table: 'orders',
        whereCondition: 'tenant_id = 7', timeField: 'created_at', timeStart: '2026-01-01', timeEnd: '2026-02-01' },
      target: { dataSourceId: 2, dbType: 'POSTGRESQL', schema: 'target_schema', table: 'orders', mode: 'FULL_TARGET_TABLE' },
      consistency: 'LIVE_READS_NO_SHARED_SNAPSHOT', dedicatedTargetAssumption: true
    },
    coverage: { strategy: 'ROW_COUNT', sampleSize: null, sampledRows: null, detailLimit: 100, detailsTruncated: false },
    ...overrides
  }
}

function deferred() {
  let resolve
  const promise = new Promise(resolvePromise => { resolve = resolvePromise })
  return { promise, resolve }
}

let wrapper
async function renderReport(report = reportFixture()) {
  api.latest.mockResolvedValue(report)
  api.history.mockResolvedValue({ records: report ? [report] : [], total: report ? 1 : 0, current: 1, size: 20 })
  api.detail.mockResolvedValue(report)
  wrapper = mount(ValidationReport, {
    global: { plugins: [ElementPlus, i18n], mocks: { $router: { back: vi.fn() } } }
  })
  await flushPromises()
  return wrapper.vm.$.setupState
}

describe('ValidationReport asynchronous jobs and persisted scope', () => {
  beforeEach(() => {
    Object.values(api).forEach(value => value?.mockReset?.())
    api.repairs.mockResolvedValue([])
    api.user.canOperate = true
    api.route = reactive({ params: { taskId: '11' }, query: {} })
    setLocale('zh-CN')
  })
  afterEach(() => {
    wrapper?.unmount()
    wrapper = null
  })

  it.each(['QUEUED', 'RUNNING', 'CANCELLING'])('shows %s as unfinished with no valid comparison counts', async status => {
    await renderReport(reportFixture({ status, result: 0, srcCount: 99, destCount: 99, diffCount: 0 }))
    expect(wrapper.find('.el-result__title').text()).toBe(translate(`validation.jobStatus.${status.toLowerCase()}`))
    expect(wrapper.findAll('.el-descriptions__content').slice(1, 4).map(cell => cell.text()))
      .toEqual(Array(3).fill(translate('validation.undetermined')))
    expect(wrapper.find('.el-result__subtitle').text()).not.toContain(translate('validation.executionFailedHint'))
  })

  it('does not treat a nonempty unknown status as success even with result=1', async () => {
    await renderReport(reportFixture({ status: 'UNRECOGNIZED', result: 1 }))
    expect(wrapper.find('.el-result__title').text()).toBe(translate('validation.resultUnknown'))
    expect(wrapper.findAll('.el-descriptions__content').slice(1, 4).map(cell => cell.text()))
      .toEqual(Array(3).fill(translate('validation.undetermined')))
  })

  it('shows the persisted source filter and full-target/no-shared-snapshot boundary', async () => {
    await renderReport()
    expect(wrapper.text()).toContain('source_db.orders')
    expect(wrapper.text()).toContain('tenant_id = 7')
    expect(wrapper.text()).toContain('created_at')
    expect(wrapper.text()).toContain('2026-01-01')
    expect(wrapper.text()).toContain('target_schema.orders')
    expect(wrapper.text()).toContain(translate('validation.fullTargetHint'))
    expect(wrapper.text()).toContain(translate('validation.liveReadsHint'))
  })

  it('labels legacy scope unknown without discarding its successful historical counts', async () => {
    await renderReport(reportFixture({ legacy: true, scope: { consistency: 'LEGACY_UNKNOWN' } }))
    expect(wrapper.find('.el-result__title').text()).toBe(translate('validation.passed'))
    expect(wrapper.text()).toContain(translate('validation.legacyScopeHint'))
    expect(wrapper.text()).not.toContain('tenant_id = 7')
  })

  it('makes the leading sample coverage and truncated details visible', async () => {
    await renderReport(reportFixture({ checkType: 3, result: 2, coverage: {
      strategy: 'LEADING_PK_SAMPLE', sampleSize: 100, sampledRows: 80, detailLimit: 100, detailsTruncated: true
    } }))
    expect(wrapper.text()).toContain(translate('validation.leadingSampleCoverage', { requested: 100, actual: 80 }))
    expect(wrapper.text()).toContain(translate('validation.detailsTruncated', { limit: 100 }))
  })

  it('submits one asynchronous strategy without sending a client-controlled scope', async () => {
    const vm = await renderReport()
    api.start.mockResolvedValue(reportFixture({ id: 8, reportId: 8, jobId: 8, status: 'QUEUED', result: 0 }))
    vm.checkType = 2
    await vm.startJob()
    const [taskId, body] = api.start.mock.calls[0]
    expect(taskId).toBe('11')
    expect(body).toEqual({ checkType: 2, async: true })
    expect(vm.selectedReportId).toBe(8)
    expect(wrapper.find('.el-result__title').text()).toBe(translate('validation.jobStatus.queued'))
  })

  it('limits sample size to the server maximum before submitting', async () => {
    const vm = await renderReport()
    vm.checkType = 3
    await wrapper.vm.$nextTick()
    expect(wrapper.findComponent({ name: 'ElInputNumber' }).props('max')).toBe(1000)
    vm.sampleSize = 1001
    await vm.startJob()
    expect(api.start).not.toHaveBeenCalled()
    vm.sampleSize = 1000
    api.start.mockResolvedValue(reportFixture({ id: 8, reportId: 8, jobId: 8, status: 'QUEUED', result: 0 }))
    await vm.startJob()
    expect(api.start.mock.calls[0][1]).toEqual({ checkType: 3, async: true, sampleSize: 1000 })
  })

  it('does not create another job while the selected job is still active', async () => {
    const vm = await renderReport()
    api.start.mockResolvedValue(reportFixture({ id: 8, reportId: 8, jobId: 8, status: 'QUEUED', result: 0 }))
    await vm.startJob()
    await vm.startJob()
    expect(api.start).toHaveBeenCalledTimes(1)
    const button = wrapper.findAll('button').find(item => item.text() === translate('validation.startJob'))
    expect(button.element.disabled).toBe(true)
  })

  it('polls the selected job to completion instead of showing enqueue as completion', async () => {
    const vm = await renderReport(reportFixture({ status: 'RUNNING', result: 0 }))
    api.detail.mockResolvedValueOnce(reportFixture({ status: 'SUCCEEDED', result: 2, diffCount: 2 }))
    await vm.pollReport()
    expect(api.detail.mock.calls.at(-1)[0]).toBe(7)
    expect(wrapper.find('.el-result__title').text()).toBe(translate('validation.failed'))
  })

  it('fetches a history selection by exact report id and does not replace it with latest', async () => {
    const vm = await renderReport()
    const older = reportFixture({ id: 3, reportId: 3, jobId: 3, result: 2, diffCount: 4 })
    api.detail.mockResolvedValueOnce(older)
    await vm.selectReport(3)
    api.history.mockResolvedValue({ records: [reportFixture()], total: 1, current: 1, size: 20 })
    await vm.loadHistory()
    expect(api.detail.mock.calls.at(-1)[0]).toBe(3)
    expect(vm.report.reportId).toBe(3)
    expect(wrapper.find('.el-result__title').text()).toBe(translate('validation.failed'))
  })

  it('ignores a late detail response for a previously selected report', async () => {
    const vm = await renderReport()
    const oldResponse = deferred()
    api.detail.mockReturnValueOnce(oldResponse.promise)
      .mockResolvedValueOnce(reportFixture({ id: 4, reportId: 4, jobId: 4, result: 2 }))
    const first = vm.selectReport(3)
    const second = vm.selectReport(4)
    oldResponse.resolve(reportFixture({ id: 3, reportId: 3, jobId: 3 }))
    await Promise.all([first, second])
    expect(vm.report.reportId).toBe(4)
  })

  it.each([{ taskId: 12 }, { id: 22, reportId: 22 }])('rejects another task or report at a pinned link: %o', async scope => {
    api.route.query = { reportId: '7' }
    api.detail.mockResolvedValueOnce(reportFixture({ status: 'RUNNING', result: 0, ...scope }))
    const vm = await renderReport()
    expect(vm.report).toBeNull()
    expect(wrapper.text()).toContain(translate('validation.reportLoadFailed'))
    await vm.cancelJob()
    expect(api.cancel).not.toHaveBeenCalled()
  })

  it('keeps report-only links readable and excludes actions requiring a task', async () => {
    api.route.params = {}
    api.route.query = { reportId: '7' }
    const vm = await renderReport(reportFixture({ status: 'RUNNING', result: 0 }))
    expect(vm.report.reportId).toBe(7)
    await vm.cancelJob()
    expect(api.cancel).not.toHaveBeenCalled()
    expect(api.repairs).not.toHaveBeenCalled()
  })

  it('rejects a mismatched history row before selecting a job', async () => {
    const vm = await renderReport(reportFixture({ taskId: 33, status: 'RUNNING', result: 0 }))
    expect(vm.report).toBeNull()
    expect(vm.historyFailed).toBe(true)
    await vm.cancelJob()
    expect(api.cancel).not.toHaveBeenCalled()
  })

  it('releases a pending spinner when navigating to a task without reports', async () => {
    api.route.query = { reportId: '7' }
    const pending = deferred()
    api.detail.mockReturnValueOnce(pending.promise)
    const vm = await renderReport()
    expect(vm.loading).toBe(true)
    api.history.mockResolvedValue({ records: [], total: 0 })
    api.route.params.taskId = '13'
    api.route.query = {}
    await flushPromises()
    pending.resolve(reportFixture())
    await flushPromises()
    expect(vm.loading).toBe(false)
    expect(vm.report).toBeNull()
    expect(wrapper.text()).toContain(translate('validation.empty'))
  })

  it('cancels an active selected job and keeps its result undetermined', async () => {
    const vm = await renderReport(reportFixture({ status: 'RUNNING', result: 0 }))
    api.cancel.mockResolvedValue(reportFixture({ status: 'CANCELLED', result: 3, srcCount: null, destCount: null, diffCount: null }))
    await vm.cancelJob()
    expect(api.cancel.mock.calls[0][0]).toBe(7)
    expect(wrapper.find('.el-result__title').text()).toBe(translate('validation.jobStatus.cancelled'))
    expect(wrapper.findAll('.el-descriptions__content').slice(1, 4).map(cell => cell.text()))
      .toEqual(Array(3).fill(translate('validation.undetermined')))
  })

  it('allows a viewer to read history but denies start and cancel methods', async () => {
    api.user.canOperate = false
    const vm = await renderReport(reportFixture({ status: 'RUNNING', result: 0 }))
    await vm.startJob()
    await vm.cancelJob()
    expect(api.history).toHaveBeenCalled()
    expect(api.start).not.toHaveBeenCalled()
    expect(api.cancel).not.toHaveBeenCalled()
    expect(wrapper.findAll('button').some(button => button.text() === translate('validation.startJob'))).toBe(false)
  })
})

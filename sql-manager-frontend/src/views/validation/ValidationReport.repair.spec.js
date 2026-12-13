import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import i18n, { setLocale, translate } from '@/i18n'
import ValidationReport from './ValidationReport.vue'

const api = vi.hoisted(() => ({
  history: vi.fn(), detail: vi.fn(), start: vi.fn(), cancel: vi.fn(),
  repairs: vi.fn(), repairDetail: vi.fn(), preview: vi.fn(), apply: vi.fn(),
  user: { canOperate: true, sessionRevision: 1, token: 'session-one' },
  route: { params: { taskId: '11' }, query: {} }
}))

vi.mock('@/api/validation', () => ({
  getValidationReports: api.history, getValidationReportById: api.detail,
  startValidation: api.start, cancelValidationReport: api.cancel,
  getValidationRepairs: api.repairs, getValidationRepair: api.repairDetail,
  previewValidationRepair: api.preview, applyValidationRepair: api.apply
}))
vi.mock('@/stores/user', async () => {
  const { reactive } = await import('vue')
  api.user = reactive(api.user)
  return { useUserStore: () => api.user }
})
vi.mock('vue-router', async () => {
  const { reactive } = await import('vue')
  api.route = reactive(api.route)
  return { useRoute: () => api.route }
})

function reportFixture(overrides = {}) {
  return {
    id: 7, reportId: 7, jobId: 7, taskId: 11, checkType: 2, status: 'SUCCEEDED', result: 2,
    srcCount: 3, destCount: 2, diffCount: 4, durationMs: 12, details: [],
    createTime: '2026-12-07 12:00:00', legacy: false,
    scope: {
      executionGeneration: 0,
      source: { dataSourceId: 21, dbType: 'POSTGRESQL', schema: 'public', table: 'items', whereCondition: 'id=0 OR id=1' },
      target: { dataSourceId: 22, dbType: 'POSTGRESQL', schema: 'public', table: 'items', mode: 'FULL_TARGET_TABLE' },
      consistency: 'LIVE_READS_NO_SHARED_SNAPSHOT'
    },
    ...overrides
  }
}

function repairFixture(overrides = {}) {
  return {
    id: 'aabbccdd-1122-3344-5566-778899aabbcc', reportId: 7, taskId: 11,
    executionGeneration: 0, status: 'PREVIEWED', targetState: 'UNTOUCHED',
    sourceRows: 3, targetRows: 2, rowLimit: 500, changeLimit: 100,
    columns: [{ name: 'id', jdbcType: -5 }, { name: 'name', jdbcType: 12 }, { name: 'enabled', jdbcType: 16 }],
    changes: [{ key: '9007199254740993', operation: 'INSERT', before: null, after: [
      { type: 'INTEGER', value: '9007199254740993' }, { type: 'STRING', value: null }, { type: 'BOOLEAN', value: 'false' }
    ] }],
    result: {},
    ...overrides
  }
}

function deferred() {
  let resolve
  let reject
  const promise = new Promise((resolvePromise, rejectPromise) => { resolve = resolvePromise; reject = rejectPromise })
  return { promise, resolve, reject }
}

let wrapper
async function renderReport(report = reportFixture()) {
  api.history.mockResolvedValue({ records: [report], total: 1, current: 1, size: 20 })
  api.detail.mockResolvedValue(report)
  wrapper = mount(ValidationReport, {
    global: {
      plugins: [ElementPlus, i18n],
      mocks: { $router: { back: vi.fn() } }
    }
  })
  await flushPromises()
  return wrapper.vm.$.setupState
}

function button(key) {
  return wrapper.findAll('button').find(item => item.text() === translate(key))
}

describe('持久差异修复的确认、恢复和身份边界', () => {
  beforeEach(() => {
    Object.values(api).forEach(value => value?.mockReset?.())
    api.repairs.mockResolvedValue([])
    api.preview.mockResolvedValue(repairFixture())
    api.user.canOperate = true
    api.user.sessionRevision = 1
    api.user.token = 'session-one'
    api.route.params.taskId = '11'
    api.route.query = {}
    setLocale('zh-CN')
  })

  afterEach(() => {
    wrapper?.unmount()
    wrapper = null
  })

  it('显示真实 typed 预览，区分缺失行、NULL、大整数和 false，未勾选时不能执行', async () => {
    const vm = await renderReport()
    await button('validation.repairFlow.preview').trigger('click')
    await flushPromises()

    expect(api.preview).toHaveBeenCalledWith(7)
    expect(wrapper.text()).toContain('9007199254740993')
    expect(wrapper.text()).toContain('NULL')
    expect(wrapper.text()).toContain('false')
    expect(wrapper.text()).toContain(translate('validation.repairFlow.absent'))
    expect(button('validation.repairFlow.apply').element.disabled).toBe(true)
    await vm.applyRepair()
    expect(api.apply).not.toHaveBeenCalled()

    await wrapper.find('input[type="checkbox"]').setValue(true)
    expect(vm.repairConfirmed).toBe(true)
    expect(button('validation.repairFlow.apply').element.disabled).toBe(false)
  })

  it('执行固定 UUID，阻止重复点击并保留原报告结论', async () => {
    const vm = await renderReport()
    await vm.previewRepair()
    const pending = deferred()
    api.apply.mockReturnValueOnce(pending.promise)
    vm.repairConfirmed = true

    const first = vm.applyRepair()
    await vm.applyRepair()
    await vm.previewRepair()
    await vm.startJob()
    expect(api.apply).toHaveBeenCalledTimes(1)
    expect(api.apply).toHaveBeenCalledWith(repairFixture().id, true)
    expect(api.preview).toHaveBeenCalledTimes(1)
    expect(api.start).not.toHaveBeenCalled()
    expect(vm.repairConfirmed).toBe(false)
    pending.resolve(repairFixture({ status: 'SUCCEEDED', targetState: 'COMMITTED', result: { verification: 'MATCH', verifiedRows: 3, verifiedColumns: 3 } }))
    await first
    await flushPromises()

    expect(wrapper.text()).toContain(translate('validation.repairFlow.verified', { rows: 3, columns: 3 }))
    expect(wrapper.text()).toContain(translate('validation.repairFlow.originalReport'))
    expect(wrapper.find('.el-result__title').text()).toBe(translate('validation.failed'))
    expect(vm.report.result).toBe(2)
    vm.openRepair()
    expect(vm.repairConfirmed).toBe(false)
  })

  it('POST 应答丢失后读取同一 UUID 的持久状态，恢复期间不重放', async () => {
    const vm = await renderReport()
    await vm.previewRepair()
    api.apply.mockRejectedValueOnce(new Error('response lost'))
    api.repairDetail.mockResolvedValueOnce(repairFixture({ status: 'SUCCEEDED', targetState: 'COMMITTED' }))
    vm.repairConfirmed = true

    await vm.applyRepair()

    expect(api.repairDetail).toHaveBeenCalledWith(repairFixture().id, { silent: true })
    expect(api.apply).toHaveBeenCalledTimes(1)
    expect(vm.repair.status).toBe('SUCCEEDED')
    expect(vm.repairBusy).toBe(false)
    expect(vm.repairLoadFailed).toBe(false)
  })

  it('POST 与恢复 GET 都失败时禁用后续写入并允许刷新查回', async () => {
    const vm = await renderReport()
    await vm.previewRepair()
    api.apply.mockRejectedValueOnce(new Error('response lost'))
    api.repairDetail.mockRejectedValueOnce(new Error('recovery unavailable'))
    vm.repairConfirmed = true
    await vm.applyRepair()
    await vm.previewRepair()
    await vm.startJob()

    expect(vm.repairLoadFailed).toBe(true)
    expect(api.apply).toHaveBeenCalledTimes(1)
    expect(api.preview).toHaveBeenCalledTimes(1)
    expect(api.start).not.toHaveBeenCalled()
    api.repairs.mockResolvedValueOnce([repairFixture({ status: 'UNKNOWN', targetState: 'UNKNOWN' })])
    await vm.refreshReport()
    expect(vm.repairLoadFailed).toBe(false)
    expect(vm.repair.status).toBe('UNKNOWN')
  })

  it.each(['APPLYING', 'COMMITTING', 'VERIFYING', 'UNKNOWN', 'FUTURE_UNSAFE'])('刷新恢复 %s 时保护相关写入', async status => {
    api.repairs.mockResolvedValueOnce([
      repairFixture({ id: 'new-preview', status: 'PREVIEWED' }),
      repairFixture({ status, targetState: 'UNKNOWN' })
    ])
    const vm = await renderReport()

    expect(vm.repair.status).toBe(status)
    expect(wrapper.text()).toContain(translate('validation.repairFlow.outcomeUnknown'))
    expect(button('validation.repairFlow.preview').element.disabled).toBe(true)
    await vm.previewRepair()
    await vm.startJob()
    expect(api.preview).not.toHaveBeenCalled()
    expect(api.start).not.toHaveBeenCalled()
  })

  it('修复历史不可读取时禁用预览及校验入口', async () => {
    api.repairs.mockRejectedValueOnce(new Error('history unavailable'))
    const vm = await renderReport()

    expect(wrapper.text()).toContain(translate('validation.repairFlow.loadFailed'))
    expect(vm.canPreviewRepair).toBe(false)
    await vm.startJob()
    expect(api.start).not.toHaveBeenCalled()
  })

  it.each(['session', 'token', 'role', 'task', 'report', 'unmount'])('忽略 %s 切换后晚到的预览响应', async changed => {
    const vm = await renderReport()
    const pending = deferred()
    api.preview.mockReturnValueOnce(pending.promise)
    const request = vm.previewRepair()
    if (changed === 'session') api.user.sessionRevision++
    if (changed === 'token') api.user.token = 'session-two'
    if (changed === 'role') api.user.canOperate = false
    if (changed === 'task') api.route.params.taskId = '12'
    if (changed === 'report') await vm.selectReport(8)
    if (changed === 'unmount') { wrapper.unmount(); wrapper = null }
    await flushPromises()
    pending.resolve(repairFixture())
    await request
    await flushPromises()

    expect(vm.repair).toBeNull()
    expect(vm.repairDialog).toBe(false)
  })

  it('角色失效后不能使用旧确认执行，重新获得角色时必须重新确认', async () => {
    const vm = await renderReport()
    await vm.previewRepair()
    vm.repairConfirmed = true
    api.user.canOperate = false
    await flushPromises()
    await vm.applyRepair()
    expect(api.apply).not.toHaveBeenCalled()
    expect(vm.repairDialog).toBe(false)
    expect(vm.repairConfirmed).toBe(false)
    api.user.canOperate = true
    api.repairs.mockResolvedValueOnce([repairFixture()])
    await flushPromises()
    vm.openRepair()
    await vm.applyRepair()
    expect(api.apply).not.toHaveBeenCalled()
  })

  it('拒绝属于其他任务或其他 UUID 的应答', async () => {
    const vm = await renderReport()
    api.preview.mockResolvedValueOnce(repairFixture({ taskId: 12 }))
    await vm.previewRepair()
    expect(vm.repairLoadFailed).toBe(true)
    expect(vm.repair).toBeNull()
    await vm.loadRepairs()
    await vm.previewRepair()
    vm.repairConfirmed = true
    api.apply.mockResolvedValueOnce(repairFixture({ id: 'other-uuid', status: 'SUCCEEDED' }))
    api.repairDetail.mockResolvedValueOnce(repairFixture({ status: 'UNKNOWN', targetState: 'UNKNOWN' }))
    await vm.applyRepair()
    expect(vm.repair.id).toBe(repairFixture().id)
    expect(vm.repair.status).toBe('UNKNOWN')
  })
})

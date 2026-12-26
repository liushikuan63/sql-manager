import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { computed, defineComponent, h, inject, provide, reactive } from 'vue'
import { flushPromises, shallowMount } from '@vue/test-utils'
import ProjectDetail from './ProjectDetail.vue'

const api = vi.hoisted(() => ({
  getProjectDetail: vi.fn(), getTaskList: vi.fn(), getTaskProgress: vi.fn(),
  taskAction: vi.fn(), batchTaskAction: vi.fn(), startValidation: vi.fn(),
  getTaskPhases: vi.fn(), getTaskDiagnostics: vi.fn(), retryTaskConstraints: vi.fn(),
  getSourceList: vi.fn(), confirmDanger: vi.fn(), subscribeRealtime: vi.fn(),
  success: vi.fn(), warning: vi.fn(), push: vi.fn(), user: null, route: null
}))
vi.mock('@/api/project', () => ({ getProjectDetail: api.getProjectDetail }))
vi.mock('@/api/task', () => ({
  getTaskList: api.getTaskList, getTaskProgress: api.getTaskProgress,
  taskAction: api.taskAction, batchTaskAction: api.batchTaskAction,
  getTaskPhases: api.getTaskPhases, getTaskDiagnostics: api.getTaskDiagnostics,
  retryTaskConstraints: api.retryTaskConstraints
}))
vi.mock('@/api/validation', () => ({ startValidation: api.startValidation }))
vi.mock('@/api/datasource', () => ({ getSourceList: api.getSourceList }))
vi.mock('@/stores/user', () => ({ useUserStore: () => api.user }))
vi.mock('@/utils/confirm', () => ({ confirmDanger: api.confirmDanger }))
vi.mock('@/utils/realtime', () => ({ subscribeRealtime: api.subscribeRealtime }))
vi.mock('./ProjectEditDialog.vue', () => ({ default: { template: '<div />' } }))
vi.mock('vue-router', () => ({ useRoute: () => api.route, useRouter: () => ({ push: api.push }) }))
vi.mock('vue-i18n', async importOriginal => ({
  ...await importOriginal(),
  useI18n: () => ({
    t: (key, args) => args ? `${key} ${JSON.stringify(args)}` : key,
    te: () => false, locale: { value: 'en-US' }
  })
}))
vi.mock('element-plus', () => ({ ElMessage: { success: api.success, warning: api.warning } }))

const SlotStub = defineComponent({
  setup(_props, { slots }) {
    return () => h('div', [slots.header?.(), slots.default?.(), slots.dropdown?.(), slots.footer?.()])
  }
})
const DialogStub = defineComponent({
  props: { modelValue: Boolean },
  setup(props, { slots }) {
    return () => props.modelValue ? h('section', [slots.default?.(), slots.footer?.()]) : null
  }
})
const TableStub = defineComponent({
  props: { data: Array },
  setup(props, { slots }) {
    provide('testRows', computed(() => props.data || []))
    return () => h('div', slots.default?.())
  }
})
const ColumnStub = defineComponent({
  setup(_props, { slots }) {
    const rows = inject('testRows')
    return () => h('div', rows.value.map(row => slots.default?.({ row })))
  }
})

const pendingRow = { id: 101, status: 1, srcTable: 'orders', destTable: 'orders', totalRows: 0 }
let wrapper

function deferred() {
  let resolve
  const promise = new Promise(resolvePromise => { resolve = resolvePromise })
  return { promise, resolve }
}

async function mountDetail(rows = [pendingRow]) {
  api.getTaskList.mockResolvedValue({ records: rows, total: rows.length })
  wrapper = shallowMount(ProjectDetail, {
    global: {
      stubs: {
        ElCard: SlotStub, ElDescriptions: SlotStub, ElDescriptionsItem: SlotStub,
        ElButton: SlotStub, ElIcon: SlotStub, ElTag: SlotStub, ElRadioGroup: SlotStub,
        ElRadioButton: SlotStub, ElTable: TableStub, ElTableColumn: ColumnStub,
        ElTooltip: SlotStub, ElProgress: true, ElDropdown: SlotStub,
        ElDropdownMenu: SlotStub, ElDropdownItem: SlotStub, ElPagination: true,
        ElEmpty: true, ElAlert: SlotStub, ElDialog: DialogStub, Refresh: true, Position: true,
        ProjectEditDialog: true
      },
      directives: { loading: {} }
    }
  })
  await flushPromises()
  return wrapper.vm.$.setupState
}

describe('ProjectDetail refresh and role boundaries', () => {
  it('only enables editing after the requested project has loaded', async () => {
    const detail = deferred()
    api.getProjectDetail.mockReturnValueOnce(detail.promise)
    const vm = await mountDetail()
    const edit = () => wrapper.get('.card-header').findAll('div').find(item => item.text() === 'common.edit')
    expect(edit().attributes('disabled')).toBe('true')
    expect(vm.editVisible).toBe(false)
    detail.resolve({ id: 9, name: 'orders', createTableStrategy: 3, conflictStrategy: 2, description: 'keep' })
    await flushPromises()
    expect(edit().attributes('disabled')).toBe('false')
    await edit().trigger('click')
    expect(vm.editVisible).toBe(true)
    expect(vm.project).toMatchObject({ id: 9, createTableStrategy: 3, conflictStrategy: 2, description: 'keep' })
  })

  beforeEach(() => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval', 'Date'] })
    vi.setSystemTime(new Date('2026-10-31T04:00:00Z'))
    Object.values(api).forEach(value => value?.mockReset?.())
    api.user = reactive({ canOperate: true, sessionRevision: 0 })
    api.route = reactive({ params: { id: '9' } })
    api.getProjectDetail.mockResolvedValue({ id: 9, name: 'migration', status: 1 })
    api.getSourceList.mockResolvedValue({ records: [] })
    api.getTaskProgress.mockImplementation(id => Promise.resolve({ id, status: 2, totalRows: 100, migratedRows: 10 }))
    api.subscribeRealtime.mockReturnValue(vi.fn())
    api.taskAction.mockResolvedValue(null)
    api.batchTaskAction.mockResolvedValue({ successCount: 1, skipCount: 0 })
    api.startValidation.mockResolvedValue({ result: 1 })
    api.confirmDanger.mockResolvedValue(true)
    api.getTaskPhases.mockResolvedValue({ taskId: 101, executionGeneration: 0,
      phases: ['STRUCTURE', 'DATA', 'CONSTRAINT', 'VALIDATION'].map(phase => ({ phase, status: 'UNKNOWN' })) })
    api.retryTaskConstraints.mockResolvedValue({})
  })

  afterEach(() => {
    wrapper?.unmount()
    wrapper = null
    vi.useRealTimers()
  })

  it('polls the list when all known tasks are pending and no WebSocket event arrives', async () => {
    const vm = await mountDetail()
    const callsBefore = api.getTaskList.mock.calls.length
    api.getTaskList.mockResolvedValue({ records: [{ ...pendingRow, status: 2 }], total: 1 })
    await vm.pollProgress()
    expect(api.getTaskList.mock.calls.length).toBe(callsBefore + 1)
    expect(vm.tasks[0].status).toBe(2)
  })

  it('coalesces manual and periodic refreshes while a list request is slow', async () => {
    const vm = await mountDetail()
    api.getTaskList.mockClear()
    const response = deferred()
    api.getTaskList.mockReturnValue(response.promise)
    const first = vm.loadTasks()
    const second = vm.loadTasks()
    const third = vm.pollProgress()
    const concurrentCalls = api.getTaskList.mock.calls.length
    response.resolve({ records: [pendingRow], total: 1 })
    await Promise.all([first, second, third])
    expect(concurrentCalls).toBe(1)
  })

  it('discards an old page and fetches only the newest queued page without overlapping requests', async () => {
    const vm = await mountDetail()
    const firstResponse = deferred()
    const newestResponse = deferred()
    api.getTaskList.mockClear()
    api.getTaskList.mockReturnValueOnce(firstResponse.promise).mockReturnValueOnce(newestResponse.promise)
    const first = vm.loadTasks()
    vm.taskPage = 2
    vm.loadTasks()
    vm.taskPage = 3
    const latest = vm.loadTasks()
    const concurrentCalls = api.getTaskList.mock.calls.length
    firstResponse.resolve({ records: [{ ...pendingRow, id: 999 }], total: 100 })
    await flushPromises()
    const acceptedOldPage = vm.tasks.some(row => row.id === 999)
    newestResponse.resolve({ records: [{ ...pendingRow, id: 303 }], total: 100 })
    await Promise.all([first, latest])
    expect(concurrentCalls).toBe(1)
    expect(acceptedOldPage).toBe(false)
    const pages = api.getTaskList.mock.calls.map(([, params]) => params)
    expect(pages.filter(params => params.statusGroup === 'all').map(params => params.page)).toEqual([1, 3])
    expect(pages.at(-1)).toEqual({ page: 1, size: 1, statusGroup: '4' })
    expect(vm.tasks.map(row => row.id)).toEqual([303])
  })

  it('clears task selection when the filter changes', async () => {
    const vm = await mountDetail()
    vm.onSelectionChange([pendingRow])
    vm.statusGroup = 'completed'
    api.getTaskList.mockResolvedValue({ records: [], total: 0 })
    await vm.onFilterChange()
    await flushPromises()
    expect(vm.selectedTasks).toEqual([])
  })

  it('does not apply a pending list response after unmount', async () => {
    const vm = await mountDetail()
    const response = deferred()
    api.getTaskList.mockReturnValueOnce(response.promise)
    const pending = vm.loadTasks()
    wrapper.unmount()
    wrapper = null
    response.resolve({ records: [{ ...pendingRow, id: 999 }], total: 1 })
    await pending
    expect(vm.tasks.map(row => row.id)).toEqual([101])
  })

  it('retains the last successful timestamp and marks a failed refresh without erasing rows', async () => {
    const vm = await mountDetail()
    const successfulAt = vm.lastSuccessfulAt
    api.getTaskList.mockRejectedValueOnce(new Error('offline'))
    await vm.pollProgress()
    expect(successfulAt).toBeGreaterThan(0)
    expect(vm.lastSuccessfulAt).toBe(successfulAt)
    expect(vm.refreshFailed).toBe(true)
    expect(vm.tasks.map(row => row.id)).toEqual([101])
    expect(wrapper.text()).toContain('task.refreshFailed')
  })

  it('marks an unchanged successful snapshot stale after sixty seconds', async () => {
    const vm = await mountDetail()
    vi.setSystemTime(new Date('2026-10-31T04:01:01Z'))
    await vi.advanceTimersByTimeAsync(1000)
    expect(vm.isStale).toBe(true)
    expect(wrapper.text()).toContain('task.refreshStale')
  })

  it('counts failed tasks across a full snapshot including live updates, never error rows or warnings', async () => {
    api.getTaskProgress.mockResolvedValueOnce({ taskId: 102, status: 4, errorRows: 0 })
    const vm = await mountDetail([
      { ...pendingRow, status: 4 },
      { ...pendingRow, id: 102, status: 2 },
      { ...pendingRow, id: 103, status: 3, failureCode: 'deferredConstraintFailed' }
    ])
    expect(api.getTaskList).toHaveBeenCalledTimes(1)
    expect(vm.tasks[1]).not.toHaveProperty('errorRows')
    expect(wrapper.get('.refresh-status').text()).toContain('task.projectFailedCount {"count":"2"}')
  })

  it('reads the project-wide failed total for a partial page even in a viewer summary', async () => {
    api.user.canOperate = false
    api.getTaskList.mockResolvedValueOnce({ records: [{ id: 101, status: 1 }], total: 42 })
      .mockResolvedValueOnce({ records: [{ id: 120, status: 4 }], total: 6 })
    const vm = await mountDetail()
    expect(api.getTaskList).toHaveBeenLastCalledWith('9', { page: 1, size: 1, statusGroup: '4' },
      { silent: true, timeout: 10000 })
    expect(vm.taskTotal).toBe(42)
    expect(vm.tasks.map(row => row.id)).toEqual([101])
    expect(wrapper.get('.refresh-status').text()).toContain('task.projectFailedCount {"count":"6"}')
  })

  it('reuses the failed filter total including confirmed zero, and does not default a missing count to zero', async () => {
    const vm = await mountDetail()
    api.getTaskList.mockClear().mockResolvedValueOnce({ records: [{ ...pendingRow, status: 4 }], total: 33 })
    vm.statusGroup = '4'
    await flushPromises()
    expect(api.getTaskList).toHaveBeenCalledTimes(1)
    expect(wrapper.get('.refresh-status').text()).toContain('task.projectFailedCount {"count":"33"}')
    api.getTaskList.mockResolvedValueOnce({ records: [], total: 0 })
    await vm.pollProgress()
    expect(wrapper.get('.refresh-status').text()).toContain('task.projectFailedCount {"count":"0"}')
    api.getTaskList.mockResolvedValueOnce({ records: [] })
    await vm.pollProgress()
    expect(wrapper.get('.refresh-status').text()).toContain('task.projectFailedCount {"count":"common.unknown"}')
  })

  it('keeps list and progress usable if a separate failed count is denied or unavailable', async () => {
    const vm = await mountDetail()
    const running = { records: [{ ...pendingRow, status: 2 }], total: 1 }
    api.getTaskList.mockResolvedValueOnce(running).mockRejectedValueOnce({ response: { status: 403 } })
    vm.statusGroup = '2'
    await flushPromises()
    expect(wrapper.get('.refresh-status').text()).toContain('task.projectFailedCount {"count":"http.forbidden"}')
    expect(vm.tasks[0].migratedRows).toBe(10)
    expect(vm.refreshFailed).toBe(false)
    api.getTaskList.mockResolvedValueOnce(running).mockRejectedValueOnce(new Error('offline'))
    await vm.pollProgress()
    expect(wrapper.get('.refresh-status').text()).toContain('task.projectFailedCount {"count":"common.unknown"}')
    expect(vm.progressFailedCount).toBe(0)
  })

  it('discards a late failed count across project changes and clears it on a revoked list read', async () => {
    const count = deferred()
    api.getTaskList.mockResolvedValueOnce({ records: [pendingRow], total: 42 }).mockReturnValueOnce(count.promise)
    const vm = await mountDetail()
    api.route.params.id = '10'
    count.resolve({ records: [], total: 42 })
    await flushPromises()
    expect(wrapper.get('.refresh-status').text()).toContain('task.projectFailedCount {"count":"0"}')
    api.getTaskList.mockRejectedValueOnce({ code: 403 })
    await vm.pollProgress()
    expect(wrapper.get('.refresh-status').text()).toContain('task.projectFailedCount {"count":"http.forbidden"}')
  })

  it('bounds progress requests per round and performs them with bounded parallelism', async () => {
    const vm = await mountDetail()
    const rows = Array.from({ length: 100 }, (_value, index) => ({ ...pendingRow, id: index + 1, status: 2 }))
    vm.tasks = rows
    api.getTaskList.mockResolvedValue({ records: rows, total: rows.length })
    const gate = deferred()
    let active = 0
    let peak = 0
    api.getTaskProgress.mockClear()
    api.getTaskProgress.mockImplementation(async id => {
      active++
      peak = Math.max(peak, active)
      await gate.promise
      active--
      return { id, status: 2, totalRows: 100, migratedRows: 1 }
    })
    const pending = vm.pollProgress()
    await flushPromises()
    const firstWave = active
    gate.resolve()
    await pending
    expect(firstWave).toBeGreaterThan(1)
    expect(peak).toBeLessThanOrEqual(4)
    expect(api.getTaskProgress.mock.calls.length).toBeLessThanOrEqual(20)
  })

  it('hides mutation controls from a viewer while preserving report navigation', async () => {
    api.user.canOperate = false
    await mountDetail([1, 2, 3, 5].map(status => ({ ...pendingRow, id: status, status })))
    const text = wrapper.text()
    for (const key of ['common.edit', 'task.batchStart', 'task.batchPause', 'task.batchCancel',
      'task.start', 'task.pause', 'task.resume', 'task.validate', 'task.cancelTask']) {
      expect(text).not.toContain(key)
    }
    expect(text).toContain('validation.viewReport')
    expect(api.getSourceList).not.toHaveBeenCalled()
  })

  it('guards mutation methods even if a viewer invokes them directly', async () => {
    api.user.canOperate = false
    const vm = await mountDetail()
    vm.selectedTasks = [pendingRow]
    await vm.taskAction(101, 'start')
    await vm.handleBatchAction('start')
    await vm.handleValidation(101)
    expect(api.taskAction).not.toHaveBeenCalled()
    expect(api.batchTaskAction).not.toHaveBeenCalled()
    expect(api.startValidation).not.toHaveBeenCalled()
  })

  it('rechecks permission after a batch confirmation is pending', async () => {
    const vm = await mountDetail([{ ...pendingRow, status: 2 }])
    vm.selectedTasks = [{ ...pendingRow, status: 2 }]
    const confirmation = deferred()
    api.confirmDanger.mockReturnValueOnce(confirmation.promise)
    const pending = vm.handleBatchAction('cancel')
    api.user.canOperate = false
    confirmation.resolve(true)
    await pending
    expect(api.batchTaskAction).not.toHaveBeenCalled()
  })

  it('keeps task actions available to an authorized operator', async () => {
    const vm = await mountDetail()
    await vm.taskAction(101, 'start')
    expect(api.taskAction).toHaveBeenCalledWith(101, 'start')
  })

  it('lets an operator choose a strategy before submitting validation', async () => {
    const vm = await mountDetail([{ ...pendingRow, status: 3 }])
    vm.handleValidation(101)
    expect(api.push).toHaveBeenCalledWith('/validation/101')
    expect(api.startValidation).not.toHaveBeenCalled()
  })

  it('renders unknown persisted phases for a legacy completed task', async () => {
    const row = { ...pendingRow, status: 3, migrateMode: 3 }
    const vm = await mountDetail([row])
    await vm.openPhases(row)
    expect(api.getTaskPhases).toHaveBeenCalledWith(101)
    expect(wrapper.text().match(/task.phaseStates.UNKNOWN/g)).toHaveLength(4)
    expect(wrapper.text()).not.toContain('task.phaseStates.SUCCEEDED')
  })

  it('retries only constraints with generation zero and preserves unrelated task warnings', async () => {
    const row = { ...pendingRow, status: 3, migrateMode: 3, failureCode: 'otherWarning' }
    const vm = await mountDetail([row])
    await vm.openPhases(row)
    await vm.retryConstraints()
    expect(api.retryTaskConstraints).toHaveBeenCalledWith(101, 0)
    expect(api.taskAction).not.toHaveBeenCalled()
    expect(api.batchTaskAction).not.toHaveBeenCalled()
    expect(vm.phaseTask.failureCode).toBe('otherWarning')
  })

  it('keeps phase history visible to a viewer and protects diagnostic and repair methods', async () => {
    api.user.canOperate = false
    const row = { ...pendingRow, status: 3, migrateMode: 3 }
    const vm = await mountDetail([row])
    await vm.openPhases(row)
    expect(wrapper.text()).toContain('task.phaseStates.UNKNOWN')
    expect(wrapper.text()).not.toContain('task.downloadDiagnostics')
    expect(wrapper.text()).not.toContain('task.retryConstraints')
    await vm.downloadDiagnostics()
    await vm.retryConstraints()
    expect(api.getTaskDiagnostics).not.toHaveBeenCalled()
    expect(api.retryTaskConstraints).not.toHaveBeenCalled()
  })

  it.each(['role', 'session', 'project'])('discards late phase data after the %s scope changes', async change => {
    const vm = await mountDetail()
    const response = deferred()
    api.getTaskPhases.mockReturnValueOnce(response.promise)
    const request = vm.openPhases(pendingRow)
    if (change === 'role') api.user.canOperate = false
    if (change === 'session') api.user.sessionRevision++
    if (change === 'project') api.route.params.id = '10'
    await flushPromises()
    response.resolve({ taskId: 101, executionGeneration: 7, phases: [] })
    await request
    expect(vm.phaseData).toBeNull()
    expect(vm.phaseDialogVisible).toBe(false)
  })

  it('disables independent retry for legacy prefixed commit protection and retains the phase entry', async () => {
    const row = { ...pendingRow, status: 3, migrateMode: 3, failureCode: 'task.commitOutcomeUnknown' }
    const vm = await mountDetail([row])
    expect(wrapper.text()).toContain('task.phaseDetails')
    await vm.openPhases(row)
    expect(vm.canRetryConstraints).toBe(false)
    expect(wrapper.text()).toContain('task.manualReconciliation')
    await vm.retryConstraints()
    expect(api.retryTaskConstraints).not.toHaveBeenCalled()
  })

  it('does not submit or download against a phase refresh in progress', async () => {
    const row = { ...pendingRow, status: 3, migrateMode: 3 }
    const vm = await mountDetail([row])
    await vm.openPhases(row)
    const response = deferred()
    api.getTaskPhases.mockReturnValueOnce(response.promise)
    const refresh = vm.refreshPhases()
    await vm.retryConstraints()
    await vm.downloadDiagnostics()
    expect(api.retryTaskConstraints).not.toHaveBeenCalled()
    expect(api.getTaskDiagnostics).not.toHaveBeenCalled()
    response.resolve({ taskId: 101, executionGeneration: 1, phases: [] })
    await refresh
  })

  it('rejects diagnostics from another generation before creating a download', async () => {
    const vm = await mountDetail()
    await vm.openPhases(pendingRow)
    api.getTaskDiagnostics.mockResolvedValueOnce({ taskId: 101, executionGeneration: 1 })
    await vm.downloadDiagnostics()
    expect(api.warning).toHaveBeenCalledWith('task.phaseScopeChanged')
    expect(api.getTaskPhases).toHaveBeenCalledTimes(2)
  })

  it('downloads a scoped diagnostics JSON and revokes its temporary URL', async () => {
    const create = vi.fn(() => 'blob:diagnostics')
    const revoke = vi.fn()
    vi.stubGlobal('URL', { createObjectURL: create, revokeObjectURL: revoke })
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})
    try {
      const vm = await mountDetail()
      await vm.openPhases(pendingRow)
      api.getTaskDiagnostics.mockResolvedValueOnce({ taskId: 101, executionGeneration: 0, formatVersion: 1 })
      await vm.downloadDiagnostics()
      expect(create).toHaveBeenCalledWith(expect.any(Blob))
      expect(click.mock.instances[0].download).toBe('task-101-generation-0-diagnostics.json')
      expect(revoke).toHaveBeenCalledWith('blob:diagnostics')
    } finally {
      click.mockRestore()
      vi.unstubAllGlobals()
    }
  })
})

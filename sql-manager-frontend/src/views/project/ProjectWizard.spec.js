import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h, nextTick } from 'vue'
import { flushPromises, mount, shallowMount } from '@vue/test-utils'
// Load the real widget during collection, outside the interaction test's deadline.
import SelectPlugin, { ElSelect, ElOption } from 'element-plus/es/components/select/index.mjs'
import ProjectWizard from './ProjectWizard.vue'

const api = vi.hoisted(() => ({
  getConfigList: vi.fn(),
  getSourceList: vi.fn(),
  getSourceSchemas: vi.fn(),
  getSourceTables: vi.fn(),
  getSourceTimeFields: vi.fn(),
  createCheckedProject: vi.fn(),
  preflightMigration: vi.fn(),
  previewDDL: vi.fn(),
  batchCreateTasks: vi.fn(),
  deleteProject: vi.fn(),
  push: vi.fn(),
  warning: vi.fn(),
  success: vi.fn(),
  confirm: vi.fn()
}))

vi.mock('@/api/config', () => ({ getConfigList: api.getConfigList }))
vi.mock('@/api/datasource', () => ({
  getSourceList: api.getSourceList,
  getSourceSchemas: api.getSourceSchemas,
  getSourceTables: api.getSourceTables,
  getSourceTimeFields: api.getSourceTimeFields
}))
vi.mock('@/api/project', () => ({
  createCheckedProject: api.createCheckedProject,
  preflightMigration: api.preflightMigration,
  previewDDL: api.previewDDL,
  batchCreateTasks: api.batchCreateTasks,
  deleteProject: api.deleteProject
}))
vi.mock('vue-router', () => ({ useRouter: () => ({ push: api.push, back: vi.fn() }) }))
vi.mock('vue-i18n', async importOriginal => ({
  ...await importOriginal(),
  useI18n: () => ({ t: (key, args) => args ? `${key} ${JSON.stringify(args)}` : key })
}))
vi.mock('element-plus', () => ({
  ElMessage: { warning: api.warning, success: api.success },
  ElMessageBox: { confirm: api.confirm }
}))

const SlotStub = defineComponent({
  setup(_props, { slots }) { return () => h('div', slots.default?.()) }
})
const SelectStub = defineComponent({
  name: 'ElSelect',
  props: { modelValue: [String, Number, Array], multiple: Boolean, disabled: Boolean },
  setup(_props, { slots }) { return () => h('div', slots.default?.()) }
})
const FormStub = defineComponent({
  setup(_props, { slots, expose }) {
    expose({ validate: () => Promise.resolve(true) })
    return () => h('div', slots.default?.())
  }
})
const TableStub = defineComponent({
  setup(_props, { expose }) {
    expose({ clearSelection() {}, toggleRowSelection() {}, toggleAllSelection() {} })
    return () => h('div')
  }
})

function deferred() {
  let resolve
  let reject
  const promise = new Promise((resolvePromise, rejectPromise) => {
    resolve = resolvePromise
    reject = rejectPromise
  })
  return { promise, resolve, reject }
}

const order = { schema: 'public', tableName: 'orders' }
const customer = { schema: 'public', tableName: 'customers' }
let wrapper

async function mountWizard({ realSelects = false } = {}) {
  wrapper = (realSelects ? mount : shallowMount)(ProjectWizard, {
    attachTo: realSelects ? document.body : undefined,
    global: {
      plugins: realSelects ? [SelectPlugin] : [],
      stubs: {
        ElCard: SlotStub, ElForm: FormStub, ElFormItem: SlotStub, ElSelect: realSelects ? false : SelectStub,
        ElSteps: true, ElStep: true, ElInput: true, ElInputNumber: true, ElOption: !realSelects,
        ElRadioGroup: true, ElRadio: true, ElAlert: true, ElTag: true,
        ElBadge: true, ElButton: true, ElTable: TableStub, ElTableColumn: true,
        ElEmpty: true, ElDescriptions: true, ElDescriptionsItem: true,
        ElDialog: true, ElDatePicker: true, ElTooltip: !realSelects,
        ElCollapse: true, ElCollapseItem: true
      },
      directives: { loading: {} }
    }
  })
  await flushPromises()
  // Exercise the component's real setup functions; only rendering widgets and HTTP are stubbed.
  return wrapper.vm.$.setupState
}

async function readyWizard(rows = [order], mountOptions) {
  const vm = await mountWizard(mountOptions)
  vm.form.name = 'migration'
  vm.form.srcSourceId = 1
  await vm.onSrcSourceChange()
  vm.form.destSourceId = 3
  await vm.onDestSourceChange()
  api.getSourceTables.mockResolvedValue(rows)
  await vm.loadTables()
  vm.onTableSelect(rows)
  await nextTick()
  return vm
}

describe('ProjectWizard selection identity', () => {
  beforeEach(() => {
    Object.values(api).forEach(mock => mock.mockReset())
    api.getConfigList.mockResolvedValue([])
    api.getSourceList.mockResolvedValue({ records: [
      { id: 1, name: 'source A', dbName: 'public', dbType: 'POSTGRESQL' },
      { id: 2, name: 'source B', dbName: 'public', dbType: 'POSTGRESQL' },
      { id: 3, name: 'target A', dbName: 'target', dbType: 'MYSQL' },
      { id: 4, name: 'target B', dbName: 'target_b', dbType: 'MYSQL' }
    ] })
    api.getSourceSchemas.mockImplementation(id => Promise.resolve(
      id === 3 ? ['target'] : id === 4 ? ['target_b'] : ['public', 'archive']))
    api.getSourceTables.mockResolvedValue([order])
    api.getSourceTimeFields.mockResolvedValue(['created_at'])
    api.previewDDL.mockResolvedValue('CREATE TABLE target.orders (id INT)')
    api.createCheckedProject.mockResolvedValue({ id: 77 })
    api.preflightMigration.mockImplementation(configuration => Promise.resolve({
      version: 1, valid: true, checkedAt: '2026-12-07T06:00:00Z', planHash: 'a'.repeat(64),
      configuration: JSON.parse(JSON.stringify(configuration)), checks: [], tables: [], executionOrder: []
    }))
    api.batchCreateTasks.mockResolvedValue([])
    api.deleteProject.mockResolvedValue(null)
  })

  afterEach(() => wrapper?.unmount())

  it('uses safe system defaults in every task, template, preflight and checked creation', async () => {
    api.getConfigList.mockResolvedValue([
      { configKey: 'default_batch_size', configValue: '5000' },
      { configKey: 'default_conflict_strategy', configValue: '3' },
      { configKey: 'error_tolerance', configValue: '1000' }
    ])
    const vm = await readyWizard([order, customer])
    const { configuration } = vm.buildTemplate()
    expect(configuration.project.conflictStrategy).toBe(3)
    expect(configuration.tasks.map(task => task.batchSize)).toEqual([5000, 5000])
    expect(configuration.tasks[0]).not.toHaveProperty('errorTolerance')
    expect(await vm.runPreflight()).toBe(true)
    await vm.submitProject()
    expect(api.preflightMigration.mock.calls[0][0]).toEqual(configuration)
    expect(api.createCheckedProject.mock.calls[0][0].configuration).toEqual(configuration)
    vm.form.batchSize = 20000
    expect(vm.preflightReport).toBeNull()
  })

  it.each([
    [20000, 2, 20000, 1], ['0', '3', 10000, 3], ['1000001', '0', 10000, 1],
    ['1.5', 'unknown', 10000, 1], ['5e3', true, 10000, 1], [[5000], [3], 10000, 1]
  ])('accepts independent safe values without inheriting destructive defaults (%s, %s)', async (batch, conflict, expectedBatch, expectedConflict) => {
    api.getConfigList.mockResolvedValue([
      { configKey: 'default_batch_size', configValue: batch },
      { configKey: 'default_conflict_strategy', configValue: conflict }
    ])
    const vm = await mountWizard()
    expect(vm.form).toMatchObject({ batchSize: expectedBatch, conflictStrategy: expectedConflict, createTableStrategy: 1 })
  })

  it('keeps the wizard usable when system settings cannot be read', async () => {
    api.getConfigList.mockRejectedValue(new Error('unavailable'))
    const vm = await readyWizard()
    expect(vm.sourcesError).toBe('')
    expect(vm.form).toMatchObject({ batchSize: 10000, conflictStrategy: 1 })
    expect(await vm.runPreflight()).toBe(true)
  })

  it('preserves explicit choices even after a change back to the initial value', async () => {
    const response = deferred()
    api.getConfigList.mockReturnValue(response.promise)
    const vm = await mountWizard()
    vm.form.batchSize = 1234
    vm.form.conflictStrategy = 3
    vm.form.conflictStrategy = 1
    response.resolve([
      { configKey: 'default_batch_size', configValue: '5000' },
      { configKey: 'default_conflict_strategy', configValue: '3' }
    ])
    await flushPromises()
    expect(vm.form).toMatchObject({ batchSize: 1234, conflictStrategy: 1 })
  })

  it('keeps the old template defaults after returning to step one and changing sources', async () => {
    const response = deferred()
    api.getConfigList.mockReturnValue(response.promise)
    const vm = await readyWizard()
    expect(await vm.importTemplate(JSON.stringify(vm.buildTemplate()))).toBe(true)
    vm.currentStep = 0
    vm.form.srcSourceId = 2
    await vm.onSrcSourceChange()
    response.resolve([
      { configKey: 'default_batch_size', configValue: '5000' },
      { configKey: 'default_conflict_strategy', configValue: '3' }
    ])
    await flushPromises()
    expect(vm.form).toMatchObject({ batchSize: 10000, conflictStrategy: 1 })
  })

  it('keeps uniform template settings and its preflight when defaults return late', async () => {
    const response = deferred()
    api.getConfigList.mockReturnValue(response.promise)
    const vm = await readyWizard([order, customer])
    const template = vm.buildTemplate()
    template.configuration.tasks.forEach(task => { task.batchSize = 1234 })
    template.configuration.project.conflictStrategy = 2
    expect(await vm.importTemplate(JSON.stringify(template))).toBe(true)
    expect(await vm.runPreflight()).toBe(true)
    response.resolve([
      { configKey: 'default_batch_size', configValue: '5000' },
      { configKey: 'default_conflict_strategy', configValue: '3' }
    ])
    await flushPromises()
    expect(vm.buildTemplate()).toEqual(template)
    expect(vm.preflightReport.configuration).toEqual(template.configuration)
  })

  it('round-trips distinct per-table intervals and invalidates preflight on edits or source changes', async () => {
    const vm = await readyWizard([order, customer])
    // Element Plus emits selection-change([]) when clearing the previously checked rows.
    vi.spyOn(vm.tableSelRef, 'clearSelection').mockImplementation(() => vm.onTableSelect([]))
    vm.setBatchInterval(order, 125)
    vm.setBatchInterval(customer, 2147483647)
    const template = vm.buildTemplate()
    expect(template.configuration.tasks.map(task => task.batchIntervalMs)).toEqual([125, 2147483647])
    vm.setBatchInterval(customer, 0)
    expect(await vm.importTemplate(JSON.stringify(template))).toBe(true)
    expect(vm.buildTemplate()).toEqual(template)
    expect(await vm.runPreflight()).toBe(true)
    await vm.submitProject()
    expect(api.preflightMigration.mock.calls[0][0]).toEqual(template.configuration)
    expect(api.createCheckedProject.mock.calls[0][0].configuration).toEqual(template.configuration)
    vm.setBatchInterval(order, 0)
    expect(vm.preflightReport).toBeNull()
    expect(vm.buildTemplate().configuration.tasks.map(task => task.batchIntervalMs)).toEqual([0, 2147483647])
    vm.form.srcSourceId = 2
    vm.form.srcSourceId = 1
    expect(vm.getBatchInterval(customer)).toBe(0)
  })

  it('imports missing or explicit zero task intervals without retaining a previous value', async () => {
    const vm = await readyWizard([order, customer])
    const template = vm.buildTemplate()
    delete template.configuration.tasks[0].batchIntervalMs
    template.configuration.tasks[1].batchIntervalMs = 0
    vm.setBatchInterval(order, 210)
    vm.setBatchInterval(customer, 300)
    expect(await vm.importTemplate(JSON.stringify(template))).toBe(true)
    expect(vm.buildTemplate().configuration.tasks.map(task => task.batchIntervalMs)).toEqual([0, 0])
  })

  it.each([null, false, -1, 0.5, '20', 2147483648])('rejects an invalid interval %j before replacing the selection', async value => {
    const vm = await readyWizard()
    vm.setBatchInterval(order, 120)
    const template = vm.buildTemplate()
    template.configuration.tasks[0].batchIntervalMs = value
    expect(await vm.importTemplate(JSON.stringify(template))).toBe(false)
    expect(vm.getBatchInterval(order)).toBe(120)
  })

  it('accepts a zero omitted by normalization but refuses a preflight that dropped a requested delay', async () => {
    const vm = await readyWizard()
    const { configuration } = vm.buildTemplate()
    delete configuration.tasks[0].batchIntervalMs
    api.preflightMigration.mockResolvedValue({
      version: 1, valid: true, planHash: 'a'.repeat(64), configuration, checks: [], tables: []
    })
    expect(await vm.runPreflight()).toBe(true)
    vm.setBatchInterval(order, 20)
    expect(await vm.runPreflight()).toBe(false)
    expect(vm.preflightError).toContain('wizard.m3.invalidReport')
    await vm.submitProject()
    expect(api.createCheckedProject).not.toHaveBeenCalled()
  })

  it('rejects mixed batch sizes without changing the current defaults', async () => {
    const vm = await readyWizard([order, customer])
    const template = vm.buildTemplate()
    template.configuration.tasks[1].batchSize = 5000
    expect(await vm.importTemplate(JSON.stringify(template))).toBe(false)
    expect(vm.form.batchSize).toBe(10000)
  })

  it('does not present an incomplete list when pages overlap', async () => {
    api.getSourceList.mockImplementation(async ({ page }) => ({ total: 101, records: page === 1
      ? Array.from({ length: 100 }, (_, i) => ({ id: i + 1 })) : [{ id: 100 }] }))
    const vm = await mountWizard()
    expect(vm.sourceList).toEqual([])
    expect(vm.sourcesError).toBe('wizard.sourcesUnavailable')
    expect(api.getSourceList.mock.calls.length).toBeLessThanOrEqual(4)
  })

  it('lists sources after page one for selection and template import', async () => {
    const first = Array.from({ length: 100 }, (_, i) => ({ id: i + 1, name: `src-${i}` }))
    const last = { id: 101, name: 'last destination', dbName: 'target', dbType: 'MYSQL' }
    api.getSourceList.mockResolvedValueOnce({ records: first, total: 101 })
      .mockResolvedValueOnce({ records: [last], total: 101 })
    const vm = await mountWizard()
    expect(api.getSourceList).toHaveBeenNthCalledWith(2, { page: 2, size: 100 })
    expect(vm.sourceList).toEqual([...first, last])
    expect(vm.getDbNameById(101)).toBe('target')
    expect(vm.getDbNameById(102)).toBe('')
  })

  it('switching source clears a same-named table time window and closes its editor', async () => {
    const vm = await readyWizard()
    vm.openTimeDialog(order)
    vm.timeDialog.timeField = 'created_at'
    vm.timeDialog.timeStart = '2026-01-01 00:00:00'
    vm.applyTimeDialog()
    vm.openFilterDialog(order)
    vm.filterDialog.value = 'status = 1'
    vm.applyFilterDialog()
    vm.openTimeDialog(order)
    expect(vm.getTimeConfig(order)?.timeField).toBe('created_at')
    expect(vm.getFilterConfig(order)).toBe('status = 1')

    vm.form.srcSourceId = 2
    await vm.onSrcSourceChange()
    await vm.loadTables()
    vm.onTableSelect([order])

    expect(vm.getTimeConfig(order)).toBeNull()
    expect(vm.getFilterConfig(order)).toBe('')
    expect(vm.timeDialog.visible).toBe(false)
    expect(vm.batchDialog.visible).toBe(false)
  })

  it('ignores an older source schema response after switching source', async () => {
    const vm = await mountWizard()
    const oldResponse = deferred()
    const newResponse = deferred()
    api.getSourceSchemas.mockReturnValueOnce(oldResponse.promise).mockReturnValueOnce(newResponse.promise)
    vm.form.srcSourceId = 1
    const first = vm.onSrcSourceChange()
    vm.form.srcSourceId = 2
    const second = vm.onSrcSourceChange()
    newResponse.resolve(['new_schema'])
    await second
    oldResponse.resolve(['old_schema'])
    await first
    expect(vm.srcSchemaList).toEqual(['new_schema'])
  })

  it('an old schema response cannot hide the current schema loading state', async () => {
    const vm = await mountWizard()
    const oldResponse = deferred()
    const newResponse = deferred()
    api.getSourceSchemas.mockReturnValueOnce(oldResponse.promise).mockReturnValueOnce(newResponse.promise)
    vm.form.srcSourceId = 1
    const first = vm.onSrcSourceChange()
    vm.form.srcSourceId = 2
    const second = vm.onSrcSourceChange()
    oldResponse.resolve(['old_schema'])
    await first
    expect(vm.srcSchemaLoading).toBe(true)
    newResponse.resolve(['new_schema'])
    await second
  })

  it('ignores an older destination schema response after switching destination', async () => {
    const vm = await readyWizard()
    const oldResponse = deferred()
    const newResponse = deferred()
    api.getSourceSchemas.mockReturnValueOnce(oldResponse.promise).mockReturnValueOnce(newResponse.promise)
    vm.form.destSourceId = 3
    const first = vm.onDestSourceChange()
    vm.form.destSourceId = 4
    const second = vm.onDestSourceChange()
    newResponse.resolve(['target_b'])
    await second
    oldResponse.resolve(['target'])
    await first
    expect(vm.destSchemaList).toEqual(['target_b'])
  })

  it('ignores an old table list after changing source schema', async () => {
    const vm = await readyWizard()
    const oldResponse = deferred()
    const newResponse = deferred()
    api.getSourceTables.mockReturnValueOnce(oldResponse.promise).mockReturnValueOnce(newResponse.promise)
    const first = vm.loadTables()
    vm.form.srcSchema = ['archive']
    const second = vm.onSrcSchemaChange()
    await nextTick()
    newResponse.resolve([{ schema: 'archive', tableName: 'events' }])
    await second
    oldResponse.resolve([order])
    await first
    expect(vm.tableList).toEqual([{ schema: 'archive', tableName: 'events' }])
    expect(vm.selectedTables).toEqual([])
  })

  it('source switching invalidates a pending table response even before a new table request', async () => {
    const vm = await readyWizard()
    const response = deferred()
    api.getSourceTables.mockReturnValueOnce(response.promise)
    const pending = vm.loadTables()
    vm.form.srcSourceId = 2
    await vm.onSrcSourceChange()
    response.resolve([order])
    await pending
    expect(vm.tableList).toEqual([])
    vm.onTableSelect([order])
    await vm.runPreflight()
    await vm.submitProject()
    expect(api.createCheckedProject).not.toHaveBeenCalled()
  })

  it('switching preview table cannot let an old DDL replace the newest result', async () => {
    const vm = await readyWizard([order, customer])
    const oldResponse = deferred()
    const newResponse = deferred()
    api.previewDDL.mockReturnValueOnce(oldResponse.promise).mockReturnValueOnce(newResponse.promise)
    vm.previewTable = vm.tableRowKey(order)
    const first = vm.loadDDLPreview()
    vm.previewTable = vm.tableRowKey(customer)
    const second = vm.loadDDLPreview()
    newResponse.resolve('CREATE TABLE customers (id INT)')
    await second
    oldResponse.resolve('CREATE TABLE orders (id INT)')
    await first
    expect(vm.ddlPreview).toBe('CREATE TABLE customers (id INT)')
  })

  it('changing destination schema invalidates an in-flight DDL without a replacement request', async () => {
    const vm = await readyWizard()
    const response = deferred()
    api.previewDDL.mockReturnValueOnce(response.promise)
    vm.previewTable = vm.tableRowKey(order)
    const pending = vm.loadDDLPreview()
    vm.form.destSchema = 'different_target'
    await nextTick()
    response.resolve('CREATE TABLE target.orders (id INT)')
    await pending
    expect(vm.ddlPreview).toBe('')
    expect(vm.previewLoading).toBe(false)
  })

  it('can select the only preview table again after returning to change the destination schema', async () => {
    api.getSourceSchemas.mockImplementation(id => Promise.resolve(id === 3 ? ['target', 'alternate_target'] : ['public']))
    api.previewDDL.mockImplementation(({ destSchema }) => Promise.resolve(`CREATE TABLE ${destSchema}.orders (id INT)`))
    const vm = await readyWizard([order], { realSelects: true })

    async function selectOption(selectorIndex, label) {
      await wrapper.findAllComponents(ElSelect)[selectorIndex].find('.el-select__wrapper').trigger('click')
      const option = wrapper.findAllComponents(ElOption).find(candidate => candidate.props('label') === label)
      expect(option).toBeDefined()
      await option.trigger('click')
      await flushPromises()
    }

    await vm.nextStep()
    await vm.nextStep()
    await selectOption(4, 'public.orders')
    expect(vm.ddlPreview).toBe('CREATE TABLE target.orders (id INT)')

    vm.currentStep--
    vm.currentStep--
    await nextTick()
    await selectOption(3, 'alternate_target')
    await vm.nextStep()
    await vm.nextStep()
    await selectOption(4, 'public.orders')

    expect(api.previewDDL).toHaveBeenCalledTimes(2)
    expect(vm.ddlPreview).toBe('CREATE TABLE alternate_target.orders (id INT)')
  })

  it('deselecting the preview table invalidates its in-flight DDL', async () => {
    const vm = await readyWizard([order, customer])
    const response = deferred()
    api.previewDDL.mockReturnValueOnce(response.promise)
    vm.previewTable = vm.tableRowKey(order)
    const pending = vm.loadDDLPreview()
    vm.onTableSelect([customer])
    response.resolve('CREATE TABLE orders (id INT)')
    await pending
    expect(vm.ddlPreview).toBe('')
    expect(vm.previewTable).toBe('')
  })

  it('an old time-field lookup cannot change the editor for a different table', async () => {
    const vm = await readyWizard([order, customer])
    const oldResponse = deferred()
    const newResponse = deferred()
    api.getSourceTimeFields.mockReturnValueOnce(oldResponse.promise).mockReturnValueOnce(newResponse.promise)
    vm.openTimeDialog(order)
    vm.openTimeDialog(customer)
    newResponse.resolve(['signed_up_at'])
    await flushPromises()
    oldResponse.resolve(['ordered_at'])
    await flushPromises()
    expect(vm.timeDialog.fieldOptions).toEqual(['signed_up_at'])
  })

  it.each([
    [{ timeField: 'bad-name' }, 'timeFieldInvalid'],
    [{ timeField: '', timeStart: '2026-01-01 00:00:00' }, 'timeFieldMissing'],
    [{ timeStart: '2026-01-02 00:00:00', timeEnd: '2026-01-01 00:00:00' }, 'timeRangeInvalid']
  ])('keeps all old windows when a later row fails validation (%s)', async (invalid, error) => {
    const archived = { schema: 'archive', tableName: 'orders' }
    const vm = await readyWizard([order, archived])
    vm.openTimeDialog(order)
    vm.timeDialog.timeField = 'placed_at'
    vm.applyTimeDialog()
    expect(api.success).toHaveBeenCalledWith(expect.stringContaining('public.orders'))
    expect(api.getSourceTimeFields).toHaveBeenCalledWith(1, 'public', 'orders')

    await vm.openBatchTimeDialog()
    vm.batchDialog.rows[0].timeField = ''
    Object.assign(vm.batchDialog.rows[1], invalid)
    vm.applyBatchTimeDialog()
    expect(vm.batchDialog.visible).toBe(true)
    expect(api.warning).toHaveBeenCalledWith('wizard.' + error + ' {"table":"archive.orders"}')
    vm.batchDialog.visible = false
    expect(vm.getTimeConfig(order)?.timeField).toBe('placed_at')
    expect(vm.getTimeConfig(archived)).toBeNull()

    await vm.openBatchTimeDialog()
    expect(vm.batchDialog.rows[0].timeField).toBe('placed_at')
    vm.batchDialog.rows[0].timeField = ''
    vm.batchDialog.rows[1].timeField = ' archived_at '
    vm.applyBatchTimeDialog()
    expect(vm.batchDialog.visible).toBe(false)
    expect(vm.getTimeConfig(order)).toBeNull()
    expect(vm.getTimeConfig(archived)?.timeField).toBe('archived_at')
  })

  it('waits for detected fields and rejects a changed selection before applying batch ranges', async () => {
    const vm = await readyWizard([order, customer])
    vm.onTableSelect([order])
    const fields = deferred()
    api.getSourceTimeFields.mockReturnValueOnce(fields.promise)
    const opening = vm.openBatchTimeDialog()
    vm.applyBatchTimeDialog()
    expect(vm.batchDialog.visible).toBe(true)
    fields.resolve(['created_at'])
    await opening
    expect(vm.batchDialog.rows[0].timeField).toBe('created_at')
    vm.onTableSelect([order, customer])
    vm.applyBatchTimeDialog()
    expect(api.warning).toHaveBeenCalledWith('wizard.selectionChanged')
    expect(vm.getTimeConfig(order)).toBeNull()
    expect(vm.getTimeConfig(customer)).toBeNull()
  })

  it('uses the same default target schema in preview, preflight and checked creation', async () => {
    const vm = await readyWizard()
    const selectors = wrapper.findAllComponents(SelectStub)
    expect(selectors[1].props('multiple')).toBe(true)
    expect(selectors[3].props('multiple')).toBe(false)
    expect(vm.form.destSchema).toBe('target')
    vm.previewTable = vm.tableRowKey(order)
    await vm.loadDDLPreview()
    await vm.runPreflight()
    await vm.submitProject()
    expect(api.previewDDL.mock.calls[0][0].destSchema).toBe('target')
    expect(api.createCheckedProject.mock.calls[0][0].configuration.project.destSchema).toBe('target')
    expect(api.createCheckedProject.mock.calls[0][0].configuration.tasks[0].destSchema).toBe('target')
    expect(api.createCheckedProject.mock.calls[0][0].configuration.tasks[0].whereCondition).toBeNull()
  })

  it('trims and submits the selected table filter alongside its time range', async () => {
    const vm = await readyWizard()
    vm.openFilterDialog(order)
    vm.filterDialog.value = "  status = 'active'  "
    vm.applyFilterDialog()
    vm.openTimeDialog(order)
    vm.timeDialog.timeField = 'created_at'
    vm.timeDialog.timeStart = '2026-01-01 00:00:00'
    vm.applyTimeDialog()

    await vm.runPreflight()
    await vm.submitProject()

    expect(api.createCheckedProject.mock.calls[0][0].configuration.tasks[0]).toMatchObject({
      whereCondition: "status = 'active'",
      timeField: 'created_at',
      timeStart: '2026-01-01 00:00:00'
    })
  })

  it('submits a filter without a time range', async () => {
    const vm = await readyWizard()
    vm.openFilterDialog(order)
    vm.filterDialog.value = 'status IS NOT NULL'
    vm.applyFilterDialog()

    await vm.runPreflight()
    await vm.submitProject()

    expect(api.createCheckedProject.mock.calls[0][0].configuration.tasks[0]).toMatchObject({
      whereCondition: 'status IS NOT NULL',
      timeField: null,
      timeStart: null,
      timeEnd: null
    })
  })

  it('clearing the time range retains the configured filter', async () => {
    const vm = await readyWizard()
    vm.openFilterDialog(order)
    vm.filterDialog.value = 'status = 1'
    vm.applyFilterDialog()
    vm.openTimeDialog(order)
    vm.timeDialog.timeField = 'created_at'
    vm.applyTimeDialog()
    vm.clearTimeConfig(order)

    await vm.runPreflight()
    await vm.submitProject()

    expect(api.createCheckedProject.mock.calls[0][0].configuration.tasks[0]).toMatchObject({
      whereCondition: 'status = 1',
      timeField: null
    })
  })

  it('applies one batch filter to every selected table', async () => {
    const vm = await readyWizard([order, customer])
    vm.openBatchFilterDialog()
    vm.filterDialog.value = 'status IS NOT NULL'
    vm.applyFilterDialog()

    expect(vm.getFilterConfig(order)).toBe('status IS NOT NULL')
    expect(vm.getFilterConfig(customer)).toBe('status IS NOT NULL')
  })

  it('clears a filter and omits it from the task payload', async () => {
    const vm = await readyWizard()
    vm.openFilterDialog(order)
    vm.filterDialog.value = 'status = 1'
    vm.applyFilterDialog()
    vm.clearFilterConfig(order)

    await vm.runPreflight()
    await vm.submitProject()

    expect(api.createCheckedProject.mock.calls[0][0].configuration.tasks[0].whereCondition).toBeNull()
  })

  it('describes filters as saved-only when migration mode is structure-only', async () => {
    const vm = await readyWizard()
    vm.form.migrateMode = 1
    vm.openFilterDialog(order)
    vm.filterDialog.value = 'status = 1'
    vm.applyFilterDialog()

    expect(vm.filterSummary).toContain('wizard.filterSummaryStructureOnly')
  })

  it('applies a batch filter only to the selection captured when opened', async () => {
    const vm = await readyWizard([order, customer])
    vm.openBatchFilterDialog()
    vm.filterDialog.value = "status = 'active'"
    vm.onTableSelect([order])
    vm.applyFilterDialog()

    expect(vm.getFilterConfig(order)).toBe('')
    expect(vm.getFilterConfig(customer)).toBe('')
    expect(api.warning).toHaveBeenCalled()
  })

  it('rejects a batch filter if another selected table is added after opening the dialog', async () => {
    const vm = await readyWizard([order, customer])
    vm.onTableSelect([order])
    vm.openBatchFilterDialog()
    vm.filterDialog.value = 'status = 1'
    vm.onTableSelect([order, customer])
    vm.applyFilterDialog()

    expect(vm.getFilterConfig(order)).toBe('')
    expect(vm.getFilterConfig(customer)).toBe('')
    expect(api.warning).toHaveBeenCalled()
  })

  it('does not open filter configuration for Oracle sources', async () => {
    const vm = await readyWizard()
    vm.sourceList.find(source => source.id === 1).dbType = 'ORACLE'

    vm.openFilterDialog(order)

    expect(vm.filterSupported).toBe(false)
    expect(vm.filterDialog.visible).toBe(false)
  })

  it.each([
    ['single', 'source'], ['single', 'schema'],
    ['batch', 'source'], ['batch', 'schema']
  ])('invalidates an open %s filter editor after changing %s', async (mode, changed) => {
    const vm = await readyWizard([order, customer])
    vm.openBatchFilterDialog()
    vm.filterDialog.value = 'status = 1'
    vm.applyFilterDialog()
    if (mode === 'single') vm.openFilterDialog(order)
    else vm.openBatchFilterDialog()
    vm.filterDialog.value = 'status = 2'

    const currentRows = [order, customer].map(row => ({
      ...row, schema: changed === 'schema' ? 'archive' : 'public'
    }))
    api.getSourceTables.mockResolvedValue(currentRows)
    if (changed === 'source') {
      vm.form.srcSourceId = 2
      await vm.onSrcSourceChange()
      await vm.loadTables()
    } else {
      vm.form.srcSchema = ['archive']
      await vm.onSrcSchemaChange()
    }
    vm.onTableSelect(currentRows)
    vm.applyFilterDialog()

    expect(vm.filterDialog.visible).toBe(false)
    expect(vm.filterDialog.targetKeys).toEqual([])
    expect(vm.filterConfiguredCount).toBe(0)
    currentRows.forEach(row => expect(vm.getFilterConfig(row)).toBe(''))
  })

  it('clears batch filters with whitespace without removing time ranges', async () => {
    const vm = await readyWizard([order, customer])
    for (const row of [order, customer]) {
      vm.openTimeDialog(row)
      vm.timeDialog.timeField = 'created_at'
      vm.timeDialog.timeStart = '2026-01-01 00:00:00'
      vm.applyTimeDialog()
    }
    vm.openBatchFilterDialog()
    vm.filterDialog.value = 'status = 1'
    vm.applyFilterDialog()
    vm.openBatchFilterDialog()
    vm.filterDialog.value = ' \t\n '
    vm.applyFilterDialog()

    for (const row of [order, customer]) {
      expect(vm.getFilterConfig(row)).toBe('')
      expect(vm.getTimeConfig(row)).toMatchObject({
        timeField: 'created_at', timeStart: '2026-01-01 00:00:00'
      })
    }
    await vm.runPreflight()
    await vm.submitProject()
    expect(api.createCheckedProject.mock.calls[0][0].configuration.tasks).toHaveLength(2)
    for (const task of api.createCheckedProject.mock.calls[0][0].configuration.tasks) {
      expect(task.whereCondition).toBeNull()
      expect(task.timeField).toBe('created_at')
    }
  })

  it('locks filter apply, clear and batch configuration while creating a project', async () => {
    const vm = await readyWizard()
    vm.openFilterDialog(order)
    vm.filterDialog.value = 'status = 1'
    vm.applyFilterDialog()
    vm.openFilterDialog(order)
    vm.filterDialog.value = 'status = 2'
    const response = deferred()
    api.createCheckedProject.mockReturnValueOnce(response.promise)
    await vm.runPreflight()
    const pending = vm.submitProject()

    expect(vm.submitting).toBe(true)
    vm.applyFilterDialog()
    vm.clearFilterConfig(order)
    vm.openBatchFilterDialog()
    expect(vm.getFilterConfig(order)).toBe('status = 1')
    expect(vm.filterDialog.mode).toBe('single')

    response.resolve({ id: 77 })
    await pending
    expect(api.createCheckedProject.mock.calls[0][0].configuration.tasks[0].whereCondition).toBe('status = 1')
  })

  it('reports the committed configuration if its filter changes during the request', async () => {
    const vm = await readyWizard()
    vm.openFilterDialog(order)
    vm.filterDialog.value = 'status = 1'
    vm.applyFilterDialog()
    const response = deferred()
    api.createCheckedProject.mockReturnValueOnce(response.promise)
    await vm.runPreflight()
    const pending = vm.submitProject()

    vm.tableFilterConfigs.set(vm.tableRowKey(order), 'status = 2')
    response.resolve({ id: 77 })
    await pending

    expect(api.batchCreateTasks).not.toHaveBeenCalled()
    expect(vm.submitError).toContain('wizard.m3.createdPreviousConfiguration')
    expect(api.push).not.toHaveBeenCalled()
  })

  it('keeps the sent filter payload unchanged after later configuration mutations', async () => {
    const vm = await readyWizard()
    vm.openFilterDialog(order)
    vm.filterDialog.value = 'status = 1'
    vm.applyFilterDialog()
    const response = deferred()
    api.createCheckedProject.mockReturnValueOnce(response.promise)
    await vm.runPreflight()
    const pending = vm.submitProject()
    await flushPromises()
    expect(api.createCheckedProject).toHaveBeenCalledTimes(1)

    const taskPayload = api.createCheckedProject.mock.calls[0][0].configuration.tasks[0]
    vm.tableFilterConfigs.set(vm.tableRowKey(order), 'status = 2')
    expect(taskPayload.whereCondition).toBe('status = 1')
    response.resolve({ id: 77 })
    await pending
    expect(taskPayload.whereCondition).toBe('status = 1')
  })

  it('rejects selected source tables that collide in the single destination namespace', async () => {
    const vm = await readyWizard([order, { schema: 'archive', tableName: 'ORDERS' }])
    await vm.runPreflight()
    await vm.submitProject()
    expect(api.createCheckedProject).not.toHaveBeenCalled()
    expect(api.batchCreateTasks).not.toHaveBeenCalled()
    expect(api.warning).toHaveBeenCalled()
  })

  it('does not use changed selection after project creation completes', async () => {
    const vm = await readyWizard()
    const response = deferred()
    api.createCheckedProject.mockReturnValueOnce(response.promise)
    await vm.runPreflight()
    const pending = vm.submitProject()
    expect(api.createCheckedProject).toHaveBeenCalledTimes(1)
    vm.form.destSourceId = 4
    await vm.onDestSourceChange()
    response.resolve({ id: 77 })
    await pending
    expect(api.batchCreateTasks).not.toHaveBeenCalled()
    expect(vm.submitError).toContain('wizard.m3.createdPreviousConfiguration')
    expect(api.push).not.toHaveBeenCalled()
  })

  it('ignores duplicate submit clicks while creation is pending', async () => {
    const vm = await readyWizard()
    const response = deferred()
    api.createCheckedProject.mockReturnValue(response.promise)
    await vm.runPreflight()
    const first = vm.submitProject()
    const second = vm.submitProject()
    expect(api.createCheckedProject).toHaveBeenCalledTimes(1)
    response.resolve({ id: 77 })
    await Promise.all([first, second])
    expect(api.createCheckedProject).toHaveBeenCalledTimes(1)
  })

  it('allows same-named source tables only when their explicit target schemas differ', async () => {
    const archived = { schema: 'archive', tableName: 'orders' }
    const vm = await readyWizard([order, archived])
    vm.destSchemaList.push('archive_target')
    vm.schemaMappings.set('public', 'target')
    vm.schemaMappings.set('archive', 'archive_target')
    expect(vm.validateSelectedTables()).toBe(true)
    vm.previewTable = vm.tableRowKey(archived)
    await vm.loadDDLPreview()
    expect(api.previewDDL.mock.calls[0][0].destSchema).toBe('archive_target')
    await vm.runPreflight()
    await vm.submitProject()
    expect(api.createCheckedProject.mock.calls[0][0].configuration.tasks.map(task => task.destSchema)).toEqual(['target', 'archive_target'])
    vm.schemaMappings.set('archive', 'target')
    expect(vm.validateSelectedTables()).toBe(false)
    expect(vm.preflightReport).toBeNull()
  })

  it('requires a current successful preflight before creating', async () => {
    const vm = await readyWizard()
    await vm.submitProject()
    expect(api.createCheckedProject).not.toHaveBeenCalled()
    api.preflightMigration.mockImplementationOnce(async configuration => ({
      version: 1, valid: false, planHash: 'b'.repeat(64), configuration, checks: [], tables: []
    }))
    expect(await vm.runPreflight()).toBe(false)
    await vm.submitProject()
    expect(api.createCheckedProject).not.toHaveBeenCalled()
  })

  it('discards a late preflight after the same configuration changes away and back', async () => {
    const vm = await readyWizard()
    const response = deferred()
    api.preflightMigration.mockReturnValueOnce(response.promise)
    const pending = vm.runPreflight()
    const configuration = api.preflightMigration.mock.calls[0][0]
    vm.form.description = 'changed'
    vm.form.description = ''
    response.resolve({ version: 1, valid: true, planHash: 'a'.repeat(64), configuration, checks: [], tables: [] })
    expect(await pending).toBe(false)
    expect(vm.preflightReport).toBeNull()
    expect(vm.preflightLoading).toBe(false)
  })

  it('reuses the exact creation key and payload after an unknown network result', async () => {
    const vm = await readyWizard()
    await vm.runPreflight()
    api.createCheckedProject.mockRejectedValueOnce(new Error('timeout'))
    await vm.submitProject()
    const first = api.createCheckedProject.mock.calls[0][0]
    expect(first.idempotencyKey).toMatch(/^[A-Za-z0-9_-]{16,64}$/)
    expect(vm.submitError).toContain('wizard.m3.createFailed')
    await vm.submitProject()
    expect(api.createCheckedProject.mock.calls[1][0]).toEqual(first)
    expect(api.push).toHaveBeenCalledWith('/project')
  })

  it('exports only versioned configuration and imports mappings, filters and time ranges with a fresh preflight required', async () => {
    const vm = await readyWizard()
    vm.openFilterDialog(order)
    vm.filterDialog.value = 'status = 1\nOR status = 2'
    vm.applyFilterDialog()
    vm.openTimeDialog(order)
    vm.timeDialog.timeField = 'created_at'
    vm.timeDialog.timeStart = '2026-01-01 00:00:00'
    vm.applyTimeDialog()
    await vm.runPreflight()
    const template = vm.buildTemplate()
    expect(Object.keys(template)).toEqual(['format', 'version', 'configuration', 'schemaMappings'])
    expect(JSON.stringify(template)).not.toContain('planHash')
    expect(JSON.stringify(template)).not.toContain('password')
    vm.tableTimeConfigs.clear()
    vm.tableFilterConfigs.clear()
    expect(await vm.importTemplate(JSON.stringify(template))).toBe(true)
    expect(vm.getFilterConfig(order)).toBe('status = 1\nOR status = 2')
    expect(vm.getTimeConfig(order)).toMatchObject({ timeField: 'created_at', timeStart: '2026-01-01 00:00:00' })
    expect(vm.preflightReport).toBeNull()
    expect(vm.currentStep).toBe(2)
  })

  it.each(['credential', 'staleReport', 'version', 'zeroBatch', 'mixedMode'])('rejects a template with %s instead of silently losing or trusting fields', async kind => {
    const vm = await readyWizard()
    const template = vm.buildTemplate()
    if (kind === 'credential') template.configuration.project.password = 'must-not-import'
    if (kind === 'staleReport') template.preflight = { valid: true }
    if (kind === 'version') template.version = 2
    if (kind === 'zeroBatch') template.configuration.tasks[0].batchSize = 0
    if (kind === 'mixedMode') template.configuration.tasks.push({ ...template.configuration.tasks[0], srcTable: 'customers', destTable: 'customers', migrateMode: 1 })
    expect(await vm.importTemplate(JSON.stringify(template))).toBe(false)
    expect(vm.templateError).toContain('wizard.m3.invalidTemplate')
    expect(api.getSourceSchemas).toHaveBeenCalledTimes(2)
  })

  it('rejects a template whose referenced table has disappeared without changing the current selection', async () => {
    const vm = await readyWizard()
    const template = vm.buildTemplate()
    api.getSourceTables.mockResolvedValueOnce([])
    expect(await vm.importTemplate(JSON.stringify(template))).toBe(false)
    expect(vm.selectedTables).toEqual([order])
    expect(vm.templateError).toContain('wizard.m3.templateMetadataChanged')
  })
})

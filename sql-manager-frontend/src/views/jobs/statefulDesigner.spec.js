import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { readFileSync } from 'node:fs'
import path from 'node:path'
import { flushPromises, mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import { nextTick, reactive } from 'vue'
import FlowDesigner from './FlowDesigner.vue'
import { cloneJson } from './flowDefinition'
import zh from '@/i18n/locales/zh-CN'
import en from '@/i18n/locales/en-US'

const api = vi.hoisted(() => ({
  getFlows: vi.fn(), getFlow: vi.fn(), createFlow: vi.fn(), saveFlowDraft: vi.fn(), validateFlow: vi.fn(), validateFlowVersion: vi.fn(), publishFlow: vi.fn(),
  getEtlEnvironment: vi.fn(), resolveEtlDataSource: vi.fn(),
  cloneFlow: vi.fn(), importFlow: vi.fn(), exportFlow: vi.fn(), restoreFlowVersion: vi.fn(),
  getFlowVersions: vi.fn(), getFlowVersion: vi.fn(), getFlowRuns: vi.fn(), getEtlRun: vi.fn(), getEtlRunArtifacts: vi.fn(), downloadEtlArtifact: vi.fn(), getEtlRunRejectArtifact: vi.fn(), downloadEtlRejectArtifact: vi.fn(), startFlowRun: vi.fn(), cancelEtlRun: vi.fn(),
  uploadEtlFile: vi.fn(), getEtlFileUpload: vi.fn(), getEtlFile: vi.fn(),
  isEtlUuid: vi.fn(() => true), startFlowPreview: vi.fn(), getFlowPreview: vi.fn(), cancelFlowPreview: vi.fn(),
  getSourceList: vi.fn(), getSourceSchemas: vi.fn(), getSourceTables: vi.fn(), getSourceColumns: vi.fn(),
  push: vi.fn(), replace: vi.fn(), confirm: vi.fn(), leave: null, update: null, user: null, route: null
}))
vi.mock('@/api/etl', () => ({ getFlows: api.getFlows, getFlow: api.getFlow, createFlow: api.createFlow, saveFlowDraft: api.saveFlowDraft, validateFlow: api.validateFlow, validateFlowVersion: api.validateFlowVersion, publishFlow: api.publishFlow, getEtlEnvironment: api.getEtlEnvironment, resolveEtlDataSource: api.resolveEtlDataSource, getFlowVersions: api.getFlowVersions, getFlowVersion: api.getFlowVersion, getFlowRuns: api.getFlowRuns, getEtlRun: api.getEtlRun, getEtlRunArtifacts: api.getEtlRunArtifacts, downloadEtlArtifact: api.downloadEtlArtifact, getEtlRunRejectArtifact: api.getEtlRunRejectArtifact, downloadEtlRejectArtifact: api.downloadEtlRejectArtifact, startFlowRun: api.startFlowRun, cancelEtlRun: api.cancelEtlRun, uploadEtlFile: api.uploadEtlFile, getEtlFileUpload: api.getEtlFileUpload, getEtlFile: api.getEtlFile, isEtlUuid: api.isEtlUuid, startFlowPreview: api.startFlowPreview, getFlowPreview: api.getFlowPreview, cancelFlowPreview: api.cancelFlowPreview, cloneFlow: api.cloneFlow, importFlow: api.importFlow, exportFlow: api.exportFlow, restoreFlowVersion: api.restoreFlowVersion }))
vi.mock('@/api/datasource', () => ({ getSourceList: api.getSourceList, getSourceSchemas: api.getSourceSchemas, getSourceTables: api.getSourceTables, getSourceColumns: api.getSourceColumns }))
vi.mock('@/api/etlAsset', () => ({ etlAssetApi: { catalog: vi.fn(), getFlowScope: vi.fn(), getFlowVersionRefs: vi.fn(), setFlowVersionRefs: vi.fn() } }))
vi.mock('@/stores/user', () => ({ useUserStore: () => api.user }))
vi.mock('vue-router', () => ({ useRoute: () => api.route, useRouter: () => ({ push: api.push, replace: api.replace }), onBeforeRouteLeave: guard => { api.leave = guard }, onBeforeRouteUpdate: guard => { api.update = guard } }))
vi.mock('element-plus', () => ({ ElMessageBox: { confirm: api.confirm } }))

const realElementPlus = await vi.importActual('element-plus')
const flowId = 'f0b9850b-1101-435d-8cd2-94e7ca0bfe01'
const assetId = '8c494b30-0c0f-8a72-aeca-8edfa007bd83'
const targetColumns = [{ columnName: 'order_id', dataType: 4, primaryKey: true, nullable: false }, { columnName: 'title', dataType: 12, primaryKey: false, nullable: true }]

/** A saved FILE_SOURCE → MAP → JDBC_SINK chain: the only topology that accepts stateful operators. */
function statefulFlow() {
  return { id: flowId, revision: 3, name: 'Stateful job', description: '', definitionHash: 'hash', definition: {
    protocolVersion: 2,
    nodes: [
      { id: 'source', kind: 'FILE_SOURCE', config: { assetId, format: 'CSV', fields: [
        { name: 'record_id', type: 'INT64', nullable: false },
        { name: 'label', type: 'STRING', nullable: true, maxLength: 255 },
        { name: 'amount', type: 'DECIMAL', nullable: true, precision: 20, scale: 4 },
        { name: 'blob', type: 'BINARY', nullable: true, maxLength: 64 }
      ] } },
      { id: 'map_first', kind: 'MAP', config: { mappings: [
        { source: 'record_id', target: 'order_id' },
        { source: 'label', target: 'title' },
        { source: 'amount', target: 'total' },
        { source: 'blob', target: 'payload' }
      ] } },
      { id: 'sink', kind: 'JDBC_SINK', config: { dataSourceId: 3, schema: 'archive', table: 'orders_copy', writeMode: 'INSERT', batchSize: 200, maxRows: 10000, timeoutSeconds: 300, maxValueBytes: 65536 } }
    ],
    edges: [
      { id: 'edge_1', source: 'source', sourcePort: 'out', target: 'map_first', targetPort: 'in' },
      { id: 'edge_2', source: 'map_first', sourcePort: 'out', target: 'sink', targetPort: 'in' }
    ]
  } }
}

let wrapper
const setupState = () => wrapper.vm.$.setupState

async function render({ realWidgets = false, locale = 'zh-CN', viewer = false } = {}) {
  if (viewer) { api.user.userRole = 'VIEWER'; api.user.canOperate = false }
  const elementPlus = realWidgets ? realElementPlus : null
  wrapper = mount(FlowDesigner, { attachTo: realWidgets ? document.body : undefined, global: {
    plugins: [createI18n({ legacy: false, locale, messages: { 'zh-CN': zh, 'en-US': en } }), ...(elementPlus ? [elementPlus.default] : [])],
    stubs: realWidgets ? {} : {
      ElDropdown: true, ElDropdownMenu: true, ElDropdownItem: true, ElDrawer: true,
      ElForm: true, ElFormItem: true, ElDialog: true, ElCard: true, ElAlert: true, ElButton: true, ElTag: true, ElSwitch: true,
      ElSelect: true, ElOption: true, ElInput: true, ElInputNumber: true, ElTable: true, ElTableColumn: true, ElPagination: true, RouterLink: true
    },
    directives: realWidgets ? {} : { loading: {} }
  } })
  await flushPromises()
  return setupState()
}

const panelFor = id => wrapper.get(`[id="node-panel-chain%3A${id}"]`)

beforeEach(() => {
  Object.values(api).forEach(value => { if (vi.isMockFunction(value)) value.mockReset() })
  localStorage.clear()
  localStorage.setItem('token', 'session-A')
  api.user = reactive({ token: 'session-A', sessionRevision: 1, userInfo: { id: 7 }, userRole: 'DBA', canOperate: true, isIdentityReady: true })
  api.route = reactive({ name: 'FlowDesigner', params: { id: flowId }, fullPath: `/jobs/${flowId}` })
  api.getFlow.mockResolvedValue(statefulFlow())
  api.getFlowVersions.mockResolvedValue({ page: 1, pageSize: 20, total: 0, records: [] })
  api.getFlowRuns.mockResolvedValue({ page: 1, pageSize: 20, total: 0, records: [] })
  api.getSourceList.mockResolvedValue({ records: [{ id: 3, name: 'PG target', dbType: 'POSTGRESQL' }], total: 1 })
  api.getSourceSchemas.mockResolvedValue(['archive'])
  api.getSourceTables.mockResolvedValue([{ tableName: 'orders_copy', schema: 'archive' }])
  api.getSourceColumns.mockResolvedValue(cloneJson(targetColumns))
  api.getEtlEnvironment.mockResolvedValue({ code: 'dev', name: 'Development', resolution: 'DATA_SOURCE_NAME' })
  api.resolveEtlDataSource.mockImplementation(ref => Promise.resolve({ ref,
    dataSource: { id: 3, name: ref, dbType: 'POSTGRESQL' }, configurationHash: 'f'.repeat(64) }))
  api.validateFlowVersion.mockResolvedValue({ valid: true, versionId: 'version-1', versionNo: 1, draftRevision: 3,
    binding: { schemaVersion: 1, environment: { code: 'dev', name: 'Development', resolution: 'DATA_SOURCE_NAME' }, entries: [] },
    environment: { code: 'dev', name: 'Development', resolution: 'DATA_SOURCE_NAME' }, matchesStoredBinding: true })
  api.saveFlowDraft.mockImplementation((id, body) => Promise.resolve({ ...statefulFlow(), id, revision: body.expectedRevision + 1, definition: cloneJson(body.definition) }))
  api.validateFlow.mockResolvedValue({ valid: true, draftRevision: 3, protocolVersion: 2, plan: {} })
  api.publishFlow.mockResolvedValue({ id: 'version-1', flowId, versionNo: 1, draftRevision: 3, snapshotHash: 'immutable-hash' })
  api.getEtlFile.mockResolvedValue({ assetId, sizeBytes: 12, sha256: 'a'.repeat(64) })
  api.getEtlFileUpload.mockRejectedValue(Object.assign(new Error('404'), { response: { status: 404 } }))
  api.getEtlRunArtifacts.mockResolvedValue([])
  api.getEtlRunRejectArtifact.mockResolvedValue(null)
  api.push.mockResolvedValue(undefined)
  api.replace.mockResolvedValue(undefined)
  api.confirm.mockRejectedValue('cancel')
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} })
  vi.stubGlobal('matchMedia', () => ({ matches: false, addEventListener: vi.fn(), removeEventListener: vi.fn() }))
})
afterEach(() => { wrapper?.unmount(); wrapper = null; vi.unstubAllGlobals(); vi.restoreAllMocks(); document.body.innerHTML = '' })

describe('stateful operator designer', () => {
  it('adds, edits and saves an exact SORT configuration', async () => {
    const vm = await render()
    expect(vm.supported).toBe(true)
    vm.addChainStep('SORT')
    const index = vm.form.chain.steps.length - 1
    const id = vm.form.chain.steps[index].id
    expect(vm.form.chain.steps[index].kind).toBe('SORT')
    // The new step binds the first legal input field instead of leaving a blank draft.
    expect(vm.form.chain.steps[index].config.keys[0].field).toBe('order_id')
    vm.updateSortKey(index, 0, 'direction', 'DESC')
    vm.updateSortKey(index, 0, 'nulls', 'FIRST')
    vm.addSortKey(index)
    vm.updateSortKey(index, 1, 'field', 'title')
    vm.updateStatefulBudget(index, 'maxRows', 500)
    vm.updateStatefulBudget(index, 'maxBufferBytes', 2048)
    expect(vm.chainDraftError).toBe('')
    await vm.saveDraft()
    expect(api.saveFlowDraft).toHaveBeenCalledTimes(1)
    expect(api.saveFlowDraft.mock.calls[0][1].definition.nodes.find(node => node.id === id)).toEqual({ id, kind: 'SORT', config: {
      keys: [{ field: 'order_id', direction: 'DESC', nulls: 'FIRST' }, { field: 'title', direction: 'ASC', nulls: 'LAST' }],
      maxRows: 500, maxBufferBytes: 2048
    } })
  })

  it('adds, edits and saves an exact DEDUP configuration', async () => {
    const vm = await render()
    vm.addChainStep('DEDUP')
    const index = vm.form.chain.steps.length - 1
    const id = vm.form.chain.steps[index].id
    expect(vm.form.chain.steps[index].config).toEqual({ keys: ['order_id'], keep: 'FIRST', maxRows: 10000, maxBufferBytes: 8388608 })
    vm.addDedupKey(index)
    vm.updateDedupKey(index, 1, 'title')
    vm.updateStatefulBudget(index, 'maxRows', 25)
    expect(vm.chainDraftError).toBe('')
    await vm.saveDraft()
    expect(api.saveFlowDraft.mock.calls[0][1].definition.nodes.find(node => node.id === id).config).toEqual({
      keys: ['order_id', 'title'], keep: 'FIRST', maxRows: 25, maxBufferBytes: 8388608
    })
  })

  it('adds, edits and saves an exact GROUP_BY configuration and exposes its output schema', async () => {
    const vm = await render()
    vm.addChainStep('GROUP_BY')
    const index = vm.form.chain.steps.length - 1
    const id = vm.form.chain.steps[index].id
    expect(vm.form.chain.steps[index].config).toEqual({
      groupBy: [], aggregates: [{ name: 'row_count', function: 'COUNT' }], maxGroups: 10000, maxStateBytes: 8388608
    })
    // A global aggregate replaces the schema with the aggregate columns only.
    expect(vm.chainOutputFields.map(field => field.name)).toEqual(['row_count'])
    vm.addGroupByField(index)
    vm.updateGroupByField(index, 0, 'title')
    vm.addAggregate(index)
    vm.updateAggregate(index, 1, 'function', 'SUM')
    vm.updateAggregate(index, 1, 'field', 'total')
    vm.updateStatefulBudget(index, 'maxGroups', 40)
    vm.updateStatefulBudget(index, 'maxStateBytes', 4096)
    expect(vm.chainDraftError).toBe('')
    // Grouping fields first, then the aggregates in declared order (contract §6).
    expect(vm.chainOutputFields).toEqual([
      { name: 'title', type: 'STRING', nullable: true, maxLength: 255 },
      { name: 'row_count', type: 'INT64', nullable: false },
      { name: 'row_count_2', type: 'DECIMAL', precision: 38, scale: 4, nullable: true }
    ])
    await vm.saveDraft()
    expect(api.saveFlowDraft.mock.calls[0][1].definition.nodes.find(node => node.id === id).config).toEqual({
      groupBy: ['title'],
      aggregates: [{ name: 'row_count', function: 'COUNT' }, { name: 'row_count_2', function: 'SUM', field: 'total' }],
      maxGroups: 40, maxStateBytes: 4096
    })
  })

  it.each([
    ['SORT with an unbound key', 'SORT', config => { config.keys[0].field = '' }],
    ['SORT with no keys', 'SORT', config => { config.keys = [] }],
    ['SORT with a bad direction', 'SORT', config => { config.keys[0].direction = 'UP' }],
    ['SORT with an out-of-range budget', 'SORT', config => { config.maxRows = 0 }],
    ['DEDUP with keep LAST', 'DEDUP', config => { config.keep = 'LAST' }],
    ['DEDUP with an empty key', 'DEDUP', config => { config.keys = [''] }],
    ['DEDUP with duplicate keys', 'DEDUP', config => { config.keys = ['order_id', 'order_id'] }],
    ['GROUP_BY with no aggregates', 'GROUP_BY', config => { config.aggregates = [] }],
    ['GROUP_BY with an empty aggregate name', 'GROUP_BY', config => { config.aggregates[0].name = '' }],
    ['GROUP_BY with SUM over STRING', 'GROUP_BY', config => { config.aggregates[0] = { name: 'total', function: 'SUM', field: 'title' } }],
    ['GROUP_BY with a missing aggregate field', 'GROUP_BY', config => { config.aggregates[0] = { name: 'total', function: 'SUM', field: 'missing' } }],
    ['GROUP_BY with an aggregate colliding with a grouping field', 'GROUP_BY', config => { config.groupBy = ['title']; config.aggregates[0].name = 'title' }],
    ['GROUP_BY with an out-of-range budget', 'GROUP_BY', config => { config.maxStateBytes = 1023 }]
  ])('blocks save, preflight and publish for %s', async (_label, kind, mutate) => {
    const vm = await render()
    vm.addChainStep(kind)
    mutate(vm.form.chain.steps.at(-1).config)
    expect(vm.chainDraftError).not.toBe('')
    expect(vm.draftBody).toBeNull()
    await vm.saveDraft(); await vm.preflight(); await vm.publish()
    expect(api.saveFlowDraft).not.toHaveBeenCalled()
    expect(api.validateFlow).not.toHaveBeenCalled()
    expect(api.publishFlow).not.toHaveBeenCalled()
  })

  it('refuses invalid selections instead of writing an unsaveable draft', async () => {
    const vm = await render()
    vm.addChainStep('SORT')
    let index = vm.form.chain.steps.length - 1
    // BINARY is not a legal sort key, and a key that is not in the input is not selectable.
    vm.updateSortKey(index, 0, 'field', 'payload')
    expect(vm.form.chain.steps[index].config.keys[0].field).toBe('order_id')
    vm.updateSortKey(index, 0, 'field', 'missing')
    expect(vm.form.chain.steps[index].config.keys[0].field).toBe('order_id')
    vm.updateSortKey(index, 0, 'direction', 'UP')
    vm.updateSortKey(index, 0, 'nulls', 'MIDDLE')
    expect(vm.form.chain.steps[index].config.keys[0]).toEqual({ field: 'order_id', direction: 'ASC', nulls: 'LAST' })
    // A duplicate key is refused; the last key cannot be removed.
    vm.addSortKey(index)
    vm.updateSortKey(index, 1, 'field', 'order_id')
    expect(vm.form.chain.steps[index].config.keys).toHaveLength(2)
    vm.removeSortKey(index, 1)
    vm.removeSortKey(index, 0)
    expect(vm.form.chain.steps[index].config.keys).toHaveLength(1)
    vm.removeChainStep(index)
    vm.addChainStep('GROUP_BY')
    index = vm.form.chain.steps.length - 1
    vm.addGroupByField(index)
    vm.updateGroupByField(index, 0, 'title')
    vm.updateAggregate(index, 0, 'name', 'title')
    expect(vm.form.chain.steps[index].config.aggregates[0].name).toBe('row_count')
    // SUM only offers INT64/DECIMAL inputs.
    vm.updateAggregate(index, 0, 'function', 'SUM')
    expect(vm.chainAggregateFields(index, 'SUM').map(field => field.name)).toEqual(['order_id', 'total'])
    vm.updateAggregate(index, 0, 'field', 'title')
    expect(vm.form.chain.steps[index].config.aggregates[0].field).toBe('order_id')
    expect(vm.chainDraftError).toBe('')
  })

  it('hides the stateful kinds for a file sink and keeps the existing steps intact', async () => {
    const vm = await render()
    expect(vm.allowedChainStepKinds).toEqual(expect.arrayContaining(['SORT', 'DEDUP', 'GROUP_BY']))
    vm.changeSinkKind('FILE_SINK')
    expect(vm.allowedChainStepKinds).not.toEqual(expect.arrayContaining(['SORT', 'DEDUP', 'GROUP_BY']))
    expect(vm.form.chain.steps.map(step => step.kind)).toEqual(['MAP'])
    // The kind is not offered, so it cannot be added to a file-output chain.
    vm.addChainStep('SORT')
    expect(vm.form.chain.steps.map(step => step.kind)).toEqual(['MAP'])
  })

  it.each(['zh-CN', 'en-US'])('renders labelled SORT, DEDUP and GROUP_BY controls in %s', async locale => {
    const messages = locale === 'en-US' ? en : zh
    const vm = await render({ realWidgets: true, locale })
    const labels = []
    for (const [kind, hint] of [['SORT', 'sortHint'], ['DEDUP', 'dedupHint'], ['GROUP_BY', 'groupByHint']]) {
      vm.addChainStep(kind)
      await nextTick()
      const step = vm.form.chain.steps.at(-1)
      const panel = panelFor(step.id)
      // Every stateful control (select combobox, text input, number input) carries its own label.
      const controls = panel.findAll('.stateful-row input, .stateful-budget input')
      expect(controls.length).toBeGreaterThan(0)
      for (const input of controls) {
        expect(input.attributes('aria-label')).toBeTruthy()
        labels.push(input.attributes('aria-label'))
      }
      expect(panel.text()).toContain(messages.jobs.chain[hint])
      // The grouping-field row only exists once a grouping field is added.
      if (kind === 'GROUP_BY') {
        vm.addGroupByField(vm.form.chain.steps.length - 1)
        await nextTick()
        const groupInput = panelFor(step.id).get(`[data-testid="chain-group-field-${vm.form.chain.steps.length - 1}-0"] input`)
        expect(groupInput.attributes('aria-label')).toBe(messages.jobs.chain.groupByField)
        labels.push(groupInput.attributes('aria-label'))
      }
    }
    for (const label of [messages.jobs.chain.sortKeyField, messages.jobs.chain.sortDirection, messages.jobs.chain.sortNulls,
      messages.jobs.chain.dedupKeyField, messages.jobs.chain.groupByField, messages.jobs.chain.aggregateName,
      messages.jobs.chain.aggregateFunction, messages.jobs.chain.aggregateField, messages.jobs.chain.bufferedRows,
      messages.jobs.chain.bufferedBytes, messages.jobs.chain.groupBudget, messages.jobs.chain.stateBudget]) {
      expect(labels).toContain(label)
    }
    expect(wrapper.text()).toContain(messages.jobs.chain.dedupKeepFirst)
  })

  it('shows the localized error and blocks the save button for an unbound key', async () => {
    const vm = await render({ realWidgets: true })
    vm.addChainStep('DEDUP')
    await nextTick()
    const index = vm.form.chain.steps.length - 1
    const step = vm.form.chain.steps[index]
    vm.updateDedupKey(index, 0, '')
    await nextTick()
    expect(vm.chainDraftError).toBe(zh.jobs.chain.dedupInvalid)
    expect(panelFor(step.id).get(`[id="chain-stateful-error-${index}"]`).text()).toBe(zh.jobs.chain.dedupInvalid)
    expect(wrapper.get('[data-testid="save-flow"]').element.disabled).toBe(true)
    expect(panelFor(step.id).get(`[data-testid="chain-dedup-field-${index}-0"] input`).attributes('aria-label')).toBe(zh.jobs.chain.dedupKeyField)
  })

  it('keeps the stateful controls read-only for viewers', async () => {
    const vm = await render({ viewer: true })
    expect(vm.editorLocked).toBe(true)
    expect(vm.form.chain.steps.map(step => step.kind)).toEqual(['MAP'])
  })

  it('lays the stateful rows out with responsive classes only, never fixed inline widths', async () => {
    const vm = await render({ realWidgets: true })
    for (const kind of ['SORT', 'DEDUP', 'GROUP_BY']) {
      vm.addChainStep(kind)
      await nextTick()
      const panel = panelFor(vm.form.chain.steps.at(-1).id)
      for (const row of panel.findAll('.stateful-row')) {
        expect(row.attributes('style')).toBeUndefined()
        expect(row.classes()).toContain('stateful-row')
      }
      for (const grid of panel.findAll('.stateful-fields')) expect(grid.attributes('style')).toBeUndefined()
      // Element Plus widgets are width:100% inside their grid cell, so no row can force a min width.
      for (const widget of panel.findAll('.el-select, .el-input-number')) expect(widget.attributes('style') ?? '').not.toMatch(/width:\s*\d+px/)
    }
  })

  it('collapses every stateful grid to one column below 767px and uses no fixed pixel row width', async () => {
    // jsdom performs no layout, so the narrow-viewport guarantee is pinned at the stylesheet level:
    // fluid minmax(0, 1fr) tracks everywhere plus a single-column override under 767px.
    const source = readFileSync(path.resolve(process.cwd(), 'src/views/jobs/FlowDesigner.vue'), 'utf8')
    const style = source.slice(source.indexOf('<style scoped>'))
    expect(style).toContain('.stateful-fields { display: grid; gap: var(--workbench-space-2); flex: 1 1 240px; min-width: 0; }')
    expect(style).toMatch(/\.stateful-sort-fields, \.aggregate-fields \{ grid-template-columns: repeat\(3, minmax\(0, 1fr\)\); \}/)
    expect(style).toMatch(/@media \(max-width: 767px\) \{[\s\S]*\.stateful-sort-fields, \.aggregate-fields, \.stateful-budget \{ grid-template-columns: minmax\(0, 1fr\); \}/)
    // No stateful rule may declare a fixed row or track width that could exceed a 390px viewport.
    for (const line of style.split('\n').filter(item => item.includes('stateful'))) {
      expect(line).not.toMatch(/(?:^|[^-])width:\s*\d+px/)
      expect(line).not.toMatch(/grid-template-columns:[^;]*\d+px/)
    }
  })

  it('saves a stateful chain next to the existing operators and reads it back unchanged', async () => {
    const vm = await render()
    vm.addChainStep('GROUP_BY')
    vm.addGroupByField(vm.form.chain.steps.length - 1)
    vm.updateGroupByField(vm.form.chain.steps.length - 1, 0, 'title')
    vm.addChainStep('SORT')
    const sortIndex = vm.form.chain.steps.length - 1
    vm.updateSortKey(sortIndex, 0, 'field', 'row_count')
    await vm.saveDraft()
    const body = api.saveFlowDraft.mock.calls[0][1]
    expect(body.definition.nodes.map(node => node.kind)).toEqual(['FILE_SOURCE', 'MAP', 'GROUP_BY', 'SORT', 'JDBC_SINK'])
    expect(vm.supported).toBe(true)
    expect(vm.form.chain.steps.map(step => step.kind)).toEqual(['MAP', 'GROUP_BY', 'SORT'])
    expect(vm.dirty).toBe(false)
    // The aggregate column is addressable by the downstream SORT step.
    expect(vm.chainInputFields(2).map(field => field.name)).toEqual(['title', 'row_count'])
  })
})

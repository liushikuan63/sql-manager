import { captureAiPage } from '@/components/ai/aiBridge'
import { buildFlowStart } from './flowTemplates'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createHash, webcrypto } from 'node:crypto'
import { readFileSync } from 'node:fs'
import path from 'node:path'
import { defineComponent, h, nextTick, reactive } from 'vue'
import { DOMWrapper, flushPromises, mount, shallowMount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import FlowDesigner from './FlowDesigner.vue'
import FlowList from './FlowList.vue'
import FileDagEditor from './FileDagEditor.vue'
import VisualFlowCanvas from './VisualFlowCanvas.vue'
import { cloneJson, createFileDagDefinition, draftPayload, emptyDraft, fileOutputFormat } from './flowDefinition'
import { isEtlExactNumber, parseEtlJson, stringifyEtlJson } from '@/utils/etlJson'
import zh from '@/i18n/locales/zh-CN'
import en from '@/i18n/locales/en-US'

const api = vi.hoisted(() => ({
  catalog: vi.fn(), listEtlSecrets: vi.fn(), getFlowScope: vi.fn(), getFlowVersionRefs: vi.fn(), setFlowVersionRefs: vi.fn(),
  getFlows: vi.fn(), getFlow: vi.fn(), createFlow: vi.fn(), saveFlowDraft: vi.fn(), validateFlow: vi.fn(), validateFlowVersion: vi.fn(), publishFlow: vi.fn(),
  diffFlowPromotion: vi.fn(), diffFlowSchema: vi.fn(), createFlowRelease: vi.fn(), getFlowReleases: vi.fn(), rollbackFlowRelease: vi.fn(),
  previewTargetTable: vi.fn(), createTargetTable: vi.fn(),
  getEtlEnvironment: vi.fn(), resolveEtlDataSource: vi.fn(),
  cloneFlow: vi.fn(), importFlow: vi.fn(), exportFlow: vi.fn(), restoreFlowVersion: vi.fn(),
  getFlowVersions: vi.fn(), getFlowVersion: vi.fn(), getFlowRuns: vi.fn(), getEtlRun: vi.fn(), getEtlRunArtifacts: vi.fn(), downloadEtlArtifact: vi.fn(), getEtlRunRejectArtifact: vi.fn(), downloadEtlRejectArtifact: vi.fn(), startFlowRun: vi.fn(), cancelEtlRun: vi.fn(),
  uploadEtlFile: vi.fn(), getEtlFileUpload: vi.fn(), getEtlFile: vi.fn(),
  isEtlUuid: vi.fn(() => true), startFlowPreview: vi.fn(), getFlowPreview: vi.fn(), cancelFlowPreview: vi.fn(),
  getSourceList: vi.fn(), getSourceSchemas: vi.fn(), getSourceTables: vi.fn(), getSourceColumns: vi.fn(),
  push: vi.fn(), replace: vi.fn(), confirm: vi.fn(), leave: null, update: null, user: null, route: null
}))
vi.mock('@/api/etl', () => ({ previewTargetTable: api.previewTargetTable, createTargetTable: api.createTargetTable, listEtlSecrets: api.listEtlSecrets, getFlows: api.getFlows, getFlow: api.getFlow, createFlow: api.createFlow, saveFlowDraft: api.saveFlowDraft, validateFlow: api.validateFlow, validateFlowVersion: api.validateFlowVersion, publishFlow: api.publishFlow, diffFlowPromotion: api.diffFlowPromotion, createFlowRelease: api.createFlowRelease, getFlowReleases: api.getFlowReleases, rollbackFlowRelease: api.rollbackFlowRelease, getEtlEnvironment: api.getEtlEnvironment, resolveEtlDataSource: api.resolveEtlDataSource, getFlowVersions: api.getFlowVersions, getFlowVersion: api.getFlowVersion, getFlowRuns: api.getFlowRuns, getEtlRun: api.getEtlRun, getEtlRunArtifacts: api.getEtlRunArtifacts, downloadEtlArtifact: api.downloadEtlArtifact, getEtlRunRejectArtifact: api.getEtlRunRejectArtifact, downloadEtlRejectArtifact: api.downloadEtlRejectArtifact, startFlowRun: api.startFlowRun, cancelEtlRun: api.cancelEtlRun, uploadEtlFile: api.uploadEtlFile, getEtlFileUpload: api.getEtlFileUpload, getEtlFile: api.getEtlFile, isEtlUuid: api.isEtlUuid, startFlowPreview: api.startFlowPreview, getFlowPreview: api.getFlowPreview, cancelFlowPreview: api.cancelFlowPreview, cloneFlow: api.cloneFlow, importFlow: api.importFlow, exportFlow: api.exportFlow, restoreFlowVersion: api.restoreFlowVersion, diffFlowSchema: api.diffFlowSchema }))
vi.mock('@/api/datasource', () => ({ getSourceList: api.getSourceList, getSourceSchemas: api.getSourceSchemas, getSourceTables: api.getSourceTables, getSourceColumns: api.getSourceColumns }))
vi.mock('@/api/etlAsset', () => ({ etlAssetApi: api }))
vi.mock('@/stores/user', () => ({ useUserStore: () => api.user }))
vi.mock('vue-router', () => ({ useRoute: () => api.route, useRouter: () => ({ push: api.push, replace: api.replace }), onBeforeRouteLeave: guard => { api.leave = guard }, onBeforeRouteUpdate: guard => { api.update = guard } }))
vi.mock('element-plus', () => ({ ElMessageBox: { confirm: api.confirm } }))

// Load the real widget fixture during collection. Its cold module transform can
// exceed the interaction timeout when the full suite starts workers together.
const realElementPlus = await vi.importActual('element-plus')

const Slot = defineComponent({ setup(_props, { slots }) { return () => h('div', [slots.header?.(), slots.default?.()]) } })
const Alert = defineComponent({ props: ['title', 'type'], setup(props) { return () => h('div', { 'data-type': props.type }, props.title) } })
const Button = defineComponent({ props: ['disabled', 'loading'], emits: ['click'], setup(props, { slots, emit }) { return () => h('button', { disabled: props.disabled || props.loading, onClick: () => emit('click') }, slots.default?.()) } })
const Table = defineComponent({ props: ['data'], setup(props) { return () => h('div', (props.data || []).map(row => h('div', JSON.stringify(row)))) } })
const widgets = {
  FlowNodeDialog: Slot, ElDropdown: Slot, ElDropdownMenu: Slot, ElDropdownItem: Slot, ElDrawer: Slot,
  ElForm: Slot, ElFormItem: Slot, ElDialog: true, ElCard: Slot, ElAlert: Alert, ElButton: Button, ElTag: Slot, ElSwitch: Slot,
  ElSelect: true, ElOption: true, ElInput: true, ElInputNumber: true, ElTable: Table, ElTableColumn: true, ElPagination: true, RouterLink: Slot
}
const deferred = () => {
  let resolve, reject
  const promise = new Promise((yes, no) => { resolve = yes; reject = no })
  return { promise, resolve, reject }
}
const flowId = 'f0b9850b-1101-435d-8cd2-94e7ca0bfe01'
const otherId = 'f0b9850b-1101-435d-8cd2-94e7ca0bfe02'
const versionId = '6ac2e052-98f4-4f6f-904f-d662f2c9197a'
const otherVersionId = '6ac2e052-98f4-4f6f-904f-d662f2c9197b'
const runId = '0d161abc-6641-452f-9f7b-fc62ed84ee39'
const publishedVersion = (overrides = {}) => ({ id: versionId, flowId, versionNo: 1, draftRevision: 3, protocolVersion: 1, ...overrides })
const serverRun = (status = 'QUEUED', overrides = {}) => ({ id: runId, flowId, versionId, versionNo: 1, status, executionGeneration: 1, steps: [], ...overrides })
const page = records => ({ page: 1, pageSize: 20, total: records.length, records })
function savedFlow(overrides = {}) {
  const draft = emptyDraft()
  draft.name = 'Orders job'
  draft.source = { dataSourceId: 1, schema: 'mysql_catalog', table: 'orders', whereCondition: 'id > 10' }
  draft.sink = { ...draft.sink, dataSourceId: 3, schema: 'archive', table: 'orders_copy' }
  draft.mappings = [{ source: 'id', target: 'order_id' }]
  return { id: flowId, revision: 3, definitionHash: 'hash', ...draftPayload(draft), ...overrides }
}
const columns = [{ columnName: 'id', dataType: 4, typeName: 'INTEGER', primaryKey: true, nullable: false }, { columnName: 'name', dataType: 12, primaryKey: false, nullable: true }]
const targetColumns = [{ columnName: 'order_id', dataType: 4, primaryKey: true, nullable: false }, { columnName: 'name', dataType: 12, primaryKey: false, nullable: true }]
const assetId = '8c494b30-0c0f-8a72-aeca-8edfa007bd83'
const otherAssetId = '8c494b30-0c0f-8a72-aeca-8edfa007bd84'
const fileText = 'id\n1\n'
const fileSha = createHash('sha256').update(fileText).digest('hex')
const asset = (overrides = {}) => ({ assetId, sizeBytes: fileText.length, sha256: fileSha, storageIdentity: 'server-storage-id', ...overrides })
function sourceFile(text = fileText, name = 'rows.csv') {
  const file = new File([text], name, { type: 'text/csv' })
  const buffer = new TextEncoder().encode(text).buffer
  Object.defineProperty(file, 'arrayBuffer', { value: vi.fn().mockImplementation(() => Promise.resolve(buffer.slice(0))) })
  return file
}
function savedFileFlow(overrides = {}) {
  const result = savedFlow()
  result.definition.nodes[0] = { id: 'source', kind: 'FILE_SOURCE', config: { assetId, format: 'CSV', fields: [
    { name: 'record_id', type: 'INT64', nullable: false }, { name: 'label', type: 'STRING', nullable: true, maxLength: 255 }
  ] } }
  result.definition.nodes[1].config.mappings = [{ source: 'record_id', target: 'order_id' }]
  return { ...result, ...overrides }
}
function savedChainFlow(overrides = {}) {
  const result = savedFileFlow()
  const source = cloneJson(result.definition.nodes[0].config)
  const sink = cloneJson(result.definition.nodes[2].config)
  result.definition = {
    protocolVersion: 2,
    nodes: [
      { id: 'source', kind: 'FILE_SOURCE', config: source },
      { id: 'map_first', kind: 'MAP', config: { mappings: [{ source: 'record_id', target: 'order_id' }] } },
      { id: 'filter_second', kind: 'FILTER', config: { predicate: { op: 'GT', field: 'order_id', value: 0 } } },
      { id: 'sink', kind: 'JDBC_SINK', config: sink }
    ],
    edges: [
      { id: 'edge_1', source: 'source', sourcePort: 'out', target: 'map_first', targetPort: 'in' },
      { id: 'edge_2', source: 'map_first', sourcePort: 'out', target: 'filter_second', targetPort: 'in' },
      { id: 'edge_3', source: 'filter_second', sourcePort: 'out', target: 'sink', targetPort: 'in' }
    ]
  }
  return { ...result, ...overrides }
}
function savedFileOutputFlow(overrides = {}) {
  const result = savedChainFlow(overrides)
  const sink = result.definition.nodes.find(node => node.id === 'sink')
  sink.kind = 'FILE_SINK'
  sink.config = { format: 'CSV', maxRows: 10000, timeoutSeconds: 300, maxValueBytes: 65536, maxBytes: 67108864 }
  return result
}
const artifactRun = (overrides = {}) => serverRun('SUCCEEDED', { snapshotHash: 'e'.repeat(64), ...overrides })
function rawArtifactBlob(text, format = 'CSV') {
  const blob = new Blob([text], { type: `${fileOutputFormat(format).mime};charset=UTF-8` })
  const bytes = new TextEncoder().encode(text).buffer
  Object.defineProperty(blob, 'arrayBuffer', { value: vi.fn().mockImplementation(() => Promise.resolve(bytes.slice(0))) })
  return blob
}
function savedDagFlow(overrides = {}) {
  const result = savedFileFlow()
  const definition = createFileDagDefinition(result.definition.nodes[0].config, result.definition.nodes[2].config)
  definition.nodes[1].config.assetId = otherAssetId
  definition.nodes.push({ id: 'project', kind: 'MAP', config: { mappings: [{ source: 'record_id', target: 'order_id' }] } })
  definition.edges.find(edge => edge.target === 'sink').target = 'project'
  definition.edges.push({ id: 'project_to_sink', source: 'project', sourcePort: 'out', target: 'sink', targetPort: 'in' })
  return { ...result, definition, ...overrides }
}
const httpUrl = 'https://example.invalid/rows?token=sample-marker'
function savedHttpFlow(overrides = {}) {
  const result = savedFlow()
  result.definition.nodes[0] = { id: 'source', kind: 'HTTP_SOURCE', config: {
    url: httpUrl, format: 'JSON_ARRAY', maxBytes: 67108864, fields: cloneJson(savedFileFlow().definition.nodes[0].config.fields)
  } }
  result.definition.nodes[1].config.mappings = [{ source: 'record_id', target: 'order_id' }]
  return { ...result, ...overrides }
}
const querySql = '  WITH eligible AS (SELECT id FROM source_rows WHERE active = :enabled) SELECT id FROM eligible  '
function savedQueryFlow(overrides = {}) {
  const result = savedFlow()
  result.definition = {
    protocolVersion: 2,
    parameters: [{ name: 'enabled', type: 'BOOLEAN', required: true }],
    nodes: [
      { id: 'source', kind: 'JDBC_SOURCE', config: { dataSourceId: 1, sourceMode: 'QUERY', querySql } },
      { id: 'map', kind: 'MAP', config: { mappings: [{ source: 'id', target: 'order_id' }] } },
      { id: 'sink', kind: 'JDBC_SINK', config: { dataSourceId: 1, schema: 'archive', table: 'orders_copy', writeMode: 'INSERT' } }
    ],
    edges: [
      { id: 'edge_1', source: 'source', sourcePort: 'out', target: 'map', targetPort: 'in' },
      { id: 'edge_2', source: 'map', sourcePort: 'out', target: 'sink', targetPort: 'in' }
    ]
  }
  return { ...result, ...overrides }
}
function chooseFile(vm, file = sourceFile()) {
  vm.changeSourceKind('FILE_SOURCE')
  const target = { files: [file], value: 'local-selection' }
  vm.selectFile({ target })
  expect(target.value).toBe('')
  return file
}
let wrapper
function setupState() { return wrapper.vm.$.setupState }
async function render(Component = FlowDesigner, { fresh = false, viewer = false, realWidgets = false, locale = 'zh-CN' } = {}) {
  if (fresh) { api.route.name = 'FlowCreate'; api.route.params = {}; api.route.fullPath = '/jobs/new' }
  if (viewer) { api.user.userRole = 'VIEWER'; api.user.canOperate = false }
  const elementPlus = realWidgets ? realElementPlus : null
  wrapper = (realWidgets ? mount : shallowMount)(Component, { attachTo: realWidgets ? document.body : undefined, global: {
    plugins: [createI18n({ legacy: false, locale, messages: { 'zh-CN': zh, 'en-US': en } }), ...(elementPlus ? [elementPlus.default] : [])],
    stubs: realWidgets ? { RouterLink: Slot } : widgets,
    directives: realWidgets ? {} : { loading: {} }
  } })
  await flushPromises()
  return setupState()
}
function httpFailure(status, message = `HTTP ${status}`) { return Object.assign(new Error(message), { response: { status, data: { message } } }) }

beforeEach(() => {
  Object.values(api).forEach(value => { if (vi.isMockFunction(value)) value.mockReset() })
  localStorage.clear()
  localStorage.setItem('token', 'session-A')
  api.user = reactive({ token: 'session-A', sessionRevision: 1, userInfo: { id: 7 }, userRole: 'DBA', canOperate: true, isIdentityReady: true })
  api.route = reactive({ name: 'FlowDesigner', params: { id: flowId }, fullPath: `/jobs/${flowId}` })
  api.getFlow.mockResolvedValue(savedFlow())
  api.getFlows.mockResolvedValue(page([savedFlow()]))
  api.getFlowVersions.mockResolvedValue(page([]))
  // EXP-14A: the read-only schema diff answers with no baseline by default.
  api.diffFlowSchema.mockResolvedValue({ policyVersion: 'schema-policy-v1', verdict: 'COMPATIBLE', base: null,
    candidate: { draftRevision: 3 }, nodes: [], changes: [], truncated: false })
  api.getFlowReleases.mockResolvedValue({ page: 1, pageSize: 20, total: 0, records: [], currentReleaseId: null })
  // Version detail is read both by loadDetail and by the run-parameter schema probe. The default
  // answers per requested id with a parameterless published definition.
  api.getFlowVersion.mockImplementation((_flowId, versionId) => Promise.resolve({
    ...publishedVersion({ id: versionId }),
    snapshot: { definition: { protocolVersion: 1, nodes: [], edges: [] } }
  }))
  api.getFlowRuns.mockResolvedValue(page([]))
  api.getSourceList.mockResolvedValue({ records: [{ id: 1, name: 'MySQL source', dbType: 'MYSQL' }, { id: 2, name: 'MySQL B', dbType: 'MYSQL' }, { id: 3, name: 'PG target', dbType: 'POSTGRESQL' }, { id: 4, name: 'Oracle source', dbType: 'ORACLE' }, { id: 5, name: 'Redis unsupported', dbType: 'REDIS' }], total: 5 })
  api.getSourceSchemas.mockImplementation(id => Promise.resolve(id === 3 ? ['archive', 'public'] : id === 2 ? ['catalog_b'] : ['mysql_catalog']))
  api.getSourceTables.mockImplementation((_id, schema) => Promise.resolve([{ tableName: schema === 'archive' ? 'orders_copy' : 'orders', schema }]))
  api.getSourceColumns.mockImplementation(id => Promise.resolve(cloneJson(id === 3 ? targetColumns : columns)))
  api.getEtlEnvironment.mockResolvedValue({ code: 'dev', name: 'Development', resolution: 'DATA_SOURCE_NAME' })
  api.resolveEtlDataSource.mockImplementation(ref => Promise.resolve({ ref,
    dataSource: { id: 9, name: ref, dbType: 'POSTGRESQL', host: 'db.internal', port: 5432, dbName: 'orders' },
    configurationHash: 'f'.repeat(64) }))
  api.validateFlowVersion.mockImplementation((_flowId, id) => Promise.resolve({ valid: true, versionId: id,
    versionNo: 1, draftRevision: 3, protocolVersion: 1, capabilityVersion: 'jdbc-chain-v1', plan: {},
    environment: { code: 'dev', name: 'Development', resolution: 'DATA_SOURCE_NAME' },
    binding: { schemaVersion: 1, environment: { code: 'dev', name: 'Development', resolution: 'DATA_SOURCE_NAME' }, entries: [] },
    bindingHash: 'e'.repeat(64), storedBinding: null, storedBindingsHash: null, matchesStoredBinding: false }))
  api.validateFlow.mockResolvedValue({ valid: true, draftRevision: 3, protocolVersion: 1, capabilityVersion: 'jdbc-batch-v1', plan: { source: {}, sink: {}, mappings: [], budgets: {} } })
  api.saveFlowDraft.mockImplementation((id, body) => Promise.resolve(savedFlow({ ...body, id, revision: body.expectedRevision + 1 })))
  api.createFlow.mockImplementation(body => Promise.resolve({ ...cloneJson(body), id: flowId, revision: 0 }))
  api.publishFlow.mockResolvedValue({ id: 'version-1', flowId, versionNo: 1, draftRevision: 3, protocolVersion: 1, snapshotHash: 'immutable-hash' })
  api.startFlowRun.mockResolvedValue(serverRun('QUEUED'))
  api.getEtlRun.mockResolvedValue(serverRun('RUNNING'))
  api.getEtlRunArtifacts.mockResolvedValue([])
  api.getEtlRunRejectArtifact.mockResolvedValue(null)
  api.downloadEtlArtifact.mockResolvedValue(new Blob(['id\r\n1\r\n'], { type: 'text/csv' }))
  api.cancelEtlRun.mockResolvedValue(serverRun('CANCEL_REQUESTED'))
  api.uploadEtlFile.mockResolvedValue(asset())
  api.getEtlFileUpload.mockRejectedValue(httpFailure(404, 'ETL_FILE_NOT_FOUND'))
  api.getEtlFile.mockImplementation(id => Promise.resolve(asset({ assetId: id })))
  api.push.mockResolvedValue(undefined)
  api.replace.mockResolvedValue(undefined)
  api.confirm.mockRejectedValue('cancel')
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} })
  vi.stubGlobal('matchMedia', () => ({ matches: false, addEventListener: vi.fn(), removeEventListener: vi.fn() }))
})
afterEach(() => {
  wrapper?.unmount()
  wrapper = null
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
  document.body.innerHTML = ''
  // In development vue-i18n keeps a measure for each translation in this test worker.
  performance.clearMeasures()
})

describe('draft action and environment labels', () => {
  it.each([true, false])('describes draft persistence, separate from publishing (new: %s)', async fresh => {
    await render(FlowDesigner, { fresh })
    expect(wrapper.get('[data-testid="save-flow"]').text()).toBe('保存草稿')
    expect(wrapper.get('[data-testid="current-environment"]').attributes('title')).toContain('按数据源名称解析')
    if (fresh) {
      expect(wrapper.get('[data-testid="validate-flow"]').attributes('title')).toContain('先保存草稿')
      expect(wrapper.get('[data-testid="publish-flow"]').attributes('disabled')).toBeDefined()
    }
    expect(api.createFlow).not.toHaveBeenCalled()
    expect(api.publishFlow).not.toHaveBeenCalled()
  })
})

describe('designer asset binding', () => {
  const globalScope = { scopeType: 'GLOBAL', scopeId: 0 }
  const projectScope = { scopeType: 'PROJECT', scopeId: 5 }
  const row = { ...globalScope, assetId, name: 'Sales', currentVersionNo: 3, lifecycleState: 'PUBLISHED' }
  const projectRow = { ...row, ...projectScope, name: 'Project sales' }
  const globalCatalog = (...items) => ({ scopeType: 'GLOBAL', items })
  const projectCatalog = (...items) => ({ scopeType: 'PROJECT', items })
  const target = { flowId, flowVersionNo: 7 }
  const existing = { refSlot: 'customer', assetId: otherAssetId, mode: 'LATEST', versionNo: null }
  const initial = { ...target, headRevision: 4, refs: [existing] }
  const receipt = { ...target, revision: 5, refCount: 2 }
  beforeEach(() => {
    api.getFlowScope.mockResolvedValue({ flowId, ...globalScope })
    api.catalog.mockResolvedValue(globalCatalog(row))
    api.getFlowVersions.mockResolvedValue(page([publishedVersion({ versionNo: 7 })]))
    api.getFlowVersionRefs.mockResolvedValue(initial)
    api.setFlowVersionRefs.mockResolvedValue(receipt)
  })
  it('project scope: only offers authorized project rows and binds only a published catalog version', async () => {
    api.getFlowScope.mockResolvedValue({ flowId, ...projectScope })
    const unrelated = [row, { ...projectRow, scopeId: 8 }, { ...projectRow, scopeId: undefined },
      { ...projectRow, lifecycleState: 'ARCHIVED' }, { ...projectRow, lifecycleState: 'DRAFT' }]
    api.catalog.mockResolvedValue(projectCatalog(...unrelated, projectRow))
    const vm = await render()
    await vm.openAssetCatalog()
    expect(api.getFlowScope).toHaveBeenCalledWith(flowId)
    expect(api.catalog.mock.calls).toEqual([[projectScope]])
    expect(vm.assetCatalogItems).toEqual([projectRow])
    for (const item of [...unrelated, { ...projectRow, currentVersionNo: 4 }, { ...projectRow, assetId: otherAssetId }]) {
      await vm.applyAssetToFlow(item)
    }
    expect(api.getFlowVersionRefs).not.toHaveBeenCalled()
    expect(vm.form.description).toBe('')
    await vm.applyAssetToFlow(vm.assetCatalogItems[0])
    expect(api.setFlowVersionRefs).toHaveBeenCalledWith(flowId, 7, {
      expectedHeadRevision: 4, refs: [existing, { assetId, mode: 'IMMUTABLE', versionNo: 3, refSlot: `asset:${assetId}` }]
    }, expect.stringMatching(/^etl-/))
    expect(vm.notice).toContain('绑定成功')
  })
  it('project scope: resolves the persisted job scope even without a published version', async () => {
    api.getFlowScope.mockResolvedValue({ flowId, ...projectScope })
    api.catalog.mockResolvedValue(projectCatalog(projectRow))
    api.getFlowVersions.mockResolvedValue(page([]))
    const vm = await render()
    await vm.openAssetCatalog()
    expect(api.catalog).toHaveBeenCalledWith(projectScope)
    await vm.applyAssetToFlow(projectRow)
    expect(vm.notice).toContain('已加入草稿')
    expect(api.getFlowVersionRefs).not.toHaveBeenCalled()
    expect(api.setFlowVersionRefs).not.toHaveBeenCalled()
  })
  it.each([
    ['missing', undefined], ['other job', { flowId: otherId, ...projectScope }],
    ['unknown type', { flowId, scopeType: 'ALL', scopeId: 0 }], ['missing ID', { flowId, scopeType: 'PROJECT' }],
    ['empty project', { flowId, ...projectScope, scopeId: 0 }], ['invalid number', { flowId, ...projectScope, scopeId: '5' }],
    ['invalid global', { flowId, ...globalScope, scopeId: 5 }]
  ])('project scope: refuses %s without requesting any catalog or binding', async (_case, scope) => {
    api.getFlowScope.mockResolvedValue(scope)
    const vm = await render()
    await vm.openAssetCatalog()
    expect(vm.catalogError).toBe('dfDesign.catalogFailed')
    expect(vm.assetCatalogItems).toEqual([])
    expect(api.catalog).not.toHaveBeenCalled()
    await vm.applyAssetToFlow(row)
    expect(vm.form.description).toBe('')
    expect(api.getFlowVersionRefs).not.toHaveBeenCalled()
    expect(api.setFlowVersionRefs).not.toHaveBeenCalled()
  })
  it('project scope: denies forbidden reads and inconsistent catalogs; retries with the new authorized project', async () => {
    api.getFlowScope.mockRejectedValueOnce(httpFailure(403)).mockResolvedValue({ flowId, ...projectScope })
    const vm = await render()
    await vm.openAssetCatalog()
    expect(vm.catalogError).toBe('dfDesign.assetForbidden')
    expect(api.catalog).not.toHaveBeenCalled()
    for (const invalid of [globalCatalog(projectRow), { items: [projectRow] }, { ...projectCatalog(projectRow), scopeId: 8 }]) {
      api.catalog.mockResolvedValueOnce(invalid)
      await vm.openAssetCatalog()
      expect(vm.catalogError).toBe('dfDesign.catalogFailed')
      expect(vm.assetCatalogItems).toEqual([])
    }
    api.catalog.mockResolvedValue(projectCatalog(projectRow))
    await vm.openAssetCatalog()
    expect(vm.catalogError).toBe('')
    expect(vm.assetCatalogItems).toEqual([projectRow])
    expect(api.catalog).not.toHaveBeenCalledWith({ scopeType: 'GLOBAL' })
  })
  it('project scope: invalidates a failed binding if the owning project changes before retry', async () => {
    api.getFlowScope.mockResolvedValue({ flowId, ...projectScope })
    api.catalog.mockResolvedValue(projectCatalog(projectRow))
    api.setFlowVersionRefs.mockRejectedValueOnce(httpFailure(503))
    const vm = await render()
    await vm.openAssetCatalog()
    await vm.applyAssetToFlow(projectRow)
    expect(vm.failedAssetId).toBe(assetId)
    const before = vm.form.description
    api.getFlowScope.mockResolvedValue({ flowId, ...projectScope, scopeId: 8 })
    await vm.applyAssetToFlow(projectRow)
    expect(vm.catalogError).toBe('dfDesign.scopeChanged')
    expect(vm.assetCatalogItems).toEqual([])
    expect(vm.form.description).toBe(before)
    expect(api.getFlowVersionRefs).toHaveBeenCalledTimes(1)
    expect(api.setFlowVersionRefs).toHaveBeenCalledTimes(1)
    const next = { ...projectRow, assetId: otherAssetId, scopeId: 8 }
    api.catalog.mockResolvedValue(projectCatalog(next))
    await vm.openAssetCatalog()
    expect(api.catalog).toHaveBeenLastCalledWith({ scopeType: 'PROJECT', scopeId: 8 })
    expect(vm.assetCatalogItems).toEqual([next])
    await vm.applyAssetToFlow(projectRow)
    expect(api.getFlowVersionRefs).toHaveBeenCalledTimes(1)
    api.getFlowVersionRefs.mockResolvedValueOnce({ ...target, headRevision: 0, refs: [] })
    api.setFlowVersionRefs.mockResolvedValueOnce({ ...target, revision: 1, refCount: 1 })
    await vm.applyAssetToFlow(next)
    const [original, rebound] = api.setFlowVersionRefs.mock.calls
    expect(rebound[2]).toEqual({ expectedHeadRevision: 0, refs: [
      { refSlot: `asset:${otherAssetId}`, assetId: otherAssetId, mode: 'IMMUTABLE', versionNo: 3 }
    ] })
    expect(rebound[3]).not.toBe(original[3])
    expect(vm.notice).toContain('绑定成功')
  })
  it('project scope: discards stale scope resolution after switching to a global flow', async () => {
    const pending = deferred()
    api.getFlowScope.mockReturnValueOnce(pending.promise).mockResolvedValue({ flowId: otherId, ...globalScope })
    const vm = await render()
    const loading = vm.openAssetCatalog()
    api.getFlow.mockResolvedValueOnce(savedFlow({ id: otherId }))
    api.route.params.id = otherId
    await flushPromises()
    api.getFlowVersions.mockResolvedValue(page([publishedVersion({ flowId: otherId, versionNo: 2 })]))
    api.catalog.mockResolvedValue(globalCatalog(row, projectRow))
    await vm.openAssetCatalog()
    pending.resolve({ flowId, ...projectScope })
    await loading
    expect(api.catalog.mock.calls).toEqual([[{ scopeType: 'GLOBAL' }]])
    expect(vm.assetCatalogItems).toEqual([row])
    expect(vm.assetTarget).toBe(2)
    await vm.applyAssetToFlow(projectRow)
    expect(api.getFlowVersionRefs).not.toHaveBeenCalled()
  })
  it('project scope: treats lost access before import as a blocking error, not a draft or successful binding', async () => {
    api.getFlowScope.mockResolvedValue({ flowId, ...projectScope })
    api.catalog.mockResolvedValue(projectCatalog(projectRow))
    const vm = await render()
    await vm.openAssetCatalog()
    api.getFlowScope.mockRejectedValueOnce(httpFailure(403))
    await vm.applyAssetToFlow(projectRow)
    expect(vm.catalogError).toBe('dfDesign.assetForbidden')
    expect(vm.form.description).toBe('')
    expect(vm.assetCatalogItems).toEqual([])
    expect(api.getFlowVersionRefs).not.toHaveBeenCalled()
    expect(api.setFlowVersionRefs).not.toHaveBeenCalled()
  })
  it('adds a single local tag per ID and retranslates the draft-only notice', async () => {
    const vm = await render(FlowDesigner, { fresh: true })
    vm.setField('description', 'Notes')
    await vm.openAssetCatalog()
    await vm.applyAssetToFlow(row)
    const first = vm.form.description
    await vm.openAssetCatalog()
    await vm.applyAssetToFlow(row)
    expect(vm.form.description).toBe(first)
    expect(first).toContain('Notes')
    expect(first).toContain(assetId)
    expect(vm.notice).toContain('已加入草稿')
    wrapper.vm.$i18n.locale = 'en-US'
    await nextTick()
    expect(vm.notice).toContain('added to the draft')
    expect(vm.assetCatalogVisible).toBe(false)
    expect(api.getFlowScope).not.toHaveBeenCalled()
    expect(api.catalog).toHaveBeenCalledWith({ scopeType: 'GLOBAL' })
    api.catalog.mockResolvedValue(globalCatalog(row, { ...row, assetId: otherAssetId }))
    await vm.openAssetCatalog()
    await vm.applyAssetToFlow({ ...row, assetId: otherAssetId })
    expect(vm.form.description).toContain(otherAssetId)
    expect(api.setFlowVersionRefs).not.toHaveBeenCalled()
  })
  it('updates a legacy draft tag by ID without truncating notes or adding an archived row', async () => {
    api.getFlowVersions.mockResolvedValue(page([]))
    api.catalog.mockResolvedValue(globalCatalog(row, { ...row, assetId: otherAssetId, lifecycleState: 'ARCHIVED' }))
    const vm = await render()
    vm.setField('description', 'Keep [asset:Sales@v3] notes')
    await vm.openAssetCatalog()
    expect(vm.assetCatalogItems).toEqual([row])
    await vm.applyAssetToFlow(row)
    expect(vm.form.description).toBe(`Keep [asset:${assetId}|Sales@v3] notes`)
    const renamed = { ...row, name: 'New [sales]', currentVersionNo: 4 }
    api.catalog.mockResolvedValue(globalCatalog(renamed))
    await vm.openAssetCatalog()
    await vm.applyAssetToFlow(renamed)
    expect(vm.form.description).toBe(`Keep [asset:${assetId}|New  sales @v4] notes`)
    expect(vm.notice).toContain('尚未绑定')
    expect(api.getFlowVersionRefs).not.toHaveBeenCalled()
    expect(api.setFlowVersionRefs).not.toHaveBeenCalled()
  })
  it('does not treat a missing version page as an unpublished job and can reload the catalog', async () => {
    const vm = await render()
    api.getFlowVersions.mockResolvedValueOnce({ total: 0, records: '' })
    await vm.openAssetCatalog()
    expect(vm.catalogError).toBe('dfDesign.catalogFailed')
    expect(vm.assetCatalogItems).toEqual([])
    await vm.applyAssetToFlow(row)
    expect(vm.form.description).toBe('')
    expect(api.getFlowVersionRefs).not.toHaveBeenCalled()
    await vm.openAssetCatalog()
    expect(vm.catalogError).toBe('')
    expect(vm.assetTarget).toBe(7)
    expect(vm.assetCatalogItems).toEqual([row])
  })
  it('preserves long notes and does not mark a subsequent save notice as a binding failure', async () => {
    const vm = await render()
    const notes = 'x'.repeat(1999)
    vm.setField('description', notes)
    await vm.openAssetCatalog()
    await vm.applyAssetToFlow(row)
    expect(vm.notice).toContain('2000')
    expect(vm.form.description).toBe(notes)
    expect(vm.failedAssetId).toBe(assetId)
    expect(api.getFlowVersionRefs).not.toHaveBeenCalled()
    vm.assetCatalogVisible = false
    vm.noticeMessage = { key: 'common.saved' }
    await nextTick()
    expect(vm.failedAssetId).toBe('')
  })
  it('retains the failed row for retry and merges refs using CAS and the same idempotency key', async () => {
    api.setFlowVersionRefs.mockRejectedValueOnce(httpFailure(503))
    const vm = await render(FlowDesigner, { realWidgets: true })
    await vm.openAssetCatalog()
    await flushPromises()
    const button = document.querySelector('[data-testid="bind-asset-btn"]')
    expect(button).toBeTruthy()
    button.click()
    await flushPromises()
    expect(vm.assetCatalogVisible).toBe(true)
    expect(vm.notice).toContain('绑定失败')
    const alert = () => document.querySelector('[data-testid="flow-asset-catalog-drawer"] [role="alert"]')
    expect(alert().textContent).toContain('Sales')
    const draft = vm.form.description
    wrapper.vm.$i18n.locale = 'en-US'
    await nextTick()
    expect(alert().textContent).toContain('Binding failed')
    expect(api.setFlowVersionRefs).toHaveBeenCalledTimes(1)
    expect(api.getFlowVersionRefs).toHaveBeenCalledWith(flowId, 7)
    expect(api.setFlowVersionRefs).toHaveBeenCalledWith(flowId, 7, {
      expectedHeadRevision: 4, refs: [existing, { assetId, mode: 'IMMUTABLE', versionNo: 3, refSlot: `asset:${assetId}` }]
    }, expect.stringMatching(/^etl-/))
    const retry = document.querySelector('[data-testid="bind-asset-btn"]')
    expect(retry.textContent).toContain('Retry')
    retry.click()
    await flushPromises()
    expect(api.setFlowVersionRefs.mock.calls[1]).toEqual(api.setFlowVersionRefs.mock.calls[0])
    expect(vm.assetCatalogVisible).toBe(false)
    expect(vm.form.description).toBe(draft)
    expect(vm.notice).toContain('bound to version 7')
    expect(wrapper.findAll('[role="status"]').some(status => status.text().includes('bound to version 7'))).toBe(true)
    wrapper.vm.$i18n.locale = 'zh-CN'
    await nextTick()
    expect(vm.notice).toContain('绑定成功')
    expect(api.setFlowVersionRefs).toHaveBeenCalledTimes(2)
  })
  it('checks for a committed reference after a lost reply instead of replacing it again', async () => {
    const vm = await render()
    await vm.openAssetCatalog()
    api.setFlowVersionRefs.mockRejectedValueOnce(new Error('network'))
    await vm.applyAssetToFlow(row)
    api.getFlowVersionRefs.mockResolvedValue({ ...target, headRevision: 5, refs: api.setFlowVersionRefs.mock.calls[0][2].refs })
    await vm.applyAssetToFlow(row)
    expect(api.setFlowVersionRefs).toHaveBeenCalledTimes(1)
    expect(vm.notice).toContain('绑定成功')
  })
  it('refuses to replace an invalid or cross-flow snapshot and re-reads after a conflict', async () => {
    const vm = await render()
    await vm.openAssetCatalog()
    api.getFlowVersionRefs.mockResolvedValueOnce({ ...initial, flowId: otherId })
    await vm.applyAssetToFlow(row)
    expect(vm.assetCatalogVisible).toBe(true)
    expect(api.setFlowVersionRefs).not.toHaveBeenCalled()
    api.setFlowVersionRefs.mockRejectedValueOnce(httpFailure(409))
    await vm.applyAssetToFlow(row)
    expect(vm.notice).toContain('冲突')
    expect(api.setFlowVersionRefs).toHaveBeenCalledTimes(1)
    api.getFlowVersionRefs.mockResolvedValueOnce({ ...initial, headRevision: 5 })
    api.setFlowVersionRefs.mockResolvedValueOnce({ ...receipt, revision: 6 })
    await vm.applyAssetToFlow(row)
    const [failed, retry] = api.setFlowVersionRefs.mock.calls
    expect(retry[2].expectedHeadRevision).toBe(5)
    expect(retry[3]).not.toBe(failed[3])
    expect(vm.notice).toContain('绑定成功')
  })
  it('ignores double clicks and stale replies after switching flows', async () => {
    const waiting = deferred()
    api.getFlowVersionRefs.mockReturnValueOnce(waiting.promise)
    const vm = await render()
    await vm.openAssetCatalog()
    const first = vm.applyAssetToFlow(row)
    await vm.applyAssetToFlow(row)
    await flushPromises()
    expect(api.getFlowVersionRefs).toHaveBeenCalledTimes(1)
    api.getFlow.mockResolvedValueOnce(savedFlow({ id: otherId }))
    api.route.params.id = otherId
    await flushPromises()
    waiting.resolve(initial)
    await first
    expect(api.setFlowVersionRefs).not.toHaveBeenCalled()
    expect(vm.form.description).toBe('')
    expect(vm.notice).toBe('')
    expect(vm.assetCatalogVisible).toBe(false)
  })
  it('does not treat an unconfirmed receipt as a success', async () => {
    const vm = await render()
    await vm.openAssetCatalog()
    api.setFlowVersionRefs.mockResolvedValueOnce({ ...receipt, refCount: 0 })
    await vm.applyAssetToFlow(row)
    expect(vm.assetCatalogVisible).toBe(true)
    expect(vm.notice).toContain('绑定失败')
  })
})

async function closeNodeDialog() {
  await wrapper.get('[data-testid="node-dialog-done"]').trigger('click')
  await flushPromises()
}
async function configureStage(stage) {
  if (setupState().linearDialogOpen) await closeNodeDialog()
  await wrapper.get(`[data-vfc-node-id="${stage}"]`).trigger('click')
  await wrapper.get('[data-testid="configure-linear-node"]').trigger('click')
  expect(setupState().selectedStage).toBe(stage)
}

describe('canvas-first linear editor', () => {
  it.each(['zh-CN', 'en-US'])('renders one full-width canvas; selecting and configuring are separate operations (%s)', async locale => {
    const vm = await render(FlowDesigner, { realWidgets: true, locale })
    const messages = locale === 'zh-CN' ? zh : en
    const canvases = wrapper.findAllComponents(VisualFlowCanvas)
    expect(canvases).toHaveLength(1)
    const canvas = canvases[0]
    expect(canvas.props('height')).toContain('100dvh')
    expect(canvas.props('readonly')).toBe(false)
    expect(canvas.props('interactive')).toBe(false)
    expect(canvas.props('nodes').map(node => node.kind)).toEqual(['JDBC_SOURCE', 'MAP', 'JDBC_SINK'])
    expect(canvas.props('edges').map(edge => [edge.source, edge.target])).toEqual([['source', 'mapping'], ['mapping', 'sink']])
    expect(wrapper.find('.pipeline-nodes').exists()).toBe(false)
    expect(wrapper.get('.pipeline-index').element.open).toBe(false)
    expect(wrapper.get('#source-where').isVisible()).toBe(false)
    const configure = wrapper.get('[data-testid="configure-linear-node"]')
    expect(configure.text()).toBe(messages.dfDagEntry.configure)
    await canvas.get('[data-vfc-node-id="mapping"]').trigger('click')
    expect(vm.selectedStage).toBe('mapping')
    expect(vm.linearDialogOpen).toBe(false)
    await configure.trigger('click')
    expect(vm.linearDialogOpen).toBe(true)
    expect(wrapper.get('#node-panel-mapping').isVisible()).toBe(true)
    expect(wrapper.get('#node-panel-source').isVisible()).toBe(false)
    await closeNodeDialog()
    expect(wrapper.get('#node-panel-mapping').isVisible()).toBe(false)
    canvas.vm.$emit('configure', 'unavailable')
    await nextTick()
    expect(vm.linearDialogOpen).toBe(false)
    await canvas.get('[data-vfc-node-id="source"]').trigger('keydown', { key: 'Enter' })
    await nextTick()
    const input = wrapper.get('#source-where')
    expect(input.isVisible()).toBe(true)
    await input.setValue('id > 5')
    await closeNodeDialog()
    expect(input.isVisible()).toBe(false)
    await configure.trigger('click')
    expect(wrapper.get('#source-where').element).toBe(input.element)
    expect(input.element.value).toBe('id > 5')
    expect(vm.dirty).toBe(true)
    expect(api.saveFlowDraft).not.toHaveBeenCalled()
    expect(api.publishFlow).not.toHaveBeenCalled()
    api.route.query = { tab: 'settings' }
    await nextTick()
    expect(vm.linearDialogOpen).toBe(false)
    expect(wrapper.get('#flow-name').isVisible()).toBe(true)
  })

  it('supports keyboard configuration from the collapsed index, isolates focus, and restores the opener on Escape', async () => {
    const vm = await render(FlowDesigner, { realWidgets: true })
    const index = wrapper.get('.pipeline-index')
    index.element.open = true
    const source = index.get('[data-stage="source"]')
    source.element.focus()
    await source.trigger('keydown', { key: 'Enter' })
    const dialog = wrapper.get('[data-testid="node-dialog"]')
    const close = dialog.get('[data-testid="node-dialog-close"]')
    const done = dialog.get('[data-testid="node-dialog-done"]')
    expect(dialog.isVisible()).toBe(true)
    expect(document.activeElement).toBe(dialog.get('h2').element)
    expect(index.element.closest('[inert]')).not.toBeNull()
    await dialog.get('h2').trigger('keydown', { key: 'Tab', shiftKey: true })
    expect(document.activeElement).toBe(done.element)
    await done.trigger('keydown', { key: 'Tab' })
    expect(document.activeElement).toBe(close.element)
    const input = dialog.get('#source-where')
    await input.setValue('id > 7')
    await input.trigger('keydown', { key: 's', ctrlKey: true })
    await input.trigger('keydown', { key: 'Escape' })
    expect(dialog.isVisible()).toBe(false)
    expect(document.activeElement).toBe(source.element)
    expect(index.element.closest('[inert]')).toBeNull()
    expect(vm.form.source.whereCondition).toBe('id > 7')
    expect(api.saveFlowDraft).not.toHaveBeenCalled()
  })

  it('opens new steps, follows step identity and jumps to a pending validation error without replacing input', async () => {
    api.getFlow.mockResolvedValue(savedChainFlow())
    const vm = await render(FlowDesigner, { realWidgets: true })
    expect(wrapper.get('#source-file').isVisible()).toBe(false)
    await wrapper.get('[data-testid="linear-add-step"]').trigger('click')
    const id = vm.form.chain.steps.at(-1).id
    expect(vm.selectedStage).toBe(`chain:${id}`)
    expect(vm.linearDialogOpen).toBe(true)
    vm.moveChainStep(2, -1)
    await nextTick()
    expect(wrapper.getComponent(VisualFlowCanvas).props('nodes').map(node => node.id)).toEqual(['source', 'chain:map_first', `chain:${id}`, 'chain:filter_second', 'sink'])
    vm.removeChainStep(1)
    await nextTick()
    expect(vm.linearDialogOpen).toBe(false)
    expect(vm.selectedStage).toBe('source')
    vm.updateChainPredicateJson(1, '{ broken')
    await nextTick()
    await wrapper.get('[data-testid="linear-fix-issue"]').trigger('click')
    expect(vm.linearDialogOpen).toBe(true)
    expect(vm.selectedStage).toBe('chain:filter_second')
    expect(vm.predicateJsonDrafts.filter_second.text).toBe('{ broken')
    expect(wrapper.get('[data-testid="save-flow"]').element.disabled).toBe(true)
  })

  it('keeps a selected file and the same preview instance while the dialog is closed and reopened', async () => {
    api.getFlow.mockResolvedValue(savedFileFlow())
    const vm = await render(FlowDesigner, { realWidgets: true })
    const configure = wrapper.get('[data-testid="configure-linear-node"]')
    await configure.trigger('click')
    const preview = wrapper.get('#node-panel-source').getComponent({ name: 'NodeSamplePreview' })
    const instance = preview.vm.$.uid
    const file = chooseFile(vm)
    await closeNodeDialog()
    expect(wrapper.get('#source-file').isVisible()).toBe(false)
    await configure.trigger('click')
    expect(wrapper.get('#node-panel-source').getComponent({ name: 'NodeSamplePreview' }).vm.$.uid).toBe(instance)
    expect(vm.selectedFile).toBe(file)
    expect(wrapper.get('[data-testid="upload-file"]').isVisible()).toBe(true)
    expect(api.uploadEtlFile).not.toHaveBeenCalled()
  })
})

describe('node sample preview integration', () => {
  it('uses the existing DAG state and only mounts for source, mapping, and chain stages', async () => {
    const warning = vi.spyOn(console, 'warn').mockImplementation(() => {})
    api.getFlow.mockResolvedValue(savedChainFlow())

    const vm = await render(FlowDesigner, { realWidgets: true })
    await wrapper.get('[data-testid="job-tab-design"]').trigger('click')

    expect(vm.dagEnabled).toBe(false)
    await configureStage('source')
    expect(wrapper.get('[id="node-panel-source"]').find('[data-testid="node-sample-preview"]').exists()).toBe(true)

    await configureStage('chain:map_first')
    expect(wrapper.get('[id="node-panel-chain%3Amap_first"]').find('[data-testid="node-sample-preview"]').exists()).toBe(true)

    await configureStage('sink')
    expect(wrapper.get('[id="node-panel-sink"]').find('[data-testid="node-sample-preview"]').exists()).toBe(false)

    await configureStage('chain:filter_second')
    expect(wrapper.get('[id="node-panel-chain%3Afilter_second"]').find('[data-testid="node-sample-preview"]').exists()).toBe(true)
    expect(warning.mock.calls.flat().join(' ')).not.toContain('isFileDag')
  })

  it('mounts node preview for the legacy MAP node and uses its saved node id', async () => {
    api.getFlow.mockResolvedValue(savedFlow())

    await render(FlowDesigner, { realWidgets: true })
    await wrapper.get('[data-testid="job-tab-design"]').trigger('click')
    await configureStage('mapping')

    const panel = wrapper.get('[id="node-panel-mapping"]')
    const preview = panel.findComponent({ name: 'NodeSamplePreview' })
    expect(preview.exists()).toBe(true)
    expect(preview.props('nodeId')).toBe('mapping')
  })

  it('does not mount node preview for a file DAG', async () => {
    const warning = vi.spyOn(console, 'warn').mockImplementation(() => {})
    api.getFlow.mockResolvedValue(savedDagFlow())

    const vm = await render(FlowDesigner, { realWidgets: true })
    await wrapper.get('[data-testid="job-tab-design"]').trigger('click')

    expect(vm.dagEnabled).toBe(true)
    expect(wrapper.find('[data-testid="node-sample-preview"]').exists()).toBe(false)
    expect(warning.mock.calls.flat().join(' ')).not.toContain('isFileDag')
  })

  it('saves and reloads exact QUERY SQL and parameters without table metadata or sample-preview fallback', async () => {
    api.getFlow.mockResolvedValue(savedQueryFlow())
    const vm = await render(FlowDesigner)
    expect(vm.supported).toBe(true)
    expect(vm.isQuerySource).toBe(true)
    expect(vm.form.source.querySql).toBe(querySql)
    expect(vm.form.parameters).toEqual([{ name: 'enabled', type: 'BOOLEAN', required: true }])
    expect(api.getSourceSchemas).not.toHaveBeenCalledWith(1)
    await vm.saveDraft()
    const saved = api.saveFlowDraft.mock.calls[0][1]
    expect(saved.definition.nodes[0].config.querySql).toBe(querySql)
    expect(saved.definition.parameters).toEqual([{ name: 'enabled', type: 'BOOLEAN', required: true }])
    expect(saved.definition.nodes[2].config.dataSourceId).toBe(1)
    api.getFlow.mockResolvedValue(savedFlow({ ...saved, revision: 4 }))
    await vm.initialize()
    expect(vm.form.source.querySql).toBe(querySql)
    expect(vm.dirty).toBe(false)
    expect(api.getSourceSchemas).not.toHaveBeenCalledWith(1)
  })

  it('imports a real Workbench envelope and preserves whitespace while refusing unsupported data', async () => {
    api.route.name = 'FlowCreate'
    api.route.params = {}
    const querySql = '  SELECT id FROM catalog.source_rows  '
    sessionStorage.setItem('workbench_etl_draft', JSON.stringify({ schemaVersion: 'file-dag-v7', name: 'Workbench query', nodes: [
      { id: 'src_workbench_1', kind: 'JDBC_SOURCE', label: 'SQL Workbench Source', config: {
        datasourceId: 1, datasourceName: 'MySQL source', dbType: 'MYSQL', schemaName: '', sourceMode: 'QUERY', querySql
      } }
    ], edges: [] }))
    const vm = await render(FlowDesigner, { fresh: true })
    expect(vm.isQuerySource).toBe(true)
    expect(vm.form.description).toBe('')
    expect(vm.form.source.querySql).toBe(querySql)
    expect(vm.form.source.table).toBe('')
    expect(vm.form.parameters).toEqual([])
    expect(api.getSourceSchemas).not.toHaveBeenCalled()
    expect(wrapper.get('[data-testid="source-query-sql"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="source-table"]').exists()).toBe(false)
    await vm.saveDraft()
    expect(api.createFlow.mock.calls[0][0].definition.nodes[0].config.querySql).toBe(querySql)
    expect(api.createFlow.mock.calls[0][0].definition.nodes[0].config).not.toHaveProperty('table')
  })

  it('reports an unsupported Workbench scope instead of opening its SQL on the default database', async () => {
    api.route.name = 'FlowCreate'
    api.route.params = {}
    const config = { datasourceId: 1, schemaName: 'catalog', sourceMode: 'QUERY', querySql: 'SELECT id FROM source_rows' }
    sessionStorage.setItem('workbench_etl_draft', JSON.stringify({ nodes: [{ kind: 'JDBC_SOURCE', config }] }))
    const vm = await render(FlowDesigner, { fresh: true })
    expect(vm.operationError).toBe(zh.jobs.query.importInvalid)
    expect(vm.isQuerySource).toBe(false)
    expect(sessionStorage.getItem('workbench_etl_draft')).toBeNull()
    expect(api.createFlow).not.toHaveBeenCalled()
  })

  it('syncs sink datasource when switching to QUERY mode and clears parameters when switching back to TABLE', async () => {
    api.getFlow.mockResolvedValue(savedQueryFlow())
    const vm = await render(FlowDesigner)
    expect(vm.isQuerySource).toBe(true)
    expect(vm.form.parameters).toEqual([{ name: 'enabled', type: 'BOOLEAN', required: true }])
    vm.changeQuerySourceMode('TABLE')
    expect(vm.isQuerySource).toBe(false)
    expect(vm.form.parameters).toEqual([])
    vm.form.source.dataSourceId = 1
    vm.form.sink.dataSourceId = 2
    vm.form.sink.schema = 'old_schema'
    vm.form.sink.table = 'old_table'
    vm.changeQuerySourceMode('QUERY')
    expect(vm.isQuerySource).toBe(true)
    expect(vm.form.sinkKind).toBe('JDBC_SINK')
    expect(vm.form.sink.dataSourceId).toBe(1)
    expect(vm.form.sink.schema).toBe('')
    expect(vm.form.sink.table).toBe('')
  })
})

describe('W11 target table controls in node dialogs', () => {
  const el = id => wrapper.get(`[data-testid="${id}"]`)
  const has = id => wrapper.find(`[data-testid="${id}"]`).exists()
  const open = async (id = 'sink') => {
    await wrapper.get(`[data-vfc-node-id="${id}"]`).trigger('keydown', { key: 'Enter' })
    await nextTick()
    expect(el('node-dialog').isVisible()).toBe(true)
  }
  const plan = (changes = {}) => ({ nodeId: 'sink', mode: 'BEFORE_PUBLISH', dialect: 'POSTGRESQL', namespace: 'archive', table: 'orders_copy',
    columns: [{ name: 'order_id', type: 'INT64', nullable: false }], primaryKeys: ['order_id'], ddl: 'CREATE TABLE archive.orders_copy (order_id bigint PRIMARY KEY)',
    planHash: 'b'.repeat(64), exists: false, created: false, ...changes })
  const saved = (flow = savedFlow(), mode = 'BEFORE_PUBLISH') => {
    flow.definition.nodes.find(n => n.kind === 'JDBC_SINK').config.tableCreation = { mode, primaryKeys: ['order_id'] }
    api.getFlow.mockResolvedValue(flow)
    api.previewTargetTable.mockResolvedValue(plan({ mode }))
  }
  const preview = async () => { await el('table-preview').trigger('click'); await flushPromises() }
  it('RC11 does not report a different plan as a successful creation', async () => {
    saved()
    api.createTargetTable.mockResolvedValue(plan({ exists: true, created: true, planHash: 'c'.repeat(64) }))
    await render(FlowDesigner, { realWidgets: true })
    await open()
    await preview()
    await el('table-ack').setValue(true)
    await el('table-create').trigger('click')
    await flushPromises()
    expect(api.createTargetTable).toHaveBeenCalledTimes(1)
    expect(has('table-created')).toBe(false)
    expect(el('table-error').text()).toContain(zh.dfTableCreation.ETL_TABLE_CREATION_UNCERTAIN)
  })
  it('keeps mappings for a new table, permits aliases with no target metadata, blocks empty keys, and drops the policy when disabled', async () => {
    api.getSourceColumns.mockImplementation(id => Promise.resolve(id === 1 ? columns : []))
    const vm = await render(FlowDesigner, { realWidgets: true })
    await open()
    expect(el('table-creation-mode').element.value).toBe('EXISTING')
    expect(vm.mappingLocked).toBe(true)
    await el('table-creation-mode').setValue('ON_RUN')
    await wrapper.get('#sink-table').setValue('未建目标')
    expect(vm.form.mappings).toEqual([{ source: 'id', target: 'order_id' }])
    expect(vm.dirty).toBe(true)
    expect(el('save-flow').element.disabled).toBe(true)
    await el('table-primary-keys').setValue('new_id')
    expect(el('table-preview').element.disabled).toBe(true)
    expect(vm.mappingLocked).toBe(false)
    await el('node-dialog-done').trigger('click')
    await open('mapping')
    await wrapper.get('#mapping-target-0').setValue('new_id')
    await el('node-dialog-done').trigger('click')
    await el('save-flow').trigger('click')
    await flushPromises()
    expect(api.saveFlowDraft).toHaveBeenCalledTimes(1)
    expect(api.saveFlowDraft.mock.calls[0][1].definition.nodes[2].config).toMatchObject({ table: '未建目标', tableCreation: { mode: 'ON_RUN', primaryKeys: ['new_id'] } })
    expect(vm.dirty).toBe(false)
    await open()
    expect(el('table-primary-keys').element.value).toBe('new_id')
    await el('table-creation-mode').setValue('EXISTING')
    expect(vm.draftBody.definition.nodes[2].config).not.toHaveProperty('tableCreation')
    expect(vm.dirty).toBe(true)
    expect(api.previewTargetTable).not.toHaveBeenCalled()
    expect(api.createTargetTable).not.toHaveBeenCalled()
  })
  it('uses the actual saved chain id and requires both acknowledgement and an explicit click; a double click is one write', async () => {
    const chain = savedChainFlow()
    chain.definition.nodes.at(-1).id = 'warehouse'
    chain.definition.edges.at(-1).target = 'warehouse'
    saved(chain)
    const result = plan({ nodeId: 'warehouse' })
    api.previewTargetTable.mockResolvedValue(result)
    const creating = deferred()
    api.createTargetTable.mockReturnValue(creating.promise)
    const vm = await render(FlowDesigner, { realWidgets: true })
    await open()
    expect(el('table-creation-mode').element.value).toBe('BEFORE_PUBLISH')
    expect(el('table-primary-keys').element.value).toBe('order_id')
    await preview()
    const scope = { nodeId: 'warehouse', expectedRevision: 3, environmentCode: 'dev' }
    expect(api.previewTargetTable).toHaveBeenCalledWith(flowId, scope)
    expect(el('table-ddl').text()).toBe(result.ddl)
    expect(el('table-create').element.disabled).toBe(true)
    await el('table-ack').setValue(true)
    expect(el('table-create').element.type).toBe('button')
    el('table-primary-keys').element.form.requestSubmit()
    await nextTick()
    expect(api.createTargetTable).not.toHaveBeenCalled()
    expect(api.saveFlowDraft).not.toHaveBeenCalled()
    const action = el('table-create').element
    action.click(); action.click()
    await nextTick()
    expect(api.createTargetTable).toHaveBeenCalledTimes(1)
    expect(api.createTargetTable).toHaveBeenCalledWith(flowId, { ...scope, planHash: result.planHash, confirm: true }, expect.stringMatching(/^etl-[0-9a-f]{32}$/))
    expect(vm.editorLocked).toBe(true)
    creating.resolve({ ...result, exists: true, created: true })
    await flushPromises()
    expect(el('table-created').isVisible()).toBe(true)
    expect(has('table-create')).toBe(false)
    expect(vm.editorLocked).toBe(false)
    expect(vm.dirty).toBe(false)
    vm.changeSinkKind('FILE_SINK')
    vm.changeSinkKind('JDBC_SINK')
    expect(vm.form.sink).not.toHaveProperty('tableCreation')
  })
  it('keeps DAG plans scoped to the open node; ON_RUN and an existing target have no create path', async () => {
    saved(savedDagFlow(), 'ON_RUN')
    const vm = await render(FlowDesigner, { realWidgets: true, locale: 'en-US' })
    await open()
    await preview()
    expect(el('table-ddl').text()).toBe(plan().ddl)
    expect(has('table-create')).toBe(false)
    await el('table-creation-mode').setValue('BEFORE_PUBLISH')
    expect(has('table-ddl')).toBe(false)
    expect(el('table-preview').element.disabled).toBe(true)
    await el('node-dialog-close').trigger('click')
    await vm.saveDraft()
    await flushPromises()
    api.previewTargetTable.mockResolvedValue(plan({ exists: true, ddl: '' }))
    await open()
    await preview()
    expect(el('table-exists').isVisible()).toBe(true)
    expect(has('table-create')).toBe(false)
    expect(api.createTargetTable).not.toHaveBeenCalled()
  })
  it('invalidates pending and ready plans on close, edits (even if undone), conflicts and malformed or nullable server projections', async () => {
    saved()
    const delayed = deferred()
    api.previewTargetTable.mockReturnValueOnce(delayed.promise)
    const vm = await render(FlowDesigner, { realWidgets: true })
    await open()
    await preview()
    await el('node-dialog-done').trigger('click')
    await open()
    delayed.resolve(plan())
    await flushPromises()
    expect(has('table-ddl')).toBe(false)
    await preview()
    await el('table-ack').setValue(true)
    await el('table-primary-keys').setValue('unknown')
    await el('table-primary-keys').setValue('order_id')
    expect(vm.dirty).toBe(false)
    expect(has('table-create')).toBe(false)
    for (const response of [{ nodeId: 'other' }, { table: 'other' }, { planHash: 'bad' }, { columns: [{ name: 'order_id', type: 'INT64', nullable: true }] }]) {
      api.previewTargetTable.mockResolvedValueOnce(plan(response))
      await preview()
      expect(el('table-error').isVisible()).toBe(true)
      expect(has('table-create')).toBe(false)
    }
    await preview()
    api.createTargetTable.mockRejectedValueOnce(httpFailure(409, 'ETL_TABLE_PLAN_CHANGED'))
    await el('table-ack').setValue(true)
    await el('table-create').trigger('click')
    await flushPromises()
    expect(has('table-create')).toBe(false)
    expect(el('table-error').text()).toContain(zh.dfTableCreation.ETL_TABLE_PLAN_CHANGED)
    await preview()
    expect(el('table-ack').element.checked).toBe(false)
    expect(api.createTargetTable).toHaveBeenCalledTimes(1)
  })
  it.each([savedFlow, savedDagFlow])('does not query missing target columns or infer existence from suggestions; rechecks on explicit preview %#', async factory => {
    saved(factory())
    api.getSourceTables.mockResolvedValue([])
    const vm = await render(FlowDesigner, { realWidgets: true })
    await open()
    await flushPromises()
    expect(api.getSourceColumns.mock.calls.some(([id]) => id === 3)).toBe(false)
    await preview()
    expect(el('table-ddl').text()).toBe(plan().ddl)
    api.createTargetTable.mockRejectedValueOnce(new Error('transport reset'))
    await el('table-ack').setValue(true)
    await el('table-create').trigger('click')
    await flushPromises()
    expect(el('table-error').text()).toContain(zh.dfTableCreation.ETL_TABLE_CREATION_UNCERTAIN)
    expect(has('table-create')).toBe(false)
    expect(vm.editorLocked).toBe(false)
    api.previewTargetTable.mockResolvedValueOnce(plan({ exists: true, ddl: '' }))
    await preview()
    expect(vm.operationError).toBe('')
    expect(el('table-exists').isVisible()).toBe(true)
    expect(api.createTargetTable).toHaveBeenCalledTimes(1)
    expect(api.previewTargetTable).toHaveBeenCalledTimes(2)
    expect(vm.dirty).toBe(false)
  })
  it('does not expose a preview or permit mode changes to viewers', async () => {
    saved()
    await render(FlowDesigner, { viewer: true, realWidgets: true })
    await open()
    expect(el('table-creation-mode').element.disabled).toBe(true)
    expect(has('table-preview')).toBe(false)
    expect(api.previewTargetTable).not.toHaveBeenCalled()
  })
})

describe('designer implicit submit', () => {
  it.each([
    ['new multi-source schema', true, 'source_1', '[data-testid="dag-jdbc-source-schema"]'],
    ['existing linear reference', false, 'source', '#source-data-source-ref']
  ])('leaves the %s input alone on Enter until an explicit save', async (_, fresh, nodeId, field) => {
    const vm = await render(FlowDesigner, { fresh, realWidgets: true })
    if (fresh) await wrapper.get('#flow-quick-name').setValue('New multi-source draft')
    else vm.changeBindingMode('source', 'REF')
    const opener = wrapper.get(`[data-vfc-node-id="${nodeId}"]`)
    opener.element.focus()
    await opener.trigger('keydown', { key: 'Enter' })
    await nextTick()
    const dialog = wrapper.get('[data-testid="node-dialog"]')
    const input = dialog.get(field)
    // Some webviews deliver the opening Enter's keypress to the newly focused
    // control. jsdom does not perform the ensuing native button activation.
    const focused = document.activeElement
    const press = new KeyboardEvent('keypress', { key: 'Enter', bubbles: true, cancelable: true })
    if (focused.dispatchEvent(press) && focused instanceof HTMLButtonElement) focused.click()
    await nextTick()
    expect(dialog.isVisible()).toBe(true)
    expect(document.activeElement).toBe(dialog.get('h2').element)
    expect(input.isVisible()).toBe(true)
    const form = input.element.form
    expect(form).toBeInstanceOf(HTMLFormElement)
    // A missing native button type also produces a submitter, even on a hidden panel.
    expect(Array.from(form.elements).filter(control => control.type === 'submit' || control.type === 'image')).toEqual([])
    const sibling = dialog.get(fresh ? '[data-testid="dag-jdbc-source-id"]' : '#source-where')
    const enter = (control, isComposing = false) => control.element.dispatchEvent(
      new KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true, isComposing }))
    expect(enter(sibling)).toBe(true) // Native select or textarea newline.
    input.element.focus()
    expect(enter(input, true)).toBe(true)
    await input.setValue('sales')
    expect(enter(input)).toBe(true) // Keep native suggestions usable.
    // jsdom does not synthesize implicit submission from a keydown. Exercise the
    // real owning form's separate submit path, without a click or submitter.
    const submitted = vi.fn()
    form.addEventListener('submit', submitted, { once: true })
    form.requestSubmit()
    await flushPromises()
    expect(submitted).toHaveBeenCalledTimes(1)
    expect(submitted.mock.calls[0][0].defaultPrevented).toBe(true)
    expect(api.createFlow).not.toHaveBeenCalled()
    expect(api.saveFlowDraft).not.toHaveBeenCalled()
    expect(api.replace).not.toHaveBeenCalled()
    expect(api.push).not.toHaveBeenCalled()
    expect(dialog.isVisible()).toBe(true)
    expect(document.activeElement).toBe(input.element)
    expect(input.element.value).toBe('sales')
    expect(vm.dirty).toBe(true)
    await input.trigger('keydown', { key: 'Escape' })
    expect(document.activeElement).toBe(opener.element)
    if (fresh) await wrapper.get('[data-testid="save-flow"]').trigger('click')
    else await opener.trigger('keydown', { metaKey: true, key: 's' })
    await flushPromises()
    const save = fresh ? api.createFlow : api.saveFlowDraft
    expect(save).toHaveBeenCalledTimes(1)
    const body = save.mock.calls[0][fresh ? 0 : 1]
    const source = body.definition.nodes.find(node => node.id === nodeId)
    expect(source.config[fresh ? 'schema' : 'dataSourceRef']).toBe('sales')
  })
})

describe('editable workflow entry', () => {
  it.each(['zh-CN', 'en-US'])('exposes compact job and wiring controls without touching the draft (%s)', async locale => {
    const messages = locale === 'en-US' ? en : zh
    const vm = await render(FlowDesigner, { fresh: true, realWidgets: true, locale })
    const canvas = wrapper.getComponent(VisualFlowCanvas).element
    for (const [toggle, label, target] of [['.action-toggle', messages.dfDagEntry.actions, 'save-flow'],
      ['.dag-toggle-tools', messages.dfDagLinks.tools, 'dag-quick-source']]) {
      const control = wrapper.get(toggle)
      expect(control.text()).toContain(label)
      const tools = wrapper.get(`#${control.attributes('aria-controls')}`)
      expect(control.attributes('aria-expanded')).toBe('false')
      await control.trigger('click')
      expect(control.attributes('aria-expanded')).toBe('true')
      expect(tools.classes()).toContain('expanded')
      expect(tools.get(`[data-testid="${target}"]`).element.disabled).toBe(false)
      await control.trigger('click')
      expect(tools.classes()).not.toContain('expanded')
    }
    expect(wrapper.getComponent(VisualFlowCanvas).element).toBe(canvas)
    expect(vm.dirty).toBe(false)
    expect(api.createFlow).not.toHaveBeenCalled()
  })
  it.each(['zh-CN', 'en-US'])('starts on the real editor, names, creates and reopens an unconfigured graph (%s)', async locale => {
    const messages = locale === 'en-US' ? en : zh
    const vm = await render(FlowDesigner, { fresh: true, realWidgets: true, locale })
    expect(wrapper.get('[data-testid="job-tab-design"]').attributes('aria-selected')).toBe('true')
    expect(wrapper.getComponent(FileDagEditor).props('disabled')).toBe(false)
    expect(wrapper.find('.pipeline-workspace').exists()).toBe(false)
    expect(wrapper.find('[data-testid="convert-workflow-dag"]').exists()).toBe(false)
    expect(vm.dirty).toBe(false)
    for (const id of ['union', 'join', 'route', 'fanout', 'linear']) {
      const button = wrapper.get(`[data-testid="workflow-start-${id}"]`)
      expect(button.isVisible()).toBe(true)
      expect(button.text()).toBe(messages.dfDagEntry[id])
    }
    await wrapper.get('#flow-quick-name').setValue('Cross-database draft')
    expect(wrapper.get('#flow-name').element.value).toBe('Cross-database draft')
    await wrapper.get('[data-testid="save-flow"]').trigger('click')
    await flushPromises()
    expect(api.createFlow).toHaveBeenCalledTimes(1)
    const [body] = api.createFlow.mock.calls[0]
    expect(body.name).toBe('Cross-database draft')
    expect(body.definition.nodes.filter(node => node.kind === 'JDBC_SOURCE')).toHaveLength(2)
    expect(body.definition.nodes.filter(node => node.kind === 'MAP').map(node => node.config.mappings)).toEqual([[], []])
    expect(body.definition.nodes.some(node => node.kind === 'UNION_ALL')).toBe(true)
    expect(api.replace).toHaveBeenCalledWith({ name: 'FlowDesigner', params: { id: flowId } })
    api.getFlow.mockResolvedValue({ ...cloneJson(body), id: flowId, revision: 1 })
    api.route.name = 'FlowDesigner'
    api.route.params = { id: flowId }
    await flushPromises()
    expect(api.getFlow).toHaveBeenCalledWith(flowId)
    expect(wrapper.getComponent(FileDagEditor).props('definition')).toEqual(body.definition)
    expect(wrapper.find('[data-testid="workflow-start-linear"]').exists()).toBe(false)
    expect(vm.dirty).toBe(false)
    expect(api.publishFlow).not.toHaveBeenCalled()
  })

  it('keeps the original settings flow and Ctrl+S for a new graph, including missing-name focus', async () => {
    await render(FlowDesigner, { fresh: true, realWidgets: true })
    await wrapper.get('[data-testid="save-flow"]').trigger('click')
    await flushPromises()
    expect(api.createFlow).not.toHaveBeenCalled()
    expect(document.activeElement).toBe(wrapper.get('#flow-name').element)
    await wrapper.get('#flow-name').setValue('Named in settings')
    await wrapper.get('[data-testid="job-tab-design"]').trigger('click')
    expect(wrapper.get('#flow-quick-name').element.value).toBe('Named in settings')
    window.dispatchEvent(new KeyboardEvent('keydown', { ctrlKey: true, key: 's' }))
    await flushPromises()
    expect(api.createFlow.mock.calls[0][0].name).toBe('Named in settings')
    expect(api.createFlow.mock.calls[0][0].definition.protocolVersion).toBe(2)
  })

  it('shows the missing join keys or route condition and protects user wiring when changing starts', async () => {
    const vm = await render(FlowDesigner, { fresh: true, realWidgets: true })
    await wrapper.get('#flow-quick-name').setValue('Keep this title')
    await wrapper.get('[data-testid="workflow-start-join"]').trigger('click')
    await flushPromises()
    expect(api.confirm).not.toHaveBeenCalled()
    expect(vm.form.dag.definition.nodes.some(node => node.kind === 'JOIN')).toBe(true)
    expect(vm.initialDagSelection).toBe(vm.form.dag.definition.nodes.find(node => node.kind === 'JOIN').id)
    expect(wrapper.text()).toContain(zh.dfDagEntry.needKeys)
    expect(wrapper.get('[data-testid="save-flow"]').element.disabled).toBe(true)
    await wrapper.get('[data-testid="workflow-start-route"]').trigger('click')
    await flushPromises()
    expect(vm.initialDagSelection).toBe(vm.form.dag.definition.nodes.find(node => node.kind === 'ROUTE').id)
    expect(api.confirm).not.toHaveBeenCalled()
    expect(wrapper.text()).toContain(zh.dfDagEntry.needCondition)
    expect(wrapper.get('[data-testid="save-flow"]').element.disabled).toBe(true)
    const edited = cloneJson(vm.form.dag.definition)
    edited.nodes[0].config.table = 'real_changes'
    wrapper.getComponent(FileDagEditor).vm.$emit('update:definition', edited)
    await wrapper.get('[data-testid="workflow-start-fanout"]').trigger('click')
    await flushPromises()
    expect(api.confirm).toHaveBeenCalledTimes(1)
    expect(vm.form.dag.definition).toEqual(edited)
    api.confirm.mockResolvedValueOnce('confirm')
    await wrapper.get('[data-testid="workflow-start-fanout"]').trigger('click')
    await flushPromises()
    expect(vm.form.dag.definition.nodes.filter(node => node.kind === 'JDBC_SINK')).toHaveLength(2)
    expect(vm.form.dag.definition.nodes.some(node => node.kind === 'ROUTE')).toBe(false)
    expect(vm.form.name).toBe('Keep this title')
    expect(api.createFlow).not.toHaveBeenCalled()
  })

  it('does not let late confirmation replace a newer draft or cross sessions', async () => {
    const vm = await render(FlowDesigner, { fresh: true })
    const confirmation = deferred()
    api.confirm.mockReturnValue(confirmation.promise)
    vm.form.dag.definition.nodes[0].config.table = 'before'
    await wrapper.get('[data-testid="workflow-start-linear"]').trigger('click')
    expect(api.confirm).toHaveBeenCalledOnce()
    api.user.sessionRevision++
    await flushPromises()
    vm.form.dag.definition.nodes[0].config.table = 'after'
    confirmation.resolve('confirm')
    await flushPromises()
    expect(vm.form.dag.definition.nodes[0].config.table).toBe('after')
    expect(vm.dagEnabled).toBe(true)
  })

  it('keeps the delete filter when selecting real endpoints and removes disabled watermark columns', async () => {
    const vm = await render(FlowDesigner, { fresh: true })
    await vm.applyFlowTemplate('jdbc-delete-marked')
    vm.changeDataSource('source', 1)
    vm.changeSchema('source', 'public')
    vm.changeTable('source', 'customer_delete_batch')
    vm.changeDataSource('sink', 2)
    vm.changeSchema('sink', 'dw')
    vm.changeTable('sink', 'dim_customers')
    vm.setConfig('source', 'watermarkMode', 'APPEND_ONLY')
    vm.setConfig('source', 'watermarkColumns', ['id'])
    vm.setConfig('source', 'watermarkMode', '')
    const [source, filter, map] = draftPayload(vm.form).definition.nodes
    expect(source.config).not.toHaveProperty('watermarkColumns')
    expect(source.config.deleteFlagColumn).toBe('is_deleted')
    expect(filter.config.predicate).toEqual({ op: 'EQ', field: 'is_deleted', value: true })
    expect(map.config.mappings).toEqual([{ source: 'id', target: 'id' }])
  })

  it('preserves file selection, pending uploads and operations when another start is requested', async () => {
    const vm = await render(FlowDesigner, { fresh: true })
    await wrapper.get('[data-testid="workflow-start-linear"]').trigger('click')
    const picked = chooseFile(vm)
    await nextTick()
    expect(wrapper.get('[data-testid="workflow-start-join"]').element.disabled).toBe(true)
    await vm.applyFlowTemplate('jdbc-sync')
    expect(vm.selectedFile).toBe(picked)
    expect(vm.form.sourceKind).toBe('FILE_SOURCE')
    expect(vm.form.name).toBe('')
    api.uploadEtlFile.mockRejectedValueOnce(httpFailure(503, 'upload response lost'))
    await vm.uploadFile()
    const key = vm.pendingUpload.key
    await vm.chooseStart('join')
    expect(vm.pendingUpload.key).toBe(key)
    expect(vm.pendingUpload.file).toBe(picked)
    expect(vm.dagEnabled).toBe(false)
  })

  it('opens a saved simple job in its own editor and selects the last converted node without changing the saved job', async () => {
    const vm = await render(FlowDesigner)
    expect(vm.dagEnabled).toBe(false)
    expect(wrapper.find('.pipeline-workspace').exists()).toBe(true)
    expect(wrapper.find('[data-testid="workflow-start-union"]').exists()).toBe(false)
    await wrapper.get('[data-testid="convert-workflow-dag"]').trigger('click')
    expect(vm.dagEnabled).toBe(true)
    expect(vm.initialDagSelection).toBe(vm.form.dag.definition.nodes.at(-1).id)
    expect(vm.notice).toBe(zh.dfDagEntry.branchAdded)
    expect(vm.flow).toEqual(savedFlow())
    expect(api.saveFlowDraft).not.toHaveBeenCalled()
    expect(api.publishFlow).not.toHaveBeenCalled()
  })

  it.each(['union', 'join'])('protects partial JSON on an unchanged %s starter until replacement is confirmed', async start => {
    const vm = await render(FlowDesigner, { fresh: true, realWidgets: true })
    if (start === 'join') {
      await wrapper.get('[data-testid="workflow-start-join"]').trigger('click')
      expect(vm.draftBody).toBeNull()
    }
    const child = wrapper.getComponent(FileDagEditor)
    const original = cloneJson(child.props('definition'))
    const configure = child.get('[data-testid="dag-configure"]')
    await child.get('[data-testid="dag-selected-node"]').setValue('map_1')
    await configure.trigger('click')
    await child.get('[data-testid="dag-toggle-json-mode"]').trigger('click')
    const partial = '{"mappings":['
    await child.get('[data-testid="dag-config-json"]').setValue(partial)
    await child.get('[data-testid="node-dialog-done"]').trigger('click')
    expect(vm.form.dag.definition).toEqual(original)
    expect(api.confirm).not.toHaveBeenCalled()
    const next = wrapper.get('[data-testid="workflow-start-fanout"]')
    await next.trigger('click')
    await flushPromises()
    expect(api.confirm).toHaveBeenCalledOnce()
    expect(wrapper.getComponent(FileDagEditor).element).toBe(child.element)
    expect(vm.activeStart).toBe(start)
    await configure.trigger('click')
    expect(child.get('[data-testid="dag-config-json"]').element.value).toBe(partial)
    await child.get('[data-testid="node-dialog-done"]').trigger('click')
    api.confirm.mockResolvedValueOnce('confirm')
    await next.trigger('click')
    await flushPromises()
    expect(api.confirm).toHaveBeenCalledTimes(2)
    expect(vm.activeStart).toBe('fanout')
    expect(vm.form.dag.definition.nodes.filter(node => node.kind === 'JDBC_SINK')).toHaveLength(2)
    await wrapper.get('[data-testid="workflow-start-linear"]').trigger('click')
    expect(vm.dagEnabled).toBe(false)
    expect(api.confirm).toHaveBeenCalledTimes(2)
  })

  it('does not apply a late admin-only selection list to a later non-admin session', async () => {
    const delayed = deferred()
    api.user.isAdmin = true
    api.listEtlSecrets.mockReturnValueOnce(delayed.promise)
    const vm = await render(FlowDesigner, { fresh: true })
    expect(api.listEtlSecrets).toHaveBeenCalledOnce()
    api.user.isAdmin = false
    api.user.sessionRevision++
    await flushPromises()
    delayed.resolve({ items: [{ name: 'unavailable' }] })
    await flushPromises()
    expect(vm.availableSecrets).toEqual([])
    expect(wrapper.getComponent(FileDagEditor).props('secrets')).toEqual([])
  })

  it('does not offer creation actions to viewers or permit an indirect start', async () => {
    const vm = await render(FlowDesigner, { fresh: true, viewer: true })
    expect(wrapper.find('[data-testid="workflow-start-linear"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="save-flow"]').exists()).toBe(false)
    await vm.applyFlowTemplate('jdbc-sync')
    await vm.saveDraft()
    expect(api.createFlow).not.toHaveBeenCalled()
    expect(vm.form.name).toBe('')
  })
})

describe('job workspace navigation and linked run selection', () => {
  it.each(['runs', 'versions'])('opens new jobs with a %s query on the available settings panel', async tab => {
    api.route.query = { tab }
    const vm = await render(FlowDesigner, { fresh: true })
    expect(vm.activeTab).toBe('settings')
    expect(wrapper.get('#job-panel-settings').isVisible()).toBe(true)
    expect(wrapper.get(`[data-testid="job-tab-${tab}"]`).element.disabled).toBe(true)
    expect(wrapper.get('[role="tab"][aria-selected="true"]').attributes('data-testid')).toBe('job-tab-settings')
  })

  it('uses arrow, Home and End keys with one focusable tab and skips unavailable history', async () => {
    await render(FlowDesigner, { fresh: true, realWidgets: true })
    const settings = wrapper.get('[data-testid="job-tab-settings"]')
    settings.element.focus()
    await settings.trigger('keydown', { key: 'ArrowRight' })
    await flushPromises()
    expect(document.activeElement).toBe(wrapper.get('[data-testid="job-tab-definition"]').element)
    expect(wrapper.findAll('[role="tab"][tabindex="0"]')).toHaveLength(1)
    await wrapper.get('[data-testid="job-tab-definition"]').trigger('keydown', { key: 'Home' })
    expect(document.activeElement).toBe(wrapper.get('[data-testid="job-tab-design"]').element)
    await wrapper.get('[data-testid="job-tab-design"]').trigger('keydown', { key: 'End' })
    expect(document.activeElement).toBe(wrapper.get('[data-testid="job-tab-definition"]').element)
  })

  it('preserves the mounted editor and keyboard focus when tab navigation replaces equivalent route params', async () => {
    api.getFlow.mockResolvedValue(savedChainFlow())
    const vm = await render(FlowDesigner, { realWidgets: true })
    const originalTab = wrapper.get('[data-testid="job-tab-design"]').element
    vm.form.name = 'Unsaved workspace title'
    vm.updateChainPredicateJson(1, '{ invalid predicate')
    const file = chooseFile(vm)
    api.replace.mockImplementation(async ({ query }) => {
      // Vue Router creates a fresh params object for the same job when only the query changes.
      api.route.params = { id: flowId }
      api.route.query = query
      await nextTick()
    })
    originalTab.focus()
    await wrapper.get('[data-testid="job-tab-design"]').trigger('keydown', { key: 'ArrowRight' })
    await flushPromises()
    expect(api.getFlow).toHaveBeenCalledTimes(1)
    expect(wrapper.get('[data-testid="job-tab-design"]').element).toBe(originalTab)
    expect(document.activeElement).toBe(wrapper.get('[data-testid="job-tab-settings"]').element)
    expect(vm.form.name).toBe('Unsaved workspace title')
    expect(vm.predicateJsonDrafts.filter_second.text).toBe('{ invalid predicate')
    expect(vm.selectedFile).toBe(file)
  })

  it('returns an empty-name save to the settings field without losing the mounted source input', async () => {
    const vm = await render(FlowDesigner, { fresh: true, realWidgets: true })
    await wrapper.get('[data-testid="job-tab-design"]').trigger('click')
    await wrapper.get('[data-testid="workflow-start-linear"]').trigger('click')
    await configureStage('source')
    expect(wrapper.get('#source-where').isVisible()).toBe(true)
    await wrapper.get('#source-where').setValue('id > 7')
    await closeNodeDialog()
    await wrapper.get('[data-testid="save-flow"]').trigger('click')
    await flushPromises()
    expect(wrapper.get('#flow-name').isVisible()).toBe(true)
    expect(document.activeElement).toBe(wrapper.get('#flow-name').element)
    expect(vm.form.source.whereCondition).toBe('id > 7')
    expect(api.createFlow).not.toHaveBeenCalled()
  })

  it('preserves invalid predicate input, selected upload and node identity across workspace tabs', async () => {
    api.getFlow.mockResolvedValue(savedChainFlow())
    const vm = await render(FlowDesigner, { realWidgets: true })
    await configureStage('chain:filter_second')
    vm.updateChainPredicateJson(1, '{')
    await closeNodeDialog()
    const file = chooseFile(vm)
    await wrapper.get('[data-testid="job-tab-settings"]').trigger('click')
    await wrapper.get('[data-testid="job-tab-definition"]').trigger('click')
    await wrapper.get('[data-testid="job-tab-design"]').trigger('click')
    expect(vm.predicateJsonDrafts.filter_second.text).toBe('{')
    expect(vm.selectedFile).toBe(file)
    expect(vm.selectedStage).toBe('chain:filter_second')
    expect(vm.dirty).toBe(true)
    const before = vm.form.chain.steps.map(step => step.id)
    vm.moveChainStep(1, -1)
    expect(vm.selectedStage).toBe('chain:filter_second')
    expect(vm.form.chain.steps.map(step => step.id)).toEqual(before.reverse())
    vm.removeChainStep(0)
    expect(vm.selectedStage).toBe('source')
  })

  it.each([false, true])('clears a linked run and invalidates its late response when the query becomes invalid (resolved=%s)', async resolved => {
    const delayed = deferred()
    api.route.query = { tab: 'runs', run: runId }
    api.getEtlRun.mockReturnValue(delayed.promise)
    const vm = await render()
    if (resolved) { delayed.resolve(serverRun()); await flushPromises() }
    api.route.query.run = 'invalid-id'
    await flushPromises()
    delayed.resolve(serverRun())
    await flushPromises()
    expect(vm.details.runs).toBeNull()
    expect(vm.detailLoading.runs).toBe(false)
    expect(vm.detailErrors.runs).toBe(zh.jobs.invalidResponse)
    expect(vm.artifactRecords).toEqual([])
    expect(api.getEtlRun).toHaveBeenCalledTimes(1)
  })

  it('rejects a run linked from a different flow', async () => {
    api.route.query = { tab: 'runs', run: runId }
    api.getEtlRun.mockResolvedValue(serverRun('SUCCEEDED', { flowId: otherId }))
    const vm = await render()
    expect(vm.details.runs).toBeNull()
    expect(vm.detailErrors.runs).toBe(zh.jobs.invalidResponse)
  })

  it('loads the current linked run after a runtime refresh releases selection', async () => {
    const delayed = deferred()
    const nextRunId = '0d161abc-6641-452f-9f7b-fc62ed84ee40'
    api.route.query = { tab: 'runs', run: runId }
    const vm = await render()
    vm.runtimeRun = serverRun('RUNNING')
    api.getEtlRun.mockReturnValueOnce(delayed.promise).mockResolvedValue(serverRun('SUCCEEDED', { id: nextRunId }))
    const refreshing = vm.refreshRuntimeRun()
    api.route.query.run = nextRunId
    await flushPromises()
    delayed.resolve(serverRun('RUNNING'))
    await refreshing
    await flushPromises()
    expect(api.getEtlRun).toHaveBeenLastCalledWith(nextRunId)
    expect(vm.details.runs.id).toBe(nextRunId)
    expect(vm.runtimeRun.id).toBe(runId)
  })

  it('keeps future definitions in their selected panel while preserving readable history', async () => {
    const future = savedFlow()
    future.definition.protocolVersion = 999
    api.getFlow.mockResolvedValue(future)
    await render()
    expect(wrapper.get('[data-testid="job-tab-design"]').element.disabled).toBe(true)
    expect(wrapper.get('[data-testid="job-tab-settings"]').element.disabled).toBe(true)
    expect(wrapper.get('#job-panel-definition').isVisible()).toBe(true)
    await wrapper.get('[data-testid="job-tab-runs"]').trigger('click')
    expect(wrapper.get('#job-panel-runs').isVisible()).toBe(true)
    expect(wrapper.get('#job-panel-definition').element.style.display).toBe('none')
    expect(wrapper.findAll('[role="tab"][aria-selected="true"]')).toHaveLength(1)
  })
})

describe('file DAG designer integration', () => {
  it('loads and saves the original DAG without flattening, reordering or altering IDs and ports', async () => {
    const original = savedDagFlow()
    original.definition.nodes.reverse()
    original.definition.edges.reverse()
    api.getFlow.mockResolvedValue(cloneJson(original))
    const vm = await render()
    expect(vm.supported).toBe(true)
    expect(vm.dagEnabled).toBe(true)
    expect(vm.dirty).toBe(false)
    expect(wrapper.findComponent(FileDagEditor).exists()).toBe(true)
    vm.setField('description', 'DAG note')
    await vm.saveDraft()
    const [id, body] = api.saveFlowDraft.mock.calls[0]
    expect(id).toBe(flowId)
    expect(body).toEqual({ expectedRevision: 3, name: original.name, description: 'DAG note', definition: original.definition })
    expect(Object.isFrozen(body.definition.nodes[0].config)).toBe(true)
    expect(api.uploadEtlFile).not.toHaveBeenCalled()
    expect(api.startFlowRun).not.toHaveBeenCalled()
  })
  it('lets an unwired route save and leave, but blocks preflight and publication even after saving', async () => {
    const flow = savedDagFlow()
    const { nodes, edges } = flow.definition
    nodes.push({ id: 'split', kind: 'ROUTE', config: {
      matchMode: 'FIRST_MATCH', defaultPort: 'default',
      cases: [{ port: 'case_0', label: 'vip', predicate: { field: 'order_id', op: 'IS_NOT_NULL' } }]
    } })
    edges.find(edge => edge.source === 'project').target = 'split'
    edges.push({ id: 'split_out', source: 'split', sourcePort: 'default', target: 'sink', targetPort: 'in' })
    api.getFlow.mockResolvedValue(cloneJson(flow))
    const vm = await render(FlowDesigner, { realWidgets: true })
    const child = wrapper.getComponent(FileDagEditor)
    expect(child.emitted('publish-validity').at(-1)).toEqual([false])
    expect(vm.fileDraftBlocked).toBe(false)
    expect(vm.canValidate).toBe(false)
    expect(api.leave()).toBe(true)
    vm.setField('description', 'Finish the vip branch tomorrow')
    await vm.saveDraft()
    await flushPromises()
    expect(api.saveFlowDraft).toHaveBeenCalledTimes(1)
    expect(vm.dirty).toBe(false)
    expect(vm.canValidate).toBe(false)
    await vm.preflight()
    await vm.publish()
    expect(api.validateFlow).not.toHaveBeenCalled()
    expect(api.publishFlow).not.toHaveBeenCalled()
    expect(api.leave()).toBe(true)
  })
  it.each(['publish', 'query'])('releases an open DAG dialog on %s navigation and keeps the editor mounted', async navigation => {
    const pending = deferred()
    api.publishFlow.mockReturnValueOnce(pending.promise)
    api.getFlow.mockResolvedValue(savedDagFlow())
    const vm = await render(FlowDesigner, { realWidgets: true })
    const child = wrapper.getComponent(FileDagEditor)
    const tabList = wrapper.get('.workspace-tabs').element
    const configure = child.get('[data-testid="dag-configure"]')
    await child.get('[data-testid="dag-selected-node"]').setValue('project')
    if (navigation === 'publish') {
      await wrapper.get('[data-testid="validate-flow"]').trigger('click')
      await flushPromises()
      await wrapper.get('[data-testid="publish-flow"]').trigger('click')
      expect(api.publishFlow).toHaveBeenCalledOnce()
      expect(child.props('disabled')).toBe(true)
    }
    configure.element.focus()
    await configure.trigger('click')
    expect(tabList.closest('[inert]')).not.toBeNull()
    expect(document.activeElement).toBe(child.get('[data-testid="node-dialog"] h2').element)
    if (navigation === 'publish') {
      pending.resolve(publishedVersion())
    } else {
      await child.get('[data-testid="dag-toggle-json-mode"]').trigger('click')
      await child.get('[data-testid="dag-config-json"]').setValue('{')
      api.route.query = { tab: 'versions' }
    }
    await flushPromises()
    expect(vm.activeTab).toBe('versions')
    expect(tabList.closest('[inert]')).toBeNull()
    expect(document.activeElement).toBe(wrapper.get('#job-tab-versions').element)
    await wrapper.get('#job-tab-versions').trigger('keydown', { key: 'Home' })
    expect(vm.activeTab).toBe('design')
    expect(document.activeElement).toBe(wrapper.get('#job-tab-design').element)
    expect(wrapper.getComponent(FileDagEditor).element).toBe(child.element)
    expect(child.get('[data-testid="node-dialog"]').isVisible()).toBe(false)
    await configure.trigger('click')
    expect(child.get('[data-testid="node-dialog"]').isVisible()).toBe(true)
    if (navigation === 'query') expect(child.get('[data-testid="dag-config-json"]').element.value).toBe('{')
  })
  it('blocks save, preflight and publication while a real child contains invalid JSON', async () => {
    api.getFlow.mockResolvedValue(savedDagFlow())
    const vm = await render(FlowDesigner, { realWidgets: true })
    await vm.preflight()
    expect(vm.canPublish).toBe(true)
    const child = wrapper.findComponent(FileDagEditor)
    await child.get('[data-testid="dag-selected-node"]').setValue('project')
    const openSettings = child.get('[data-testid="dag-configure"]')
    await openSettings.trigger('click')
    expect(child.get('[data-testid="node-dialog"]').isVisible()).toBe(true)
    expect(child.get('[data-testid="dag-config-json"]').isVisible()).toBe(false)
    await child.get('[data-testid="dag-toggle-json-mode"]').trigger('click')
    expect(child.get('[data-testid="dag-config-json"]').isVisible()).toBe(true)
    await child.get('[data-testid="dag-config-json"]').setValue('{')
    await child.get('[data-testid="node-dialog-done"]').trigger('click')
    expect(child.get('[data-testid="dag-config-json"]').isVisible()).toBe(false)
    expect(vm.fileDraftBlocked).toBe(true)
    await wrapper.get('[data-testid="job-tab-settings"]').trigger('click')
    await wrapper.get('[data-testid="job-tab-design"]').trigger('click')
    expect(wrapper.findComponent(FileDagEditor).element).toBe(child.element)
    await openSettings.trigger('click')
    expect(child.get('[data-testid="dag-config-json"]').element.value).toBe('{')
    expect(child.get('[data-testid="dag-config-json"]').isVisible()).toBe(true)
    expect(vm.fileDraftBlocked).toBe(true)
    expect(vm.canValidate).toBe(false)
    expect(vm.canPublish).toBe(false)
    await vm.saveDraft(); await vm.preflight(); await vm.publish()
    expect(api.saveFlowDraft).not.toHaveBeenCalled()
    expect(api.validateFlow).toHaveBeenCalledTimes(1)
    expect(api.publishFlow).not.toHaveBeenCalled()
    await child.get('[data-testid="dag-config-json"]').setValue(JSON.stringify(savedDagFlow().definition.nodes.find(node => node.id === 'project').config))
    expect(vm.fileDraftBlocked).toBe(false)
    expect(vm.canPublish).toBe(true)
    expect(vm.validation?.valid).toBe(true)
  })
  it('protects invalid child JSON on route leave, route update and refresh without marking the saved graph dirty', async () => {
    api.getFlow.mockResolvedValue(savedDagFlow())
    const vm = await render(FlowDesigner, { realWidgets: true })
    const child = wrapper.findComponent(FileDagEditor)
    await child.get('[data-testid="dag-selected-node"]').setValue('project')
    expect(api.leave()).toBe(true)
    expect(api.update()).toBe(true)
    const clean = new Event('beforeunload', { cancelable: true })
    window.dispatchEvent(clean)
    expect(clean.defaultPrevented).toBe(false)
    await child.get('[data-testid="dag-configure"]').trigger('click')
    await child.get('[data-testid="dag-toggle-json-mode"]').trigger('click')
    expect(child.get('[data-testid="dag-config-json"]').isVisible()).toBe(true)
    await child.get('[data-testid="dag-config-json"]').setValue('{')
    expect(vm.dirty).toBe(false)
    expect(await api.leave()).toBe(false)
    expect(await api.update()).toBe(false)
    expect(child.get('[data-testid="dag-config-json"]').element.value).toBe('{')
    const invalid = new Event('beforeunload', { cancelable: true })
    window.dispatchEvent(invalid)
    expect(invalid.defaultPrevented).toBe(true)
    api.confirm.mockResolvedValueOnce('confirm')
    expect(await api.leave()).toBe(true)
    await child.get('[data-testid="dag-config-json"]').setValue(JSON.stringify(savedDagFlow().definition.nodes.find(node => node.id === 'project').config))
    expect(api.leave()).toBe(true)
    expect(api.update()).toBe(true)
    const restored = new Event('beforeunload', { cancelable: true })
    window.dispatchEvent(restored)
    expect(restored.defaultPrevented).toBe(false)
    api.user.isIdentityReady = false
    expect(api.leave()).toBe(true)
  })
  it('invalidates preflight on graph changes and refuses publication until the changed graph is saved', async () => {
    api.getFlow.mockResolvedValue(savedDagFlow())
    const vm = await render()
    await vm.preflight()
    expect(vm.canPublish).toBe(true)
    const graph = cloneJson(vm.form.dag.definition)
    graph.nodes.find(node => node.kind === 'JDBC_SINK').config.table = 'other_rows'
    vm.updateDagDefinition(graph)
    await nextTick()
    expect(vm.dirty).toBe(true)
    expect(vm.validation).toBeNull()
    await vm.publish()
    expect(api.publishFlow).not.toHaveBeenCalled()
    await vm.saveDraft()
    expect(api.saveFlowDraft.mock.calls[0][1].definition).toEqual(graph)
  })
  it('keeps viewer DAGs inspectable while blocking metadata and all mutations', async () => {
    const flow = savedDagFlow()
    api.getFlow.mockResolvedValue(flow)
    const vm = await render(FlowDesigner, { viewer: true })
    expect(wrapper.findComponent(FileDagEditor).props('disabled')).toBe(true)
    const changed = cloneJson(flow.definition)
    changed.nodes[0].config.assetId = otherAssetId
    vm.updateDagDefinition(changed)
    vm.createFileDag()
    await vm.saveDraft(); await vm.preflight(); await vm.publish()
    expect(vm.form.dag.definition).toEqual(flow.definition)
    for (const key of ['getSourceList', 'getSourceSchemas', 'getSourceTables', 'getSourceColumns', 'saveFlowDraft', 'createFlow', 'validateFlow', 'publishFlow', 'startFlowRun']) expect(api[key]).not.toHaveBeenCalled()
  })
  it.each(['future protocol', 'unknown node', 'unknown config'])('preserves %s DAG read-only without mounting the editable child', async variant => {
    const flow = savedDagFlow()
    if (variant === 'future protocol') flow.definition.protocolVersion = 3
    if (variant === 'unknown node') flow.definition.nodes[0].kind = 'FUTURE_SOURCE'
    if (variant === 'unknown config') flow.definition.nodes[0].config.future = true
    api.getFlow.mockResolvedValue(cloneJson(flow))
    const vm = await render()
    expect(vm.supported).toBe(false)
    expect(vm.rawDefinition).toEqual(flow.definition)
    expect(wrapper.findComponent(FileDagEditor).exists()).toBe(false)
    await vm.saveDraft()
    expect(api.getSourceList).not.toHaveBeenCalled()
    expect(api.saveFlowDraft).not.toHaveBeenCalled()
  })
  it('creates a new explicit FILE DAG without uploading files, publishing or executing it', async () => {
    const vm = await render(FlowDesigner, { fresh: true })
    await wrapper.get('[data-testid="workflow-start-linear"]').trigger('click')
    vm.changeSourceKind('FILE_SOURCE')
    vm.setField('name', 'New file DAG')
    vm.createFileDag()
    await nextTick()
    expect(vm.dagEnabled).toBe(true)
    await vm.saveDraft()
    const [body] = api.createFlow.mock.calls[0]
    expect(body.definition.protocolVersion).toBe(2)
    expect(body.definition.nodes.filter(node => node.kind === 'FILE_SOURCE')).toHaveLength(2)
    expect(body.definition.nodes.filter(node => node.kind === 'UNION_ALL')).toHaveLength(1)
    expect(api.uploadEtlFile).not.toHaveBeenCalled()
    expect(api.publishFlow).not.toHaveBeenCalled()
    expect(api.startFlowRun).not.toHaveBeenCalled()
  })
  it('locks DAG edits during upload, permits clearing selection and preserves upload undo after saving', async () => {
    const original = savedDagFlow()
    api.getFlow.mockResolvedValue(original)
    api.saveFlowDraft.mockImplementation((id, body) => Promise.resolve({ ...body, id, revision: 4 }))
    const vm = await render(FlowDesigner, { realWidgets: true })
    const child = wrapper.findComponent(FileDagEditor)
    const file = sourceFile()
    vm.selectFile({ target: { files: [file], value: 'local-selection' } }, 'read_a')
    await nextTick()
    expect(vm.fileTargetId).toBe('read_a')
    expect(child.props('disabled')).toBe(true)
    vm.clearSelectedFile()
    await nextTick()
    expect(vm.selectedFile).toBeNull()
    expect(child.props('disabled')).toBe(false)

    vm.selectFile({ target: { files: [file], value: 'local-selection' } }, 'read_a')
    const delayed = deferred()
    api.uploadEtlFile.mockReturnValueOnce(delayed.promise)
    const upload = vm.uploadFile()
    await flushPromises()
    expect(vm.fileBusy).toBe('uploading')
    expect(child.props('disabled')).toBe(true)
    const attemptedEdit = cloneJson(vm.form.dag.definition)
    attemptedEdit.nodes.find(node => node.kind === 'JDBC_SINK').config.table = 'blocked_edit'
    vm.updateDagDefinition(attemptedEdit)
    expect(vm.form.dag.definition).toEqual(original.definition)

    delayed.resolve(asset({ assetId: otherAssetId }))
    await upload
    await nextTick()
    expect(vm.fileBusy).toBe('')
    expect(child.props('disabled')).toBe(false)
    expect(vm.form.dag.definition.nodes.find(node => node.id === 'read_a').config.assetId).toBe(otherAssetId)
    expect(child.get('[data-testid="dag-undo"]').element.disabled).toBe(false)
    await vm.saveDraft()
    expect(api.saveFlowDraft.mock.calls[0][1].definition.nodes.find(node => node.id === 'read_a').config.assetId).toBe(otherAssetId)
    await child.get('[data-testid="dag-undo"]').trigger('click')
    expect(vm.form.dag.definition).toEqual(original.definition)
    await child.get('[data-testid="dag-redo"]').trigger('click')
    expect(vm.form.dag.definition.nodes.find(node => node.id === 'read_a').config.assetId).toBe(otherAssetId)
  })
  it('keeps an unknown DAG upload bound to its original file, key and node until reconciliation', async () => {
    vi.stubGlobal('crypto', webcrypto)
    const original = savedDagFlow()
    const uploadedAssetId = '8c494b30-0c0f-8a72-aeca-8edfa007bd85'
    api.getFlow.mockResolvedValue(cloneJson(original))
    api.uploadEtlFile.mockRejectedValueOnce(httpFailure(503, 'upload response lost'))
    const vm = await render(FlowDesigner, { realWidgets: true })
    const child = wrapper.findComponent(FileDagEditor)
    await vm.preflight()
    expect(vm.canValidate).toBe(true)
    expect(vm.canPublish).toBe(true)
    expect(api.validateFlow).toHaveBeenCalledTimes(1)
    api.validateFlow.mockClear()

    const file = sourceFile()
    vm.selectFile({ target: { files: [file], value: 'local-selection' } }, 'read_a')
    await vm.uploadFile()
    await nextTick()
    const pending = vm.pendingUpload
    const originalCall = api.uploadEtlFile.mock.calls[0]
    expect(Object.isFrozen(pending)).toBe(true)
    expect(pending.file).toBe(file)
    expect(pending).toMatchObject({ key: originalCall[1], sizeBytes: file.size, sha256: fileSha, nodeId: 'read_a' })
    expect(pending.key).toMatch(/^etl-[0-9a-f]{32}$/)
    expect(originalCall.slice(0, 4)).toEqual([file, pending.key, file.size, fileSha])
    expect(api.getEtlFileUpload).toHaveBeenCalledTimes(1)
    expect(api.getEtlFileUpload).toHaveBeenNthCalledWith(1, pending.key, expect.objectContaining({ signal: expect.any(AbortSignal) }))
    expect(vm.fileBusy).toBe('')
    expect(vm.editorLocked).toBe(false)
    expect(vm.pendingOperation).toBeNull()
    expect(vm.fileDraftBlocked).toBe(true)
    expect(vm.canValidate).toBe(false)
    expect(vm.canPublish).toBe(false)
    expect(child.props('disabled')).toBe(true)

    vm.selectFile({ target: { files: [sourceFile('id\n2\n', 'replacement.csv')], value: 'replacement-selection' } }, 'read_b')
    vm.clearSelectedFile()
    const attemptedEdit = cloneJson(original.definition)
    attemptedEdit.nodes.find(node => node.id === 'read_b').config.assetId = uploadedAssetId
    vm.updateDagDefinition(attemptedEdit)
    await vm.uploadFile(); await vm.saveDraft(); await vm.preflight(); await vm.publish()
    expect(vm.selectedFile).toBe(file)
    expect(vm.fileTargetId).toBe('read_a')
    expect(vm.pendingUpload).toBe(pending)
    expect(vm.form.dag.definition).toEqual(original.definition)
    expect(api.uploadEtlFile).toHaveBeenCalledTimes(1)
    expect(api.saveFlowDraft).not.toHaveBeenCalled()
    expect(api.validateFlow).not.toHaveBeenCalled()
    expect(api.publishFlow).not.toHaveBeenCalled()

    const reconciled = deferred()
    api.getEtlFileUpload.mockReturnValueOnce(reconciled.promise)
    const retry = vm.retryUpload()
    await flushPromises()
    expect(vm.fileBusy).toBe('reconciling')
    expect(vm.pendingUpload).toBe(pending)
    expect(vm.selectedFile).toBe(file)
    expect(vm.fileTargetId).toBe('read_a')
    expect(child.props('disabled')).toBe(true)
    expect(vm.form.dag.definition).toEqual(original.definition)
    expect(api.getEtlFileUpload).toHaveBeenCalledTimes(2)
    expect(api.getEtlFileUpload).toHaveBeenNthCalledWith(2, pending.key, expect.objectContaining({ signal: expect.any(AbortSignal) }))
    expect(api.uploadEtlFile).toHaveBeenCalledTimes(1)

    reconciled.resolve(asset({ assetId: uploadedAssetId }))
    await retry
    await nextTick()
    const expected = cloneJson(original.definition)
    expected.nodes.find(node => node.id === 'read_a').config.assetId = uploadedAssetId
    expect(vm.form.dag.definition).toEqual(expected)
    expect(vm.pendingUpload).toBeNull()
    expect(vm.selectedFile).toBeNull()
    expect(vm.fileBusy).toBe('')
    expect(vm.fileDraftBlocked).toBe(false)
    expect(vm.fileError).toBe('')
    expect(vm.fileNotice).toBe(zh.jobs.file.uploaded)
    expect(child.props('disabled')).toBe(false)
    expect(api.uploadEtlFile).toHaveBeenCalledTimes(1)
    expect(api.saveFlowDraft).not.toHaveBeenCalled()
    expect(api.publishFlow).not.toHaveBeenCalled()
    expect(api.startFlowRun).not.toHaveBeenCalled()
    await child.get('[data-testid="dag-undo"]').trigger('click')
    expect(vm.form.dag.definition).toEqual(original.definition)
    await child.get('[data-testid="dag-redo"]').trigger('click')
    expect(vm.form.dag.definition).toEqual(expected)
  })
})

describe('P1 designer role and exact draft contract', () => {
  it('loads real namespaces, tables and columns without inventing public or accepting unsupported source types', async () => {
    const vm = await render()
    expect(api.getSourceList).toHaveBeenCalledWith({ page: 1, size: 100 }, { silent: true })
    expect(vm.sources.map(source => source.id)).toEqual([1, 2, 3, 4])
    expect(api.getSourceTables).toHaveBeenCalledWith(1, 'mysql_catalog')
    expect(api.getSourceColumns).toHaveBeenCalledWith(3, 'archive', 'orders_copy')
    expect(vm.metadata.source.columns).toEqual(columns)
    expect(vm.form.source.schema).toBe('mysql_catalog')
    expect(vm.dirty).toBe(false)
  })
  it('VIEWER reads drafts, paginated snapshots and runs without a single sources request or mutation', async () => {
    const vm = await render(FlowDesigner, { viewer: true })
    expect(api.getFlow).toHaveBeenCalledWith(flowId)
    expect(api.getFlowVersions).toHaveBeenCalledWith(flowId, { page: 1, pageSize: 20 })
    expect(api.getFlowRuns).toHaveBeenCalledWith(flowId, { page: 1, pageSize: 20 })
    for (const key of ['getSourceList', 'getSourceSchemas', 'getSourceTables', 'getSourceColumns']) expect(api[key]).not.toHaveBeenCalled()
    vm.setField('name', 'forbidden')
    await vm.saveDraft(); await vm.preflight(); await vm.publish()
    expect(vm.form.name).toBe('Orders job')
    expect(api.saveFlowDraft).not.toHaveBeenCalled()
    expect(api.validateFlow).not.toHaveBeenCalled()
    expect(api.publishFlow).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="save-flow"]').exists()).toBe(false)
    expect(wrapper.text()).toContain(zh.jobs.readOnly)
  })
  it('creates an incomplete named draft with an immutable exact body and caller-owned idempotency key', async () => {
    const vm = await render(FlowDesigner, { fresh: true })
    await wrapper.get('[data-testid="workflow-start-linear"]').trigger('click')
    await vm.saveDraft()
    expect(api.createFlow).not.toHaveBeenCalled()
    expect(vm.operationError).toBe(zh.jobs.nameRequired)
    vm.setField('name', '新草稿')
    await vm.saveDraft()
    const [body, key] = api.createFlow.mock.calls[0]
    expect(body).toEqual(draftPayload({ ...emptyDraft(), name: '新草稿' }))
    expect(Object.isFrozen(body.definition.nodes[0].config)).toBe(true)
    expect(key).toMatch(/^[A-Za-z0-9_.:-]{1,128}$/)
    expect(api.replace).toHaveBeenCalledWith({ name: 'FlowDesigner', params: { id: flowId } })
    expect(api.validateFlow).not.toHaveBeenCalled()
  })
  it('preserves unsupported future definitions read-only rather than flattening them', async () => {
    const definition = { protocolVersion: 1, nodes: [{ id: 'sql', kind: 'SQL', config: { sql: 'select 1' } }], edges: [] }
    api.getFlow.mockResolvedValue(savedFlow({ definition }))
    const vm = await render()
    expect(vm.supported).toBe(false)
    expect(vm.rawDefinition).toEqual(definition)
    await vm.saveDraft()
    expect(api.saveFlowDraft).not.toHaveBeenCalled()
    expect(api.getSourceList).not.toHaveBeenCalled()
    expect(wrapper.text()).toContain(zh.jobs.unsupportedDefinition)
  })
  it.each(['saved', 'published', 'runAccepted', 'cancelResponse', 'cancelConflict'])('retranslates %s notices after a locale change without replaying a mutation', async action => {
    const vm = await render()
    if (action === 'saved') await vm.saveDraft()
    if (action === 'published') { await vm.preflight(); await vm.publish() }
    if (action === 'runAccepted') await vm.runVersion(publishedVersion())
    if (action === 'cancelResponse' || action === 'cancelConflict') {
      if (action === 'cancelConflict') api.cancelEtlRun.mockRejectedValue(httpFailure(409))
      await vm.cancelRun(serverRun('RUNNING'))
    }
    const chinese = vm.notice
    expect(chinese).toBeTruthy()
    const mutations = ['saveFlowDraft', 'publishFlow', 'startFlowRun', 'cancelEtlRun'].map(key => api[key].mock.calls.length)
    wrapper.vm.$i18n.locale = 'en-US'
    await nextTick()
    const english = vm.notice
    expect(english).not.toBe(chinese)
    expect(wrapper.text()).toContain(english)
    if (action === 'runAccepted') expect(english).toContain(runId)
    expect(['saveFlowDraft', 'publishFlow', 'startFlowRun', 'cancelEtlRun'].map(key => api[key].mock.calls.length)).toEqual(mutations)
    wrapper.vm.$i18n.locale = 'zh-CN'
    await nextTick()
    expect(vm.notice).toBe(chinese)
    vm.setField('name', 'Changed after notice')
    expect(vm.notice).toBe('')
  })
  it('real Element Plus renders named, disabled read-only controls and translated English text', async () => {
    const vm = await render(FlowDesigner, { viewer: true, realWidgets: true, locale: 'en-US' })
    expect(wrapper.find('h1').text()).toBe('Orders job')
    await wrapper.get('[data-testid="job-tab-settings"]').trigger('click')
    expect(wrapper.get('#flow-name').isVisible()).toBe(true)
    expect(wrapper.get('#flow-name').attributes('disabled')).toBeDefined()
    expect(wrapper.get('#flow-name').attributes('aria-label')).toBe('Name')
    await wrapper.get('[data-testid="job-tab-design"]').trigger('click')
    await configureStage('source')
    expect(wrapper.get('#source-where').isVisible()).toBe(true)
    expect(wrapper.get('#source-where').attributes('disabled')).toBeDefined()
    expect(wrapper.getComponent(VisualFlowCanvas).props('readonly')).toBe(true)
    expect(wrapper.text()).toContain('JDBC_SOURCE')
    expect(wrapper.text()).toContain('MAP')
    expect(wrapper.text()).toContain('JDBC_SINK')
    expect(vm.editorLocked).toBe(true)
    expect(api.getSourceList).not.toHaveBeenCalled()
  })
})

describe('metadata identity, mapping targets and stale response guards', () => {
  it('saves and reloads one source mapped to two distinct legacy targets', async () => {
    api.getSourceColumns.mockImplementation(id => Promise.resolve(cloneJson(id === 3
      ? [...targetColumns, { columnName: 'order_id_copy', dataType: 4, primaryKey: false, nullable: false }]
      : columns)))
    const vm = await render()
    vm.addMapping()
    vm.updateMapping(1, 'source', 'id')
    vm.updateMapping(1, 'target', 'order_id_copy')
    expect(vm.columnUsed(1, 'source', 'id')).toBe(false)
    expect(vm.columnUsed(1, 'target', 'order_id')).toBe(true)
    await vm.saveDraft()
    const body = api.saveFlowDraft.mock.calls[0][1]
    const expected = [{ source: 'id', target: 'order_id' }, { source: 'id', target: 'order_id_copy' }]
    expect(body.definition.nodes.find(node => node.kind === 'MAP').config.mappings).toEqual(expected)
    api.getFlow.mockResolvedValue(savedFlow({ ...body, revision: 4 }))
    await vm.initialize()
    expect(vm.form.mappings).toEqual(expected)
    expect(vm.dirty).toBe(false)
  })
  it('preserves custom protocol-one IDs and graph ordering through save and reload', async () => {
    const original = savedFlow()
    const ids = { source: 'custom_input', mapping: 'custom_projection', sink: 'custom_output' }
    original.definition.nodes.forEach(node => { node.id = ids[node.id] })
    original.definition.edges.forEach((edge, index) => {
      edge.id = `custom_connection_${index}`
      edge.source = ids[edge.source]
      edge.target = ids[edge.target]
    })
    original.definition.nodes.reverse()
    original.definition.edges.reverse()
    api.getFlow.mockResolvedValue(cloneJson(original))
    const vm = await render()
    expect(vm.supported).toBe(true)
    expect(vm.dirty).toBe(false)
    vm.setField('name', 'Custom graph renamed')
    await vm.saveDraft()
    const body = api.saveFlowDraft.mock.calls[0][1]
    expect(body.definition).toEqual(original.definition)
    expect(body.name).toBe('Custom graph renamed')
    api.getFlow.mockResolvedValue({ ...original, ...body, revision: 4 })
    await vm.initialize()
    expect(vm.form.name).toBe('Custom graph renamed')
    expect(vm.dirty).toBe(false)
    vm.setField('description', 'Reloaded graph')
    await vm.saveDraft()
    expect(api.saveFlowDraft.mock.calls.at(-1)[1].definition).toEqual(original.definition)
  })
  it('source/table identity changes clear old mappings, filters and preflight without selecting a fake namespace', async () => {
    const vm = await render()
    await vm.preflight()
    expect(vm.validation.valid).toBe(true)
    vm.changeDataSource('source', 2)
    expect(vm.form.mappings).toEqual([])
    expect(vm.form.source.whereCondition).toBe('')
    expect(vm.form.source.schema).toBe('')
    expect(vm.form.source.table).toBe('')
    expect(vm.validation).toBeNull()
    await flushPromises()
    expect(vm.metadata.source.schemas).toEqual(['catalog_b'])
    expect(vm.form.source.schema).toBe('')
    vm.changeSchema('source', 'catalog_b')
    await flushPromises()
    vm.changeTable('source', 'orders')
    await flushPromises()
    vm.addMapping()
    vm.updateMapping(0, 'source', 'id')
    vm.updateMapping(0, 'target', 'order_id')
    vm.addMapping()
    vm.updateMapping(1, 'source', 'id')
    expect(vm.form.mappings[1].source).toBe('id')
    vm.updateMapping(1, 'target', 'order_id')
    expect(vm.form.mappings[1].target).toBe('')
    vm.updateMapping(1, 'source', 'name')
    vm.updateMapping(1, 'target', 'invented-column')
    expect(vm.form.mappings[1]).toEqual({ source: 'name', target: '' })
    vm.changeTable('sink', 'new_target')
    expect(vm.form.mappings).toEqual([])
  })
  it('ignores a previous data-source metadata response after a connection switch', async () => {
    const old = deferred()
    api.getSourceSchemas.mockImplementation(id => id === 1 ? old.promise : Promise.resolve(id === 2 ? ['catalog_b'] : ['archive']))
    const vm = await render()
    vm.changeDataSource('source', 2)
    await flushPromises()
    old.resolve(['old_catalog'])
    await flushPromises()
    expect(vm.metadata.source.schemas).toEqual(['catalog_b'])
    expect(vm.metadata.source.columns).toEqual([])
    expect(vm.form.source.dataSourceId).toBe(2)
  })
  it('ignores an old same-connection column response after a table switch', async () => {
    const old = deferred()
    api.getSourceColumns.mockImplementation((id, _schema, table) => id === 1 && table === 'orders' ? old.promise : Promise.resolve(id === 1 ? [{ columnName: 'new_id', primaryKey: true }] : targetColumns))
    const vm = await render()
    vm.changeTable('source', 'new_orders')
    await flushPromises()
    old.resolve(columns)
    await flushPromises()
    expect(vm.metadata.source.columns).toEqual([{ columnName: 'new_id', primaryKey: true }])
    expect(vm.form.source.table).toBe('new_orders')
  })
  it('shows metadata failures and never synthesizes columns or enables mapping', async () => {
    api.getSourceColumns.mockRejectedValue(httpFailure(403, 'metadata denied'))
    const vm = await render()
    expect(vm.metadata.source.columns).toEqual([])
    expect(vm.metadata.source.error).toBe('metadata denied')
    expect(vm.mappingLocked).toBe(true)
    vm.addMapping()
    expect(vm.form.mappings).toHaveLength(1)
  })
})

describe('revision-bound validation, publishing and safe uncertain writes', () => {
  it('requires saved revision preflight, invalidates on edits, and saves with expectedRevision', async () => {
    const vm = await render()
    vm.setField('name', 'edited')
    expect(vm.canValidate).toBe(false)
    await vm.preflight()
    expect(api.validateFlow).not.toHaveBeenCalled()
    await vm.saveDraft()
    expect(api.saveFlowDraft).toHaveBeenCalledWith(flowId, expect.objectContaining({ expectedRevision: 3, name: 'edited' }))
    expect(vm.flow.revision).toBe(4)
    api.validateFlow.mockResolvedValue({ valid: true, draftRevision: 4, protocolVersion: 1, plan: {} })
    await vm.preflight()
    expect(api.validateFlow).toHaveBeenCalledWith(flowId, 4, 'dev')
    expect(vm.canPublish).toBe(true)
    vm.setConfig('sink', 'batchSize', 50)
    expect(vm.validation).toBeNull()
    expect(vm.canPublish).toBe(false)
    await vm.publish()
    expect(api.publishFlow).not.toHaveBeenCalled()
  })
  it('locks relevant edits during preflight and cannot accidentally publish a late stale result', async () => {
    const delayed = deferred()
    api.validateFlow.mockReturnValue(delayed.promise)
    const vm = await render()
    const pending = vm.preflight()
    expect(vm.busy).toBe('validate')
    vm.setField('name', 'blocked')
    vm.changeTable('source', 'blocked')
    expect(vm.form.name).toBe('Orders job')
    expect(vm.form.source.table).toBe('orders')
    await vm.saveDraft(); await vm.preflight(); await vm.publish()
    expect(api.validateFlow).toHaveBeenCalledTimes(1)
    expect(api.saveFlowDraft).not.toHaveBeenCalled()
    // A programmatic mutation is also detected even though real UI handlers are locked.
    vm.form.name = 'external edit'
    delayed.resolve({ valid: true, draftRevision: 3 })
    await pending
    expect(vm.validation).toBeNull()
    expect(vm.canPublish).toBe(false)
  })
  it.each([['zh-CN', '检查库'], ['en-US', 'Check the database']])('explains a missing table during preflight without hiding its code: %s', async (locale, hint) => {
    api.validateFlow.mockRejectedValue(httpFailure(422, 'ETL_TABLE_NOT_FOUND'))
    const vm = await render(FlowDesigner, { locale })
    await vm.preflight()
    expect(vm.operationError).toContain('ETL_TABLE_NOT_FOUND')
    expect(vm.operationError).toContain(hint)
    expect(vm.canPublish).toBe(false)
  })
  it('renders exact semantic validation failures without claiming execution success', async () => {
    api.validateFlow.mockRejectedValue(httpFailure(422, 'ETL_PRIMARY_KEY_REQUIRED'))
    const vm = await render()
    await vm.preflight()
    expect(wrapper.text()).toContain('ETL_PRIMARY_KEY_REQUIRED')
    expect(vm.validation).toBeNull()
    expect(vm.canPublish).toBe(false)
    expect(vm.notice).toBe('')
  })
  it('does not overwrite a 409 draft, and reload requires explicit discard confirmation', async () => {
    api.saveFlowDraft.mockRejectedValue(httpFailure(409, 'ETL_DRAFT_CONFLICT'))
    const vm = await render()
    vm.setField('name', 'my edit')
    await vm.saveDraft()
    expect(vm.conflict).toBe(true)
    expect(vm.flow.revision).toBe(3)
    expect(vm.form.name).toBe('my edit')
    await vm.reloadDraft()
    expect(api.getFlow).toHaveBeenCalledTimes(1)
    api.confirm.mockResolvedValueOnce('confirm')
    api.getFlow.mockResolvedValueOnce(savedFlow({ name: 'server edit', revision: 5 }))
    await vm.reloadDraft()
    expect(vm.form.name).toBe('server edit')
    expect(vm.flow.revision).toBe(5)
    expect(api.saveFlowDraft).toHaveBeenCalledTimes(1)
  })
  it('retains the same immutable create body/key across an indeterminate failure and safe retry', async () => {
    api.createFlow.mockRejectedValueOnce(new Error('Network Error'))
    const vm = await render(FlowDesigner, { fresh: true })
    vm.setField('name', 'only once')
    await vm.saveDraft()
    const original = api.createFlow.mock.calls[0]
    expect(vm.pendingOperation.kind).toBe('create')
    expect(vm.editorLocked).toBe(true)
    vm.setField('name', 'must not change')
    await vm.saveDraft()
    expect(api.createFlow).toHaveBeenCalledTimes(1)
    expect(vm.form.name).toBe('only once')
    await vm.retryPending()
    expect(api.createFlow.mock.calls[1][0]).toBe(original[0])
    expect(api.createFlow.mock.calls[1][1]).toBe(original[1])
    expect(api.replace).toHaveBeenCalledTimes(1)
    expect(vm.pendingOperation).toBeNull()
  })
  it('retains publish expectedRevision/key after 503, and does not describe publication as a run', async () => {
    api.publishFlow.mockRejectedValueOnce(httpFailure(503, 'response lost'))
    const vm = await render()
    await vm.preflight()
    await vm.publish()
    const original = api.publishFlow.mock.calls[0]
    expect(original[1]).toEqual({ expectedRevision: 3, environmentCode: 'dev' })
    expect(vm.pendingOperation.kind).toBe('publish')
    await vm.retryPending()
    expect(api.publishFlow.mock.calls[1]).toEqual(original)
    expect(api.publishFlow.mock.calls[1][1]).toBe(original[1])
    expect(vm.notice).toContain('发布不代表已执行')
    expect(vm.pendingOperation).toBeNull()
    expect(api.getFlowRuns).toHaveBeenCalledTimes(1)
  })
  it('treats a lost PUT response as uncertain, requiring reconciliation rather than automatic resubmission', async () => {
    api.saveFlowDraft.mockRejectedValue(new Error('timeout'))
    const vm = await render()
    vm.setField('description', 'local copy')
    await vm.saveDraft()
    expect(vm.saveUnknown).toBe(true)
    expect(vm.editorLocked).toBe(true)
    await vm.saveDraft()
    expect(api.saveFlowDraft).toHaveBeenCalledTimes(1)
    expect(vm.form.description).toBe('local copy')
  })
  it('shows a current-session 401 without publication success or a fabricated version', async () => {
    api.publishFlow.mockRejectedValue(httpFailure(401, 'expired'))
    const vm = await render()
    await vm.preflight()
    await vm.publish()
    expect(vm.operationError).toBe('expired')
    expect(vm.notice).toBe('')
    expect(vm.history.versions.records).toEqual([])
    expect(vm.pendingOperation).toBeNull()
  })
})

describe('read-only history, identity changes and leave safety', () => {
  it('loads immutable snapshots and real run steps, showing UNKNOWN manual reconciliation and never a retry button', async () => {
    api.getFlowRuns.mockResolvedValue(page([{ id: 'run-1', flowId, status: 'UNKNOWN', executionGeneration: 2 }]))
    api.getFlowVersion.mockResolvedValue({ id: 'v-1', flowId, snapshot: { plan: { source: 'snapshot-only' } } })
    api.getEtlRun.mockResolvedValue({ id: 'run-1', flowId, status: 'UNKNOWN', executionGeneration: 2, steps: [{ id: 'sink', status: 'UNKNOWN' }] })
    const vm = await render(FlowDesigner, { viewer: true })
    await vm.loadDetail('versions', 'v-1')
    await vm.loadDetail('runs', 'run-1')
    expect(vm.details.versions.snapshot.plan.source).toBe('snapshot-only')
    expect(vm.details.runs.executionGeneration).toBe(2)
    expect(vm.hasUnknownRun).toBe(true)
    expect(vm.statusType('UNKNOWN')).toBe('warning')
    expect(vm.statusType('RUNNING')).not.toBe('success')
    expect(wrapper.text()).toContain(zh.jobs.unknownRun)
    expect(wrapper.find('[data-testid="retry-operation"]').exists()).toBe(false)
    await vm.loadHistory('runs', 2)
    expect(api.getFlowRuns).toHaveBeenLastCalledWith(flowId, { page: 2, pageSize: 20 })
  })
  it('ignores a create response after an A→B→A session revision change', async () => {
    const delayed = deferred()
    api.createFlow.mockReturnValue(delayed.promise)
    const vm = await render(FlowDesigner, { fresh: true })
    vm.setField('name', 'old-session')
    const pending = vm.saveDraft()
    api.user.sessionRevision += 2
    await nextTick()
    delayed.resolve({ ...draftPayload({ ...emptyDraft(), name: 'old-session' }), id: flowId, revision: 0 })
    await pending
    expect(vm.form.name).toBe('')
    expect(vm.flow).toBeNull()
    expect(api.replace).not.toHaveBeenCalled()
  })
  it('does not let a previous flow detail load overwrite a newly opened route', async () => {
    const old = deferred()
    api.getFlow.mockReturnValueOnce(old.promise).mockResolvedValueOnce(savedFlow({ id: otherId, name: 'new route' }))
    const vm = await render()
    api.route.params.id = otherId
    api.route.fullPath = `/jobs/${otherId}`
    await flushPromises()
    old.resolve(savedFlow({ name: 'late old route' }))
    await flushPromises()
    expect(vm.flow.id).toBe(otherId)
    expect(vm.form.name).toBe('new route')
  })
  it('does not strand a valid pending load when only an unrelated route query changes', async () => {
    const delayed = deferred()
    api.getFlow.mockReturnValue(delayed.promise)
    const vm = await render()
    api.route.fullPath = `/jobs/${flowId}?tab=versions`
    delayed.resolve(savedFlow())
    await flushPromises()
    expect(vm.flow.id).toBe(flowId)
    expect(vm.loaded).toBe(true)
    expect(vm.loading).toBe(false)
  })
  it('does not bind a write to a localStorage identity different from the rendered store', async () => {
    const vm = await render()
    localStorage.setItem('token', 'session-B')
    vm.form.name = 'changed'
    await vm.saveDraft(); await vm.preflight(); await vm.publish()
    expect(api.saveFlowDraft).not.toHaveBeenCalled()
    expect(api.publishFlow).not.toHaveBeenCalled()
  })
  it('prompts on unsaved route leave and beforeunload, but never blocks identity recovery', async () => {
    const vm = await render()
    expect(api.leave()).toBe(true)
    vm.setField('name', 'unsaved')
    expect(await api.leave()).toBe(false)
    const event = new Event('beforeunload', { cancelable: true })
    window.dispatchEvent(event)
    expect(event.defaultPrevented).toBe(true)
    api.confirm.mockResolvedValueOnce('confirm')
    expect(await api.update()).toBe(true)
    api.user.isIdentityReady = false
    expect(api.leave()).toBe(true)
  })
})

describe('frozen run acceptance and status-idempotent cancellation', () => {
  it('shows wall time in both run views even when the worker elapsed time differs', async () => {
    api.getEtlRun.mockResolvedValue(serverRun('SUCCEEDED', { startTime: '2026-12-21T01:01:01Z', endTime: '2026-12-21T01:01:05Z',
      resultSummary: { readRows: 3, batchedRows: 3, targetState: 'COMMITTED', elapsedMillis: 320 } }))
    const vm = await render(FlowDesigner, { realWidgets: true })
    vm.activeTab = 'runs'
    await vm.loadDetail('runs', runId)
    await nextTick()
    expect(wrapper.get('[data-testid="run-summary"]').text()).toContain('4.0 秒')
  })

  it('separates an incremental target refusal from an uncertain DDL outcome', async () => {
    api.getEtlRun.mockResolvedValue(serverRun('FAILED', { resultSummary: null,
      tablePreparation: [{ nodeId: 'output', status: 'WATERMARK_BLOCKED' }] }))
    const vm = await render(FlowDesigner, { realWidgets: true })
    vm.activeTab = 'runs'
    await vm.loadDetail('runs', runId)
    await nextTick()
    const receipt = wrapper.get('[data-testid="table-preparation"]')
    expect(receipt.text()).not.toContain(zh.dfTableCreation.ETL_TABLE_CREATION_UNCERTAIN)
    expect(receipt.get('[role="alert"]').text()).toContain(zh.dfTableCreation.watermarkBlocked)
  })

  it('does not erase a confirmed data commit when its incremental checkpoint is pending', async () => {
    api.getEtlRun.mockResolvedValue(serverRun('SUCCEEDED', { checkpointPending: true,
      resultSummary: { readRows: 2, batchedRows: 2, targetState: 'COMMITTED', code: 'NONE' } }))
    const vm = await render(FlowDesigner, { realWidgets: true })
    vm.activeTab = 'runs'
    await vm.loadDetail('runs', runId)
    await nextTick()
    expect(wrapper.get('[data-testid="run-summary"]').text()).toContain('COMMITTED')
    expect(wrapper.get('[data-testid="pending-checkpoint"]').text()).toContain(zh.dfTableCreation.pendingCheckpoint)
  })

  it('keeps DDL uncertainty visible without inventing a worker result', async () => {
    api.getEtlRun.mockResolvedValue(serverRun('FAILED', { resultSummary: null,
      tablePreparation: [{ nodeId: 'write_first', status: 'CREATED' }, { nodeId: 'write_second', status: 'UNCERTAIN', code: 'ETL_TABLE_CREATION_UNCERTAIN' }] }))
    const vm = await render(FlowDesigner, { realWidgets: true })
    vm.activeTab = 'runs'
    await vm.loadDetail('runs', runId)
    await nextTick()
    const receipt = wrapper.get('[data-testid="table-preparation"]')
    expect(receipt.text()).toContain('write_first')
    expect(receipt.text()).toContain('write_second')
    expect(receipt.text()).toContain(zh.dfTableCreation.ETL_TABLE_CREATION_UNCERTAIN)
    expect(wrapper.get('[data-testid="run-summary"]').text()).not.toContain('COMMITTED')
  })

  it('labels a multi-sink result as inputs received by the targets rather than source table reads', async () => {
    api.getEtlRun.mockResolvedValue(serverRun('SUCCEEDED', {
      resultSummary: { readRows: 3, batchedRows: 3, targetState: 'COMMITTED', code: 'NONE' },
      sinkReceipts: [{ nodeId: 'sink_1', commitOrder: 1, status: 'COMMITTED', targetState: 'COMMITTED', readRows: 3, batchedRows: 3 }]
    }))
    const vm = await render(FlowDesigner, { realWidgets: true })
    vm.activeTab = 'runs'
    await vm.loadDetail('runs', runId)
    await nextTick()
    const summary = wrapper.get('[data-testid="run-summary"]').text()
    expect(summary).toContain('各目标输入行数合计')
    expect(summary).not.toContain('读取行数')
  })

  it('shows node diagnostics with real zero counters in the formal run details', async () => {
    api.getEtlRun.mockResolvedValue(serverRun('SUCCEEDED', { nodeDiagnostics: {
      version: 1, nodes: [{ nodeId: 'source', kind: 'FILE_SOURCE', input: 0, output: 0, dropped: 0, rejected: 0, error: null }],
      events: [], eventsTruncated: false
    } }))
    const vm = await render(FlowDesigner, { realWidgets: true })
    vm.activeTab = 'runs'
    await vm.loadDetail('runs', runId)
    await nextTick()
    const panel = wrapper.get('[data-testid="node-diagnostics"]')
    expect(panel.findAll('tbody tr')).toHaveLength(1)
    expect(panel.findAll('tbody td.numeric').map(cell => cell.text())).toEqual(['0', '0', '0', '0'])
  })

  it('shows missing node diagnostics as unavailable without inventing zero rows', async () => {
    api.getEtlRun.mockResolvedValue(serverRun('SUCCEEDED', { nodeDiagnostics: null }))
    const vm = await render(FlowDesigner, { realWidgets: true })
    vm.activeTab = 'runs'
    await vm.loadDetail('runs', runId)
    await nextTick()
    const panel = wrapper.get('[data-testid="node-diagnostics"]')
    expect(panel.text()).toContain('节点诊断不可用')
    expect(panel.find('table').exists()).toBe(false)
  })

  it('keeps unknown node diagnostics out of both the panel and technical JSON', async () => {
    api.getEtlRun.mockResolvedValue(serverRun('FAILED', { nodeDiagnostics: {
      version: 99, nodes: [{ nodeId: 'source', input: 0 }], rawException: 'PRIVATE_ROW_AND_FIELD_SENTINEL'
    } }))
    const vm = await render(FlowDesigner, { realWidgets: true })
    vm.activeTab = 'runs'
    await vm.loadDetail('runs', runId)
    await nextTick()
    expect(wrapper.get('[data-testid="node-diagnostics"]').text()).toContain('诊断版本暂不支持')
    expect(wrapper.text()).not.toContain('PRIVATE_ROW_AND_FIELD_SENTINEL')
    expect(wrapper.find('.technical-details pre').text()).not.toContain('nodeDiagnostics')
  })

  it.each(['ADMIN', 'DBA'])('%s runs only an explicit published version, never implicitly saving/publishing a dirty draft', async role => {
    api.user.userRole = role
    api.getEtlRun.mockResolvedValue(serverRun('SUCCEEDED'))
    const vm = await render()
    vm.setField('name', 'unsaved draft is not the runtime input')
    await vm.runVersion(publishedVersion())
    expect(api.startFlowRun).toHaveBeenCalledWith(flowId, { versionId }, expect.stringMatching(/^[A-Za-z0-9_.:-]{1,128}$/))
    expect(Object.isFrozen(api.startFlowRun.mock.calls[0][1])).toBe(true)
    expect(api.getEtlRun).toHaveBeenCalledWith(runId)
    expect(vm.runtimeRun.status).toBe('SUCCEEDED')
    expect(vm.runtimeReconciled).toBe(true)
    expect(vm.notice).toContain('受理不代表已执行或成功')
    expect(api.saveFlowDraft).not.toHaveBeenCalled()
    expect(api.publishFlow).not.toHaveBeenCalled()
    expect(vm.form.name).toBe('unsaved draft is not the runtime input')
    expect(vm.dirty).toBe(true)
  })

  it('prevents duplicate submission and selection changes while retaining the captured original version body', async () => {
    const delayed = deferred()
    api.startFlowRun.mockReturnValue(delayed.promise)
    const vm = await render()
    const selected = publishedVersion()
    const pending = vm.runVersion(selected)
    // The schema probe is an await, so wait for it before the submission is observable.
    await flushPromises()
    const [, body] = api.startFlowRun.mock.calls[0]
    selected.id = otherVersionId
    await vm.runVersion(publishedVersion({ id: otherVersionId }))
    await vm.loadDetail('versions', otherVersionId)
    expect(api.startFlowRun).toHaveBeenCalledTimes(1)
    // Exactly one schema read for the captured version, and none for the second selection.
    expect(api.getFlowVersion.mock.calls.filter(([, id]) => id === versionId)).toHaveLength(1)
    expect(api.getFlowVersion.mock.calls.filter(([, id]) => id === otherVersionId)).toHaveLength(0)
    expect(body).toEqual({ versionId })
    expect(vm.editorLocked).toBe(true)
    delayed.resolve(serverRun('QUEUED'))
    await pending
    expect(vm.runtimeRun.status).toBe('RUNNING')
    expect(vm.canStartRun).toBe(false)
    expect(vm.pendingOperation).toBeNull()
  })

  it('replays an indeterminate acceptance with the same version/body/key, then GETs current UNKNOWN rather than trusting frozen QUEUED', async () => {
    api.startFlowRun.mockRejectedValueOnce(new Error('response lost'))
    api.getEtlRun.mockResolvedValue(serverRun('UNKNOWN'))
    const vm = await render()
    await vm.runVersion(publishedVersion())
    const original = api.startFlowRun.mock.calls[0]
    expect(vm.pendingOperation.kind).toBe('run')
    await vm.runVersion(publishedVersion({ id: otherVersionId }))
    vm.setField('name', 'blocked')
    expect(api.startFlowRun).toHaveBeenCalledTimes(1)
    expect(vm.form.name).toBe('Orders job')
    await vm.retryPending()
    expect(api.startFlowRun.mock.calls[1][1]).toBe(original[1])
    expect(api.startFlowRun.mock.calls[1][2]).toBe(original[2])
    expect(vm.runtimeRun.status).toBe('UNKNOWN')
    expect(vm.runtimeReconciled).toBe(true)
    expect(vm.canStartRun).toBe(false)
    expect(vm.cancellableRun(vm.runtimeRun)).toBe(false)
    expect(wrapper.text()).toContain(zh.jobs.unknownRun)
    expect(wrapper.find('[data-testid="retry-operation"]').exists()).toBe(false)
    await vm.runVersion(publishedVersion())
    expect(api.startFlowRun).toHaveBeenCalledTimes(2)
  })

  it.each([false, true])('retains a clean conflicted draft’s unresolved run until reload is explicitly confirmed (blocked=%s)', async blocked => {
    api.validateFlow.mockRejectedValue(httpFailure(409, 'ETL_DRAFT_CONFLICT'))
    api.startFlowRun.mockRejectedValueOnce(blocked ? httpFailure(409, 'ETL_IDEMPOTENCY_CONFLICT') : new Error('response lost'))
    const vm = await render()
    await vm.preflight()
    expect(vm.dirty).toBe(false)
    expect(vm.conflict).toBe(true)
    await vm.runVersion(publishedVersion())
    const original = vm.pendingOperation
    expect(original.kind).toBe('run')
    await vm.reloadDraft()
    expect(api.confirm).toHaveBeenCalledWith(zh.jobs.leaveUncertain, zh.jobs.leaveTitle, expect.any(Object))
    expect(api.getFlow).toHaveBeenCalledTimes(1)
    expect(vm.pendingOperation).toBe(original)
    expect(vm.canStartRun).toBe(false)
    if (blocked) {
      await vm.retryPending()
      expect(api.startFlowRun).toHaveBeenCalledTimes(1)
    } else {
      await vm.retryPending()
      expect(api.startFlowRun.mock.calls[1][1]).toBe(original.body)
      expect(api.startFlowRun.mock.calls[1][2]).toBe(original.key)
    }
  })

  it('requires explicit confirmation before reloading an accepted run whose current state is unavailable', async () => {
    api.getEtlRun.mockRejectedValue(httpFailure(503, 'state unavailable'))
    const vm = await render()
    await vm.runVersion(publishedVersion())
    const original = vm.runtimeRun
    expect(vm.dirty).toBe(false)
    expect(vm.runtimeReconciled).toBe(false)
    await vm.reloadDraft()
    expect(api.confirm).toHaveBeenCalledWith(zh.jobs.leaveUncertain, zh.jobs.leaveTitle, expect.any(Object))
    expect(api.getFlow).toHaveBeenCalledTimes(1)
    expect(vm.runtimeRun).toBe(original)
    expect(vm.runtimeReconciled).toBe(false)
    api.confirm.mockResolvedValueOnce('confirm')
    await vm.reloadDraft()
    expect(api.getFlow).toHaveBeenCalledTimes(2)
    expect(vm.runtimeRun).toBeNull()
    expect(api.startFlowRun).toHaveBeenCalledTimes(1)
  })

  it('keeps a run 409 locked with the original key/body and offers neither a new key nor an automatic retry', async () => {
    api.startFlowRun.mockRejectedValue(httpFailure(409, 'ETL_IDEMPOTENCY_CONFLICT'))
    const vm = await render()
    await vm.runVersion(publishedVersion())
    const original = api.startFlowRun.mock.calls[0]
    expect(vm.pendingOperation.blocked).toBe(true)
    expect(vm.pendingOperation.body).toBe(original[1])
    expect(vm.pendingOperation.key).toBe(original[2])
    expect(vm.conflict).toBe(false)
    expect(wrapper.text()).toContain(zh.jobs.runConflict)
    expect(wrapper.find('[data-testid="retry-operation"]').exists()).toBe(false)
    await vm.retryPending()
    await vm.runVersion(publishedVersion({ id: otherVersionId }))
    expect(api.startFlowRun).toHaveBeenCalledTimes(1)
    expect(api.getEtlRun).not.toHaveBeenCalled()
  })

  it('locks a known acceptance until current-state GET succeeds, without showing frozen state as current', async () => {
    api.getEtlRun.mockRejectedValueOnce(httpFailure(503, 'state unavailable')).mockResolvedValueOnce(serverRun('COMMITTING'))
    const vm = await render()
    await vm.runVersion(publishedVersion())
    expect(vm.runtimeReconciled).toBe(false)
    expect(vm.runtimeError).toBe('state unavailable')
    expect(wrapper.text()).toContain(zh.jobs.awaitRunState)
    expect(vm.canStartRun).toBe(false)
    expect(vm.cancellableRun(vm.runtimeRun)).toBe(false)
    await vm.refreshRuntimeRun()
    expect(vm.runtimeRun.status).toBe('COMMITTING')
    expect(vm.runtimeReconciled).toBe(true)
    expect(vm.statusType('COMMITTING')).toBe('warning')
    expect(vm.canStartRun).toBe(false)
    expect(vm.cancellableRun(vm.runtimeRun)).toBe(false)
    await vm.cancelRun(serverRun('RUNNING'))
    expect(api.cancelEtlRun).not.toHaveBeenCalled()
  })

  it.each(['QUEUED', 'STARTING', 'RUNNING'])('requests cancellation once for %s and reads back CANCEL_REQUESTED without claiming cancellation completion', async status => {
    const delayed = deferred()
    api.cancelEtlRun.mockReturnValue(delayed.promise)
    api.getFlowRuns.mockResolvedValue(page([serverRun(status)]))
    api.getEtlRun.mockResolvedValue(serverRun('CANCEL_REQUESTED'))
    const vm = await render()
    const pending = vm.cancelRun(serverRun(status))
    await vm.cancelRun(serverRun(status))
    expect(api.cancelEtlRun).toHaveBeenCalledTimes(1)
    expect(api.cancelEtlRun).toHaveBeenCalledWith(runId)
    delayed.resolve(serverRun('CANCEL_REQUESTED'))
    await pending
    expect(vm.runtimeRun.status).toBe('CANCEL_REQUESTED')
    expect(vm.notice).toBe(zh.jobs.cancelResponse)
    expect(vm.cancellableRun(vm.runtimeRun)).toBe(false)
    expect(vm.canStartRun).toBe(false)
    expect(api.getEtlRun).toHaveBeenCalledWith(runId)
  })

  it.each(['CANCEL_REQUESTED', 'COMMITTING', 'UNKNOWN', 'COMMIT_OUTCOME_UNKNOWN', 'SUCCEEDED', 'FAILED', 'CANCELLED'])('does not offer forced cancellation for %s', async status => {
    api.getFlowRuns.mockResolvedValue(page([serverRun(status)]))
    const vm = await render()
    await vm.cancelRun(serverRun(status))
    expect(vm.cancellableRun(serverRun(status))).toBe(false)
    expect(api.cancelEtlRun).not.toHaveBeenCalled()
    if (['CANCEL_REQUESTED', 'COMMITTING', 'UNKNOWN', 'COMMIT_OUTCOME_UNKNOWN'].includes(status)) {
      await vm.runVersion(publishedVersion())
      expect(api.startFlowRun).not.toHaveBeenCalled()
    }
  })

  it('reconciles a lost cancellation response before permitting any manual repeat', async () => {
    api.cancelEtlRun.mockRejectedValue(new Error('cancel response lost'))
    api.getEtlRun.mockResolvedValue(serverRun('CANCEL_REQUESTED'))
    const vm = await render()
    await vm.cancelRun(serverRun('RUNNING'))
    expect(vm.operationError).toBe('cancel response lost')
    expect(vm.notice).toBe('')
    expect(vm.runtimeRun.status).toBe('CANCEL_REQUESTED')
    await vm.cancelRun(serverRun('RUNNING'))
    expect(api.cancelEtlRun).toHaveBeenCalledTimes(1)
  })

  it('ignores a current-state read that completes after the acceptance session has changed', async () => {
    const delayed = deferred()
    api.getEtlRun.mockReturnValue(delayed.promise)
    const vm = await render()
    const pending = vm.runVersion(publishedVersion())
    await flushPromises()
    expect(vm.runtimeRefreshing).toBe(true)
    api.user.sessionRevision += 2
    await flushPromises()
    delayed.resolve(serverRun('SUCCEEDED'))
    await pending
    expect(vm.runtimeRun).toBeNull()
    expect(vm.details.runs).toBeNull()
    expect(vm.notice).toBe('')
  })

  it('does not let a late snapshot selection replace the version captured by an in-flight run', async () => {
    const old = deferred()
    // Only the previewed version is slow; the run's own schema probe answers immediately.
    api.getFlowVersion.mockImplementation((_flowId, id) => id === otherVersionId
      ? old.promise
      : Promise.resolve({ ...publishedVersion({ id }), snapshot: { definition: { protocolVersion: 1, nodes: [], edges: [] } } }))
    const vm = await render()
    const preview = vm.loadDetail('versions', otherVersionId)
    await vm.runVersion(publishedVersion())
    old.resolve({ ...publishedVersion({ id: otherVersionId }), snapshot: { plan: {} } })
    await preview
    expect(vm.details.versions).toBeNull()
    expect(api.startFlowRun.mock.calls[0][1]).toEqual({ versionId })
    expect(vm.runtimeRun.versionId).toBe(versionId)
  })

  it('opens the run parameter dialog from the version list when the published version declares parameters', async () => {
    // No version detail is opened first: the run button itself must discover the declaration.
    api.getFlowVersions.mockResolvedValue(page([publishedVersion()]))
    api.getFlowVersion.mockResolvedValue({
      ...publishedVersion(),
      snapshot: { definition: { protocolVersion: 1, nodes: [], edges: [],
        parameters: [{ name: 'cutoff', type: 'STRING', required: true }] } }
    })
    const vm = await render()
    await vm.runVersion(publishedVersion())
    expect(api.getFlowVersion).toHaveBeenCalledWith(flowId, versionId)
    expect(api.startFlowRun).not.toHaveBeenCalled()
    expect(vm.runParameterDialog.open).toBe(true)
    expect(vm.runParameterDialog.schema).toEqual([{ name: 'cutoff', type: 'STRING', required: true }])
    expect(vm.runParameterValidation.ok).toBe(false)
    // Supplying the required value enables submission and sends the exact resolved map.
    vm.setRunParameterValue({ name: 'cutoff', type: 'STRING' }, '2026-01-01')
    expect(vm.runParameterValidation.ok).toBe(true)
    await vm.submitRunParameters()
    expect(api.startFlowRun.mock.calls[0][1]).toEqual({ versionId, parameters: { cutoff: '2026-01-01' } })
    expect(vm.runParameterDialog.open).toBe(false)
  })

  async function renderRunParameters(parameters) {
    api.getFlowVersions.mockResolvedValue(page([publishedVersion()]))
    api.getFlowVersion.mockResolvedValue({
      ...publishedVersion(),
      snapshot: { definition: { protocolVersion: 1, nodes: [], edges: [], parameters } }
    })
    const vm = await render(FlowDesigner, { realWidgets: true })
    await vm.runVersion(publishedVersion())
    await flushPromises()
    // ElDialog teleports to the body. Exercise the native select and the real submit button.
    return new DOMWrapper(document.body)
  }

  it('blocks a cleared required BOOLEAN run parameter but accepts an explicit false', async () => {
    const dialog = await renderRunParameters([{ name: 'enabled', type: 'BOOLEAN', required: true }])
    const select = dialog.get('#run-parameter-enabled')
    const submit = dialog.get('[data-testid="submit-run-parameters"]')
    expect(select.element.selectedOptions[0].text).toBe(zh.jobs.runParameters.required)
    expect(submit.element.disabled).toBe(true)
    await select.setValue('true')
    expect(submit.element.disabled).toBe(false)
    await select.setValue('')
    expect(submit.element.disabled).toBe(true)
    expect(dialog.get('.run-parameter-field [role="alert"]').text()).toBe(zh.jobs.runParameters.error.ETL_PARAMETER_REQUIRED)
    await submit.trigger('click')
    expect(api.startFlowRun).not.toHaveBeenCalled()

    await select.setValue('false')
    await submit.trigger('click')
    expect(api.startFlowRun).toHaveBeenCalledTimes(1)
    expect(api.startFlowRun.mock.calls[0][1]).toEqual({ versionId, parameters: { enabled: false } })
  })

  it('omits a cleared optional BOOLEAN run parameter and resolves declared defaults after clearing', async () => {
    const dialog = await renderRunParameters([
      { name: 'optionalFlag', type: 'BOOLEAN', required: false },
      { name: 'dryRun', type: 'BOOLEAN', required: true, default: true },
      { name: 'disabledFlag', type: 'BOOLEAN', default: false },
      { name: 'nullableFlag', type: 'BOOLEAN', nullable: true, default: null },
      { name: 'note', type: 'STRING', required: true }
    ])
    for (const name of ['optionalFlag', 'dryRun', 'disabledFlag', 'nullableFlag']) {
      const select = dialog.get('#run-parameter-' + name)
      await select.setValue(name === 'disabledFlag' ? 'true' : 'false')
      await select.setValue('')
    }
    expect(dialog.get('#run-parameter-optionalFlag').element.selectedOptions[0].text).toBe(zh.jobs.runParameters.optional)
    expect(dialog.get('#run-parameter-dryRun').element.selectedOptions[0].text).toContain('true')
    const note = dialog.get('#run-parameter-note')
    await note.setValue('text')
    await note.setValue('')
    await dialog.get('[data-testid="submit-run-parameters"]').trigger('click')
    expect(api.startFlowRun).toHaveBeenCalledTimes(1)
    expect(api.startFlowRun.mock.calls[0][1]).toStrictEqual({
      versionId, parameters: { dryRun: true, disabledFlag: false, nullableFlag: null, note: '' }
    })
  })

  it('submits directly without a dialog when the published version declares no parameters', async () => {
    api.getFlowVersions.mockResolvedValue(page([publishedVersion()]))
    api.getFlowVersion.mockResolvedValue({
      ...publishedVersion(),
      snapshot: { definition: { protocolVersion: 1, nodes: [], edges: [], parameters: [] } }
    })
    const vm = await render()
    await vm.runVersion(publishedVersion())
    expect(api.getFlowVersion).toHaveBeenCalledWith(flowId, versionId)
    expect(vm.runParameterDialog.open).toBe(false)
    expect(api.startFlowRun).toHaveBeenCalledTimes(1)
    expect(api.startFlowRun.mock.calls[0][1]).toEqual({ versionId })
  })

  it('refuses to submit when the parameter declaration cannot be read', async () => {
    api.getFlowVersions.mockResolvedValue(page([publishedVersion()]))
    api.getFlowVersion.mockRejectedValue(httpFailure(503, 'ETL_STORE_UNAVAILABLE'))
    const vm = await render()
    await vm.runVersion(publishedVersion())
    // Fail closed: without the declaration we cannot prove no parameters are required.
    expect(api.startFlowRun).not.toHaveBeenCalled()
    expect(vm.runParameterDialog.open).toBe(false)
    expect(vm.operationError).toContain('ETL_STORE_UNAVAILABLE')
  })

  it('preserves cancellation 409, refreshes COMMIT_OUTCOME_UNKNOWN, and never force-cancels or reruns', async () => {
    api.getFlowRuns.mockResolvedValue(page([serverRun('RUNNING')]))
    api.cancelEtlRun.mockRejectedValue(httpFailure(409, 'ETL_CANCEL_COMMITTING'))
    api.getEtlRun.mockResolvedValue(serverRun('COMMIT_OUTCOME_UNKNOWN'))
    const vm = await render()
    await vm.cancelRun(serverRun('RUNNING'))
    expect(vm.operationError).toBe('ETL_CANCEL_COMMITTING')
    expect(vm.notice).toBe(zh.jobs.cancelConflict)
    expect(api.getEtlRun).toHaveBeenCalledWith(runId)
    expect(vm.runtimeRun.status).toBe('COMMIT_OUTCOME_UNKNOWN')
    await vm.cancelRun(serverRun('RUNNING'))
    await vm.runVersion(publishedVersion())
    expect(api.cancelEtlRun).toHaveBeenCalledTimes(1)
    expect(api.startFlowRun).not.toHaveBeenCalled()
  })

  it('VIEWER invokes neither runtime writes nor sources even via handlers, and real controls are absent', async () => {
    api.getFlowVersions.mockResolvedValue(page([publishedVersion()]))
    api.getFlowRuns.mockResolvedValue(page([serverRun('RUNNING')]))
    const vm = await render(FlowDesigner, { viewer: true, realWidgets: true })
    await vm.runVersion(publishedVersion())
    await vm.cancelRun(serverRun('RUNNING'))
    expect(api.startFlowRun).not.toHaveBeenCalled()
    expect(api.cancelEtlRun).not.toHaveBeenCalled()
    expect(api.getSourceList).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="run-version"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="cancel-run"]').exists()).toBe(false)
  })

  it('real Element Plus version-row action accepts the selected version and exposes only a safe cancel request', async () => {
    api.getFlowVersions.mockResolvedValue(page([publishedVersion(), publishedVersion({ id: otherVersionId, versionNo: 2 })]))
    const vm = await render(FlowDesigner, { realWidgets: true, locale: 'en-US' })
    await wrapper.get('[data-testid="job-tab-versions"]').trigger('click')
    const controls = wrapper.findAll('[data-testid="run-version"]')
    expect(controls).toHaveLength(2)
    expect(controls[0].text()).toBe(en.jobs.runVersion)
    expect(controls[0].isVisible()).toBe(true)
    await controls[0].trigger('click')
    await flushPromises()
    expect(api.startFlowRun).toHaveBeenCalledWith(flowId, { versionId }, expect.any(String))
    expect(vm.runtimeRun.status).toBe('RUNNING')
    expect(wrapper.text()).toContain(en.jobs.requestCancel)
    expect(wrapper.findAll('[data-testid="run-version"]').every(button => button.attributes('disabled') !== undefined)).toBe(true)
  })

  it('ignores old run acceptance after session A→B→A without fetching or painting it into the new session', async () => {
    const delayed = deferred()
    api.startFlowRun.mockReturnValue(delayed.promise)
    const vm = await render()
    const pending = vm.runVersion(publishedVersion())
    api.user.sessionRevision += 2
    await flushPromises()
    delayed.resolve(serverRun('QUEUED'))
    await pending
    expect(vm.runtimeRun).toBeNull()
    expect(vm.notice).toBe('')
    expect(api.getEtlRun).not.toHaveBeenCalled()
  })

  it('does not bind a late run acceptance or cancellation to a different flow route', async () => {
    const delayed = deferred()
    api.startFlowRun.mockReturnValue(delayed.promise)
    const vm = await render()
    const pending = vm.runVersion(publishedVersion())
    api.getFlow.mockResolvedValue(savedFlow({ id: otherId, name: 'other job' }))
    api.route.params.id = otherId
    api.route.fullPath = `/jobs/${otherId}`
    await flushPromises()
    delayed.resolve(serverRun('QUEUED'))
    await pending
    expect(vm.flow.id).toBe(otherId)
    expect(vm.runtimeRun).toBeNull()
    expect(api.getEtlRun).not.toHaveBeenCalled()
  })

  it('ignores late cancellation responses after identity change and never reports success on run 401', async () => {
    api.startFlowRun.mockRejectedValueOnce(httpFailure(401, 'expired'))
    const delayed = deferred()
    api.cancelEtlRun.mockReturnValue(delayed.promise)
    const vm = await render()
    await vm.runVersion(publishedVersion())
    expect(vm.operationError).toBe('expired')
    expect(vm.notice).toBe('')
    expect(vm.runtimeRun).toBeNull()
    const pending = vm.cancelRun(serverRun('RUNNING'))
    api.user.sessionRevision++
    await flushPromises()
    delayed.resolve(serverRun('CANCEL_REQUESTED'))
    await pending
    expect(vm.runtimeRun).toBeNull()
    expect(vm.notice).toBe('')
    expect(api.getEtlRun).not.toHaveBeenCalled()
  })
})

describe('FILE_SOURCE declaration, upload identity and generation guards', () => {
  beforeEach(() => {
    vi.stubGlobal('crypto', {
      getRandomValues: bytes => webcrypto.getRandomValues(bytes),
      subtle: { digest: vi.fn((algorithm, buffer) => {
        expect(algorithm).toBe('SHA-256')
        return Promise.resolve(Uint8Array.from(createHash('sha256').update(new Uint8Array(buffer)).digest()).buffer)
      }) }
    })
  })

  it('reads and saves an exact FILE_SOURCE schema with CAS, then reads it back without local upload state', async () => {
    api.getFlow.mockResolvedValue(savedFileFlow())
    let vm = await render()
    expect(vm.form.sourceKind).toBe('FILE_SOURCE')
    expect(vm.fileAsset).toEqual({ assetId, sizeBytes: fileText.length, sha256: fileSha })
    expect(api.getSourceSchemas.mock.calls.map(call => call[0])).toEqual([3])
    expect(api.getSourceColumns.mock.calls.map(call => call[0])).toEqual([3])
    expect(vm.sourceColumns.map(column => column.columnName)).toEqual(['record_id', 'label'])
    vm.changeFileFormat('NDJSON')
    vm.addFileField()
    vm.updateFileField(2, 'name', 'amount')
    vm.updateFileField(2, 'type', 'DECIMAL')
    vm.updateFileField(2, 'precision', 1000)
    vm.updateFileField(2, 'scale', 999)
    vm.updateFileField(2, 'nullable', false)
    vm.addMapping()
    vm.updateMapping(0, 'source', 'record_id')
    vm.updateMapping(0, 'target', 'order_id')
    await vm.saveDraft()
    const [id, body] = api.saveFlowDraft.mock.calls[0]
    expect(id).toBe(flowId)
    expect(body.expectedRevision).toBe(3)
    expect(body.definition.nodes[0]).toEqual({ id: 'source', kind: 'FILE_SOURCE', config: {
      assetId, format: 'NDJSON', fields: [
        { name: 'record_id', type: 'INT64', nullable: false }, { name: 'label', type: 'STRING', nullable: true, maxLength: 255 },
        { name: 'amount', type: 'DECIMAL', nullable: false, precision: 1000, scale: 999 }
      ]
    } })
    expect(Object.keys(body.definition.nodes[0].config)).toEqual(['assetId', 'format', 'fields'])
    expect(Object.isFrozen(body.definition.nodes[0].config.fields[2])).toBe(true)
    expect(vm.flow.revision).toBe(4)
    expect(vm.dirty).toBe(false)
    const saved = cloneJson(vm.flow)
    wrapper.unmount()
    api.getFlow.mockResolvedValue(saved)
    vm = await render()
    expect(draftPayload(vm.form)).toEqual({ name: body.name, description: body.description, definition: body.definition })
    expect(vm.selectedFile).toBeNull()
    expect(vm.pendingUpload).toBeNull()
    expect(api.uploadEtlFile).not.toHaveBeenCalled()
  })

  it('maps only declared file fields, rejects JDBC ghosts and clears mappings on schema/source identity changes', async () => {
    api.getFlow.mockResolvedValue(savedFileFlow())
    const vm = await render()
    vm.form.mappings = []
    vm.addMapping()
    vm.updateMapping(0, 'source', 'id')
    expect(vm.form.mappings[0].source).toBe('')
    vm.updateMapping(0, 'source', 'record_id')
    vm.updateMapping(0, 'target', 'order_id')
    vm.addMapping()
    vm.updateMapping(1, 'source', 'record_id')
    expect(vm.form.mappings[1].source).toBe('record_id')
    vm.updateFileField(0, 'name', 'new_id')
    expect(vm.form.mappings).toEqual([])
    expect(vm.sourceColumns[0].columnName).toBe('new_id')
    vm.addMapping()
    vm.updateMapping(0, 'source', 'new_id')
    vm.removeFileField(0)
    expect(vm.form.mappings).toEqual([])
    vm.changeSourceKind('JDBC_SOURCE')
    await flushPromises()
    expect(vm.sourceColumns).toEqual([])
    expect(vm.form.sourceKind).toBe('JDBC_SOURCE')
    vm.changeDataSource('source', 1)
    vm.changeSchema('source', 'mysql_catalog')
    vm.changeTable('source', 'orders')
    await flushPromises()
    expect(vm.sourceColumns).toEqual(columns)
    expect(api.getSourceColumns).toHaveBeenCalledWith(1, 'mysql_catalog', 'orders')
  })

  it('edits all nine logical types with only their bounded type-specific keys and explicit nullability', async () => {
    const vm = await render(FlowDesigner, { fresh: true })
    await wrapper.get('[data-testid="workflow-start-linear"]').trigger('click')
    vm.changeSourceKind('FILE_SOURCE')
    vm.addFileField()
    vm.updateFileField(0, 'name', 'value')
    const defaults = { BOOLEAN: {}, INT64: {}, DECIMAL: { precision: 38, scale: 0 }, STRING: { maxLength: 255 }, BINARY: { maxLength: 255 }, DATE: {}, TIME: { fractionalSecondPrecision: 0 }, LOCAL_DATETIME: { fractionalSecondPrecision: 0 }, INSTANT: { fractionalSecondPrecision: 0 } }
    for (const [type, constraints] of Object.entries(defaults)) {
      vm.updateFileField(0, 'type', type)
      expect(vm.form.fileSource.fields[0]).toEqual({ name: 'value', type, nullable: true, ...constraints })
    }
    vm.updateFileField(0, 'type', 'DECIMAL')
    vm.updateFileField(0, 'precision', 1000)
    vm.updateFileField(0, 'scale', 1000)
    vm.updateFileField(0, 'scale', 1001)
    vm.updateFileField(0, 'precision', 1001)
    expect(vm.form.fileSource.fields[0]).toMatchObject({ precision: 1000, scale: 1000 })
    vm.updateFileField(0, 'precision', 1)
    expect(vm.form.fileSource.fields[0]).toMatchObject({ precision: 1, scale: 1 })
    vm.updateFileField(0, 'precision', 0)
    vm.updateFileField(0, 'scale', 0)
    expect(vm.form.fileSource.fields[0]).toMatchObject({ precision: 1, scale: 0 })
    for (const type of ['STRING', 'BINARY']) {
      vm.updateFileField(0, 'type', type)
      vm.updateFileField(0, 'maxLength', 1048576)
      vm.updateFileField(0, 'maxLength', 1048577)
      expect(vm.form.fileSource.fields[0].maxLength).toBe(1048576)
      vm.updateFileField(0, 'maxLength', 1)
      vm.updateFileField(0, 'maxLength', 0)
      expect(vm.form.fileSource.fields[0].maxLength).toBe(1)
    }
    for (const type of ['TIME', 'LOCAL_DATETIME', 'INSTANT']) {
      vm.updateFileField(0, 'type', type)
      vm.updateFileField(0, 'fractionalSecondPrecision', 9)
      vm.updateFileField(0, 'fractionalSecondPrecision', 10)
      vm.updateFileField(0, 'fractionalSecondPrecision', -1)
      vm.updateFileField(0, 'fractionalSecondPrecision', 1.5)
      expect(vm.form.fileSource.fields[0].fractionalSecondPrecision).toBe(9)
      vm.updateFileField(0, 'fractionalSecondPrecision', 0)
      expect(vm.form.fileSource.fields[0].fractionalSecondPrecision).toBe(0)
    }
    vm.updateFileField(0, 'nullable', false)
    vm.updateFileField(0, 'type', 'FUTURE')
    expect(vm.form.fileSource.fields[0]).toEqual({ name: 'value', type: 'INSTANT', nullable: false, fractionalSecondPrecision: 0 })
    vm.addFileField()
    vm.updateFileField(1, 'name', 'value')
    expect(vm.fileSchemaError).toBe(zh.jobs.file.fieldNamesInvalid)
    expect(vm.mappingLocked).toBe(true)
    vm.setField('name', 'invalid duplicate schema')
    await vm.saveDraft()
    expect(api.createFlow).not.toHaveBeenCalled()
  })

  it.each(['CSV', 'JSON_ARRAY', 'NDJSON'])('selects %s explicitly and persists only assetId/format/fields after raw byte upload', async format => {
    const vm = await render()
    const file = chooseFile(vm)
    vm.changeFileFormat(format)
    await vm.saveDraft()
    expect(api.saveFlowDraft).not.toHaveBeenCalled()
    await vm.uploadFile()
    const [bytes, key, size, hash, options] = api.uploadEtlFile.mock.calls[0]
    expect(bytes).toBe(file)
    expect(size).toBe(file.size)
    expect(hash).toBe(fileSha)
    expect(key).toMatch(/^etl-[0-9a-f]{32}$/)
    expect(options.signal).toBeInstanceOf(AbortSignal)
    const [algorithm, buffer] = globalThis.crypto.subtle.digest.mock.calls[0]
    expect(algorithm).toBe('SHA-256')
    expect(Array.from(new Uint8Array(buffer))).toEqual(Array.from(new TextEncoder().encode(fileText)))
    expect(api.getEtlFileUpload).not.toHaveBeenCalled()
    expect(vm.form.fileSource.assetId).toBe(assetId)
    expect(vm.selectedFile).toBeNull()
    expect(vm.pendingUpload).toBeNull()
    expect(vm.fileNotice).toBe(zh.jobs.file.uploaded)
    expect(wrapper.get('[data-testid="file-sha256"]').text()).toBe(fileSha)
    await vm.saveDraft()
    const config = api.saveFlowDraft.mock.calls[0][1].definition.nodes[0].config
    expect(config).toEqual({ assetId, format, fields: [] })
    expect(JSON.stringify(config)).not.toContain(file.name)
    expect(JSON.stringify(config)).not.toContain(key)
    expect(JSON.stringify(config)).not.toContain('storageIdentity')
  })

  it('reconciles a lost response with the original key before showing upload success, without reposting', async () => {
    api.uploadEtlFile.mockRejectedValueOnce(new Error('upload timeout'))
    api.getEtlFileUpload.mockResolvedValueOnce(asset())
    const vm = await render()
    chooseFile(vm)
    await vm.uploadFile()
    const key = api.uploadEtlFile.mock.calls[0][1]
    expect(api.getEtlFileUpload).toHaveBeenCalledWith(key, expect.objectContaining({ signal: expect.any(AbortSignal) }))
    expect(api.uploadEtlFile).toHaveBeenCalledTimes(1)
    expect(vm.fileAsset.sha256).toBe(fileSha)
    expect(vm.form.fileSource.assetId).toBe(assetId)
    expect(vm.fileError).toBe('')
    expect(vm.pendingUpload).toBeNull()
    expect(vm.pendingOperation).toBeNull()
    expect(vm.conflict).toBe(false)
    expect(vm.saveUnknown).toBe(false)
  })

  it('freezes bytes/key/size/hash on unknown outcome and reconciles again before an explicit same-operation retry', async () => {
    api.uploadEtlFile.mockRejectedValueOnce(httpFailure(503, 'upload response lost'))
    const vm = await render()
    const file = chooseFile(vm)
    await vm.uploadFile()
    const original = api.uploadEtlFile.mock.calls[0]
    const pending = vm.pendingUpload
    expect(Object.isFrozen(pending)).toBe(true)
    expect(pending.file).toBe(file)
    expect(pending).toMatchObject({ key: original[1], sizeBytes: file.size, sha256: fileSha })
    expect(vm.pendingOperation).toBeNull()
    expect(vm.editorLocked).toBe(false)
    expect(vm.canStartRun).toBe(true)
    expect(vm.fileDraftBlocked).toBe(true)
    chooseFile(vm, sourceFile('replacement', 'other.csv'))
    vm.changeFileFormat('NDJSON')
    vm.clearSelectedFile()
    expect(vm.selectedFile).toBe(file)
    expect(vm.form.fileSource.format).toBe('CSV')
    await vm.uploadFile(); await vm.saveDraft()
    expect(api.uploadEtlFile).toHaveBeenCalledTimes(1)
    expect(api.saveFlowDraft).not.toHaveBeenCalled()
    expect(await api.leave()).toBe(false)
    expect(api.confirm).toHaveBeenCalledWith(zh.jobs.leaveUncertain, zh.jobs.leaveTitle, expect.any(Object))
    await vm.retryUpload()
    const retry = api.uploadEtlFile.mock.calls[1]
    expect(retry.slice(0, 4)).toEqual(original.slice(0, 4))
    expect(retry[0]).toBe(original[0])
    expect(api.getEtlFileUpload).toHaveBeenCalledTimes(2)
    expect(api.getEtlFileUpload.mock.invocationCallOrder[1]).toBeLessThan(api.uploadEtlFile.mock.invocationCallOrder[1])
    expect(vm.pendingUpload).toBeNull()
    expect(vm.form.fileSource.assetId).toBe(assetId)
    expect(api.publishFlow).not.toHaveBeenCalled()
    expect(api.startFlowRun).not.toHaveBeenCalled()
  })

  it('uses a newly visible reconciled asset on retry without a second POST and never accepts a mismatched digest', async () => {
    api.uploadEtlFile.mockRejectedValueOnce(new Error('lost'))
    api.getEtlFileUpload.mockResolvedValueOnce(asset({ sha256: 'a'.repeat(64) })).mockResolvedValueOnce(asset())
    const vm = await render()
    chooseFile(vm)
    await vm.uploadFile()
    expect(vm.form.fileSource.assetId).toBe('')
    expect(vm.pendingUpload).not.toBeNull()
    expect(vm.fileError).toBe(zh.jobs.invalidResponse)
    await vm.retryUpload()
    expect(api.uploadEtlFile).toHaveBeenCalledTimes(1)
    expect(vm.form.fileSource.assetId).toBe(assetId)
  })

  it.each([413, 422, 403])('renders definitive upload %s without claiming an asset or creating an uncertain flow operation', async status => {
    api.uploadEtlFile.mockRejectedValueOnce(httpFailure(status, 'ETL_FILE_REJECTED'))
    const vm = await render()
    const file = chooseFile(vm)
    await vm.uploadFile()
    expect(vm.fileError).toBe('ETL_FILE_REJECTED')
    expect(vm.pendingUpload).toBeNull()
    expect(vm.selectedFile).toBe(file)
    expect(vm.form.fileSource.assetId).toBe('')
    expect(vm.fileNotice).toBe('')
    expect(vm.fileBusy).toBe('')
    expect(vm.pendingOperation).toBeNull()
    expect(api.getEtlFileUpload).not.toHaveBeenCalled()
    vm.clearSelectedFile()
    expect(vm.fileDraftBlocked).toBe(false)
  })

  it('retains the upload timeout if the automatic same-key lookup is still inconclusive', async () => {
    api.uploadEtlFile.mockRejectedValueOnce(httpFailure(504, 'Gateway timeout'))
    const vm = await render()
    const file = chooseFile(vm)
    await vm.uploadFile()
    expect(api.uploadEtlFile).toHaveBeenCalledTimes(1)
    expect(api.getEtlFileUpload).toHaveBeenCalledWith(vm.pendingUpload.key, expect.anything())
    expect(vm.pendingUpload.file).toBe(file)
    expect(vm.fileError).toContain('Gateway timeout')
    expect(vm.fileError).toContain('ETL_FILE_NOT_FOUND')
  })

  it('keeps file 409 separate from draft/run conflicts and offers read-only reconciliation, never a new-key POST', async () => {
    api.uploadEtlFile.mockRejectedValueOnce(httpFailure(409, 'ETL_FILE_INCOMPLETE'))
    api.getEtlFileUpload.mockRejectedValue(httpFailure(409, 'ETL_FILE_INCOMPLETE'))
    const vm = await render()
    const file = chooseFile(vm)
    await vm.uploadFile()
    const key = vm.pendingUpload.key
    expect(vm.pendingUpload.blocked).toBe(true)
    expect(vm.pendingUpload.file).toBe(file)
    expect(vm.conflict).toBe(false)
    expect(vm.saveUnknown).toBe(false)
    expect(vm.pendingOperation).toBeNull()
    expect(wrapper.find('[data-testid="retry-upload"]').exists()).toBe(false)
    await vm.retryUpload(); await vm.uploadFile()
    await vm.reconcileUpload()
    expect(api.uploadEtlFile).toHaveBeenCalledTimes(1)
    expect(api.getEtlFileUpload.mock.calls.every(call => call[0] === key)).toBe(true)
  })

  it('does not POST through an authentication rejection during retry reconciliation', async () => {
    api.uploadEtlFile.mockRejectedValueOnce(new Error('lost'))
    const vm = await render()
    chooseFile(vm)
    await vm.uploadFile()
    api.getEtlFileUpload.mockRejectedValueOnce(httpFailure(403, 'denied'))
    await vm.retryUpload()
    expect(api.uploadEtlFile).toHaveBeenCalledTimes(1)
    expect(vm.pendingUpload).not.toBeNull()
    expect(vm.fileError).toBe('denied')
  })

  it('rejects empty, oversized and non-File selections before hashing or network I/O', async () => {
    const vm = await render()
    vm.changeSourceKind('FILE_SOURCE')
    const oversized = sourceFile()
    Object.defineProperty(oversized, 'size', { value: 64 * 1024 * 1024 + 1 })
    for (const file of [sourceFile(''), oversized, new Blob(['not a File'])]) {
      vm.selectFile({ target: { files: [file], value: '' } })
      expect(vm.selectedFile).toBeNull()
      expect(vm.fileError).toBe(zh.jobs.file.sizeInvalid)
      await vm.uploadFile()
    }
    expect(globalThis.crypto.subtle.digest).not.toHaveBeenCalled()
    expect(api.uploadEtlFile).not.toHaveBeenCalled()
  })

  it('accepts the inclusive 1-byte and 64-MiB selection bounds without uploading during selection', async () => {
    const vm = await render()
    vm.changeSourceKind('FILE_SOURCE')
    for (const size of [1, 64 * 1024 * 1024]) {
      const file = sourceFile('x')
      Object.defineProperty(file, 'size', { value: size })
      vm.selectFile({ target: { files: [file], value: '' } })
      expect(vm.selectedFile).toBe(file)
      expect(vm.fileError).toBe('')
    }
    expect(api.uploadEtlFile).not.toHaveBeenCalled()
    expect(globalThis.crypto.subtle.digest).not.toHaveBeenCalled()
  })

  it('does not apply late JDBC source metadata after switching to declared file fields', async () => {
    const delayed = deferred()
    api.getSourceColumns.mockImplementation(id => id === 1 ? delayed.promise : Promise.resolve(targetColumns))
    const vm = await render()
    expect(vm.metadata.source.loading).toBe(true)
    vm.changeSourceKind('FILE_SOURCE')
    vm.addFileField()
    vm.updateFileField(0, 'name', 'declared')
    delayed.resolve(columns)
    await flushPromises()
    expect(vm.metadata.source.columns).toEqual([])
    expect(vm.metadata.source.loading).toBe(false)
    expect(vm.sourceColumns.map(column => column.columnName)).toEqual(['declared'])
    const calls = api.getSourceColumns.mock.calls.length
    await vm.loadMetadata('source')
    vm.changeDataSource('source', 2)
    expect(api.getSourceColumns).toHaveBeenCalledTimes(calls)
  })

  it('reports unavailable WebCrypto without a plaintext upload or a retained new key', async () => {
    vi.stubGlobal('crypto', { getRandomValues: bytes => webcrypto.getRandomValues(bytes) })
    const vm = await render()
    chooseFile(vm)
    await vm.uploadFile()
    expect(vm.fileError).toBe(zh.jobs.file.cryptoUnavailable)
    expect(vm.fileBusy).toBe('')
    expect(vm.pendingUpload).toBeNull()
    expect(api.uploadEtlFile).not.toHaveBeenCalled()
  })

  it('ignores hashing after source A→B→A and retains the selected File without creating an upload key', async () => {
    const delayed = deferred()
    const file = sourceFile()
    file.arrayBuffer.mockReturnValueOnce(delayed.promise)
    const vm = await render()
    chooseFile(vm, file)
    const operation = vm.uploadFile()
    expect(vm.fileBusy).toBe('hashing')
    vm.changeSourceKind('JDBC_SOURCE')
    vm.changeSourceKind('FILE_SOURCE')
    delayed.resolve(new TextEncoder().encode(fileText).buffer)
    await operation
    expect(api.uploadEtlFile).not.toHaveBeenCalled()
    expect(vm.pendingUpload).toBeNull()
    expect(vm.selectedFile).toBe(file)
    expect(vm.fileBusy).toBe('')
  })

  it('aborts and ignores late upload success after source A→B→A, then retries only the preserved bytes/key', async () => {
    const delayed = deferred()
    api.uploadEtlFile.mockReturnValueOnce(delayed.promise)
    const vm = await render()
    const file = chooseFile(vm)
    const operation = vm.uploadFile()
    await flushPromises()
    const original = api.uploadEtlFile.mock.calls[0]
    vm.changeSourceKind('JDBC_SOURCE')
    expect(original[4].signal.aborted).toBe(true)
    vm.changeSourceKind('FILE_SOURCE')
    delayed.resolve(asset())
    await operation
    expect(vm.form.fileSource.assetId).toBe('')
    expect(vm.pendingUpload.file).toBe(file)
    expect(vm.pendingUpload.key).toBe(original[1])
    expect(vm.fileBusy).toBe('')
    await vm.retryUpload()
    expect(api.uploadEtlFile.mock.calls[1].slice(0, 4)).toEqual(original.slice(0, 4))
    expect(vm.form.fileSource.assetId).toBe(assetId)
  })

  it.each(['upload', 'reconcile', 'metadata'])('ignores late %s results after navigating to another flow and aborts the old request', async phase => {
    const delayed = deferred()
    if (phase === 'metadata') {
      api.getFlow.mockResolvedValueOnce(savedFileFlow()).mockResolvedValue(savedFileFlow({ id: otherId, definition: savedFileFlow().definition }))
      api.getEtlFile.mockReturnValueOnce(delayed.promise)
    } else if (phase === 'upload') api.uploadEtlFile.mockReturnValueOnce(delayed.promise)
    else { api.uploadEtlFile.mockRejectedValueOnce(new Error('lost')); api.getEtlFileUpload.mockReturnValueOnce(delayed.promise) }
    const vm = await render()
    let operation
    if (phase !== 'metadata') { chooseFile(vm); operation = vm.uploadFile(); await flushPromises() }
    const request = phase === 'metadata' ? api.getEtlFile.mock.calls[0] : phase === 'upload' ? api.uploadEtlFile.mock.calls[0] : api.getEtlFileUpload.mock.calls[0]
    const next = savedFileFlow({ id: otherId, name: 'new file route' })
    next.definition.nodes[0].config.assetId = otherAssetId
    api.getFlow.mockResolvedValue(next)
    api.route.params.id = otherId
    api.route.fullPath = `/jobs/${otherId}`
    await flushPromises()
    expect(request.at(-1).signal.aborted).toBe(true)
    delayed.resolve(asset())
    await operation
    await flushPromises()
    expect(vm.flow.id).toBe(otherId)
    expect(vm.form.fileSource.assetId).toBe(otherAssetId)
    expect(vm.fileAsset.assetId).toBe(otherAssetId)
    expect(vm.pendingUpload).toBeNull()
    expect(vm.selectedFile).toBeNull()
    expect(vm.fileBusy).toBe('')
    expect(vm.fileNotice).toBe('')
  })

  it('never paints an old upload into a new identity or invokes reconciliation after its scope expired', async () => {
    const delayed = deferred()
    api.uploadEtlFile.mockReturnValueOnce(delayed.promise)
    const vm = await render()
    chooseFile(vm)
    const operation = vm.uploadFile()
    await flushPromises()
    api.user.sessionRevision += 2
    await flushPromises()
    delayed.reject(new Error('old upload lost'))
    await operation
    expect(vm.form.sourceKind).toBe('JDBC_SOURCE')
    expect(vm.form.fileSource.assetId).toBe('')
    expect(vm.pendingUpload).toBeNull()
    expect(vm.fileError).toBe('')
    expect(api.getEtlFileUpload).not.toHaveBeenCalled()
  })

  it('VIEWER displays a file definition with disabled real controls and invokes no file or JDBC operations', async () => {
    api.getFlow.mockResolvedValue(savedFileFlow())
    const vm = await render(FlowDesigner, { viewer: true, realWidgets: true, locale: 'en-US' })
    expect(wrapper.get('#source-file').attributes('disabled')).toBeDefined()
    expect(wrapper.get('#source-file').attributes('aria-label')).toBe(en.jobs.file.select)
    expect(wrapper.get('[data-testid="file-asset-id"]').text()).toBe(assetId)
    expect(wrapper.find('[data-testid="upload-file"]').exists()).toBe(false)
    vm.selectFile({ target: { files: [sourceFile()], value: '' } })
    vm.addFileField(); vm.removeFileField(0); vm.updateFileField(0, 'name', 'forbidden')
    vm.changeSourceKind('JDBC_SOURCE')
    await vm.uploadFile(); await vm.retryUpload(); await vm.reconcileUpload(); await vm.loadFileAsset()
    await vm.loadMetadata('source'); await vm.loadMetadata('sink')
    expect(vm.form.sourceKind).toBe('FILE_SOURCE')
    expect(vm.form.fileSource.fields[0].name).toBe('record_id')
    expect(vm.selectedFile).toBeNull()
    for (const key of ['uploadEtlFile', 'getEtlFileUpload', 'getEtlFile', 'getSourceList', 'getSourceSchemas', 'getSourceTables', 'getSourceColumns']) expect(api[key]).not.toHaveBeenCalled()
  })

  it.each(['kind', 'fieldType', 'fieldProperty', 'graphProperty'])('preserves unknown file %s read-only without flattening it', async unknown => {
    const result = savedFileFlow()
    if (unknown === 'kind') result.definition.nodes[0].kind = 'FUTURE_SOURCE'
    if (unknown === 'fieldType') result.definition.nodes[0].config.fields[0].type = 'JSON'
    if (unknown === 'fieldProperty') result.definition.nodes[0].config.fields[0].futureConstraint = 1
    if (unknown === 'graphProperty') result.definition.executionHints = { future: true }
    api.getFlow.mockResolvedValue(result)
    const vm = await render()
    expect(vm.supported).toBe(false)
    expect(vm.rawDefinition).toEqual(result.definition)
    vm.changeSourceKind('FILE_SOURCE')
    await vm.saveDraft(); await vm.uploadFile()
    expect(api.saveFlowDraft).not.toHaveBeenCalled()
    expect(api.uploadEtlFile).not.toHaveBeenCalled()
    expect(api.getSourceList).not.toHaveBeenCalled()
    expect(api.getEtlFile).not.toHaveBeenCalled()
  })
})

describe('HTTP_SOURCE explicit configuration and server-owned transport', () => {
  beforeEach(() => {
    vi.stubGlobal('crypto', webcrypto)
    vi.stubGlobal('fetch', vi.fn())
    vi.stubGlobal('XMLHttpRequest', vi.fn())
  })

  async function pick(id, label) {
    await wrapper.get('[data-testid="job-tab-design"]').trigger('click')
    const stage = id.startsWith('sink-') ? 'sink' : id.startsWith('mapping-') ? 'mapping' : 'source'
    await configureStage(stage)
    expect(wrapper.get(`#${id}`).isVisible()).toBe(true)
    await wrapper.get(`#${id}`).trigger('click')
    await flushPromises()
    const list = document.getElementById(wrapper.get(`#${id}`).attributes('aria-controls'))
    expect(list).not.toBeNull()
    const option = Array.from(list.querySelectorAll('[role="option"]')).find(item => item.textContent.trim() === label)
    expect(option).toBeDefined()
    option.click()
    await flushPromises()
  }
  async function clickText(label) {
    if ([zh.jobs.addMapping, en.jobs.addMapping].includes(label)) await configureStage('mapping')
    const button = wrapper.findAll('button').find(item => item.text() === label && item.isVisible())
    expect(button).toBeDefined()
    await button.trigger('click')
    await flushPromises()
  }
  async function enterNumber(id, value) {
    await wrapper.get(`#${id}`).setValue(String(value))
    await wrapper.get(`#${id}`).trigger('change')
    await flushPromises()
  }
  function expectNoSourceTransport() {
    expect(globalThis.fetch).not.toHaveBeenCalled()
    expect(globalThis.XMLHttpRequest).not.toHaveBeenCalled()
    for (const key of ['uploadEtlFile', 'getEtlFileUpload', 'getEtlFile']) expect(api[key]).not.toHaveBeenCalled()
  }

  it.each([['zh-CN', zh], ['en-US', en]])('edits named status retry controls with the real %s widgets', async (locale, messages) => {
    api.getFlow.mockResolvedValue(savedHttpFlow())
    const vm = await render(FlowDesigner, { realWidgets: true, locale })
    const toggle = wrapper.get('#http-retry-enabled')
    expect(toggle.attributes('role')).toBe('switch')
    expect(toggle.attributes('aria-label')).toBe(messages.jobs.http.retryEnabled)
    expect(toggle.attributes('aria-checked')).toBe('false')
    expect(vm.form.httpSource).not.toHaveProperty('retry')
    expect(wrapper.find('#http-max-retries').exists()).toBe(false)
    toggle.element.focus()
    await toggle.trigger('keydown', { key: 'Enter' })
    await flushPromises()
    expect(vm.form.httpSource.retry).toEqual({ policyId: 'http-status-retry-v1', maxRetries: 1 })
    const count = wrapper.get('#http-max-retries')
    expect(count.attributes('aria-label')).toBe(messages.jobs.http.maxRetries)
    expect(count.attributes('aria-valuemin')).toBe('0')
    expect(count.attributes('aria-valuemax')).toBe('3')
    expect(count.attributes('aria-describedby')).toBe('http-retry-hint http-config-error')
    expect(wrapper.get('#http-retry-hint').text()).toBe(messages.jobs.http.retryHint)
    await enterNumber('http-max-retries', 0)
    expect(vm.form.httpSource.retry.maxRetries).toBe(0)
    await enterNumber('http-max-retries', 3)
    expect(vm.form.httpSource.retry.maxRetries).toBe(3)
    await toggle.trigger('click')
    expect(vm.form.httpSource).not.toHaveProperty('retry')
    expect(wrapper.find('#http-max-retries').exists()).toBe(false)
    expectNoSourceTransport()
  })

  it('persists explicit retry zero through save/reload and removes it when disabled', async () => {
    api.getFlow.mockResolvedValue(savedHttpFlow())
    let vm = await render()
    await vm.preflight()
    expect(vm.validation?.valid).toBe(true)
    vm.toggleHttpRetry(true)
    vm.updateHttpRetry(0)
    expect(vm.validation).toBeNull()
    expect(vm.canPublish).toBe(false)
    await vm.saveDraft()
    expect(api.saveFlowDraft.mock.calls[0][1].definition.nodes[0].config.retry).toEqual({ policyId: 'http-status-retry-v1', maxRetries: 0 })
    const saved = cloneJson(vm.flow)
    wrapper.unmount()
    api.getFlow.mockResolvedValue(saved)
    vm = await render()
    expect(vm.form.httpSource.retry).toEqual({ policyId: 'http-status-retry-v1', maxRetries: 0 })
    api.validateFlow.mockResolvedValue({ valid: true, draftRevision: 4, protocolVersion: 1, plan: {} })
    await vm.preflight()
    expect(vm.canPublish).toBe(true)
    vm.updateHttpRetry(3)
    expect(vm.validation).toBeNull()
    expect(vm.canPublish).toBe(false)
    vm.toggleHttpRetry(false)
    await vm.saveDraft()
    expect(api.saveFlowDraft.mock.calls[1][1].definition.nodes[0].config).not.toHaveProperty('retry')
    expectNoSourceTransport()
  })

  it.each(['JDBC_SINK', 'FILE_SINK'])('saves a retry-configured HTTP chain to %s with its original steps', async sinkKind => {
    const result = sinkKind === 'FILE_SINK' ? savedFileOutputFlow() : savedChainFlow()
    result.definition.nodes[0] = cloneJson(savedHttpFlow().definition.nodes[0])
    result.definition.nodes[0].config.retry = { policyId: 'http-status-retry-v1', maxRetries: 0 }
    api.getFlow.mockResolvedValue(result)
    const vm = await render()
    expect(vm.supported).toBe(true)
    expect(vm.form.httpSource.retry.maxRetries).toBe(0)
    const originalSteps = cloneJson(vm.form.chain.steps)
    vm.updateHttpRetry(3)
    await vm.saveDraft()
    const saved = api.saveFlowDraft.mock.calls[0][1].definition
    expect(saved.protocolVersion).toBe(2)
    expect(saved.nodes.find(node => node.kind === 'HTTP_SOURCE').config.retry).toEqual({ policyId: 'http-status-retry-v1', maxRetries: 3 })
    expect(saved.nodes.find(node => node.id === 'sink').kind).toBe(sinkKind)
    expect(vm.form.chain.steps).toEqual(originalSteps)
    expectNoSourceTransport()
  })

  it.each([false, true])('reloads restored HTTP retry without introducing or dropping the explicit object (enabled=%s)', async enabled => {
    const original = savedHttpFlow()
    original.definition.nodes[0].config.retry = { policyId: 'http-status-retry-v1', maxRetries: 3 }
    api.getFlow.mockResolvedValue(original)
    const vm = await render()
    const restored = savedHttpFlow({ revision: 4 })
    if (enabled) restored.definition.nodes[0].config.retry = { policyId: 'http-status-retry-v1', maxRetries: 0 }
    api.confirm.mockResolvedValue('confirm')
    api.restoreFlowVersion.mockResolvedValue(restored)
    api.getFlow.mockResolvedValue(restored)
    await vm.restoreVersion(publishedVersion())
    expect(api.restoreFlowVersion).toHaveBeenCalledWith(flowId, versionId, { expectedRevision: 3 }, expect.any(String))
    expect(vm.httpRetryEnabled).toBe(enabled)
    expect(vm.form.httpSource).toEqual(restored.definition.nodes[0].config)
    expect(vm.dirty).toBe(false)
    expect(vm.validation).toBeNull()
    expectNoSourceTransport()
  })

  it('retains HTTP retry across source switches and omits it from file/JDBC payloads', async () => {
    api.getFlow.mockResolvedValue(savedHttpFlow())
    const vm = await render()
    vm.toggleHttpRetry(true)
    vm.updateHttpRetry(0)
    for (const kind of ['FILE_SOURCE', 'JDBC_SOURCE']) {
      vm.changeSourceKind(kind)
      vm.toggleHttpRetry(false)
      vm.updateHttpRetry(3)
      expect(draftPayload(vm.form).definition.nodes[0].config).not.toHaveProperty('retry')
      expect(vm.form.httpSource.retry.maxRetries).toBe(0)
    }
    vm.changeSourceKind('HTTP_SOURCE')
    expect(vm.form.httpSource.retry.maxRetries).toBe(0)
    expectNoSourceTransport()
  })

  it('rejects invalid retry count edits and blocks malformed local retry before save/preflight/publish', async () => {
    api.getFlow.mockResolvedValue(savedHttpFlow())
    const vm = await render()
    vm.toggleHttpRetry(true)
    vm.updateHttpRetry(0)
    for (const count of [-1, 4, 0.5, '0', true, null, undefined, NaN]) {
      vm.updateHttpRetry(count)
      expect(vm.form.httpSource.retry.maxRetries).toBe(0)
      expect(vm.operationError).toBe(zh.jobs.http.retryInvalid)
    }
    vm.form.httpSource.retry.maxRetries = 4
    expect(vm.httpDraftError).toBe(zh.jobs.http.retryInvalid)
    await vm.saveDraft()
    await vm.preflight()
    await vm.publish()
    expect(vm.canPublish).toBe(false)
    for (const name of ['saveFlowDraft', 'validateFlow', 'publishFlow']) expect(api[name]).not.toHaveBeenCalled()
    expectNoSourceTransport()
  })

  it.each([
    { policyId: 'future-retry-v2', maxRetries: 1 },
    { policyId: 'http-status-retry-v1', maxRetries: 1, delayMs: 100 },
    { policyId: 'http-status-retry-v1', maxRetries: '0' },
    { policyId: 'http-status-retry-v1', maxRetries: 4 },
    null
  ])('preserves unsupported retry %j as a read-only server definition', async retry => {
    const result = savedHttpFlow()
    result.definition.nodes[0].config.retry = retry
    api.getFlow.mockResolvedValue(result)
    const vm = await render()
    expect(vm.supported).toBe(false)
    expect(vm.rawDefinition).toEqual(result.definition)
    vm.toggleHttpRetry(false)
    vm.updateHttpRetry(0)
    await vm.saveDraft()
    await vm.preflight()
    await vm.publish()
    expect(vm.rawDefinition).toEqual(result.definition)
    expect(wrapper.find('#http-retry-enabled').exists()).toBe(false)
    for (const name of ['saveFlowDraft', 'validateFlow', 'publishFlow']) expect(api[name]).not.toHaveBeenCalled()
  })

  it('uses real DOM controls to select HTTP, declare a schema/map and save the exact body with sink-only metadata', async () => {
    await render(FlowDesigner, { fresh: true, realWidgets: true })
    await wrapper.get('[data-testid="workflow-start-linear"]').trigger('click')
    await wrapper.get('#flow-name').setValue('HTTP body import')
    await pick('source-kind', zh.jobs.httpSource)
    expect(wrapper.find('#source-file').exists()).toBe(false)
    expect(wrapper.find('#source-source').exists()).toBe(false)
    expect(wrapper.find('[data-testid="upload-file"]').exists()).toBe(false)
    expect(wrapper.get('#http-url').attributes('maxlength')).toBe('4096')
    await wrapper.get('#http-url').setValue(httpUrl)
    await pick('http-format', 'NDJSON')
    await enterNumber('http-max-bytes', 4096)
    await enterNumber('http-max-pages', 3)
    await wrapper.get('[data-testid="add-http-field"]').trigger('click')
    await wrapper.get('#http-field-name-0').setValue('amount')
    await pick('http-field-type-0', 'DECIMAL')
    await pick('http-field-nullable-0', zh.jobs.file.nullableNo)
    await enterNumber('http-field-precision-0', 20)
    await enterNumber('http-field-scale-0', 4)
    await pick('sink-source', 'PG target (POSTGRESQL)')
    await pick('sink-schema', 'archive')
    await pick('sink-table', 'orders_copy')
    await clickText(zh.jobs.addMapping)
    await pick('mapping-source-0', 'amount · DECIMAL')
    await pick('mapping-target-0', `order_id · 4 · ${zh.jobs.primaryKey}`)
    await wrapper.get('[data-testid="save-flow"]').trigger('click')
    await flushPromises()
    const [body, key] = api.createFlow.mock.calls[0]
    expect(body.definition.nodes[0]).toEqual({ id: 'source', kind: 'HTTP_SOURCE', config: {
      url: httpUrl, format: 'NDJSON', maxBytes: 4096, maxPages: 3, fields: [{ name: 'amount', type: 'DECIMAL', nullable: false, precision: 20, scale: 4 }]
    } })
    expect(Object.keys(body.definition.nodes[0].config)).toEqual(['url', 'format', 'maxBytes', 'maxPages', 'fields'])
    expect(body.definition.nodes[1].config.mappings).toEqual([{ source: 'amount', target: 'order_id' }])
    expect(body.definition.nodes[2].config).toMatchObject({ dataSourceId: 3, schema: 'archive', table: 'orders_copy', writeMode: 'INSERT' })
    expect(Object.isFrozen(body.definition.nodes[0].config.fields[0])).toBe(true)
    expect(key).toMatch(/^etl-[0-9a-f]{32}$/)
    expect(api.getSourceSchemas).toHaveBeenCalled()
    expect(api.getSourceTables).toHaveBeenCalled()
    expect(api.getSourceColumns).toHaveBeenCalledWith(3, 'archive', 'orders_copy')
    for (const name of ['getSourceSchemas', 'getSourceTables', 'getSourceColumns']) expect(api[name].mock.calls.every(call => call[0] === 3)).toBe(true)
    expect(JSON.stringify(api.getSourceList.mock.calls)).not.toContain(httpUrl)
    expect(api.replace).toHaveBeenCalledWith({ name: 'FlowDesigner', params: { id: flowId } })
    expect(wrapper.text()).not.toContain(httpUrl)
    expect(wrapper.text()).not.toContain('sample-marker')
    expectNoSourceTransport()
  })

  it.each(['CSV', 'JSON_ARRAY', 'NDJSON'])('round-trips saved HTTP %s with CAS and without file assets or source JDBC metadata', async format => {
    api.getFlow.mockResolvedValue(savedHttpFlow())
    let vm = await render()
    vm.updateHttpSource('format', format)
    await vm.saveDraft()
    const [id, body] = api.saveFlowDraft.mock.calls[0]
    expect(id).toBe(flowId)
    expect(body.expectedRevision).toBe(3)
    expect(body.definition.nodes[0].config).toEqual({ ...savedHttpFlow().definition.nodes[0].config, format })
    expect(Object.keys(body.definition.nodes[0].config)).toEqual(['url', 'format', 'maxBytes', 'fields'])
    expect(vm.flow.revision).toBe(4)
    expect(vm.dirty).toBe(false)
    const saved = cloneJson(vm.flow)
    wrapper.unmount()
    api.getFlow.mockResolvedValue(saved)
    vm = await render()
    expect(draftPayload(vm.form)).toEqual({ name: body.name, description: body.description, definition: body.definition })
    expect(vm.sourceColumns.map(column => column.columnName)).toEqual(['record_id', 'label'])
    expect(vm.metadata.source.columns).toEqual([])
    await vm.loadMetadata('source')
    vm.changeDataSource('source', 2); vm.changeSchema('source', 'ghost'); vm.changeTable('source', 'ghost')
    expect(vm.form.source).toEqual(emptyDraft().source)
    for (const name of ['getSourceSchemas', 'getSourceTables', 'getSourceColumns']) expect(api[name].mock.calls.every(call => call[0] === 3)).toBe(true)
    expectNoSourceTransport()
  })

  it('edits all nine HTTP logical types through real controls and persists only each type’s explicit constraints', async () => {
    await render(FlowDesigner, { fresh: true, realWidgets: true, locale: 'en-US' })
    await wrapper.get('[data-testid="workflow-start-linear"]').trigger('click')
    await wrapper.get('#flow-name').setValue('Nine explicit types')
    await pick('source-kind', en.jobs.httpSource)
    await wrapper.get('#http-url').setValue(httpUrl)
    const declarations = [
      { name: 'enabled', type: 'BOOLEAN', nullable: false }, { name: 'id', type: 'INT64', nullable: false },
      { name: 'amount', type: 'DECIMAL', nullable: false, precision: 20, scale: 4 },
      { name: 'title', type: 'STRING', nullable: false, maxLength: 256 }, { name: 'bytes', type: 'BINARY', nullable: false, maxLength: 4096 },
      { name: 'day', type: 'DATE', nullable: false }, { name: 'time', type: 'TIME', nullable: false, fractionalSecondPrecision: 3 },
      { name: 'local', type: 'LOCAL_DATETIME', nullable: false, fractionalSecondPrecision: 6 }, { name: 'instant', type: 'INSTANT', nullable: false, fractionalSecondPrecision: 9 }
    ]
    for (const [index, field] of declarations.entries()) {
      await wrapper.get('[data-testid="add-http-field"]').trigger('click')
      await wrapper.get(`#http-field-name-${index}`).setValue(field.name)
      await pick(`http-field-type-${index}`, field.type)
      await pick(`http-field-nullable-${index}`, en.jobs.file.nullableNo)
      for (const constraint of ['precision', 'scale', 'maxLength', 'fractionalSecondPrecision']) {
        expect(wrapper.find(`#http-field-${constraint}-${index}`).exists()).toBe(constraint in field)
        if (constraint in field) await enterNumber(`http-field-${constraint}-${index}`, field[constraint])
      }
    }
    await wrapper.get('[data-testid="save-flow"]').trigger('click')
    await flushPromises()
    expect(api.createFlow.mock.calls[0][0].definition.nodes[0].config.fields).toEqual(declarations)
    expectNoSourceTransport()
  }, 15000)

  it('saves incomplete HTTP fields from real DOM but refuses duplicate names on preflight and publication', async () => {
    api.getFlow.mockResolvedValue(savedHttpFlow())
    await render(FlowDesigner, { realWidgets: true })
    await configureStage('source')
    await wrapper.get('#http-url').setValue('')
    await wrapper.get('#http-field-name-1').setValue('record_id')
    await closeNodeDialog()
    await wrapper.get('[data-testid="save-flow"]').trigger('click')
    await flushPromises()
    const config = api.saveFlowDraft.mock.calls[0][1].definition.nodes[0].config
    expect(config.url).toBe('')
    expect(config.fields.map(field => field.name)).toEqual(['record_id', 'record_id'])
    await wrapper.get('[data-testid="validate-flow"]').trigger('click')
    await flushPromises()
    expect(wrapper.text()).toContain(zh.jobs.http.urlRequired)
    expect(api.validateFlow).not.toHaveBeenCalled()
    expect(wrapper.get('.linear-issue').text()).toContain(zh.jobs.http.urlRequired)
    await wrapper.get('[data-testid="linear-fix-issue"]').trigger('click')
    expect(wrapper.get('#http-url').isVisible()).toBe(true)
    await wrapper.get('#http-url').setValue(httpUrl)
    await closeNodeDialog()
    await wrapper.get('[data-testid="save-flow"]').trigger('click')
    await flushPromises()
    await wrapper.get('[data-testid="validate-flow"]').trigger('click')
    await flushPromises()
    expect(wrapper.text()).toContain(zh.jobs.http.fieldNamesInvalid)
    expect(wrapper.get('[data-testid="publish-flow"]').attributes('disabled')).toBeDefined()
    expect(api.publishFlow).not.toHaveBeenCalled()
    expect(api.validateFlow).not.toHaveBeenCalled()
  })

  it.each([
    ['empty schema', [], 'fieldsRequired'],
    ['empty field', [{}], 'fieldNamesInvalid'],
    ['missing type', [{ name: 'id', nullable: false }], 'fieldConstraintsInvalid'],
    ['missing nullability', [{ name: 'id', type: 'INT64' }], 'fieldConstraintsInvalid'],
    ['duplicate names', [{ name: 'id', type: 'INT64', nullable: false }, { name: 'id', type: 'INT64', nullable: true }], 'fieldNamesInvalid'],
    ['zero precision', [{ name: 'id', type: 'DECIMAL', nullable: false, precision: 0, scale: 0 }], 'fieldConstraintsInvalid'],
    ['oversized precision', [{ name: 'id', type: 'DECIMAL', nullable: false, precision: 1001, scale: 0 }], 'fieldConstraintsInvalid'],
    ['scale above precision', [{ name: 'id', type: 'DECIMAL', nullable: false, precision: 2, scale: 3 }], 'fieldConstraintsInvalid'],
    ['zero length', [{ name: 'id', type: 'STRING', nullable: false, maxLength: 0 }], 'fieldConstraintsInvalid'],
    ['oversized length', [{ name: 'id', type: 'BINARY', nullable: false, maxLength: 1048577 }], 'fieldConstraintsInvalid'],
    ['negative fractional seconds', [{ name: 'id', type: 'TIME', nullable: false, fractionalSecondPrecision: -1 }], 'fieldConstraintsInvalid'],
    ['oversized fractional seconds', [{ name: 'id', type: 'INSTANT', nullable: false, fractionalSecondPrecision: 10 }], 'fieldConstraintsInvalid']
  ])('preserves a %s draft while clearly rejecting it for preflight/publish', async (_label, fields, message) => {
    const result = savedHttpFlow()
    result.definition.nodes[0].config.fields = fields
    api.getFlow.mockResolvedValue(result)
    const vm = await render()
    expect(vm.supported).toBe(true)
    await vm.saveDraft()
    expect(api.saveFlowDraft.mock.calls[0][1].definition.nodes[0].config.fields).toEqual(fields)
    await vm.preflight(); await vm.publish()
    expect(vm.operationError).toBe(zh.jobs.http[message] || zh.jobs.file[message])
    expect(vm.canPublish).toBe(false)
    expect(api.validateFlow).not.toHaveBeenCalled()
    expect(api.publishFlow).not.toHaveBeenCalled()
  })

  it('round-trips explicitly configured HTTP maxPages through draft save and reload', async () => {
    const result = savedHttpFlow()
    result.definition.nodes[0].config.maxPages = 4
    api.getFlow.mockResolvedValue(result)
    let vm = await render()
    expect(vm.form.httpSource.maxPages).toBe(4)
    await vm.saveDraft()
    const [id, body] = api.saveFlowDraft.mock.calls[0]
    expect(id).toBe(flowId)
    expect(body.definition.nodes[0].config).toEqual({ ...result.definition.nodes[0].config, maxPages: 4 })
    expect(Object.keys(body.definition.nodes[0].config)).toEqual(['url', 'format', 'maxBytes', 'maxPages', 'fields'])
    const saved = cloneJson(vm.flow)
    wrapper.unmount()
    api.getFlow.mockResolvedValue(saved)
    vm = await render()
    expect(vm.form.httpSource.maxPages).toBe(4)
    expect(draftPayload(vm.form).definition.nodes[0].config.maxPages).toBe(4)
    expectNoSourceTransport()
  })

  it.each([0, -1, 101, Number.MAX_SAFE_INTEGER])('rejects the invalid HTTP maxPages=%s before save/preflight/publish', async maxPages => {
    const result = savedHttpFlow()
    result.definition.nodes[0].config.maxPages = maxPages
    api.getFlow.mockResolvedValue(result)
    const vm = await render()
    expect(vm.supported).toBe(true)
    expect(vm.httpDraftError).toBe(zh.jobs.http.maxPagesInvalid)
    await vm.saveDraft(); await vm.preflight(); await vm.publish()
    expect(vm.operationError).toBe(zh.jobs.http.maxPagesInvalid)
    for (const name of ['saveFlowDraft', 'validateFlow', 'publishFlow']) expect(api[name]).not.toHaveBeenCalled()
  })

  it.each([0, -1, 67108865, Number.MAX_SAFE_INTEGER])('rejects the invalid HTTP maxBytes=%s before save/preflight/publish', async maxBytes => {
    const result = savedHttpFlow()
    result.definition.nodes[0].config.maxBytes = maxBytes
    api.getFlow.mockResolvedValue(result)
    const vm = await render()
    expect(vm.supported).toBe(true)
    expect(vm.httpDraftError).toBe(zh.jobs.http.maxBytesInvalid)
    await vm.saveDraft(); await vm.preflight(); await vm.publish()
    expect(vm.operationError).toBe(zh.jobs.http.maxBytesInvalid)
    for (const name of ['saveFlowDraft', 'validateFlow', 'publishFlow']) expect(api[name]).not.toHaveBeenCalled()
  })

  it('rejects malformed numeric/format edits without coercion and accepts inclusive HTTP byte limits', async () => {
    api.getFlow.mockResolvedValue(savedHttpFlow())
    const vm = await render()
    vm.updateHttpSource('maxPages', 5)
    for (const value of [0, -1, 101, 1.5, '7', null, undefined, true, NaN, Infinity, Number.MAX_SAFE_INTEGER + 1]) {
      vm.updateHttpSource('maxPages', value)
      expect(vm.form.httpSource.maxPages).toBe(5)
      expect(vm.operationError).toBe(zh.jobs.http.maxPagesInvalid)
    }
    for (const value of [1, 100]) {
      vm.updateHttpSource('maxPages', value)
      expect(vm.form.httpSource.maxPages).toBe(value)
    }
    for (const value of [0, -1, 67108865, 1.5, '1024', null, undefined, true, NaN, Infinity, Number.MAX_SAFE_INTEGER + 1]) {
      vm.updateHttpSource('maxBytes', value)
      expect(vm.form.httpSource.maxBytes).toBe(67108864)
      expect(vm.operationError).toBe(zh.jobs.http.maxBytesInvalid)
    }
    vm.updateHttpSource('format', 'XML')
    vm.updateHttpSource('url', 'x'.repeat(4097))
    expect(vm.form.httpSource.format).toBe('JSON_ARRAY')
    expect(vm.form.httpSource.url).toBe(httpUrl)
    expect(vm.operationError).toBe(zh.jobs.http.urlInvalid)
    for (const value of [1, 67108864]) {
      vm.updateHttpSource('maxBytes', value)
      expect(vm.form.httpSource.maxBytes).toBe(value)
    }
    expectNoSourceTransport()
  })

  it.each(['headers', 'auth', 'assetId', 'dataSourceId', 'password', 'policyId', 'policyHash', 'allowedOrigins', 'futureOption', 'fieldType', 'fieldProperty', 'graphProperty'])('preserves HTTP %s read-only instead of flattening unknown content', async unknown => {
    const result = savedHttpFlow()
    const config = result.definition.nodes[0].config
    if (unknown === 'fieldType') config.fields[0].type = 'UUID'
    else if (unknown === 'fieldProperty') config.fields[0].futureConstraint = 1
    else if (unknown === 'graphProperty') result.definition.executionHints = { future: true }
    else config[unknown] = 'unknown-content'
    api.getFlow.mockResolvedValue(result)
    const vm = await render()
    expect(vm.supported).toBe(false)
    expect(vm.rawDefinition).toEqual(result.definition)
    vm.updateHttpSource('url', 'must not replace the raw graph')
    vm.changeSourceKind('JDBC_SOURCE')
    await vm.saveDraft(); await vm.preflight(); await vm.publish()
    expect(vm.rawDefinition).toEqual(result.definition)
    for (const name of ['saveFlowDraft', 'validateFlow', 'publishFlow', 'getSourceList', 'getSourceSchemas', 'getSourceColumns']) expect(api[name]).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="save-flow"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain(httpUrl)
    expectNoSourceTransport()
  })

  it('clears source metadata/mappings on JDBC→HTTP→FILE→HTTP and ignores a late JDBC response', async () => {
    const delayed = deferred()
    api.getSourceColumns.mockImplementation(id => id === 1 ? delayed.promise : Promise.resolve(targetColumns))
    const vm = await render()
    vm.changeSourceKind('HTTP_SOURCE')
    vm.updateHttpSource('url', httpUrl)
    vm.addFileField(); vm.updateFileField(0, 'name', 'declared')
    delayed.resolve(columns)
    await flushPromises()
    expect(vm.metadata.source).toEqual({ schemas: [], tables: [], columns: [], loading: false, error: '' })
    expect(vm.sourceColumns.map(column => column.columnName)).toEqual(['declared'])
    expect(vm.form.mappings).toEqual([])
    vm.addMapping(); vm.updateMapping(0, 'source', 'id')
    expect(vm.form.mappings[0].source).toBe('')
    vm.updateMapping(0, 'source', 'declared'); vm.updateMapping(0, 'target', 'order_id')
    const metadataCalls = api.getSourceColumns.mock.calls.length
    vm.changeSourceKind('FILE_SOURCE')
    expect(vm.form.mappings).toEqual([])
    expect(vm.form.fileSource).toEqual(emptyDraft().fileSource)
    expect(vm.sourceColumns).toEqual([])
    vm.changeSourceKind('HTTP_SOURCE')
    expect(vm.form.httpSource.url).toBe(httpUrl)
    expect(vm.form.httpSource.fields[0].name).toBe('declared')
    expect(vm.form.mappings).toEqual([])
    expect(vm.metadata.sink.columns).toEqual(targetColumns)
    await vm.loadMetadata('source')
    expect(api.getSourceColumns).toHaveBeenCalledTimes(metadataCalls)
    expectNoSourceTransport()
  })

  it('keeps an unknown file upload blocked after switching to HTTP until the original key is reconciled', async () => {
    api.uploadEtlFile.mockRejectedValueOnce(httpFailure(503, 'lost upload response'))
    const vm = await render()
    const file = chooseFile(vm)
    await vm.uploadFile()
    const pending = vm.pendingUpload
    expect(pending.file).toBe(file)
    vm.changeSourceKind('HTTP_SOURCE')
    await nextTick()
    expect(vm.pendingUpload).toBe(pending)
    expect(vm.fileDraftBlocked).toBe(true)
    expect(wrapper.text()).toContain(zh.jobs.http.uploadUnresolved)
    expect(wrapper.find('#source-file').exists()).toBe(false)
    expect(wrapper.find('[data-testid="upload-file"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="reconcile-upload"]').exists()).toBe(false)
    await vm.saveDraft(); await vm.preflight(); await vm.publish(); await vm.retryUpload()
    expect(api.saveFlowDraft).not.toHaveBeenCalled()
    expect(api.validateFlow).not.toHaveBeenCalled()
    expect(api.publishFlow).not.toHaveBeenCalled()
    expect(api.uploadEtlFile).toHaveBeenCalledTimes(1)
    vm.changeSourceKind('FILE_SOURCE')
    api.getEtlFileUpload.mockResolvedValueOnce(asset())
    await vm.reconcileUpload()
    expect(api.getEtlFileUpload).toHaveBeenLastCalledWith(pending.key, expect.objectContaining({ signal: expect.any(AbortSignal) }))
    expect(vm.pendingUpload).toBeNull()
    vm.changeSourceKind('HTTP_SOURCE')
    await vm.saveDraft()
    expect(api.saveFlowDraft.mock.calls[0][1].definition.nodes[0].config).toEqual(emptyDraft().httpSource)
    expect(api.uploadEtlFile).toHaveBeenCalledTimes(1)
    expect(globalThis.fetch).not.toHaveBeenCalled()
  })

  it('aborts a file upload on FILE→HTTP→FILE without accepting late success or discarding its frozen bytes/key', async () => {
    const delayed = deferred()
    api.uploadEtlFile.mockReturnValueOnce(delayed.promise)
    const vm = await render()
    const file = chooseFile(vm)
    const operation = vm.uploadFile()
    await vi.waitFor(() => expect(api.uploadEtlFile).toHaveBeenCalledTimes(1))
    const original = api.uploadEtlFile.mock.calls[0]
    vm.changeSourceKind('HTTP_SOURCE')
    expect(original[4].signal.aborted).toBe(true)
    expect(vm.fileDraftBlocked).toBe(true)
    vm.changeSourceKind('FILE_SOURCE')
    delayed.resolve(asset())
    await operation
    expect(vm.form.fileSource.assetId).toBe('')
    expect(vm.pendingUpload).toMatchObject({ file, key: original[1], sha256: original[3] })
    await vm.retryUpload()
    expect(api.uploadEtlFile.mock.calls[1].slice(0, 4)).toEqual(original.slice(0, 4))
    expect(vm.form.fileSource.assetId).toBe(assetId)
    expect(globalThis.fetch).not.toHaveBeenCalled()
  })

  it('retains the HTTP create body/key after an unknown result and refuses edits before same-operation reconciliation', async () => {
    api.createFlow.mockRejectedValueOnce(httpFailure(503, 'response lost'))
    const vm = await render(FlowDesigner, { fresh: true })
    await wrapper.get('[data-testid="workflow-start-linear"]').trigger('click')
    vm.setField('name', 'HTTP draft')
    vm.changeSourceKind('HTTP_SOURCE')
    vm.updateHttpSource('url', httpUrl)
    vm.toggleHttpRetry(true)
    vm.updateHttpRetry(0)
    await vm.saveDraft()
    const original = api.createFlow.mock.calls[0]
    expect(Object.isFrozen(original[0].definition.nodes[0].config)).toBe(true)
    expect(Object.isFrozen(original[0].definition.nodes[0].config.retry)).toBe(true)
    vm.updateHttpSource('url', 'https://example.invalid/changed')
    vm.updateHttpRetry(3)
    vm.toggleHttpRetry(false)
    vm.changeSourceKind('JDBC_SOURCE')
    expect(vm.form.httpSource.url).toBe(httpUrl)
    expect(vm.form.httpSource.retry.maxRetries).toBe(0)
    expect(vm.form.sourceKind).toBe('HTTP_SOURCE')
    await vm.retryPending()
    expect(api.createFlow.mock.calls[1][0]).toBe(original[0])
    expect(api.createFlow.mock.calls[1][1]).toBe(original[1])
    expect(vm.pendingOperation).toBeNull()
    expectNoSourceTransport()
  })

  it('keeps HTTP save→preflight→publish→explicit-version run→cancel on the existing APIs', async () => {
    api.getFlow.mockResolvedValue(savedHttpFlow())
    api.validateFlow.mockResolvedValue({ valid: true, draftRevision: 4, protocolVersion: 1, plan: {} })
    api.publishFlow.mockResolvedValue(publishedVersion({ draftRevision: 4 }))
    api.getFlowVersions.mockResolvedValue(page([publishedVersion({ draftRevision: 4 })]))
    api.getEtlRun.mockResolvedValueOnce(serverRun('RUNNING')).mockResolvedValueOnce(serverRun('CANCEL_REQUESTED'))
    const vm = await render()
    await vm.saveDraft(); await vm.preflight(); await vm.publish()
    expect(api.saveFlowDraft).toHaveBeenCalledWith(flowId, expect.objectContaining({ expectedRevision: 3 }))
    expect(api.validateFlow).toHaveBeenCalledWith(flowId, 4, 'dev')
    expect(api.publishFlow).toHaveBeenCalledWith(flowId, { expectedRevision: 4, environmentCode: 'dev' }, expect.any(String))
    await vm.runVersion(publishedVersion({ draftRevision: 4 }))
    expect(api.startFlowRun).toHaveBeenCalledWith(flowId, { versionId }, expect.any(String))
    expect(vm.runtimeRun.status).toBe('RUNNING')
    await vm.cancelRun(vm.runtimeRun)
    expect(api.cancelEtlRun).toHaveBeenCalledWith(runId)
    expect(vm.runtimeRun.status).toBe('CANCEL_REQUESTED')
    expect(api.saveFlowDraft).toHaveBeenCalledTimes(1)
    expect(api.publishFlow).toHaveBeenCalledTimes(1)
    expectNoSourceTransport()
  })

  it('leaves URL authority to server preflight, redacts diagnostics/snapshots and never fetches or puts the URL in queries', async () => {
    const result = savedHttpFlow()
    result.definition.nodes[0].config.url = 'http://127.0.0.1/rows?token=private-marker'
    api.getFlow.mockResolvedValue(result)
    api.validateFlow.mockRejectedValue(httpFailure(422, `ETL_HTTP_URL_REJECTED ${result.definition.nodes[0].config.url} ${encodeURIComponent(httpUrl)}`))
    api.getFlowVersion.mockResolvedValue({ ...publishedVersion(), snapshot: { definition: savedHttpFlow().definition } })
    const vm = await render()
    await vm.preflight()
    expect(api.validateFlow).toHaveBeenCalledWith(flowId, 3, 'dev')
    expect(vm.operationError).toContain('ETL_HTTP_URL_REJECTED')
    expect(vm.operationError).not.toContain('private-marker')
    expect(vm.operationError).not.toContain('sample-marker')
    await vm.loadDetail('versions', versionId)
    expect(wrapper.text()).toContain(zh.jobs.http.urlRedacted)
    expect(wrapper.text()).not.toMatch(/127\.0\.0\.1|private-marker|example\.invalid|sample-marker/)
    for (const name of ['getSourceList', 'getSourceSchemas', 'getSourceTables', 'getSourceColumns', 'getFlowVersions', 'getFlowRuns']) expect(JSON.stringify(api[name].mock.calls)).not.toContain(result.definition.nodes[0].config.url)
    expectNoSourceTransport()
  })

  it('ignores a late HTTP preflight after an A→B→A identity revision and keeps the new draft untouched', async () => {
    const delayed = deferred()
    api.getFlow.mockResolvedValue(savedHttpFlow())
    api.validateFlow.mockReturnValueOnce(delayed.promise)
    const vm = await render()
    const operation = vm.preflight()
    vm.updateHttpSource('url', 'https://example.invalid/blocked')
    expect(vm.form.httpSource.url).toBe(httpUrl)
    api.user.sessionRevision += 2
    await flushPromises()
    delayed.resolve({ valid: true, draftRevision: 3, plan: {} })
    await operation
    expect(vm.validation).toBeNull()
    expect(vm.form.httpSource.url).toBe(httpUrl)
    expect(vm.canPublish).toBe(false)
    expectNoSourceTransport()
  })

  it('VIEWER sees disabled HTTP fields but no mutators, uploads, run/save actions or source network access', async () => {
    const result = savedHttpFlow()
    result.definition.nodes[0].config.retry = { policyId: 'http-status-retry-v1', maxRetries: 0 }
    api.getFlow.mockResolvedValue(result)
    api.getFlowVersions.mockResolvedValue(page([publishedVersion()]))
    const vm = await render(FlowDesigner, { viewer: true, realWidgets: true, locale: 'en-US' })
    expect(wrapper.get('#http-retry-enabled').attributes('disabled')).toBeDefined()
    expect(wrapper.get('#http-max-retries').attributes('disabled')).toBeDefined()
    vm.toggleHttpRetry(false)
    vm.updateHttpRetry(3)
    expect(vm.form.httpSource.retry.maxRetries).toBe(0)
    const original = cloneJson(vm.form)
    for (const id of ['http-url', 'http-max-bytes', 'http-field-name-0', 'http-field-maxLength-1']) expect(wrapper.get(`#${id}`).attributes('disabled')).toBeDefined()
    for (const id of ['source-kind', 'http-format', 'http-field-type-0', 'http-field-nullable-0']) expect(wrapper.get(`#${id}`).attributes('disabled')).toBeDefined()
    for (const testId of ['save-flow', 'validate-flow', 'publish-flow', 'upload-file', 'add-http-field', 'remove-http-field', 'run-version', 'cancel-run']) expect(wrapper.find(`[data-testid="${testId}"]`).exists()).toBe(false)
    expect(wrapper.find('#source-file').exists()).toBe(false)
    expect(wrapper.findAll('button').some(button => [en.common.delete, en.jobs.addMapping].includes(button.text()))).toBe(false)
    vm.updateHttpSource('url', 'https://example.invalid/forbidden')
    vm.updateHttpSource('maxBytes', 1)
    vm.changeSourceKind('FILE_SOURCE')
    vm.addFileField(); vm.removeFileField(0); vm.updateFileField(0, 'name', 'forbidden')
    vm.addMapping(); vm.removeMapping(0)
    await vm.saveDraft(); await vm.preflight(); await vm.publish(); await vm.runVersion(publishedVersion())
    await vm.uploadFile(); await vm.loadMetadata('source'); await vm.loadMetadata('sink')
    expect(vm.form).toEqual(original)
    for (const name of ['createFlow', 'saveFlowDraft', 'validateFlow', 'publishFlow', 'startFlowRun', 'getSourceList', 'getSourceSchemas', 'getSourceTables', 'getSourceColumns']) expect(api[name]).not.toHaveBeenCalled()
    expectNoSourceTransport()
  })
})

describe('protocol-2 source designer', () => {
  it.each(['JDBC_SOURCE', 'HTTP_SOURCE'])('loads and saves a %s chain with its original steps', async sourceKind => {
    const flow = savedChainFlow()
    flow.definition.nodes[0] = sourceKind === 'JDBC_SOURCE'
      ? { id: 'source', kind: sourceKind, config: { dataSourceId: 1, schema: 'app', table: 'orders', whereCondition: 'id >= 2' } }
      : { id: 'source', kind: sourceKind, config: { url: 'https://export.example/orders', format: 'NDJSON', maxBytes: 4096, fields: [
        { name: 'id', type: 'INT64', nullable: false }
      ] } }
    flow.definition.nodes[1].config.mappings[0].source = 'id'
    api.getFlow.mockResolvedValue(flow)
    const vm = await render()
    expect(vm.chainEnabled).toBe(true)
    expect(vm.form.sourceKind).toBe(sourceKind)
    expect(vm.chainInputFields(0)[0]).toEqual({ name: 'id', type: 'INT64', nullable: false })
    expect(vm.chainOutputFields.map(field => field.name)).toEqual(['order_id'])
    vm.setField('name', 'Edited source chain')
    await vm.saveDraft()
    const body = api.saveFlowDraft.mock.calls[0][1]
    expect(body.definition.nodes).toEqual(flow.definition.nodes)
    expect(body.definition.protocolVersion).toBe(2)
    expect(Object.isFrozen(body.definition.nodes[1].config.mappings)).toBe(true)
  })

  it('keeps chain steps enabled when switching among all three source kinds', async () => {
    api.getFlow.mockResolvedValue(savedChainFlow())
    const vm = await render()
    const steps = cloneJson(vm.form.chain.steps)
    for (const kind of ['JDBC_SOURCE', 'HTTP_SOURCE', 'FILE_SOURCE']) {
      vm.changeSourceKind(kind)
      await flushPromises()
      expect(vm.chainEnabled).toBe(true)
      expect(vm.form.chain.steps).toEqual(steps)
    }
    vm.changeSourceKind('JDBC_SOURCE')
    vm.toggleChain(false)
    expect(vm.chainEnabled).toBe(false)
    vm.toggleChain(true)
    expect(vm.chainEnabled).toBe(true)
    expect(vm.form.chain.steps).toEqual(steps)
  })
})

describe('HTTP file output chain designer', () => {
  function httpOutputFlow(format = 'CSV') {
    const flow = savedFileOutputFlow()
    flow.definition.nodes[0] = cloneJson(savedHttpFlow().definition.nodes[0])
    flow.definition.nodes[0].config.fields = [{ name: 'record_id', type: 'INT64', nullable: false }]
    flow.definition.nodes.at(-1).config.format = format
    return flow
  }

  function jdbcOutputFlow(format = 'CSV') {
    const flow = savedFileOutputFlow()
    flow.definition.nodes[0] = {
      id: 'source',
      kind: 'JDBC_SOURCE',
      config: { dataSourceId: 1, schema: 'mysql_catalog', table: 'orders', whereCondition: 'id > 10' }
    }
    flow.definition.nodes[1].config.mappings = [{ source: 'id', target: 'order_id' }]
    flow.definition.nodes.at(-1).config.format = format
    return flow
  }

  it.each(['CSV', 'JSON_ARRAY', 'NDJSON'])('loads and saves HTTP to %s without file or JDBC metadata requests', async format => {
    const flow = httpOutputFlow(format)
    api.getFlow.mockResolvedValue(flow)
    const vm = await render()
    expect(vm.supported).toBe(true)
    expect(vm.form.sourceKind).toBe('HTTP_SOURCE')
    expect(vm.form.sinkKind).toBe('FILE_SINK')
    expect(vm.fileSinkError).toBe('')
    vm.setField('description', 'HTTP output chain')
    await vm.saveDraft()
    expect(api.saveFlowDraft).toHaveBeenCalledTimes(1)
    const body = api.saveFlowDraft.mock.calls[0][1]
    expect(body.definition).toEqual(flow.definition)
    expect(JSON.stringify(body)).not.toMatch(/filename|contentType|outputDirectory|localPath|assetId/i)
    for (const name of ['getSourceList', 'getSourceSchemas', 'getSourceTables', 'getSourceColumns', 'getEtlFile']) {
      expect(api[name]).not.toHaveBeenCalled()
    }
  })

  it.each(['CSV', 'JSON_ARRAY', 'NDJSON'])('loads and saves JDBC to %s with source metadata only', async format => {
    const flow = jdbcOutputFlow(format)
    api.getFlow.mockResolvedValue(flow)
    const vm = await render()

    expect(vm.supported).toBe(true)
    expect(vm.form.sourceKind).toBe('JDBC_SOURCE')
    expect(vm.form.sinkKind).toBe('FILE_SINK')
    expect(vm.chainInputFields(0).map(field => field.name)).toEqual(['id', 'name'])
    expect(api.getSourceList).toHaveBeenCalledWith({ page: 1, size: 100 }, { silent: true })
    expect(api.getSourceSchemas).toHaveBeenCalledWith(1)
    expect(api.getSourceTables).toHaveBeenCalledWith(1, 'mysql_catalog')
    expect(api.getSourceColumns).toHaveBeenCalledWith(1, 'mysql_catalog', 'orders')
    expect(api.getSourceColumns).not.toHaveBeenCalledWith(3, 'archive', 'orders_copy')
    expect(api.getEtlFile).not.toHaveBeenCalled()

    vm.setField('description', 'JDBC file output chain')
    await vm.saveDraft()
    expect(api.saveFlowDraft).toHaveBeenCalledTimes(1)
    const body = api.saveFlowDraft.mock.calls[0][1]
    expect(body.definition).toEqual(flow.definition)
    expect(body.definition.nodes.at(-1).config.format).toBe(format)
    expect(JSON.stringify(body)).not.toMatch(/filename|contentType|outputDirectory|localPath/i)
  })

  it('lets the current sink selector choose a file output for a JDBC chain', async () => {
    const flow = savedChainFlow()
    flow.definition.nodes[0] = {
      id: 'source',
      kind: 'JDBC_SOURCE',
      config: { dataSourceId: 1, schema: 'mysql_catalog', table: 'orders', whereCondition: '' }
    }
    flow.definition.nodes[1].config.mappings = [{ source: 'id', target: 'order_id' }]
    api.getFlow.mockResolvedValue(flow)
    const vm = await render(FlowDesigner, { realWidgets: true })
    await configureStage('sink')
    const sinkHeading = () => wrapper.getComponent({ name: 'FlowNodeDialog' }).props('title')
    expect(sinkHeading()).toContain(zh.jobs.stage.sink)
    expect(wrapper.get('#sink-kind').isVisible()).toBe(true)
    await wrapper.get('#sink-kind').trigger('click')
    await flushPromises()
    const controlsId = wrapper.get('#sink-kind').attributes('aria-controls')
    const dropdown = document.getElementById(controlsId)
    expect(dropdown).not.toBeNull()
    const option = Array.from(dropdown.querySelectorAll('[role="option"]'))
      .find(item => item.textContent.trim() === zh.jobs.fileSink)
    expect(option).toBeDefined()
    option.click()
    await flushPromises()

    expect(vm.form.sourceKind).toBe('JDBC_SOURCE')
    expect(vm.form.sinkKind).toBe('FILE_SINK')
    expect(vm.draftBody.definition.nodes.at(-1).kind).toBe('FILE_SINK')
    expect(sinkHeading()).toContain(zh.jobs.stage.fileSink)

    vm.changeSinkKind('JDBC_SINK')
    await flushPromises()
    expect(sinkHeading()).toContain(zh.jobs.stage.sink)
  })

  it('retains the file sink and steps when switching between JDBC, FILE and HTTP sources', async () => {
    api.getFlow.mockResolvedValue(savedFileOutputFlow())
    const vm = await render()
    const steps = cloneJson(vm.form.chain.steps)
    const sink = cloneJson(vm.form.fileSink)
    for (const kind of ['HTTP_SOURCE', 'FILE_SOURCE', 'HTTP_SOURCE', 'JDBC_SOURCE']) {
      vm.changeSourceKind(kind)
      await flushPromises()
      expect(vm.form.sinkKind).toBe('FILE_SINK')
      expect(vm.form.fileSink).toEqual(sink)
      expect(vm.form.chain.steps).toEqual(steps)
    }
    expect(api.getSourceList).toHaveBeenCalled()
    expect(vm.metadata.sink).toEqual({ schemas: [], tables: [], columns: [], loading: false, error: '' })
    vm.changeSinkKind('JDBC_SINK')
    expect(vm.form.sinkKind).toBe('JDBC_SINK')
    vm.changeSinkKind('FILE_SINK')
    expect(vm.form.sinkKind).toBe('FILE_SINK')
    expect(vm.form.chain.steps).toEqual(steps)
  })

  it('does not bypass an uncertain upload by switching a file-output chain to HTTP', async () => {
    api.getFlow.mockResolvedValue(savedFileOutputFlow())
    api.uploadEtlFile.mockRejectedValueOnce(httpFailure(503, 'lost upload response'))
    const vm = await render()
    const file = chooseFile(vm)
    await vm.uploadFile()
    const pending = vm.pendingUpload
    expect(pending.file).toBe(file)
    vm.changeSourceKind('HTTP_SOURCE')
    await nextTick()
    expect(vm.form.sinkKind).toBe('FILE_SINK')
    expect(vm.pendingUpload).toBe(pending)
    expect(vm.fileDraftBlocked).toBe(true)
    expect(wrapper.text()).toContain(zh.jobs.http.uploadUnresolved)
    await vm.saveDraft(); await vm.preflight(); await vm.publish(); await vm.retryUpload()
    expect(api.saveFlowDraft).not.toHaveBeenCalled()
    expect(api.validateFlow).not.toHaveBeenCalled()
    expect(api.publishFlow).not.toHaveBeenCalled()
    expect(api.uploadEtlFile).toHaveBeenCalledTimes(1)
  })
})

describe('file-chain-v1 designer', () => {
  it.each(['source', 'sink'])('saves an imported transform named %s without losing its identity', async id => {
    const flow = savedChainFlow()
    const renamed = new Map([['source', 'file_input'], ['sink', 'jdbc_output'], ['map_first', id]])
    for (const node of flow.definition.nodes) node.id = renamed.get(node.id) || node.id
    for (const edge of flow.definition.edges) {
      edge.source = renamed.get(edge.source) || edge.source
      edge.target = renamed.get(edge.target) || edge.target
    }
    api.getFlow.mockResolvedValue(flow)
    const vm = await render()
    expect(vm.supported).toBe(true)
    vm.setField('name', 'Renamed chain')
    await vm.saveDraft()
    expect(api.saveFlowDraft).toHaveBeenCalledTimes(1)
    const body = api.saveFlowDraft.mock.calls[0][1]
    expect(body.definition.nodes[1]).toEqual(flow.definition.nodes[1])
    expect(new Set(body.definition.nodes.map(node => node.id)).size).toBe(body.definition.nodes.length)
    expect(vm.form.chain.steps[0].id).toBe(id)
    expect(vm.flow.revision).toBe(4)
    expect(vm.dirty).toBe(false)
  })

  it('edits typed transforms and saves the ordered protocol-2 definition immutably', async () => {
    api.getFlow.mockResolvedValue(savedChainFlow())
    const vm = await render()
    expect(vm.supported).toBe(true)
    expect(vm.chainEnabled).toBe(true)
    expect(vm.form.chain.steps.map(step => step.kind)).toEqual(['MAP', 'FILTER'])
    expect(wrapper.text()).toContain(zh.jobs.chain.sinkPreview)
    expect(vm.chainOutputFields.map(field => field.name)).toEqual(['order_id'])

    vm.addChainStep('TYPE_CAST')
    vm.updateTypeCastType(2, 0, 'DECIMAL')
    vm.updateTypeCastConstraint(2, 0, 'precision', 18)
    vm.addChainStep('NULL_POLICY')
    vm.addNullPolicyField(3)
    vm.updateNullPolicyField(3, 0, 'action', 'DEFAULT')
    vm.updateNullPolicyField(3, 0, 'value', '0')
    expect(vm.chainOutputFields[0].nullable).toBe(false)

    await vm.saveDraft()
    const [savedId, body] = api.saveFlowDraft.mock.calls[0]
    expect(savedId).toBe(flowId)
    expect(body.expectedRevision).toBe(3)
    expect(body.definition.protocolVersion).toBe(2)
    expect(body.definition.nodes.map(node => node.kind)).toEqual([
      'FILE_SOURCE', 'MAP', 'FILTER', 'TYPE_CAST', 'NULL_POLICY', 'JDBC_SINK'
    ])
    expect(body.definition.nodes[4].config.fields[0]).toEqual({ name: 'order_id', action: 'DEFAULT', value: 0 })
    expect(Object.isFrozen(body.definition.nodes[4].config.fields[0])).toBe(true)
  })

  it('does not flatten compound predicates or apply invalid indexes and directions', async () => {
    api.getFlow.mockResolvedValue(savedChainFlow())
    const vm = await render()
    const before = cloneJson(vm.form.chain.steps)
    vm.updateChainPredicate(1, 'op', 'AND')
    vm.removeChainStep(-1)
    vm.removeChainMapping(0, -1)
    vm.moveChainStep(0, 2)
    vm.moveChainStep(0, -1)
    vm.updateTypeCastType(90, 0, 'STRING')
    expect(vm.form.chain.steps).toEqual(before)

    vm.form.chain.steps[1].config.predicate = { op: 'AND', args: [
      { op: 'GT', field: 'order_id', value: 0 }, { op: 'LT', field: 'order_id', value: 100 }
    ] }
    const compound = cloneJson(vm.form.chain.steps[1].config.predicate)
    vm.updateChainPredicate(1, 'field', 'record_id')
    vm.updateChainPredicate(1, 'op', 'EQ')
    vm.updateChainPredicate(1, 'value', '1')
    expect(vm.form.chain.steps[1].config.predicate).toEqual(compound)
  })

  it('edits compound predicates precisely, blocks invalid expressions and resets their buffers on reload', async () => {
    api.getFlow.mockResolvedValue(savedChainFlow())
    const vm = await render(FlowDesigner, { realWidgets: true })
    await configureStage('chain:filter_second')
    const integer = (2n ** 53n + 1n).toString()
    const expression = `{"op":"AND","args":[{"op":"GE","field":"order_id","value":${integer}},{"op":"NOT","arg":{"op":"IS_NULL","field":"order_id"}}]}`
    vm.openPredicateJson(1)
    await nextTick()
    const input = wrapper.get('textarea[data-testid="chain-predicate-json"]')
    expect(input.isVisible()).toBe(true)
    expect(input.attributes('id')).toBe('chain:filter_second-expression')
    expect(input.attributes('aria-describedby')).toBe('chain:filter_second-expression-help')
    await input.setValue(expression)
    expect(stringifyEtlJson(vm.form.chain.steps[1].config.predicate)).toBe(expression)
    expect(vm.chainDraftError).toBe('')
    expect(isEtlExactNumber(vm.form.chain.steps[1].config.predicate.args[0].value)).toBe(true)
    vm.updateChainPredicateJson(1, '{"op":"AND","args":[]}')
    expect(vm.chainDraftError).toBe(zh.jobs.chain.predicateInvalid)
    expect(vm.dirty).toBe(true)
    expect(stringifyEtlJson(vm.form.chain.steps[1].config.predicate)).toBe(expression)
    await nextTick()
    expect(input.attributes('aria-invalid')).toBe('true')
    expect(wrapper.get('[id="chain:filter_second-expression-help"]').attributes('role')).toBe('alert')
    await vm.saveDraft(); await vm.preflight(); await vm.publish()
    expect(api.saveFlowDraft).not.toHaveBeenCalled()
    expect(api.validateFlow).not.toHaveBeenCalled()
    expect(api.publishFlow).not.toHaveBeenCalled()
    vm.updateChainPredicateJson(1, expression)
    await vm.saveDraft()
    expect(stringifyEtlJson(api.saveFlowDraft.mock.calls[0][1].definition.nodes[2].config.predicate)).toBe(expression)
    vm.updateChainPredicateJson(1, '{')
    await vm.initialize()
    expect(vm.chainDraftError).toBe('')
    expect(vm.predicateJsonVisible(1)).toBe(false)
  })

  it('accepts one source mapped to multiple unique targets and rejects duplicate target edits', async () => {
    api.getFlow.mockResolvedValue(savedChainFlow())
    const vm = await render()
    vm.addChainMapping(0)
    vm.updateChainMapping(0, 1, 'source', 'record_id')
    vm.updateChainMapping(0, 1, 'target', 'order_id_copy')
    expect(vm.chainOutputFields.map(field => field.name)).toEqual(['order_id', 'order_id_copy'])
    vm.updateChainMapping(0, 1, 'target', 'order_id')
    expect(vm.form.chain.steps[0].config.mappings[1].target).toBe('order_id_copy')
    await vm.saveDraft()
    expect(api.saveFlowDraft.mock.calls[0][1].definition.nodes[1].config.mappings).toEqual([
      { source: 'record_id', target: 'order_id' }, { source: 'record_id', target: 'order_id_copy' }
    ])
  })

  it('retains precise numeric constants while editing filters, defaults and only the flow name', async () => {
    const integer = (2n ** 53n + 1n).toString()
    const decimal = '0.10000000000000000500'
    const flow = savedChainFlow()
    flow.definition.nodes[0].config.fields.push({ name: 'amount', type: 'DECIMAL', nullable: true, precision: 38, scale: 20 })
    flow.definition.nodes[1].config.mappings.push({ source: 'amount', target: 'total' })
    flow.definition.nodes[2].config.predicate = parseEtlJson(`{"op":"EQ","field":"order_id","value":${integer}}`)
    api.getFlow.mockResolvedValue(flow)
    const vm = await render()
    vm.setField('name', 'Renamed precisely')
    await vm.saveDraft()
    expect(stringifyEtlJson(api.saveFlowDraft.mock.calls[0][1].definition.nodes[2].config.predicate)).toContain(`"value":${integer}`)
    vm.updateChainPredicate(1, 'value', integer)
    vm.addChainStep('NULL_POLICY')
    vm.addNullPolicyField(2)
    vm.updateNullPolicyField(2, 0, 'name', 'total')
    vm.updateNullPolicyField(2, 0, 'action', 'DEFAULT')
    vm.updateNullPolicyField(2, 0, 'value', decimal)
    await vm.saveDraft()
    const body = api.saveFlowDraft.mock.calls.at(-1)[1]
    expect(stringifyEtlJson(body.definition.nodes[2].config.predicate)).toContain(`"value":${integer}`)
    expect(stringifyEtlJson(body.definition.nodes[3].config.fields[0])).toContain(`"value":${decimal}`)
  })
})

describe('file-chain-v2 STRING designer', () => {
  function stringFlow(action = 'TRIM') {
    const flow = savedChainFlow()
    flow.definition.nodes[1].config.mappings.push({ source: 'label', target: 'title' })
    flow.definition.nodes[2] = { id: 'filter_second', kind: 'STRING', config: { fields: [{ name: 'title', action }] } }
    return flow
  }

  it.each(['TRIM', 'LOWER', 'UPPER'])('loads and saves %s with string constraints and immutable rules', async action => {
    const flow = stringFlow(action)
    api.getFlow.mockResolvedValue(flow)
    const vm = await render()
    expect(vm.supported).toBe(true)
    expect(vm.chainStringFields(1)).toEqual([{ name: 'title', type: 'STRING', nullable: true, maxLength: 255 }])
    expect(vm.chainDraftError).toBe('')
    vm.setField('description', 'Edited STRING chain')
    await vm.saveDraft()
    expect(api.saveFlowDraft).toHaveBeenCalledTimes(1)
    const body = api.saveFlowDraft.mock.calls[0][1]
    expect(body.definition).toEqual(flow.definition)
    expect(Object.isFrozen(body.definition.nodes[2].config.fields[0])).toBe(true)
    expect(body).not.toHaveProperty('capabilityVersion')
    expect(vm.dirty).toBe(false)
  })

  it('adds only current string fields and rejects invalid rule mutations', async () => {
    const flow = stringFlow()
    flow.definition.nodes[2] = { id: 'filter_second', kind: 'FILTER', config: { predicate: { op: 'GT', field: 'order_id', value: 0 } } }
    api.getFlow.mockResolvedValue(flow)
    const vm = await render()
    vm.addChainStep('STRING')
    expect(vm.form.chain.steps[2].kind).toBe('STRING')
    expect(vm.chainDraftError).toBe(zh.jobs.chain.stringEmpty)
    vm.addStringField(2)
    expect(vm.form.chain.steps[2].config.fields).toEqual([{ name: 'title', action: 'TRIM' }])
    const before = cloneJson(vm.form.chain.steps)
    vm.addStringField(2)
    for (const index of [-1, 0.5, 99, '0']) {
      vm.updateStringField(2, index, 'action', 'UPPER')
      vm.removeStringField(2, index)
      vm.addStringField(index)
    }
    for (const [key, value] of [['name', 'order_id'], ['name', 'missing'], ['name', ''], ['action', 'FAIL'], ['action', 'DEFAULT'], ['action', 'SCRIPT'], ['value', 'x'], ['locale', 'tr'], ['expression', 'x']]) vm.updateStringField(2, 0, key, value)
    vm.updateStringField(0, 0, 'action', 'LOWER')
    vm.removeStringField(0, 0)
    expect(vm.form.chain.steps).toEqual(before)
    vm.updateStringField(2, 0, 'action', 'UPPER')
    expect(vm.form.chain.steps[2].config.fields[0]).toEqual({ name: 'title', action: 'UPPER' })
    vm.removeStringField(2, 0)
    expect(vm.chainDraftError).toBe(zh.jobs.chain.stringEmpty)
  })

  it('retains STRING on endpoint changes and blocks writes until the new source fields are valid', async () => {
    api.getFlow.mockResolvedValue(stringFlow())
    const vm = await render()
    const before = cloneJson(vm.form.chain)
    vm.changeSourceKind('JDBC_SOURCE')
    vm.changeSourceKind('HTTP_SOURCE')
    vm.changeSinkKind('FILE_SINK')
    vm.toggleChain(false)
    expect(vm.form.chain).toEqual(before)
    expect(vm.form.sourceKind).toBe('HTTP_SOURCE')
    expect(vm.form.sinkKind).toBe('FILE_SINK')
    expect(vm.chainDraftError).toBe(zh.jobs.chain.stringInvalid)
    await vm.saveDraft()
    expect(api.saveFlowDraft).not.toHaveBeenCalled()
    vm.form.httpSource = { url: httpUrl, format: 'CSV', maxBytes: 1024, fields: cloneJson(vm.form.fileSource.fields) }
    expect(vm.chainDraftError).toBe('')
    await vm.saveDraft()
    expect(api.saveFlowDraft).toHaveBeenCalledOnce()
  })

  it.each(['rename', 'drop', 'cast', 'move'])('retains an invalid rule and blocks every write after %s', async change => {
    api.getFlow.mockResolvedValue(stringFlow())
    const vm = await render()
    const rule = cloneJson(vm.form.chain.steps[1])
    if (change === 'rename') vm.updateChainMapping(0, 1, 'target', 'renamed')
    else if (change === 'drop') vm.removeChainMapping(0, 1)
    else if (change === 'cast') {
      vm.updateChainStepKind(0, 'TYPE_CAST')
      vm.updateStringField(1, 0, 'name', 'label')
      vm.updateTypeCastType(0, 1, 'INT64')
      rule.config.fields[0].name = 'label'
    } else vm.moveChainStep(1, -1)
    const index = change === 'move' ? 0 : 1
    expect(vm.form.chain.steps[index]).toEqual(rule)
    expect(vm.chainDraftError).toBe(zh.jobs.chain.stringInvalid)
    expect(vm.canValidate).toBe(false)
    expect(vm.canPublish).toBe(false)
    await nextTick()
    expect(wrapper.get('[data-testid="save-flow"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get(`#chain-string-error-${index}`).attributes('role')).toBe('alert')
    await vm.saveDraft(); await vm.preflight(); await vm.publish()
    expect(api.saveFlowDraft).not.toHaveBeenCalled()
    expect(api.validateFlow).not.toHaveBeenCalled()
    expect(api.publishFlow).not.toHaveBeenCalled()
    if (change === 'rename') vm.updateStringField(1, 0, 'name', 'renamed')
    else if (change === 'drop') { vm.addChainMapping(0); vm.updateChainMapping(0, 1, 'source', 'label'); vm.updateChainMapping(0, 1, 'target', 'title') }
    else if (change === 'cast') vm.updateTypeCastType(0, 1, 'STRING')
    else vm.moveChainStep(0, 1)
    expect(vm.chainDraftError).toBe('')
    await vm.saveDraft()
    expect(api.saveFlowDraft).toHaveBeenCalledTimes(1)
  })

  it.each([
    { fields: [{ name: 'title', action: 'TRIM' }, { name: 'title', action: 'UPPER' }] },
    { fields: [{ name: 'title', action: 'FAIL', value: 'x' }] },
    { fields: [{ name: 'title', action: 'LOWER', locale: 'tr' }] },
    { fields: [{ name: 'title', action: 'TRIM' }], expression: 'x' }
  ])('does not normalize malformed STRING rules %j', async config => {
    api.getFlow.mockResolvedValue(stringFlow())
    const vm = await render()
    vm.form.chain.steps[1].config = cloneJson(config)
    expect(vm.chainDraftError).toBe(zh.jobs.chain.stringInvalid)
    await vm.saveDraft(); await vm.preflight(); await vm.publish()
    expect(vm.form.chain.steps[1].config).toEqual(config)
    expect(api.saveFlowDraft).not.toHaveBeenCalled()
    expect(api.validateFlow).not.toHaveBeenCalled()
    expect(api.publishFlow).not.toHaveBeenCalled()
  })

  it('shows empty candidates and prevents bypassing an uncertain upload', async () => {
    api.getFlow.mockResolvedValue(stringFlow())
    api.uploadEtlFile.mockRejectedValueOnce(httpFailure(503, 'lost upload response'))
    const vm = await render()
    chooseFile(vm)
    await vm.uploadFile()
    expect(vm.pendingUpload).not.toBeNull()
    vm.changeSourceKind('HTTP_SOURCE')
    expect(vm.form.sourceKind).toBe('HTTP_SOURCE')
    expect(vm.fileDraftBlocked).toBe(true)
    vm.removeChainMapping(0, 1)
    expect(vm.chainStringFields(1)).toEqual([])
    await nextTick()
    expect(wrapper.text()).toContain(zh.jobs.chain.stringNoFields)
    await vm.saveDraft(); await vm.preflight(); await vm.publish()
    expect(api.saveFlowDraft).not.toHaveBeenCalled()
    expect(api.validateFlow).not.toHaveBeenCalled()
    expect(api.publishFlow).not.toHaveBeenCalled()
  })

  it('renders dedicated real STRING selectors with associated errors and no default-value input', async () => {
    api.getFlow.mockResolvedValue(stringFlow())
    const vm = await render(FlowDesigner, { realWidgets: true, locale: 'en-US' })
    await configureStage('chain:filter_second')
    const field = wrapper.get('[data-testid="chain-string-field-1-0"] input')
    expect(field.isVisible()).toBe(true)
    const action = wrapper.get('[data-testid="chain-string-action-1-0"] input')
    expect(field.attributes('aria-label')).toBe(en.jobs.chain.stringField)
    expect(action.attributes('aria-label')).toBe(en.jobs.chain.stringAction)
    expect(field.attributes('aria-describedby')).toBe('chain-string-error-1')
    expect(wrapper.find('[id="chain:filter_second-value-0"]').exists()).toBe(false)
    await wrapper.get('[data-testid="chain-string-action-1-0"] .el-select__wrapper').trigger('click')
    await flushPromises()
    const upper = [...document.querySelectorAll('.el-select-dropdown__item')].find(item => item.textContent.trim() === 'UPPER')
    expect(upper).toBeDefined()
    upper.click()
    await flushPromises()
    expect(vm.form.chain.steps[1].config.fields[0].action).toBe('UPPER')
    vm.updateChainMapping(0, 1, 'target', 'renamed')
    await nextTick()
    expect(field.attributes('aria-invalid')).toBe('true')
    expect(wrapper.get('#chain-string-error-1').text()).toBe(en.jobs.chain.stringInvalid)
    expect(wrapper.get('[data-testid="save-flow"]').attributes('disabled')).toBeDefined()
  })

  it('keeps historical STRING definitions separate from later draft edits', async () => {
    const historical = { id: versionId, flowId, protocolVersion: 2, capabilityVersion: 'file-chain-v2', snapshot: { definition: stringFlow('LOWER').definition } }
    const frozen = cloneJson(historical)
    api.getFlow.mockResolvedValue(stringFlow('TRIM'))
    api.getFlowVersion.mockResolvedValue(historical)
    const vm = await render()
    await vm.loadDetail('versions', versionId)
    vm.updateStringField(1, 0, 'action', 'UPPER')
    expect(vm.form.chain.steps[1].config.fields[0].action).toBe('UPPER')
    expect(vm.details.versions).toEqual(frozen)
    expect(historical).toEqual(frozen)
    expect(api.saveFlowDraft).not.toHaveBeenCalled()
    expect(api.publishFlow).not.toHaveBeenCalled()
  })

  it('keeps STRING handlers read-only for viewers', async () => {
    api.getFlow.mockResolvedValue(stringFlow())
    const vm = await render(FlowDesigner, { viewer: true })
    const before = cloneJson(vm.form)
    vm.addStringField(1)
    vm.updateStringField(1, 0, 'action', 'LOWER')
    vm.removeStringField(1, 0)
    vm.updateChainStepKind(0, 'STRING')
    expect(vm.form).toEqual(before)
    await vm.saveDraft()
    expect(api.saveFlowDraft).not.toHaveBeenCalled()
  })
})

describe('file-chain-v3 NUMBER designer', () => {
  function numberChain() {
    const flow = savedChainFlow()
    flow.definition.nodes[0].config.fields.push({ name: 'amount', type: 'DECIMAL', nullable: true, precision: 18, scale: 2 })
    flow.definition.nodes[1].config.mappings.push({ source: 'amount', target: 'total' })
    return flow
  }

  function savedNumberChain() {
    const flow = numberChain()
    flow.definition.nodes.splice(3, 0, { id: 'number_step', kind: 'NUMBER', config: { fields: [
      { name: 'order_id', action: 'ADD', operand: '0', roundingMode: 'UNNECESSARY' }
    ] } })
    const sinkEdge = flow.definition.edges.find(edge => edge.target === 'sink')
    sinkEdge.target = 'number_step'
    flow.definition.edges.push({ id: 'number_to_sink', source: 'number_step', sourcePort: 'out', target: 'sink', targetPort: 'in' })
    return flow
  }

  it('creates rules from current numeric fields and saves the ordered immutable definition', async () => {
    api.getFlow.mockResolvedValue(numberChain())
    const vm = await render()
    expect(vm.supported).toBe(true)
    expect(vm.form.chain.steps.map(step => step.kind)).toEqual(['MAP', 'FILTER'])

    vm.addChainStep('NUMBER')
    expect(vm.form.chain.steps[2].kind).toBe('NUMBER')
    expect(vm.chainNumberFields(2)).toEqual([
      { name: 'order_id', type: 'INT64', nullable: false },
      { name: 'total', type: 'DECIMAL', nullable: true, precision: 18, scale: 2 }
    ])
    expect(vm.chainDraftError).toBe(zh.jobs.chain.numberEmpty)
    expect(vm.canValidate).toBe(false)
    expect(vm.canPublish).toBe(false)
    await vm.saveDraft(); await vm.preflight(); await vm.publish()
    expect(api.saveFlowDraft).not.toHaveBeenCalled()
    expect(api.validateFlow).not.toHaveBeenCalled()
    expect(api.publishFlow).not.toHaveBeenCalled()

    vm.addNumberField(2)
    vm.addNumberField(2)
    expect(vm.form.chain.steps[2].config.fields).toEqual([
      { name: 'order_id', action: 'ADD', operand: '0', roundingMode: 'UNNECESSARY' },
      { name: 'total', action: 'ADD', operand: '0', roundingMode: 'UNNECESSARY' }
    ])
    const initialRules = cloneJson(vm.form.chain.steps[2].config.fields)
    vm.addNumberField(1)
    vm.updateNumberField(2, -1, 'action', 'ABS')
    vm.updateNumberField(2, 0, 'name', 'total')
    vm.updateNumberField(2, 0, 'action', 'SCRIPT')
    vm.updateNumberField(2, 0, 'roundingMode', 'DEFAULT')
    vm.updateNumberField(2, 0, 'operand', 'x'.repeat(129))
    vm.removeNumberField(2, 2)
    expect(vm.form.chain.steps[2].config.fields).toEqual(initialRules)

    vm.updateNumberField(2, 0, 'action', 'ABS')
    expect(vm.form.chain.steps[2].config.fields[0]).toEqual({ name: 'order_id', action: 'ABS', roundingMode: 'UNNECESSARY' })
    vm.updateNumberField(2, 0, 'action', 'DIVIDE')
    expect(vm.form.chain.steps[2].config.fields[0].operand).toBe('')
    vm.updateNumberField(2, 0, 'operand', '2.50')
    vm.updateNumberField(2, 0, 'roundingMode', 'HALF_EVEN')
    vm.setField('description', 'Edited NUMBER chain')
    expect(vm.chainDraftError).toBe('')

    await vm.saveDraft()
    const [savedId, body] = api.saveFlowDraft.mock.calls[0]
    expect(savedId).toBe(flowId)
    expect(body.definition.protocolVersion).toBe(2)
    expect(body.definition.nodes.map(node => node.kind)).toEqual([
      'FILE_SOURCE', 'MAP', 'FILTER', 'NUMBER', 'JDBC_SINK'
    ])
    const numberNode = body.definition.nodes.find(node => node.kind === 'NUMBER')
    expect(numberNode.config.fields).toEqual([
      { name: 'order_id', action: 'DIVIDE', operand: '2.50', roundingMode: 'HALF_EVEN' },
      { name: 'total', action: 'ADD', operand: '0', roundingMode: 'UNNECESSARY' }
    ])
    expect(Object.isFrozen(numberNode.config.fields[0])).toBe(true)
    expect(body).not.toHaveProperty('capabilityVersion')
    expect(vm.dirty).toBe(false)
  })

  it('retains a NUMBER rule and blocks writes after an upstream field changes', async () => {
    api.getFlow.mockResolvedValue(savedNumberChain())
    const vm = await render()
    const rule = cloneJson(vm.form.chain.steps[2].config.fields[0])
    vm.updateChainMapping(0, 0, 'target', 'renamed')
    expect(vm.form.chain.steps[2].config.fields[0]).toEqual(rule)
    expect(vm.chainNumberFields(2).map(field => field.name)).toEqual(['renamed', 'total'])
    expect(vm.chainDraftError).toBe(zh.jobs.chain.numberInvalid)
    expect(vm.canValidate).toBe(false)
    expect(vm.canPublish).toBe(false)
    await nextTick()
    expect(wrapper.get('[data-testid="save-flow"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get('#chain-number-error-2').attributes('role')).toBe('alert')

    await vm.saveDraft(); await vm.preflight(); await vm.publish()
    expect(api.saveFlowDraft).not.toHaveBeenCalled()
    expect(api.validateFlow).not.toHaveBeenCalled()
    expect(api.publishFlow).not.toHaveBeenCalled()

    vm.updateNumberField(2, 0, 'name', 'renamed')
    expect(vm.chainDraftError).toBe('')
    await vm.saveDraft()
    expect(api.saveFlowDraft).toHaveBeenCalledTimes(1)
  })

  it('retains NUMBER on endpoint changes and blocks writes until the new source fields are valid', async () => {
    api.getFlow.mockResolvedValue(savedNumberChain())
    const vm = await render()
    const before = cloneJson(vm.form.chain)
    vm.changeSourceKind('JDBC_SOURCE')
    vm.changeSourceKind('HTTP_SOURCE')
    vm.changeSinkKind('FILE_SINK')
    vm.toggleChain(false)
    expect(vm.form.chain).toEqual(before)
    expect(vm.form.sourceKind).toBe('HTTP_SOURCE')
    expect(vm.form.sinkKind).toBe('FILE_SINK')
    expect(vm.chainDraftError).toBe(zh.jobs.chain.numberInvalid)
    await vm.saveDraft()
    expect(api.saveFlowDraft).not.toHaveBeenCalled()
    vm.form.httpSource = { url: httpUrl, format: 'CSV', maxBytes: 1024, fields: cloneJson(vm.form.fileSource.fields) }
    expect(vm.chainDraftError).toBe('')
    await vm.saveDraft()
    expect(api.saveFlowDraft).toHaveBeenCalledOnce()
  })

  it('renders accessible NUMBER controls and applies action and rounding selections', async () => {
    api.getFlow.mockResolvedValue(savedNumberChain())
    const vm = await render(FlowDesigner, { realWidgets: true, locale: 'en-US' })
    await configureStage('chain:number_step')
    const fieldSelector = wrapper.get('[data-testid="chain-number-field-2-0"] input')
    expect(fieldSelector.isVisible()).toBe(true)
    const actionSelector = wrapper.get('[data-testid="chain-number-action-2-0"] input')
    const roundingSelector = wrapper.get('[data-testid="chain-number-rounding-2-0"] input')
    expect(fieldSelector.attributes('aria-label')).toBe(en.jobs.chain.numberField)
    expect(actionSelector.attributes('aria-label')).toBe(en.jobs.chain.numberAction)
    expect(roundingSelector.attributes('aria-label')).toBe(en.jobs.chain.numberRoundingMode)
    expect(fieldSelector.attributes('aria-describedby')).toBe('chain-number-error-2')
    expect(wrapper.get('[data-testid="chain-number-rounding-2-0"]').text()).toContain('UNNECESSARY')

    const chooseOption = async (testId, label) => {
      await wrapper.get(`[data-testid="${testId}"] .el-select__wrapper`).trigger('click')
      await flushPromises()
      const listId = wrapper.get(`[data-testid="${testId}"] input`).attributes('aria-controls')
      const optionList = document.getElementById(listId)
      expect(optionList).not.toBeNull()
      const option = [...optionList.querySelectorAll('.el-select-dropdown__item')]
        .find(item => item.textContent.trim() === label)
      expect(option).toBeDefined()
      option.click()
      await flushPromises()
      await nextTick()
    }

    await wrapper.get('[data-testid="chain-number-field-2-0"] .el-select__wrapper').trigger('click')
    await flushPromises()
    const fieldListId = fieldSelector.attributes('aria-controls')
    const fieldOptionList = document.getElementById(fieldListId)
    expect(fieldOptionList).not.toBeNull()
    const fieldOptions = [...fieldOptionList.querySelectorAll('.el-select-dropdown__item')]
      .map(item => item.textContent.trim())
    expect(fieldOptions).toContain('order_id')
    expect(fieldOptions).toContain('total')
    expect(fieldOptions).not.toContain('label')
    await chooseOption('chain-number-field-2-0', 'total')

    await chooseOption('chain-number-action-2-0', 'ABS')
    expect(vm.form.chain.steps[2].config.fields[0]).toEqual({ name: 'total', action: 'ABS', roundingMode: 'UNNECESSARY' })
    expect(wrapper.find('[data-testid="chain-number-operand-2-0"]').exists()).toBe(false)
    await chooseOption('chain-number-action-2-0', 'DIVIDE')
    expect(vm.form.chain.steps[2].config.fields[0].action).toBe('DIVIDE')
    expect(wrapper.get('[data-testid="chain-number-operand-2-0"]').element.value).toBe('')
    await wrapper.get('[data-testid="chain-number-operand-2-0"]').setValue('2.50')
    await chooseOption('chain-number-rounding-2-0', 'HALF_EVEN')
    expect(vm.form.chain.steps[2].config.fields[0]).toEqual({
      name: 'total', action: 'DIVIDE', operand: '2.50', roundingMode: 'HALF_EVEN'
    })

    vm.removeChainMapping(0, 1)
    await nextTick()
    expect(vm.chainDraftError).toBe(en.jobs.chain.numberInvalid)
    expect(wrapper.get('[data-testid="chain-number-field-2-0"] input').attributes('aria-invalid')).toBe('true')
    expect(wrapper.get('#chain-number-error-2').text()).toBe(en.jobs.chain.numberInvalid)
    expect(wrapper.get('[data-testid="save-flow"]').attributes('disabled')).toBeDefined()
  })
})

describe.each(['CSV', 'JSON_ARRAY', 'NDJSON'])('%s file-output configuration and artifact interactions', format => {
  const jsonRecord = '{"id":9007199254740993,"total":0.10000000000000000500,"name":"中文"}'
  const artifactText = format === 'CSV' ? 'id\r\n1\r\n' : format === 'NDJSON' ? `${jsonRecord}\n` : `[${jsonRecord}]`
  const changedArtifactText = format === 'CSV' ? 'id\r\n2\r\n' : artifactText.replace('9007199254740993', '9007199254740994')
  const extension = fileOutputFormat(format).extension
  const artifact = { artifactId: 'a'.repeat(64), format, nodeId: 'sink', rowCount: 1, sha256: createHash('sha256').update(artifactText).digest('hex'), sizeBytes: new TextEncoder().encode(artifactText).byteLength }
  const artifactBlob = (text = artifactText) => rawArtifactBlob(text, format)

  beforeEach(() => {
    vi.stubGlobal('crypto', webcrypto)
    api.getFlow.mockResolvedValue(savedFileOutputFlow())
    api.getEtlRun.mockResolvedValue(artifactRun())
    api.getEtlRunArtifacts.mockResolvedValue([artifact])
    api.downloadEtlArtifact.mockResolvedValue(artifactBlob())
  })

  async function readyDownload(selected = artifact) {
    const vm = await render()
    await vm.loadDetail('runs', runId)
    await vm.loadRunArtifacts(vm.details.runs)
    expect(vm.artifactRecords).toEqual([selected])
    const createObjectURL = vi.fn(() => 'blob:verified-artifact')
    const revokeObjectURL = vi.fn()
    vi.stubGlobal('URL', { createObjectURL, revokeObjectURL })
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})
    return { vm, createObjectURL, revokeObjectURL, click }
  }

  it('downloads raw verified bytes independently of the current draft format and revokes the URL on unmount', async () => {
    const { vm, createObjectURL, revokeObjectURL, click } = await readyDownload()
    vm.form.fileSink.format = format === 'CSV' ? 'JSON_ARRAY' : 'CSV'
    const blob = artifactBlob()
    api.downloadEtlArtifact.mockResolvedValue(blob)
    await vm.downloadArtifact(vm.details.runs, artifact)

    expect(createObjectURL).toHaveBeenCalledTimes(1)
    expect(createObjectURL).toHaveBeenCalledWith(blob)
    expect(click).toHaveBeenCalledOnce()
    expect(click.mock.instances[0].download).toBe(`${artifact.artifactId}${extension}`)
    expect(document.querySelector('a[download]')).toBeNull()
    expect(vm.artifactError).toBe('')
    expect(vm.artifactDownloadId).toBe('')
    wrapper.unmount()
    expect(revokeObjectURL).toHaveBeenCalledWith('blob:verified-artifact')
    wrapper = null
  })

  if (format === 'JSON_ARRAY') {
    it.each([['[]', 0], [`[${Array(1200).fill(artifactText.slice(1, -1)).join(',')}]`, 1200]])('downloads JSON_ARRAY boundary bytes without numeric re-encoding (%#)', async (text, rowCount) => {
      const selected = { ...artifact, rowCount, sizeBytes: new TextEncoder().encode(text).byteLength, sha256: createHash('sha256').update(text).digest('hex') }
      const blob = artifactBlob(text)
      api.getEtlRunArtifacts.mockResolvedValue([selected])
      api.downloadEtlArtifact.mockResolvedValue(blob)
      const { vm, createObjectURL, click } = await readyDownload(selected)
      await vm.downloadArtifact(vm.details.runs, selected)
      expect(createObjectURL).toHaveBeenCalledWith(blob)
      expect(click).toHaveBeenCalledOnce()
      expect(click.mock.instances[0].download).toBe(`${selected.artifactId}.json`)
      expect(vm.artifactError).toBe('')
    })
  }

  if (format === 'NDJSON') {
    it.each([{ sizeBytes: 0, rowCount: 1 }, { sizeBytes: 1, rowCount: 0 }])('rejects contradictory NDJSON byte and row counts %j', async changed => {
      api.getEtlRunArtifacts.mockResolvedValue([{ ...artifact, ...changed }])
      const vm = await render()
      await vm.loadDetail('runs', runId)
      await vm.loadRunArtifacts(vm.details.runs)
      expect(vm.artifactRecords).toEqual([])
      expect(vm.artifactError).toBe(zh.jobs.invalidResponse)
    })

    it.each([['', 0], [artifactText.repeat(1200), 1200]])('downloads NDJSON boundary bytes including the zero-byte result (%#)', async (text, rowCount) => {
      const selected = { ...artifact, rowCount, sizeBytes: new TextEncoder().encode(text).byteLength, sha256: createHash('sha256').update(text).digest('hex') }
      const blob = artifactBlob(text)
      api.getEtlRunArtifacts.mockResolvedValue([selected])
      api.downloadEtlArtifact.mockResolvedValue(blob)
      const { vm, createObjectURL, click } = await readyDownload(selected)
      await vm.downloadArtifact(vm.details.runs, selected)
      expect(createObjectURL).toHaveBeenCalledWith(blob)
      expect(click).toHaveBeenCalledOnce()
      expect(click.mock.instances[0].download).toBe(`${selected.artifactId}.ndjson`)
      expect(vm.artifactError).toBe('')
    })
  }

  it('rejects different bytes even when MIME and length match', async () => {
    const { vm, createObjectURL, click } = await readyDownload()
    const blob = artifactBlob(changedArtifactText)
    expect(blob.size).toBe(artifact.sizeBytes)
    api.downloadEtlArtifact.mockResolvedValue(blob)
    await vm.downloadArtifact(vm.details.runs, artifact)
    expect(createObjectURL).not.toHaveBeenCalled()
    expect(click).not.toHaveBeenCalled()
    expect(vm.artifactError).toBe('ETL_ARTIFACT_INVALID_RESPONSE')
    expect(vm.artifactDownloadId).toBe('')
  })

  it.each(['mime', 'size'])('rejects a %s mismatch before hashing or creating a URL', async mismatch => {
    const { vm, createObjectURL, click } = await readyDownload()
    const body = mismatch === 'size' ? `${artifactText} ` : artifactText
    const type = mismatch === 'mime' ? (format === 'CSV' ? 'application/json' : 'text/csv') : fileOutputFormat(format).mime
    api.downloadEtlArtifact.mockResolvedValue(new Blob([body], { type }))
    const digest = vi.fn()
    vi.stubGlobal('crypto', { subtle: { digest } })
    await vm.downloadArtifact(vm.details.runs, artifact)
    expect(digest).not.toHaveBeenCalled()
    expect(createObjectURL).not.toHaveBeenCalled()
    expect(click).not.toHaveBeenCalled()
    expect(vm.artifactError).toBe('ETL_ARTIFACT_INVALID_RESPONSE')
  })

  it.each([
    { format: 'AVRO' }, { format: 'toString' }, { format: ['CSV'] },
    { sizeBytes: -1 }, ...(format === 'NDJSON' ? [] : [{ sizeBytes: 0 }]), { sizeBytes: 67108865 }, { sizeBytes: '7' },
    { nodeId: '../out' }, { filename: 'out.json' }, { contentType: 'application/json' }
  ])('rejects an invalid descriptor %j before allowing download', async changed => {
    api.getEtlRunArtifacts.mockResolvedValue([{ ...artifact, ...changed }])
    const vm = await render()
    await vm.loadDetail('runs', runId)
    await vm.loadRunArtifacts(vm.details.runs)
    expect(vm.artifactRecords).toEqual([])
    expect(vm.artifactError).toBe(zh.jobs.invalidResponse)
    await vm.downloadArtifact(vm.details.runs, artifact)
    expect(api.downloadEtlArtifact).not.toHaveBeenCalled()
  })

  it('uses the loaded descriptor rather than caller-supplied format metadata', async () => {
    const { vm, createObjectURL, click } = await readyDownload()
    await vm.downloadArtifact(vm.details.runs, { ...artifact, format: format === 'CSV' ? 'JSON_ARRAY' : 'CSV', filename: '../out' })
    expect(createObjectURL).toHaveBeenCalledOnce()
    expect(click.mock.instances[0].download).toBe(`${artifact.artifactId}${extension}`)
  })

  it('uses the loaded descriptor rather than caller-supplied hash metadata', async () => {
    const { vm, createObjectURL, click } = await readyDownload()
    const blob = artifactBlob(changedArtifactText)
    api.downloadEtlArtifact.mockResolvedValue(blob)
    await vm.downloadArtifact(vm.details.runs, { ...artifact, sha256: createHash('sha256').update(changedArtifactText).digest('hex') })
    expect(createObjectURL).not.toHaveBeenCalled()
    expect(click).not.toHaveBeenCalled()
    expect(vm.artifactError).toBe('ETL_ARTIFACT_INVALID_RESPONSE')
  })

  it.each(['executionGeneration', 'snapshotHash', 'versionId', 'status'])('ignores an artifact list after same-run %s changes', async field => {
    const vm = await render()
    await vm.loadDetail('runs', runId)
    const list = deferred()
    api.getEtlRunArtifacts.mockReturnValue(list.promise)
    const pending = vm.loadRunArtifacts(vm.details.runs)
    const signal = api.getEtlRunArtifacts.mock.calls[0][1].signal
    vm.details.runs[field] = { executionGeneration: 2, snapshotHash: 'f'.repeat(64), versionId: otherVersionId, status: 'COMMIT_OUTCOME_UNKNOWN' }[field]
    list.resolve([artifact])
    await pending
    expect(signal.aborted).toBe(true)
    expect(vm.artifactRecords).toEqual([])
    expect(vm.artifactError).toBe('')
    expect(vm.artifactLoading).toBe(false)
  })

  it('does not hash or save bytes read after a same-run generation change', async () => {
    const { vm, createObjectURL, click } = await readyDownload()
    const bytes = deferred()
    const blob = artifactBlob()
    blob.arrayBuffer.mockReturnValue(bytes.promise)
    api.downloadEtlArtifact.mockResolvedValue(blob)
    const digest = vi.fn()
    vi.stubGlobal('crypto', { subtle: { digest } })
    const pending = vm.downloadArtifact(vm.details.runs, artifact)
    await flushPromises()
    expect(blob.arrayBuffer).toHaveBeenCalledOnce()
    vm.details.runs.executionGeneration++
    bytes.resolve(new TextEncoder().encode(artifactText).buffer)
    await pending
    expect(digest).not.toHaveBeenCalled()
    expect(createObjectURL).not.toHaveBeenCalled()
    expect(click).not.toHaveBeenCalled()
    expect(vm.artifactError).toBe('')
  })

  it.each(['run', 'generation', 'snapshotHash', 'versionId', 'status', 'sessionRevision', 'identity', 'permission', 'listReload', 'generationABA'])('does not save a digest result after %s changes', async change => {
    const { vm, createObjectURL, click } = await readyDownload()
    const hashed = deferred()
    const digest = vi.fn().mockReturnValue(hashed.promise)
    vi.stubGlobal('crypto', { subtle: { digest } })
    const pending = vm.downloadArtifact(vm.details.runs, artifact)
    await flushPromises()
    expect(digest).toHaveBeenCalledTimes(1)
    expect(digest).toHaveBeenCalledWith('SHA-256', new TextEncoder().encode(artifactText).buffer)
    if (change === 'run') {
      const nextId = '0d161abc-6641-452f-9f7b-fc62ed84ee40'
      api.getEtlRun.mockResolvedValue(artifactRun({ id: nextId }))
      await vm.loadDetail('runs', nextId)
    } else if (change === 'generation') vm.details.runs.executionGeneration++
    else if (change === 'snapshotHash') vm.details.runs.snapshotHash = 'f'.repeat(64)
    else if (change === 'versionId') vm.details.runs.versionId = otherVersionId
    else if (change === 'status') vm.details.runs.status = 'COMMIT_OUTCOME_UNKNOWN'
    else if (change === 'sessionRevision') api.user.sessionRevision += 2
    else if (change === 'identity') api.user.userInfo.id = 8
    else if (change === 'permission') api.user.canOperate = false
    else if (change === 'listReload') await vm.loadRunArtifacts(vm.details.runs)
    else if (change === 'generationABA') { vm.details.runs.executionGeneration++; vm.details.runs.executionGeneration-- }
    hashed.resolve(await webcrypto.subtle.digest('SHA-256', new TextEncoder().encode(artifactText)))
    await pending
    expect(createObjectURL).not.toHaveBeenCalled()
    expect(click).not.toHaveBeenCalled()
    expect(vm.artifactError).toBe('')
  })

  it('does not write a late digest error into a newly loaded artifact list', async () => {
    const { vm, createObjectURL, click } = await readyDownload()
    const hashed = deferred()
    const digest = vi.fn().mockReturnValue(hashed.promise)
    vi.stubGlobal('crypto', { subtle: { digest } })
    const pending = vm.downloadArtifact(vm.details.runs, artifact)
    await flushPromises()
    expect(digest).toHaveBeenCalledOnce()
    await vm.loadRunArtifacts(vm.details.runs)
    hashed.reject(new Error('old digest failure'))
    await pending
    expect(vm.artifactRecords).toEqual([artifact])
    expect(vm.artifactError).toBe('')
    expect(vm.artifactDownloadId).toBe('')
    expect(createObjectURL).not.toHaveBeenCalled()
    expect(click).not.toHaveBeenCalled()
  })

  it.each([
    { snapshotHash: undefined }, { snapshotHash: 'not-a-hash' }, { executionGeneration: 0 },
    { executionGeneration: 1.5 }, { versionId: '' }
  ])('refuses unbound run identity %j before artifact access', async invalid => {
    api.getEtlRun.mockResolvedValue(artifactRun(invalid))
    const vm = await render()
    await vm.loadDetail('runs', runId)
    await vm.loadRunArtifacts(vm.details.runs)
    await vm.downloadArtifact(vm.details.runs, artifact)
    expect(api.getEtlRunArtifacts).not.toHaveBeenCalled()
    expect(api.downloadEtlArtifact).not.toHaveBeenCalled()
  })

  it('saves a pure file chain without requesting JDBC source lists or metadata', async () => {
    api.getFlow.mockResolvedValue(savedFileOutputFlow())
    const vm = await render()
    expect(vm.form.sinkKind).toBe('FILE_SINK')
    vm.form.fileSink.format = format
    expect(vm.fileSinkError).toBe('')
    for (const name of ['getSourceList', 'getSourceSchemas', 'getSourceTables', 'getSourceColumns']) {
      expect(api[name]).not.toHaveBeenCalled()
    }

    vm.setField('description', 'File-only output')
    await vm.saveDraft()
    const body = api.saveFlowDraft.mock.calls[0][1]
    expect(body.definition.nodes.at(-1).kind).toBe('FILE_SINK')
    expect(body.definition.nodes.at(-1).config.format).toBe(format)
    expect(JSON.stringify(body)).not.toMatch(/filename|contentType|outputDirectory|localPath/i)
    for (const name of ['getSourceList', 'getSourceSchemas', 'getSourceTables', 'getSourceColumns']) {
      expect(api[name]).not.toHaveBeenCalled()
    }
  })

  it('rejects multiple artifacts for the single-file-output capability', async () => {
    api.getFlow.mockResolvedValue(savedFileOutputFlow())
    api.getEtlRun.mockResolvedValue(artifactRun())
    api.getEtlRunArtifacts.mockResolvedValue([artifact, { ...artifact, artifactId: 'c'.repeat(64) }])
    const vm = await render()
    await vm.loadDetail('runs', runId)
    await vm.loadRunArtifacts(vm.details.runs)

    expect(vm.artifactRecords).toEqual([])
    expect(vm.artifactError).toBe(zh.jobs.invalidResponse)
  })

  it('ignores an artifact download response after selecting another run', async () => {
    api.getFlow.mockResolvedValue(savedFileOutputFlow())
    api.getEtlRun.mockImplementation(id => Promise.resolve(artifactRun({ id })))
    api.getEtlRunArtifacts.mockResolvedValue([artifact])
    const vm = await render()
    await vm.loadDetail('runs', runId)
    await vm.loadRunArtifacts(vm.details.runs)

    const download = deferred()
    api.downloadEtlArtifact.mockReturnValue(download.promise)
    const createObjectURL = vi.fn(() => 'blob:stale')
    const revokeObjectURL = vi.fn()
    vi.stubGlobal('URL', { createObjectURL, revokeObjectURL })
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})
    const pending = vm.downloadArtifact(vm.details.runs, artifact)
    expect(api.downloadEtlArtifact).toHaveBeenCalledWith(runId, artifact.artifactId, expect.objectContaining({ signal: expect.any(AbortSignal) }))

    const nextRunId = '0d161abc-6641-452f-9f7b-fc62ed84ee40'
    await vm.loadDetail('runs', nextRunId)
    download.resolve(artifactBlob())
    await pending

    expect(vm.details.runs.id).toBe(nextRunId)
    expect(createObjectURL).not.toHaveBeenCalled()
    expect(click).not.toHaveBeenCalled()
  })

  it('does not save a download response from an expired session revision', async () => {
    api.getFlow.mockResolvedValue(savedFileOutputFlow())
    api.getEtlRun.mockResolvedValue(artifactRun())
    api.getEtlRunArtifacts.mockResolvedValue([artifact])
    const vm = await render()
    await vm.loadDetail('runs', runId)
    await vm.loadRunArtifacts(vm.details.runs)

    const download = deferred()
    api.downloadEtlArtifact.mockReturnValue(download.promise)
    const createObjectURL = vi.fn(() => 'blob:old-session')
    vi.stubGlobal('URL', { createObjectURL, revokeObjectURL: vi.fn() })
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})
    const pending = vm.downloadArtifact(vm.details.runs, artifact)
    api.user.sessionRevision += 2
    download.resolve(artifactBlob())
    await pending

    expect(createObjectURL).not.toHaveBeenCalled()
    expect(click).not.toHaveBeenCalled()
  })

  it('rejects a JSON error body instead of creating an artifact download', async () => {
    api.getFlow.mockResolvedValue(savedFileOutputFlow())
    api.getEtlRun.mockResolvedValue(artifactRun())
    api.getEtlRunArtifacts.mockResolvedValue([artifact])
    api.downloadEtlArtifact.mockResolvedValue(new Blob([JSON.stringify({ code: 409, message: 'ETL_ARTIFACT_UNAVAILABLE' })], { type: 'application/json' }))
    const vm = await render()
    await vm.loadDetail('runs', runId)
    await vm.loadRunArtifacts(vm.details.runs)

    const createObjectURL = vi.fn(() => 'blob:json-error')
    vi.stubGlobal('URL', { createObjectURL, revokeObjectURL: vi.fn() })
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})
    await vm.downloadArtifact(vm.details.runs, artifact)

    expect(createObjectURL).not.toHaveBeenCalled()
    expect(click).not.toHaveBeenCalled()
    expect(vm.artifactError).toBe('ETL_ARTIFACT_INVALID_RESPONSE')
  })
})

describe('real paginated flow list', () => {
  it('VIEWER can read and paginate without sources lookups or a create control', async () => {
    api.getFlows.mockResolvedValue({ page: 1, pageSize: 20, total: 43, records: [savedFlow()] })
    const vm = await render(FlowList, { viewer: true })
    expect(vm.total).toBe(43)
    expect(wrapper.text()).toContain('共 43 条')
    expect(wrapper.text()).not.toContain(zh.jobs.create)
    vm.changePage(2)
    await flushPromises()
    expect(api.getFlows).toHaveBeenLastCalledWith({ page: 2, pageSize: 20 })
    expect(api.getSourceList).not.toHaveBeenCalled()
  })
  it('shows current-session list errors and does not reuse stale records or fake totals', async () => {
    const vm = await render(FlowList)
    api.getFlows.mockRejectedValueOnce(httpFailure(401, 'expired'))
    await vm.loadFlows()
    expect(vm.records).toEqual([])
    expect(vm.total).toBe(0)
    expect(vm.error).toBe('expired')
  })
  it('ignores old-session pagination results even when the final token is the same', async () => {
    const old = deferred()
    api.getFlows.mockReturnValueOnce(old.promise).mockResolvedValueOnce(page([]))
    const vm = await render(FlowList)
    api.user.sessionRevision += 2
    await flushPromises()
    old.resolve({ page: 1, pageSize: 20, total: 999, records: [savedFlow()] })
    await flushPromises()
    expect(vm.total).toBe(0)
    expect(vm.records).toEqual([])
  })
})

describe('flow lifecycle operations', () => {
  const envelope = () => ({ format: 'SQL_MANAGER_ETL_FLOW', formatVersion: 1, name: 'Portable', description: '', definition: savedChainFlow().definition })
  const importedFile = (text, size = text.length) => ({ size, text: () => Promise.resolve(text) })

  it.each(['clone', 'import'])('navigates after confirmed %s success without an uncertain-operation prompt', async kind => {
    const vm = await render(FlowList)
    const request = deferred()
    if (kind === 'clone') {
      vm.openClone(savedFlow())
      api.cloneFlow.mockReturnValue(request.promise)
    } else {
      vm.openImport()
      await vm.selectImport({ target: { files: [importedFile(stringifyEtlJson(envelope()))] } })
      api.importFlow.mockReturnValue(request.promise)
    }
    const submitting = vm.submit()
    expect(vm.submitting).toBe(true)
    api.confirm.mockRejectedValueOnce(new Error('Keep waiting'))
    expect(await api.leave()).toBe(false)
    api.confirm.mockClear()
    let navigationState
    api.push.mockImplementationOnce(async () => {
      navigationState = { submitting: vm.submitting, pending: vm.pending, allowed: await api.leave() }
    })
    request.resolve({ id: otherId, revision: 1 })
    await submitting
    expect(api.push).toHaveBeenCalledWith({ name: 'FlowDesigner', params: { id: otherId } })
    expect(navigationState).toEqual({ submitting: false, pending: null, allowed: true })
    expect(api.confirm).not.toHaveBeenCalled()
  })

  it('searches literal input from the first page and retains it when paginating', async () => {
    const vm = await render(FlowList)
    vm.query = '  100%_  '
    vm.searchFlows()
    await flushPromises()
    expect(api.getFlows).toHaveBeenLastCalledWith({ page: 1, pageSize: 20, query: '100%_' })
    vm.changePage(2)
    await flushPromises()
    expect(api.getFlows).toHaveBeenLastCalledWith({ page: 2, pageSize: 20, query: '100%_' })
  })

  it('freezes clone input and retries an uncertain result with the same key', async () => {
    const vm = await render(FlowList)
    vm.openClone(savedFlow())
    vm.name = 'Copied flow'
    api.cloneFlow.mockRejectedValueOnce(new Error('network disconnected')).mockResolvedValueOnce({ id: otherId, revision: 1 })
    await vm.submit()
    const frozen = api.cloneFlow.mock.calls[0]
    expect(frozen[0]).toBe(flowId)
    expect(frozen[1]).toEqual({ expectedRevision: 3, name: 'Copied flow' })
    expect(Object.isFrozen(frozen[1])).toBe(true)
    expect(vm.pending).toBeTruthy()
    vm.name = 'Edited after failure'
    await vm.submit()
    expect(api.cloneFlow.mock.calls[1]).toEqual(frozen)
    expect(api.push).toHaveBeenCalledWith({ name: 'FlowDesigner', params: { id: otherId } })
  })

  it('imports exact numeric definitions and rejects oversized or unsupported files', async () => {
    const vm = await render(FlowList)
    vm.openImport()
    await vm.selectImport({ target: { files: [importedFile('{}', 1048577)] } })
    expect(vm.imported).toBeNull()
    await vm.selectImport({ target: { files: [importedFile(JSON.stringify({ ...envelope(), formatVersion: 2 }))] } })
    expect(vm.imported).toBeNull()
    const text = stringifyEtlJson(envelope()).replace('"value":0', '"value":9223372036854775807')
    await vm.selectImport({ target: { files: [importedFile(text)] } })
    api.importFlow.mockResolvedValue({ id: otherId, revision: 1 })
    await vm.submit()
    const body = api.importFlow.mock.calls[0][0]
    expect(stringifyEtlJson(body)).toContain('9223372036854775807')
    expect(Object.isFrozen(body.definition.nodes)).toBe(true)
  })

  it('ignores a late file selection and an old-session mutation result', async () => {
    const vm = await render(FlowList)
    const selected = deferred()
    vm.openImport()
    const reading = vm.selectImport({ target: { files: [{ size: 32, text: () => selected.promise }] } })
    vm.openClone(savedFlow())
    selected.resolve(stringifyEtlJson(envelope()))
    await reading
    expect(vm.mode).toBe('clone')
    expect(vm.imported).toBeNull()
    const request = deferred()
    api.cloneFlow.mockReturnValue(request.promise)
    const writing = vm.submit()
    api.user.sessionRevision += 2
    await nextTick()
    request.resolve({ id: otherId, revision: 1 })
    await writing
    expect(api.push).not.toHaveBeenCalled()
    expect(vm.dialog).toBe(false)
  })

  it('restores the current draft after confirmation and reloads both metadata sides', async () => {
    const vm = await render()
    vm.setField('description', 'Unsaved edit')
    await vm.restoreVersion(publishedVersion())
    expect(api.restoreFlowVersion).not.toHaveBeenCalled()
    api.confirm.mockResolvedValueOnce('confirm')
    const accepted = savedFlow({ revision: 4 })
    const latest = savedFlow({ revision: 5, description: 'Concurrent current draft' })
    latest.definition.nodes[0].config.dataSourceId = 2
    latest.definition.nodes[0].config.schema = 'catalog_b'
    api.restoreFlowVersion.mockResolvedValue(accepted)
    api.getFlow.mockResolvedValue(latest)
    await vm.restoreVersion(publishedVersion())
    await flushPromises()
    expect(api.restoreFlowVersion).toHaveBeenCalledWith(flowId, versionId, { expectedRevision: 3 }, expect.any(String))
    expect(vm.form.description).toBe('Concurrent current draft')
    expect(vm.flow.revision).toBe(5)
    expect(vm.metadata.source.schemas).toEqual(['catalog_b'])
    expect(vm.metadata.source.loading).toBe(false)
    expect(vm.metadata.sink.loading).toBe(false)
    expect(vm.dirty).toBe(false)
  })

  it('invalidates metadata from before a restore even when the new endpoint matches it', async () => {
    const vm = await render()
    const oldColumns = deferred()
    api.getSourceColumns.mockReturnValueOnce(oldColumns.promise)
    const oldLoad = vm.loadMetadata('source')
    await flushPromises()
    expect(vm.metadata.source.loading).toBe(true)
    api.confirm.mockResolvedValue('confirm')
    api.restoreFlowVersion.mockResolvedValue(savedFlow({ revision: 4 }))
    api.getFlow.mockResolvedValue(savedFlow({ revision: 4 }))
    await vm.restoreVersion(publishedVersion())
    await flushPromises()
    oldColumns.resolve([{ columnName: 'stale', primaryKey: false }])
    await oldLoad
    expect(vm.metadata.source.columns).toEqual(columns)
    expect(vm.metadata.source.loading).toBe(false)
  })

  it('retains the accepted restore operation if the current draft GET fails and replays its key', async () => {
    const vm = await render()
    api.confirm.mockResolvedValue('confirm')
    api.restoreFlowVersion.mockResolvedValue(savedFlow({ revision: 4 }))
    api.getFlow.mockRejectedValueOnce(new Error('GET lost')).mockResolvedValueOnce(savedFlow({ revision: 6 }))
    await vm.restoreVersion(publishedVersion())
    const first = api.restoreFlowVersion.mock.calls[0]
    expect(vm.pendingOperation.kind).toBe('restore')
    expect(vm.flow.revision).toBe(3)
    await vm.retryPending()
    expect(api.restoreFlowVersion.mock.calls[1]).toEqual(first)
    expect(vm.flow.revision).toBe(6)
    expect(vm.pendingOperation).toBeNull()
  })

  it('blocks foreign versions and viewer restore, and ignores an expired-session acceptance', async () => {
    const vm = await render()
    api.confirm.mockResolvedValue('confirm')
    await vm.restoreVersion(publishedVersion({ flowId: otherId }))
    expect(api.confirm).not.toHaveBeenCalled()
    const accepted = deferred()
    api.restoreFlowVersion.mockReturnValue(accepted.promise)
    const pending = vm.restoreVersion(publishedVersion())
    await flushPromises()
    api.user.sessionRevision += 2
    await nextTick()
    accepted.resolve(savedFlow({ revision: 4 }))
    await pending
    expect(api.getFlow).toHaveBeenCalledTimes(2)
    expect(vm.pendingOperation).toBeNull()
    api.user.canOperate = false
    api.user.userRole = 'VIEWER'
    await nextTick()
    await vm.restoreVersion(publishedVersion())
    expect(api.restoreFlowVersion).toHaveBeenCalledTimes(1)
  })
})

describe('advanced chain designer', () => {
  function advancedFlow() {
    const flow = savedChainFlow()
    const source = flow.definition.nodes[0]
    source.config.fields.push({ name: 'day', type: 'DATE', nullable: true }, { name: 'clock', type: 'TIME', nullable: true, fractionalSecondPrecision: 3 })
    flow.definition.nodes[1].config.mappings.push({ source: 'label', target: 'title' }, { source: 'day', target: 'day' }, { source: 'clock', target: 'clock' })
    return flow
  }

  it('edits TEXT parameters including spaces and zero, clears parameters on action changes and saves them', async () => {
    api.getFlow.mockResolvedValue(advancedFlow())
    const vm = await render()
    vm.addChainStep('TEXT')
    vm.addStringField(2)
    vm.updateStringField(2, 0, 'action', 'REPLACE')
    expect(vm.chainDraftError).toBe(zh.jobs.chain.textInvalid)
    vm.updateTextParameter(2, 0, 'search', ' ')
    vm.updateTextParameter(2, 0, 'replacement', '')
    expect(vm.chainDraftError).toBe('')
    vm.updateStringField(2, 0, 'action', 'SUBSTRING')
    expect(vm.form.chain.steps[2].config.fields).toEqual([{ name: 'title', action: 'SUBSTRING', start: 0, length: 0 }])
    vm.updateTextParameter(2, 0, 'length', 2)
    vm.updateTextParameter(2, 0, 'start', -1)
    expect(vm.form.chain.steps[2].config.fields[0].start).toBe(0)
    await vm.saveDraft()
    expect(api.saveFlowDraft.mock.calls[0][1].definition.nodes.at(-2).config.fields[0]).toEqual({ name: 'title', action: 'SUBSTRING', start: 0, length: 2 })
  })

  it('edits typed DATE rules, preserves ADD zero and changes to valid units when switching fields', async () => {
    api.getFlow.mockResolvedValue(advancedFlow())
    const vm = await render()
    vm.addChainStep('DATE')
    vm.addDateField(2)
    expect(vm.form.chain.steps[2].config.fields).toEqual([{ name: 'day', action: 'ADD', unit: 'YEARS', amount: 0 }])
    vm.updateDateField(2, 0, 'unit', 'SECONDS')
    expect(vm.form.chain.steps[2].config.fields[0].unit).toBe('YEARS')
    vm.updateDateField(2, 0, 'name', 'clock')
    expect(vm.form.chain.steps[2].config.fields[0].unit).toBe('HOURS')
    vm.updateDateField(2, 0, 'action', 'TRUNCATE')
    expect(vm.form.chain.steps[2].config.fields[0]).not.toHaveProperty('amount')
    vm.updateDateField(2, 0, 'action', 'ADD')
    expect(vm.form.chain.steps[2].config.fields[0].amount).toBe(0)
    expect(vm.chainDraftError).toBe('')
    await vm.saveDraft()
    expect(api.saveFlowDraft.mock.calls[0][1].definition.nodes.at(-2).kind).toBe('DATE')
  })

  it('keeps ASSERT predicate values typed and retains advanced nodes across endpoint edits', async () => {
    api.getFlow.mockResolvedValue(advancedFlow())
    const vm = await render()
    vm.addChainStep('ASSERT')
    vm.updateChainPredicate(2, 'field', 'order_id')
    vm.updateChainPredicate(2, 'op', 'GT')
    vm.updateChainPredicate(2, 'value', '0')
    expect(vm.form.chain.steps[2].config.predicate).toEqual({ op: 'GT', field: 'order_id', value: 0 })
    vm.toggleChain(false)
    expect(vm.form.chain.enabled).toBe(true)
    await vm.saveDraft()
    expect(api.saveFlowDraft.mock.calls[0][1].definition.nodes.at(-2).kind).toBe('ASSERT')
  })

  it('edits ASSERT quality actions and exact optional limits without losing zero or invalid input', async () => {
    api.getFlow.mockResolvedValue(advancedFlow())
    const vm = await render()
    vm.addChainStep('ASSERT')
    vm.updateChainPredicate(2, 'field', 'order_id')
    expect(vm.form.chain.steps[2].config).not.toHaveProperty('quality')
    vm.updateAssertionAction(2, 'DROP')
    vm.updateQualityLimit(2, 'maxFailures', '9223372036854775807')
    vm.updateQualityLimit(2, 'maxFailureRatioBps', '0')
    expect(vm.chainDraftError).toBe('')
    expect(vm.qualityLimitText(2, 'maxFailureRatioBps')).toBe('0')
    await vm.saveDraft()
    expect(stringifyEtlJson(api.saveFlowDraft.mock.calls[0][1])).toContain('"maxFailures":9223372036854775807')
    expect(api.saveFlowDraft.mock.calls[0][1].definition.nodes.at(-2).config.quality.maxFailureRatioBps).toBe(0)
    vm.updateQualityLimit(2, 'maxFailureRatioBps', '25.01')
    expect(vm.form.chain.steps[2].config.quality.maxFailureRatioBps).toBe(2501)
    vm.updateQualityLimit(2, 'maxFailureRatioBps', '100.01')
    expect(vm.chainDraftError).toBe(zh.jobs.chain.qualityInvalid)
    await vm.saveDraft()
    expect(api.saveFlowDraft).toHaveBeenCalledTimes(1)
    vm.updateQualityLimit(2, 'maxFailureRatioBps', '')
    expect(vm.form.chain.steps[2].config.quality).not.toHaveProperty('maxFailureRatioBps')
    vm.updateQualityLimit(2, 'maxFailures', '0')
    expect(vm.form.chain.steps[2].config.quality.maxFailures).toBe(0)
    vm.updateAssertionAction(2, 'WARN')
    expect(vm.form.chain.steps[2].config.quality.maxFailures).toBe(0)
    vm.updateAssertionAction(2, 'STRICT')
    expect(vm.form.chain.steps[2].config).not.toHaveProperty('quality')
    expect(vm.chainDraftError).toBe('')
  })

  it.each(['zh-CN', 'en-US'])('renders accessible quality controls in %s and blocks invalid limits', async locale => {
    const messages = locale === 'en-US' ? en : zh
    api.getFlow.mockResolvedValue(advancedFlow())
    const vm = await render(FlowDesigner, { realWidgets: true, locale })
    vm.addChainStep('ASSERT')
    vm.updateChainPredicate(2, 'field', 'order_id')
    await nextTick()
    await configureStage(`chain:${vm.form.chain.steps[2].id}`)
    const select = wrapper.get('[data-testid="chain-quality-action-2"]')
    expect(select.isVisible()).toBe(true)
    expect(select.text()).toContain(messages.jobs.chain.qualityActions.STRICT)
    await select.get('.el-select__wrapper').trigger('click')
    await flushPromises()
    const input = select.get('input')
    expect(input.attributes('aria-label')).toBe(messages.jobs.chain.qualityAction)
    const options = [...document.getElementById(input.attributes('aria-controls')).querySelectorAll('[role="option"]')]
    expect(options.map(option => option.textContent.trim())).toEqual(['STRICT', 'WARN', 'DROP'].map(action => messages.jobs.chain.qualityActions[action]))
    options.find(option => option.textContent.trim() === messages.jobs.chain.qualityActions.DROP).click()
    await flushPromises()
    const count = wrapper.get('[data-testid="chain-quality-count-2"]')
    const ratio = wrapper.get('[data-testid="chain-quality-ratio-2"]')
    expect(count.element.tagName).toBe('INPUT')
    expect(ratio.element.tagName).toBe('INPUT')
    expect(document.querySelector(`label[for="${count.attributes('id')}"]`).textContent).toContain(messages.jobs.chain.qualityMaxFailures)
    expect(count.element.value).toBe('')
    await count.setValue('9223372036854775807')
    await ratio.setValue('0')
    expect(vm.chainDraftError).toBe('')
    await ratio.setValue('25.')
    expect(ratio.element.value).toBe('25.')
    await ratio.setValue('25.0')
    expect(ratio.element.value).toBe('25.0')
    await ratio.setValue('25.01')
    expect(ratio.element.value).toBe('25.01')
    expect(vm.form.chain.steps[2].config.quality.maxFailureRatioBps).toBe(2501)
    await ratio.setValue('0.001')
    expect(ratio.element.value).toBe('0.001')
    expect(ratio.attributes('aria-invalid')).toBe('true')
    expect(document.getElementById(ratio.attributes('aria-describedby')).textContent).toBe(messages.jobs.chain.qualityInvalid)
    await closeNodeDialog()
    expect(wrapper.get('[data-testid="save-flow"]').element.disabled).toBe(true)
    expect(wrapper.get('.linear-issue').text()).toContain(messages.jobs.chain.qualityInvalid)
    await wrapper.get('[data-testid="linear-fix-issue"]').trigger('click')
    expect(ratio.isVisible()).toBe(true)
    expect(ratio.element.value).toBe('0.001')
    await ratio.setValue('100')
    expect(vm.form.chain.steps[2].config.quality.maxFailureRatioBps).toBe(10000)
    await count.setValue('9223372036854775808')
    expect(count.element.value).toBe('9223372036854775808')
    expect(vm.chainDraftError).toBe(messages.jobs.chain.qualityInvalid)
    await count.setValue('0')
    await ratio.setValue('')
    await closeNodeDialog()
    await wrapper.get('[data-testid="save-flow"]').trigger('click')
    await flushPromises()
    expect(api.saveFlowDraft.mock.calls[0][1].definition.nodes.at(-2).config.quality).toEqual({ action: 'DROP', maxFailures: 0 })
  })

  it('keeps quality read-only for viewers and does not normalize unsupported saved policies', async () => {
    const flow = advancedFlow()
    flow.definition.nodes[2].kind = 'ASSERT'
    flow.definition.nodes[2].config.quality = { action: 'WARN', maxFailures: 0 }
    api.getFlow.mockResolvedValue(flow)
    const vm = await render(FlowDesigner, { viewer: true })
    const original = cloneJson(vm.form.chain)
    vm.updateAssertionAction(1, 'DROP')
    vm.updateQualityLimit(1, 'maxFailures', '1')
    expect(vm.form.chain).toEqual(original)
    wrapper.unmount()
    flow.definition.nodes[2].config.quality = { action: 'REJECT' }
    api.getFlow.mockResolvedValue(flow)
    const unsupported = await render()
    expect(unsupported.supported).toBe(false)
    expect(unsupported.activeTab).toBe('definition')
    await unsupported.saveDraft()
    expect(api.saveFlowDraft).not.toHaveBeenCalled()
    expect(flow.definition.nodes[2].config.quality).toEqual({ action: 'REJECT' })
  })

  it.each(['FILE_SOURCE', 'HTTP_SOURCE'])('protects quality controls edited in a saved %s chain with an invalid field binding', async sourceKind => {
    const flow = savedChainFlow()
    if (sourceKind === 'HTTP_SOURCE') flow.definition.nodes[0] = cloneJson(savedHttpFlow().definition.nodes[0])
    flow.definition.nodes[2] = { id: 'number_step', kind: 'NUMBER', config: { fields: [{ name: 'missing', action: 'ABS', roundingMode: 'UNNECESSARY' }] } }
    flow.definition.edges[1].target = 'number_step'
    flow.definition.edges[2].source = 'number_step'
    flow.definition.edges[2].target = 'quality_guard'
    flow.definition.nodes.splice(3, 0, { id: 'quality_guard', kind: 'ASSERT', config: { predicate: { op: 'IS_NOT_NULL', field: 'order_id' }, quality: { action: 'WARN', maxFailures: 0 } } })
    flow.definition.edges.push({ id: 'quality_to_sink', source: 'quality_guard', sourcePort: 'out', target: 'sink', targetPort: 'in' })
    api.getFlow.mockResolvedValue(flow)
    const vm = await render()
    expect(vm.supported).toBe(true)
    expect(vm.draftBody).toBeNull()
    expect(vm.dirty).toBe(false)
    for (const [key, text] of [['maxFailures', '1'], ['maxFailures', '9223372036854775808'], ['maxFailureRatioBps', '100.01']]) {
      vm.updateQualityLimit(2, key, text)
      expect(vm.qualityLimitText(2, key)).toBe(text)
      expect(vm.dirty).toBe(true)
      expect(await api.leave()).toBe(false)
      const event = new Event('beforeunload', { cancelable: true })
      window.dispatchEvent(event)
      expect(event.defaultPrevented).toBe(true)
      await vm.saveDraft(); await vm.preflight(); await vm.publish()
      expect(api.saveFlowDraft).not.toHaveBeenCalled()
      expect(api.validateFlow).not.toHaveBeenCalled()
      expect(api.publishFlow).not.toHaveBeenCalled()
      vm.updateQualityLimit(2, 'maxFailures', '0')
      vm.updateQualityLimit(2, 'maxFailureRatioBps', '')
      expect(vm.dirty).toBe(false)
    }
  })

  it('keeps quality controls and their labels visible after a responsive reflow and on keyboard focus', async () => {
    const observers = []
    vi.stubGlobal('ResizeObserver', class {
      constructor(callback) { this.callback = callback; this.targets = []; this.disconnect = vi.fn(); observers.push(this) }
      observe(element) { this.targets.push(element) }
      unobserve() {}
    })
    api.getFlow.mockResolvedValue(advancedFlow())
    const vm = await render(FlowDesigner, { realWidgets: true })
    vm.addChainStep('ASSERT')
    vm.updateChainPredicate(2, 'field', 'order_id')
    vm.updateAssertionAction(2, 'WARN')
    await nextTick()
    await configureStage(`chain:${vm.form.chain.steps[2].id}`)
    const page = wrapper.element
    page.classList.add('app-main')
    page.scrollBy = vi.fn()
    const main = wrapper.get('.node-config-content').element
    const geometry = (top, bottom) => ({ top, bottom, left: 27, right: 348, width: 321, height: bottom - top })
    page.getBoundingClientRect = () => geometry(52, 640)
    wrapper.get('.designer-heading').element.getBoundingClientRect = () => geometry(52, 239)
    main.getBoundingClientRect = () => geometry(239, 640)
    main.scrollBy = vi.fn()
    const ratio = wrapper.get('[data-testid="chain-quality-ratio-2"]').element
    const label = main.querySelector(`label[for="${ratio.id}"]`)
    ratio.getBoundingClientRect = () => geometry(259.515625, 289.515625)
    label.getBoundingClientRect = () => geometry(228.515625, 250.515625)
    const reflow = () => observers.filter(observer => observer.targets.some(element => element.matches('.quality-limits, .node-config-content'))).forEach(observer => observer.callback([]))
    reflow()
    expect(main.scrollBy).toHaveBeenCalledWith({ top: -12, behavior: 'instant' })
    main.scrollBy.mockClear()
    ratio.focus()
    expect(main.scrollBy).toHaveBeenCalledWith({ top: -12, behavior: 'instant' })
    main.scrollBy.mockClear()
    const count = wrapper.get('[data-testid="chain-quality-count-2"]').element
    const countLabel = main.querySelector(`label[for="${count.id}"]`)
    count.getBoundingClientRect = () => geometry(140, 170)
    countLabel.getBoundingClientRect = () => geometry(109, 131)
    label.getBoundingClientRect = () => geometry(250, 272)
    reflow()
    expect(main.scrollBy).not.toHaveBeenCalled()
    count.focus()
    expect(main.scrollBy).toHaveBeenCalledWith({ top: -131, behavior: 'instant' })
    main.scrollBy.mockClear()
    ratio.getBoundingClientRect = () => geometry(-50, -20)
    count.blur()
    reflow()
    expect(main.scrollBy).not.toHaveBeenCalled()
    expect(page.scrollBy).not.toHaveBeenCalled()
    const qualityObserver = observers.find(observer => observer.targets.some(element => element.matches('.quality-limits')))
    expect(qualityObserver.targets).toContain(main)
    wrapper.unmount(); wrapper = null
    expect(qualityObserver.disconnect).toHaveBeenCalledOnce()
  })

  it.each(['FILTER', 'ASSERT'])('resets the visible %s predicate when the selected field changes type', async kind => {
    api.getFlow.mockResolvedValue(advancedFlow())
    const vm = await render()
    vm.addChainStep(kind)
    vm.updateChainPredicate(2, 'field', 'title')
    vm.updateChainPredicate(2, 'op', 'EQ')
    vm.updateChainPredicate(2, 'value', '0')
    vm.updateChainPredicate(2, 'field', 'order_id')
    expect(vm.form.chain.steps[2].config.predicate).toEqual({ op: 'IS_NOT_NULL', field: 'order_id' })
    vm.updateChainPredicate(2, 'op', 'GT')
    vm.updateChainPredicate(2, 'value', '0')
    expect(vm.form.chain.steps[2].config.predicate.value).toBe(0)
    vm.updateChainPredicate(2, 'field', 'title')
    expect(vm.form.chain.steps[2].config.predicate).toEqual({ op: 'IS_NOT_NULL', field: 'title' })
  })
})


describe('formal REJECT configuration and independent run panel wiring', () => {  function exactRejectFlow() {
    const result = savedFileOutputFlow()
    const [source, , , sink] = result.definition.nodes
    sink.config.format = 'NDJSON'
    result.definition = { protocolVersion: 2, nodes: [source, { id: 'quality_guard', kind: 'ASSERT', config: {
      predicate: { op: 'IS_NOT_NULL', field: 'record_id' }
    } }, sink], edges: [
      { id: 'source_guard', source: source.id, sourcePort: 'out', target: 'quality_guard', targetPort: 'in' },
      { id: 'guard_sink', source: 'quality_guard', sourcePort: 'out', target: sink.id, targetPort: 'in' }
    ] }
    return result
  }
  it.each(['zh-CN', 'en-US'])('offers REJECT only on the supported graph and preserves it when an endpoint becomes invalid (%s)', async locale => {
    const messages = locale === 'en-US' ? en : zh
    api.getFlow.mockResolvedValue(exactRejectFlow())
    const vm = await render(FlowDesigner, { realWidgets: true, locale })
    expect(vm.assertionActions(0)).toEqual(['STRICT', 'WARN', 'DROP', 'REJECT'])
    vm.updateAssertionAction(0, 'REJECT')
    vm.updateQualityLimit(0, 'maxFailures', '0')
    vm.updateQualityLimit(0, 'maxFailureRatioBps', '0')
    expect(vm.chainDraftError).toBe('')
    await vm.saveDraft()
    const saved = api.saveFlowDraft.mock.calls[0][1]
    expect(saved.definition.nodes[1].config.quality).toEqual({ action: 'REJECT', maxFailures: 0, maxFailureRatioBps: 0 })
    expect(saved.definition.nodes.map(node => node.kind)).toEqual(['FILE_SOURCE', 'ASSERT', 'FILE_SINK'])
    vm.form.fileSink.format = 'CSV'
    await nextTick()
    expect(vm.form.chain.steps[0].config.quality.action).toBe('REJECT')
    expect(vm.assertionActions(0)).toContain('REJECT')
    expect(vm.chainDraftError).toBe(messages.jobs.chain.rejectTopology)
    expect(wrapper.get('[data-testid="save-flow"]').element.disabled).toBe(true)
    expect(vm.canValidate).toBe(false)
    expect(vm.canPublish).toBe(false)
    await vm.saveDraft()
    expect(api.saveFlowDraft).toHaveBeenCalledTimes(1)
    vm.form.fileSink.format = 'NDJSON'
    expect(vm.chainDraftError).toBe('')
  })
  it.each(['zh-CN', 'en-US'])('JDBC REJECT template selects the dedicated graph and disables route conversion (%s)', async locale => {
    const messages = locale === 'en-US' ? en : zh
    const vm = await render(FlowDesigner, { fresh: true, realWidgets: true, locale })
    await wrapper.get('[data-testid="template-menu"]').trigger('click')
    await flushPromises()
    const item = [...document.querySelectorAll('.template-option strong')].find(el => el.textContent === messages.dfDesign.jdbcRejectTitle)
    expect(item).toBeDefined()
    item.click()
    await flushPromises()
    expect(vm.form.name).toBe(messages.dfDesign.jdbcRejectName)
    expect(vm.assertionActions(0)).toContain('REJECT')
    expect(vm.form.chain.steps[0].config.quality).toEqual({ action: 'REJECT' })
    expect(vm.chainDraftError).toBe('')
    await configureStage('chain:quality_guard')
    expect(wrapper.get('[id="chain:quality_guard-quality-help"]').text()).toBe(messages.dfDesign.jdbcRejectHint)
    expect(wrapper.get('[data-testid="convert-workflow-dag"]').element.disabled).toBe(true)
    vm.convertToWorkflowDag()
    expect(vm.form.dag.enabled).toBe(false)
    vm.form.sink.writeMode = 'UPSERT'
    await nextTick()
    expect(vm.chainDraftError).toBe(messages.dfDesign.jdbcRejectTopology)
    expect(wrapper.get('[data-testid="save-flow"]').element.disabled).toBe(true)
    await vm.saveDraft()
    expect(api.createFlow).not.toHaveBeenCalled()
    expect(vm.form.chain.steps[0].config.quality.action).toBe('REJECT')
    vm.form.sink.writeMode = 'INSERT'
    vm.form.sink.dataSourceId = 3
    vm.form.fileSource.assetId = assetId
    expect(vm.chainDraftError).toBe('')
    await vm.saveDraft()
    expect(api.createFlow).toHaveBeenCalledTimes(1)
    expect(api.createFlow.mock.calls[0][0].definition.nodes.map(node => node.kind)).toEqual(['FILE_SOURCE', 'ASSERT', 'JDBC_SINK'])
  })
  it('JDBC REJECT on an existing single assertion saves and reloads, then blocks incompatible source changes', async () => {
    const flow = exactRejectFlow()
    flow.definition.nodes[2] = savedChainFlow().definition.nodes[3]
    api.getFlow.mockResolvedValue(flow)
    const vm = await render()
    expect(vm.assertionActions(0)).toContain('REJECT')
    vm.updateAssertionAction(0, 'REJECT')
    await vm.saveDraft()
    const saved = api.saveFlowDraft.mock.calls[0][1]
    expect(saved.definition.nodes[1].config.quality).toEqual({ action: 'REJECT' })
    expect(saved.definition.nodes[2].config.writeMode).toBe('INSERT')
    vm.changeSourceKind('JDBC_SOURCE')
    expect(vm.chainDraftError).toBe(zh.dfDesign.jdbcRejectTopology)
    expect(vm.canValidate).toBe(false)
    expect(vm.canPublish).toBe(false)
    vm.updateAssertionAction(0, 'WARN')
    expect(vm.assertionActions(0)).not.toContain('REJECT')
  })
  it('does not offer or silently select REJECT on a general transform chain', async () => {
    api.getFlow.mockResolvedValue(savedChainFlow())
    const vm = await render()
    vm.addChainStep('ASSERT')
    expect(vm.assertionActions(2)).toEqual(['STRICT', 'WARN', 'DROP'])
    vm.updateAssertionAction(2, 'REJECT')
    expect(vm.form.chain.steps[2].config).not.toHaveProperty('quality')
  })
  it.each(['FAILED', 'CANCELLED', 'UNKNOWN', 'COMMIT_OUTCOME_UNKNOWN', 'SUCCEEDED'])('mounts the independent role outside the PRIMARY success gate for %s', async status => {
    const run = artifactRun({ status })
    const vm = await render()
    vm.activeTab = 'runs'
    vm.details.runs = run
    await nextTick()
    const panel = wrapper.findComponent({ name: 'RunRejectArtifact' })
    expect(panel.exists()).toBe(true)
    expect(panel.props('run')).toEqual(run)
    expect(panel.props('flowId')).toBe(flowId)
    expect(panel.props('active')).toBe(true)
    expect(wrapper.find('[data-testid="load-run-artifacts"]').exists()).toBe(status === 'SUCCEEDED')
    vm.activeTab = 'design'
    await nextTick()
    expect(panel.props('active')).toBe(false)
    expect(vm.artifactRecords).toEqual([])
  })
})

describe('stateful operator configuration', () => {
  /** A FILE_SOURCE → MAP → JDBC_SINK chain: the only topology that accepts SORT/DEDUP/GROUP_BY. */
  function statefulFlow() {
    const flow = savedChainFlow()
    flow.definition.nodes[0].config.fields.push({ name: 'amount', type: 'DECIMAL', nullable: true, precision: 20, scale: 4 })
    flow.definition.nodes[1].config.mappings.push({ source: 'amount', target: 'total' }, { source: 'label', target: 'title' })
    return flow
  }
  const lastStep = vm => vm.form.chain.steps.at(-1)

  it('adds each of the three steps, edits a value and saves the exact config', async () => {
    api.getFlow.mockResolvedValue(statefulFlow())
    const vm = await render()
    expect(vm.allowedChainStepKinds).toEqual(expect.arrayContaining(['SORT', 'DEDUP', 'GROUP_BY']))

    vm.addChainStep('SORT')
    let index = vm.form.chain.steps.length - 1
    const sortId = lastStep(vm).id
    vm.updateSortKey(index, 0, 'direction', 'DESC')
    vm.addSortKey(index)
    vm.updateSortKey(index, 1, 'field', 'title')
    expect(vm.chainDraftError).toBe('')

    vm.addChainStep('DEDUP')
    index = vm.form.chain.steps.length - 1
    const dedupId = lastStep(vm).id
    vm.addDedupKey(index)
    vm.updateDedupKey(index, 1, 'total')
    vm.updateStatefulBudget(index, 'maxRows', 42)

    vm.addChainStep('GROUP_BY')
    index = vm.form.chain.steps.length - 1
    const groupId = lastStep(vm).id
    vm.addGroupByField(index)
    vm.updateGroupByField(index, 0, 'title')
    vm.addAggregate(index)
    vm.updateAggregate(index, 1, 'function', 'SUM')
    vm.updateAggregate(index, 1, 'field', 'total')
    expect(vm.chainDraftError).toBe('')

    await vm.saveDraft()
    expect(api.saveFlowDraft).toHaveBeenCalledTimes(1)
    const body = api.saveFlowDraft.mock.calls[0][1]
    expect(body.definition.nodes.map(node => node.kind)).toEqual(['FILE_SOURCE', 'MAP', 'FILTER', 'SORT', 'DEDUP', 'GROUP_BY', 'JDBC_SINK'])
    const node = id => body.definition.nodes.find(item => item.id === id)
    expect(node(sortId)).toEqual({ id: sortId, kind: 'SORT', config: {
      keys: [{ field: 'order_id', direction: 'DESC', nulls: 'LAST' }, { field: 'title', direction: 'ASC', nulls: 'LAST' }],
      maxRows: 10000, maxBufferBytes: 8388608
    } })
    expect(node(dedupId)).toEqual({ id: dedupId, kind: 'DEDUP', config: {
      keys: ['order_id', 'total'], keep: 'FIRST', maxRows: 42, maxBufferBytes: 8388608
    } })
    expect(node(groupId)).toEqual({ id: groupId, kind: 'GROUP_BY', config: {
      groupBy: ['title'], aggregates: [{ name: 'row_count', function: 'COUNT' }, { name: 'row_count_2', function: 'SUM', field: 'total' }],
      maxGroups: 10000, maxStateBytes: 8388608
    } })
  })

  it.each([
    ['SORT', config => { config.keys[0].field = '' }],
    ['DEDUP', config => { config.keep = 'LAST' }],
    ['GROUP_BY', config => { config.aggregates[0] = { name: 'total', function: 'SUM', field: 'title' } }]
  ])('blocks save, preflight and publish for an invalid %s config', async (kind, mutate) => {
    api.getFlow.mockResolvedValue(statefulFlow())
    const vm = await render()
    vm.addChainStep(kind)
    mutate(lastStep(vm).config)
    expect(vm.chainDraftError).not.toBe('')
    await vm.saveDraft(); await vm.preflight(); await vm.publish()
    expect(api.saveFlowDraft).not.toHaveBeenCalled()
    expect(api.validateFlow).not.toHaveBeenCalled()
    expect(api.publishFlow).not.toHaveBeenCalled()
  })

  it('does not offer the stateful kinds for a file sink', async () => {
    api.getFlow.mockResolvedValue(savedChainFlow())
    const vm = await render()
    vm.changeSinkKind('FILE_SINK')
    expect(vm.allowedChainStepKinds).not.toEqual(expect.arrayContaining(['SORT', 'DEDUP', 'GROUP_BY']))
    vm.addChainStep('SORT')
    expect(vm.form.chain.steps.map(step => step.kind)).toEqual(['MAP', 'FILTER'])
  })

  it('reads a saved stateful chain back into editable steps', async () => {
    const flow = statefulFlow()
    const sink = flow.definition.nodes.at(-1)
    flow.definition.nodes.splice(-1, 0,
      { id: 'sort_step', kind: 'SORT', config: { keys: [{ field: 'order_id', direction: 'ASC', nulls: 'LAST' }], maxRows: 10, maxBufferBytes: 1024 } },
      { id: 'group_step', kind: 'GROUP_BY', config: { groupBy: ['title'], aggregates: [{ name: 'cnt', function: 'COUNT' }], maxGroups: 5, maxStateBytes: 2048 } })
    flow.definition.edges = [
      { id: 'edge_1', source: 'source', sourcePort: 'out', target: 'map_first', targetPort: 'in' },
      { id: 'edge_2', source: 'map_first', sourcePort: 'out', target: 'filter_second', targetPort: 'in' },
      { id: 'edge_3', source: 'filter_second', sourcePort: 'out', target: 'sort_step', targetPort: 'in' },
      { id: 'edge_4', source: 'sort_step', sourcePort: 'out', target: 'group_step', targetPort: 'in' },
      { id: 'edge_5', source: 'group_step', sourcePort: 'out', target: sink.id, targetPort: 'in' }
    ]
    api.getFlow.mockResolvedValue(flow)
    const vm = await render()
    expect(vm.supported).toBe(true)
    expect(vm.form.chain.steps.map(step => step.kind)).toEqual(['MAP', 'FILTER', 'SORT', 'GROUP_BY'])
    expect(vm.chainDraftError).toBe('')
    expect(vm.chainOutputFields.map(field => field.name)).toEqual(['title', 'cnt'])
  })
})
describe('deployment environment binding', () => {
  const bindingEntry = (overrides = {}) => ({ nodeId: 'sink', kind: 'JDBC_SINK', mode: 'ID', connectionId: 3,
    configurationHash: 'a'.repeat(64), tableIdentity: 'b'.repeat(64), serverIdentity: 'c'.repeat(64), ...overrides })
  const binding = (overrides = {}) => ({ schemaVersion: 1,
    environment: { code: 'dev', name: 'Development', resolution: 'DATA_SOURCE_NAME' },
    entries: [bindingEntry()], ...overrides })

  it('shows the deployment badge and sends the environment code on preflight and publish', async () => {
    api.validateFlow.mockResolvedValue({ valid: true, draftRevision: 3, protocolVersion: 1, plan: {},
      environment: { code: 'dev', name: 'Development', resolution: 'DATA_SOURCE_NAME' },
      binding: binding(), bindingHash: 'd'.repeat(64) })
    const vm = await render(FlowDesigner, { realWidgets: true })
    expect(wrapper.get('[data-testid="current-environment"]').text()).toContain('Development (dev)')
    await vm.preflight()
    expect(api.validateFlow).toHaveBeenCalledWith(flowId, 3, 'dev')
    await nextTick()
    expect(wrapper.get('[data-testid="preflight-environment"]').text()).toContain('Development (dev)')
    const card = wrapper.get('[data-testid="preflight-binding"]')
    expect(card.text()).toContain('sink')
    expect(card.text()).toContain('ID')
    expect(card.text()).toContain('3')
    expect(card.text()).toContain('aaaaaaaaaaaa')
    expect(card.text()).toContain('bbbbbbbbbbbb')
    await vm.publish()
    expect(api.publishFlow).toHaveBeenCalledWith(flowId, { expectedRevision: 3, environmentCode: 'dev' }, expect.any(String))
  })

  it('keeps the editor usable but blocks publishing when the deployment identity is unavailable', async () => {
    api.getEtlEnvironment.mockRejectedValue(httpFailure(503, 'environment unavailable'))
    const vm = await render(FlowDesigner, { realWidgets: true })
    expect(vm.loaded).toBe(true)
    expect(vm.environment).toBeNull()
    expect(wrapper.get('[data-testid="current-environment"]').text()).toContain(zh.jobs.environment.unknown)
    expect(wrapper.get('[data-testid="environment-error"]').text()).toContain('environment unavailable')
    await vm.preflight()
    expect(vm.validation).not.toBeNull()
    expect(vm.canPublish).toBe(false)
    await vm.publish()
    expect(api.publishFlow).not.toHaveBeenCalled()
  })

  it('reports a missing reference and never fabricates a resolved id', async () => {
    api.resolveEtlDataSource.mockRejectedValueOnce(httpFailure(422, 'ETL_ENVIRONMENT_BINDING_MISSING'))
    const vm = await render()
    vm.changeBindingMode('source', 'REF')
    vm.setBindingRef('source', 'missing-source')
    await vm.resolveDataSource('source')
    expect(api.resolveEtlDataSource).toHaveBeenCalledWith('missing-source')
    expect(vm.resolveErrors.source).toContain('ETL_ENVIRONMENT_BINDING_MISSING')
    expect(vm.resolvedDataSources.source).toBeNull()
    expect(vm.metadata.source.columns).toEqual([])
    expect(vm.draftBody.definition.nodes[0].config).toEqual({ dataSourceRef: 'missing-source', schema: '', table: '', whereCondition: '' })
    expect(vm.draftBody.definition.nodes[0].config).not.toHaveProperty('dataSourceId')
    expect(api.resolveEtlDataSource).toHaveBeenCalledTimes(1)
  })

  it('resolves a REF to a local id and reuses the existing metadata endpoints', async () => {
    const vm = await render()
    const schemaCalls = api.getSourceSchemas.mock.calls.length
    vm.changeBindingMode('source', 'REF')
    vm.setBindingRef('source', ' prod-main ')
    await vm.resolveDataSource('source')
    expect(api.resolveEtlDataSource).toHaveBeenCalledWith('prod-main')
    expect(vm.resolvedDataSources.source).toEqual({ id: 9, name: 'prod-main', dbType: 'POSTGRESQL' })
    await flushPromises()
    expect(api.getSourceSchemas.mock.calls.slice(schemaCalls).some(call => call[0] === 9)).toBe(true)
    expect(vm.form.source.dataSourceId).toBeNull()
    expect(vm.form.source.dataSourceRef).toBe(' prod-main ')
    expect(vm.draftBody.definition.nodes[0].config.dataSourceRef).toBe('prod-main')
    expect(vm.draftBody.definition.nodes[0].config).not.toHaveProperty('dataSourceId')
    expect(vm.metadata.source.schemas).toContain('mysql_catalog')
  })

  it('clears the opposite binding on every mode switch so id and ref are never submitted together', async () => {
    const vm = await render()
    expect(vm.form.source.bindingMode).toBe('ID')
    expect(vm.form.source.dataSourceId).toBe(1)
    vm.changeBindingMode('source', 'REF')
    expect(vm.form.source.dataSourceId).toBeNull()
    expect(vm.form.source.dataSourceRef).toBe('')
    vm.setBindingRef('source', 'prod-main')
    expect(vm.draftBody.definition.nodes[0].config).toEqual({ dataSourceRef: 'prod-main', schema: '', table: '', whereCondition: '' })
    vm.changeBindingMode('source', 'ID')
    expect(vm.form.source.dataSourceRef).toBe('')
    expect(vm.draftBody.definition.nodes[0].config).not.toHaveProperty('dataSourceRef')
    expect(vm.draftBody.definition.nodes[0].config.dataSourceId).toBeNull()
    vm.changeBindingMode('sink', 'REF')
    vm.setBindingRef('sink', 'prod-target')
    expect(vm.draftBody.definition.nodes[2].config.dataSourceRef).toBe('prod-target')
    expect(vm.draftBody.definition.nodes[2].config).not.toHaveProperty('dataSourceId')
    expect(vm.form.sink.dataSourceId).toBeNull()
  })

  it('revalidates a frozen version in the current environment and surfaces identity drift without changing it', async () => {
    const stored = binding()
    const current = binding({ entries: [bindingEntry({ mode: 'REF', ref: 'prod-target', connectionId: 42,
      configurationHash: '1'.repeat(64), tableIdentity: '2'.repeat(64) })] })
    api.getFlowVersion.mockResolvedValue({ ...publishedVersion(), environmentCode: 'dev', bindingsHash: '3'.repeat(64),
      binding: stored, snapshot: { definition: savedFlow().definition } })
    api.validateFlowVersion.mockResolvedValue({ valid: true, versionId, versionNo: 1, draftRevision: 3,
      protocolVersion: 1, capabilityVersion: 'jdbc-chain-v1', plan: {},
      environment: { code: 'dev', name: 'Development', resolution: 'DATA_SOURCE_NAME' },
      binding: current, bindingHash: '4'.repeat(64), storedBinding: stored, storedBindingsHash: '3'.repeat(64),
      matchesStoredBinding: false })
    const vm = await render(FlowDesigner, { realWidgets: true })
    await vm.loadDetail('versions', versionId)
    await nextTick()
    expect(wrapper.get('[data-testid="version-binding"]').text()).toContain('sink')
    await wrapper.get('[data-testid="revalidate-version"]').trigger('click')
    await flushPromises()
    expect(api.validateFlowVersion).toHaveBeenCalledWith(flowId, versionId, 'dev')
    expect(vm.versionRevalidation.result.matchesStoredBinding).toBe(false)
    expect(wrapper.get('[data-testid="binding-drift"]').text()).toContain('身份漂移')
    expect(wrapper.get('[data-testid="revalidated-binding"]').text()).toContain('42')
    expect(wrapper.get('[data-testid="revalidated-binding"]').text()).toContain('prod-target')
    expect(wrapper.get('[data-testid="stored-binding"]').text()).toContain('3')
    expect(vm.details.versions.binding).toEqual(stored)
  })

  it('shows a historical note instead of a fabricated binding for an old version', async () => {
    const vm = await render(FlowDesigner, { realWidgets: true })
    await vm.loadDetail('versions', versionId)
    await nextTick()
    expect(wrapper.get('[data-testid="version-binding-historical"]').text()).toBe(zh.jobs.binding.historical)
    expect(wrapper.find('[data-testid="version-binding"]').exists()).toBe(false)
  })

  it('exposes the mode selectors and the reference input with their contract test ids', async () => {
    const vm = await render(FlowDesigner, { realWidgets: true })
    expect(wrapper.find('[data-testid="source-binding-mode"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="sink-binding-mode"]').exists()).toBe(true)
    vm.changeBindingMode('source', 'REF')
    await nextTick()
    expect(wrapper.find('[data-testid="source-data-source-ref"]').exists()).toBe(true)
    const refControl = wrapper.get('[data-testid="source-data-source-ref"]')
    const refInput = refControl.element.matches('input, textarea') ? refControl : refControl.get('input')
    await refInput.setValue('prod-main')
    expect(vm.form.source.dataSourceRef).toBe('prod-main')
    expect(vm.form.source.dataSourceId).toBeNull()
  })

  it('wraps every binding table in a scroll container with no fixed pixel width for 390px', () => {
    const source = readFileSync(path.resolve(process.cwd(), 'src/views/jobs/FlowDesigner.vue'), 'utf8')
    const style = source.slice(source.indexOf('<style scoped>'))
    expect(style).toContain('.jobs-table-scroll { overflow-x: auto; min-width: 0; }')
    expect(source).toContain('<div v-if="validation.result.binding" class="jobs-table-scroll" role="region"')
    expect(source).toContain('<div v-if="details.versions.binding" class="jobs-table-scroll" role="region"')
    expect(source).toContain('<div class="jobs-table-scroll" role="region" :aria-label="t(\'jobs.binding.current\')" tabindex="0" data-testid="revalidated-binding">')
    for (const line of style.split('\n').filter(item => item.includes('binding'))) {
      expect(line).not.toMatch(/(?:^|[^-])width:\s*\d+px/)
      expect(line).not.toMatch(/min-width:\s*\d+px/)
    }
  })
})

describe('flow release records', () => {
  const releaseOneId = '9b9a1a1b-6a52-4e4d-9f27-1a5c1f6f6c01'
  const releaseTwoId = '9b9a1a1b-6a52-4e4d-9f27-1a5c1f6f6c02'
  const releaseRow = (overrides = {}) => ({
    id: releaseOneId,
    flowId,
    releaseNo: 1,
    versionId,
    versionNo: 1,
    snapshotHash: 'a'.repeat(64),
    definitionHash: 'b'.repeat(64),
    protocolVersion: 1,
    sourceKind: 'GIT',
    sourceRef: 'refs/tags/flow-v1',
    sourceCommit: 'c'.repeat(40),
    sourceExportHash: null,
    action: 'RELEASE',
    previousReleaseId: null,
    rollbackTargetReleaseId: null,
    createBy: 7,
    createTime: '2026-12-10T08:00:00',
    ...overrides
  })

  it('loads and renders RELEASE and ROLLBACK records in the versions panel', async () => {
    const records = [
      releaseRow(),
      releaseRow({ id: releaseTwoId, releaseNo: 2, versionNo: 2, action: 'ROLLBACK', sourceKind: 'MANUAL',
        sourceRef: null, sourceCommit: null, previousReleaseId: releaseOneId, rollbackTargetReleaseId: releaseOneId })
    ]
    api.getFlowReleases.mockResolvedValue({ page: 1, pageSize: 20, total: 2, records, currentReleaseId: releaseTwoId })
    const vm = await render(FlowDesigner, { realWidgets: true })
    await wrapper.get('[data-testid="job-tab-versions"]').trigger('click')
    await flushPromises()
    expect(api.getFlowReleases).toHaveBeenCalledWith(flowId, { page: 1, pageSize: 20 })
    expect(vm.releaseHistory.records).toEqual(records)
    const panel = wrapper.get('[data-testid="release-panel"]')
    expect(panel.text()).toContain(zh.jobs.release.actions.RELEASE)
    expect(panel.text()).toContain(zh.jobs.release.actions.ROLLBACK)
    expect(panel.text()).toContain('refs/tags/flow-v1')
    expect(panel.text()).toContain('1')
    expect(panel.text()).toContain('2')
  })

  it('releases the selected version with the frozen MANUAL body and a caller-owned idempotency key', async () => {
    api.getFlowReleases.mockResolvedValue({ page: 1, pageSize: 20, total: 1, records: [releaseRow()], currentReleaseId: releaseOneId })
    api.createFlowRelease.mockResolvedValue(releaseRow())
    const vm = await render(FlowDesigner, { realWidgets: true })
    await vm.loadDetail('versions', versionId)
    await flushPromises()
    const button = wrapper.get('[data-testid="release-version"]')
    expect(button.text()).toBe(zh.jobs.release.releaseVersion)
    await button.trigger('click')
    await flushPromises()
    expect(api.createFlowRelease).toHaveBeenCalledWith(flowId,
      { expectedRevision: 3, versionId, source: { kind: 'MANUAL' } }, expect.stringMatching(/^etl-[0-9a-f]{32}$/))
    expect(api.getFlowReleases.mock.calls.length).toBeGreaterThan(1)
    expect(vm.notice).toBe('版本 1 已发布并写入发布记录。')
  })

  it('confirms and rolls back only to a RELEASE record', async () => {
    const records = [
      releaseRow(),
      releaseRow({ id: releaseTwoId, releaseNo: 2, versionNo: 2, action: 'ROLLBACK', sourceKind: 'MANUAL',
        sourceRef: null, sourceCommit: null, previousReleaseId: releaseOneId, rollbackTargetReleaseId: releaseOneId })
    ]
    api.getFlowReleases.mockResolvedValue({ page: 1, pageSize: 20, total: 2, records, currentReleaseId: releaseTwoId })
    api.rollbackFlowRelease.mockResolvedValue(releaseRow({ id: '9b9a1a1b-6a52-4e4d-9f27-1a5c1f6f6c03', releaseNo: 3, action: 'ROLLBACK' }))
    api.confirm.mockResolvedValue('confirm')
    await render(FlowDesigner, { realWidgets: true })
    await wrapper.get('[data-testid="job-tab-versions"]').trigger('click')
    await flushPromises()
    const buttons = wrapper.findAll('[data-testid="rollback-release"]')
    expect(buttons).toHaveLength(1)
    await buttons[0].trigger('click')
    await flushPromises()
    expect(api.confirm).toHaveBeenCalledTimes(1)
    expect(api.rollbackFlowRelease).toHaveBeenCalledWith(flowId, releaseOneId, { expectedRevision: 3 }, expect.stringMatching(/^etl-[0-9a-f]{32}$/))
  })

  it.each([
    [409, 'etl.error.ETL_RELEASE_CONFLICT'],
    [422, 'etl.error.ETL_RELEASE_INVALID']
  ])('shows a %s release error state from the stable message key', async (status, messageKey) => {
    api.createFlowRelease.mockRejectedValueOnce(Object.assign(httpFailure(status, messageKey), { messageKey }))
    const vm = await render(FlowDesigner, { realWidgets: true })
    await vm.loadDetail('versions', versionId)
    await flushPromises()
    await wrapper.get('[data-testid="release-version"]').trigger('click')
    await flushPromises()
    expect(vm.releaseHistory.error).toContain(messageKey.split('.').pop())
    expect(wrapper.get('[data-testid="release-error"]').text()).toContain(messageKey.split('.').pop())
  })

  it('does not expose release or rollback write controls to a VIEWER', async () => {
    api.getFlowReleases.mockResolvedValue({ page: 1, pageSize: 20, total: 1, records: [releaseRow()], currentReleaseId: releaseOneId })
    const vm = await render(FlowDesigner, { viewer: true, realWidgets: true })
    await vm.loadDetail('versions', versionId)
    await flushPromises()
    expect(wrapper.find('[data-testid="release-version"]').exists()).toBe(false)
    expect(wrapper.findAll('[data-testid="rollback-release"]')).toHaveLength(0)
    await vm.releaseVersion(publishedVersion())
    await vm.rollbackRelease(releaseRow())
    expect(api.createFlowRelease).not.toHaveBeenCalled()
    expect(api.rollbackFlowRelease).not.toHaveBeenCalled()
    expect(api.confirm).not.toHaveBeenCalled()
  })

  it('shows the empty release state when the flow has no records', async () => {
    const vm = await render(FlowDesigner)
    vm.activeTab = 'versions'
    await flushPromises()
    expect(wrapper.get('[data-testid="release-empty"]').text()).toBe(zh.jobs.release.empty)
  })

  it('shows the release loading state while the list request is pending', async () => {
    const pending = deferred()
    api.getFlowReleases.mockReturnValue(pending.promise)
    await render(FlowDesigner)
    expect(wrapper.get('[data-testid="release-panel"]').attributes('aria-busy')).toBe('true')
    expect(wrapper.get('[data-testid="release-panel"]').text()).toContain(zh.jobs.release.loading)
    pending.resolve({ page: 1, pageSize: 20, total: 0, records: [], currentReleaseId: null })
    await flushPromises()
    expect(wrapper.get('[data-testid="release-panel"]').attributes('aria-busy')).toBe('false')
  })
})

describe('EXP-14A version panel schema diff', () => {
  const schemaDiff = (overrides = {}) => ({ policyVersion: 'schema-policy-v1', verdict: 'COMPATIBLE',
    base: { versionId, versionNo: 1 }, candidate: { draftRevision: 3 }, nodes: [], changes: [], truncated: false, ...overrides })
  const change = (overrides = {}) => ({ nodeId: 'sink', nodeRole: 'SINK', code: 'FIELD_REMOVED', path: '/1',
    before: '{"name":"amount"}', after: '∅', severity: 'INCOMPATIBLE', ...overrides })

  it('renders the reported change rows with before and after for a published version', async () => {
    api.getFlowVersions.mockResolvedValue(page([publishedVersion()]))
    api.diffFlowSchema.mockResolvedValue(schemaDiff({ verdict: 'INCOMPATIBLE', changes: [change()] }))
    const vm = await render()
    await vm.loadDetail('versions', versionId)
    await flushPromises()

    expect(api.diffFlowSchema).toHaveBeenCalledWith(flowId, { expectedRevision: 3, limit: 200 })
    expect(vm.schemaDiffChanges).toHaveLength(1)
    expect(vm.schemaDiffChanges[0]).toMatchObject({ code: 'FIELD_REMOVED', before: '{"name":"amount"}', after: '∅' })
    expect(vm.schemaDiffIncompatible).toBe(true)
    // The incompatible verdict is surfaced with the publish-blocked warning.
    expect(wrapper.text()).toContain('该版本存在不可兼容的 schema 变更')
    expect(vm.schemaVerdictLabel('INCOMPATIBLE')).toBe('不可兼容')
    expect(vm.schemaVerdictLabel('REVIEW_REQUIRED')).toBe('需人工复核')
    expect(vm.schemaVerdictLabel('COMPATIBLE')).toBe('兼容')
  })

  it('shows no change table when the verdict is compatible and nothing changed', async () => {
    api.getFlowVersions.mockResolvedValue(page([publishedVersion()]))
    api.diffFlowSchema.mockResolvedValue(schemaDiff())
    const vm = await render()
    await vm.loadDetail('versions', versionId)
    await flushPromises()

    expect(vm.schemaDiffChanges).toHaveLength(0)
    expect(vm.schemaDiffIncompatible).toBe(false)
    expect(wrapper.find('[data-testid="schema-diff-table"]').exists()).toBe(false)
  })

  it('explains the first publication instead of rendering an empty table', async () => {
    api.getFlowVersions.mockResolvedValue(page([publishedVersion()]))
    api.diffFlowSchema.mockResolvedValue(schemaDiff({ base: null }))
    const vm = await render()
    await vm.loadDetail('versions', versionId)
    await flushPromises()

    expect(vm.schemaDiffChanges).toHaveLength(0)
    expect(wrapper.text()).toContain('尚未发布过版本')
    expect(wrapper.find('[data-testid="schema-diff-table"]').exists()).toBe(false)
  })

  it('surfaces a truncated list and keeps the reported rows', async () => {
    api.getFlowVersions.mockResolvedValue(page([publishedVersion()]))
    api.diffFlowSchema.mockResolvedValue(schemaDiff({ verdict: 'REVIEW_REQUIRED',
      changes: [change({ code: 'ORDER_CHANGED', severity: 'REVIEW_REQUIRED', after: '{"name":"name"}' })],
      truncated: true }))
    const vm = await render()
    await vm.loadDetail('versions', versionId)
    await flushPromises()

    expect(vm.schemaDiffChanges).toHaveLength(1)
    expect(wrapper.text()).toContain('变更较多，仅展示前 200 项')
  })

  it('keeps the read-only endpoint failure visible without blocking the panel', async () => {
    api.getFlowVersions.mockResolvedValue(page([publishedVersion()]))
    api.diffFlowSchema.mockRejectedValue(httpFailure(422, 'ETL_SCHEMA_DIFF_UNSUPPORTED'))
    const vm = await render()
    await vm.loadDetail('versions', versionId)
    await flushPromises()

    expect(vm.schemaDiffPanel.error).toBeTruthy()
    expect(vm.schemaDiffPanel.result).toBeNull()
    expect(vm.schemaDiffChanges).toHaveLength(0)
  })

  it('publishes without the acknowledgement flag unless an incompatible verdict was confirmed', async () => {
    // Publishing requires a successful preflight of the saved revision, exactly as before EXP-14A.
    api.validateFlow.mockResolvedValue({ valid: true, draftRevision: 3, protocolVersion: 1, plan: {} })
    const vm = await render()
    api.diffFlowSchema.mockResolvedValue(schemaDiff({ verdict: 'INCOMPATIBLE', changes: [change()] }))
    await vm.preflight()
    await vm.loadSchemaDiff()
    await flushPromises()
    expect(vm.canPublish).toBe(true)
    expect(vm.schemaDiffIncompatible).toBe(true)

    vm.schemaDiffAcknowledge = false
    await vm.publish()
    await flushPromises()
    expect(api.publishFlow).toHaveBeenCalledTimes(1)
    expect(api.publishFlow.mock.calls[0][1].acknowledgeIncompatible).toBeUndefined()

    // The acknowledgement is only attached after the operator confirmed the incompatible verdict.
    vm.schemaDiffAcknowledge = true
    await vm.publish()
    await flushPromises()
    expect(api.publishFlow).toHaveBeenCalledTimes(2)
    expect(api.publishFlow.mock.calls[1][1].acknowledgeIncompatible).toBe(true)
  })

  it('drops the previous verdict when the flow scope changes', async () => {
    api.getFlowVersions.mockResolvedValue(page([publishedVersion()]))
    api.diffFlowSchema.mockResolvedValue(schemaDiff({ verdict: 'INCOMPATIBLE', changes: [change()] }))
    const vm = await render()
    await vm.loadDetail('versions', versionId)
    await flushPromises()
    expect(vm.schemaDiffChanges).toHaveLength(1)
    vm.clearSchemaDiff()
    expect(vm.schemaDiffChanges).toHaveLength(0)
    expect(vm.schemaDiffPanel.result).toBeNull()
    expect(vm.schemaDiffAcknowledge).toBe(false)
  })
})

// EXP-11D: a partially committed run is unresolved, never a settled success.
describe('EXP-11D partially committed runs', () => {
  it('shows a warning, refuses forced cancellation and blocks a new run', async () => {
    const run = serverRun('PARTIALLY_COMMITTED')
    api.getFlowRuns.mockResolvedValue(page([run]))
    const vm = await render()
    expect(vm.statusType('PARTIALLY_COMMITTED')).toBe('warning')
    await vm.cancelRun(run)
    expect(vm.cancellableRun(run)).toBe(false)
    expect(api.cancelEtlRun).not.toHaveBeenCalled()
    await vm.runVersion(publishedVersion())
    expect(api.startFlowRun).not.toHaveBeenCalled()
    expect(vm.canStartRun).toBe(false)
    await flushPromises()
    expect(vm.statusLabel('PARTIALLY_COMMITTED')).toBe(zh.jobs.status.PARTIALLY_COMMITTED)
    expect(vm.terminalRunStatuses.has('PARTIALLY_COMMITTED')).toBe(false)
  })
})

describe('AI business bridge', () => {
  function proposal() {
    const definition = buildFlowStart('union').dag.definition
    for (const node of definition.nodes) {
      if (node.kind.startsWith('JDBC_')) {
        node.config = { schema: 'demo', table: node.id, dataSourceRef: `AI_UNBOUND_${'a'.repeat(32)}_${node.id}` }
        // The backend validates and normalizes the proposed graph before sending it to this editor.
        if (node.kind === 'JDBC_SINK') Object.assign(node.config,
          { batchSize: 200, maxRows: 10000, timeoutSeconds: 300, maxValueBytes: 65536, writeMode: 'INSERT' })
      } else if (node.kind === 'MAP') node.config.mappings = [{ source: 'code', target: 'id' }]
    }
    return { type: 'WORKFLOW', definition }
  }
  for (const fresh of [true, false]) {
    it(`accepts only unbound proposals and restores the unsaved original, fresh=${fresh}`, async () => {
      const vm = await render(FlowDesigner, { fresh, realWidgets: true })
      const capture = () => captureAiPage(api.route)
      const stale = capture()
      expect(stale.handle).toBeTruthy()
      expect(stale.refs).toEqual(fresh ? {} : { flowId, revision: 3 })
      vm.form.name = 'Unsaved local name'
      const original = cloneJson(vm.form)
      expect(await stale.handle.provider.apply(proposal(), stale.stamp)).toBe(false)
      const page = capture()
      const bad = proposal()
      bad.definition.nodes.find(n => n.kind === 'JDBC_SINK').config.tableCreation = { mode: 'ON_RUN', primaryKeys: ['id'] }
      expect(await page.handle.provider.apply(bad, page.stamp)).toBe(false)
      for (const [key, value] of [['writeMode', 'UPSERT'], ['batchSize', 201], ['maxRows', 99999],
        ['maxValueBytes', 1048576], ['timeoutSeconds', 600], ['dataSourceRef', 'production'], ['dataSourceId', 7]]) {
        const altered = proposal()
        altered.definition.nodes.find(n => n.kind === 'JDBC_SINK').config[key] = value
        expect(await page.handle.provider.apply(altered, page.stamp), key).toBe(false)
      }
      const draft = proposal()
      expect(await page.handle.provider.apply(draft, page.stamp)).toBe(true)
      await flushPromises()
      expect(vm.form.name).toBe(original.name)
      expect(vm.form.dag.definition.nodes.some(n => n.config.dataSourceRef?.startsWith('AI_UNBOUND_'))).toBe(true)
      expect(await page.handle.provider.apply(draft, page.stamp)).toBe(false)
      await wrapper.get('[data-testid="ai-undo-workflow"]').trigger('click')
      await flushPromises()
      expect(cloneJson(vm.form)).toEqual(original)
      for (const method of ['createFlow', 'saveFlowDraft', 'publishFlow', 'startFlowRun', 'createTargetTable']) {
        expect(api[method]).not.toHaveBeenCalled()
      }
    })
  }
  it('RC11 never overwrites intermediate edits on a second AI draft', async () => {
    const vm = await render(FlowDesigner, { fresh: true, realWidgets: true })
    const first = captureAiPage(api.route)
    expect(await first.handle.provider.apply(proposal(), first.stamp)).toBe(true)
    await flushPromises()
    vm.form.name = 'My intermediate changes'
    vm.form.dag.definition.nodes[0].config.table = 'my_edited_table'
    const edited = cloneJson(vm.form)
    const second = captureAiPage(api.route)
    expect(await second.handle.provider.apply(proposal(), second.stamp)).toBe(true)
    await flushPromises()
    await wrapper.get('[data-testid="ai-undo-workflow"]').trigger('click')
    await flushPromises()
    expect(cloneJson(vm.form)).toEqual(edited)
    expect(wrapper.find('[data-testid="ai-undo-workflow"]').exists()).toBe(true)
    expect(api.createFlow).not.toHaveBeenCalled()
  })
  it('retains ten undo points, refusing an eleventh fill until undo', async () => {
    const vm = await render(FlowDesigner, { fresh: true, realWidgets: true })
    const snapshots = []
    for (let step = 0; step < 10; step++) {
      const page = captureAiPage(api.route)
      expect(page.canApply).toBe(true)
      snapshots.push(cloneJson(vm.form))
      const next = proposal()
      next.definition.nodes[0].config.table = `input_${step}`
      expect(await page.handle.provider.apply(next, page.stamp)).toBe(true)
      await flushPromises()
    }
    const full = captureAiPage(api.route)
    expect(full.canApply).toBe(false)
    expect(await full.handle.provider.apply(proposal(), full.stamp)).toBe(false)
    for (const previous of snapshots.reverse()) {
      await wrapper.get('[data-testid="ai-undo-workflow"]').trigger('click')
      await flushPromises()
      expect(cloneJson(vm.form)).toEqual(previous)
      expect(captureAiPage(api.route).canApply).toBe(true)
    }
    expect(wrapper.find('[data-testid="ai-undo-workflow"]').exists()).toBe(false)
    expect(api.createFlow).not.toHaveBeenCalled()
  })
  it('rejects a pending input, a changed identity and a read-only role', async () => {
    const vm = await render(FlowDesigner, { fresh: true })
    vm.dagPendingInput = true
    let current = captureAiPage(api.route)
    expect(current.canApply).toBe(false)
    expect(await current.handle.provider.apply(proposal(), current.stamp)).toBe(false)
    vm.dagPendingInput = false
    current = captureAiPage(api.route)
    api.user.sessionRevision++
    expect(await current.handle.provider.apply(proposal(), current.stamp)).toBe(false)
    api.user.canOperate = false
    current = captureAiPage(api.route)
    expect(await current.handle.provider.apply(proposal(), current.stamp)).toBe(false)
  })
})

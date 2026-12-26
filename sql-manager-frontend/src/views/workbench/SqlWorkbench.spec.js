import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { reactive } from 'vue'
import { createI18n } from 'vue-i18n'
import ElementPlus, { ElMessage, ElSelect } from 'element-plus'
import zhCN from '@/i18n/locales/zh-CN'
import SqlWorkbench from './SqlWorkbench.vue'
import { captureAiPage } from '@/components/ai/aiBridge'
import { downloadExport, snapshotExport } from './workbenchExport'
import * as api from '@/api/workbench'
import { getSourceList } from '@/api/datasource'

const push = vi.hoisted(() => vi.fn())
vi.mock('vue-router', () => ({ useRouter: () => ({ push, currentRoute: { value: { name: 'FlowCreate' } } }) }))
const user = reactive({ canOperate: true, isIdentityReady: true, sessionRevision: 1, userInfo: { id: 7 } })
vi.mock('@/stores/user', () => ({ useUserStore: () => user }))
vi.mock('@/api/datasource', () => ({
  getSourceList: vi.fn(async () => ({ records: [{ id: 8, name: 'sample', dbType: 'H2' }, { id: 9, name: 'other', dbType: 'H2' }] }))
}))
vi.mock('@/api/workbench', () => ({
  executeWorkbenchSql: vi.fn(), exportWorkbenchSql: vi.fn(), explainWorkbenchSql: vi.fn(),
  getSchemaDictionary: vi.fn(async () => ({ tables: [] })),
  listWorkbenchHistory: vi.fn(async () => ({ records: [], retentionDays: 7 })),
  listWorkbenchSnippets: vi.fn(async () => []), saveWorkbenchSnippet: vi.fn(), convertWorkbenchSqlToEtlDraft: vi.fn()
}))

const original = {
  statementType: 'SELECT', durationMs: 4,
  columns: [{ label: 'id', key: 'id', ordinal: 1 }, { label: 'id', key: 'id_2', ordinal: 2 }],
  rows: [{ id: '11', id_2: '22' }], rowCount: 1, maxRows: 1, truncated: true
}
const requery = {
  format: 'CSV', contentType: 'text/csv', fileName: 'result.csv', content: 'current\n33\n',
  rowCount: 1, maxRows: 50000, truncated: false
}

let wrapper
let files
const byId = id => wrapper.get(`[data-testid="workbench-${id}"]`)
const schema = () => wrapper.get('input[placeholder="Schema（可选）"]')
async function open(messages = zhCN) {
  const i18n = createI18n({ legacy: false, locale: 'zh-CN', messages: { 'zh-CN': messages } })
  wrapper = mount(SqlWorkbench, { global: { plugins: [i18n, ElementPlus] } })
  await flushPromises()
}

async function readFile(blob) {
  return new Promise((resolve, reject) => {
    const reader = new FileReader()
    reader.onload = () => resolve(reader.result)
    reader.onerror = reject
    reader.readAsText(blob)
  })
}

beforeEach(() => {
  user.canOperate = true
  user.sessionRevision = 1
  vi.clearAllMocks()
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} })
  files = []
  vi.stubGlobal('URL', class extends URL {
    static createObjectURL(blob) { files.push(blob); return 'blob:local-test' }
    static revokeObjectURL() {}
  })
  vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})
  vi.spyOn(ElMessage, 'warning').mockImplementation(() => {})
  vi.spyOn(ElMessage, 'success').mockImplementation(() => {})
  api.executeWorkbenchSql.mockResolvedValue(original)
  api.exportWorkbenchSql.mockResolvedValue(requery)
})

afterEach(() => {
  wrapper?.unmount()
  wrapper = null
  vi.unstubAllGlobals()
})

it('explains unavailable data source selection without requesting the catalog for viewers', async () => {
  user.canOperate = false
  await open()
  expect(getSourceList).not.toHaveBeenCalled()
  expect(wrapper.text()).toContain(zhCN.dfWorkbench.viewerHint)
  expect(wrapper.find('.workbench-controls').exists()).toBe(false)
  expect(captureAiPage({ name: 'SqlWorkbench' }).canApply).toBe(false)
  expect(api.executeWorkbenchSql).not.toHaveBeenCalled()
})

describe('AI business bridge', () => {
  it('opens a separate read-only tab, without submitting or disclosing the existing query', async () => {
    await open()
    const vm = wrapper.vm.$.setupState
    const capture = () => captureAiPage({ name: 'SqlWorkbench' })
    vm.allowWrite = true
    const old = capture()
    expect(old.handle).toBeTruthy()
    vm.activeTab.sql = 'SELECT 99'
    const proposal = { type: 'SQL', sql: 'SELECT id FROM orders' }
    expect(await old.handle.provider.apply(proposal, old.stamp)).toBe(false)
    const page = capture()
    expect(Object.keys(page.refs)).toEqual(['dialect'])
    expect(await page.handle.provider.apply({ type: 'SQL', sql: 'UPDATE bad' }, page.stamp)).toBe(false)
    expect(await page.handle.provider.apply(proposal, page.stamp)).toBe(true)
    expect(vm.tabs.map(tab => tab.sql)).toEqual(['SELECT 99', proposal.sql])
    expect(vm.allowWrite).toBe(false)
    expect(api.executeWorkbenchSql).not.toHaveBeenCalled()
    expect(api.exportWorkbenchSql).not.toHaveBeenCalled()
    wrapper.unmount()
    wrapper = null
    expect(capture().handle).toBeNull()
    expect(await page.handle.provider.apply(proposal, page.stamp)).toBe(false)
  })
})

describe('private SQL snippets', () => {
  async function openSnippet() {
    await wrapper.findAll('.editor-toolbar button').find(button => button.text() === zhCN.workbench.saveSnippet).trigger('click')
    await flushPromises()
    return wrapper.get('.el-dialog')
  }

  const confirm = dialog => dialog.get('.el-dialog__footer .el-button--primary')

  it('flags blank titles, sends one private request and retains both fields for a retry', async () => {
    const pending = Promise.withResolvers()
    api.saveWorkbenchSnippet.mockReturnValueOnce(pending.promise).mockResolvedValueOnce({ id: 12 })
    await open()
    const dialog = await openSnippet()
    const [title, description] = dialog.findAll('input')
    await title.setValue('   ')
    await confirm(dialog).trigger('click')
    expect(api.saveWorkbenchSnippet).not.toHaveBeenCalled()
    await vi.waitFor(() => expect(dialog.text()).toContain(zhCN.common.required))

    await title.setValue('  summary  ')
    await description.setValue('keep this')
    const save = confirm(dialog)
    await Promise.all([save.trigger('click'), save.trigger('click')])
    expect(api.saveWorkbenchSnippet).toHaveBeenCalledTimes(1)
    expect(api.saveWorkbenchSnippet).toHaveBeenCalledWith({
      datasourceId: 8, title: 'summary', description: 'keep this', sqlText: 'SELECT 1 AS ok;', shared: false
    })
    expect(save.element.disabled).toBe(true)
    expect(title.element.disabled).toBe(true)
    pending.reject({ code: 403, message: 'private_diagnostic' })
    await flushPromises()
    expect(dialog.text()).toContain(zhCN.dfWorkbench.denied)
    expect(dialog.text()).not.toContain('private_diagnostic')
    expect(title.element.value).toBe('  summary  ')
    expect(description.element.value).toBe('keep this')
    expect(save.element.disabled).toBe(false)
    expect(ElMessage.success).not.toHaveBeenCalled()
    await save.trigger('click')
    await flushPromises()
    expect(api.saveWorkbenchSnippet).toHaveBeenCalledTimes(2)
    expect(ElMessage.success).toHaveBeenCalledWith(zhCN.workbench.snippetSaved)
    expect(wrapper.vm.$.setupState.snippetDialogVisible).toBe(false)
    expect(api.listWorkbenchSnippets).toHaveBeenCalledTimes(2)
  })

  it.each(['success', 'failure'])('ignores late %s while saving a snippet for another data source', async outcome => {
    const oldSave = Promise.withResolvers()
    const newSave = Promise.withResolvers()
    api.saveWorkbenchSnippet.mockReturnValueOnce(oldSave.promise).mockReturnValueOnce(newSave.promise)
    await open()
    await confirm(await openSnippet()).trigger('click')
    wrapper.getComponent(ElSelect).vm.$emit('update:modelValue', 9)
    await flushPromises()
    expect(wrapper.vm.$.setupState.snippetDialogVisible).toBe(false)
    const dialog = await openSnippet()
    await dialog.get('input').setValue('other source')
    await confirm(dialog).trigger('click')
    expect(api.saveWorkbenchSnippet).toHaveBeenLastCalledWith(expect.objectContaining({ datasourceId: 9, title: 'other source' }))
    if (outcome === 'success') oldSave.resolve({ id: 1 })
    else oldSave.reject({ code: 403 })
    await flushPromises()
    expect(wrapper.vm.$.setupState.snippetDialogVisible).toBe(true)
    expect(confirm(dialog).element.disabled).toBe(true)
    expect(dialog.text()).not.toContain(zhCN.dfWorkbench.denied)
    expect(ElMessage.success).not.toHaveBeenCalled()
    expect(api.listWorkbenchSnippets).toHaveBeenCalledTimes(2)
    newSave.resolve({ id: 2 })
    await flushPromises()
    expect(ElMessage.success).toHaveBeenCalledTimes(1)
    expect(api.listWorkbenchSnippets).toHaveBeenCalledTimes(3)
  })

  it('drops the draft and suppresses late save feedback when the session changes', async () => {
    const pending = Promise.withResolvers()
    api.saveWorkbenchSnippet.mockReturnValueOnce(pending.promise)
    await open()
    const dialog = await openSnippet()
    await dialog.get('input').setValue('private name')
    await confirm(dialog).trigger('click')
    user.sessionRevision++
    pending.resolve({ id: 2 })
    await flushPromises()
    expect(wrapper.vm.$.setupState.snippetDialogVisible).toBe(false)
    expect(wrapper.vm.$.setupState.snippetTitle).toBe('')
    expect(ElMessage.success).not.toHaveBeenCalled()
    expect(api.listWorkbenchSnippets).toHaveBeenCalledTimes(1)
  })

  it('keeps the post-save list when the original load returns late', async () => {
    const pending = Promise.withResolvers()
    api.listWorkbenchSnippets.mockReturnValueOnce(pending.promise).mockResolvedValueOnce([{ id: 12, title: 'latest' }])
    api.saveWorkbenchSnippet.mockResolvedValueOnce({ id: 12 })
    await open()
    await confirm(await openSnippet()).trigger('click')
    await flushPromises()
    pending.resolve([])
    await flushPromises()
    expect(wrapper.vm.$.setupState.snippets).toEqual([{ id: 12, title: 'latest' }])
  })

  it('retries a failed list refresh without submitting the saved snippet again', async () => {
    await open()
    api.saveWorkbenchSnippet.mockResolvedValueOnce({ id: 12 })
    api.listWorkbenchSnippets.mockRejectedValueOnce(new Error('private_diagnostic'))
      .mockResolvedValueOnce([{ id: 12, title: 'latest' }])
    await confirm(await openSnippet()).trigger('click')
    await flushPromises()
    const sidebar = wrapper.get('.workbench-sidebar')
    expect(sidebar.text()).toContain(zhCN.dfWorkbench.unavailable)
    expect(sidebar.text()).not.toContain('private_diagnostic')
    expect(sidebar.text()).not.toContain(zhCN.workbench.emptySnippets)
    await sidebar.get('.el-alert button').trigger('click')
    await flushPromises()
    expect(sidebar.text()).toContain('latest')
    expect(api.saveWorkbenchSnippet).toHaveBeenCalledTimes(1)
    expect(api.listWorkbenchSnippets).toHaveBeenCalledTimes(3)
  })
})

describe('workbench ETL conversion', () => {
  const key = 'workbench_etl_draft'
  const config = { datasourceId: 8, schemaName: '', dbType: 'PostgreSQL', sourceMode: 'QUERY', querySql: 'SELECT id FROM shop.orders' }
  const draft = { nodes: [{ kind: 'JDBC_SOURCE', config }] }
  const convert = () => wrapper.findAll('button').find(button => button.text() === zhCN.workbench.toEtlDraft).trigger('click')
  afterEach(() => sessionStorage.removeItem(key))

  it('forwards the SQL without removing LIMIT and displays the redacted rejection', async () => {
    await open({ ...zhCN, dfWorkbench: { ...zhCN.dfWorkbench, etlQuery: 'ETL QUERY {0}' } })
    const id = '035bcc69-e840-4e26-bbb6-fad84ff531ef'
    const sql = 'SELECT id FROM orders LIMIT 50;'
    await schema().setValue('Sales')
    wrapper.vm.$.setupState.activeTab.sql = sql
    api.convertWorkbenchSqlToEtlDraft.mockRejectedValueOnce({ messageKey: 'dfWorkbench.etlQuery', messageArgs: [id], message: 'private_diagnostic' })
    await convert()
    await flushPromises()
    expect(api.convertWorkbenchSqlToEtlDraft).toHaveBeenCalledWith({ datasourceId: 8, schemaName: 'Sales', sql })
    expect(wrapper.text()).toContain('ETL QUERY ' + id)
    expect(wrapper.text()).not.toContain('private_diagnostic')
    expect(sessionStorage.getItem(key)).toBeNull()
    expect(push).not.toHaveBeenCalled()
    expect(ElMessage.success).not.toHaveBeenCalled()
  })

  it('refuses an old server envelope with a transient schema before handing off', async () => {
    await open()
    api.convertWorkbenchSqlToEtlDraft.mockResolvedValueOnce({ nodes: [{ kind: 'JDBC_SOURCE', config: { ...config, schemaName: 'Sales' } }] })
    await convert()
    await flushPromises()
    expect(sessionStorage.getItem(key)).toBeNull()
    expect(push).not.toHaveBeenCalled()
    expect(ElMessage.success).not.toHaveBeenCalled()
  })

  it('removes its pending draft if navigation fails', async () => {
    await open()
    wrapper.vm.$.setupState.activeTab.sql = config.querySql
    api.convertWorkbenchSqlToEtlDraft.mockResolvedValueOnce(draft)
    push.mockRejectedValueOnce(new Error('failed to navigate'))
    await convert()
    await flushPromises()
    expect(sessionStorage.getItem(key)).toBeNull()
    expect(ElMessage.success).not.toHaveBeenCalled()
    expect(wrapper.text()).toContain(zhCN.dfWorkbench.unavailable)
  })

  it('discards a late response after an edit, then hands off the current qualified query', async () => {
    await open()
    let resolveDraft
    api.convertWorkbenchSqlToEtlDraft.mockReturnValueOnce(new Promise(resolve => { resolveDraft = resolve }))
    await convert()
    wrapper.vm.$.setupState.activeTab.sql = config.querySql
    resolveDraft(draft)
    await flushPromises()
    expect(sessionStorage.getItem(key)).toBeNull()
    expect(push).not.toHaveBeenCalled()
    api.convertWorkbenchSqlToEtlDraft.mockResolvedValueOnce({ code: 0, data: draft })
    await convert()
    await flushPromises()
    expect(JSON.parse(sessionStorage.getItem(key))).toEqual(draft)
    expect(push).toHaveBeenCalledWith('/jobs/new')
    expect(ElMessage.success).toHaveBeenCalledTimes(1)
  })
})

describe('workbench results', () => {
  it('preserves repeated headers, nulls, exact keys and CSV quoting', () => {
    const result = {
      columns: [...original.columns, { key: 'a.b', label: 'a.b' }, { label: 'n' }],
      rows: [{ id: '1', id_2: '2', 'a.b': 'a,"b"\nc', n: null }],
      rowCount: 1, maxRows: 500, truncated: false
    }
    expect(snapshotExport(result, 'CSV').content).toBe('id,id,a.b,n\n1,2,"a,""b""\nc",\n')
    expect(JSON.parse(snapshotExport(result, 'JSON').content)).toEqual(result.rows)
    expect(() => snapshotExport({ ...result, columns: [{ label: 'id' }, { label: 'id' }] }, 'JSON')).toThrow()
    expect(() => downloadExport({ ...requery, truncated: undefined })).toThrow()
    expect(() => downloadExport({ ...requery, rowCount: 50001 })).toThrow()
    expect(files).toHaveLength(0)
  })

  it('distinguishes NULL from empty text in both column orders, even with one blank record', () => {
    const pair = { ...original, rows: [{ id: null, id_2: '' }, { id: '', id_2: null }], rowCount: 2, maxRows: 2 }
    expect(snapshotExport(pair, 'CSV').content).toBe('id,id\n,""\n"",\n')
    expect(JSON.parse(snapshotExport(pair, 'JSON').content)).toEqual(pair.rows)
    const single = { ...pair, columns: [{ label: 'id' }] }
    expect(snapshotExport(single, 'CSV').content).toBe('id\n\n""\n')
    expect(snapshotExport({ ...single, columns: [{ label: '', key: 'id' }] }, 'CSV').content).toBe('""\n\n""\n')
    expect(snapshotExport({ ...single, rowCount: 0, rows: [] }, 'CSV').content).toBe('id\n')
  })

  it('runs the clicked table in the selected namespace, keeps its snapshot and requeries the new namespace', async () => {
    getSourceList.mockResolvedValueOnce({ records: [{ id: 8, name: 'sample', dbType: 'POSTGRESQL' }] })
    const tables = [{ tableName: 'Orders' }, { tableName: 'orders' }]
    const sql = 'SELECT * FROM "Orders" LIMIT 50;'
    const markers = { Sales: 'north', sales: 'south' }
    const marker = query => query.sql === sql ? markers[query.schemaName] : 'wrong table'
    api.executeWorkbenchSql.mockImplementationOnce(async query => ({
      ...original, columns: [{ label: 'marker' }], rows: [{ marker: marker(query) }], truncated: false
    }))
    api.exportWorkbenchSql.mockImplementationOnce(async query => ({
      ...requery, content: `marker\n${marker(query)}\n`
    })).mockImplementationOnce(async query => ({
      ...requery, format: 'JSON', fileName: 'result.json', contentType: 'application/json',
      content: JSON.stringify([{ marker: marker(query) }])
    }))
    await open()
    async function selectNamespace(name) {
      api.getSchemaDictionary.mockResolvedValueOnce({ tables })
      await schema().setValue(name)
      await flushPromises()
      expect(api.getSchemaDictionary).toHaveBeenLastCalledWith({ datasourceId: 8, schemaName: name, format: 'JSON' }, { silent: true })
    }
    await selectNamespace('Sales')
    await byId('schema-tree').get('.side-item').trigger('click')
    await byId('execute').trigger('click')
    await flushPromises()
    expect(api.executeWorkbenchSql).toHaveBeenCalledWith(expect.objectContaining({ schemaName: 'Sales', sql }))
    expect(wrapper.get('.el-table__body .cell').text()).toBe('north')
    await selectNamespace('sales')
    expect(byId('requery').text()).toContain('连接上下文：sample · sales')
    expect(byId('result-scope').text()).toContain('连接上下文：sample · Sales')
    await byId('snapshot-CSV').trigger('click')
    await byId('snapshot-JSON').trigger('click')
    expect(await readFile(files[0])).toBe('marker\nnorth\n')
    expect(JSON.parse(await readFile(files[1]))).toEqual([{ marker: 'north' }])
    expect(api.exportWorkbenchSql).not.toHaveBeenCalled()
    expect(byId('export-receipt').text()).toContain('sample · Sales')
    for (const format of ['CSV', 'JSON']) {
      await byId(`requery-${format}`).trigger('click')
      await flushPromises()
      expect(api.exportWorkbenchSql).toHaveBeenLastCalledWith({ schemaName: 'sales', datasourceId: 8, sql, format, maxRows: 50000 })
      expect(byId('export-receipt').text()).toContain('sample · sales')
    }
    expect(await readFile(files[2])).toBe('marker\nsouth\n')
    expect(JSON.parse(await readFile(files[3]))).toEqual([{ marker: 'south' }])
    expect(api.executeWorkbenchSql).toHaveBeenCalledTimes(1)
    expect(wrapper.get('.el-table__body .cell').text()).toBe('north')
  })

  it.each([
    ['POSTGRESQL', 'A."Q"', 'SELECT * FROM "A.""Q""" LIMIT 50;'],
    ['MySQL', 'A.`Q`', 'SELECT * FROM `A.``Q``` LIMIT 50;'],
    ['SQLSERVER', 'A.]Q]', 'SELECT TOP (50) * FROM [A.]]Q]]];'],
    ['ORACLE', 'ALL CAPS', 'SELECT * FROM "ALL CAPS" WHERE ROWNUM <= 50;']
  ])('uses one dialect-quoted physical identifier for %s', async (dbType, tableName, expected) => {
    getSourceList.mockResolvedValueOnce({ records: [{ id: 8, name: 'sample', dbType }] })
    api.getSchemaDictionary.mockResolvedValueOnce({ tables: [{ tableName }] })
    await open()
    await byId('schema-tree').get('.side-item').trigger('click')
    expect(wrapper.get('textarea').element.value).toBe(expected)
  })

  it('does not rewrite explicit SQL qualifiers when the connection context changes', async () => {
    await open()
    const sql = 'SELECT * FROM "Sales"."Orders" WHERE note = \'Sales.Orders\';'
    await schema().setValue('Sales')
    await wrapper.get('textarea').setValue(sql)
    await schema().setValue('sales')
    await byId('execute').trigger('click')
    await flushPromises()
    await byId('requery-CSV').trigger('click')
    await flushPromises()
    expect(wrapper.get('textarea').element.value).toBe(sql)
    expect(api.executeWorkbenchSql).toHaveBeenCalledWith(expect.objectContaining({ sql, schemaName: 'sales' }))
    expect(api.exportWorkbenchSql).toHaveBeenCalledWith(expect.objectContaining({ sql, schemaName: 'sales' }))
    expect(byId('requery').text()).toContain('显式限定名按 SQL 执行')
    expect(byId('export-receipt').text()).toContain('连接上下文：sample · sales')
  })

  it('shows both values; SQL/schema changes do not alter or re-run a snapshot, but do affect requery', async () => {
    await open()
    await schema().setValue('first')
    await byId('execute').trigger('click')
    await flushPromises()
    expect(api.executeWorkbenchSql).toHaveBeenCalledWith(expect.objectContaining({ datasourceId: 8, saveHistory: false, maxRows: 500, schemaName: 'first' }))
    expect(wrapper.findAll('.el-table__body .cell').map(node => node.text())).toEqual(['11', '22'])
    expect(wrapper.text()).toContain('#2 id → id_2')
    await wrapper.get('textarea').setValue('SELECT 33 AS current')
    await schema().setValue('next')
    expect(byId('result-scope').text()).toContain('first')
    expect(byId('requery').text()).toContain('next')
    await byId('snapshot-CSV').trigger('click')
    await byId('snapshot-JSON').trigger('click')
    expect(await readFile(files[0])).toBe('id,id\n11,22\n')
    expect(JSON.parse(await readFile(files[1]))).toEqual(original.rows)
    expect(api.executeWorkbenchSql).toHaveBeenCalledTimes(1)
    expect(api.exportWorkbenchSql).not.toHaveBeenCalled()
    expect(byId('export-receipt').text()).toContain('结果已截断')
    expect(byId('export-receipt').text()).toContain('first')
    expect(ElMessage.warning).toHaveBeenCalledTimes(2)
    expect(ElMessage.success).not.toHaveBeenCalled()
    await byId('requery-CSV').trigger('click')
    await flushPromises()
    expect(api.exportWorkbenchSql).toHaveBeenCalledWith({ datasourceId: 8, schemaName: 'next', sql: 'SELECT 33 AS current', format: 'CSV', maxRows: 50000 })
    expect(await readFile(files[2])).toBe('current\n33\n')
    expect(byId('export-receipt').text()).toContain('未截断')
    expect(ElMessage.success).toHaveBeenCalledTimes(1)
  })

  it('honors an explicit requery limit and warns instead of reporting a partial JSON file as complete', async () => {
    await open()
    const limit = byId('requery').get('input')
    await limit.setValue('2')
    await limit.trigger('change')
    api.exportWorkbenchSql.mockResolvedValueOnce({ ...requery, maxRows: 2, truncated: true,
      columns: original.columns, rowCount: 2, contentType: 'application/json', fileName: 'result.json',
      format: 'JSON', content: '[{"id":"1","id_2":"2"},{"id":"3","id_2":"4"}]' })
    await byId('requery-JSON').trigger('click')
    await flushPromises()
    expect(api.exportWorkbenchSql).toHaveBeenCalledWith(expect.objectContaining({ maxRows: 2, format: 'JSON' }))
    expect(JSON.parse(await readFile(files[0]))).toHaveLength(2)
    expect(byId('export-receipt').text()).toContain('仅导出前 2 行（上限 2）')
    expect(wrapper.text()).toContain('#2 id → id_2')
    expect(ElMessage.warning).toHaveBeenCalledOnce()
    expect(ElMessage.success).not.toHaveBeenCalled()
    api.exportWorkbenchSql.mockRejectedValueOnce({ code: 403, message: 'fake_driver_value' })
    await byId('requery-CSV').trigger('click')
    await flushPromises()
    expect(wrapper.text()).toContain('无权访问')
    expect(wrapper.text()).not.toContain('fake_driver_value')
    expect(wrapper.find('[data-testid="workbench-export-receipt"]').exists()).toBe(false)
    expect(files).toHaveLength(1)
  })

  it('makes retention an explicit one-run choice and handles redacted failures', async () => {
    await open()
    expect(byId('history-opt-in').text()).toContain('仅本人可见 7 天')
    expect(byId('history-opt-in').text()).toContain('到期后分批清理，可能延迟')
    await byId('history-opt-in').get('input').setValue(true)
    api.executeWorkbenchSql.mockResolvedValueOnce({ ...original, historySaved: true })
    await byId('execute').trigger('click')
    await flushPromises()
    expect(api.executeWorkbenchSql).toHaveBeenLastCalledWith(expect.objectContaining({ saveHistory: true }))
    const id = 'abcdef00-0001-0002-0003-000000000004'
    api.executeWorkbenchSql.mockRejectedValueOnce({ messageKey: 'dfWorkbench.namespaceFailed', message: 'fake_diagnostic', messageArgs: [id] })
    await byId('execute').trigger('click')
    await flushPromises()
    expect(api.executeWorkbenchSql).toHaveBeenLastCalledWith(expect.objectContaining({ saveHistory: false }))
    expect(wrapper.text()).toContain(id)
    expect(wrapper.text()).not.toContain('fake_diagnostic')
    expect(wrapper.find('.result-panel').exists()).toBe(false)
  })

  it('prevents a stale download and drops stale query data after a scope change', async () => {
    await open()
    let resolveExport
    api.exportWorkbenchSql.mockReturnValueOnce(new Promise(resolve => { resolveExport = resolve }))
    await byId('requery-CSV').trigger('click')
    await schema().setValue('new_scope')
    resolveExport(requery)
    await flushPromises()
    expect(files).toHaveLength(0)
    let resolveQuery
    api.executeWorkbenchSql.mockReturnValueOnce(new Promise(resolve => { resolveQuery = resolve }))
    await byId('execute').trigger('click')
    wrapper.getComponent(ElSelect).vm.$emit('update:modelValue', 9)
    resolveQuery(original)
    await flushPromises()
    expect(wrapper.find('.result-panel').exists()).toBe(false)
    expect(byId('requery').text()).toContain('other')
    expect(schema().element.value).toBe('')
  })
})

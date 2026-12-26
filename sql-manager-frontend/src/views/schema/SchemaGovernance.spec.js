import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import ElementPlus, { ElSelect } from 'element-plus'
import zh from '@/i18n/locales/zh-CN'
import en from '@/i18n/locales/en-US'
import { applySchemaDdl, dryRunSchemaDdl, getSchemaDictionary, getSchemaErGraph, listSchemaBaselines, runSchemaDiff } from '@/api/workbench'
import { getSourceList } from '@/api/datasource'
import SchemaGovernance from './SchemaGovernance.vue'

const user = vi.hoisted(() => ({ canOperate: true }))
vi.mock('@/stores/user', () => ({ useUserStore: () => user }))
vi.mock('@/api/datasource', () => ({ getSourceList: vi.fn() }))
vi.mock('@/api/workbench', () => ({
  applySchemaDdl: vi.fn(), dryRunSchemaDdl: vi.fn(), runSchemaDiff: vi.fn(), listSchemaBaselines: vi.fn(),
  getSchemaDictionary: vi.fn(), getSchemaErGraph: vi.fn()
}))

let wrapper
const dryRun = '[data-testid="schema-ddl-dryrun-btn"]'
const apply = '[data-testid="schema-ddl-apply-btn"]'
const alter = 'ALTER TABLE "orders" ALTER COLUMN "qty" SET NOT NULL;'

function diff(nullCount, blockedReason) {
  const blocked = Boolean(blockedReason)
  const ddl = blocked ? [] : [alter]
  return {
    blocked, ddlStatements: ddl, modifiedTableCount: 1, addedTableCount: 0, droppedTableCount: 0,
    tables: [{
      tableName: 'orders', changeType: 'MODIFIED', ddl,
      columnChanges: [{ columnName: 'qty', lockMode: 'ACCESS EXCLUSIVE', nullabilityAction: 'SET NOT NULL', nullCount, blockedReason }]
    }]
  }
}

async function open(locale) {
  const i18n = createI18n({ legacy: false, locale, messages: { 'zh-CN': zh, 'en-US': en } })
  wrapper = mount(SchemaGovernance, { global: { plugins: [i18n, ElementPlus], stubs: { VueFlow: true } } })
  await flushPromises()
  if (!user.canOperate) return
  const selects = wrapper.findAllComponents(ElSelect)
  selects[0].vm.$emit('update:modelValue', 1)
  selects[1].vm.$emit('update:modelValue', 2)
  await flushPromises()
}

async function compare(result) {
  runSchemaDiff.mockResolvedValueOnce(result)
  await wrapper.get('.gov-toolbar button').trigger('click')
  await flushPromises()
  expect(runSchemaDiff).toHaveBeenCalledWith(expect.objectContaining({ sourceDatasourceId: 1, targetDatasourceId: 2 }))
}

beforeEach(() => {
  user.canOperate = true
  getSourceList.mockResolvedValue([{ id: 1, name: 'A' }, { id: 2, name: 'B' }])
  listSchemaBaselines.mockResolvedValue([])
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} })
})
afterEach(() => {
  wrapper?.unmount()
  vi.unstubAllGlobals()
  vi.resetAllMocks()
})

describe('schema catalog visibility', () => {
  it('reuses the namespace resolved by the comparison when inspecting and applying DDL', async () => {
    await open('zh-CN')
    const plan = { ...diff(0), targetSchema: 'resolved' }
    await compare(plan)
    dryRunSchemaDdl.mockResolvedValueOnce({ statements: plan.ddlStatements, destructive: false, confirmToken: 'preview' })
    await wrapper.get(dryRun).trigger('click')
    await flushPromises()
    expect(dryRunSchemaDdl).toHaveBeenCalledWith(expect.objectContaining({ schemaName: 'resolved' }))
    await wrapper.get(apply).trigger('click')
    await flushPromises()
    expect(applySchemaDdl).toHaveBeenCalledWith(expect.objectContaining({ schemaName: 'resolved' }))
  })

  it('separates review-only suggestions from executable statements and clears stale counts', async () => {
    await open('zh-CN')
    const review = '[data-testid="schema-review-only"]'
    const preview = '-- REVIEW BEFORE EXECUTE: ALTER TABLE orders DROP COLUMN price;'
    await compare({ ...diff(0), combinedDdl: preview, reviewOnlyCount: 2, ddlStatements: [] })
    expect(wrapper.get(review).text()).toContain('2')
    expect(wrapper.find(dryRun).exists()).toBe(false)
    await compare({ ...diff(0), combinedDdl: preview + '\n' + alter, reviewOnlyCount: 1 })
    expect(wrapper.get(review).text()).toContain('1')
    dryRunSchemaDdl.mockResolvedValueOnce({ statements: [alter], destructive: false, confirmToken: 'preview' })
    await wrapper.get(dryRun).trigger('click')
    await flushPromises()
    expect(dryRunSchemaDdl).toHaveBeenCalledWith(expect.objectContaining({ statements: [alter] }))
    await compare({ ...diff(0), reviewOnlyCount: 0 })
    expect(wrapper.find(review).exists()).toBe(false)
    await compare(diff(0))
    expect(wrapper.find(review).exists()).toBe(false)
  })

  it('clears dictionary downloads when switching source and discards slow responses from another schema', async () => {
    await open('zh-CN')
    const dictionary = wrapper.get('#pane-dictionary')
    const source = dictionary.getComponent(ElSelect)
    source.vm.$emit('update:modelValue', 1)
    getSchemaDictionary.mockResolvedValueOnce({ markdown: 'dictionary A' })
    await dictionary.get('button').trigger('click')
    await flushPromises()
    expect(dictionary.text()).toContain('dictionary A')
    expect(dictionary.text()).toContain(zh.schemaGov.downloadMd)
    source.vm.$emit('update:modelValue', 2)
    await flushPromises()
    expect(dictionary.text()).not.toContain('dictionary A')
    expect(dictionary.text()).not.toContain(zh.schemaGov.downloadMd)
    let finish
    getSchemaDictionary.mockReturnValueOnce(new Promise(resolve => { finish = resolve }))
    await dictionary.get('button').trigger('click')
    await dictionary.get('input[placeholder="' + zh.schemaGov.sourceSchema + '"]').setValue('other')
    getSchemaDictionary.mockResolvedValueOnce({ markdown: 'current' })
    await dictionary.get('button').trigger('click')
    await flushPromises()
    finish({ markdown: 'obsolete' })
    await flushPromises()
    expect(dictionary.text()).toContain('current')
    expect(dictionary.text()).not.toContain('obsolete')
  })

  it('keeps full foreign key names available outside the fixed gaps between ER tables', async () => {
    await open('en-US')
    const er = wrapper.get('#pane-er')
    er.getComponent(ElSelect).vm.$emit('update:modelValue', 1)
    const edge = { id: 'fk_1', source: 'orders', target: 'customers', label: 'billing_customer_identifier -> customer_id' }
    getSchemaErGraph.mockResolvedValueOnce({ nodes: [{ id: 'orders' }, { id: 'customers' }], edges: [edge], omittedRelationCount: 3 })
    await er.get('button').trigger('click')
    await flushPromises()
    expect(er.get('[data-testid="schema-er-omitted"]').text()).toContain('3')
    const relation = er.get('.er-relations li').text()
    expect(relation).toContain('orders → customers')
    expect(relation).toContain(edge.label)
    const flow = er.getComponent({ name: 'VueFlow' })
    expect(flow.props('fitViewOnInit')).toBe(true)
    // Four table columns, 320px apart, inside the 249px mobile canvas.
    expect(flow.props('minZoom')).toBeLessThanOrEqual(249 / (3 * 320 + 244))
    const rendered = flow.props('edges')[0]
    expect(rendered).toMatchObject({ id: 'fk_1', source: 'orders', target: 'customers', label: '1' })
    expect(rendered.ariaLabel).toContain(edge.label)
    er.getComponent(ElSelect).vm.$emit('update:modelValue', 2)
    await flushPromises()
    expect(er.find('.er-relations').exists()).toBe(false)
    expect(er.find('[data-testid="schema-er-omitted"]').exists()).toBe(false)
  })

  it('shows an empty result instead of an unresponsive canvas when the schema has no tables', async () => {
    await open('en-US')
    const er = wrapper.get('#pane-er')
    er.getComponent(ElSelect).vm.$emit('update:modelValue', 1)
    getSchemaErGraph.mockResolvedValueOnce({ nodes: [], edges: [] })
    await er.get('button').trigger('click')
    await flushPromises()
    expect(er.find('.er-canvas-wrap').exists()).toBe(false)
    expect(er.get('.el-empty').text()).toContain(en.schemaGov.noErTables)
  })

  it('clears the ER graph on schema edits and ignores an older source after switching back', async () => {
    await open('zh-CN')
    const er = wrapper.get('#pane-er')
    const source = er.getComponent(ElSelect)
    source.vm.$emit('update:modelValue', 1)
    getSchemaErGraph.mockResolvedValueOnce({ nodes: [{ id: 'orders' }], edges: [] })
    await er.get('button').trigger('click')
    await flushPromises()
    expect(er.find('.er-canvas-wrap').exists()).toBe(true)
    await er.get('input[placeholder="' + zh.schemaGov.sourceSchema + '"]').setValue('other')
    expect(er.find('.er-canvas-wrap').exists()).toBe(false)
    let finish
    getSchemaErGraph.mockReturnValueOnce(new Promise(resolve => { finish = resolve }))
    await er.get('button').trigger('click')
    source.vm.$emit('update:modelValue', 2)
    source.vm.$emit('update:modelValue', 1)
    finish({ nodes: [{ id: 'outdated' }], edges: [] })
    await flushPromises()
    expect(er.find('.er-canvas-wrap').exists()).toBe(false)
  })

  it('shows read-only baselines without requesting the restricted source catalog', async () => {
    user.canOperate = false
    listSchemaBaselines.mockResolvedValue([{ id: 'baseline-one', schemaName: 'orders' }])
    await open('zh-CN')
    expect(getSourceList).not.toHaveBeenCalled()
    expect(wrapper.findAllComponents(ElSelect)).toHaveLength(0)
    expect(wrapper.text()).toContain(zh.schemaGov.viewerHint)
    expect(wrapper.text()).not.toContain(zh.wizard.sourcesUnavailable)
    expect(listSchemaBaselines).not.toHaveBeenCalled()
    const refresh = wrapper.get('[data-testid="schema-baselines-refresh-btn"]')
    const input = wrapper.get('input[aria-label="' + zh.schemaGov.authorizedSourceId + '"]')
    expect(refresh.element.disabled).toBe(true)
    await input.setValue('-1')
    expect(refresh.element.disabled).toBe(true)
    await input.setValue('12')
    await refresh.trigger('click')
    await flushPromises()
    expect(listSchemaBaselines.mock.calls).toEqual([[{ datasourceId: 12 }]])
    expect(wrapper.get('[data-testid="schema-baselines-table"]').text()).toContain('orders')
    await input.setValue('')
    expect(wrapper.text()).not.toContain('orders')
    expect(refresh.element.disabled).toBe(true)
    expect(runSchemaDiff).not.toHaveBeenCalled()
    expect(applySchemaDdl).not.toHaveBeenCalled()
  })

  it('always scopes baseline history and discards results for a previous selection', async () => {
    await open('zh-CN')
    expect(listSchemaBaselines).not.toHaveBeenCalled()
    const selector = wrapper.findAllComponents(ElSelect).at(-1)
    const refresh = wrapper.get('[data-testid="schema-baselines-refresh-btn"]')
    expect(refresh.element.disabled).toBe(true)
    let finish
    listSchemaBaselines.mockReturnValueOnce(new Promise(resolve => { finish = resolve }))
    selector.vm.$emit('update:modelValue', 1)
    await flushPromises()
    await refresh.trigger('click')
    selector.vm.$emit('update:modelValue', 2)
    await flushPromises()
    listSchemaBaselines.mockResolvedValueOnce([{ id: 'b2', schemaName: 'latest-schema' }])
    await refresh.trigger('click')
    await flushPromises()
    finish([{ id: 'b1', schemaName: 'previous-schema' }])
    await flushPromises()
    expect(listSchemaBaselines.mock.calls).toEqual([[{ datasourceId: 1 }], [{ datasourceId: 2 }]])
    expect(wrapper.text()).toContain('latest-schema')
    expect(wrapper.text()).not.toContain('previous-schema')
  })

  it('distinguishes failed catalog loading for an operator from read-only mode', async () => {
    getSourceList.mockRejectedValueOnce(new Error('unavailable'))
    await open('zh-CN')
    expect(wrapper.text()).toContain(zh.wizard.sourcesUnavailable)
    expect(wrapper.text()).not.toContain(zh.schemaGov.viewerHint)
  })
})

describe('PostgreSQL temporal precision preflight', () => {
  it.each([['zh-CN', '舍入'], ['en-US', 'round']])('explains precision loss and requires confirmation in %s', async (locale, wording) => {
    await open(locale)
    const statements = ['ALTER TABLE "orders" ALTER COLUMN "qty" TYPE timestamp(3), ALTER COLUMN "qty" DROP NOT NULL;']
    const plan = diff(0)
    plan.ddlStatements = statements
    plan.tables[0].ddl = statements
    plan.tables[0].columnChanges = [{
      columnName: 'qty', lockMode: 'ACCESS EXCLUSIVE', nullabilityAction: 'DROP NOT NULL',
      beforeType: 'timestamp(6) NOT NULL', afterType: 'timestamp(3) NULL'
    }]
    await compare(plan)
    expect(wrapper.get('[data-testid="schema-ddl-impact"]').text()).toContain('timestamp(6) NOT NULL → timestamp(3) NULL')
    dryRunSchemaDdl.mockResolvedValueOnce({ statements, destructive: true, temporalPrecisionReview: true, confirmToken: 'preview' })
    await wrapper.get(dryRun).trigger('click')
    await flushPromises()
    const inspection = wrapper.get('[data-testid="schema-ddl-inspection"]')
    expect(inspection.text()).toContain(wording)
    expect(inspection.text()).not.toContain('DROP / TRUNCATE')
    expect(wrapper.get(apply).element.disabled).toBe(true)
    await wrapper.get(apply).trigger('click')
    expect(applySchemaDdl).not.toHaveBeenCalled()
    await inspection.get('input[type="checkbox"]').setValue(true)
    expect(wrapper.get(apply).element.disabled).toBe(false)
    await wrapper.get(apply).trigger('click')
    await flushPromises()
    expect(applySchemaDdl).toHaveBeenCalledWith(expect.objectContaining({
      datasourceId: 2, statements, confirmDestructive: true, confirmToken: 'preview'
    }))
    expect(listSchemaBaselines.mock.calls).toEqual([[{ datasourceId: 2 }]])
    expect(wrapper.find(apply).exists()).toBe(false)
  })

  it('does not hide a second destructive change in a mixed batch', async () => {
    await open('zh-CN')
    await compare(diff(0))
    dryRunSchemaDdl.mockResolvedValueOnce({ destructive: true, temporalPrecisionReview: true, otherDestructive: true })
    await wrapper.get(dryRun).trigger('click')
    await flushPromises()
    const text = wrapper.get('[data-testid="schema-ddl-inspection"]').text()
    expect(text).toContain('舍入')
    expect(text).toContain(zh.schemaGov.destructiveWarning)
  })

  it('preserves the destructive warning for other changes', async () => {
    await open('zh-CN')
    await compare(diff(0))
    dryRunSchemaDdl.mockResolvedValueOnce({ destructive: true })
    await wrapper.get(dryRun).trigger('click')
    await flushPromises()
    expect(wrapper.get('[data-testid="schema-ddl-inspection"]').text()).toContain(zh.schemaGov.destructiveWarning)
  })
})

describe('PostgreSQL nullability preflight', () => {
  it('shows actual blockers, suppresses execution and ignores a stale successful inspection', async () => {
    await open('zh-CN')
    await compare(diff(0))
    expect(wrapper.text()).toContain('ACCESS EXCLUSIVE')
    expect(wrapper.text()).toContain('orders.qty')
    expect(wrapper.text()).toContain('NULL: 0')
    let complete
    dryRunSchemaDdl.mockImplementationOnce(() => new Promise(resolve => { complete = resolve }))
    await wrapper.get(dryRun).trigger('click')
    await compare(diff(2, 'NULL_BACKFILL_REQUIRED'))
    complete({ statements: [alter] })
    await flushPromises()
    expect(wrapper.text()).toContain('NULL: 2')
    expect(wrapper.text()).toContain('独立回填')
    expect(wrapper.find(dryRun).exists()).toBe(false)
    expect(wrapper.find(apply).exists()).toBe(false)
    expect(wrapper.text()).not.toContain(zh.schemaGov.safeDdlNotice)
    expect(applySchemaDdl).not.toHaveBeenCalled()
  })

  it('never treats an unknown count as zero; a new comparison can be inspected normally', async () => {
    await open('en-US')
    await compare(diff(undefined, 'NULL_COUNT_UNAVAILABLE'))
    expect(wrapper.text()).toContain('could not verify')
    expect(wrapper.text()).not.toContain('NULL: 0')
    expect(wrapper.find(dryRun).exists()).toBe(false)
    await compare(diff(0))
    dryRunSchemaDdl.mockResolvedValueOnce({ statements: [alter] })
    await wrapper.get(dryRun).trigger('click')
    await flushPromises()
    expect(wrapper.find(apply).exists()).toBe(true)
    await wrapper.get(`input[placeholder="${en.schemaGov.targetSchema}"]`).setValue('other')
    expect(wrapper.find(apply).exists()).toBe(false)
    expect(wrapper.find(dryRun).exists()).toBe(false)
  })
})

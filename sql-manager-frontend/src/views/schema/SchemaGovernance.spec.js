import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import ElementPlus, { ElSelect } from 'element-plus'
import zh from '@/i18n/locales/zh-CN'
import en from '@/i18n/locales/en-US'
import { applySchemaDdl, dryRunSchemaDdl, listSchemaBaselines, runSchemaDiff } from '@/api/workbench'
import { getSourceList } from '@/api/datasource'
import SchemaGovernance from './SchemaGovernance.vue'

const user = vi.hoisted(() => ({ canOperate: true }))
vi.mock('@/stores/user', () => ({ useUserStore: () => user }))
vi.mock('@/api/datasource', () => ({ getSourceList: vi.fn() }))
vi.mock('@/api/workbench', () => ({
  applySchemaDdl: vi.fn(), dryRunSchemaDdl: vi.fn(), runSchemaDiff: vi.fn(), listSchemaBaselines: vi.fn()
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

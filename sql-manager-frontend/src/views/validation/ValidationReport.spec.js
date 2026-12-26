import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import i18n, { setLocale, translate } from '@/i18n'
import ValidationReport from './ValidationReport.vue'
import { getValidationReport, getValidationReports, getValidationReportById, getValidationRepairs, previewValidationRepair, repairDiff, runStandaloneValidation, getValidationRepairSql } from '@/api/validation'

vi.mock('@/api/validation', () => ({
  getValidationReport: vi.fn(),
  getValidationReports: vi.fn(),
  getValidationReportById: vi.fn(),
  startValidation: vi.fn(),
  cancelValidationReport: vi.fn(),
  repairDiff: vi.fn(),
  getValidationRepairs: vi.fn(),
  getValidationRepair: vi.fn(),
  previewValidationRepair: vi.fn(),
  applyValidationRepair: vi.fn(),
  runStandaloneValidation: vi.fn(),
  getValidationRepairSql: vi.fn()
}))

const context = vi.hoisted(() => ({ taskId: '11', canOperate: true }))
vi.mock('@/stores/user', () => ({ useUserStore: () => context }))

vi.mock('vue-router', () => ({
  useRoute: () => ({ params: { taskId: context.taskId } })
}))

vi.mock('@/utils/confirm', () => ({
  confirmDanger: vi.fn().mockResolvedValue(true)
}))

const mounted = []

async function renderReport(overrides = {}, { isMobile = false } = {}) {
  const report = {
    id: 7,
    taskId: 11,
    checkType: 1,
    result: 2,
    srcCount: 10,
    destCount: 9,
    diffCount: 1,
    diffDetail: null,
    durationMs: 12,
    createTime: '2026-10-31 10:00:00',
    ...overrides
  }
  getValidationReport.mockResolvedValue(report)
  getValidationReports.mockResolvedValue({ records: [report], total: 1, current: 1, size: 20 })
  getValidationReportById.mockResolvedValue(report)
  const wrapper = mount(ValidationReport, {
    global: {
      plugins: [ElementPlus, i18n],
      provide: { isMobile },
      mocks: { $router: { back: vi.fn() } }
    }
  })
  mounted.push(wrapper)
  await flushPromises()
  return wrapper
}

describe('校验报告的结论与能力边界', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    context.taskId = '11'
    context.canOperate = true
    getValidationRepairs.mockResolvedValue([])
    setLocale('zh-CN')
  })

  afterEach(() => {
    mounted.splice(0).forEach((wrapper) => wrapper.unmount())
  })

  it('独立校验入口只提供双表校验，避免提交空任务 ID', async () => {
    context.taskId = undefined
    const wrapper = await renderReport()
    expect(wrapper.find('.standalone-form').exists()).toBe(true)
    expect(wrapper.find('[data-testid="open-standalone-validation"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain(translate('validation.startJob'))
    expect(wrapper.find('.report-history').exists()).toBe(false)
    expect(getValidationReports).not.toHaveBeenCalled()
  })

  it('独立比对只展示当前输入的结果和导出内容，保留零并标记未知计数', async () => {
    context.taskId = undefined
    const wrapper = await renderReport()
    const run = wrapper.get('[data-testid="run-standalone-btn"]')
    expect(run.element.disabled).toBe(true)
    const [source, target] = wrapper.findAll('.standalone-form input[type="text"]:not([inputmode="numeric"])')
    await source.setValue('sales.orders')
    await target.setValue('archive.orders')
    runStandaloneValidation.mockResolvedValueOnce({ jobId: 'first', status: 'MISMATCH', sourceCount: 0, targetCount: -1, diffCount: null })
    await wrapper.get('.standalone-form').trigger('submit')
    await flushPromises()
    expect(runStandaloneValidation).toHaveBeenCalledWith(expect.objectContaining({ sourceSchema: 'sales', targetSchema: 'archive', targetTable: 'orders' }))
    const counts = wrapper.findAll('.standalone-result .el-descriptions__content').slice(-3)
    expect(counts.map(cell => cell.text())).toEqual(['0', translate('validation.undetermined'), translate('validation.undetermined')])
    let finishExport
    getValidationRepairSql.mockReturnValueOnce(new Promise(resolve => { finishExport = resolve }))
    await wrapper.get('[data-testid="export-repair-sql-btn"]').trigger('click')
    expect(getValidationRepairSql).toHaveBeenCalledWith('first')
    await source.setValue('new.orders')
    finishExport({ sql: 'old' })
    await flushPromises()
    expect(wrapper.find('.standalone-result').exists()).toBe(false)
    expect(wrapper.find('[data-testid="export-repair-sql-btn"]').exists()).toBe(false)
    runStandaloneValidation.mockResolvedValueOnce({ jobId: 'second', status: 'MATCHED', sourceCount: 0, targetCount: 0, diffCount: 0 })
    await wrapper.get('.standalone-form').trigger('submit')
    await flushPromises()
    expect(wrapper.get('.standalone-result').text()).toContain(translate('validation.standalone.match'))
    expect(wrapper.find('[data-testid="standalone-repair-sql"]').exists()).toBe(false)
    runStandaloneValidation.mockRejectedValueOnce(new Error('offline'))
    await wrapper.get('.standalone-form').trigger('submit')
    await flushPromises()
    expect(wrapper.find('.standalone-result').exists()).toBe(false)
  })

  async function openFromTask() {
    const wrapper = await renderReport()
    await wrapper.get('[data-testid="open-standalone-validation"]').trigger('click')
    await flushPromises()
    const fields = wrapper.findAll('.standalone-form input[type="text"]:not([inputmode="numeric"])')
    await fields[0].setValue('sales.orders')
    await fields[1].setValue('backup.orders')
    return { wrapper, fields, form: wrapper.get('.standalone-form') }
  }

  it.each([
    ['SCHEMA_INDICATOR', { diffCount: 1 }, 'schemaMismatch'],
    ['ROW_COUNT_DELTA', { rowCountDelta: 5 }, 'rowCountDelta'],
    ['EXACT_ROWS', { exactDiffCount: 0, detail: { coverageMode: 'FULL', scanComplete: true } }, 'exactDiffCount'],
    ['SAMPLED_ROWS', { sampleDiffCount: 3, detail: { coverageMode: 'BOUNDED_SAMPLE', scanComplete: false } }, 'sampleDiffCount']
  ])('按 %s 显示比对范围，结构标记与行数分开', async (diffCountKind, facts, key) => {
    const { wrapper, form } = await openFromTask()
    runStandaloneValidation.mockResolvedValueOnce({ jobId: 'compare', repairSqlAvailable: false, diffCountKind, ...facts })
    await form.trigger('submit')
    await flushPromises()
    const result = wrapper.get('.standalone-result')
    expect(result.text()).toContain(translate(`dfFacts.${key}`))
    expect(result.text()).not.toContain(translate('validation.diffCount') + '1')
    if (key !== 'schemaMismatch') expect(result.text()).toContain(translate(`dfFacts.${key}`) + facts[key])
    expect(wrapper.find('[data-testid="export-repair-sql-btn"]').exists()).toBe(false)
  })

  it('导出失败或收到其他作业的 SQL 时清空旧结果', async () => {
    const { wrapper, form } = await openFromTask()
    runStandaloneValidation.mockResolvedValueOnce({ jobId: 'current', repairSqlAvailable: true })
    await form.trigger('submit')
    await flushPromises()
    const button = wrapper.get('[data-testid="export-repair-sql-btn"]')
    getValidationRepairSql.mockResolvedValueOnce({ jobId: 'current', sql: '-- previous' })
      .mockRejectedValueOnce(new Error('offline'))
      .mockResolvedValueOnce({ jobId: 'other', sql: '-- wrong' })
    for (const expected of ['-- previous', null, null]) {
      await button.trigger('click')
      await flushPromises()
      const sql = wrapper.find('.standalone-sql-box')
      expect(sql.exists() ? sql.text() : null).toBe(expected)
    }
  })

  it('保留数据源 ID 的原始输入，禁止提交被舍入的值或沿用旧结果', async () => {
    const { wrapper, form } = await openFromTask()
    const [source, target] = form.findAll('input[inputmode="numeric"]')
    runStandaloneValidation.mockResolvedValueOnce({ jobId: 'current', repairSqlAvailable: true })
    await form.trigger('submit')
    await flushPromises()
    expect(wrapper.find('.standalone-result').exists()).toBe(true)
    for (const [field, input] of [[source, '0'], [source, '12.7'], [target, '5e2'], [target, '9007199254740993']]) {
      await field.setValue(input)
      await field.trigger('blur')
      expect(wrapper.find('.standalone-result').exists()).toBe(false)
      expect(field.element.value).toBe(input)
      expect(field.attributes('aria-invalid')).toBe('true')
      await form.trigger('submit')
      expect(runStandaloneValidation).toHaveBeenCalledTimes(1)
      await field.setValue('12')
    }
    runStandaloneValidation.mockResolvedValueOnce({ jobId: 'next' })
    await form.trigger('submit')
    expect(runStandaloneValidation).toHaveBeenLastCalledWith(expect.objectContaining({ sourceDataSourceId: 12, targetDataSourceId: 12 }))
  })

  it('表名限定为单段或两段，主键限定单段，错误时阻止表单提交', async () => {
    const { wrapper, fields, form } = await openFromTask()
    for (const [index, value] of [[0, 'a..b'], [1, 'table.'], [1, 'a'.repeat(129)], [2, 't.id']]) {
      await fields[index].setValue(value)
      await form.trigger('submit')
      expect(wrapper.get('[data-testid="run-standalone-btn"]').element.disabled).toBe(true)
      expect(wrapper.find('[aria-invalid="true"]').exists()).toBe(true)
      expect(runStandaloneValidation).not.toHaveBeenCalled()
      await fields[index].setValue('orders_1$')
    }
    expect(wrapper.get('[data-testid="run-standalone-btn"]').element.disabled).toBe(false)
  })

  it('只读账号能看任务报告，隐藏独立双表校验和任务发起操作', async () => {
    context.canOperate = false
    const wrapper = await renderReport()
    expect(wrapper.find('[data-testid="open-standalone-validation"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain(translate('validation.startJob'))
    expect(wrapper.find('.report-history').exists()).toBe(true)
    expect(wrapper.find('.el-result').exists()).toBe(true)
  })

  it('历史报告提示重新校验并禁用修复预览', async () => {
    const wrapper = await renderReport()
    const repairButton = wrapper.findAll('button').find((button) => button.text() === translate('validation.repairFlow.preview'))

    expect(repairButton).toBeDefined()
    expect(repairButton.element.disabled).toBe(true)
    expect(wrapper.text()).toContain(translate('validation.repairFlow.legacyHint'))
    await repairButton.trigger('click')
    await flushPromises()
    expect(repairDiff).not.toHaveBeenCalled()
    expect(previewValidationRepair).not.toHaveBeenCalled()
    expect(wrapper.text()).not.toContain('修复任务已提交')
  })

  it.each(['zh-CN', 'en-US'])('窄屏修复记录展示完整前后值，勾选授权后才解除确认提示 %s', async (locale) => {
    setLocale(locale)
    const longValue = 'sample'.repeat(64)
    getValidationRepairs.mockResolvedValueOnce([{
      id: 'preview-11', reportId: 7, taskId: 11, status: 'PREVIEWED', targetState: 'UNTOUCHED',
      sourceRows: 1, targetRows: 1, columns: [{ name: 'value' }],
      changes: [{ key: '9007199254740993', operation: 'UPDATE',
        before: [{ type: 'STRING', value: null }], after: [{ type: 'STRING', value: longValue }] }]
    }])
    const wrapper = await renderReport({ status: 'SUCCEEDED', scope: { executionGeneration: 0 } }, { isMobile: true })
    const review = wrapper.findAll('button').find(button => button.text() === translate('validation.repairFlow.review'))
    await review.trigger('click')
    await flushPromises()

    const values = wrapper.findAll('.repair-change dd').map(item => item.text())
    expect(values).toEqual(['9007199254740993', translate('validation.repairFlow.update'),
      'value (STRING) = NULL', 'value (STRING) = ' + JSON.stringify(longValue)])
    const authorization = wrapper.get('.repair-authorization')
    expect(authorization.text()).toBe(translate('validation.repairFlow.confirm'))
    const apply = wrapper.get('.repair-footer .el-button--danger')
    expect(apply.element.disabled).toBe(true)
    expect(wrapper.get('.repair-footer [role="status"]').text()).toBe(translate('validation.repairFlow.confirmationRequired'))
    await authorization.get('input').setValue(true)
    expect(wrapper.find('.repair-footer [role="status"]').exists()).toBe(false)
    expect(apply.element.disabled).toBe(false)
    await authorization.get('input').setValue(false)
    expect(apply.element.disabled).toBe(true)
    expect(previewValidationRepair).not.toHaveBeenCalled()
  })

  it('执行失败展示未判定而不展示通过或差异统计', async () => {
    const wrapper = await renderReport({ result: 3, srcCount: null, destCount: null, diffCount: null })

    expect(wrapper.find('.el-result__title').text()).toBe(translate('validation.executionFailed'))
    expect(wrapper.text()).toContain(translate('validation.executionFailedHint'))
    expect(wrapper.find('.el-result__subtitle').text()).not.toContain('差异行数')
    expect(wrapper.text()).not.toContain('校验通过')
    expect(wrapper.text()).not.toContain('校验不通过')
    expect(wrapper.findAll('.el-descriptions__content').slice(1, 4).map((cell) => cell.text()))
      .toEqual(Array(3).fill(translate('validation.undetermined')))
  })

  it.each([null, 0, 99])('未知结论 %s 不能被当成数据不一致', async (result) => {
    const wrapper = await renderReport({ result })

    expect(wrapper.find('.el-result__title').text()).toBe(translate('validation.resultUnknown'))
    expect(wrapper.find('.el-result__subtitle').text()).not.toContain('差异行数')
    expect(wrapper.findAll('.el-descriptions__content').slice(1, 4).map((cell) => cell.text()))
      .toEqual(Array(3).fill(translate('validation.undetermined')))
  })

  it.each([
    [1, '校验通过'],
    [2, '校验不通过']
  ])('保留历史结论 %s 的显示与有效计数', async (result, title) => {
    const wrapper = await renderReport({ result, srcCount: 0, destCount: 0, diffCount: 0 })

    expect(wrapper.find('.el-result__title').text()).toBe(title)
    expect(wrapper.findAll('.el-descriptions__content').slice(1, 4).map((cell) => cell.text()))
      .toEqual(['0', '0', '0'])
  })

  it('历史报告的缺失计数显示未判定而不伪装成零', async () => {
    const wrapper = await renderReport({ srcCount: null, destCount: null, diffCount: null })

    expect(wrapper.findAll('.el-descriptions__content').slice(1, 4).map((cell) => cell.text()))
      .toEqual(Array(3).fill(translate('validation.undetermined')))
  })

  it.each(['not-json', 'null', '{"unexpected":"object"}', '[null]'])('错误明细 %s 不崩溃并明确提示无法读取', async (diffDetail) => {
    const wrapper = await renderReport({ diffDetail })

    expect(wrapper.find('.el-result__title').text()).toBe('校验不通过')
    expect(wrapper.text()).toContain(translate('validation.detailsUnavailable'))
    expect(wrapper.find('.el-table').exists()).toBe(false)
  })
})

import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import i18n, { setLocale, translate } from '@/i18n'
import ValidationReport from './ValidationReport.vue'
import { getValidationReport, getValidationReports, getValidationReportById, getValidationRepairs, previewValidationRepair, repairDiff } from '@/api/validation'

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
  applyValidationRepair: vi.fn()
}))

vi.mock('@/stores/user', () => ({ useUserStore: () => ({ canOperate: true }) }))

vi.mock('vue-router', () => ({
  useRoute: () => ({ params: { taskId: '11' } })
}))

vi.mock('@/utils/confirm', () => ({
  confirmDanger: vi.fn().mockResolvedValue(true)
}))

const mounted = []

async function renderReport(overrides = {}) {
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
    getValidationRepairs.mockResolvedValue([])
    setLocale('zh-CN')
  })

  afterEach(() => {
    mounted.splice(0).forEach((wrapper) => wrapper.unmount())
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

import { describe, expect, it, vi } from 'vitest'
import zhCN from '@/i18n/locales/zh-CN'
import enUS from '@/i18n/locales/en-US'
import { hasTranslation, normalizeLocale, setLocale, translate } from '@/i18n'

function flattenKeys(value, prefix = '') {
  if (value === null || typeof value !== 'object' || Array.isArray(value)) {
    return [prefix]
  }
  return Object.keys(value).flatMap((key) =>
    flattenKeys(value[key], prefix ? `${prefix}.${key}` : key))
}

describe('i18n', () => {
  it('规范化语言别名与回退值', () => {
    expect(normalizeLocale('en')).toBe('en-US')
    expect(normalizeLocale('en_GB')).toBe('en-US')
    expect(normalizeLocale('EN-us')).toBe('en-US')
    expect(normalizeLocale('zh_CN')).toBe('zh-CN')
    expect(normalizeLocale('')).toBe('zh-CN')
    expect(normalizeLocale(undefined)).toBe('zh-CN')
  })

  it('中英文词条键集合完全一致', () => {
    expect(flattenKeys(enUS).sort()).toEqual(flattenKeys(zhCN).sort())
  })

  it.each(['zh-CN', 'en-US'])('renders literal email and version separators in %s alert fields', (locale) => {
    setLocale(locale)
    const errors = vi.spyOn(console, 'error')
    try {
      expect(translate('alerts.endpointPlaceholder')).toContain('ops@example.com')
      expect(translate('alerts.recipientPlaceholder')).toBe('ops@example.com')
      expect(translate('alerts.secretRefPlaceholder')).toContain('@1')
      expect(errors).not.toHaveBeenCalled()
    } finally {
      errors.mockRestore()
    }
  })

  it.each(['zh-CN', 'en-US'])('keeps both the row count and duration in the %s validation summary', (locale) => {
    setLocale(locale)
    for (const count of [0, 1, 23]) {
      const summary = translate('validation.summary', { count, duration: 457 })
      expect(summary).toContain(String(count))
      expect(summary).toContain('457 ms')
    }
  })

  it('wizard filter guidance is localized and preserves the WHERE behavior', () => {
    expect(zhCN.wizard.filterCondition).toBe('过滤条件')
    expect(zhCN.wizard.filterHint).toContain('服务端会再次校验')
    expect(zhCN.wizard.timeRangeHint).toContain('不限时间')
    expect(zhCN.wizard.timeRangeHint).not.toContain('清空字段则整表迁移')
    expect(zhCN.wizard.batchTimeIntro).toContain('仍会应用已配置的过滤条件')
    expect(zhCN.wizard.timeFieldPlaceholder).toContain('留空=不限时间')
    expect(zhCN.wizard.selectOrInput).toContain('不限时间')
    expect(zhCN.wizard.batchTimePerformance).not.toContain('ROWID')
    expect(enUS.wizard.filterCondition).toBe('Filter condition')
    expect(enUS.wizard.filterHint).toContain('server validates again')
    expect(enUS.wizard.timeRangeHint).toContain('any filter')
    expect(enUS.wizard.batchTimeIntro).toContain('any configured filter still applies')
    expect(enUS.wizard.timeFieldPlaceholder).toContain('empty removes the time limit')
    expect(enUS.wizard.selectOrInput).toContain('No time limit')
    expect(enUS.wizard.timePerformanceHint).toContain('depends on the database and primary key')
  })

  it('可解析嵌套键并插值参数', () => {
    setLocale('zh-CN')
    expect(hasTranslation('task.dependencyPlan.targetRelationMissing')).toBe(true)
    // 后端 messageArgs 为 Object[]，序列化成 JSON 数组后按列表插值
    expect(translate('task.dependencyPlan.targetRelationMissing', ['public.order_items']))
      .toContain('public.order_items')
    expect(hasTranslation('not.existing.key')).toBe(false)
  })

  it('切换语言后返回对应文案', () => {
    setLocale('en-US')
    expect(translate('http.timeout')).toContain('timed out')
    setLocale('zh-CN')
    expect(translate('http.timeout')).toContain('超时')
  })
})

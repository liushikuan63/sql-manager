import { describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import RunNodeDiagnostics from './RunNodeDiagnostics.vue'
import { readNodeDiagnostics, runDetailsForDisplay, diagnosticCodeKeys } from './runNodeDiagnostics'
import zh from '@/i18n/locales/zh-CN'
import en from '@/i18n/locales/en-US'

const node = (values = {}) => ({ nodeId: 'real_source', kind: 'FILE_SOURCE', input: 0, output: 0, dropped: 0, rejected: 0, error: null, ...values })
const payload = (values = {}) => ({ version: 1, nodes: [node()], events: [], eventsTruncated: false, ...values })
const event = (values = {}) => ({ seq: 1, code: 'TRANSFORM_VALUE_INVALID', nodeId: 'real_source', ruleIndex: 0, fieldIndex: 0, elapsedMillis: 0, ...values })
const render = (diagnostics, locale = 'zh-CN', options = {}) => mount(RunNodeDiagnostics, { ...options, props: { diagnostics }, global: {
  plugins: [createI18n({ legacy: false, locale, messages: { 'zh-CN': zh, 'en-US': en } })]
} })

describe('bounded node diagnostic presentation', () => {
  it('scrolls the focused table start below the sticky toolbar before keyboard horizontal navigation', async () => {
    const wrapper = render(payload())
    const region = wrapper.get('[role="region"]')
    const scrollIntoView = vi.fn()
    Object.defineProperty(region.element, 'scrollIntoView', { value: scrollIntoView })
    await region.trigger('focus')
    expect(scrollIntoView).toHaveBeenCalledWith({ block: 'start', inline: 'nearest' })
    wrapper.unmount()
  })

  it('keeps focused headers visible through responsive reflow and releases the observer with the table', async () => {
    const observers = []
    vi.stubGlobal('ResizeObserver', class {
      constructor(callback) { this.callback = callback; this.observe = vi.fn(); this.disconnect = vi.fn(); observers.push(this) }
    })
    let wrapper
    try {
      wrapper = render(payload(), 'zh-CN', { attachTo: document.body })
      const region = wrapper.get('[role="region"]').element
      const scrollIntoView = vi.fn()
      Object.defineProperty(region, 'scrollIntoView', { value: scrollIntoView })
      expect(observers[0].observe).toHaveBeenCalledWith(region)
      observers[0].callback()
      expect(scrollIntoView).not.toHaveBeenCalled()
      region.focus()
      scrollIntoView.mockClear()
      observers[0].callback()
      expect(scrollIntoView).toHaveBeenCalledWith({ block: 'start', inline: 'nearest' })
      wrapper.get('summary').element.focus()
      scrollIntoView.mockClear()
      observers[0].callback()
      expect(scrollIntoView).not.toHaveBeenCalled()
      await wrapper.setProps({ diagnostics: null })
      expect(observers[0].disconnect).toHaveBeenCalledTimes(1)
      await wrapper.setProps({ diagnostics: payload() })
      expect(observers).toHaveLength(2)
      wrapper.unmount()
      wrapper = null
      expect(observers[1].disconnect).toHaveBeenCalledTimes(1)
    } finally {
      wrapper?.unmount()
      vi.unstubAllGlobals()
    }
  })

  it('preserves real zero and unresolved inputs without manufacturing rejected records', () => {
    const data = payload({ nodes: [node({ input: 2, output: 1 })] })
    expect(readNodeDiagnostics(data)).toEqual({ state: 'available', nodes: data.nodes, events: [], eventsTruncated: false })
  })

  it.each([null, undefined])('shows absent %s diagnostics as unavailable without node rows', diagnostics => {
    const wrapper = render(diagnostics)
    expect(wrapper.text()).toContain('节点诊断不可用')
    expect(wrapper.find('table').exists()).toBe(false)
    wrapper.unmount()
  })

  it.each([
    ['version type', data => { data.version = '1' }],
    ['unknown root field', data => { data.message = 'PRIVATE_ROW_AND_FIELD_SENTINEL' }],
    ['empty nodes', data => { data.nodes = [] }],
    ['too many nodes', data => { data.nodes = Array.from({ length: 33 }, (_, i) => node({ nodeId: `source_${i}` })) }],
    ['duplicate identity', data => { data.nodes.push(node()) }],
    ['unsafe identity', data => { data.nodes[0].nodeId = 'row value' }],
    ['unknown kind', data => { data.nodes[0].kind = 'SECRET_KIND' }],
    ['null counter', data => { data.nodes[0].input = null }],
    ['string counter', data => { data.nodes[0].output = '0' }],
    ['negative counter', data => { data.nodes[0].rejected = -1 }],
    ['fractional counter', data => { data.nodes[0].input = 0.5 }],
    ['over budget', data => { data.nodes[0].input = 3200033 }],
    ['impossible outcomes', data => { data.nodes[0].output = 1 }],
    ['raw node exception', data => { data.nodes[0].error = { code: 'TRANSFORM_VALUE_INVALID', ruleIndex: 0, fieldIndex: 0, message: 'PRIVATE_ROW_AND_FIELD_SENTINEL' } }],
    ['unknown code', data => { data.events = [event({ code: 'PRIVATE_ROW_AND_FIELD_SENTINEL' })] }],
    ['unknown event node', data => { data.events = [event({ nodeId: 'other_run' })] }],
    ['invalid event sequence', data => { data.events = [event({ seq: 0 })] }],
    ['null elapsed', data => { data.events = [event({ elapsedMillis: null })] }],
    ['descending elapsed', data => { data.events = [event({ elapsedMillis: 2 }), event({ seq: 2, elapsedMillis: 1 })] }],
    ['global event field', data => { data.events = [event({ nodeId: null })] }],
    ['invalid field index', data => { data.events = [event({ fieldIndex: 256 })] }],
    ['excess events', data => { data.events = Array.from({ length: 9 }, (_, i) => event({ seq: i + 1 })) }],
    ['invalid truncation', data => { data.eventsTruncated = true }]
  ])('rejects %s instead of rendering unsafe or fabricated values', (_label, change) => {
    const data = payload(); change(data)
    expect(readNodeDiagnostics(data)).toEqual({ state: 'invalid', nodes: [], events: [], eventsTruncated: false })
  })

  it('displays zero rule/field indices, safe events and truncation in both languages', () => {
    for (const [locale, rule, field, truncation] of [['zh-CN', '规则索引 0', '字段索引 0', '后续事件已截断'], ['en-US', 'Rule index 0', 'Field index 0', 'later events were truncated']]) {
      const wrapper = render(payload({ events: Array.from({ length: 8 }, (_, i) => event({ seq: i + 1 })), eventsTruncated: true }), locale)
      expect(wrapper.findAll('tbody td.numeric').map(cell => cell.text())).toEqual(['0', '0', '0', '0'])
      expect(wrapper.text()).toContain(rule); expect(wrapper.text()).toContain(field); expect(wrapper.text()).toContain(truncation)
      expect(wrapper.get('[role="region"]').attributes('tabindex')).toBe('0')
      expect(wrapper.get('th[scope="row"]').text()).toBe('real_source')
      expect(wrapper.findAll('li')).toHaveLength(8)
      wrapper.unmount()
    }
  })

  it('does not render unknown versions or their raw private payloads', () => {
    const data = payload({ version: 2, rawException: 'PRIVATE_ROW_AND_FIELD_SENTINEL' })
    const wrapper = render(data)
    expect(wrapper.text()).toContain('诊断版本暂不支持')
    expect(wrapper.text()).not.toContain('PRIVATE_ROW_AND_FIELD_SENTINEL')
    expect(wrapper.find('table').exists()).toBe(false)
    wrapper.unmount()
  })

  it('omits raw diagnostics from technical details without mutating the response', () => {
    const original = { id: 'run', resultSummary: { readRows: 0 }, nodeDiagnostics: payload({ rawException: 'PRIVATE_ROW_AND_FIELD_SENTINEL' }) }
    expect(runDetailsForDisplay(original)).toEqual({ id: 'run', resultSummary: { readRows: 0 } })
    expect(original.nodeDiagnostics.rawException).toBe('PRIVATE_ROW_AND_FIELD_SENTINEL')
  })
})
describe('LOOKUP and JOIN runtime diagnostics', () => {
  it.each(['LOOKUP', 'JOIN'])('accepts %s node counters instead of hiding the whole panel', kind => {
    const data = payload({ nodes: [node({ kind, input: 4, output: 4 })] })
    expect(readNodeDiagnostics(data)).toEqual({ state: 'available', nodes: data.nodes, events: [], eventsTruncated: false })
  })

  it('maps all four v3/v4 codes to labelled messages in both locales', () => {
    const cases = [
      ['LOOKUP_DUPLICATE_KEY', 'Duplicate lookup key', '查找侧重复键'],
      ['LOOKUP_LIMIT_EXCEEDED', 'Lookup materialization budget exceeded', '查找侧超出物化预算'],
      ['JOIN_CARDINALITY_EXCEEDED', 'Join cardinality limit exceeded', '连接超出基数上限'],
      ['JOIN_LIMIT_EXCEEDED', 'Right-side materialization budget exceeded', '右侧超出物化预算']
    ]
    expect(Object.keys(diagnosticCodeKeys)).toEqual(expect.arrayContaining(cases.map(([code]) => code)))
    for (const [code, english, chinese] of cases) {
      // LOOKUP/JOIN failures never leak a rule or field index.
      const data = payload({ events: [event({ code, ruleIndex: null, fieldIndex: null })] })
      for (const [locale, label] of [['zh-CN', chinese], ['en-US', english]]) {
        const component = render(data, locale)
        expect(component.text()).toContain(label)
        component.unmount()
      }
    }
  })
})
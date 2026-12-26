import { mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import { describe, expect, it } from 'vitest'
import zh from '@/i18n/locales/zh-CN'
import en from '@/i18n/locales/en-US'
import DagNodeConfigForm from './DagNodeConfigForm.vue'
import { emptyFileDagConfig, outboundSinkKinds, parseFileDagJson, validFileDagConfig, validPredicate } from './flowDefinition'

const info = { inputs: { in: ['id', 'sku', 'qty'] }, output: [], targets: ['key', 'product', 'quantity'], issues: [] }
const stubs = { ElButton: { template: '<button type="button"><slot /></button>' } }
const byTest = name => `[data-testid="${name}"]`
function render(kind, config, props = {}, locale = 'zh-CN') {
  const node = { id: 'n', kind, config }
  const i18n = createI18n({ legacy: false, locale, messages: { 'zh-CN': zh, 'en-US': en } })
  const wrapper = mount(DagNodeConfigForm, {
    props: { node, fieldInfo: info, ...props,
      'onUpdate:config': next => wrapper.setProps({ node: { ...wrapper.props('node'), config: next } }) },
    global: { plugins: [i18n], stubs },
    slots: { 'json-fallback': '<textarea data-testid="raw-config" />' }
  })
  const get = name => wrapper.get(byTest(name))
  const options = name => wrapper.findAll(`datalist[id="${get(name).attributes('list')}"] option`).map(option => option.attributes('value'))
  const saved = () => parseFileDagJson(JSON.stringify(wrapper.props('node').config))
  return { wrapper, get, options, saved }
}

describe('DAG node form with real port fields', () => {
  it.each(outboundSinkKinds)('shows publisher limits and preserves omitted and explicit %s budgets', async kind => {
    const config = emptyFileDagConfig(kind)
    delete config.batchSize
    delete config.timeoutSeconds
    const { get, saved } = render(kind, config)
    const batch = get(kind === 'HTTP_SINK' ? 'http-sink-batch-size' : 'outbound-batch-size')
    const timeout = get('outbound-timeout-seconds')
    expect(batch.element.value).toBe(kind === 'HTTP_SINK' ? '50' : '100')
    expect(timeout.element.value).toBe(kind === 'HTTP_SINK' ? '30' : '60')
    expect(batch.attributes('max')).toBe('500')
    expect(timeout.attributes('max')).toBe('300')
    expect(saved()).toEqual(config)
    await batch.setValue('0')
    await timeout.setValue('301')
    expect(saved()).toMatchObject({ batchSize: 0, timeoutSeconds: 301 })
    expect(validFileDagConfig(kind, saved(), true)).toBe(false)
    await batch.setValue('500')
    await timeout.setValue('300')
    expect(validFileDagConfig(kind, saved(), true)).toBe(true)
    await batch.setValue('')
    await timeout.setValue('')
    expect(saved()).toEqual(config)
  })

  it('appends checked columns as one undoable update, reuses blank rows and keeps renames and order', async () => {
    const original = { mappings: [{ source: 'id', target: 'key' }, { source: '', target: '' }] }
    const { get, options, saved, wrapper } = render('MAP', original)
    expect(options('dag-map-source-0')).toEqual(info.inputs.in)
    expect(options('dag-map-target-0')).toEqual(info.targets)
    await get('dag-map-check-2').setValue(true)
    expect(wrapper.emitted('update:config')).toBeUndefined()
    await get('dag-map-apply').trigger('click')
    expect(saved().mappings).toEqual([{ source: 'id', target: 'key' }, { source: 'qty', target: 'qty' }])
    expect(wrapper.emitted('update:config')).toHaveLength(1)
    await get('dag-map-target-1').setValue('quantity')
    await get('dag-map-up-1').trigger('click')
    await get('dag-map-all').trigger('click')
    expect(saved().mappings).toEqual([
      { source: 'qty', target: 'quantity' }, { source: 'id', target: 'key' }, { source: 'sku', target: 'sku' }
    ])
    await get('dag-map-down-0').trigger('click')
    expect(saved().mappings[0]).toEqual({ source: 'id', target: 'key' })
    expect(original.mappings[1]).toEqual({ source: '', target: '' })
    expect(get('dag-map-all').element.disabled).toBe(true)
  })

  it('keeps manual entries across delayed metadata and prevents stale selections, target collisions and overflow', async () => {
    const { wrapper, get, saved } = render('MAP', { mappings: [{ source: 'old', target: 'id' }] }, { fieldInfo: {} })
    await get('dag-map-source-0').setValue('hand_written')
    await wrapper.setProps({ fieldInfo: info })
    await get('dag-map-check-2').setValue(true)
    await wrapper.setProps({ fieldInfo: { inputs: { in: ['id', 'sku'] } } })
    expect(get('dag-map-apply').element.disabled).toBe(true)
    await get('dag-map-all').trigger('click')
    expect(saved().mappings).toEqual([{ source: 'hand_written', target: 'id' }, { source: 'sku', target: 'sku' }])
    const mappings = Array.from({ length: 256 }, (_, i) => ({ source: String(i), target: String(i) }))
    await wrapper.setProps({ node: { id: 'n2', kind: 'MAP', config: { mappings } }, fieldInfo: info })
    expect(get('dag-map-all').element.disabled).toBe(true)
    expect(get('dag-map-add').element.disabled).toBe(true)
    expect(get('dag-map-check-2').element.checked).toBe(false)
  })

  it('respects locked and invalid JSON modes, and resets manual JSON mode when selecting another node', async () => {
    const { get, wrapper } = render('MAP', { mappings: [] }, { disabled: true })
    expect(get('dag-map-check-0').element.disabled).toBe(true)
    await get('dag-map-all').trigger('click')
    expect(wrapper.emitted('update:config')).toBeUndefined()
    await wrapper.setProps({ disabled: false, forceJson: true })
    expect(wrapper.find(byTest('dag-map-all')).exists()).toBe(false)
    expect(get('raw-config').isVisible()).toBe(true)
    await wrapper.setProps({ forceJson: false })
    await get('dag-toggle-json-mode').trigger('click')
    expect(wrapper.find(byTest('dag-map-all')).exists()).toBe(false)
    await wrapper.setProps({ node: { id: 'n2', kind: 'MAP', config: { mappings: [] } } })
    expect(get('dag-map-all').isVisible()).toBe(true)
  })

  it.each(['FILTER', 'ASSERT'])('edits %s with explicit string, number, boolean and null operators', async kind => {
    const { get, saved, options, wrapper } = render(kind, { predicate: { op: 'IS_NOT_NULL', field: 'qty' } })
    expect(options('dag-condition-field-0-0')).toEqual(info.inputs.in)
    await get('dag-condition-op-0-0').setValue('GT')
    await get('dag-condition-type-0-0').setValue('number')
    await get('dag-condition-value-0-0').setValue('-1.25')
    expect(saved().predicate).toEqual({ op: 'GT', field: 'qty', value: -1.25 })
    await get('dag-condition-value-0-0').setValue('9007199254740993')
    expect(saved().predicate.value).toBe(-1.25)
    expect(get('dag-condition-value-0-0').attributes('aria-invalid')).toBe('true')
    expect(wrapper.find('[role="alert"]').exists()).toBe(true)
    await get('dag-condition-type-0-0').setValue('string')
    await get('dag-condition-field-0-0').setValue('sku')
    await get('dag-condition-value-0-0').setValue('00120')
    expect(saved().predicate.value).toBe('00120')
    await get('dag-condition-op-0-0').setValue('EQ')
    await get('dag-condition-type-0-0').setValue('boolean')
    await get('dag-condition-value-0-0').setValue('false')
    expect(saved().predicate.value).toBe(false)
    await get('dag-condition-op-0-0').setValue('IS_NULL')
    expect(saved().predicate).toEqual({ op: 'IS_NULL', field: 'sku' })
    expect(validPredicate(saved().predicate)).toBe(true)
  })

  it('respects optional default and preserves historical cases until a user adds the fallback port', async () => {
    const config = { matchMode: 'FIRST_MATCH', cases: [{ port: 'case_1', predicate: { op: 'EQ', field: 'id', value: '0' } }] }
    const { wrapper, get, saved } = render('ROUTE', config)
    expect(wrapper.emitted('update:config')).toBeUndefined()
    expect(wrapper.findAll('code').map(x => x.text())).not.toContain('default')
    await get('dag-add-default').trigger('click')
    expect(saved()).toEqual({ ...config, defaultPort: 'default' })
    expect(wrapper.findAll('code').map(x => x.text())).toContain('default')
  })

  it('preserves ASSERT quality and keeps intermediate decimal keystrokes outside the model', async () => {
    const quality = { action: 'WARN', maxFailures: 3 }
    const { get, saved } = render('ASSERT', { quality, predicate: { op: 'GT', field: 'qty', value: 7 } })
    await get('dag-condition-value-0-0').setValue('-')
    expect(saved().predicate.value).toBe(7)
    await get('dag-condition-value-0-0').setValue('-3.')
    expect(get('dag-condition-value-0-0').element.value).toBe('-3.')
    await get('dag-condition-value-0-0').setValue('-3.14')
    expect(saved()).toEqual({ quality, predicate: { op: 'GT', field: 'qty', value: -3.14 } })
    expect(validFileDagConfig('ASSERT', saved(), true)).toBe(true)
  })

  it('retains compound ROUTE structure, scalar types, stable port ids and branch labels while editing leaves', async () => {
    const config = { matchMode: 'FIRST_MATCH', defaultPort: 'default', cases: [
      { port: 'case_4', label: 'VIP', predicate: { op: 'AND', args: [
        { op: 'GE', field: 'qty', value: 5 }, { op: 'NOT', arg: { op: 'EQ', field: 'sku', value: '001' } }
      ] } }, { port: 'case_0', label: 'Other', predicate: { op: 'EQ', field: 'id', value: '01' } }
    ] }
    const { get, options, saved, wrapper } = render('ROUTE', config, {}, 'en-US')
    expect(wrapper.text()).toContain('case_4')
    expect(wrapper.text()).toContain('default')
    expect(options('dag-condition-field-0-1')).toEqual(info.inputs.in)
    expect(get('dag-condition-type-0-0').element.value).toBe('number')
    await get('dag-condition-value-0-0').setValue('12')
    await get('dag-condition-value-0-1').setValue('002')
    await get('dag-condition-field-1-0').setValue('sku')
    await get('route-match-mode').setValue('ALL_MATCH')
    await get('route-add-case').trigger('click')
    expect(saved().cases.map(c => c.port)).toEqual(['case_4', 'case_0', 'case_1'])
    expect(saved().cases[0]).toEqual({ port: 'case_4', label: 'VIP', predicate: { op: 'AND', args: [
      { op: 'GE', field: 'qty', value: 12 }, { op: 'NOT', arg: { op: 'EQ', field: 'sku', value: '002' } }
    ] } })
    expect(saved().cases[1].predicate).toEqual({ op: 'EQ', field: 'sku', value: '01' })
    await get('dag-condition-field-2-0').setValue('qty')
    await get('dag-condition-type-2-0').setValue('number')
    await get('dag-condition-value-2-0').setValue('0')
    expect(saved().cases[2].predicate.value).toBe(0)
    expect(validFileDagConfig('ROUTE', saved())).toBe(true)
    expect(config.cases[0].predicate.args[0].value).toBe(5)
  })
})

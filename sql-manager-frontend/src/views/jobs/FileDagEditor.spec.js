import { afterEach, describe, expect, it, vi } from 'vitest'
import { readFileSync } from 'node:fs'
import path from 'node:path'
import { defineComponent, h, nextTick, reactive } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import FileDagEditor from './FileDagEditor.vue'
import { canEditDefinition, cloneJson, createFileDagDefinition, emptyDraft, emptyFileDagConfig, isFileDagDefinition, validSubflowConfig } from './flowDefinition'
import zh from '@/i18n/locales/zh-CN'
import en from '@/i18n/locales/en-US'

const Card = defineComponent({ setup(_props, { slots }) { return () => h('section', [slots.header?.(), slots.default?.()]) } })
const Button = defineComponent({ props: ['disabled'], emits: ['click'], setup(props, { slots, emit }) { return () => h('button', { disabled: props.disabled, onClick: () => emit('click') }, slots.default?.()) } })
function graph() {
  const draft = emptyDraft()
  const definition = createFileDagDefinition({ assetId: '8c494b30-0c0f-8a72-aeca-8edfa007bd83', format: 'CSV', fields: [{ name: 'id', type: 'INT64', nullable: false }] }, { ...draft.sink, dataSourceId: 3, schema: 'public', table: 'rows' })
  definition.nodes.push({ id: 'filter', kind: 'FILTER', config: { predicate: { op: 'GT', field: 'id', value: 0 } } })
  definition.edges.find(edge => edge.target === 'sink').target = 'filter'
  definition.edges.push({ id: 'filter_to_sink', source: 'filter', sourcePort: 'out', target: 'sink', targetPort: 'in' })
  return definition
}
let wrapper
function render(definition = graph(), options = {}, slots = {}) {
  wrapper = mount(FileDagEditor, { props: { definition, sources: [{ id: 3, name: 'Synthetic target', dbType: 'POSTGRESQL' }], 'onUpdate:definition': value => wrapper.setProps({ definition: value }), ...options }, slots, global: {
    plugins: [createI18n({ legacy: false, locale: 'en-US', messages: { 'en-US': en, 'zh-CN': zh } })], stubs: { ElCard: Card, ElButton: Button }
  } })
  return wrapper
}
afterEach(() => { wrapper?.unmount(); wrapper = null })

describe('file DAG editor real DOM interactions', () => {
  it('renders the actual graph and selects nodes by keyboard without mutating the definition', async () => {
    const definition = graph()
    const original = cloneJson(definition)
    render(definition)
    expect(wrapper.findAll('svg g[role="button"]')).toHaveLength(5)
    expect(wrapper.findAll('path.dag-line')).toHaveLength(4)
    await wrapper.get('g[aria-label="sink: JDBC_SINK"]').trigger('keydown', { key: 'Enter' })
    expect(wrapper.get('[data-testid="dag-sink-table"]').element.value).toBe('rows')
    expect(wrapper.get('[data-testid="dag-remove-node"]').attributes('disabled')).toBeDefined()
    expect(wrapper.emitted('update:definition')).toBeUndefined()
    expect(wrapper.emitted('validity').at(-1)).toEqual([true])
    expect(definition).toEqual(original)
  })
  it('edits sink metadata without touching any node IDs, assets or connection edges', async () => {
    const definition = graph()
    const original = cloneJson(definition)
    render(definition)
    await wrapper.get('[data-testid="dag-selected-node"]').setValue('sink')
    await wrapper.get('[data-testid="dag-sink-table"]').setValue('rows_copy')
    const changed = wrapper.props('definition')
    const expected = cloneJson(original)
    expected.nodes.find(node => node.id === 'sink').config.table = 'rows_copy'
    expect(changed).toEqual(expected)
    expect(definition).toEqual(original)
  })
  it.each(['{', '{"predicate":{"op":"FUTURE","field":"id"}}', '{"predicate":{"op":"EQ","field":"id","value":9007199254740993}}', '{"predicate":{"op":"EQ","field":"id","value":0.1000000000000000001}}'])('blocks invalid or inexact JSON instead of silently saving previous valid content: %s', async text => {
    render()
    await wrapper.get('[data-testid="dag-selected-node"]').setValue('filter')
    await wrapper.get('[data-testid="dag-config-json"]').setValue(text)
    expect(wrapper.emitted('update:definition')).toBeUndefined()
    expect(wrapper.emitted('validity').at(-1)).toEqual([false])
    expect(wrapper.get('[data-testid="dag-config-json"]').element.value).toBe(text)
    expect(wrapper.text()).toContain(en.jobs.dag.invalidJson)
    await wrapper.get('[data-testid="dag-selected-node"]').setValue('sink')
    expect(wrapper.emitted('validity').at(-1)).toEqual([false])
    await wrapper.get('[data-testid="dag-selected-node"]').setValue('filter')
    const config = { predicate: { op: 'EQ', field: 'id', value: '9007199254740993' } }
    await wrapper.get('[data-testid="dag-config-json"]').setValue(JSON.stringify(config))
    expect(wrapper.props('definition').nodes.find(node => node.id === 'filter').config).toEqual(config)
    expect(wrapper.emitted('validity').at(-1)).toEqual([true])
  })
  it('blocks duplicate union ports and only recovers after the edge is repaired', async () => {
    render()
    await wrapper.get('.dag-connections summary').trigger('click')
    expect(wrapper.get('.dag-connections').element.open).toBe(true)
    const port = wrapper.get('[data-edge-id="read_b_to_merge"] select[aria-label="Target port read_b_to_merge"]')
    await port.setValue('in0')
    expect(wrapper.emitted('validity').at(-1)).toEqual([false])
    expect(wrapper.find('[data-testid="dag-topology-error"]').exists()).toBe(true)
    await port.setValue('in1')
    expect(wrapper.emitted('validity').at(-1)).toEqual([true])
    expect(wrapper.find('[data-testid="dag-topology-error"]').exists()).toBe(false)
  })
  it('adds and removes a disconnected transform without inventing implicit connections', async () => {
    render()
    await wrapper.get('[data-testid="dag-new-kind"]').setValue('MAP')
    await wrapper.get('[data-testid="dag-add-node"]').trigger('click')
    await flushPromises()
    expect(wrapper.props('definition').nodes.at(-1).kind).toBe('MAP')
    expect(wrapper.props('definition').edges).toHaveLength(4)
    expect(wrapper.emitted('validity').at(-1)).toEqual([false])
    await wrapper.get('[data-testid="dag-remove-node"]').trigger('click')
    await flushPromises()
    expect(wrapper.props('definition').nodes).toHaveLength(5)
    expect(wrapper.emitted('validity').at(-1)).toEqual([true])
  })
  it('adds a real STRING node and keeps unsupported actions sticky and unsavable', async () => {
    render()
    await wrapper.get('[data-testid="dag-new-kind"]').setValue('STRING')
    await wrapper.get('[data-testid="dag-add-node"]').trigger('click')
    await flushPromises()
    const added = wrapper.props('definition').nodes.at(-1)
    expect(added.kind).toBe('STRING')
    expect(added.config).toEqual({ fields: [{ name: '', action: 'TRIM' }] })
    expect(wrapper.get('[data-testid="dag-string-hint"]').text()).toContain('Locale.ROOT')
    await wrapper.get('[data-testid="dag-config-json"]').setValue('{"fields":[{"name":"名称","action":"SCRIPT"}]}')
    expect(wrapper.get('[data-testid="dag-config-json"]').attributes('aria-invalid')).toBe('true')
    expect(wrapper.emitted('validity').at(-1)).toEqual([false])
    await wrapper.get('[data-testid="dag-config-json"]').setValue('{"fields":[{"name":"名称","action":"UPPER"}]}')
    expect(wrapper.props('definition').nodes.at(-1).config.fields[0].action).toBe('UPPER')
    expect(wrapper.emitted('validity').at(-1)).toEqual([false])
    await wrapper.get('[data-testid="dag-remove-node"]').trigger('click')
    await flushPromises()
    expect(wrapper.emitted('validity').at(-1)).toEqual([true])
  })
  it('allows read-only graph inspection but rejects programmatic mutation after role loss', async () => {
    render()
    await wrapper.setProps({ disabled: true })
    await wrapper.get('g[aria-label="filter: FILTER"]').trigger('click')
    expect(wrapper.get('[data-testid="dag-config-json"]').element.matches(':disabled')).toBe(true)
    const vm = wrapper.vm.$.setupState
    vm.addNode(); vm.addEdge(); vm.removeNode(); vm.removeEdge(0); vm.updateEdge(0, 'target', 'sink'); vm.updateConfig('table', 'forbidden')
    vm.updateJson(wrapper.props('definition').nodes.find(node => node.id === 'filter'), 'config', '{}')
    expect(wrapper.emitted('update:definition')).toBeUndefined()
  })
  it('records config changes, not selection, and preserves redo across an identical save echo', async () => {
    const original = graph()
    render(original)
    const undo = () => wrapper.get('[data-testid="dag-undo"]')
    const redo = () => wrapper.get('[data-testid="dag-redo"]')
    expect(undo().element.disabled).toBe(true)
    expect(redo().element.disabled).toBe(true)
    await wrapper.get('g[aria-label="sink: JDBC_SINK"]').trigger('keydown', { key: ' ' })
    expect(undo().element.disabled).toBe(true)
    await wrapper.get('[data-testid="dag-sink-table"]').setValue('rows_copy')
    const changed = cloneJson(wrapper.props('definition'))
    expect(undo().element.disabled).toBe(false)
    await undo().trigger('click')
    expect(wrapper.props('definition')).toEqual(original)
    expect(undo().element.disabled).toBe(true)
    expect(redo().element.disabled).toBe(false)
    await wrapper.setProps({ definition: Object.fromEntries(Object.entries(cloneJson(original)).reverse()) })
    expect(undo().element.disabled).toBe(true)
    expect(redo().element.disabled).toBe(false)
    await redo().trigger('click')
    expect(wrapper.props('definition')).toEqual(changed)
    expect(redo().element.disabled).toBe(true)
  })
  it('restores added and removed nodes with their exact IDs and explicit configuration', async () => {
    const original = graph()
    render(original)
    await wrapper.get('[data-testid="dag-new-kind"]').setValue('FILE_SOURCE')
    await wrapper.get('[data-testid="dag-add-node"]').trigger('click')
    const added = cloneJson(wrapper.props('definition'))
    expect(added.nodes.at(-1)).toMatchObject({ id: 'file_source_1', kind: 'FILE_SOURCE', config: { fields: original.nodes[0].config.fields } })
    await wrapper.get('[data-testid="dag-remove-node"]').trigger('click')
    expect(wrapper.props('definition')).toEqual(original)
    await wrapper.get('[data-testid="dag-undo"]').trigger('click')
    expect(wrapper.props('definition')).toEqual(added)
    await wrapper.get('[data-testid="dag-redo"]').trigger('click')
    expect(wrapper.props('definition')).toEqual(original)
    await wrapper.get('[data-testid="dag-undo"]').trigger('click')
    await wrapper.get('[data-testid="dag-undo"]').trigger('click')
    expect(wrapper.props('definition')).toEqual(original)
    expect(wrapper.get('[data-testid="dag-undo"]').element.disabled).toBe(true)
  })
  it('undoes edge ports, target rewiring, removal and addition without regenerating IDs', async () => {
    const original = graph()
    render(original)
    await wrapper.get('.dag-connections summary').trigger('click')
    expect(wrapper.get('.dag-connections').element.open).toBe(true)
    const edge = () => wrapper.get('[data-edge-id="read_b_to_merge"]')
    await edge().get('select[aria-label="Target port read_b_to_merge"]').setValue('in7')
    const portChanged = cloneJson(wrapper.props('definition'))
    await edge().get('select[aria-label="To read_b_to_merge"]').setValue('sink')
    const rewired = cloneJson(wrapper.props('definition'))
    expect(rewired.edges[1]).toEqual({ ...original.edges[1], target: 'sink', targetPort: 'in' })
    await edge().get('button').trigger('click')
    expect(wrapper.props('definition').edges.some(item => item.id === 'read_b_to_merge')).toBe(false)
    await wrapper.get('[data-testid="dag-undo"]').trigger('click')
    expect(wrapper.props('definition')).toEqual(rewired)
    await wrapper.get('[data-testid="dag-undo"]').trigger('click')
    expect(wrapper.props('definition')).toEqual(portChanged)
    await wrapper.get('[data-testid="dag-undo"]').trigger('click')
    expect(wrapper.props('definition')).toEqual(original)
    await wrapper.get('[data-testid="dag-redo"]').trigger('click')
    expect(wrapper.props('definition')).toEqual(portChanged)
    await wrapper.get('[data-testid="dag-add-edge"]').trigger('click')
    const added = cloneJson(wrapper.props('definition'))
    expect(added.edges.at(-1)).toEqual({ id: 'edge_1', source: '', sourcePort: 'out', target: '', targetPort: 'in' })
    expect(wrapper.get('[data-testid="dag-redo"]').element.disabled).toBe(true)
    await wrapper.get('[data-testid="dag-undo"]').trigger('click')
    expect(wrapper.props('definition')).toEqual(portChanged)
    await wrapper.get('[data-testid="dag-redo"]').trigger('click')
    expect(wrapper.props('definition')).toEqual(added)
  })
  it('clears invalid hidden JSON buffers on graph recovery and renders the restored config', async () => {
    render()
    await wrapper.get('[data-testid="dag-selected-node"]').setValue('filter')
    const original = cloneJson(wrapper.props('definition'))
    const config = { predicate: { op: 'EQ', field: 'id', value: '9007199254740993' } }
    await wrapper.get('[data-testid="dag-config-json"]').setValue(JSON.stringify(config))
    const changed = cloneJson(wrapper.props('definition'))
    await wrapper.get('[data-testid="dag-config-json"]').setValue('{')
    expect(wrapper.get('[data-testid="dag-config-json"]').attributes('aria-describedby')).toBe(wrapper.get('[role="alert"]').attributes('id'))
    await wrapper.get('[data-testid="dag-selected-node"]').setValue('read_a')
    await wrapper.get('[data-testid="dag-fields-json"]').setValue('[')
    expect(wrapper.emitted('validity').at(-1)).toEqual([false])
    await wrapper.get('[data-testid="dag-undo"]').trigger('click')
    expect(wrapper.props('definition')).toEqual(original)
    expect(wrapper.get('[data-testid="dag-fields-json"]').attributes('aria-invalid')).toBe('false')
    expect(JSON.parse(wrapper.get('[data-testid="dag-fields-json"]').element.value)).toEqual(original.nodes[0].config.fields)
    await wrapper.get('[data-testid="dag-selected-node"]').setValue('filter')
    expect(JSON.parse(wrapper.get('[data-testid="dag-config-json"]').element.value)).toEqual(original.nodes.find(node => node.id === 'filter').config)
    expect(wrapper.emitted('validity').at(-1)).toEqual([true])
    await wrapper.get('[data-testid="dag-redo"]').trigger('click')
    expect(wrapper.props('definition')).toEqual(changed)
    expect(JSON.parse(wrapper.get('[data-testid="dag-config-json"]').element.value)).toEqual(config)
    expect(wrapper.get('[data-testid="dag-config-json"]').attributes('aria-invalid')).toBe('false')
    expect(wrapper.emitted('validity').at(-1)).toEqual([true])
  })
  it('discards the redo branch when a new invalid JSON draft is entered', async () => {
    render()
    await wrapper.get('[data-testid="dag-selected-node"]').setValue('filter')
    await wrapper.get('[data-testid="dag-config-json"]').setValue('{"predicate":{"op":"EQ","field":"id","value":2}}')
    await wrapper.get('[data-testid="dag-undo"]').trigger('click')
    expect(wrapper.get('[data-testid="dag-redo"]').element.disabled).toBe(false)
    const current = cloneJson(wrapper.props('definition'))
    await wrapper.get('[data-testid="dag-config-json"]').setValue('{')
    expect(wrapper.get('[data-testid="dag-redo"]').element.disabled).toBe(true)
    expect(wrapper.props('definition')).toEqual(current)
    expect(wrapper.emitted('validity').at(-1)).toEqual([false])
  })
  it('does not dismiss invalid source fields when a different config property changes', async () => {
    render()
    await wrapper.get('[data-testid="dag-fields-json"]').setValue('[')
    await wrapper.get('[data-testid="dag-file-format"]').setValue('NDJSON')
    expect(wrapper.get('[data-testid="dag-fields-json"]').element.value).toBe('[')
    expect(wrapper.emitted('validity').at(-1)).toEqual([false])
    await wrapper.get('[data-testid="dag-undo"]').trigger('click')
    expect(wrapper.get('[data-testid="dag-fields-json"]').attributes('aria-invalid')).toBe('false')
    expect(wrapper.emitted('validity').at(-1)).toEqual([true])
  })
  it('records parent-side upload references and reverses them without replaying an upload', async () => {
    const fetchRequest = vi.spyOn(globalThis, 'fetch').mockRejectedValue(new Error('Unexpected network request'))
    const xhrRequest = vi.spyOn(XMLHttpRequest.prototype, 'send').mockImplementation(() => {})
    const original = graph()
    render(original, { disabled: true })
    const uploaded = cloneJson(original)
    uploaded.nodes[0].config.assetId = 'bef15ae3-fb94-425e-a062-8a39eea573c3'
    await wrapper.setProps({ definition: uploaded })
    expect(wrapper.get('[data-testid="dag-file-asset"]').element.value).toBe(uploaded.nodes[0].config.assetId)
    expect(wrapper.emitted('update:definition')).toBeUndefined()
    expect(wrapper.get('[data-testid="dag-undo"]').element.disabled).toBe(true)
    wrapper.vm.undo()
    await nextTick()
    expect(wrapper.props('definition')).toEqual(uploaded)
    await wrapper.setProps({ disabled: false })
    expect(wrapper.get('[data-testid="dag-undo"]').element.disabled).toBe(false)
    await wrapper.get('[data-testid="dag-undo"]').trigger('click')
    expect(wrapper.props('definition')).toEqual(original)
    expect(wrapper.get('[data-testid="dag-file-asset"]').element.value).toBe(original.nodes[0].config.assetId)
    await wrapper.get('[data-testid="dag-redo"]').trigger('click')
    expect(wrapper.props('definition')).toEqual(uploaded)
    expect(wrapper.emitted('update:definition')).toHaveLength(2)
    expect(wrapper.emitted('search-sources')).toBeUndefined()
    expect(fetchRequest).not.toHaveBeenCalled()
    expect(xhrRequest).not.toHaveBeenCalled()
  })
  it('records in-place reactive asset updates as graph history', async () => {
    const definition = reactive(graph())
    const original = cloneJson(definition)
    render(definition)
    definition.nodes[1].config.assetId = 'bef15ae3-fb94-425e-a062-8a39eea573c3'
    await nextTick()
    expect(wrapper.get('[data-testid="dag-undo"]').element.disabled).toBe(false)
    await wrapper.get('[data-testid="dag-undo"]').trigger('click')
    expect(wrapper.props('definition')).toEqual(original)
  })
  it('bounds both graph history directions to the most recent 50 edits', async () => {
    render()
    await wrapper.get('[data-testid="dag-selected-node"]').setValue('sink')
    for (let index = 1; index <= 52; index++) await wrapper.get('[data-testid="dag-sink-table"]').setValue(`rows_${index}`)
    for (let index = 0; index < 50; index++) await wrapper.get('[data-testid="dag-undo"]').trigger('click')
    expect(wrapper.get('[data-testid="dag-sink-table"]').element.value).toBe('rows_2')
    expect(wrapper.get('[data-testid="dag-undo"]').element.disabled).toBe(true)
    for (let index = 0; index < 50; index++) await wrapper.get('[data-testid="dag-redo"]').trigger('click')
    expect(wrapper.get('[data-testid="dag-sink-table"]').element.value).toBe('rows_52')
    expect(wrapper.get('[data-testid="dag-redo"]').element.disabled).toBe(true)
  })
  it('rejects undo, redo, search and mutations programmatically after role loss', async () => {
    render()
    await wrapper.get('[data-testid="dag-selected-node"]').setValue('sink')
    await wrapper.get('[data-testid="dag-sink-table"]').setValue('rows_copy')
    await wrapper.get('[data-testid="dag-sink-schema"]').setValue('reporting')
    await wrapper.get('[data-testid="dag-undo"]').trigger('click')
    const current = cloneJson(wrapper.props('definition'))
    const events = wrapper.emitted('update:definition').length
    await wrapper.setProps({ disabled: true })
    const vm = wrapper.vm.$.setupState
    vm.undo(); vm.redo(); vm.searchSources('forbidden'); vm.updateConfig('table', 'forbidden')
    vm.addNode(); vm.addEdge(); vm.removeNode(); vm.removeEdge(0); vm.updateEdge(0, 'target', 'sink')
    await nextTick()
    expect(wrapper.props('definition')).toEqual(current)
    expect(wrapper.emitted('update:definition')).toHaveLength(events)
    expect(wrapper.emitted('search-sources')).toBeUndefined()
    expect(wrapper.get('[data-testid="dag-undo"]').element.disabled).toBe(true)
    expect(wrapper.get('[data-testid="dag-redo"]').element.disabled).toBe(true)
    expect(wrapper.get('[data-testid="dag-source-search"]').element.matches(':disabled')).toBe(true)
    await wrapper.setProps({ disabled: false })
    expect(wrapper.get('[data-testid="dag-undo"]').element.disabled).toBe(false)
    expect(wrapper.get('[data-testid="dag-redo"]').element.disabled).toBe(false)
  })
  it('provides the currently selected file-source identity through the upload slot only', async () => {
    render(graph(), {}, { 'source-upload': ({ nodeId }) => h('span', { 'data-testid': 'upload-node' }, nodeId) })
    expect(wrapper.get('[data-testid="upload-node"]').text()).toBe('read_a')
    await wrapper.get('[data-testid="dag-selected-node"]').setValue('read_b')
    expect(wrapper.get('[data-testid="upload-node"]').text()).toBe('read_b')
    await wrapper.get('[data-testid="dag-selected-node"]').setValue('sink')
    expect(wrapper.find('[data-testid="upload-node"]').exists()).toBe(false)
    expect(wrapper.emitted('update:definition')).toBeUndefined()
  })
  it('emits remote search, displays async states and retains a source outside the result page', async () => {
    render(graph(), { sources: [], sourcesLoading: true, sourcesTotal: 127 })
    await wrapper.get('[data-testid="dag-selected-node"]').setValue('sink')
    expect(wrapper.get('[data-testid="dag-source-search"]').element.closest('label').textContent).toContain(en.jobs.dag.searchSources)
    expect(wrapper.get('[data-testid="dag-sources-loading"]').attributes('role')).toBe('status')
    expect(wrapper.get('[data-testid="dag-sources-hint"]').text()).toContain('127')
    expect(wrapper.get('[data-testid="dag-sources-hint"]').text()).toContain('100')
    expect(wrapper.get('[data-testid="dag-sink-source"]').element.value).toBe('3')
    expect(wrapper.get('[data-testid="dag-sink-source"] option[value="3"]').text()).toContain('3')
    await wrapper.get('[data-testid="dag-source-search"]').setValue('warehouse')
    expect(wrapper.emitted('search-sources').at(-1)).toEqual(['warehouse'])
    expect(wrapper.emitted('update:definition')).toBeUndefined()
    expect(wrapper.get('[data-testid="dag-undo"]').element.disabled).toBe(true)
    await wrapper.setProps({ sourcesLoading: false, sourcesError: 'Synthetic lookup failure' })
    expect(wrapper.find('[data-testid="dag-sources-loading"]').exists()).toBe(false)
    expect(wrapper.get('[data-testid="dag-sources-error"]').text()).toBe('Synthetic lookup failure')
    expect(wrapper.get('[data-testid="dag-source-search"]').attributes('aria-describedby')).toBe(wrapper.get('[data-testid="dag-sources-error"]').attributes('id'))
    await wrapper.setProps({ sourcesError: '', sources: [{ id: 44, name: 'Warehouse', dbType: 'MYSQL' }], sourcesTotal: 1 })
    expect(wrapper.get('[data-testid="dag-sink-source"]').element.value).toBe('3')
    await wrapper.get('[data-testid="dag-sink-source"]').setValue('44')
    expect(wrapper.props('definition').nodes.find(node => node.id === 'sink').config.dataSourceId).toBe(44)
    await wrapper.get('[data-testid="dag-sink-source"]').setValue('')
    expect(wrapper.props('definition').nodes.find(node => node.id === 'sink').config.dataSourceId).toBeNull()
    await wrapper.get('[data-testid="dag-source-search"]').setValue('')
    expect(wrapper.emitted('search-sources').at(-1)).toEqual([''])
  })
  it('shows actual graph counts and distinguishes local validity from live preflight', async () => {
    render()
    expect(wrapper.get('[data-testid="dag-counts"]').findAll('dd').map(item => item.text())).toEqual(['5 / 32', '4 / 64', '2 / 8'])
    expect(wrapper.get('[data-testid="dag-status"]').text()).toBe(en.jobs.dag.topologyValid)
    expect(wrapper.get('.dag-canvas').attributes('tabindex')).toBe('0')
    await wrapper.get('[data-testid="dag-add-node"]').trigger('click')
    expect(wrapper.get('[data-testid="dag-counts"]').findAll('dd')[0].text()).toBe('6 / 32')
    expect(wrapper.get('[data-testid="dag-status"]').text()).toBe(en.jobs.dag.needsAttention)
  })
  it('handles prototype-like legal IDs as ordinary positions and escapes field text', async () => {
    const definition = graph()
    definition.nodes[0].id = '__proto__'
    definition.edges[0].source = '__proto__'
    definition.nodes[0].config.fields[0].name = '<img src=x onerror=alert(1)>'
    render(definition)
    const node = wrapper.get('g[aria-label="__proto__: FILE_SOURCE"]')
    expect(node.attributes('transform')).toMatch(/^translate\(\d+, \d+\)$/)
    expect(wrapper.find('img').exists()).toBe(false)
  })
})
/** Minimal legal v3/v4 graph: read_a -> main/left, read_b -> lookup/right, operator -> sink. */
function operatorDefinition(kind, config = emptyFileDagConfig(kind)) {
  const transform = kind === 'LOOKUP' ? { id: 'lk', kind, config } : { id: 'jn', kind, config }
  const [streamed, state] = kind === 'LOOKUP' ? ['main', 'lookup'] : ['left', 'right']
  return {
    protocolVersion: 2,
    nodes: [
      { id: 'read_a', kind: 'FILE_SOURCE', config: { assetId: 'asset-a', format: 'CSV', fields: [{ name: 'id', type: 'INT64', nullable: false }] } },
      { id: 'read_b', kind: 'FILE_SOURCE', config: { assetId: 'asset-b', format: 'CSV', fields: [{ name: 'uid', type: 'INT64', nullable: false }, { name: 'name', type: 'STRING', nullable: true }] } },
      transform,
      { id: 'sink', kind: 'JDBC_SINK', config: { dataSourceId: 3, schema: 'public', table: 'rows' } }
    ],
    edges: [
      { id: 'a_out', source: 'read_a', sourcePort: 'out', target: transform.id, targetPort: streamed },
      { id: 'b_out', source: 'read_b', sourcePort: 'out', target: transform.id, targetPort: state },
      { id: 'op_out', source: transform.id, sourcePort: 'out', target: 'sink', targetPort: 'in' }
    ]
  }
}

describe('file DAG editor LOOKUP and JOIN nodes', () => {
  it('adds and removes LOOKUP and JOIN from the contract draft', async () => {
    render()
    expect(wrapper.get('[data-testid="dag-new-kind"]').findAll('option').map(option => option.text()))
      .toEqual(['FILE_SOURCE', 'JDBC_SOURCE', 'HTTP_SOURCE', 'MAP', 'FILTER', 'TYPE_CAST', 'NULL_POLICY', 'STRING', 'MASK', 'EXPRESSION', 'JSON_EXTRACT', 'UNNEST', 'UNION_ALL', 'LOOKUP', 'JOIN', 'SUBFLOW', 'ROUTE', 'JDBC_SINK', 'FILE_SINK', 'KAFKA_SINK', 'RABBITMQ_SINK', 'ROCKETMQ_SINK', 'HTTP_SINK', 'ELASTICSEARCH_SINK', 'REDIS_SINK', 'OBJECT_STORAGE_SINK'])
    await wrapper.get('[data-testid="dag-new-kind"]').setValue('LOOKUP')
    await wrapper.get('[data-testid="dag-add-node"]').trigger('click')
    await flushPromises()
    const lookup = wrapper.props('definition').nodes.at(-1)
    expect(lookup).toMatchObject({ id: 'lookup_1', kind: 'LOOKUP' })
    expect(lookup.config).toEqual(emptyFileDagConfig('LOOKUP'))
    expect(wrapper.get('[data-testid="dag-lookup-hint"]').text()).toContain('FILE_SOURCE')
    expect(wrapper.get('[data-testid="dag-lookup-main-0"]').element.value).toBe('main_key_1')
    expect(wrapper.get('[data-testid="dag-lookup-project-as-0"]').element.value).toBe('lookup_value_1')
    expect(wrapper.get('[data-testid="dag-lookup-on-missing"]').element.value).toBe('FAIL')
    expect(wrapper.get('[data-testid="dag-lookup-max-rows"]').element.value).toBe('10000')
    // The node has no edges yet, so only the wiring is missing; the new kind stays deletable.
    expect(wrapper.emitted('validity').at(-1)).toEqual([false])
    expect(wrapper.get('[data-testid="dag-remove-node"]').attributes('disabled')).toBeUndefined()
    await wrapper.get('[data-testid="dag-remove-node"]').trigger('click')
    await flushPromises()
    expect(wrapper.props('definition').nodes.some(node => node.id === 'lookup_1')).toBe(false)
    expect(wrapper.emitted('validity').at(-1)).toEqual([true])
    await wrapper.get('[data-testid="dag-new-kind"]').setValue('JOIN')
    await wrapper.get('[data-testid="dag-add-node"]').trigger('click')
    await flushPromises()
    const join = wrapper.props('definition').nodes.at(-1)
    expect(join).toMatchObject({ id: 'join_1', kind: 'JOIN' })
    expect(join.config).toEqual(emptyFileDagConfig('JOIN'))
    expect(wrapper.get('[data-testid="dag-join-hint"]').text()).toContain('FILE_SOURCE')
    expect(wrapper.get('[data-testid="dag-join-key-left-0"]').element.value).toBe('left_key_1')
    expect(wrapper.get('[data-testid="dag-join-type"]').element.value).toBe('INNER')
    expect(wrapper.get('[data-testid="dag-join-max-fanout"]').element.value).toBe('100')
    await wrapper.get('[data-testid="dag-remove-node"]').trigger('click')
    await flushPromises()
    expect(wrapper.props('definition').nodes).toHaveLength(5)
  })

  it('offers main/lookup and left/right target ports and blocks a duplicate side', async () => {
    render(operatorDefinition('LOOKUP'))
    await wrapper.get('.dag-connections summary').trigger('click')
    const portOf = id => wrapper.get(`[data-edge-id="${id}"] select[aria-label="Target port ${id}"]`)
    expect(portOf('a_out').findAll('option').map(option => option.text())).toEqual(['main', 'lookup'])
    expect(portOf('b_out').element.value).toBe('lookup')
    await portOf('b_out').setValue('main')
    expect(wrapper.emitted('validity').at(-1)).toEqual([false])
    await portOf('b_out').setValue('lookup')
    expect(wrapper.emitted('validity').at(-1)).toEqual([true])
    // Retargeting an edge at a LOOKUP resets it to the first named side.
    await wrapper.get('[data-edge-id="op_out"] select[aria-label="To op_out"]').setValue('lk')
    expect(portOf('op_out').element.value).toBe('main')
    wrapper.unmount()
    wrapper = null
    render(operatorDefinition('JOIN'))
    await wrapper.get('.dag-connections summary').trigger('click')
    expect(portOf('a_out').findAll('option').map(option => option.text())).toEqual(['left', 'right'])
    expect(portOf('a_out').element.value).toBe('left')
    await portOf('a_out').setValue('right')
    expect(wrapper.emitted('validity').at(-1)).toEqual([false])
    await portOf('b_out').setValue('left')
    expect(wrapper.emitted('validity').at(-1)).toEqual([true])
  })

  it('edits every LOOKUP field and keeps an explicit key in step', async () => {
    render(operatorDefinition('LOOKUP', {
      key: ['id'], match: [{ main: 'id', lookup: 'uid' }], project: [{ lookup: 'name', as: 'user_name' }],
      onMissing: 'FAIL', maxRows: 10000, maxBufferBytes: 8388608
    }))
    const original = cloneJson(wrapper.props('definition'))
    await wrapper.get('[data-testid="dag-selected-node"]').setValue('lk')
    const config = () => wrapper.props('definition').nodes.find(node => node.id === 'lk').config
    await wrapper.get('[data-testid="dag-lookup-main-0"]').setValue('id_2')
    expect(config().match[0]).toEqual({ main: 'id_2', lookup: 'uid' })
    expect(config().key).toEqual(['id_2'])
    await wrapper.get('[data-testid="dag-lookup-lookup-0"]').setValue('uid_2')
    expect(config().match[0]).toEqual({ main: 'id_2', lookup: 'uid_2' })
    await wrapper.get('[data-testid="dag-lookup-project-lookup-0"]').setValue('level')
    await wrapper.get('[data-testid="dag-lookup-project-as-0"]').setValue('user_level')
    expect(config().project).toEqual([{ lookup: 'level', as: 'user_level' }])
    await wrapper.get('[data-testid="dag-lookup-on-missing"]').setValue('NULL')
    await wrapper.get('[data-testid="dag-lookup-max-rows"]').setValue('500')
    await wrapper.get('[data-testid="dag-lookup-max-buffer-bytes"]').setValue('4096')
    expect(config()).toMatchObject({ onMissing: 'NULL', maxRows: 500, maxBufferBytes: 4096 })
    expect(wrapper.emitted('validity').at(-1)).toEqual([true])
    expect(wrapper.props('definition').nodes[0]).toEqual(original.nodes[0])
    await wrapper.get('[data-testid="dag-lookup-match-add"]').trigger('click')
    expect(config().match).toHaveLength(2)
    expect(config().match[1]).toEqual({ main: '', lookup: '' })
    expect(config().key).toEqual(['id_2', ''])
    expect(wrapper.emitted('validity').at(-1)).toEqual([false])
    await wrapper.get('[data-testid="dag-lookup-match-remove-1"]').trigger('click')
    expect(config().match).toHaveLength(1)
    expect(config().key).toEqual(['id_2'])
    expect(wrapper.emitted('validity').at(-1)).toEqual([true])
    // The single match row and single projection row are the contract minimum and cannot be deleted.
    expect(wrapper.get('[data-testid="dag-lookup-match-remove-0"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get('[data-testid="dag-lookup-project-remove-0"]').attributes('disabled')).toBeDefined()
    for (let index = 0; index < 3; index++) await wrapper.get('[data-testid="dag-lookup-match-add"]').trigger('click')
    expect(config().match).toHaveLength(4)
    expect(wrapper.get('[data-testid="dag-lookup-match-add"]').attributes('disabled')).toBeDefined()
  })

  it('edits JOIN keys, the optional projection list and all three budgets', async () => {
    render(operatorDefinition('JOIN'))
    await wrapper.get('[data-testid="dag-selected-node"]').setValue('jn')
    const config = () => wrapper.props('definition').nodes.find(node => node.id === 'jn').config
    expect(config()).not.toHaveProperty('project')
    expect(wrapper.find('[data-testid="dag-join-project-right-0"]').exists()).toBe(false)
    await wrapper.get('[data-testid="dag-join-project-add"]').trigger('click')
    expect(config().project).toEqual([{ right: '', as: '' }])
    expect(wrapper.emitted('validity').at(-1)).toEqual([false])
    await wrapper.get('[data-testid="dag-join-project-right-0"]').setValue('name')
    expect(wrapper.emitted('validity').at(-1)).toEqual([false])
    await wrapper.get('[data-testid="dag-join-project-as-0"]').setValue('user_name')
    expect(config().project).toEqual([{ right: 'name', as: 'user_name' }])
    expect(wrapper.emitted('validity').at(-1)).toEqual([true])
    // Removing the last projection row drops the optional key, restoring the "all right fields" default.
    await wrapper.get('[data-testid="dag-join-project-remove-0"]').trigger('click')
    expect(config()).not.toHaveProperty('project')
    expect(wrapper.emitted('validity').at(-1)).toEqual([true])
    await wrapper.get('[data-testid="dag-join-type"]').setValue('LEFT')
    await wrapper.get('[data-testid="dag-join-key-left-0"]').setValue('id')
    await wrapper.get('[data-testid="dag-join-key-right-0"]').setValue('uid')
    await wrapper.get('[data-testid="dag-join-keys-add"]').trigger('click')
    expect(config().keys).toHaveLength(2)
    expect(config().keys[1]).toEqual({ left: '', right: '' })
    await wrapper.get('[data-testid="dag-join-keys-remove-1"]').trigger('click')
    expect(config().keys).toHaveLength(1)
    expect(wrapper.get('[data-testid="dag-join-keys-remove-0"]').attributes('disabled')).toBeDefined()
    await wrapper.get('[data-testid="dag-join-max-output-rows"]').setValue('200')
    await wrapper.get('[data-testid="dag-join-max-buffer-bytes"]').setValue('4096')
    await wrapper.get('[data-testid="dag-join-max-fanout"]').setValue('5')
    expect(config()).toMatchObject({ type: 'LEFT', keys: [{ left: 'id', right: 'uid' }], maxOutputRows: 200, maxBufferBytes: 4096, maxFanoutPerKey: 5 })
    expect(wrapper.emitted('validity').at(-1)).toEqual([true])
  })

  it('labels every LOOKUP and JOIN control for assistive technology', async () => {
    for (const kind of ['LOOKUP', 'JOIN']) {
      render(operatorDefinition(kind))
      await wrapper.get('[data-testid="dag-selected-node"]').setValue(kind === 'LOOKUP' ? 'lk' : 'jn')
      const panel = wrapper.get('.dag-node-panel')
      const controls = panel.findAll('.dag-block input, .dag-input-grid input, .dag-input-grid select')
      expect(controls.length).toBeGreaterThan(0)
      for (const control of controls) expect(control.attributes('aria-label')).toBeTruthy()
      for (const button of panel.findAll('.dag-block button')) expect(button.attributes('aria-label')).toBeTruthy()
      wrapper.unmount()
      wrapper = null
    }
  })

  it('keeps the new row grids fluid at 390px', () => {
    // jsdom performs no layout, so the narrow-viewport guarantee is pinned at the stylesheet level,
    // exactly like the stateful designer: min(100%, …) tracks plus a single-column override.
    const source = readFileSync(path.resolve(process.cwd(), 'src/views/jobs/FileDagEditor.vue'), 'utf8')
    const style = source.slice(source.indexOf('<style scoped>'))
    expect(style).toContain('.dag-row { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 140px), 1fr));')
    expect(style).toMatch(/@media \(max-width: 720px\) \{[\s\S]*\.dag-row \{ grid-template-columns: minmax\(0, 1fr\); \}/)
    for (const line of style.split('\n').filter(item => item.includes('dag-row') || item.includes('dag-block'))) {
      expect(line).not.toMatch(/(?:^|[^-])width:\s*\d+px/)
    }
  })

  it('adds and edits LOOKUP/JOIN without console errors or warnings', async () => {
    const messages = []
    const error = vi.spyOn(console, 'error').mockImplementation((...args) => messages.push(args))
    const warn = vi.spyOn(console, 'warn').mockImplementation((...args) => messages.push(args))
    try {
      render(operatorDefinition('LOOKUP'))
      await wrapper.get('[data-testid="dag-selected-node"]').setValue('lk')
      await wrapper.get('[data-testid="dag-lookup-main-0"]').setValue('id')
      await wrapper.get('[data-testid="dag-lookup-match-add"]').trigger('click')
      await wrapper.get('[data-testid="dag-lookup-match-remove-1"]').trigger('click')
      await wrapper.get('[data-testid="dag-lookup-on-missing"]').setValue('NULL')
      await wrapper.get('.dag-connections summary').trigger('click')
      await wrapper.get('[data-edge-id="b_out"] select[aria-label="Target port b_out"]').setValue('main')
      await wrapper.get('[data-edge-id="b_out"] select[aria-label="Target port b_out"]').setValue('lookup')
      wrapper.unmount()
      wrapper = null
      render(operatorDefinition('JOIN'))
      await wrapper.get('[data-testid="dag-selected-node"]').setValue('jn')
      await wrapper.get('[data-testid="dag-join-project-add"]').trigger('click')
      await wrapper.get('[data-testid="dag-join-project-right-0"]').setValue('name')
      await wrapper.get('[data-testid="dag-join-project-as-0"]').setValue('user_name')
      await wrapper.get('[data-testid="dag-join-project-remove-0"]').trigger('click')
      await wrapper.get('[data-testid="dag-join-type"]').setValue('LEFT')
    } finally {
      error.mockRestore()
      warn.mockRestore()
    }
    expect(messages).toEqual([])
  })
})

/** Minimal legal v5 graph: read_a -> SUBFLOW -> MAP -> sink, with no UNION_ALL anywhere. */
const subflowConfig = () => ({
  flowId: '0b6b6e2f-5b8c-4a45-9d5b-4f5c9d5f7c11',
  versionNo: 3,
  inputMap: [{ outer: 'id', inner: 'uid' }],
  outputMap: [{ inner: 'uid', outer: 'id' }]
})
function subflowDefinition(config = subflowConfig()) {
  return {
    protocolVersion: 2,
    nodes: [
      { id: 'read_a', kind: 'FILE_SOURCE', config: { assetId: 'asset-a', format: 'CSV', fields: [{ name: 'id', type: 'INT64', nullable: false }] } },
      { id: 'sf', kind: 'SUBFLOW', config },
      { id: 'm', kind: 'MAP', config: { mappings: [{ source: 'id', target: 'id' }] } },
      { id: 'sink', kind: 'JDBC_SINK', config: { dataSourceId: 3, schema: 'public', table: 'rows' } }
    ],
    edges: [
      { id: 'a_out', source: 'read_a', sourcePort: 'out', target: 'sf', targetPort: 'in' },
      { id: 'sf_out', source: 'sf', sourcePort: 'out', target: 'm', targetPort: 'in' },
      { id: 'm_out', source: 'm', sourcePort: 'out', target: 'sink', targetPort: 'in' }
    ]
  }
}

describe('file DAG editor SUBFLOW node', () => {
  it('offers SUBFLOW as an addable kind and adds it from the contract draft', async () => {
    render()
    expect(wrapper.get('[data-testid="dag-new-kind"]').findAll('option').map(option => option.text())).toContain('SUBFLOW')
    await wrapper.get('[data-testid="dag-new-kind"]').setValue('SUBFLOW')
    await wrapper.get('[data-testid="dag-add-node"]').trigger('click')
    await flushPromises()
    const added = wrapper.props('definition').nodes.at(-1)
    expect(added).toMatchObject({ id: 'subflow_1', kind: 'SUBFLOW' })
    expect(added.config).toEqual(emptyFileDagConfig('SUBFLOW'))
    expect(added.config.flowId).toBe('')
    expect(wrapper.get('[data-testid="dag-subflow-hint"]').text()).toContain('versionNo')
    // The draft is not publishable yet, but the node is real and deletable like LOOKUP/JOIN.
    expect(wrapper.get('[data-testid="dag-remove-node"]').attributes('disabled')).toBeUndefined()
    expect(wrapper.emitted('validity').at(-1)).toEqual([false])
    await wrapper.get('[data-testid="dag-remove-node"]').trigger('click')
    await flushPromises()
    expect(wrapper.props('definition').nodes.some(node => node.id === 'subflow_1')).toBe(false)
    expect(wrapper.emitted('validity').at(-1)).toEqual([true])
  })

  it('shows and edits the referenced flowId and versionNo', async () => {
    render(subflowDefinition())
    await wrapper.get('[data-testid="dag-selected-node"]').setValue('sf')
    const config = () => wrapper.props('definition').nodes.find(node => node.id === 'sf').config
    expect(wrapper.get('[data-testid="dag-subflow-flow-id"]').element.value).toBe('0b6b6e2f-5b8c-4a45-9d5b-4f5c9d5f7c11')
    expect(wrapper.get('[data-testid="dag-subflow-version-no"]').element.value).toBe('3')
    expect(wrapper.emitted('validity').at(-1)).toEqual([true])
    await wrapper.get('[data-testid="dag-subflow-flow-id"]').setValue('other_flow-2')
    expect(config().flowId).toBe('other_flow-2')
    await wrapper.get('[data-testid="dag-subflow-version-no"]').setValue('7')
    expect(config().versionNo).toBe(7)
    expect(wrapper.emitted('validity').at(-1)).toEqual([true])
    // An unpublished/blank reference is a draft: it stays editable but blocks save and preflight.
    await wrapper.get('[data-testid="dag-subflow-flow-id"]').setValue('')
    expect(config().flowId).toBe('')
    expect(wrapper.emitted('validity').at(-1)).toEqual([false])
    await wrapper.get('[data-testid="dag-subflow-version-no"]').setValue('0')
    expect(config().versionNo).toBe(0)
    expect(validSubflowConfig(config())).toBe(false)
  })

  it('edits both mapping row lists and enforces the 1..256 row bounds', async () => {
    render(subflowDefinition())
    await wrapper.get('[data-testid="dag-selected-node"]').setValue('sf')
    const config = () => wrapper.props('definition').nodes.find(node => node.id === 'sf').config
    expect(wrapper.get('[data-testid="dag-subflow-input-outer-0"]').element.value).toBe('id')
    expect(wrapper.get('[data-testid="dag-subflow-input-inner-0"]').element.value).toBe('uid')
    expect(wrapper.get('[data-testid="dag-subflow-output-inner-0"]').element.value).toBe('uid')
    expect(wrapper.get('[data-testid="dag-subflow-output-outer-0"]').element.value).toBe('id')
    await wrapper.get('[data-testid="dag-subflow-input-outer-0"]').setValue('source_id')
    await wrapper.get('[data-testid="dag-subflow-input-inner-0"]').setValue('inner_id')
    expect(config().inputMap).toEqual([{ outer: 'source_id', inner: 'inner_id' }])
    await wrapper.get('[data-testid="dag-subflow-output-inner-0"]').setValue('inner_out')
    await wrapper.get('[data-testid="dag-subflow-output-outer-0"]').setValue('target_out')
    expect(config().outputMap).toEqual([{ inner: 'inner_out', outer: 'target_out' }])
    expect(wrapper.emitted('validity').at(-1)).toEqual([true])
    // The single row of each map is the contract minimum and cannot be deleted.
    expect(wrapper.get('[data-testid="dag-subflow-input-remove-0"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get('[data-testid="dag-subflow-output-remove-0"]').attributes('disabled')).toBeDefined()
    await wrapper.get('[data-testid="dag-subflow-input-add"]').trigger('click')
    expect(config().inputMap).toHaveLength(2)
    expect(config().inputMap[1]).toEqual({ outer: '', inner: '' })
    expect(wrapper.emitted('validity').at(-1)).toEqual([false])
    await wrapper.get('[data-testid="dag-subflow-input-remove-1"]').trigger('click')
    await wrapper.get('[data-testid="dag-subflow-output-add"]').trigger('click')
    expect(config().outputMap).toHaveLength(2)
    expect(config().outputMap[1]).toEqual({ inner: '', outer: '' })
    await wrapper.get('[data-testid="dag-subflow-output-remove-1"]').trigger('click')
    expect(config().outputMap).toHaveLength(1)
    expect(wrapper.emitted('validity').at(-1)).toEqual([true])
  })

  it('labels every SUBFLOW control for assistive technology', async () => {
    render(subflowDefinition())
    await wrapper.get('[data-testid="dag-selected-node"]').setValue('sf')
    const panel = wrapper.get('.dag-node-panel')
    const controls = panel.findAll('.dag-block input, .dag-input-grid input, .dag-input-grid select')
    expect(controls.length).toBeGreaterThan(0)
    for (const control of controls) expect(control.attributes('aria-label')).toBeTruthy()
    for (const button of panel.findAll('.dag-block button')) expect(button.attributes('aria-label')).toBeTruthy()
    expect(panel.findAll('[data-testid^="dag-subflow-"]').length).toBeGreaterThan(0)
  })

  it('adds and edits SUBFLOW without console errors or warnings', async () => {
    const messages = []
    const error = vi.spyOn(console, 'error').mockImplementation((...args) => messages.push(args))
    const warn = vi.spyOn(console, 'warn').mockImplementation((...args) => messages.push(args))
    try {
      render()
      await wrapper.get('[data-testid="dag-new-kind"]').setValue('SUBFLOW')
      await wrapper.get('[data-testid="dag-add-node"]').trigger('click')
      await flushPromises()
      await wrapper.get('[data-testid="dag-subflow-flow-id"]').setValue('published_flow')
      await wrapper.get('[data-testid="dag-subflow-input-outer-0"]').setValue('id')
      await wrapper.get('[data-testid="dag-subflow-input-add"]').trigger('click')
      await wrapper.get('[data-testid="dag-subflow-input-inner-1"]').setValue('name')
      await wrapper.get('[data-testid="dag-subflow-output-add"]').trigger('click')
      await wrapper.get('[data-testid="dag-subflow-output-outer-1"]').setValue('name')
      await wrapper.get('[data-testid="dag-subflow-input-remove-1"]').trigger('click')
      wrapper.unmount()
      wrapper = null
      render(subflowDefinition())
      await wrapper.get('[data-testid="dag-selected-node"]').setValue('sf')
      await wrapper.get('[data-testid="dag-subflow-version-no"]').setValue('4')
    } finally {
      error.mockRestore()
      warn.mockRestore()
    }
    expect(messages).toEqual([])
  })
})
describe('multi-sink editing', () => {
  it('adds a second JDBC sink, wires and completes it, then removes it back to one sink', async () => {
    const definition = graph()
    render(definition)
    await wrapper.get('[data-testid="dag-new-kind"]').setValue('JDBC_SINK')
    await wrapper.get('[data-testid="dag-add-node"]').trigger('click')
    const added = wrapper.props('definition')
    const sinks = added.nodes.filter(node => node.kind === 'JDBC_SINK')
    expect(sinks).toHaveLength(2)
    const second = sinks[1]
    expect(second.id).toBe('jdbc_sink_1')
    expect(second.config.table).toBe('')
    expect(wrapper.emitted('validity').at(-1)).toEqual([false])

    await wrapper.get('[data-testid="dag-add-edge"]').trigger('click')
    const wired = wrapper.props('definition')
    const newEdge = wired.edges[wired.edges.length - 1]
    const row = wrapper.findAll('.dag-edge').find(node => node.attributes('data-edge-id') === newEdge.id)
    const selects = row.findAll('select')
    await selects[0].setValue('filter')
    await selects[1].setValue(second.id)
    await wrapper.get('[data-testid="dag-selected-node"]').setValue(second.id)
    await wrapper.get('[data-testid="dag-sink-table"]').setValue('rows_b')
    const completed = wrapper.props('definition')
    expect(completed.nodes.find(node => node.id === second.id).config.table).toBe('rows_b')
    expect(completed.nodes.find(node => node.id === second.id).config.dataSourceId).toBe(3)
    expect(canEditDefinition(completed)).toBe(true)
    expect(isFileDagDefinition(completed)).toBe(true)
    expect(wrapper.emitted('validity').at(-1)).toEqual([true])

    await wrapper.get('[data-testid="dag-remove-node"]').trigger('click')
    expect(wrapper.props('definition').nodes.filter(node => node.kind === 'JDBC_SINK')).toHaveLength(1)
    expect(canEditDefinition(wrapper.props('definition'))).toBe(true)
  })
})

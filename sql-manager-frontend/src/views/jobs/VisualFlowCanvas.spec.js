import { afterEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { VueFlow } from '@vue-flow/core'
import { createI18n } from 'vue-i18n'
import VisualFlowCanvas from './VisualFlowCanvas.vue'
import zh from '@/i18n/locales/zh-CN'
import en from '@/i18n/locales/en-US'

const originalSvgGraphics = globalThis.SVGGraphicsElement
const originalSvgGetBBox = typeof globalThis.SVGElement !== 'undefined'
  ? Object.getOwnPropertyDescriptor(globalThis.SVGElement.prototype, 'getBBox')
  : undefined

const VueFlowStub = {
  name: 'VueFlow',
  props: ['id', 'nodes', 'edges', 'nodesDraggable', 'nodesConnectable', 'elementsSelectable', 'fitViewOnInit', 'minZoom', 'maxZoom'],
  template: '<div class="vue-flow-stub" data-testid="vue-flow-stub"><slot /></div>'
}

function mountCanvas(props = {}, locale = 'zh-CN') {
  return mount(VisualFlowCanvas, {
    props,
    global: {
      plugins: [createI18n({ legacy: false, locale, messages: { 'zh-CN': zh, 'en-US': en } })],
      stubs: {
        ElButton: { template: '<button type="button" @click="$emit(\'click\')"><slot /></button>' },
        VueFlow: VueFlowStub,
        Background: true,
        Controls: true,
        MiniMap: true
      }
    }
  })
}

let wrapper

afterEach(() => {
  wrapper?.unmount()
  wrapper = null
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
  if (originalSvgGraphics === undefined) {
    delete globalThis.SVGGraphicsElement
  } else {
    globalThis.SVGGraphicsElement = originalSvgGraphics
  }
  if (typeof globalThis.SVGElement !== 'undefined') {
    if (originalSvgGetBBox) {
      Object.defineProperty(globalThis.SVGElement.prototype, 'getBBox', originalSvgGetBBox)
    } else {
      delete globalThis.SVGElement.prototype.getBBox
    }
  }
})

describe('VisualFlowCanvas', () => {
  it('renders VueFlow when SVGGraphicsElement.prototype.getBBox exists even if SVGElement.prototype.getBBox is absent (real browsers)', () => {
    class MockSVGGraphicsElement {}
    MockSVGGraphicsElement.prototype.getBBox = () => ({ x: 0, y: 0, width: 100, height: 40 })
    globalThis.SVGGraphicsElement = MockSVGGraphicsElement
    if (typeof globalThis.SVGElement !== 'undefined') {
      delete globalThis.SVGElement.prototype.getBBox
    }

    wrapper = mountCanvas({
      nodes: [
        { id: 'src_1', kind: 'JDBC_SOURCE', label: 'orders' },
        { id: 'sink_1', kind: 'JDBC_SINK', label: 'orders_dwd' }
      ],
      edges: [{ id: 'e1', source: 'src_1', target: 'sink_1' }]
    })

    expect(wrapper.find('[data-testid="vue-flow-stub"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="visual-flow-fallback"]').exists()).toBe(false)
    for (const cls of ['is-source', 'is-transform', 'is-route', 'is-merge', 'is-subflow', 'is-sink']) {
      expect(wrapper.find(`.vfc-dot.${cls}`).exists()).toBe(true)
    }
  })

  it('falls back cleanly in headless environments without getBBox and displays branch labels', async () => {
    delete globalThis.SVGGraphicsElement
    if (typeof globalThis.SVGElement !== 'undefined') {
      delete globalThis.SVGElement.prototype.getBBox
    }

    wrapper = mountCanvas({
      nodes: [
        { id: 'src', kind: 'FILE_SOURCE', label: 'events.csv' },
        {
          id: 'route_1',
          kind: 'ROUTE',
          label: '分流',
          config: {
            matchMode: 'FIRST_MATCH',
            defaultPort: 'default',
            cases: [
              { port: 'case_0', predicate: { field: 'amount', op: 'GE', value: 1000 } }
            ]
          }
        },
        { id: 'sink_vip', kind: 'KAFKA_SINK', label: 'vip_topic' },
        { id: 'sink_std', kind: 'JDBC_SINK', label: 'std_orders' }
      ],
      edges: [
        { id: 'e0', source: 'src', target: 'route_1' },
        { id: 'e1', source: 'route_1', target: 'sink_vip', sourcePort: 'case_0' },
        { id: 'e2', source: 'route_1', target: 'sink_std', sourcePort: 'default' }
      ]
    })

    expect(wrapper.find('[data-testid="vue-flow-stub"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="visual-flow-fallback"]').exists()).toBe(true)
    expect(wrapper.find('[data-vfc-edge-id="e1"]').text()).toContain('case_0: amount >= 1000')
    expect(wrapper.find('[data-vfc-edge-id="e2"]').text()).toContain(zh.jobs.canvas.defaultBranch)

    await wrapper.find('[data-vfc-node-id="route_1"]').trigger('click')
    expect(wrapper.emitted('select')).toEqual([['route_1']])
    expect(wrapper.emitted('configure')).toBeUndefined()
    await wrapper.get('[data-vfc-node-id="route_1"] .vfc-node-title').trigger('dblclick')
    await wrapper.get('[data-vfc-node-id="src"]').trigger('keydown', { key: 'Enter' })
    expect(wrapper.emitted('configure')).toEqual([['route_1'], ['src']])
  })

  it('computes ROUTE branch labels and dynamic UNION_ALL input ports for VueFlow nodes/edges', () => {
    class MockSVGGraphicsElement {}
    MockSVGGraphicsElement.prototype.getBBox = () => ({ x: 0, y: 0, width: 100, height: 40 })
    globalThis.SVGGraphicsElement = MockSVGGraphicsElement

    wrapper = mountCanvas({
      interactive: true,
      readonly: false,
      nodes: [
        { id: 'src_a', kind: 'JDBC_SOURCE', label: 'A' },
        { id: 'src_b', kind: 'HTTP_SOURCE', label: 'B' },
        { id: 'u1', kind: 'UNION_ALL', label: 'Union' },
        {
          id: 'r1',
          kind: 'ROUTE',
          label: 'Router',
          config: {
            defaultPort: 'default',
            cases: [
              { port: 'case_0', label: '大额订单', predicate: { field: 'amount', op: 'GT', value: 500 } },
              { port: 'case_1', predicate: { field: 'vip', op: 'EQ', value: true } }
            ]
          }
        },
        { id: 'k1', kind: 'KAFKA_SINK', label: 'Kafka' },
        { id: 'f1', kind: 'FILE_SINK', label: 'Excel' },
        { id: 'd1', kind: 'JDBC_SINK', label: 'DB' }
      ],
      edges: [
        { id: 'e_a', source: 'src_a', target: 'u1', targetPort: 'in0' },
        { id: 'e_b', source: 'src_b', target: 'u1', targetPort: 'in1' },
        { id: 'e_u', source: 'u1', target: 'r1' },
        { id: 'e_c0', source: 'r1', target: 'k1', sourcePort: 'case_0' },
        { id: 'e_c1', source: 'r1', target: 'f1', sourcePort: 'case_1' },
        { id: 'e_def', source: 'r1', target: 'd1', sourcePort: 'default' }
      ]
    }, 'en-US')

    const vf = wrapper.findComponent(VueFlowStub)
    const nodes = vf.props('nodes')
    const edges = vf.props('edges')

    const unionNode = nodes.find(n => n.id === 'u1')
    expect(unionNode.data.inputs).toEqual(['in0', 'in1', 'in2'])

    const routeNode = nodes.find(n => n.id === 'r1')
    expect(routeNode.data.outputs).toEqual(['case_0', 'case_1', 'default'])
    expect(routeNode.data.outputDetails.map(d => d.label)).toEqual(['大额订单', 'case_1: vip = true', 'Default'])

    expect(edges.find(e => e.id === 'e_c0').label).toBe('大额订单')
    expect(edges.find(e => e.id === 'e_c1').label).toBe('case_1: vip = true')
    expect(edges.find(e => e.id === 'e_def').label).toBe('Default')
    expect(edges.find(e => e.id === 'e_c0').style.stroke).toBe('#ea580c')
  })

  it('keeps UNION_ALL ports compact when readonly', () => {
    class MockSVGGraphicsElement {}
    MockSVGGraphicsElement.prototype.getBBox = () => ({ x: 0, y: 0, width: 100, height: 40 })
    globalThis.SVGGraphicsElement = MockSVGGraphicsElement

    wrapper = mountCanvas({
      interactive: false,
      readonly: true,
      nodes: [
        { id: 'src_a', kind: 'FILE_SOURCE' },
        { id: 'src_b', kind: 'FILE_SOURCE' },
        { id: 'u1', kind: 'UNION_ALL' }
      ],
      edges: [
        { id: 'e_a', source: 'src_a', target: 'u1', targetPort: 'in0' },
        { id: 'e_b', source: 'src_b', target: 'u1', targetPort: 'in1' }
      ]
    })

    const unionNode = wrapper.findComponent(VueFlowStub).props('nodes').find(n => n.id === 'u1')
    expect(unionNode.data.inputs).toEqual(['in0', 'in1'])
  })
})

// Mount the real Vue Flow nodes, handles, slots and edge renderer. JSDOM has
// no layout engine, so supply the DOM measurements consumed by Vue Flow.
async function mountEditor(nodes, edges, options = {}, [width, height] = [1100, 460]) {
  SVGElement.prototype.getBBox = () => ({ x: 0, y: 0, width: 30, height: 16 })
  vi.stubGlobal('DOMMatrixReadOnly', class { m22 = 1 })
  vi.stubGlobal('ResizeObserver', class {
    constructor(callback) { this.callback = callback }
    observe(target) { queueMicrotask(() => this.callback([{ target }])) }
    unobserve() {}
    disconnect() {}
  })
  for (const [key, axis, size] of [['offsetWidth', 'width', width], ['offsetHeight', 'height', height]]) {
    vi.spyOn(HTMLElement.prototype, key, 'get').mockImplementation(function () {
      if (this.classList.contains('vue-flow__handle')) return 22
      return this.style[axis].endsWith('px') ? Number.parseFloat(this.style[axis]) : size
    })
  }
  vi.spyOn(HTMLElement.prototype, 'getBoundingClientRect').mockImplementation(function () {
    if (this.classList.contains('vue-flow__handle')) {
      const box = this.closest('.vue-flow__node')
      const x = this.classList.contains('source') ? box.offsetWidth : 0
      const y = this.style.top.endsWith('px') ? Number.parseFloat(this.style.top) : box.offsetHeight / 2
      return new DOMRect(x - 11, y - 11, 22, 22)
    }
    return new DOMRect(0, 0, this.offsetWidth, this.offsetHeight)
  })
  wrapper = mount(VisualFlowCanvas, {
    props: { nodes, edges, interactive: true, ...options },
    global: {
      plugins: [createI18n({ legacy: false, locale: 'zh-CN', messages: { 'zh-CN': zh, 'en-US': en } })],
      stubs: { ElButton: { template: '<button type="button"><slot /></button>' } }
    }
  })
  await flushPromises()
  return wrapper.getComponent(VueFlow)
}

const source = { id: 'src', kind: 'JDBC_SOURCE' }
const sink = { id: 'end', kind: 'JDBC_SINK' }
const link = (id, from, to, targetPort = 'in', sourcePort = 'out') => ({ id, source: from, target: to, targetPort, sourcePort })
const handle = (node, port) => wrapper.get(`[data-nodeid="${node}"][data-handleid="${port}"]`)
const edgePath = id => wrapper.get(`.vue-flow__edge[data-id="${id}"] .vue-flow__edge-path`).attributes('d')

describe('node configuration entry points', () => {
  it.each([
    ['editable DAG', true, false],
    ['published DAG', true, true],
    ['linear', false, false],
    ['published linear', false, true]
  ])('separates selection, double-click and Enter for %s, including long titles', async (_, interactive, readonly) => {
    const label = '客户明细 Customer_Orders_'.repeat(8).trim()
    const summary = 'customer_id → mapped_customer_id, '.repeat(8).trim()
    const vf = await mountEditor([{ ...source, label, summary }, sink], [link('a', 'src', 'end')], {
      interactive, readonly, height: '100%'
    }, [320, 360])
    expect(wrapper.element.style.height).toBe('100%')
    expect(wrapper.findAll('.vue-flow')).toHaveLength(1)
    expect(wrapper.find('.vue-flow__minimap').exists()).toBe(false)
    const card = wrapper.get('[data-vfc-node-id="src"]')
    expect(card.get('.vfc-node-title').attributes('title')).toBe(label)
    expect(card.get('.vfc-node-summary').attributes('title')).toBe(summary)
    await card.trigger('click')
    expect(wrapper.emitted('select')).toEqual([['src']])
    expect(wrapper.emitted('configure')).toBeUndefined()
    await card.get('.vfc-node-summary').trigger('dblclick')
    expect(wrapper.emitted('configure')).toEqual([['src']])
    const target = wrapper.get('[data-vfc-node-id="end"]')
    await target.trigger('keydown', { key: 'Enter' })
    await target.trigger('keydown', { key: 'Enter', repeat: true })
    await target.trigger('keydown', { key: 'Enter', isComposing: true })
    expect(wrapper.emitted('configure')).toEqual([['src'], ['end']])
    expect(target.attributes('aria-description')).toContain('Enter')
    expect(target.attributes('aria-haspopup')).toBe('dialog')
    expect(vf.props('nodesDraggable')).toBe(interactive && !readonly)
    expect(vf.props('nodesConnectable')).toBe(interactive && !readonly)
    expect(wrapper.emitted('connect')).toBeUndefined()
    expect(wrapper.emitted('remove-edge')).toBeUndefined()
  })

  it('never configures from port labels, handles, background or an edge, and clears a pending connection on configure', async () => {
    await mountEditor([source, { id: 'm', kind: 'JOIN' }], [link('a', 'src', 'm', 'left')])
    await handle('src', 'out').trigger('click')
    await handle('m', 'right').trigger('keydown', { key: 'Enter' })
    expect(wrapper.emitted('connect')).toEqual([[{ source: 'src', sourcePort: 'out', target: 'm', targetPort: 'right' }]])
    await handle('m', 'right').trigger('dblclick')
    await wrapper.get('.vfc-port-row.target').trigger('dblclick')
    await wrapper.get('.vue-flow__pane').trigger('dblclick')
    await wrapper.get('.vue-flow__edge[data-id="a"]').trigger('dblclick')
    expect(wrapper.emitted('remove-edge')).toEqual([['a']])
    expect(wrapper.emitted('configure')).toBeUndefined()
    await handle('src', 'out').trigger('keydown', { key: 'Enter' })
    expect(handle('src', 'out').classes()).toContain('is-pending')
    await wrapper.get('[data-node-id="m"]').trigger('dblclick')
    expect(wrapper.emitted('configure')).toEqual([['m']])
    await handle('m', 'right').trigger('click')
    expect(wrapper.emitted('connect')).toHaveLength(1)
  })

  it.each([true, false])('preserves the panned and zoomed view across selection and dialog round trips (interactive=%s)', async interactive => {
    const nodes = [source, { id: 'mid', kind: 'MAP' }, sink]
    const edges = [link('first', 'src', 'mid'), link('last', 'mid', 'end')]
    const vf = await mountEditor(nodes, edges, { interactive }, [326, 290])
    await vi.waitFor(() => expect(vf.emitted('init')).toHaveLength(1), { interval: 5 })
    const [flow] = vf.emitted('init')[0]
    const transform = () => wrapper.get('.vue-flow__transformationpane').element.style.transform
    const positions = () => vf.props('nodes').map(card => ({ ...card.position }))
    const original = positions()
    const start = wrapper.get('[data-vfc-node-id="src"]')
    await start.trigger('keydown', { key: 'ArrowRight' })
    const arranged = positions()
    expect(arranged[0].x).toBe(original[0].x + (interactive ? 10 : 0))
    const fitted = transform()
    await flow.setViewport({ x: -51, y: 123, zoom: 1.25 })
    await flushPromises()
    const custom = transform()
    expect(custom).not.toBe(fitted)
    expect(custom).toContain('scale(1.25)')
    await start.trigger('focus') // Partially visible card; a click must not re-center it.
    await start.trigger('click')
    await wrapper.setProps({ selectedId: 'src' })
    await flushPromises()
    expect(transform()).toBe(custom)
    await start.trigger('dblclick')
    expect(wrapper.emitted('configure')).toEqual([['src']])
    await wrapper.setProps({ readonly: true, selectedId: 'end' })
    window.dispatchEvent(new Event('resize'))
    await flushPromises()
    expect(transform()).toBe(custom)
    await wrapper.setProps({ readonly: false, nodes: [{ ...source, label: 'Updated', summary: 'After editing' }, ...nodes.slice(1)] })
    await start.trigger('focus')
    await flushPromises()
    expect(start.get('.vfc-node-summary').text()).toBe('After editing')
    expect(transform()).toBe(custom)
    expect(positions()).toEqual(arranged)
    await wrapper.get('[data-testid="vfc-fit-view"]').trigger('click')
    await flushPromises()
    expect(transform()).not.toBe(custom)
  })

  it.each([25, 825])('keeps the selected card reachable while resizing in %d px steps without resetting for scrollbars', async step => {
    const vf = await mountEditor([source, { id: 'mid', kind: 'MAP' }, sink], [link('a', 'src', 'mid'), link('b', 'mid', 'end')], { selectedId: 'mid' })
    await vi.waitFor(() => expect(vf.emitted('init')).toHaveLength(1), { interval: 5 })
    const [flow] = vf.emitted('init')[0]
    const node = vf.props('nodes').find(n => n.id === 'mid')
    await flow.setViewport({ x: 120, y: 48, zoom: 0.9 })
    flow.dimensions.value.width = 1085
    await flushPromises()
    expect(flow.viewport.value.x).toBeCloseTo(120)
    for (let size = 1085 - step; size >= 260; size -= step) {
      flow.dimensions.value.width = size
      await flushPromises()
    }
    const { x, zoom } = flow.viewport.value
    expect(node.position.x * zoom + x).toBeGreaterThanOrEqual(0)
    expect((node.position.x + node.width) * zoom + x).toBeLessThanOrEqual(260)
    // Manual panning after a resize establishes a new baseline for scrollbar changes.
    await flow.setViewport({ x: 140, y: 48, zoom: 0.9 })
    await flushPromises()
    flow.dimensions.value.width = 245
    await flushPromises()
    expect(flow.viewport.value.x).toBeCloseTo(140)
  })

  it('does not shrink a narrow linear workflow into a thumbnail and keeps zoom controls usable', async () => {
    const nodes = [source, { id: 'mid', kind: 'MAP' }, sink]
    const edges = [link('first', 'src', 'mid'), link('last', 'mid', 'end')]
    await mountEditor(nodes, edges, { interactive: false, selectedId: 'mid' }, [320, 290])
    const zoom = () => Number.parseInt(wrapper.get('.vfc-actions button[title]').text(), 10)
    expect(zoom()).toBeGreaterThanOrEqual(75)
    expect(wrapper.find('[data-testid="vfc-auto-layout"]').exists()).toBe(false)
    const fit = wrapper.get('[data-testid="vfc-fit-view"]')
    expect(fit.attributes('aria-label')).toBe(zh.jobs.canvas.fitView)
    await fit.trigger('click')
    await flushPromises()
    const all = zoom()
    expect(all).toBeLessThan(50)
    await wrapper.get('[data-testid="vfc-zoom-in"]').trigger('click')
    await flushPromises()
    expect(zoom()).toBeGreaterThan(all)
  })
})

describe('editable workflow graph', () => {
  it.each([
    ['JOIN', 'left', 'right', '左', '右'],
    ['LOOKUP', 'main', 'lookup', '主', '查找'],
    ['UNION_ALL', 'in0', 'in1', '1', '2']
  ])('draws both edges from the same output to distinct %s inputs and exposes their meaning', async (kind, a, b, labelA, labelB) => {
    await mountEditor([source, { id: 'm', kind }], [link('first', 'src', 'm', a), link('second', 'src', 'm', b)])
    expect(wrapper.findAll('.vue-flow__edge-path')).toHaveLength(2)
    expect(edgePath('first')).not.toEqual(edgePath('second'))
    expect(edgePath('first')).not.toMatch(/NaN|undefined/)
    const merge = wrapper.get('[data-node-id="m"]')
    expect(merge.text()).toContain(labelA)
    expect(merge.text()).toContain(labelB)
    expect(handle('m', a).attributes('aria-label')).toContain(a)
    expect(handle('m', b).attributes('aria-label')).toContain(b)
    expect(handle('m', a).classes()).toContain('target')
    expect(handle('src', 'out').classes()).toContain('source')
    await wrapper.get('.vue-flow__edge[data-id="first"]').trigger('dblclick')
    expect(wrapper.emitted('remove-edge')).toEqual([['first']])
  })

  it('does not invent an undeclared default or case and keeps a lone condition visible', async () => {
    const route = { id: 'r', kind: 'ROUTE', outputs: ['vip', 'default'], config: { cases: [{ port: 'vip', label: 'VIP' }] } }
    await mountEditor([route, sink], [link('a', 'r', 'end', 'in', 'vip')])
    const outputs = () => wrapper.get('[data-node-id="r"]').findAll('.vue-flow__handle.source').map(h => h.attributes('data-handleid'))
    expect(outputs()).toEqual(['vip'])
    expect(wrapper.get('[data-node-id="r"]').text()).toContain('VIP')
    await wrapper.setProps({ nodes: [{ ...route, config: { ...route.config, defaultPort: 'rest' } }, sink] })
    expect(outputs()).toEqual(['vip', 'rest'])
    expect(handle('r', 'rest').attributes('title')).toContain(zh.jobs.canvas.defaultBranch)
    await wrapper.setProps({ nodes: [{ ...route, config: { cases: [] } }, sink], edges: [] })
    expect(outputs()).toEqual([])
    await wrapper.setProps({ nodes: [{ id: 'r', kind: 'ROUTE' }, sink] })
    expect(outputs()).toEqual([])
  })

  it('orders eight separate upstreams by UNION_ALL port, without a ninth input or coincident paths', async () => {
    const sources = Array.from({ length: 8 }, (_, i) => ({ ...source, id: `src${i}` }))
    const edges = sources.map(({ id }, i) => link(`arm${i}`, id, 'union', `in${i}`))
    const vf = await mountEditor([...sources.reverse(), { id: 'union', kind: 'UNION_ALL' }], edges)
    const nodes = vf.props('nodes')
    const merge = nodes.find(n => n.id === 'union')
    expect(merge.data.inputs).toEqual(edges.map(e => e.targetPort))
    expect(wrapper.get('[data-node-id="union"]').findAll('.vfc-handle.target')).toHaveLength(8)
    expect(handle('union', 'in7').attributes('title')).toContain('8')
    const upstreams = nodes.filter(n => n !== merge).sort((a, b) => a.position.y - b.position.y)
    expect(upstreams.map(n => n.id)).toEqual(edges.map(e => e.source))
    expect(new Set(edges.map(e => edgePath(e.id))).size).toBe(8)
    await wrapper.setProps({ edges: edges.slice(0, 2) })
    await flushPromises()
    expect(wrapper.get('[data-node-id="union"]').findAll('.vfc-handle.target')).toHaveLength(3)
    expect(wrapper.findAll('.vue-flow__edge-path')).toHaveLength(2)
  })

  it('keeps the port name visible beside custom labels and a named default, even with repeated labels', async () => {
    const cases = ['first', 'second'].map(port => ({ port, label: 'VIP' }))
    await mountEditor([{ id: 'r', kind: 'ROUTE', config: { cases, defaultPort: 'otherwise' } }], [])
    const labels = wrapper.findAll('.vfc-port-row.source').map(row => row.text())
    expect(labels).toEqual([`first · VIP`, `second · VIP`, `otherwise · ${zh.jobs.canvas.defaultBranch}`])
  })

  it('uses Vue Flow mouse handlers for a drag from a route port to a named target, rejecting source-to-source', async () => {
    await mountEditor([
      { id: 'r', kind: 'ROUTE', config: { cases: [{ port: 'vip' }], defaultPort: 'rest' } },
      { id: 'm', kind: 'LOOKUP' }
    ], [])
    const original = Object.getOwnPropertyDescriptor(document, 'elementFromPoint')
    const drag = async target => {
      Object.defineProperty(document, 'elementFromPoint', { configurable: true, value: () => target.element })
      await handle('r', 'vip').trigger('mousedown', { button: 0, clientX: 240, clientY: 210 })
      for (const type of ['mousemove', 'mouseup']) {
        document.dispatchEvent(new MouseEvent(type, { bubbles: true, clientX: 605, clientY: 240 }))
      }
      await flushPromises()
    }
    try {
      await drag(handle('m', 'out'))
      expect(wrapper.emitted('connect')).toBeUndefined()
      await drag(handle('m', 'lookup'))
      expect(wrapper.emitted('connect')).toEqual([[{ source: 'r', target: 'm', sourcePort: 'vip', targetPort: 'lookup' }]])
    } finally {
      if (original) Object.defineProperty(document, 'elementFromPoint', original)
      else delete document.elementFromPoint
    }
  })

  it('moves a card by dragging its title and updates the attached edge without editing the definition', async () => {
    const vf = await mountEditor([source, sink], [link('a', 'src', 'end')])
    const position = () => vf.props('nodes').find(n => n.id === 'src').position
    const before = { ...position() }
    const line = edgePath('a')
    const title = wrapper.get('[data-node-id="src"] .vfc-node-title')
    // D3 installs move and release listeners on the event's actual Window,
    // not Vitest's global proxy for the DOM environment.
    const view = globalThis.jsdom.window
    const mouse = (type, x, y) => new MouseEvent(type, { bubbles: true, view, clientX: x, clientY: y, button: 0 })
    title.element.dispatchEvent(mouse('mousedown', 225, 225))
    view.dispatchEvent(mouse('mousemove', 230, 230))
    view.dispatchEvent(mouse('mousemove', 260, 310))
    view.dispatchEvent(mouse('mouseup', 260, 310))
    await flushPromises()
    expect(position().x).toBeGreaterThan(before.x)
    expect(position().y).toBeGreaterThan(before.y)
    expect(edgePath('a')).not.toBe(line)
    expect(source.position).toBeUndefined()
    expect(wrapper.emitted('connect')).toBeUndefined()
    expect(wrapper.emitted('configure')).toBeUndefined()
  })

  it('keeps tall branches separated and orders targets by port instead of declaration order', async () => {
    const cases = Array.from({ length: 7 }, (_, n) => ({ port: `p${n}`, predicate: { field: 'cost', op: 'GE', value: n } }))
    const route = { id: 'r', kind: 'ROUTE', config: { cases, defaultPort: 'other' } }
    const vf = await mountEditor([route, { ...route, id: 's' }, sink, { ...sink, id: 'a' }], [
      link('b', 'r', 'end', 'in', 'other'), link('a', 'r', 'a', 'in', 'p0')
    ])
    const find = id => vf.props('nodes').find(n => n.id === id)
    const [top, bottom] = [find('r'), find('s')].sort((a, b) => a.position.y - b.position.y)
    const rows = wrapper.get('[data-node-id="r"]').findAll('.vue-flow__handle.source')
    expect(rows).toHaveLength(8)
    const offsets = rows.map(row => Number.parseFloat(row.element.style.top))
    expect(offsets.slice(1).every((y, i) => y - offsets[i] >= 26)).toBe(true)
    expect(bottom.position.y - top.position.y).toBeGreaterThan(offsets.at(-1) + 20)
    expect(find('a').position.y).toBeLessThan(find('end').position.y)
    expect(handle('r', 'p0').attributes('title')).toContain('cost >= 0')
    expect(handle('r', 'other').attributes('title')).toContain(zh.jobs.canvas.defaultBranch)
  })

  it('leaves a clear exit gutter when narrow and wide cards share a column', async () => {
    const vf = await mountEditor([source, { id: 'r', kind: 'ROUTE', config: { cases: [{ port: 'a' }, { port: 'b' }] } }, sink], [link('edge', 'src', 'end')])
    const [a, b] = vf.props('nodes')
    expect(a.position.x).toBe(b.position.x)
    expect(a.position.x + a.width).toBe(b.position.x + b.width)
  })

  it('routes a direct arm around a middle card on a split and rejoin', async () => {
    const vf = await mountEditor([source, { id: 'mid', kind: 'MAP' }, { id: 'm', kind: 'JOIN' }], [
      link('through', 'src', 'mid'), link('left', 'mid', 'm', 'left'), link('bypass', 'src', 'm', 'right')
    ])
    const mid = vf.props('nodes').find(n => n.id === 'mid')
    const path = edgePath('bypass')
    expect(path).not.toContain('NaN')
    const points = Array.from(path.matchAll(/[ML]\s*(-?[\d.]+)[, ]+(-?[\d.]+)/g), m => [Number(m[1]), Number(m[2])])
    // The bypass must span the full width above/below the MAP, not just
    // draw a curved line behind the card with the same two endpoints.
    expect(points.some(([x, y], i) => {
      const next = points[i + 1]
      return next && x < mid.position.x && next[0] > mid.position.x + mid.width && next[1] === y
        && (y < mid.position.y || y > mid.position.y + mid.height)
    })).toBe(true)
  })

  it('connects specific ports by keyboard or click, cancels on Escape, and rejects changes in readonly mode', async () => {
    const vf = await mountEditor([source, { id: 'm', kind: 'JOIN' }, sink], [])
    expect(vf.props('connectionMode')).toBe('strict')
    expect(vf.props('deleteKeyCode')).toBeNull()
    await handle('src', 'out').trigger('keydown', { key: 'Enter' })
    await handle('m', 'left').trigger('keydown', { key: ' ' })
    await handle('src', 'out').trigger('click')
    await handle('m', 'right').trigger('click')
    expect(wrapper.emitted('connect')).toEqual([
      [{ source: 'src', sourcePort: 'out', target: 'm', targetPort: 'left' }],
      [{ source: 'src', sourcePort: 'out', target: 'm', targetPort: 'right' }]
    ])
    await handle('m', 'out').trigger('click')
    await handle('m', 'out').trigger('keydown', { key: 'Escape' })
    await handle('end', 'in').trigger('click')
    expect(wrapper.emitted('connect')).toHaveLength(2)
    await wrapper.setProps({ readonly: true })
    expect(vf.props('nodesDraggable')).toBe(false)
    expect(vf.props('nodesConnectable')).toBe(false)
    expect(handle('src', 'out').attributes('tabindex')).not.toBe('0')
    vf.vm.$emit('connect', { source: 'src', target: 'end' })
    vf.vm.$emit('edgeDoubleClick', { edge: { id: 'missing' } })
    expect(wrapper.emitted('connect')).toHaveLength(2)
    expect(wrapper.emitted('remove-edge')).toBeUndefined()
  })

  it('preserves a dragged position on select and edits, supports keyboard movement and resets on request', async () => {
    const vf = await mountEditor([source, sink], [link('a', 'src', 'end')])
    const start = () => vf.props('nodes').find(n => n.id === 'src').position
    const original = { ...start() }
    const moved = { x: 76, y: 218 }
    vf.vm.$emit('nodeDragStop', { node: { id: 'src', position: moved } })
    await wrapper.setProps({ selectedId: 'src', nodes: [{ ...source, label: 'edited' }, sink] })
    expect(start()).toEqual(moved)
    const button = wrapper.get('[data-vfc-node-id="src"]')
    expect(button.attributes('aria-pressed')).toBe('true')
    await button.trigger('keydown', { key: 'ArrowDown' })
    expect(start().y).toBeGreaterThan(moved.y)
    await wrapper.get('[data-testid="vfc-auto-layout"]').trigger('click')
    expect(start()).toEqual(original)
    expect(source.position).toBeUndefined()
  })

  it('offers a single graph with an optional, separately docked minimap and functioning zoom and fit', async () => {
    await mountEditor([source, sink], [link('a', 'src', 'end')])
    expect(wrapper.findAll('.vue-flow')).toHaveLength(1)
    expect(wrapper.find('.vue-flow__minimap').exists()).toBe(false)
    expect(wrapper.find('.vue-flow__controls').exists()).toBe(false)
    const toggle = wrapper.get('[data-testid="vfc-minimap"]')
    await toggle.trigger('click')
    expect(wrapper.get('.vue-flow__minimap').element.closest('.vue-flow')).toBeNull()
    await toggle.trigger('click')
    const transform = () => wrapper.get('.vue-flow__transformationpane').element.style.transform
    await wrapper.get('[data-testid="vfc-fit-view"]').trigger('click')
    await flushPromises()
    const fitted = transform()
    await wrapper.get('[data-testid="vfc-zoom-in"]').trigger('click')
    await flushPromises()
    expect(transform()).not.toEqual(fitted)
    await wrapper.get('[data-testid="vfc-fit-view"]').trigger('click')
    await flushPromises()
    expect(transform()).toEqual(fitted)
  })

  it.each([false, true])('keeps a fitted merge in view during resizing (explicit fit: %s)', async explicit => {
    const nodes = [source, { ...source, id: 'other' }, { id: 'a', kind: 'MAP' }, { id: 'b', kind: 'MAP' }, { id: 'm', kind: 'UNION_ALL' }, sink]
    const edges = [link('a1', 'src', 'a'), link('a2', 'a', 'm', 'in0'), link('b1', 'other', 'b'), link('b2', 'b', 'm', 'in1'), link('c', 'm', 'end')]
    const vf = await mountEditor(nodes, edges, { selectedId: 'src' }, [1134, 555])
    await vi.waitFor(() => expect(vf.emitted('init')).toHaveLength(1), { interval: 5 })
    const [flow] = vf.emitted('init')[0]
    const resize = async (width, height) => {
      Object.assign(flow.dimensions.value, { width, height })
      await flushPromises()
    }
    const expectFits = () => {
      const { x, y, zoom } = flow.viewport.value
      const { width, height } = flow.dimensions.value
      const cards = vf.props('nodes')
      expect(cards).toHaveLength(6)
      for (const card of cards) {
        expect(x + card.position.x * zoom).toBeGreaterThanOrEqual(0)
        expect(x + (card.position.x + card.width) * zoom).toBeLessThanOrEqual(width)
        expect(y + card.position.y * zoom).toBeGreaterThanOrEqual(0)
        expect(y + (card.position.y + card.height) * zoom).toBeLessThanOrEqual(height)
      }
    }
    if (explicit) await wrapper.get('[data-testid="vfc-fit-view"]').trigger('click')
    await flushPromises()
    expectFits()
    expect(flow.viewport.value.zoom).toBeGreaterThan(1)
    await resize(722, 423)
    expectFits()
    expect(flow.viewport.value.zoom).toBeGreaterThanOrEqual(0.65)
    await resize(320, 290)
    if (explicit) expectFits()
    else expect(flow.viewport.value.zoom).toBeGreaterThanOrEqual(0.75)
    await resize(1134, 555)
    expectFits()
    expect(flow.viewport.value.zoom).toBeGreaterThan(1)
    const manual = { x: 78, y: 200, zoom: 1.25 }
    await flow.setViewport(manual)
    await resize(722, 423)
    expect(flow.viewport.value).toMatchObject(manual)
    // Panning to the target does not change the selected source. Resizing
    // must not fly back to a selection that was already outside the view.
    await resize(1134, 555)
    const targetView = { x: -550, y: 200, zoom: 1.25 }
    await flow.setViewport(targetView)
    const [first, , , , , last] = vf.props('nodes')
    const right = card => flow.viewport.value.x + (card.position.x + card.width) * flow.viewport.value.zoom
    expect(right(first)).toBeLessThan(0)
    expect(right(last)).toBeLessThanOrEqual(722)
    await resize(722, 423)
    expect(flow.viewport.value).toMatchObject(targetView)
    expect(right(last)).toBeLessThanOrEqual(722)
    await wrapper.get('[data-testid="vfc-fit-view"]').trigger('click')
    await resize(722, 150)
    expectFits()
  })

  it('opens a narrow split and merge legibly, with an explicit fit for the whole workflow', async () => {
    const nodes = [source, { ...source, id: 'other' }, { id: 'a', kind: 'MAP' }, { id: 'b', kind: 'MAP' }, { id: 'm', kind: 'UNION_ALL' }, sink]
    const edges = [link('a1', 'src', 'a'), link('a2', 'a', 'm', 'in0'), link('b1', 'other', 'b'), link('b2', 'b', 'm', 'in1'), link('c', 'm', 'end')]
    const vf = await mountEditor(nodes, edges, { selectedId: 'm', showMinimap: false }, [326, 292])
    const zoom = () => Number.parseInt(wrapper.get('.vfc-actions button[title]').text(), 10) / 100
    expect(zoom()).toBeGreaterThanOrEqual(0.75)
    expect(wrapper.find('[data-testid="vfc-minimap"]').exists()).toBe(false)
    expect(wrapper.findAll('.vue-flow__edge-path')).toHaveLength(5)
    await wrapper.get('[data-testid="vfc-fit-view"]').trigger('click')
    await flushPromises()
    const cards = vf.props('nodes')
    const right = Math.max(...cards.map(n => n.position.x + n.width))
    expect(zoom() * right).toBeLessThan(326)
    await wrapper.get('.vfc-actions button[title]').trigger('click')
    await flushPromises()
    expect(zoom()).toBe(1)
  })

  it('keeps compact linear mode selectable without editing handles or a second view', async () => {
    const vf = await mountEditor([source, sink], [link('a', 'src', 'end')], { interactive: false, readonly: true, height: '200px' })
    expect(wrapper.find('[data-testid="vfc-minimap"]').exists()).toBe(false)
    expect(wrapper.find('.vue-flow__minimap').exists()).toBe(false)
    expect(vf.props('nodesConnectable')).toBe(false)
    expect(vf.props('nodesDraggable')).toBe(false)
    await wrapper.get('[data-vfc-node-id="end"]').trigger('click')
    expect(wrapper.emitted('select')).toEqual([['end']])
    expect(wrapper.emitted('connect')).toBeUndefined()
  })
})

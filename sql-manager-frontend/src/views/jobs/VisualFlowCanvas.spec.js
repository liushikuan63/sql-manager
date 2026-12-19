import { afterEach, describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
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

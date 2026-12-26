import { describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import zh from '@/i18n/locales/zh-CN'
import en from '@/i18n/locales/en-US'
import VisualFlowCanvas from './VisualFlowCanvas.vue'
import DagNodeConfigForm from './DagNodeConfigForm.vue'
import { canEditDefinition, createWorkflowDagDefinition, emptyDraft, fileDagOrder } from './flowDefinition'
import { buildFlowTemplate } from './flowTemplates'

const createTestI18n = () => createI18n({ legacy: false, locale: 'zh-CN', messages: { 'zh-CN': zh, 'en-US': en } })
const stubs = { ElButton: { template: '<button><slot /></button>' } }

describe('R5-B3 multi-branch workflow DAG designer', () => {
  it('converts a linear JDBC draft without diverting rows to a disconnected ROUTE case', () => {
    const draft = emptyDraft()
    draft.source.dataSourceId = 1
    draft.source.schema = 'public'
    draft.source.table = 'orders'
    draft.sink.dataSourceId = 2
    draft.sink.schema = 'dw'
    draft.sink.table = 'orders_vip'
    const dag = createWorkflowDagDefinition(draft)
    expect(dag.protocolVersion).toBe(2)
    expect(dag.nodes.map(n => n.kind)).toEqual(['JDBC_SOURCE', 'MAP', 'JDBC_SINK', 'JDBC_SINK'])
    expect(fileDagOrder(dag)).toEqual(['source', 'mapping', 'sink', 'sink_2'])
    expect(dag.nodes[2].config).toMatchObject({ dataSourceId: 2, schema: 'dw', table: 'orders_vip' })
    expect(dag.nodes[3].config).toMatchObject({ dataSourceId: null, schema: '', table: '' })
    expect(dag.edges.filter(e => e.source === 'mapping').map(e => [e.sourcePort, e.target])).toEqual([
      ['out', 'sink'], ['out', 'sink_2']
    ])
    expect(canEditDefinition(dag)).toBe(true)
  })

  it('builds both new R5 workflow templates as valid v7 multi-branch DAGs', () => {
    const t = key => key
    for (const templateId of ['jdbc-route-multi-sink', 'http-route-file-db']) {
      const built = buildFlowTemplate(templateId, t)
      expect(built.dag.enabled).toBe(true)
      expect(built.dag.definition.protocolVersion).toBe(2)
      expect(fileDagOrder(built.dag.definition)).not.toBeNull()
      expect(canEditDefinition(built.dag.definition)).toBe(true)
    }
  })

  it('renders ROUTE multi-output visual canvas cleanly and emits select on node click', async () => {
    const nodes = [
      { id: 'route_1', kind: 'ROUTE', label: 'route_1', config: { matchMode: 'FIRST_MATCH', defaultPort: 'default', cases: [{ port: 'case_0', label: 'VIP' }] }, outputs: ['case_0', 'default'] },
      { id: 'sink_a', kind: 'JDBC_SINK', label: 'sink_a', config: {} }
    ]
    const edges = [
      { id: 'e1', source: 'route_1', sourcePort: 'case_0', target: 'sink_a', targetPort: 'in' }
    ]
    const wrapper = mount(VisualFlowCanvas, {
      props: { nodes, edges, interactive: true },
      global: { plugins: [createTestI18n()], stubs }
    })
    const routeNode = wrapper.find('[data-vfc-node-id="route_1"]')
    expect(routeNode.exists()).toBe(true)
    await routeNode.trigger('click')
    expect(wrapper.emitted('select')).toEqual([['route_1']])
    expect(wrapper.find('[data-vfc-edge-id="e1"]').text()).toContain('VIP')
  })

  it('exposes the HTTP wire format and retains an explicit zero retry count', async () => {
    const node = { id: 'http_1', kind: 'HTTP_SINK', config: { batchSize: 50, retryCount: 0 } }
    const wrapper = mount(DagNodeConfigForm, {
      props: { node },
      global: { plugins: [createTestI18n()], stubs }
    })
    const select = wrapper.get('[data-testid="http-sink-batch-mode"]')
    expect(select.findAll('option').map(option => option.attributes('value'))).toEqual(['JSON_ARRAY', 'NDJSON', 'SINGLE_RECORD'])
    expect(select.element.value).toBe('JSON_ARRAY')
    await select.setValue('SINGLE_RECORD')
    const config = wrapper.emitted('update:config')[0][0]
    expect(config).toEqual({ ...node.config, batchMode: 'SINGLE_RECORD' })
    await wrapper.setProps({ node: { ...node, config } })
    expect(wrapper.find('[data-testid="http-sink-batch-size"]').exists()).toBe(false)
    expect(wrapper.get('input[min="0"]').element.value).toBe('0')
  })

  it.each([
    ['KAFKA_SINK', 'kafka-bootstrap', 'Kafka REST Proxy'],
    ['RABBITMQ_SINK', 'rabbit-host', 'RabbitMQ Management HTTP API'],
    ['ROCKETMQ_SINK', 'rocket-namesrv', 'RocketMQ HTTP']
  ])('labels %s as an HTTP gateway', (kind, testId, label) => {
    const wrapper = mount(DagNodeConfigForm, {
      props: { node: { id: 'sink', kind, config: {} } },
      global: { plugins: [createTestI18n()], stubs }
    })
    expect(wrapper.get('[data-testid="' + testId + '"]').element.parentElement.textContent).toContain(label)
    expect(wrapper.find('input[max="65535"]').exists()).toBe(false)
  })

  it('renders P5 transform editors and secretRef datalist options in DagNodeConfigForm', () => {
    const maskWrapper = mount(DagNodeConfigForm, {
      props: {
        node: { id: 'mask_1', kind: 'MASK', config: { rules: [{ field: 'phone', strategy: 'PHONE' }] } },
        secrets: []
      },
      global: { plugins: [createTestI18n()], stubs }
    })
    expect(maskWrapper.find('[data-testid="dag-structured-form"]').exists()).toBe(true)
    expect(maskWrapper.html()).toContain('phone')

    const secretId = 'webhook_prod'
    const versionNo = 2
    const httpWrapper = mount(DagNodeConfigForm, {
      props: {
        node: { id: 'http_1', kind: 'HTTP_SINK', config: { url: 'https://hooks.example.com/ingest', method: 'POST', secretRef: '' } },
        secrets: [{ secretId, name: 'Prod Webhook', activeVersionNo: versionNo }]
      },
      global: { plugins: [createTestI18n()], stubs }
    })
    const options = httpWrapper.findAll('datalist option')
    expect(options.length).toBe(1)
    expect(options[0].attributes('value')).toBe(`secret://${secretId}@${versionNo}`)
  })

  it('rejects XLSX on HTTP_SOURCE, rejects SUBFLOW in v7 DAG, and enforces FILE_SINK maxBytes min', () => {
    const httpSourceWrapper = mount(DagNodeConfigForm, {
      props: {
        node: { id: 'http_src', kind: 'HTTP_SOURCE', config: { url: 'https://api.example.com/data', format: 'JSON_ARRAY', fields: [] } },
        secrets: []
      },
      global: { plugins: [createTestI18n()], stubs }
    })
    const httpFormats = httpSourceWrapper.findAll('[data-testid="dag-http-format"] option').map(o => o.attributes('value'))
    expect(httpFormats).toEqual(['CSV', 'JSON_ARRAY', 'NDJSON'])
    expect(httpFormats).not.toContain('XLSX')

    const fileSinkWrapper = mount(DagNodeConfigForm, {
      props: {
        node: { id: 'file_sink', kind: 'FILE_SINK', config: { format: 'XLSX', maxRows: 1000, timeoutSeconds: 60, maxValueBytes: 65536, maxBytes: 8388608 } },
        secrets: []
      },
      global: { plugins: [createTestI18n()], stubs }
    })
    const numberInputs = fileSinkWrapper.findAll('input[type="number"]')
    expect(numberInputs[3].attributes('min')).toBe('8388608')

    const invalidV7Subflow = {
      protocolVersion: 2,
      nodes: [
        { id: 'src', kind: 'JDBC_SOURCE', config: { dataSourceId: 1, schema: 'public', table: 'orders' } },
        { id: 'sub', kind: 'SUBFLOW', config: { flowId: 'f1', inputMap: [{ outer: 'id', inner: 'id' }], outputMap: [{ inner: 'id', outer: 'id' }] } },
        { id: 'sink', kind: 'JDBC_SINK', config: { dataSourceId: 2, schema: 'dw', table: 'orders' } }
      ],
      edges: [
        { id: 'e1', source: 'src', sourcePort: 'out', target: 'sub', targetPort: 'in' },
        { id: 'e2', source: 'sub', sourcePort: 'out', target: 'sink', targetPort: 'in' }
      ]
    }
    expect(fileDagOrder(invalidV7Subflow)).toBeNull()
  })
})

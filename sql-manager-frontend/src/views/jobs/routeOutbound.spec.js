import { describe, expect, it } from 'vitest'
import { draftPayload, emptyFileDagConfig, fileDagOrder, isFileDagDefinition, outboundSinkKinds, parseFileDagJson, readDraft, validFileDagConfig } from './flowDefinition'
import { buildFlowTemplate, listFlowTemplates } from './flowTemplates'

describe('P3 route & outbound sinks', () => {
  it.each(outboundSinkKinds)('checks explicit %s budgets without filling in omitted fields', kind => {
    const config = emptyFileDagConfig(kind)
    const budgets = { batchSize: [1, 500], timeoutSeconds: [1, 300], maxRows: [1, 100000], maxValueBytes: [1024, 1048576] }
    for (const key of Object.keys(budgets)) delete config[key]
    expect(validFileDagConfig(kind, config, true)).toBe(true)
    for (const [key, [min, max]] of Object.entries(budgets)) {
      expect(config).not.toHaveProperty(key)
      for (const value of [min, max]) {
        const parsed = parseFileDagJson(JSON.stringify({ ...config, [key]: value }))
        expect(validFileDagConfig(kind, parsed, true)).toBe(true)
      }
      for (const value of [min - 1, max + 1, null, String(min), min + 0.5, true]) {
        expect(validFileDagConfig(kind, { ...config, [key]: value }, true)).toBe(false)
      }
    }
  })

  it.each(outboundSinkKinds)('reopens %s history at the old limits and preserves the original numbers', kind => {
    const definition = buildFlowTemplate('route-outbound-dispatch', key => key).dag.definition
    const sink = definition.nodes.find(node => node.kind === 'KAFKA_SINK')
    sink.kind = kind
    sink.config = { ...emptyFileDagConfig(kind), batchSize: 1000, timeoutSeconds: 600 }
    const payload = draftPayload(readDraft({ name: 'history', definition }))
    expect(payload.definition.nodes.find(node => node.id === sink.id).config).toEqual(sink.config)
    expect(validFileDagConfig(kind, sink.config, true)).toBe(false)
    for (const patch of [{ batchSize: 1001 }, { timeoutSeconds: 601 }, { batchSize: null }, { timeoutSeconds: '300' }]) {
      const invalid = structuredClone(definition)
      Object.assign(invalid.nodes.find(node => node.id === sink.id).config, patch)
      expect(fileDagOrder(invalid)).toBeNull()
    }
  })

  it('accepts zero HTTP retries while rejecting a zero batch or an invalid retry budget', () => {
    const config = { ...emptyFileDagConfig('HTTP_SINK'), retryCount: 0 }
    expect(validFileDagConfig('HTTP_SINK', config)).toBe(true)
    expect(validFileDagConfig('HTTP_SINK', { ...config, retryCount: 5 })).toBe(true)
    expect(validFileDagConfig('HTTP_SINK', { ...config, batchSize: 0 })).toBe(false)
    for (const retryCount of [null, '0', 0.5, -1, 6]) {
      expect(validFileDagConfig('HTTP_SINK', { ...config, retryCount })).toBe(false)
    }
  })

  it.each([
    ['KAFKA_SINK', 'bootstrapServers', 'broker:9092'],
    ['RABBITMQ_SINK', 'host', 'broker'],
    ['ROCKETMQ_SINK', 'namesrvAddr', 'broker:9876']
  ])('requires a gateway URL for new %s edits while retaining legacy drafts', (kind, key, legacy) => {
    const config = emptyFileDagConfig(kind)
    expect(config[key]).toMatch(/^https?:/)
    for (const invalid of [legacy, 'https://bad:99999', 'http://user@host', 'https://host/a?b=1', 'http://host/#anchor']) {
      expect(validFileDagConfig(kind, { ...config, [key]: invalid })).toBe(false)
    }
    expect(validFileDagConfig(kind, { ...config, [key]: 'http://localhost:8082/gateway' })).toBe(true)
    const definition = buildFlowTemplate('route-outbound-dispatch', key => key).dag.definition
    const sink = definition.nodes.find(node => node.kind === 'KAFKA_SINK')
    sink.kind = kind
    sink.config = { ...config, [key]: legacy }
    expect(fileDagOrder(definition)).toContain(sink.id)
  })

  it('validates the available HTTP wire formats', () => {
    const config = emptyFileDagConfig('HTTP_SINK')
    expect(config.batchMode).toBe('JSON_ARRAY')
    for (const batchMode of ['JSON_ARRAY', 'NDJSON', 'SINGLE_RECORD']) {
      expect(validFileDagConfig('HTTP_SINK', { ...config, batchMode })).toBe(true)
    }
    expect(validFileDagConfig('HTTP_SINK', { ...config, batchMode: 'XML' })).toBe(false)
  })

  it('validates ROUTE and all four outbound sink configs', () => {
    expect(validFileDagConfig('ROUTE', emptyFileDagConfig('ROUTE'))).toBe(true)
    expect(validFileDagConfig('KAFKA_SINK', emptyFileDagConfig('KAFKA_SINK'))).toBe(true)
    expect(validFileDagConfig('RABBITMQ_SINK', emptyFileDagConfig('RABBITMQ_SINK'))).toBe(true)
    expect(validFileDagConfig('ROCKETMQ_SINK', emptyFileDagConfig('ROCKETMQ_SINK'))).toBe(true)
    expect(validFileDagConfig('HTTP_SINK', emptyFileDagConfig('HTTP_SINK'))).toBe(true)
    expect(validFileDagConfig('HTTP_SINK', { url: 'ftp://invalid' })).toBe(false)
  })

  it('orders route-outbound-dispatch template as a valid file-dag-v7 graph', () => {
    const t = key => key
    const list = listFlowTemplates(t)
    expect(list.some(item => item.id === 'route-outbound-dispatch')).toBe(true)
    const draft = buildFlowTemplate('route-outbound-dispatch', t)
    expect(draft.dag.enabled).toBe(true)
    expect(isFileDagDefinition(draft.dag.definition)).toBe(true)
    const order = fileDagOrder(draft.dag.definition)
    expect(order).not.toBeNull()
    expect(order[0]).toBe('events_csv')
    expect(order[1]).toBe('route_1')
    expect(order.length).toBe(5)
  })
})

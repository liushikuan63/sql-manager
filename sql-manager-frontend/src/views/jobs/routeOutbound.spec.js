import { describe, expect, it } from 'vitest'
import { emptyFileDagConfig, fileDagOrder, isFileDagDefinition, validFileDagConfig } from './flowDefinition'
import { buildFlowTemplate, listFlowTemplates } from './flowTemplates'

describe('P3 route & outbound sinks', () => {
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

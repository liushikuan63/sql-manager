import { describe, expect, it } from 'vitest'
import { buildFlowStart, buildFlowTemplate, listFlowTemplates } from './flowTemplates'
import { draftPayload, readDraft } from './flowDefinition'

const identityT = key => key

describe('workflow starting graphs', () => {
  it('round trips an unbound job with two independently editable mappings and no invented tables', () => {
    const draft = buildFlowStart()
    const definition = draft.dag.definition
    expect(definition.protocolVersion).toBe(2)
    const sources = definition.nodes.filter(node => node.kind === 'JDBC_SOURCE')
    const maps = definition.nodes.filter(node => node.kind === 'MAP')
    const sinks = definition.nodes.filter(node => node.kind === 'JDBC_SINK')
    expect(sources).toHaveLength(2)
    expect(maps).toHaveLength(2)
    expect(sinks).toHaveLength(1)
    for (const node of [...sources, ...sinks]) expect(node.config).toMatchObject({ dataSourceId: null, schema: '', table: '' })
    for (const map of maps) expect(map.config).toEqual({ mappings: [] })
    const merge = definition.nodes.find(node => node.kind === 'UNION_ALL')
    expect(definition.edges).toHaveLength(5)
    for (const [index, map] of maps.entries()) {
      expect(definition.edges).toContainEqual(expect.objectContaining({ source: sources[index].id, target: map.id, targetPort: 'in' }))
      expect(definition.edges).toContainEqual(expect.objectContaining({ source: map.id, target: merge.id, targetPort: `in${index}` }))
    }
    expect(definition.edges).toContainEqual(expect.objectContaining({ source: merge.id, target: sinks[0].id, targetPort: 'in' }))
    draft.name = 'Two unbound sources'
    expect(readDraft(draftPayload(draft)).dag.definition).toEqual(definition)
    sources[0].config.table = 'live'
    maps[0].config.mappings.push({ source: 'a', target: 'b' })
    expect(sources[1].config.table).toBe('')
    expect(maps[1].config.mappings).toEqual([])
    expect(buildFlowStart('union').dag.definition.nodes).not.toEqual(definition.nodes)
  })

  it('offers a join with explicit ports and no guessed right or left column', () => {
    const draft = buildFlowStart('join')
    const { nodes, edges } = draft.dag.definition
    const join = nodes.find(node => node.kind === 'JOIN')
    expect(join.config.keys).toEqual([{ left: '', right: '' }])
    const maps = nodes.filter(node => node.kind === 'MAP')
    expect(edges.filter(edge => edge.target === join.id).map(edge => [edge.source, edge.targetPort]))
      .toEqual([[maps[0].id, 'left'], [maps[1].id, 'right']])
    expect(() => draftPayload(draft)).toThrow()
  })

  it.each(['route', 'fanout'])('connects separate mappings and targets without losing the default branch (%s)', id => {
    const draft = buildFlowStart(id)
    const { nodes, edges } = draft.dag.definition
    const source = nodes.find(node => node.kind === 'JDBC_SOURCE')
    const route = nodes.find(node => node.kind === 'ROUTE')
    if (id === 'route') {
      expect(route.config.cases[0].predicate.field).toBe('')
      expect(route.config.defaultPort).toBe('default')
      expect(edges).toContainEqual(expect.objectContaining({ source: source.id, target: route.id }))
    } else expect(route).toBeUndefined()
    const maps = nodes.filter(node => node.kind === 'MAP')
    const sinks = nodes.filter(node => node.kind === 'JDBC_SINK')
    expect(sinks).toHaveLength(2)
    expect(maps).toHaveLength(2)
    expect(edges.filter(edge => edge.source === (route || source).id).map(edge => [edge.sourcePort, edge.target]))
      .toEqual([[route ? 'case_0' : 'out', maps[0].id], [route ? 'default' : 'out', maps[1].id]])
    for (const [index, sink] of sinks.entries()) {
      expect(sink.config).toMatchObject({ dataSourceId: null, table: '' })
      expect(edges).toContainEqual(expect.objectContaining({ source: maps[index].id, target: sink.id }))
      sink.config.dataSourceId = index + 1
      sink.config.table = 'archive'
    }
    if (route) route.config.cases[0].predicate.field = 'status'
    expect(readDraft(draftPayload(draft)).dag.definition).toEqual(draft.dag.definition)
  })

  it('builds linear jobs only by explicit choice and refuses unknown starts', () => {
    expect(draftPayload(buildFlowStart('linear')).definition.protocolVersion).toBe(1)
    expect(buildFlowStart('not-a-start')).toBeNull()
  })
})

describe('flowTemplates', () => {
  it('lists all built-in templates with id, title, and description', () => {
    const templates = listFlowTemplates(identityT)
    expect(templates.map(item => item.id)).toEqual([
      'jdbc-sync',
      'http-to-db',
      'csv-to-db',
      'file-jdbc-quality-reject',
      'jdbc-upsert-watermark',
      'jdbc-delete-marked',
      'clean-dedup-chain',
      'file-dag-join',
      'route-outbound-dispatch',
      'jdbc-route-multi-sink',
      'http-route-file-db'
    ])
    for (const item of templates) {
      expect(item.title).toBeTruthy()
      expect(item.description).toBeTruthy()
    }
  })

  it('JDBC REJECT starts with a nullable field, one assertion and a single INSERT target', () => {
    const draft = buildFlowTemplate('file-jdbc-quality-reject', identityT)
    expect(draft).toBeTruthy()
    const payload = draftPayload(draft)
    expect(payload.definition.protocolVersion).toBe(2)
    expect(payload.definition.nodes.map(node => node.kind)).toEqual(['FILE_SOURCE', 'ASSERT', 'JDBC_SINK'])
    const [source, guard, sink] = payload.definition.nodes
    expect(source.config).toEqual({ assetId: '', format: 'CSV', fields: [{ name: 'id', type: 'INT64', nullable: true }] })
    expect(guard.config).toEqual({ predicate: { op: 'IS_NOT_NULL', field: 'id' }, quality: { action: 'REJECT' } })
    expect(sink.config).toMatchObject({ table: 'accepted_rows', writeMode: 'INSERT', dataSourceId: null })
    expect(payload.definition.edges.map(edge => [edge.source, edge.target])).toEqual([[source.id, guard.id], [guard.id, sink.id]])
    expect(JSON.stringify(payload)).not.toContain('capability')
  })

  it('uses a change sequence for the watermark and the original order key for UPSERT', () => {
    const draft = buildFlowTemplate('jdbc-upsert-watermark', identityT)
    draft.source.dataSourceId = 1
    draft.sink.dataSourceId = 2
    const saved = draftPayload(draft)
    const [source, map, sink] = saved.definition.nodes
    expect(source.config).toMatchObject({ table: 'order_changes', watermarkMode: 'APPEND_ONLY', watermarkColumns: ['change_seq'] })
    expect(map.config.mappings).toEqual([
      { source: 'order_id', target: 'order_id' },
      { source: 'status', target: 'status' },
      { source: 'updated_at', target: 'updated_at' }
    ])
    expect(sink.config).toMatchObject({ table: 'dwd_orders', writeMode: 'UPSERT' })
    expect(draftPayload(readDraft(saved)).definition).toEqual(saved.definition)
  })

  it('filters the current delete batch before projecting the unchanged key', () => {
    const draft = buildFlowTemplate('jdbc-delete-marked', identityT)
    draft.source.dataSourceId = 1
    draft.sink.dataSourceId = 2
    const saved = draftPayload(draft)
    const [source, filter, map, sink] = saved.definition.nodes
    expect(source.config).toMatchObject({ table: 'customer_delete_batch', deleteFlagColumn: 'is_deleted' })
    expect(source.config).not.toHaveProperty('watermarkMode')
    expect(source.config).not.toHaveProperty('watermarkColumns')
    expect(filter).toMatchObject({ kind: 'FILTER', config: { predicate: { op: 'EQ', field: 'is_deleted', value: true } } })
    expect(map.config.mappings).toEqual([{ source: 'id', target: 'id' }])
    expect(sink.config).toMatchObject({ table: 'dim_customers', writeMode: 'DELETE_MARKED' })
    expect(draftPayload(readDraft(saved)).definition).toEqual(saved.definition)
  })

  it('builds valid drafts serializable by draftPayload for every template', () => {
    for (const item of listFlowTemplates(identityT)) {
      const draft = buildFlowTemplate(item.id, identityT)
      expect(draft).not.toBeNull()
      const payload = draftPayload(draft)
      expect(payload.name).toBeTruthy()
      expect(payload.definition).toBeTruthy()
      expect(Array.isArray(payload.definition.nodes)).toBe(true)
      expect(payload.definition.nodes.length).toBeGreaterThanOrEqual(2)
      if (item.id === 'file-dag-join') {
        expect(payload.definition.protocolVersion).toBe(2)
        expect(payload.definition.edges.length).toBe(3)
      }
      if (item.id === 'jdbc-upsert-watermark' || item.id === 'jdbc-delete-marked') {
        expect(payload.definition.protocolVersion).toBe(2)
      }
    }
    expect(buildFlowTemplate('non-existent', identityT)).toBeNull()
  })
})

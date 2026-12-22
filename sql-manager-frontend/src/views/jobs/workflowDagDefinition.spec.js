import { describe, expect, it } from 'vitest'
import zh from '@/i18n/locales/zh-CN'
import en from '@/i18n/locales/en-US'
import { canEditDefinition, cloneJson, createWorkflowDagDefinition, draftPayload, emptyDraft, emptyFileDagConfig,
  fileDagOrder, isWorkflowV7Dag, readDraft, validFileDagConfig, workflowDagConversionError } from './flowDefinition'

const edge = (id, source, target, targetPort = 'in') => ({ id, source, sourcePort: 'out', target, targetPort })
const mapping = (id, source, target) => ({ id, kind: 'MAP', config: { mappings: [{ source, target }] } })
const sides = { JOIN: ['left', 'right'], LOOKUP: ['main', 'lookup'], UNION_ALL: ['in0', 'in1'] }
const merge = (kind, id = 'merge') => ({ id, kind, config: {
  JOIN: { type: 'LEFT', keys: [{ left: 'order_no', right: 'ref_no' }] },
  LOOKUP: { match: [{ main: 'order_no', lookup: 'ref_no' }], project: [{ lookup: 'name', as: 'company' }], onMissing: 'NULL' },
  UNION_ALL: {}
}[kind] })
function graph(kind) {
  const [main, state] = sides[kind]
  return {
    protocolVersion: 2,
    nodes: [
      { id: 'a', kind: 'JDBC_SOURCE', config: { dataSourceId: 1, schema: 'public', table: 'orders' } },
      { id: 'b', kind: 'JDBC_SOURCE', config: { dataSourceRef: 'crm', schema: 'sales', table: 'contacts' } },
      mapping('a_map', 'order_id', 'order_no'), mapping('b_map', 'number', kind === 'UNION_ALL' ? 'order_no' : 'ref_no'),
      merge(kind), { id: 'sink', kind: 'JDBC_SINK', config: { dataSourceId: 3, schema: 'stats', table: 'history' } }
    ],
    edges: [edge('a_read', 'a', 'a_map'), edge('b_read', 'b', 'b_map'), edge('a_out', 'a_map', 'merge', main),
      edge('b_out', 'b_map', 'merge', state), edge('merged', 'merge', 'sink')]
  }
}
function roundTrip(definition) {
  const flow = { name: 'workflow', description: 'multi-input', definition: cloneJson(definition) }
  expect(canEditDefinition(definition)).toBe(true)
  const draft = readDraft(flow)
  expect(draft.dag.enabled).toBe(true)
  expect(draftPayload(draft)).toEqual(flow)
}
function reject(definition) {
  expect(canEditDefinition(definition)).toBe(false)
  expect(() => readDraft({ definition })).toThrow(TypeError)
  expect(() => draftPayload({ dag: { enabled: true, definition } })).toThrow(TypeError)
}

describe('v7 draft topology', () => {
  it.each(Object.keys(sides))('round-trips two mapped databases and shared upstreams feeding %s', kind => {
    const definition = graph(kind)
    if (kind === 'LOOKUP') definition.nodes[3].config.mappings.push({ source: 'company_name', target: 'name' })
    definition.nodes.reverse()
    definition.edges.reverse()
    roundTrip(definition)
    definition.nodes = definition.nodes.filter(node => node.id !== 'b')
    definition.edges.find(e => e.id === 'b_read').source = 'a'
    roundTrip(definition)
    expect(fileDagOrder(definition)).toEqual(['a', 'a_map', 'b_map', 'merge', 'sink'])
  })

  it.each(Object.keys(sides))('allows direct fan-out to distinct %s ports but not to the same port', kind => {
    const definition = graph(kind)
    definition.nodes = definition.nodes.filter(node => !['b', 'b_map'].includes(node.id))
    definition.edges.splice(1, 1)
    definition.edges[2].source = 'a_map'
    roundTrip(definition)
    definition.edges[2].targetPort = sides[kind][0]
    reject(definition)
  })

  it.each(['JOIN', 'LOOKUP'])('allows a previous merge to feed %s, but rejects a dependency cycle', kind => {
    const definition = graph('UNION_ALL')
    definition.nodes.push(merge(kind, 'second'))
    definition.edges.at(-1).source = 'second'
    definition.edges.push(edge('main', 'a_map', 'second', sides[kind][0]), edge('state', 'merge', 'second', sides[kind][1]))
    roundTrip(definition)
    definition.edges[2].source = 'second'
    reject(definition)
  })

  it('saves the unconfigured two-database skeleton, empty maps, and incomplete reference bindings', () => {
    const definition = graph('UNION_ALL')
    definition.nodes[0].config = emptyFileDagConfig('JDBC_SOURCE')
    definition.nodes[1].config = emptyFileDagConfig('JDBC_SOURCE')
    definition.nodes[2].config.mappings = []
    definition.nodes[3].config.mappings = []
    definition.nodes[5].config = emptyFileDagConfig('JDBC_SINK')
    const flow = draftPayload({ ...emptyDraft(), dag: { enabled: true, definition } })
    expect(flow.definition).toEqual(definition)
    roundTrip(definition)
    definition.nodes[1].config = { dataSourceRef: '', schema: '', table: '' }
    roundTrip(definition)
  })

  it('distinguishes unbound converted sinks from duplicate bound references', () => {
    const draft = emptyDraft()
    Object.assign(draft.source, { bindingMode: 'REF', dataSourceRef: '' })
    const converted = createWorkflowDagDefinition(draft)
    expect(converted.nodes[0].config).toHaveProperty('dataSourceRef', '')
    roundTrip(converted)
    converted.nodes[2].config = { dataSourceRef: 'warehouse', schema: 'archive', table: 'users' }
    converted.nodes[3].config = cloneJson(converted.nodes[2].config)
    reject(converted)
    converted.nodes[3].config.dataSourceRef = 'replica'
    roundTrip(converted)
  })

  it('only compares actual targets; changing the binding or the table resolves a collision', () => {
    const definition = graph('JOIN')
    const extra = { id: 'other', kind: 'JDBC_SINK', config: cloneJson(definition.nodes.at(-1).config) }
    definition.nodes.push(extra)
    definition.edges.push(edge('also', 'merge', extra.id))
    reject(definition)
    extra.config.dataSourceId++
    roundTrip(definition)
    extra.config.dataSourceId--
    extra.config.table = 'another'
    roundTrip(definition)
    definition.nodes[5].config.table = extra.config.table = ''
    roundTrip(definition)
  })

  it.each([
    ['wrong source port', d => { d.edges[3].sourcePort = 'case_0' }],
    ['missing side', d => { d.edges.splice(3, 1) }],
    ['incorrect port', d => { d.edges[3].targetPort = 'lookup' }],
    ['ambiguous binding', d => { d.nodes[1].config.dataSourceId = 2 }],
    ['unknown node property', d => { d.nodes[3].unknown = true }],
    ['malformed config', d => { d.nodes[0].config = 'bad' }],
    ['uneditable node list', d => { d.nodes = {} }],
    ['QUERY in a DAG', d => { d.nodes[0].config = { sourceMode: 'QUERY', querySql: 'SELECT 1' } }]
  ])('protects the draft against %s', (_name, mutate) => {
    const definition = graph('JOIN')
    mutate(definition)
    reject(definition)
  })

  it.each([
    ['watermark', 0, { watermarkMode: 'APPEND_ONLY', watermarkColumns: ['updated'] }],
    ['delete flag', 0, { deleteFlagColumn: 'deleted' }],
    ['UPSERT', 5, { writeMode: 'UPSERT' }],
    ['DELETE_MARKED', 5, { writeMode: 'DELETE_MARKED' }]
  ])('blocks new %s JSON in v7 while letting an existing draft be opened and repaired', (_name, index, settings) => {
    const definition = graph('UNION_ALL')
    const node = definition.nodes[index]
    const repaired = cloneJson(node.config)
    Object.assign(node.config, settings)
    expect(validFileDagConfig(node.kind, node.config, true)).toBe(false)
    roundTrip(definition)
    node.config = repaired
    expect(validFileDagConfig(node.kind, node.config, true)).toBe(true)
    roundTrip(definition)
  })
})

describe('linear to v7 conversion', () => {
  it('keeps the complete chain, active bindings, legacy IDs, exact strings and parameters without guessing ROUTE', () => {
    const draft = emptyDraft()
    draft.parameters = [{ type: 'INT64', name: 'limit', default: '9007199254740993' }]
    draft.chain = { enabled: true, steps: [mapping('sink_2', 'cust', 'client'), {
      id: 'check', kind: 'FILTER', config: { predicate: { op: 'GT', field: 'client', value: '9007199254740993' } }
    }] }
    Object.assign(draft.source, { dataSourceId: 5, table: 'users', schema: 'in', whereCondition: 'active = 1' })
    Object.assign(draft.sink, { bindingMode: 'REF', dataSourceRef: 'target', schema: 'out', table: 'customers' })
    const flow = draftPayload(draft)
    flow.definition.edges.at(-1).id = 'branch_2'
    flow.definition.nodes.reverse()
    flow.definition.edges.reverse()
    const restored = readDraft(flow)
    const before = cloneJson(restored)
    expect(workflowDagConversionError(restored)).toBeNull()
    const converted = createWorkflowDagDefinition(restored)
    expect(restored).toEqual(before)
    expect(converted.parameters).toEqual(draft.parameters)
    expect(converted.nodes.slice(0, -1)).toEqual(flow.definition.nodes)
    expect(converted.edges.slice(0, -1)).toEqual(flow.definition.edges)
    expect(converted.nodes.at(-1).config).toMatchObject({ dataSourceId: null, table: '', schema: '' })
    expect(converted.edges.at(-1)).toMatchObject({ source: 'check', sourcePort: 'out', target: converted.nodes.at(-1).id })
    roundTrip(converted)
    converted.parameters[0].name = 'changed'
    expect(restored).toEqual(before)
  })

  it('preserves legacy mappings and the original output when a file input requires a pending file branch for v7', () => {
    const draft = emptyDraft()
    draft.sourceKind = 'FILE_SOURCE'
    draft.fileSource = { assetId: 'input', format: 'CSV', fields: [{ name: 'Customer', type: 'INT64', nullable: false }] }
    draft.mappings = [{ source: 'Customer', target: 'client' }]
    Object.assign(draft.sink, { dataSourceId: 8, schema: 'out', table: 'users' })
    const original = draftPayload(draft).definition
    const converted = createWorkflowDagDefinition(draft)
    expect(converted.nodes.slice(0, 3)).toEqual(original.nodes)
    expect(converted.edges.slice(0, 2)).toEqual(original.edges)
    expect(converted.nodes.slice(3).map(n => n.kind)).toEqual(['MAP', 'FILE_SINK'])
    expect(converted.nodes[3].config).toEqual({ mappings: [] })
    expect(isWorkflowV7Dag(converted)).toBe(true)
    roundTrip(converted)
  })

  it('retains a file output with its chosen format and budget', () => {
    const draft = emptyDraft()
    draft.sinkKind = 'FILE_SINK'
    draft.fileSink.format = 'NDJSON'
    draft.fileSink.maxRows = 300
    draft.chain = { enabled: true, steps: [mapping('rename', 'hour', 'time')] }
    const converted = createWorkflowDagDefinition(draft)
    expect(converted.nodes[2].config).toEqual(draft.fileSink)
    expect(converted.nodes.at(-1).kind).toBe('JDBC_SINK')
    roundTrip(converted)
  })

  it.each([
    ['query', d => { d.source.sourceMode = 'QUERY' }],
    ['query', d => { d.source.querySql = 'SELECT 1' }],
    ['incremental', d => { d.source.watermarkMode = 'APPEND_ONLY' }],
    ['incremental', d => { d.source.watermarkColumns = ['updated'] }],
    ['incremental', d => { d.source.deleteFlagColumn = 'deleted' }],
    ['writeMode', d => { d.sink.writeMode = 'DELETE_MARKED' }],
    ['writeMode', d => { d.sink.writeMode = 'UPSERT' }],
    ['reject', d => { d.chain = { enabled: true, steps: [{ kind: 'ASSERT', config: { quality: { action: 'REJECT' } } }] } }],
    ['unsupported', d => { d.source.future = true }],
    ['unsupported', d => { d.parameters = [{ name: 'batch', type: 'UNKNOWN' }] }],
    ['unsupported', d => { d.chain = { enabled: true, steps: [{ ...mapping('copy', 'before', 'after'), future: true }] } }],
    ['unsupported', d => { d.chain = { enabled: true, steps: [{ id: 'custom', kind: 'UNKNOWN', config: {} }] } }],
    ['unsupported', d => { d.dag = { enabled: true, definition: graph('UNION_ALL') } }]
  ])('returns a localized %s error instead of dropping linear settings', (reason, configure) => {
    const draft = emptyDraft()
    configure(draft)
    const original = cloneJson(draft)
    const key = `dfDagLogic.${reason}`
    expect(() => createWorkflowDagDefinition(draft)).toThrow(key)
    expect(workflowDagConversionError(draft)).toBe(key)
    for (const language of [zh, en]) expect(language.dfDagLogic[reason]).toBeTruthy()
    expect(draft).toEqual(original)
  })
})

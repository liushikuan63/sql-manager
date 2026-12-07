import { describe, expect, it } from 'vitest'
import { canEditDefinition, chainStepKinds, cloneJson, createFileDagDefinition, draftPayload, emptyDraft, fileDagOrder, parseFileDagJson, readDraft, validFileDagConfig } from './flowDefinition'

const edge = (id, source, target, targetPort = 'in') => ({ id, source, sourcePort: 'out', target, targetPort })
function definition() {
  const draft = emptyDraft()
  const source = { assetId: '8c494b30-0c0f-8a72-aeca-8edfa007bd83', format: 'NDJSON', fields: [{ name: 'id', type: 'INT64', nullable: false }] }
  const graph = createFileDagDefinition(source, { ...draft.sink, dataSourceId: 3, schema: 'archive', table: 'rows' })
  graph.nodes[1].config.assetId = '8c494b30-0c0f-8a72-aeca-8edfa007bd84'
  graph.nodes.splice(2, 0, { id: 'project', kind: 'MAP', config: { mappings: [{ source: 'id', target: 'id' }] } })
  graph.edges[0] = edge('first', 'read_a', 'project')
  graph.edges.push(edge('project_to_merge', 'project', 'merge', 'in0'))
  return graph
}

describe('bounded file DAG lossless draft contract', () => {
  it('preserves node order, edge IDs, ports, assets and exact literal strings through read/save', () => {
    const graph = definition()
    graph.nodes.push({ id: 'filter', kind: 'FILTER', config: { predicate: { op: 'AND', args: [{ op: 'GT', field: 'id', value: '9007199254740993' }, { op: 'NOT', arg: { op: 'IS_NULL', field: 'id' } }] } } })
    graph.edges.find(item => item.id === 'merge_to_sink').target = 'filter'
    graph.edges.push(edge('filter_to_sink', 'filter', 'sink'))
    graph.nodes.reverse()
    graph.edges.reverse()
    const original = cloneJson(graph)
    const draft = readDraft({ name: 'DAG', description: 'kept', definition: graph })
    expect(draft.dag.enabled).toBe(true)
    expect(draft.chain.enabled).toBe(false)
    expect(fileDagOrder(graph)).toEqual(['read_a', 'project', 'read_b', 'merge', 'filter', 'sink'])
    expect(draftPayload(draft)).toEqual({ name: 'DAG', description: 'kept', definition: original })
    draft.dag.definition.nodes.find(node => node.id === 'read_a').config.fields[0].name = 'changed'
    expect(graph).toEqual(original)
  })
  it('supports true source fanout into distinct branches and explicit UNION_ALL', () => {
    const graph = definition()
    graph.nodes = graph.nodes.filter(node => node.id !== 'read_b')
    graph.nodes.push({ id: 'other', kind: 'FILTER', config: { predicate: { op: 'IS_NOT_NULL', field: 'id' } } })
    graph.edges = graph.edges.filter(item => item.source !== 'read_b')
    graph.edges.push(edge('fork', 'read_a', 'other'), edge('second_branch', 'other', 'merge', 'in1'))
    expect(canEditDefinition(graph)).toBe(true)
    expect(fileDagOrder(graph)).toEqual(['read_a', 'other', 'project', 'merge', 'sink'])
  })
  it('creates an independent incomplete DAG without mutating the original source or sink', () => {
    const draft = emptyDraft()
    const before = cloneJson(draft)
    const graph = createFileDagDefinition(draft.fileSource, draft.sink)
    expect(canEditDefinition(graph)).toBe(true)
    graph.nodes[0].config.fields.push({ name: 'id', type: 'INT64' })
    expect(graph.nodes[1].config.fields).toEqual([])
    expect(draft).toEqual(before)
  })
  it.each([
    ['future protocol', graph => { graph.protocolVersion = 3 }],
    ['future root property', graph => { graph.schedule = {} }],
    ['future node property', graph => { graph.nodes[0].extra = true }],
    ['unknown kind', graph => { graph.nodes[0].kind = 'HTTP_SOURCE' }],
    ['unknown config', graph => { graph.nodes[0].config.future = true }],
    ['union config', graph => { graph.nodes.find(node => node.kind === 'UNION_ALL').config.mode = 'DISTINCT' }],
    ['duplicate node', graph => { graph.nodes.push(cloneJson(graph.nodes[0])) }],
    ['duplicate edge', graph => { graph.edges.push(cloneJson(graph.edges[0])) }],
    ['unknown edge property', graph => { graph.edges[0].future = true }],
    ['missing input', graph => { graph.edges.pop() }],
    ['disconnected node', graph => { graph.nodes.push({ id: 'orphan', kind: 'MAP', config: { mappings: [] } }) }],
    ['missing endpoint', graph => { graph.edges[0].target = 'absent' }],
    ['self loop', graph => { graph.edges[0].target = graph.edges[0].source }],
    ['source input', graph => { graph.edges.push(edge('back', 'sink', 'read_a')) }],
    ['sink output', graph => { graph.edges.push(edge('back', 'sink', 'project')) }],
    ['wrong source port', graph => { graph.edges[0].sourcePort = 'future' }],
    ['nonunion input port', graph => { graph.edges[0].targetPort = 'in0' }],
    ['nonconsecutive union input', graph => { graph.edges.find(item => item.targetPort === 'in1').targetPort = 'in2' }],
    ['duplicate union input', graph => { graph.edges.find(item => item.targetPort === 'in1').targetPort = 'in0' }],
    ['union input limit', graph => { graph.edges.find(item => item.targetPort === 'in1').targetPort = 'in8' }],
    ['implicit multiinput', graph => { graph.edges.find(item => item.source === 'read_b').target = 'project'; graph.edges.find(item => item.source === 'read_b').targetPort = 'in' }],
    ['parallel parent path', graph => { graph.edges.find(item => item.source === 'read_b').source = 'project' }],
    ['second sink', graph => { graph.nodes.push({ id: 'sink_b', kind: 'JDBC_SINK', config: cloneJson(graph.nodes.find(node => node.kind === 'JDBC_SINK').config) }) }],
    ['node limit', graph => { while (graph.nodes.length < 33) graph.nodes.push({ id: `node_${graph.nodes.length}`, kind: 'MAP', config: { mappings: [] } }) }],
    ['edge limit', graph => { while (graph.edges.length < 65) graph.edges.push(edge(`extra_${graph.edges.length}`, 'read_a', 'merge', 'in7')) }],
    ['unsafe literal', graph => { graph.nodes.push({ id: 'unsafe', kind: 'FILTER', config: { predicate: { op: 'EQ', field: 'id', value: 9007199254740992 } } }) }]
  ])('rejects %s without flattening or mutating its original graph', (_label, mutate) => {
    const graph = definition()
    mutate(graph)
    const original = structuredClone(graph)
    expect(canEditDefinition(graph)).toBe(false)
    expect(fileDagOrder(graph)).toBeNull()
    expect(() => readDraft({ name: 'read only', definition: graph })).toThrow()
    expect(() => draftPayload({ ...emptyDraft(), dag: { enabled: true, definition: graph } })).toThrow()
    expect(graph).toEqual(original)
  })
  it('round-trips string DAG operators without enabling them in legacy chains', () => {
    const graph = definition()
    graph.nodes.push({ id: 'normalize', kind: 'STRING', config: { fields: [{ name: '名称', action: 'TRIM' }] } })
    graph.edges.find(item => item.id === 'merge_to_sink').target = 'normalize'
    graph.edges.push(edge('normalize_sink', 'normalize', 'sink'))
    expect(canEditDefinition(graph)).toBe(true)
    expect(chainStepKinds).not.toContain('STRING')
    expect(draftPayload(readDraft({ name: 'strings', definition: graph })).definition).toEqual(graph)
    for (const name of ['名称', 'column with spaces', '__proto__']) {
      for (const action of ['TRIM', 'LOWER', 'UPPER']) expect(validFileDagConfig('STRING', { fields: [{ name, action }] })).toBe(true)
    }
  })
  it.each([
    {}, { fields: [] }, { fields: [{ name: '', action: 'TRIM' }] },
    { fields: [{ name: 'v', action: 'SCRIPT' }] }, { fields: [{ name: 'v', action: 'trim' }] },
    { fields: [{ name: 'v', action: 'TRIM', expression: 'script' }] },
    { fields: [{ name: 'v', action: 'TRIM' }, { name: 'v', action: 'LOWER' }] },
    { fields: [{ name: 'v', action: 'LOWER' }], locale: 'tr' },
    { fields: [{ name: String.fromCharCode(0), action: 'LOWER' }] },
    { fields: [{ name: String.fromCharCode(0xD800), action: 'TRIM' }] },
    { fields: [{ name: '   ', action: 'TRIM' }] }
  ])('rejects unsupported STRING config %j', config => {
    expect(validFileDagConfig('STRING', config)).toBe(false)
  })
  it.each(['9007199254740993', '-9007199254740993', '1e20', '0.1000000000000000001', '1e-400', '1e400'])('rejects lossy numeric token %s before the editor can save it', token => {
    expect(() => parseFileDagJson(`{"predicate":{"op":"EQ","field":"id","value":${token}}}`)).toThrow('INEXACT_DAG_NUMBER')
  })
  it.each(['0', '-0', '12.50', '1.25e-3', '9007199254740991'])('keeps exact supported number %s', token => {
    expect(parseFileDagJson(`{"value":${token}}`).value).toBe(Number(token))
  })
  it('preserves quoted exact values and escaped numeric-looking strings without scanning their contents', () => {
    const value = { value: '9007199254740993', text: 'escaped "0.1000000000000000001" \\ 1e400' }
    expect(parseFileDagJson(JSON.stringify(value))).toEqual(value)
    expect(validFileDagConfig('FILTER', { predicate: { op: 'EQ', field: 'id', value: value.value } })).toBe(true)
    expect(() => parseFileDagJson('{')).toThrow()
  })
})

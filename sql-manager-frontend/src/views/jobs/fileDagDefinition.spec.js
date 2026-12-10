import { describe, expect, it } from 'vitest'
import { canEditDefinition, chainStepKinds, cloneJson, createFileDagDefinition, draftPayload, emptyDraft, emptyFileDagConfig, fileDagNodeKinds, fileDagOrder, isFileDagDefinition, parseFileDagJson, readDraft, validFileDagConfig, validSubflowConfig } from './flowDefinition'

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
const dagSource = name => ({ assetId: `asset-${name}`, format: 'NDJSON', fields: [{ name: 'id', type: 'INT64', nullable: false }] })
const dagSink = () => ({ dataSourceId: 3, schema: 'public', table: 'rows' })
const dagLookup = () => ({ match: [{ main: 'id', lookup: 'uid' }], project: [{ lookup: 'name', as: 'user_name' }], onMissing: 'FAIL' })
const dagJoin = () => ({ type: 'INNER', keys: [{ left: 'id', right: 'uid' }] })
const dagSides = kind => kind === 'LOOKUP' ? ['main', 'lookup'] : ['left', 'right']
const dagTransform = kind => kind === 'LOOKUP'
  ? { id: 'lk', kind, config: dagLookup() } : { id: 'jn', kind, config: dagJoin() }
/** Minimal legal v3/v4 graph: read_a -> main/left, read_b -> lookup/right, operator -> sink. */
function dagOperatorGraph(kind) {
  const transform = dagTransform(kind)
  const [streamed, state] = dagSides(kind)
  return {
    protocolVersion: 2,
    nodes: [
      { id: 'read_a', kind: 'FILE_SOURCE', config: dagSource('a') },
      { id: 'read_b', kind: 'FILE_SOURCE', config: dagSource('b') },
      transform,
      { id: 'sink', kind: 'JDBC_SINK', config: dagSink() }
    ],
    edges: [
      edge('a_out', 'read_a', transform.id, streamed),
      edge('b_out', 'read_b', transform.id, state),
      edge('op_out', transform.id, 'sink')
    ]
  }
}
const dagNodeOf = (graph, id) => graph.nodes.find(node => node.id === id)

describe('file DAG capability detection and LOOKUP/JOIN topology', () => {
  it.each(['LOOKUP', 'JOIN'])('routes a %s graph into the file DAG contract without UNION_ALL', kind => {
    const graph = dagOperatorGraph(kind)
    expect(isFileDagDefinition(graph)).toBe(true)
    expect(canEditDefinition(graph)).toBe(true)
    expect(fileDagOrder(graph)).toEqual(['read_a', 'read_b', kind === 'LOOKUP' ? 'lk' : 'jn', 'sink'])
    // Both new kinds are part of the edited node-kind surface, and neither replaces UNION_ALL.
    expect(fileDagNodeKinds).toEqual(expect.arrayContaining(['UNION_ALL', 'LOOKUP', 'JOIN']))
    expect(fileDagNodeKinds).not.toContain('ASSERT')
  })

  it('keeps a protocol-2 transform chain outside the file DAG contract', () => {
    const graph = {
      protocolVersion: 2,
      nodes: [
        { id: 'read_a', kind: 'FILE_SOURCE', config: dagSource('a') },
        { id: 'm1', kind: 'MAP', config: { mappings: [{ source: 'id', target: 'id' }] } },
        { id: 'm2', kind: 'FILTER', config: { predicate: { op: 'IS_NOT_NULL', field: 'id' } } },
        { id: 'sink', kind: 'JDBC_SINK', config: dagSink() }
      ],
      edges: [edge('m1_in', 'read_a', 'm1'), edge('m2_in', 'm1', 'm2'), edge('sink_in', 'm2', 'sink')]
    }
    expect(isFileDagDefinition(graph)).toBe(false)
    expect(fileDagOrder(graph)).toBeNull()
  })

  it('does not route a UNION_ALL-free graph without LOOKUP or JOIN into the DAG contract', () => {
    const graph = {
      protocolVersion: 2,
      nodes: [
        { id: 'read_a', kind: 'FILE_SOURCE', config: dagSource('a') },
        { id: 'm1', kind: 'MAP', config: { mappings: [{ source: 'id', target: 'id' }] } },
        { id: 'm2', kind: 'MAP', config: { mappings: [{ source: 'id', target: 'id' }] } },
        { id: 'sink', kind: 'JDBC_SINK', config: dagSink() }
      ],
      edges: [edge('m1_in', 'read_a', 'm1'), edge('m2_in', 'm1', 'm2'), edge('sink_in', 'm2', 'sink')]
    }
    expect(isFileDagDefinition(graph)).toBe(false)
    expect(fileDagOrder(graph)).toBeNull()
  })
})

describe('validFileDagConfig LOOKUP contract', () => {
  it.each(Object.entries({
    'one match key and one projection': dagLookup(),
    'the optional key repeating match[].main': { ...dagLookup(), key: ['id'] },
    'four match keys with sixteen projections': {
      match: [{ main: 'a', lookup: 'x' }, { main: 'b', lookup: 'y' }, { main: 'c', lookup: 'z' }, { main: 'd', lookup: 'w' }],
      project: Array.from({ length: 16 }, (_, index) => ({ lookup: `value_${index}`, as: `alias_${index}` })),
      onMissing: 'NULL'
    },
    'the lower budget bounds': { ...dagLookup(), maxRows: 1, maxBufferBytes: 1024 },
    'the upper budget bounds': { ...dagLookup(), maxRows: 100000, maxBufferBytes: 67108864 },
    'non-ASCII identifiers without controls': { match: [{ main: '名称', lookup: 'uid' }], project: [{ lookup: '名字', as: '输出名' }], onMissing: 'FAIL' }
  }))('accepts %s', (_label, config) => {
    expect(validFileDagConfig('LOOKUP', config)).toBe(true)
  })

  it.each(Object.entries({
    'a missing match list': {},
    'an unknown key': { ...dagLookup(), maxOutputRows: 10 },
    'an empty match list': { ...dagLookup(), match: [] },
    'five match keys': { ...dagLookup(), match: Array.from({ length: 5 }, (_, index) => ({ main: `m${index}`, lookup: `l${index}` })) },
    'a duplicate main name': { ...dagLookup(), match: [{ main: 'id', lookup: 'uid' }, { main: 'id', lookup: 'other' }] },
    'a duplicate lookup name': { ...dagLookup(), match: [{ main: 'id', lookup: 'uid' }, { main: 'other', lookup: 'uid' }] },
    'a match row with an extra key': { ...dagLookup(), match: [{ main: 'id', lookup: 'uid', type: 'INT64' }] },
    'a blank main name': { ...dagLookup(), match: [{ main: '   ', lookup: 'uid' }] },
    'a control character in a lookup name': { ...dagLookup(), match: [{ main: 'id', lookup: `u${String.fromCharCode(0)}id` }] },
    'a name longer than 128 characters': { ...dagLookup(), match: [{ main: 'i'.repeat(129), lookup: 'uid' }] },
    'a key that disagrees with match[].main': { ...dagLookup(), key: ['uid'] },
    'a key with the wrong length': { ...dagLookup(), key: [] },
    'a key that is not an array': { ...dagLookup(), key: 'id' },
    'an empty project list': { ...dagLookup(), project: [] },
    'seventeen projections': { ...dagLookup(), project: Array.from({ length: 17 }, (_, index) => ({ lookup: `value_${index}`, as: `alias_${index}` })) },
    'a duplicate projection source': { ...dagLookup(), project: [{ lookup: 'name', as: 'a' }, { lookup: 'name', as: 'b' }] },
    'a duplicate projection alias': { ...dagLookup(), project: [{ lookup: 'name', as: 'a' }, { lookup: 'level', as: 'a' }] },
    'a projection row with an unknown key': { ...dagLookup(), project: [{ lookup: 'name', target: 'a' }] },
    'a missing onMissing': { match: [{ main: 'id', lookup: 'uid' }], project: [{ lookup: 'name', as: 'user_name' }] },
    'an unknown onMissing': { ...dagLookup(), onMissing: 'DROP' },
    'a zero maxRows': { ...dagLookup(), maxRows: 0 },
    'a maxRows above the bound': { ...dagLookup(), maxRows: 100001 },
    'a fractional maxRows': { ...dagLookup(), maxRows: 1.5 },
    'a maxBufferBytes below the bound': { ...dagLookup(), maxBufferBytes: 1023 },
    'a maxBufferBytes above the bound': { ...dagLookup(), maxBufferBytes: 67108865 }
  }))('rejects %s', (_label, config) => {
    expect(validFileDagConfig('LOOKUP', config)).toBe(false)
  })
})

describe('validFileDagConfig JOIN contract', () => {
  it.each(Object.entries({
    'the contract example': { type: 'LEFT', keys: [{ left: 'id', right: 'uid' }], project: [{ right: 'name', as: 'user_name' }], maxOutputRows: 10000, maxBufferBytes: 8388608, maxFanoutPerKey: 100 },
    'an absent optional projection': dagJoin(),
    'four keys with sixteen projections': {
      type: 'LEFT',
      keys: [{ left: 'a', right: 'v' }, { left: 'b', right: 'w' }, { left: 'c', right: 'x' }, { left: 'd', right: 'y' }],
      project: Array.from({ length: 16 }, (_, index) => ({ right: `field_${index}`, as: `alias_${index}` }))
    },
    'the lower budget bounds': { ...dagJoin(), maxOutputRows: 1, maxBufferBytes: 1024, maxFanoutPerKey: 1 },
    'the upper budget bounds': { ...dagJoin(), maxOutputRows: 100000, maxBufferBytes: 67108864, maxFanoutPerKey: 1000 }
  }))('accepts %s', (_label, config) => {
    expect(validFileDagConfig('JOIN', config)).toBe(true)
  })

  it.each(Object.entries({
    'a missing type and keys': {},
    'an unknown key': { ...dagJoin(), maxRows: 10 },
    'a missing type': { keys: [{ left: 'id', right: 'uid' }] },
    'an unsupported join type': { ...dagJoin(), type: 'FULL' },
    'a lowercase join type': { ...dagJoin(), type: 'inner' },
    'an empty key list': { ...dagJoin(), keys: [] },
    'five equality keys': { ...dagJoin(), keys: Array.from({ length: 5 }, (_, index) => ({ left: `l${index}`, right: `r${index}` })) },
    'a duplicate left name': { ...dagJoin(), keys: [{ left: 'id', right: 'uid' }, { left: 'id', right: 'other' }] },
    'a duplicate right name': { ...dagJoin(), keys: [{ left: 'id', right: 'uid' }, { left: 'other', right: 'uid' }] },
    'a key row with an extra key': { ...dagJoin(), keys: [{ left: 'id', right: 'uid', type: 'INT64' }] },
    'a blank right name': { ...dagJoin(), keys: [{ left: 'id', right: ' ' }] },
    'a surrogate in a left name': { ...dagJoin(), keys: [{ left: String.fromCharCode(0xd800), right: 'uid' }] },
    'an explicitly empty projection list': { ...dagJoin(), project: [] },
    'seventeen projections': { ...dagJoin(), project: Array.from({ length: 17 }, (_, index) => ({ right: `field_${index}`, as: `alias_${index}` })) },
    'a duplicate projection source': { ...dagJoin(), project: [{ right: 'name', as: 'a' }, { right: 'name', as: 'b' }] },
    'a duplicate projection alias': { ...dagJoin(), project: [{ right: 'name', as: 'a' }, { right: 'level', as: 'a' }] },
    'a zero maxOutputRows': { ...dagJoin(), maxOutputRows: 0 },
    'a maxOutputRows above the bound': { ...dagJoin(), maxOutputRows: 100001 },
    'a maxBufferBytes below the bound': { ...dagJoin(), maxBufferBytes: 1023 },
    'a maxBufferBytes above the bound': { ...dagJoin(), maxBufferBytes: 67108865 },
    'a zero maxFanoutPerKey': { ...dagJoin(), maxFanoutPerKey: 0 },
    'a maxFanoutPerKey above the bound': { ...dagJoin(), maxFanoutPerKey: 1001 }
  }))('rejects %s', (_label, config) => {
    expect(validFileDagConfig('JOIN', config)).toBe(false)
  })
})

describe('fileDagOrder LOOKUP/JOIN ports and state sources', () => {
  it.each([
    ['a lookup edge on a plain input port', 'LOOKUP', graph => { graph.edges[0].targetPort = 'in' }],
    ['a lookup edge on the union port family', 'LOOKUP', graph => { graph.edges[0].targetPort = 'in0' }],
    ['a lookup edge on the join left port', 'LOOKUP', graph => { graph.edges[0].targetPort = 'left' }],
    ['two lookup edges on one port', 'LOOKUP', graph => { graph.edges[1].targetPort = 'main' }],
    ['a third lookup input', 'LOOKUP', graph => {
      graph.nodes.push({ id: 'read_c', kind: 'FILE_SOURCE', config: dagSource('c') })
      graph.edges.push(edge('c_out', 'read_c', 'lk', 'lookup'))
    }],
    ['a join edge on the lookup port', 'JOIN', graph => { graph.edges[0].targetPort = 'lookup' }],
    ['a join edge on a plain input port', 'JOIN', graph => { graph.edges[0].targetPort = 'in' }],
    ['two join edges on the right port', 'JOIN', graph => { graph.edges[0].targetPort = 'right' }],
    ['a lookup node without its main input', 'LOOKUP', graph => { graph.edges.shift() }],
    ['a join node without its right input', 'JOIN', graph => { graph.edges.splice(1, 1) }]
  ])('rejects %s', (_label, kind, mutate) => {
    const graph = dagOperatorGraph(kind)
    mutate(graph)
    expect(fileDagOrder(graph)).toBeNull()
  })

  it('requires the lookup side to be a dedicated FILE_SOURCE with a single out edge', () => {
    const graph = dagOperatorGraph('LOOKUP')
    graph.nodes.push({ id: 'm', kind: 'MAP', config: { mappings: [{ source: 'id', target: 'id' }] } })
    graph.edges = [
      edge('a_out', 'read_a', 'lk', 'main'),
      edge('b_to_m', 'read_b', 'm'),
      edge('m_to_lk', 'm', 'lk', 'lookup'),
      edge('lk_out', 'lk', 'sink')
    ]
    expect(canEditDefinition(graph)).toBe(false)
    expect(fileDagOrder(graph)).toBeNull()
  })

  it('rejects a state source that feeds more than one port', () => {
    const graph = dagOperatorGraph('LOOKUP')
    graph.nodes.push({ id: 'lk2', kind: 'LOOKUP', config: dagLookup() })
    graph.edges = [
      edge('a_out', 'read_a', 'lk', 'main'),
      edge('b_out', 'read_b', 'lk', 'lookup'),
      edge('lk_to_lk2', 'lk', 'lk2', 'main'),
      edge('b_second', 'read_b', 'lk2', 'lookup'),
      edge('lk2_out', 'lk2', 'sink')
    ]
    expect(fileDagOrder(graph)).toBeNull()
  })

  it('accepts one dedicated state source per LOOKUP state port', () => {
    const graph = dagOperatorGraph('LOOKUP')
    graph.nodes.push({ id: 'lk2', kind: 'LOOKUP', config: dagLookup() })
    graph.nodes.push({ id: 'read_c', kind: 'FILE_SOURCE', config: dagSource('c') })
    graph.edges = [
      edge('a_out', 'read_a', 'lk', 'main'),
      edge('b_out', 'read_b', 'lk', 'lookup'),
      edge('lk_to_lk2', 'lk', 'lk2', 'main'),
      edge('c_out', 'read_c', 'lk2', 'lookup'),
      edge('lk2_out', 'lk2', 'sink')
    ]
    expect(fileDagOrder(graph)).toEqual(['read_a', 'read_b', 'lk', 'read_c', 'lk2', 'sink'])
  })

  it('rejects blank names instead of accepting an unfilled draft graph', () => {
    const graph = dagOperatorGraph('LOOKUP')
    dagNodeOf(graph, 'lk').config.match = [{ main: '', lookup: '' }]
    expect(validFileDagConfig('LOOKUP', dagNodeOf(graph, 'lk').config)).toBe(false)
    expect(fileDagOrder(graph)).toBeNull()
  })
})

describe('minimal LOOKUP/JOIN draft factory', () => {
  it('returns structurally valid drafts that only need wiring', () => {
    const lookup = emptyFileDagConfig('LOOKUP')
    const join = emptyFileDagConfig('JOIN')
    expect(lookup).toEqual(expect.objectContaining({ onMissing: 'FAIL' }))
    expect(lookup.match).toHaveLength(1)
    expect(lookup.project).toHaveLength(1)
    expect(join.type).toBe('INNER')
    expect(join.keys).toHaveLength(1)
    // The absent JOIN projection is the contract default: every right-side field under its own name.
    expect(join).not.toHaveProperty('project')
    expect(validFileDagConfig('LOOKUP', lookup)).toBe(true)
    expect(validFileDagConfig('JOIN', join)).toBe(true)
    expect(emptyFileDagConfig('MAP')).toBeNull()
  })

  it.each(['LOOKUP', 'JOIN'])('wires a fresh %s draft into a legal graph', kind => {
    const graph = dagOperatorGraph(kind)
    dagNodeOf(graph, kind === 'LOOKUP' ? 'lk' : 'jn').config = emptyFileDagConfig(kind)
    expect(fileDagOrder(graph)).not.toBeNull()
    expect(draftPayload(readDraft({ name: kind, definition: graph })).definition).toEqual(graph)
  })

  it('preserves an explicit LOOKUP key and a JOIN projection through read/save', () => {
    const lookup = dagOperatorGraph('LOOKUP')
    dagNodeOf(lookup, 'lk').config.key = ['id']
    const join = dagOperatorGraph('JOIN')
    dagNodeOf(join, 'jn').config.project = [{ right: 'name', as: 'user_name' }]
    for (const graph of [lookup, join]) {
      const original = cloneJson(graph)
      const draft = readDraft({ name: 'operators', definition: graph })
      expect(draft.dag.enabled).toBe(true)
      expect(draftPayload(draft).definition).toEqual(original)
      expect(draft.dag.definition).not.toBe(graph)
    }
  })
})

/** §2.2 example: one published flow version plus both ordered rename maps. */
const dagSubflow = () => ({
  flowId: '0b6b6e2f-5b8c-4a45-9d5b-4f5c9d5f7c11',
  versionNo: 3,
  inputMap: [{ outer: 'id', inner: 'uid' }, { outer: 'name', inner: 'user_name' }],
  outputMap: [{ inner: 'uid', outer: 'id' }, { inner: 'display_name', outer: 'name' }]
})
/** Minimal legal v5 graph: read_a -> SUBFLOW -> MAP -> sink, with no UNION_ALL anywhere. */
function dagSubflowGraph(config = dagSubflow()) {
  return {
    protocolVersion: 2,
    nodes: [
      { id: 'read_a', kind: 'FILE_SOURCE', config: dagSource('a') },
      { id: 'sf', kind: 'SUBFLOW', config },
      { id: 'm', kind: 'MAP', config: { mappings: [{ source: 'id', target: 'id' }] } },
      { id: 'sink', kind: 'JDBC_SINK', config: dagSink() }
    ],
    edges: [edge('a_out', 'read_a', 'sf'), edge('sf_out', 'sf', 'm'), edge('m_out', 'm', 'sink')]
  }
}

describe('validFileDagConfig SUBFLOW contract', () => {
  it.each(Object.entries({
    'the contract example': dagSubflow(),
    'a single-row input and output map': { ...dagSubflow(), inputMap: [{ outer: 'id', inner: 'uid' }], outputMap: [{ inner: 'uid', outer: 'id' }] },
    'the lower version bound': { ...dagSubflow(), versionNo: 1 },
    'the upper version bound': { ...dagSubflow(), versionNo: Number.MAX_SAFE_INTEGER },
    'a 36-character flow id with digits, dash and underscore': { ...dagSubflow(), flowId: 'A1' + 'b-c_'.repeat(8) + 'xy' },
    'a one-character flow id': { ...dagSubflow(), flowId: 'a' },
    '256 rows in both maps': {
      ...dagSubflow(),
      inputMap: Array.from({ length: 256 }, (_, index) => ({ outer: `outer_${index}`, inner: `inner_${index}` })),
      outputMap: Array.from({ length: 256 }, (_, index) => ({ inner: `source_${index}`, outer: `target_${index}` }))
    },
    'non-ASCII identifiers without controls': { ...dagSubflow(), inputMap: [{ outer: '名称', inner: '名字' }], outputMap: [{ inner: '名字', outer: '名称' }] }
  }))('accepts %s', (_label, config) => {
    expect(validSubflowConfig(config)).toBe(true)
    expect(validFileDagConfig('SUBFLOW', config)).toBe(true)
  })

  it.each(Object.entries({
    'a null config': null,
    'a config missing flowId': { versionNo: 1, inputMap: [{ outer: 'id', inner: 'uid' }], outputMap: [{ inner: 'uid', outer: 'id' }] },
    'a config missing versionNo': { flowId: 'flow', inputMap: [{ outer: 'id', inner: 'uid' }], outputMap: [{ inner: 'uid', outer: 'id' }] },
    'a config missing inputMap': { flowId: 'flow', versionNo: 1, outputMap: [{ inner: 'uid', outer: 'id' }] },
    'a config missing outputMap': { flowId: 'flow', versionNo: 1, inputMap: [{ outer: 'id', inner: 'uid' }] },
    'an unknown key': { ...dagSubflow(), latest: true },
    'a fifth key': { ...dagSubflow(), snapshotHash: 'a'.repeat(64) },
    'an empty flowId': { ...dagSubflow(), flowId: '' },
    'a non-string flowId': { ...dagSubflow(), flowId: 12 },
    'a 37-character flowId': { ...dagSubflow(), flowId: 'a'.repeat(37) },
    'a flowId starting with a dash': { ...dagSubflow(), flowId: '-flow' },
    'a flowId with a dot': { ...dagSubflow(), flowId: 'flow.1' },
    'a flowId with a space': { ...dagSubflow(), flowId: 'flow 1' },
    'a zero versionNo': { ...dagSubflow(), versionNo: 0 },
    'a negative versionNo': { ...dagSubflow(), versionNo: -1 },
    'a fractional versionNo': { ...dagSubflow(), versionNo: 1.5 },
    'a string versionNo': { ...dagSubflow(), versionNo: '3' },
    'an unsafe versionNo': { ...dagSubflow(), versionNo: 9007199254740992 },
    'a non-array inputMap': { ...dagSubflow(), inputMap: {} },
    'an empty inputMap': { ...dagSubflow(), inputMap: [] },
    '257 input rows': { ...dagSubflow(), inputMap: Array.from({ length: 257 }, (_, index) => ({ outer: `outer_${index}`, inner: `inner_${index}` })) },
    'an input row with an extra key': { ...dagSubflow(), inputMap: [{ outer: 'id', inner: 'uid', type: 'INT64' }] },
    'an input row with the output direction': { ...dagSubflow(), inputMap: [{ inner: 'uid', outer: 'id', swapped: true }] },
    'a blank input outer name': { ...dagSubflow(), inputMap: [{ outer: '   ', inner: 'uid' }] },
    'a control character in an input inner name': { ...dagSubflow(), inputMap: [{ outer: 'id', inner: `u${String.fromCharCode(0)}id` }] },
    'a 129-character input outer name': { ...dagSubflow(), inputMap: [{ outer: 'i'.repeat(129), inner: 'uid' }] },
    'a duplicate input outer name': { ...dagSubflow(), inputMap: [{ outer: 'id', inner: 'a' }, { outer: 'id', inner: 'b' }] },
    'a duplicate input inner name': { ...dagSubflow(), inputMap: [{ outer: 'a', inner: 'uid' }, { outer: 'b', inner: 'uid' }] },
    'a non-array outputMap': { ...dagSubflow(), outputMap: 'uid' },
    'an empty outputMap': { ...dagSubflow(), outputMap: [] },
    '257 output rows': { ...dagSubflow(), outputMap: Array.from({ length: 257 }, (_, index) => ({ inner: `inner_${index}`, outer: `outer_${index}` })) },
    'an output row with an extra key': { ...dagSubflow(), outputMap: [{ inner: 'uid', outer: 'id', type: 'INT64' }] },
    'an output row with the input direction': { ...dagSubflow(), outputMap: [{ outer: 'id', inner: 'uid', swapped: true }] },
    'a surrogate in an output inner name': { ...dagSubflow(), outputMap: [{ inner: String.fromCharCode(0xd800), outer: 'id' }] },
    'a duplicate output inner name': { ...dagSubflow(), outputMap: [{ inner: 'uid', outer: 'a' }, { inner: 'uid', outer: 'b' }] },
    'a duplicate output outer name': { ...dagSubflow(), outputMap: [{ inner: 'a', outer: 'id' }, { inner: 'b', outer: 'id' }] }
  }))('rejects %s', (_label, config) => {
    expect(validSubflowConfig(config)).toBe(false)
    expect(validFileDagConfig('SUBFLOW', config)).toBe(false)
  })

  it('is the dedicated SUBFLOW branch rather than the generic chain whitelist', () => {
    // A linear-chain kind would fall through to validChainConfig; SUBFLOW must not be accepted there.
    expect(validFileDagConfig('MAP', dagSubflow())).toBe(false)
    expect(validFileDagConfig('LOOKUP', dagSubflow())).toBe(false)
  })
})

describe('SUBFLOW capability detection, topology and draft factory', () => {
  it('routes a SUBFLOW graph into the file DAG contract without UNION_ALL', () => {
    const graph = dagSubflowGraph()
    expect(isFileDagDefinition(graph)).toBe(true)
    expect(canEditDefinition(graph)).toBe(true)
    expect(fileDagOrder(graph)).toEqual(['read_a', 'sf', 'm', 'sink'])
    expect(fileDagNodeKinds).toEqual(expect.arrayContaining(['UNION_ALL', 'LOOKUP', 'JOIN', 'SUBFLOW']))
  })

  it('keeps the single in/out port rule and the 4..32 node, 3..64 edge bounds', () => {
    const graph = dagSubflowGraph()
    expect(dagNodeOf(graph, 'sf').kind).toBe('SUBFLOW')
    // A SUBFLOW has exactly one input on port `in`; a named side or a union port family is not a port.
    for (const port of ['in0', 'in7', 'main', 'lookup', 'left', 'right']) {
      const mutated = cloneJson(graph)
      mutated.edges.find(item => item.id === 'a_out').targetPort = port
      expect(fileDagOrder(mutated)).toBeNull()
    }
    // Exactly one input edge: a second parent is rejected.
    const twoInputs = cloneJson(graph)
    twoInputs.nodes.push({ id: 'read_b', kind: 'FILE_SOURCE', config: dagSource('b') })
    twoInputs.edges.push(edge('b_out', 'read_b', 'sf'))
    expect(fileDagOrder(twoInputs)).toBeNull()
    // At least one output edge: a dangling SUBFLOW is rejected.
    const dangling = cloneJson(graph)
    dangling.edges = dangling.edges.filter(item => item.id !== 'sf_out')
    expect(fileDagOrder(dangling)).toBeNull()
    // A SUBFLOW can never be the single sink: without a JDBC_SINK the graph has no sink at all.
    const asSink = cloneJson(graph)
    asSink.nodes = asSink.nodes.filter(node => node.id !== 'sink')
    asSink.edges = asSink.edges.filter(item => item.id !== 'm_out')
    expect(fileDagOrder(asSink)).toBeNull()
    // Node and edge budgets are unchanged by v5.
    const tooManyNodes = cloneJson(graph)
    while (tooManyNodes.nodes.length < 33) tooManyNodes.nodes.push({ id: `node_${tooManyNodes.nodes.length}`, kind: 'MAP', config: { mappings: [] } })
    expect(fileDagOrder(tooManyNodes)).toBeNull()
    const tooManyEdges = cloneJson(graph)
    while (tooManyEdges.edges.length < 65) tooManyEdges.edges.push(edge(`extra_${tooManyEdges.edges.length}`, 'read_a', 'sf'))
    expect(fileDagOrder(tooManyEdges)).toBeNull()
  })

  it('still requires UNION_ALL when the graph has no LOOKUP, JOIN or SUBFLOW', () => {
    const graph = dagSubflowGraph()
    graph.nodes = graph.nodes.filter(node => node.id !== 'sf')
    graph.edges = [edge('a_out', 'read_a', 'm'), edge('m_out', 'm', 'sink')]
    expect(isFileDagDefinition(graph)).toBe(false)
    expect(fileDagOrder(graph)).toBeNull()
  })

  it('returns the contract draft that only needs a published flowId', () => {
    expect(emptyFileDagConfig('SUBFLOW')).toEqual({
      flowId: '',
      versionNo: 1,
      inputMap: [{ outer: 'input_1', inner: 'inner_1' }],
      outputMap: [{ inner: 'output_1', outer: 'output_1' }]
    })
    expect(emptyFileDagConfig('MAP')).toBeNull()
    expect(emptyFileDagConfig('UNION_ALL')).toBeNull()
  })

  it('keeps the blank-flowId draft unsavable until a published flowId is entered', () => {
    const draft = emptyFileDagConfig('SUBFLOW')
    // §8: the draft is creatable but not publishable; the strict validator rejects the empty id.
    expect(validSubflowConfig(draft)).toBe(false)
    expect(validFileDagConfig('SUBFLOW', draft)).toBe(false)
    const graph = dagSubflowGraph(draft)
    expect(canEditDefinition(graph)).toBe(false)
    expect(fileDagOrder(graph)).toBeNull()
    const completed = cloneJson(draft)
    completed.flowId = '0b6b6e2f-5b8c-4a45-9d5b-4f5c9d5f7c11'
    expect(validSubflowConfig(completed)).toBe(true)
    expect(fileDagOrder(dagSubflowGraph(completed))).not.toBeNull()
  })

  it('round-trips a SUBFLOW graph losslessly through read and save', () => {
    const graph = dagSubflowGraph()
    const original = cloneJson(graph)
    const draft = readDraft({ name: 'subflow', description: 'kept', definition: graph })
    expect(draft.dag.enabled).toBe(true)
    expect(draft.dag.definition).not.toBe(graph)
    expect(draftPayload(draft).definition).toEqual(original)
    expect(graph).toEqual(original)
  })
})

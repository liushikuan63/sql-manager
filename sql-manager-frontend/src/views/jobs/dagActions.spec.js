import { describe, expect, it } from 'vitest'
import { cloneJson, emptyFileDagConfig } from './flowDefinition'
import { dagAction, edgeIssue, freeInputs, inputPorts, outputPorts } from './dagActions'

const node = (id, kind) => ({ id, kind, config: emptyFileDagConfig(kind) || {} })
const edge = (id, source, target, targetPort = 'in', sourcePort = 'out') => ({ id, source, target, sourcePort, targetPort })
function graph() {
  return {
    protocolVersion: 2, parameters: [{ name: 'p' }],
    nodes: [node('a', 'JDBC_SOURCE'), node('b', 'JDBC_SOURCE'), node('x', 'MAP'), node('y', 'MAP'), node('u', 'UNION_ALL'), node('z', 'JDBC_SINK')],
    edges: [edge('ax', 'a', 'x'), edge('by', 'b', 'y'), edge('yu', 'y', 'u', 'in1'), edge('xu', 'x', 'u', 'in0'), edge('uz', 'u', 'z')]
  }
}

describe('dagActions — atomic edits on graph drafts', () => {
  it('splits only the selected fan-out path; keeps IDs, siblings and the named merge side', () => {
    const g = graph()
    g.nodes.push(node('map_1', 'MAP'))
    g.edges.push(edge('edge_1', 'y', 'map_1'))
    const original = cloneJson(g)
    const { definition, selected } = dagAction(g, { type: 'insert', source: 'y', edgeId: 'yu', kind: 'MAP' })
    expect(selected).toBe('map_2')
    expect(definition.edges[2]).toEqual(edge('yu', 'map_2', 'u', 'in1'))
    expect(definition.edges.slice(-2)).toEqual([g.edges.at(-1), edge('edge_2', 'y', 'map_2')])
    expect(definition.parameters).toEqual(g.parameters)
    expect(g).toEqual(original)
  })
  it('inserts a route with the original path as default, no invented predicate field and explicit case selection', () => {
    const { definition, selected } = dagAction(graph(), { type: 'insert', source: 'u', edgeId: 'uz', kind: 'ROUTE' })
    const route = definition.nodes.at(-1)
    expect(route.config.cases[0].predicate.field).toBe('')
    expect(outputPorts(route)).toEqual(['case_0', 'default'])
    expect(definition.edges).toContainEqual(edge('uz', selected, 'z', 'in', 'default'))
    const branch = dagAction(definition, { type: 'append', source: selected, sourcePort: 'case_0', kind: 'JDBC_SINK' })
    expect(branch.definition.nodes.at(-1).config).toMatchObject({ dataSourceId: null, schema: '', table: '', writeMode: 'INSERT' })
    expect(branch.definition.edges.at(-1)).toMatchObject({ source: selected, sourcePort: 'case_0', target: branch.selected })
    const split = dagAction(branch.definition, { type: 'insert', kind: 'MAP', edgeId: branch.definition.edges.at(-1).id, source: selected, sourcePort: 'case_0' })
    expect(split.definition.edges.at(-1)).toMatchObject({ source: selected, sourcePort: 'case_0', target: split.selected })
    expect(outputPorts({ ...route, config: { cases: route.config.cases } })).toEqual(['case_0'])
    expect(dagAction(definition, { type: 'append', source: selected, kind: 'MAP' }).error).toBe('port')
  })
  it.each([['JOIN', 'left', 'right'], ['LOOKUP', 'main', 'lookup'], ['UNION_ALL', 'in0', 'in1']])('merges with a second transformed flow using %s; neither flow is deleted', (kind, main, right) => {
    const g = graph()
    const { definition, selected } = dagAction(g, { type: 'merge', kind, source: 'x', edgeId: 'xu', other: 'y', otherPort: 'out' })
    expect(definition.edges).toContainEqual(edge('xu', selected, 'u', 'in0'))
    expect(definition.edges).toContainEqual(g.edges[2])
    expect(definition.edges.slice(-2)).toEqual([edge('edge_1', 'x', selected, main), edge('edge_2', 'y', selected, right)])
    const fan = dagAction(g, { type: 'merge', kind, source: 'x', other: 'x', otherPort: 'out' })
    expect(fan.definition.edges.slice(0, 5)).toEqual(g.edges)
    expect(fan.definition.edges.slice(-2).map(e => e.targetPort)).toEqual([main, right])
  })
  it('converts a two-input merge in place by port order, not edge order; rejects truncation', () => {
    const g = graph()
    const { definition } = dagAction(g, { type: 'convert', id: 'u', kind: 'JOIN' })
    expect(definition.nodes[4]).toMatchObject({ id: 'u', kind: 'JOIN', config: { keys: [{ left: '', right: '' }] } })
    expect(definition.edges[2]).toEqual(edge('yu', 'y', 'u', 'right'))
    expect(definition.edges[3]).toEqual(edge('xu', 'x', 'u', 'left'))
    expect(definition.edges[4]).toEqual(g.edges[4])
    const lookup = dagAction(definition, { type: 'convert', id: 'u', kind: 'LOOKUP' })
    expect(lookup.definition.edges.slice(2, 4).map(e => e.targetPort)).toEqual(['lookup', 'main'])
    g.edges.push(edge('extra', 'b', 'u', 'in2'))
    expect(dagAction(g, { type: 'convert', id: 'u', kind: 'JOIN' })).toEqual({ error: 'twoInputs' })
  })
  it('adds an independent source into the next available input; no inheritance of v7 sink bindings', () => {
    const g = graph()
    g.nodes.at(-1).config = { dataSourceRef: 'warehouse', schema: 'a', table: 'orders' }
    expect(freeInputs(g, 'u')).toEqual(['in2'])
    const { definition, selected } = dagAction(g, { type: 'add', kind: 'JDBC_SOURCE', target: 'u' })
    expect(definition.edges.at(-1)).toMatchObject({ source: selected, target: 'u', targetPort: 'in2' })
    expect(definition.nodes.at(-1).config.dataSourceId).toBeNull()
    const sink = dagAction(g, { type: 'append', kind: 'JDBC_SINK', source: 'u' }).definition.nodes.at(-1)
    expect(sink.config).not.toHaveProperty('dataSourceRef')
    expect(sink.config).toMatchObject({ dataSourceId: null, schema: '', table: '' })
    expect(inputPorts(g.nodes[0])).toEqual([])
    expect(outputPorts(g.nodes.at(-1))).toEqual([])
  })
  it('adds an independent file source in v7 and copies only fields in legacy drafts', () => {
    const draft = graph()
    const fields = [{ name: 'order_id', type: 'STRING' }]
    draft.nodes[0] = { id: 'a', kind: 'FILE_SOURCE', config: { fields, assetId: 'orders', format: 'CSV' } }
    const add = () => dagAction(draft, { type: 'add', kind: 'FILE_SOURCE' }).definition.nodes.at(-1)
    expect(add().config).toEqual({ assetId: '', format: 'CSV', fields: [] })
    draft.nodes[1].kind = 'FILE_SOURCE'
    const legacy = add()
    expect(legacy.config).toEqual({ assetId: '', format: 'CSV', fields })
    expect(legacy.config.fields[0]).not.toBe(fields[0])
  })
  it('accepts a v7 stream on a second named port, still rejects the identical edge or occupied input', () => {
    const g = graph()
    g.nodes.push(node('j', 'JOIN'))
    g.edges.push(edge('side', 'a', 'j', 'left'))
    const result = dagAction(g, { type: 'connect', source: 'a', target: 'j' })
    expect(result.definition.edges.at(-1)).toEqual(edge('edge_1', 'a', 'j', 'right'))
    expect(edgeIssue(g, edge('extra', 'a', 'j', 'left'))).toBe('duplicate')
    expect(edgeIssue(g, edge('extra', 'y', 'j', 'left'))).toBe('occupied')
    expect(edgeIssue(g, edge('extra', 'x', 'u', 'in7'))).toBe('gap')
    expect(edgeIssue(g, edge('extra', 'a', 'j', 'in'))).toBe('port')
    expect(edgeIssue(g, edge('extra', 'x', 'u', 'in2', 'wrong'))).toBe('port')
    expect(edgeIssue(g, edge('extra', 'z', 'u', 'in2'))).toBe('direction')
    expect(edgeIssue(g, edge('extra', 'x', 'b'))).toBe('direction')
    expect(edgeIssue(g, edge('extra', 'missing', 'u', 'in2'))).toBe('missing')
  })
  it('rejects cycles including a second merge input downstream of the split; stale edges fail atomically', () => {
    const g = graph()
    const original = cloneJson(g)
    expect(edgeIssue(g, edge('extra', 'x', 'x'))).toBe('cycle')
    expect(edgeIssue(g, edge('extra', 'u', 'x'))).toBe('cycle')
    expect(dagAction(g, { type: 'merge', kind: 'JOIN', source: 'x', edgeId: 'xu', other: 'u' })).toEqual({ error: 'cycle' })
    expect(dagAction(g, { type: 'insert', kind: 'MAP', source: 'y', edgeId: 'xu' })).toEqual({ error: 'stale' })
    expect(dagAction(g, { type: 'merge', kind: 'JOIN', source: 'x', other: 'z' })).toEqual({ error: 'direction' })
    expect(g).toEqual(original)
  })
  it('respects legacy path uniqueness and dedicated right-side requirements', () => {
    const g = graph()
    g.nodes[0].kind = g.nodes[1].kind = 'FILE_SOURCE'
    expect(edgeIssue(g, edge('extra', 'x', 'u', 'in2'))).toBe('duplicate')
    expect(dagAction(g, { type: 'merge', source: 'x', other: 'y', kind: 'LOOKUP' })).toEqual({ error: 'dedicated' })
    expect(dagAction(g, { type: 'convert', id: 'u', kind: 'JOIN' })).toEqual({ error: 'dedicated' })
  })
  it('honors limits before publishing any part of an edit', () => {
    const g = graph()
    for (let i = 0; i < 6; i++) g.nodes.push(node(`n${i}`, 'JDBC_SOURCE'))
    expect(dagAction(g, { type: 'add', kind: 'JDBC_SOURCE' })).toEqual({ error: 'capacity' })
    while (g.edges.length < 63) g.edges.push(edge(`e${g.edges.length}`, 'a', 'x'))
    expect(dagAction(g, { type: 'merge', kind: 'JOIN', source: 'x', other: 'b' })).toEqual({ error: 'capacity' })
    expect(g.edges).toHaveLength(63)
    while (g.nodes.length < 32) g.nodes.push(node(`n${g.nodes.length}`, 'MAP'))
    expect(dagAction(g, { type: 'add', kind: 'MAP' })).toEqual({ error: 'capacity' })
    expect(dagAction(g, { type: 'add', kind: 'NOT_SUPPORTED' }).error).toBeTruthy()
  })
})

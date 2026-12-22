import { describe, expect, it } from 'vitest'
import { dagFields } from './dagFields'

const node = (id, kind, config = {}) => ({ id, kind, config })
const edge = (source, target, targetPort = 'in', sourcePort = 'out') => ({ source, target, targetPort, sourcePort })
const fields = (...names) => names.map(name => ({ name, type: 'STRING', maxLength: 80, nullable: true }))
const project = (id, source, target) => node(id, 'MAP', { mappings: [{ source, target }] })
const source = node('src', 'JDBC_SOURCE')
const other = node('dim', 'JDBC_SOURCE')
const route = node('branch', 'ROUTE', { defaultPort: 'default', cases: [{ port: 'case_3', predicate: { op: 'IS_NOT_NULL', field: 'uid' } }] })

describe('DAG field previews', () => {
  it('resolves two transformed inputs in port order and keeps route destinations independent', () => {
    const graph = {
      nodes: [node('a', 'JDBC_SINK'), project('vip', 'uid', 'vip_id'), node('b', 'JDBC_SINK'),
        project('regular', 'display', 'buyer'), route,
        node('join', 'JOIN', { type: 'LEFT', keys: [{ left: 'uid', right: 'key' }], project: [{ right: 'name', as: 'display' }] }),
        project('l', 'user_id', 'uid'), source, node('r', 'MAP', { mappings: [
          { source: 'id', target: 'key' }, { source: 'title', target: 'name' }
        ] }), other],
      edges: [edge('vip', 'a'), edge('regular', 'b'), edge('branch', 'regular', 'in', 'default'),
        edge('branch', 'vip', 'in', 'case_3'), edge('join', 'branch'), edge('r', 'join', 'right'),
        edge('l', 'join', 'left'), edge('dim', 'r'), edge('src', 'l')]
    }
    const columns = { src: fields('user_id'), dim: fields('id', 'title'), a: fields('vip_id', 'level'), b: fields('buyer') }
    const before = JSON.stringify([graph, columns])
    const result = dagFields(graph, columns)
    expect(result.join.inputs).toEqual({ left: ['uid'], right: ['key', 'name'] })
    expect(result.join.output).toEqual(['uid', 'display'])
    expect(result.join.issues).toEqual([])
    expect(result.vip.inputs.in).toEqual(['uid', 'display'])
    expect(result.regular.inputs.in).toEqual(['uid', 'display'])
    expect(result.vip.targets).toEqual(['vip_id', 'level'])
    expect(result.regular.targets).toEqual(['buyer'])
    expect(result.a.inputs.in).toEqual(['vip_id'])
    expect(result.b.inputs.in).toEqual(['buyer'])
    expect(JSON.stringify([graph, columns])).toEqual(before)
  })

  it.each([
    ['LOOKUP', 'main', 'lookup', { match: [{ main: 'uid', lookup: 'uid' }], project: [{ lookup: 'uid', as: 'dim_id' }] }],
    ['JOIN', 'left', 'right', { keys: [{ left: 'uid', right: 'uid' }], project: [{ right: 'uid', as: 'dim_id' }] }],
    ['UNION_ALL', 'in0', 'in1', {}]
  ])('treats the same out connected twice as two distinct %s inputs', (kind, first, second, config) => {
    const graph = { nodes: [source, node('merge', kind, config)], edges: [edge('src', 'merge', second), edge('src', 'merge', first)] }
    const result = dagFields(graph, { src: fields('uid') }).merge
    expect(result.inputs).toEqual({ [first]: ['uid'], [second]: ['uid'] })
    expect(result.output).toEqual(kind === 'UNION_ALL' ? ['uid'] : ['uid', 'dim_id'])
    expect(result.issues).toEqual([])
  })

  it('detects conflicting default JOIN projections and broken keys without inventing aliases', () => {
    const join = node('join', 'JOIN', { keys: [{ left: 'id', right: 'id' }] })
    const graph = { nodes: [source, other, join], edges: [edge('src', 'join', 'left'), edge('dim', 'join', 'right')] }
    const columns = { src: fields('id'), dim: fields('id', 'note') }
    expect(dagFields(graph, columns).join.issues).toContain('dfDagNodes.duplicate')
    join.config.project = [{ right: 'note', as: 'note' }]
    const mismatch = { ...columns, src: [{ name: 'id', type: 'INT64' }] }
    expect(dagFields(graph, mismatch).join.issues).toContain('dfDagNodes.keyMismatch')
    join.config.keys[0].right = 'gone'
    expect(dagFields(graph, columns).join.issues).toContain('dfDagNodes.missing')
  })

  it('checks UNION column order, constraints, and unknown inputs separately and refreshes after reload', () => {
    const graph = { nodes: [source, other, node('union', 'UNION_ALL')], edges: [edge('dim', 'union', 'in1'), edge('src', 'union', 'in0')] }
    const base = fields('id', 'val')
    const preview = dim => dagFields(graph, { src: base, dim }).union
    expect(preview([]).issues).toEqual(['dfDagNodes.unknown'])
    for (const invalid of [fields('val', 'id'), fields('id'), [{ ...base[0], nullable: false }, base[1]],
      [{ ...base[0], maxLength: 90 }, base[1]], [{ ...base[0], type: 'INT64' }, base[1]]]) {
      expect(preview(invalid).issues).toContain('dfDagNodes.unionMismatch')
      expect(preview(invalid).output).toEqual([])
    }
    expect(preview(base).output).toEqual(['id', 'val'])
    expect(preview(base).issues).toEqual([])
  })

  it('propagates file, HTTP, P5, cast, grouping and subflow projections, not whole input schemas', () => {
    const nodes = [node('file', 'FILE_SOURCE', { fields: fields('id', 'tags') }),
      node('expand', 'UNNEST', { sourceField: 'tags', targetField: 'tag', indexField: 'position' }),
      node('expr', 'EXPRESSION', { rules: [{ targetField: 'id' }, { targetField: 'amount', type: 'INT64' }] }),
      node('extract', 'JSON_EXTRACT', { sourceField: 'tag', extractions: [{ targetField: 'key' }] }),
      node('cast', 'TYPE_CAST', { fields: [{ name: 'key', type: 'INT64', nullable: true }] }),
      node('group', 'GROUP_BY', { groupBy: ['key'], aggregates: [{ name: 'rows', function: 'COUNT' }] }),
      node('sub', 'SUBFLOW', { inputMap: [{ outer: 'key', inner: 'k' }], outputMap: [{ inner: 'v', outer: 'label' }] }),
      node('http', 'HTTP_SOURCE', { fields: fields('tag') })]
    const result = dagFields({ nodes, edges: nodes.slice(1, -1).map((n, i) => edge(nodes[i].id, n.id)) })
    expect(result.cast.output).toEqual(['id', 'tags', 'tag', 'position', 'amount', 'key'])
    expect(result.group.output).toEqual(['key', 'rows'])
    expect(result.sub.output).toEqual(['label'])
    expect(result.http.output).toEqual(['tag'])
  })

  it('reports only confirmed stale references, retaining manual MAP names while metadata is absent', () => {
    const map = project('map', 'user', 'uid')
    const graph = { nodes: [source, map, node('filter', 'FILTER', { predicate: { op: 'NOT', arg: { op: 'IS_NULL', field: 'missing' } } })],
      edges: [edge('src', 'map'), edge('map', 'filter')] }
    const unknown = dagFields(graph)
    expect(unknown.map.output).toEqual(['uid'])
    expect(unknown.map.issues).toEqual(['dfDagNodes.unknown'])
    expect(dagFields(graph, { src: fields('id') }).map.issues).toContain('dfDagNodes.missing')
    expect(dagFields(graph, { src: fields('user') }).filter.issues).toContain('dfDagNodes.missing')
    map.config.mappings.push({ source: 'user', target: 'uid' })
    expect(dagFields(graph, { src: fields('user') }).map.issues).toContain('dfDagNodes.duplicate')
  })

  it('aligns generated precision, filters incompatible comparison values and avoids guessing from missing metadata', () => {
    const graph = {
      nodes: [source, node('l', 'EXPRESSION', { rules: [{ type: 'DECIMAL', targetField: 'amount' }] }),
        node('r', 'EXPRESSION', { rules: [{ type: 'DECIMAL', targetField: 'amount', precision: 18, scale: 2 }] }),
        node('merge', 'UNION_ALL'), node('route', 'ROUTE', { cases: [{ port: 'case_1', predicate: { op: 'AND', args: [
          { field: 'uid', op: 'EQ', value: '007' }, { field: 'amount', op: 'GT', value: '20' }
        ] } }] }), node('target', 'JDBC_SINK')],
      edges: [edge('src', 'l'), edge('src', 'r'), edge('l', 'merge', 'in0'), edge('r', 'merge', 'in1'),
        edge('l', 'route'), edge('route', 'target', 'in', 'default')]
    }
    const preview = () => dagFields(graph, { src: fields('uid'), target: fields('uid') })
    expect(preview().merge.issues).toContain('dfDagNodes.unionMismatch')
    expect(preview().route.issues).toContain('dfDagNodes.literalMismatch')
    expect(preview().target.issues).toContain('dfDagNodes.portConflict')
    expect(preview().target.inputs.in).toEqual([])
    graph.nodes[2].config.rules[0].scale = 4
    graph.nodes[4].config.cases[0].predicate.args[1].value = 20
    graph.nodes[4].config.defaultPort = 'default'
    expect(preview().route.issues).toEqual([])
    expect(preview().merge.output).toEqual(['uid', 'amount'])
    expect(preview().target.inputs.in).toEqual(['uid', 'amount'])
    expect(preview().target.issues).toContain('dfDagNodes.targetMismatch')
  })

  it('does not leak fields through deleted route ports, cycles, ambiguous or disconnected inputs', () => {
    const nodes = [source, route, node('stale', 'FILTER'), node('a', 'SORT'), node('b', 'FILTER'),
      node('split', 'JDBC_SINK'), node('free', 'FILTER')]
    const result = dagFields({ nodes, edges: [edge('src', 'branch'), edge('branch', 'stale', 'in', 'case_0'),
      edge('b', 'a'), edge('a', 'b'), edge('branch', 'split', 'in', 'case_3'), edge('src', 'split')] }, { src: fields('uid') })
    expect(result.stale.output).toEqual([])
    expect(result.stale.issues).toContain('dfDagNodes.portConflict')
    expect(result.split.issues).toContain('dfDagNodes.portConflict')
    expect(result.free.issues).toContain('dfDagNodes.unknown')
    expect(result.a.output).toEqual([])
    expect(result.b.output).toEqual([])
    expect(result.a.issues.length).toBeGreaterThan(0)
    expect(dagFields(null)).toEqual({})
  })
})

import {
  cloneJson, emptyChainStep, emptyDraft, emptyFileDagConfig, fileDagExtendedTransforms,
  fileDagNodeKinds, isAnyDagSink, isAnyDagSource, isWorkflowV7Dag
} from './flowDefinition'

export const mergeKinds = Object.freeze(['JOIN', 'UNION_ALL', 'LOOKUP'])
export function inputPorts(node) {
  if (!node || isAnyDagSource(node.kind)) return []
  if (node.kind === 'JOIN') return ['left', 'right']
  if (node.kind === 'LOOKUP') return ['main', 'lookup']
  if (node.kind === 'UNION_ALL') return Array.from({ length: 8 }, (_, i) => `in${i}`)
  return ['in']
}
export function outputPorts(node) {
  if (!node || isAnyDagSink(node.kind)) return []
  if (node.kind !== 'ROUTE') return ['out']
  const ports = (node.config?.cases || []).map(c => c.port).filter(Boolean)
  if (node.config?.defaultPort === 'default') ports.push('default')
  return ports
}
const byId = (graph, id) => graph.nodes.find(node => node.id === id)
export function freeInputs(graph, id) {
  const target = byId(graph, id)
  const taken = new Set(graph.edges.filter(e => e.target === id).map(e => e.targetPort))
  const available = inputPorts(target).filter(port => !taken.has(port))
  return target?.kind === 'UNION_ALL' ? available.slice(0, 1) : available
}

function reaches(graph, from, to) {
  const seen = new Set([from])
  for (const id of seen) {
    if (id === to) return true
    for (const edge of graph.edges) if (edge.source === id) seen.add(edge.target)
  }
  return false
}

/** Validate an additional connection against a draft that may still have other open ports. */
export function edgeIssue(graph, { source, target, sourcePort, targetPort }) {
  const from = byId(graph, source)
  const to = byId(graph, target)
  if (!from || !to) return 'missing'
  if (isAnyDagSink(from.kind) || isAnyDagSource(to.kind)) return 'direction'
  if (!outputPorts(from).includes(sourcePort) || !inputPorts(to).includes(targetPort)) return 'port'
  if (reaches(graph, target, source)) return 'cycle'
  const v7 = isWorkflowV7Dag(graph)
  if (graph.edges.some(e => e.source === source && e.sourcePort === sourcePort && e.target === target && (!v7 || e.targetPort === targetPort))) return 'duplicate'
  if (graph.edges.some(e => e.target === target && e.targetPort === targetPort)) return 'occupied'
  if (to.kind === 'UNION_ALL' && !freeInputs(graph, target).includes(targetPort)) return 'gap'
  if (!v7) {
    const siblings = graph.edges.filter(e => e.source === source)
    if (siblings.some(e => ['right', 'lookup'].includes(e.targetPort)) ||
      (['right', 'lookup'].includes(targetPort) && (from.kind !== 'FILE_SOURCE' || siblings.length))) return 'dedicated'
  }
  return ''
}

export function nextId(prefix, items) {
  let index = 1
  while (items.some(item => item.id === `${prefix}_${index}`)) index++
  return `${prefix}_${index}`
}
function newConfig(graph, kind) {
  const modern = isWorkflowV7Dag(graph)
  if (kind === 'JDBC_SINK') {
    // v6 requires a single database. In v7 each sink starts with its own unbound draft.
    const previous = !modern && graph.nodes.find(node => node.kind === kind)
    if (previous) return { ...cloneJson(previous.config), table: '' }
    const config = emptyDraft().sink
    delete config.bindingMode
    delete config.dataSourceRef
    return config
  }
  if (kind === 'FILE_SOURCE') {
    const previous = modern ? undefined : graph.nodes.find(node => node.kind === kind)
    return { assetId: '', format: 'CSV', fields: cloneJson(previous?.config?.fields || []) }
  }
  if (kind === 'UNION_ALL') return {}
  if (kind === 'STRING') return { fields: [{ name: '', action: 'TRIM' }] }
  if (kind === 'ROUTE') return { matchMode: 'FIRST_MATCH', defaultPort: 'default', cases: [{ port: 'case_0', predicate: { op: 'IS_NOT_NULL', field: '' } }] }
  if (modern && kind === 'MAP') return { mappings: [] }
  if (modern && ['MASK', 'EXPRESSION', 'JSON_EXTRACT', 'UNNEST'].includes(kind)) return emptyChainStep(kind).config
  const config = emptyFileDagConfig(kind) || emptyChainStep(kind).config
  if (modern && kind === 'JOIN') config.keys = [{ left: '', right: '' }]
  if (modern && kind === 'LOOKUP') {
    config.match = [{ main: '', lookup: '' }]
    config.project = [{ lookup: '', as: '' }]
  }
  return config
}

function connect(graph, { source, sourcePort, target, targetPort }, index = -1) {
  if (index < 0 && graph.edges.length >= 64) return 'capacity'
  const previous = index < 0 ? null : graph.edges.splice(index, 1)[0]
  const edge = {
    ...(previous || { id: nextId('edge', graph.edges) }), source, target,
    sourcePort: sourcePort || 'out', targetPort: targetPort || freeInputs(graph, target)[0] || inputPorts(byId(graph, target))[0]
  }
  const error = edgeIssue(graph, edge)
  if (!error) graph.edges.splice(index < 0 ? graph.edges.length : index, 0, edge)
  return error
}

function convert(graph, { id, kind }) {
  const node = byId(graph, id)
  if (!mergeKinds.includes(node?.kind) || !mergeKinds.includes(kind) || kind === node.kind) return 'stale'
  const incoming = graph.edges.filter(e => e.target === id)
  const ordered = inputPorts(node).slice(0, 2).map(port => incoming.find(e => e.targetPort === port))
  if (incoming.length !== 2 || !ordered.every(Boolean)) return 'twoInputs'
  node.config = newConfig(graph, kind)
  node.kind = kind
  for (const [i, edge] of ordered.entries()) {
    const error = connect(graph, { ...edge, targetPort: inputPorts(node)[i] }, graph.edges.indexOf(edge))
    if (error) return error
  }
  return ''
}

function insert(graph, action, node) {
  const { source, sourcePort, edgeId, other, otherPort, type } = action
  const path = edgeId && graph.edges.find(e => e.id === edgeId)
  if ((type === 'insert' || edgeId) && (!path || path.source !== source || (sourcePort && path.sourcePort !== sourcePort))) return 'stale'
  // Retain the downstream edge's id, target and named side. For a conditional split the
  // pre-existing destination receives unmatched rows; the new case is explicitly unconnected.
  if (path) {
    const error = connect(graph, {
      source: node.id, sourcePort: node.kind === 'ROUTE' ? 'default' : 'out', target: path.target, targetPort: path.targetPort
    }, graph.edges.indexOf(path))
    if (error) return error
  }
  const error = connect(graph, { source, sourcePort: path?.sourcePort || sourcePort, target: node.id })
  if (error || type !== 'merge') return error
  return connect(graph, { source: other, sourcePort: otherPort, target: node.id })
}

/** A gesture emits either one complete undoable snapshot or a localizable error, never a half-edit. */
export function dagAction(definition, action) {
  const { type, kind } = action
  const graph = cloneJson(definition)
  if (type === 'connect' || type === 'convert') {
    const error = type === 'connect' ? connect(graph, action) : convert(graph, action)
    return error ? { error } : { definition: graph, selected: action.id || action.target }
  }
  const v7 = isWorkflowV7Dag(graph)
  if (!fileDagNodeKinds.includes(kind) && !(v7 && fileDagExtendedTransforms.includes(kind))) return { error: 'missing' }
  if (!['add', 'append', 'insert', 'merge'].includes(type) || (v7 && kind === 'SUBFLOW') ||
      (type === 'add' && action.target && !isAnyDagSource(kind)) ||
      (type !== 'add' && ((type === 'merge') !== mergeKinds.includes(kind) || isAnyDagSource(kind) || (type === 'insert' && isAnyDagSink(kind))))) return { error: 'direction' }
  const node = { id: nextId(kind.toLowerCase(), graph.nodes), kind, config: newConfig(graph, kind) }
  graph.nodes.push(node)
  const modern = isWorkflowV7Dag(graph)
  if (modern && graph.nodes.some(n => n.kind === 'SUBFLOW')) return { error: 'subflow' }
  if (graph.nodes.length > 32 || graph.nodes.filter(n => isAnyDagSource(n.kind)).length > 8 ||
      graph.nodes.filter(n => isAnyDagSink(n.kind)).length > (modern ? 8 : 4)) return { error: 'capacity' }
  let error
  if (type !== 'add') error = insert(graph, action, node)
  else if (action.target) error = connect(graph, { source: node.id, target: action.target, targetPort: action.targetPort })
  return error ? { error } : { definition: graph, selected: node.id }
}

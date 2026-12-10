const kinds = new Set(['FILE_SOURCE', 'HTTP_SOURCE', 'JDBC_SOURCE', 'FILE_SINK', 'JDBC_SINK', 'MAP', 'FILTER',
  'TYPE_CAST', 'NULL_POLICY', 'STRING', 'NUMBER', 'TEXT', 'DATE', 'ASSERT', 'UNION_ALL', 'LOOKUP', 'JOIN'])
// §7: LOOKUP/JOIN share one node-level code each for materialization budget and cardinality/duplicates.
const codes = new Set(['TRANSFORM_VALUE_INVALID', 'SOURCE_READ_FAILED', 'SINK_WRITE_FAILED', 'CANCELLED', 'TIMEOUT',
  'LOOKUP_DUPLICATE_KEY', 'LOOKUP_LIMIT_EXCEEDED', 'JOIN_CARDINALITY_EXCEEDED', 'JOIN_LIMIT_EXCEEDED'])
const fields = (value, keys) => value !== null && typeof value === 'object' && !Array.isArray(value)
  && Object.keys(value).length === keys.length && keys.every(key => Object.hasOwn(value, key))
const integer = (value, max = Number.MAX_SAFE_INTEGER) => Number.isSafeInteger(value) && value >= 0 && value <= max
const index = value => value === null || integer(value, 255)
const identity = value => typeof value === 'string' && /^[A-Za-z_][A-Za-z0-9_-]{0,127}$/.test(value)
const errorFields = ['code', 'ruleIndex', 'fieldIndex']
const validError = value => fields(value, errorFields) && codes.has(value.code) && index(value.ruleIndex) && index(value.fieldIndex)
const safeError = value => ({ code: value.code, ruleIndex: value.ruleIndex, fieldIndex: value.fieldIndex })
const unavailable = state => ({ state, nodes: [], events: [], eventsTruncated: false })

/** Treat unsupported/invalid observations as unavailable; never infer zeros or render raw error objects. */
export function readNodeDiagnostics(value) {
  if (value == null) return unavailable('missing')
  if (Number.isInteger(value.version) && value.version !== 1) return unavailable('unsupported')
  if (!fields(value, ['version', 'nodes', 'events', 'eventsTruncated']) || value.version !== 1
    || !Array.isArray(value.nodes) || !value.nodes.length || value.nodes.length > 32
    || !Array.isArray(value.events) || value.events.length > 8 || typeof value.eventsTruncated !== 'boolean'
    || (value.eventsTruncated && value.events.length !== 8)) return unavailable('invalid')
  const ids = new Set(), nodes = [], events = []
  for (const node of value.nodes) {
    if (!fields(node, ['nodeId', 'kind', 'input', 'output', 'dropped', 'rejected', 'error'])
      || !identity(node.nodeId) || ids.has(node.nodeId) || !kinds.has(node.kind)
      || !['input', 'output', 'dropped', 'rejected'].every(key => integer(node[key], 32 * 100001))
      || node.output + node.dropped + node.rejected > node.input
      || (node.error !== null && !validError(node.error))) return unavailable('invalid')
    ids.add(node.nodeId)
    nodes.push({ nodeId: node.nodeId, kind: node.kind, input: node.input, output: node.output, dropped: node.dropped,
      rejected: node.rejected, error: node.error === null ? null : safeError(node.error) })
  }
  let elapsed = 0
  for (const event of value.events) {
    if (!fields(event, ['seq', 'code', 'nodeId', 'ruleIndex', 'fieldIndex', 'elapsedMillis'])
      || event.seq !== events.length + 1 || !codes.has(event.code) || !index(event.ruleIndex) || !index(event.fieldIndex)
      || !integer(event.elapsedMillis) || event.elapsedMillis < elapsed
      || (event.nodeId === null ? event.ruleIndex !== null || event.fieldIndex !== null : !ids.has(event.nodeId))) return unavailable('invalid')
    elapsed = event.elapsedMillis
    events.push({ seq: event.seq, ...safeError(event), nodeId: event.nodeId, elapsedMillis: event.elapsedMillis })
  }
  return { state: 'available', nodes, events, eventsTruncated: value.eventsTruncated }
}

/** The dedicated panel is the sole diagnostic renderer, including for unknown future payloads. */
export function runDetailsForDisplay(value) {
  const result = { ...value }
  delete result.nodeDiagnostics
  return result
}

export const diagnosticCodeKeys = Object.freeze({ TRANSFORM_VALUE_INVALID: 'transform', 'SOURCE_READ_FAILED': 'source',
  SINK_WRITE_FAILED: 'sink', CANCELLED: 'cancelled', TIMEOUT: 'timeout', LOOKUP_DUPLICATE_KEY: 'lookupDuplicate',
  LOOKUP_LIMIT_EXCEEDED: 'lookupLimit', JOIN_CARDINALITY_EXCEEDED: 'joinCardinality', JOIN_LIMIT_EXCEEDED: 'joinLimit' })

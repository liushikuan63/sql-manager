import { chainFieldsAfter, fieldConstraintKeys, fieldTypes, isAnyDagSink, isAnyDagSource } from './flowDefinition'

const list = value => Array.isArray(value) ? value : []
const named = name => typeof name === 'string' && name.trim() !== ''
const names = fields => fields.map(field => field.name)
const columns = values => list(values).filter(field => named(field?.name))
const different = (a, b, keys) => keys.some(key => a[key] != null && b[key] != null && a[key] !== b[key])
const typed = (a, b) => fieldTypes.includes(a?.type) && fieldTypes.includes(b?.type)

function compatible(a, b) {
  // The server compares the *ordered* schema, not a set of column names. Missing
  // metadata isn't a mismatch: only compare constraints known on both sides.
  return a.length === b.length && a.every((field, i) => {
    const other = b[i]
    return field.name === other.name && !different(field, other, ['nullable'])
      && (!typed(field, other) || !different(field, other, ['type', ...fieldConstraintKeys(field.type)]))
  })
}

function validPort(node, port) {
  if (!node || isAnyDagSink(node.kind)) return false
  if (node.kind !== 'ROUTE') return port === 'out'
  return (port === 'default' && node.config?.defaultPort === 'default')
    || (/^case_[0-7]$/.test(port) && list(node.config?.cases).some(branch => branch?.port === port))
}

function checkPredicate(predicate, check, issue) {
  if (!predicate) return
  const { op, value } = predicate
  if (op === 'NOT') return checkPredicate(predicate.arg, check, issue)
  if (['AND', 'OR'].includes(op)) {
    list(predicate.args).forEach(arg => checkPredicate(arg, check, issue))
    return
  }
  const type = check(predicate.field)?.type
  if (!fieldTypes.includes(type) || ['IS_NULL', 'IS_NOT_NULL'].includes(op)) return
  const expected = ['INT64', 'DECIMAL'].includes(type) ? 'number' : type === 'BOOLEAN' ? 'boolean' : 'string'
  if (typeof value !== expected || (type === 'INT64' && !Number.isSafeInteger(value))
    || (['BOOLEAN', 'BINARY'].includes(type) && !['EQ', 'NE'].includes(op))) issue('literalMismatch')
}

// EtlChainPlanner.p5Field uses different defaults from the source schema editor.
function appendedField(name, rawType, config, maxLength) {
  const type = String(rawType || 'STRING').toUpperCase()
  const field = { name, type, nullable: true }
  const defaults = { precision: 18, scale: 4, fractionalSecondPrecision: 3, maxLength }
  for (const key of fieldConstraintKeys(type)) field[key] = config[key] ?? defaults[key]
  return field
}

function mergeFields(kind, config, inputs, find, issue) {
  const join = kind === 'JOIN'
  const [main, side] = join ? ['left', 'right'] : ['main', 'lookup']
  if (!inputs[main]?.length || !inputs[side]?.length) issue('unknown')
  for (const key of list(join ? config.keys : config.match)) {
    const left = find(main, key?.[main])
    const right = find(side, key?.[side])
    if (typed(left, right) && (left.type !== right.type || left.type === 'BINARY'
      || (left.type === 'DECIMAL' && different(left, right, ['precision', 'scale'])))) issue('keyMismatch')
  }
  const nullable = join ? config.type === 'LEFT' : config.onMissing === 'NULL'
  const projected = join && config.project === undefined ? inputs[side] || [] : list(config.project).flatMap(row => {
    const field = find(side, row?.[side])
    return named(row?.as) && (field || !inputs[side]?.length) ? [{ ...field, name: row.as }] : []
  })
  return [...(inputs[main] || []), ...projected.map(field => nullable ? { ...field, nullable: true } : field)]
}

function transform(node, inputs, issue) {
  const { kind } = node
  const config = node.config || {}
  const input = inputs.in || []
  function find(port, name) {
    const field = inputs[port]?.find(item => item.name === name)
    if (!field && inputs[port]?.length && named(name)) issue('missing')
    return field
  }
  const check = name => find('in', name)
  if (kind === 'JOIN' || kind === 'LOOKUP') return mergeFields(kind, config, inputs, find, issue)
  if (kind === 'UNION_ALL') {
    const streams = Object.values(inputs)
    const loaded = streams.filter(stream => stream.length)
    if (!inputs.in0?.length || streams.length < 2 || loaded.length !== streams.length) issue('unknown')
    if (loaded.some(stream => !compatible(loaded[0], stream))) {
      issue('unionMismatch')
      return []
    }
    return inputs.in0 || []
  }
  if (!input.length) issue('unknown')
  if (isAnyDagSink(kind)) {
    check(config.keyField)
    check(config.idField)
    check(config.routingKeyField)
    return []
  }
  if (kind === 'MAP') {
    const mappings = list(config.mappings)
    if (!mappings.length || mappings.some(m => !named(m?.source) || !named(m?.target))) issue('incompleteMap')
    return mappings.flatMap(row => {
      const field = check(row?.source)
      // While the source is loading an explicit mapping still declares an output name.
      return named(row?.source) && named(row?.target) && (field || !input.length) ? [{ ...field, name: row.target }] : []
    })
  }
  if (kind === 'SUBFLOW') {
    list(config.inputMap).forEach(row => check(row?.outer))
    return list(config.outputMap).filter(row => named(row?.outer)).map(row => ({ name: row.outer }))
  }
  if (kind === 'FILTER' || kind === 'ASSERT') checkPredicate(config.predicate, check, issue)
  if (kind === 'ROUTE') list(config.cases).forEach(branch => checkPredicate(branch?.predicate, check, issue))
  if (kind === 'MASK') list(config.rules).forEach(rule => check(rule?.field))
  if (kind === 'SORT') list(config.keys).forEach(key => check(key?.field))
  if (kind === 'DEDUP') list(config.keys).forEach(check)
  list(config.fields).forEach(field => check(field?.name))
  if (kind === 'GROUP_BY') {
    list(config.groupBy).forEach(check)
    list(config.aggregates).forEach(aggregate => check(aggregate?.field))
  }
  if (['TYPE_CAST', 'NULL_POLICY', 'GROUP_BY'].includes(kind)) {
    return chainFieldsAfter({ kind, config: { fields: list(config.fields).filter(Boolean),
      groupBy: list(config.groupBy), aggregates: list(config.aggregates).filter(Boolean) } }, input)
  }
  if (['EXPRESSION', 'JSON_EXTRACT', 'UNNEST'].includes(kind)) {
    // These operators append new fields; writing an existing name keeps its position and type.
    const output = new Map(input.map(field => [field.name, field]))
    const append = (name, type, spec) => {
      if (named(name) && !output.has(name)) output.set(name, appendedField(name, type, spec, kind === 'EXPRESSION' ? 256 : 1024))
    }
    if (kind === 'UNNEST') {
      check(config.sourceField)
      append(config.targetField, config.targetType, config)
      append(config.indexField, 'INT64', config)
    } else {
      for (const rule of list(kind === 'EXPRESSION' ? config.rules : config.extractions)) {
        const source = rule?.sourceField || config.sourceField
        if (kind === 'JSON_EXTRACT' && !output.has(source)) check(source)
        append(rule?.targetField, rule?.type, rule)
      }
    }
    return [...output.values()]
  }
  return input
}

/** Recompute from the current graph, including incomplete drafts that fail fileDagOrder.
 * Previews are advisory; never write metadata into the persisted definition. */
export function dagFields(definition, columnsByNode = {}) {
  const nodes = new Map(list(definition?.nodes).filter(node => named(node?.id)).map(node => [node.id, node]))
  const edges = list(definition?.edges).filter(Boolean)
  const memo = new Map()
  const visiting = new Set()
  function resolve(id) {
    if (memo.has(id)) return memo.get(id)
    const node = nodes.get(id)
    const issues = new Set()
    const issue = key => issues.add(`dfDagNodes.${key}`)
    const inputs = Object.create(null)
    visiting.add(id)
    // A shared upstream may feed both sides of a join. Never deduplicate by source id.
    for (const edge of edges.filter(edge => edge.target === id)) {
      const port = edge.targetPort || 'in'
      if (inputs[port] || !validPort(nodes.get(edge.source), edge.sourcePort || 'out') || visiting.has(edge.source)) {
        inputs[port] = []
        issue('portConflict')
      } else {
        inputs[port] = resolve(edge.source).output
        if (!inputs[port].length) issue('unknown')
      }
    }
    visiting.delete(id)
    let output
    if (isAnyDagSource(node.kind)) {
      output = columns(node.kind === 'JDBC_SOURCE' ? columnsByNode?.[id] : node.config?.fields)
      if (!output.length) issue('unknown')
    } else {
      output = transform(node, inputs, issue)
    }
    if (new Set(names(output)).size !== output.length) {
      issue('duplicate')
      output = []
    }
    const result = { inputs, output, issues }
    memo.set(id, result)
    return result
  }

  // Follow the outgoing paths only, stopping at the next independent projection.
  // In particular, sibling branches must not inherit each other's target columns.
  function targets(id, seen = new Set()) {
    if (seen.has(id)) return []
    seen.add(id)
    const node = nodes.get(id)
    if (node.kind === 'JDBC_SINK') return names(columns(columnsByNode?.[id]))
    return edges.filter(edge => edge.source === id && validPort(node, edge.sourcePort || 'out')).flatMap(edge => {
      const child = nodes.get(edge.target)
      if (!child || ['MAP', 'GROUP_BY', 'SUBFLOW'].includes(child.kind)) return []
      return targets(edge.target, seen)
    })
  }

  return Object.fromEntries([...nodes.keys()].map(id => {
    const { inputs, output, issues } = resolve(id)
    const suggestions = [...new Set(targets(id))]
    if (nodes.get(id).kind === 'JDBC_SINK' && suggestions.length && inputs.in?.some(f => !suggestions.includes(f.name))) {
      issues.add('dfDagNodes.targetMismatch')
    }
    return [id, { inputs: Object.fromEntries(Object.entries(inputs).sort(([a], [b]) => a.localeCompare(b))
      .map(([port, fields]) => [port, names(fields)])), output: names(output), targets: suggestions, issues: [...issues] }]
  }))
}

import { describe, expect, it } from 'vitest'
import { canEditDefinition, cloneJson, createFileDagDefinition, createWorkflowDagDefinition, rejectTopologyAllowed, draftPayload, emptyChainStep, emptyDraft, emptyFileDagConfig, fileDagOrder, isFileDagDefinition, jdbcChainFields, readDraft, immutableBody, idempotencyKey, uncertainFailure, errorText, validTextConfig, validDateConfig, dateFieldUnits } from './flowDefinition'
import zh from '@/i18n/locales/zh-CN'
import en from '@/i18n/locales/en-US'
import { parseEtlJson, stringifyEtlJson } from '@/utils/etlJson'

const keys = (object, prefix = '') => Object.entries(object).flatMap(([key, value]) => typeof value === 'object' ? keys(value, `${prefix}${key}.`) : `${prefix}${key}`)
describe('ASSERT quality policy compatibility', () => {
  const qualityDraft = quality => {
    const draft = fileDraft()
    draft.chain = { enabled: true, steps: [{ id: 'guard', kind: 'ASSERT', config: {
      predicate: { op: 'IS_NOT_NULL', field: 'id' }, ...(quality === undefined ? {} : { quality })
    } }] }
    return draft
  }
  it.each(['WARN', 'DROP'])('round-trips %s with exact long and zero thresholds', action => {
    const draft = qualityDraft(parseEtlJson(`{"action":"${action}","maxFailures":9223372036854775807,"maxFailureRatioBps":0}`))
    const payload = draftPayload(draft)
    expect(canEditDefinition(payload.definition)).toBe(true)
    expect(stringifyEtlJson(draftPayload(readDraft(payload)))).toBe(stringifyEtlJson(payload))
    expect(stringifyEtlJson(payload)).toContain('"maxFailures":9223372036854775807')
    expect(payload.definition.nodes[1].config.quality.maxFailureRatioBps).toBe(0)
  })
  it('retains absent quality without synthesizing a policy', () => {
    const payload = draftPayload(qualityDraft())
    expect(readDraft(payload).chain.steps[0].config).not.toHaveProperty('quality')
  })
  it('keeps quality restricted to ASSERT and retains 100% and zero count', () => {
    const draft = qualityDraft({ action: 'WARN', maxFailures: 0, maxFailureRatioBps: 10000 })
    expect(draftPayload(readDraft(draftPayload(draft)))).toEqual(draftPayload(draft))
    draft.chain.steps[0].kind = 'FILTER'
    expect(() => draftPayload(draft)).toThrow(TypeError)
  })
  it.each([null, {}, { action: 'REJECT' }, { action: 'WARN', maxFailures: '0' },
    { action: 'DROP', maxFailures: -1 }, { action: 'WARN', maxFailureRatioBps: 0.5 },
    { action: 'DROP', maxFailureRatioBps: 10001 }, { action: 'WARN', extra: true },
    parseEtlJson('{"action":"WARN","maxFailures":9223372036854775808}')])('refuses unsupported policy %j without rewriting it', policy => {
    expect(() => draftPayload(qualityDraft(policy))).toThrow(TypeError)
    const definition = draftPayload(qualityDraft()).definition
    definition.nodes[1].config.quality = policy
    expect(canEditDefinition(definition)).toBe(false)
    expect(() => readDraft({ definition })).toThrow(TypeError)
    expect(definition.nodes[1].config.quality).toEqual(policy)
  })
})
describe('P1 draft definition', () => {
  it('serializes only the exact three-stage DSL with integer IDs and real namespaces', () => {
    const draft = emptyDraft()
    draft.name = '订单同步'
    Object.assign(draft.source, { dataSourceId: 12, schema: 'mysql_catalog', table: 'orders', whereCondition: 'id > 10' })
    draft.sink.dataSourceId = 14
    draft.sink.schema = 'archive'
    draft.sink.table = 'orders_copy'
    draft.mappings = [{ source: 'id', target: 'order_id' }]
    const payload = draftPayload(draft)
    expect(Object.keys(payload)).toEqual(['name', 'description', 'definition'])
    expect(payload.definition.protocolVersion).toBe(1)
    expect(payload.definition.nodes).toEqual([
      { id: 'source', kind: 'JDBC_SOURCE', config: { dataSourceId: 12, schema: 'mysql_catalog', table: 'orders', whereCondition: 'id > 10' } },
      { id: 'mapping', kind: 'MAP', config: { mappings: [{ source: 'id', target: 'order_id' }] } },
      { id: 'sink', kind: 'JDBC_SINK', config: { dataSourceId: 14, schema: 'archive', table: 'orders_copy',
        writeMode: 'INSERT', batchSize: 200, maxRows: 10000, timeoutSeconds: 300, maxValueBytes: 65536 } }
    ])
    expect(payload.definition.nodes[0].config).not.toHaveProperty('bindingMode')
    expect(payload.definition.nodes[0].config).not.toHaveProperty('dataSourceRef')
    expect(payload.definition.nodes[2].config).not.toHaveProperty('bindingMode')
    expect(payload.definition.nodes[2].config).not.toHaveProperty('dataSourceRef')
    expect(payload.definition.edges).toEqual([
      { id: 'source_to_mapping', source: 'source', sourcePort: 'out', target: 'mapping', targetPort: 'in' },
      { id: 'mapping_to_sink', source: 'mapping', sourcePort: 'out', target: 'sink', targetPort: 'in' }
    ])
    expect(payload.definition.nodes[2].config).toMatchObject({ writeMode: 'INSERT', batchSize: 200, maxRows: 10000, timeoutSeconds: 300, maxValueBytes: 65536 })
    expect(readDraft({ ...payload, revision: 0 })).toEqual(draft)
  })
  it('allows an incomplete draft and never invents public or column mappings', () => {
    expect(canEditDefinition({ protocolVersion: 1, nodes: [], edges: [] })).toBe(true)
    const draft = readDraft({ name: 'partial', definition: { protocolVersion: 1, nodes: [], edges: [] } })
    expect(draft.source.schema).toBe('')
    expect(draft.source.dataSourceId).toBeNull()
    expect(draft.mappings).toEqual([])
  })
  it('round-trips custom legacy node and edge IDs, order and configs when renaming or changing source kind', () => {
    const original = draftPayload(emptyDraft())
    const ids = new Map([['source', 'read_orders'], ['mapping', 'select_columns'], ['sink', 'write_orders']])
    for (const node of original.definition.nodes) node.id = ids.get(node.id)
    for (const [index, edge] of original.definition.edges.entries()) {
      edge.id = `link_${index}`
      edge.source = ids.get(edge.source)
      edge.target = ids.get(edge.target)
    }
    original.definition.nodes.reverse()
    original.definition.edges.reverse()
    expect(canEditDefinition(original.definition)).toBe(true)
    const draft = readDraft(original)
    draft.name = 'renamed imported flow'
    expect(draftPayload(draft).definition).toEqual(original.definition)
    draft.sourceKind = 'HTTP_SOURCE'
    draft.httpSource.fields = [{ name: 'id', type: 'INT64', nullable: false }]
    draft.httpSource.url = 'https://example.invalid/rows'
    const changed = draftPayload(draft).definition
    expect(changed.nodes.map(node => node.id)).toEqual(original.definition.nodes.map(node => node.id))
    expect(changed.edges).toEqual(original.definition.edges)
    expect(changed.nodes.find(node => node.id === 'read_orders').kind).toBe('HTTP_SOURCE')
    Object.assign(draft, emptyDraft())
    expect(draftPayload(draft).definition.nodes.map(node => node.id)).toEqual(['source', 'mapping', 'sink'])
  })
  it('preserves custom edge IDs on legacy graphs with default node IDs', () => {
    const original = draftPayload(emptyDraft())
    original.definition.edges[0].id = 'custom_link'
    expect(draftPayload(readDraft(original)).definition).toEqual(original.definition)
    original.definition.edges[1] = { ...original.definition.edges[0], id: 'different_id' }
    expect(canEditDefinition(original.definition)).toBe(false)
  })
  it.each([
    definition => { definition.protocolVersion = 3 },
    definition => { definition.nodes.push({ id: 'transform', kind: 'SQL', config: {} }) },
    definition => { definition.nodes[0].id = 'another-source' },
    definition => { definition.nodes[0].config.futureOption = true },
    definition => { definition.nodes[2].config.writeMode = 'TRUNCATE_ALL' },
    definition => { definition.nodes[0].config.watermarkMode = 'UNKNOWN_MODE' },
    definition => { definition.edges[0].target = 'sink' },
    definition => { definition.nodes[1].config.mappings = [{ source: 'id', target: 'id', expression: 'id + 1' }] }
  ])('refuses to flatten unsupported or future definitions', mutate => {
    const definition = draftPayload(emptyDraft()).definition
    mutate(definition)
    expect(canEditDefinition(definition)).toBe(false)
  })
  it('captures a deeply immutable body, independent of subsequent editor mutations', () => {
    const draft = emptyDraft()
    draft.source.table = 'original'
    const body = immutableBody(draftPayload(draft))
    draft.source.table = 'changed'
    expect(body.definition.nodes[0].config.table).toBe('original')
    expect(Object.isFrozen(body.definition.nodes[0].config)).toBe(true)
    expect(cloneJson(body)).toEqual(body)
    expect(() => { body.name = 'overwrite' }).toThrow()
  })
  it('creates ASCII idempotency keys and conservatively classifies indeterminate writes', () => {
    const first = idempotencyKey()
    expect(first).toMatch(/^[A-Za-z0-9_.:-]{1,128}$/)
    expect(idempotencyKey()).not.toBe(first)
    expect(uncertainFailure(new Error('offline'))).toBe(true)
    expect(uncertainFailure({ code: 'ECONNABORTED' })).toBe(true)
    expect(uncertainFailure({ response: { status: 503 } })).toBe(true)
    expect(uncertainFailure({ response: { status: 409 } })).toBe(false)
    expect(uncertainFailure({ code: 422 })).toBe(false)
    expect(errorText({ response: { data: { message: 'ETL_INVALID_MAPPING', errors: { target: 'missing' } } } }, 'fallback')).toContain('ETL_INVALID_MAPPING')
  })
  it('provides matching bilingual keys for every job state and diagnostic', () => {
    expect(keys(zh.jobs).sort()).toEqual(keys(en.jobs).sort())
    expect(zh.jobs.unknownRun).toContain('不可直接重跑')
    expect(en.jobs.unknownRun).toContain('do not rerun')
    for (const locale of [zh, en]) {
      expect(locale.routes.jobs).toBeTruthy()
      expect(locale.routes.jobCreate).toBeTruthy()
      expect(locale.routes.jobDesigner).toBeTruthy()
      expect(locale.nav.jobs).toBeTruthy()
    }
  })
})

const fileFields = [
  { name: 'enabled', type: 'BOOLEAN', nullable: false },
  { name: 'id', type: 'INT64', nullable: false },
  { name: 'amount', type: 'DECIMAL', nullable: true, precision: 20, scale: 4 },
  { name: 'title', type: 'STRING', nullable: true, maxLength: 256 },
  { name: 'content', type: 'BINARY', nullable: true, maxLength: 4096 },
  { name: 'day', type: 'DATE', nullable: true },
  { name: 'time', type: 'TIME', nullable: true, fractionalSecondPrecision: 3 },
  { name: 'localTime', type: 'LOCAL_DATETIME', nullable: false, fractionalSecondPrecision: 6 },
  { name: 'instant', type: 'INSTANT', nullable: false, fractionalSecondPrecision: 9 }
]
const fileDraft = (format = 'CSV') => {
  const draft = emptyDraft()
  draft.sourceKind = 'FILE_SOURCE'
  draft.fileSource = { assetId: '01234567-89ab-8cde-8fab-0123456789ab', format, fields: cloneJson(fileFields) }
  return draft
}
const chainDraft = () => {
  const draft = fileDraft()
  draft.name = 'bounded chain'
  draft.description = 'file to jdbc'
  draft.chain = { enabled: true, steps: [
    { id: 'map_first', kind: 'MAP', config: { mappings: [{ source: 'id', target: 'copy_id' }, { source: 'amount', target: 'amount' }] } },
    { id: 'filter_second', kind: 'FILTER', config: { predicate: { op: 'GT', field: 'copy_id', value: 10 } } },
    { id: 'cast_third', kind: 'TYPE_CAST', config: { fields: [{ name: 'copy_id', type: 'DECIMAL', nullable: false, precision: 18, scale: 0 }] } },
    { id: 'null_fourth', kind: 'NULL_POLICY', config: { fields: [{ name: 'amount', action: 'DEFAULT', value: 0 }] } }
  ] }
  draft.sink.dataSourceId = 17
  draft.sink.schema = 'archive'
  draft.sink.table = 'imported'
  return draft
}

describe('advanced typed chain contracts', () => {
  it('retains custom protocol-2 node and edge identities and order during ordinary edits', () => {
    const payload = draftPayload(chainDraft())
    const renamed = new Map([['source', 'input_custom'], ['sink', 'output_custom']])
    for (const node of payload.definition.nodes) node.id = renamed.get(node.id) || node.id
    for (const [index, edge] of payload.definition.edges.entries()) {
      edge.id = `custom_edge_${index}`
      edge.source = renamed.get(edge.source) || edge.source
      edge.target = renamed.get(edge.target) || edge.target
    }
    payload.definition.nodes.reverse()
    payload.definition.edges.reverse()
    const draft = readDraft(payload)
    draft.name = 'Rename only'
    expect(draftPayload(draft).definition).toEqual(payload.definition)
    draft.chain.steps.push({ id: 'text', kind: 'ASSERT', config: { predicate: { op: 'IS_NOT_NULL', field: 'copy_id' } } })
    const changed = draftPayload(draft).definition
    expect(canEditDefinition(changed)).toBe(true)
    expect(changed.nodes.some(node => node.id === 'input_custom')).toBe(true)
    expect(changed.nodes.some(node => node.id === 'output_custom')).toBe(true)
    for (const edge of payload.definition.edges.filter(edge => edge.target !== 'output_custom')) expect(changed.edges).toContainEqual(edge)
    expect(new Set(changed.edges.map(edge => edge.id)).size).toBe(changed.edges.length)
  })

  it.each([
    { name: 'title', action: 'REPLACE', search: ' ', replacement: '' },
    { name: 'title', action: 'PREFIX', value: '' },
    { name: 'title', action: 'SUBSTRING', start: 0, length: 0 },
    { name: 'title', action: 'LTRIM' },
    { name: 'title', action: 'RTRIM' }
  ])('round-trips TEXT $action without coercing its parameters', rule => {
    const draft = fileDraft()
    draft.chain = { enabled: true, steps: [{ id: 'text', kind: 'TEXT', config: { fields: [rule] } }] }
    const payload = draftPayload(draft)
    expect(canEditDefinition(payload.definition)).toBe(true)
    expect(draftPayload(readDraft(payload)).definition).toEqual(payload.definition)
    expect(payload.definition.nodes[1].config.fields).toEqual([rule])
  })

  it('rejects missing, unknown and out of range TEXT/DATE parameters', () => {
    for (const rule of [
      { name: 'title', action: 'REPLACE', search: '', replacement: '' },
      { name: 'title', action: 'SUBSTRING', start: 0 },
      { name: 'title', action: 'SUBSTRING', start: -1, length: 0 },
      { name: 'title', action: 'PREFIX', value: '', future: true },
      { name: 'title', action: 'SCRIPT' }
    ]) expect(validTextConfig({ fields: [rule] })).toBe(false)
    for (const rule of [
      { name: 'day', action: 'ADD', unit: 'DAYS' },
      { name: 'day', action: 'ADD', unit: 'DAYS', amount: '0' },
      { name: 'day', action: 'ADD', unit: 'DAYS', amount: 366001 },
      { name: 'day', action: 'TRUNCATE', unit: 'DAYS', amount: 0 },
      { name: 'day', action: 'ADD', unit: 'WEEKS', amount: 0 }
    ]) expect(validDateConfig({ fields: [rule] })).toBe(false)
    expect(dateFieldUnits('DATE')).toEqual(['YEARS', 'MONTHS', 'DAYS'])
    expect(dateFieldUnits('TIME')).toEqual(['HOURS', 'MINUTES', 'SECONDS'])
    expect(dateFieldUnits('UNKNOWN')).toEqual([])
  })

  it('retains DATE zero and exact ASSERT literals while checking input types', () => {
    const draft = fileDraft()
    draft.chain = { enabled: true, steps: [
      { id: 'date', kind: 'DATE', config: { fields: [{ name: 'day', action: 'ADD', unit: 'MONTHS', amount: 0 }] } },
      { id: 'assert', kind: 'ASSERT', config: { predicate: { op: 'AND', args: [
        { op: 'GT', field: 'id', value: 0 }, { op: 'IS_NOT_NULL', field: 'title' }
      ] } } }
    ] }
    const payload = draftPayload(draft)
    expect(draftPayload(readDraft(payload)).definition).toEqual(payload.definition)
    draft.chain.steps[0].config.fields[0].unit = 'SECONDS'
    expect(() => draftPayload(draft)).toThrow('Unsupported chain date input')
    draft.chain.steps[0].config.fields[0] = { name: 'id', action: 'ADD', unit: 'DAYS', amount: 0 }
    expect(() => draftPayload(draft)).toThrow('Unsupported chain date input')
  })
})

describe('P1 file source definition', () => {
  it.each(['CSV', 'JSON_ARRAY', 'NDJSON'])('round-trips %s with every field type and the unchanged graph', format => {
    const draft = fileDraft(format)
    draft.name = '文件同步'
    draft.mappings = [{ source: 'id', target: 'file_id' }]
    draft.sink.dataSourceId = 17
    draft.sink.table = 'imported'
    const payload = draftPayload(draft)
    expect(canEditDefinition(payload.definition)).toBe(true)
    expect(payload.definition.protocolVersion).toBe(1)
    expect(payload.definition.nodes[0]).toEqual({ id: 'source', kind: 'FILE_SOURCE', config: draft.fileSource })
    expect(payload.definition.nodes.slice(1)).toEqual([
      { id: 'mapping', kind: 'MAP', config: { mappings: draft.mappings } },
      { id: 'sink', kind: 'JDBC_SINK', config: { dataSourceId: 17, schema: '', table: 'imported',
        writeMode: 'INSERT', batchSize: 200, maxRows: 10000, timeoutSeconds: 300, maxValueBytes: 65536 } }
    ])
    expect(payload.definition.edges).toEqual(draftPayload(emptyDraft()).definition.edges)
    expect(readDraft(payload)).toEqual(draft)
  })

  it('keeps empty and partially specified file drafts editable without publish-time value validation', () => {
    const draft = emptyDraft()
    draft.sourceKind = 'FILE_SOURCE'
    expect(draft.fileSource).toEqual({ assetId: '', format: 'CSV', fields: [] })
    expect(canEditDefinition(draftPayload(draft).definition)).toBe(true)
    expect(readDraft(draftPayload(draft))).toEqual(draft)
    draft.fileSource.fields = [{}, { name: '', type: 'DECIMAL', nullable: false }]
    expect(canEditDefinition(draftPayload(draft).definition)).toBe(true)
    draft.fileSource.fields = [
      { type: 'DECIMAL', precision: 0, scale: -1 },
      { type: 'STRING', maxLength: 0 },
      { type: 'TIME', fractionalSecondPrecision: 100 }
    ]
    expect(canEditDefinition(draftPayload(draft).definition)).toBe(true)
    for (const config of [{}, { fields: [] }, undefined]) {
      expect(canEditDefinition({ protocolVersion: 1, nodes: [{ id: 'source', kind: 'FILE_SOURCE', config }], edges: [] })).toBe(true)
    }
  })

  it.each([
    ['future protocol', definition => { definition.protocolVersion = 3 }],
    ['future node kind', definition => { definition.nodes[0].kind = 'FILE_SOURCE_V2' }],
    ['future node', definition => { definition.nodes.push({ id: 'transform', kind: 'FILTER', config: {} }) }],
    ['extra node property', definition => { definition.nodes[0].schemaVersion = 2 }],
    ['extra config property', definition => { definition.nodes[0].config.path = '/not-an-asset' }],
    ['JDBC config property', definition => { definition.nodes[0].config.dataSourceId = 12 }],
    ['unknown format', definition => { definition.nodes[0].config.format = 'XML' }],
    ['empty format', definition => { definition.nodes[0].config.format = '' }],
    ['non-string format', definition => { definition.nodes[0].config.format = ['CSV'] }],
    ['null config', definition => { definition.nodes[0].config = null }],
    ['array config', definition => { definition.nodes[0].config = [] }],
    ['non-string asset ID', definition => { definition.nodes[0].config.assetId = 12 }],
    ['null asset ID', definition => { definition.nodes[0].config.assetId = null }],
    ['object fields', definition => { definition.nodes[0].config.fields = {} }],
    ['null fields', definition => { definition.nodes[0].config.fields = null }],
    ['non-object field', definition => { definition.nodes[0].config.fields = ['name'] }],
    ['null field', definition => { definition.nodes[0].config.fields = [null] }],
    ['array field', definition => { definition.nodes[0].config.fields = [[]] }],
    ['unknown field property', definition => { definition.nodes[0].config.fields[0].path = '/not-a-column' }],
    ['unknown field type', definition => { definition.nodes[0].config.fields[0].type = 'UUID' }],
    ['prototype field type', definition => { definition.nodes[0].config.fields[0].type = 'toString' }],
    ['null field type', definition => { definition.nodes[0].config.fields[0].type = null }],
    ['empty field type', definition => { definition.nodes[0].config.fields[0].type = '' }],
    ['non-string field name', definition => { definition.nodes[0].config.fields[0].name = 42 }],
    ['non-boolean nullable', definition => { definition.nodes[0].config.fields[0].nullable = 'false' }],
    ['string precision', definition => { definition.nodes[0].config.fields[2].precision = '20' }],
    ['unsafe precision', definition => { definition.nodes[0].config.fields[2].precision = Number.MAX_SAFE_INTEGER + 1 }],
    ['fractional scale', definition => { definition.nodes[0].config.fields[2].scale = 1.5 }],
    ['unsafe scale', definition => { definition.nodes[0].config.fields[2].scale = Number.MIN_SAFE_INTEGER - 1 }],
    ['null max length', definition => { definition.nodes[0].config.fields[3].maxLength = null }],
    ['unsafe max length', definition => { definition.nodes[0].config.fields[4].maxLength = Number.MAX_SAFE_INTEGER + 1 }],
    ['fractional time precision', definition => { definition.nodes[0].config.fields[6].fractionalSecondPrecision = 0.5 }],
    ['unsafe datetime precision', definition => { definition.nodes[0].config.fields[7].fractionalSecondPrecision = Number.MAX_SAFE_INTEGER + 1 }],
    ['infinite instant precision', definition => { definition.nodes[0].config.fields[8].fractionalSecondPrecision = Infinity }],
    ['duplicate source', definition => { definition.nodes.push(cloneJson(definition.nodes[0])) }],
    ['future edge property', definition => { definition.edges[0].condition = 'true' }]
  ])('keeps unsupported definitions read-only: %s', (_label, mutate) => {
    const definition = draftPayload(fileDraft()).definition
    mutate(definition)
    expect(canEditDefinition(definition)).toBe(false)
  })

  it.each(fileFields.map(field => [field.type, field]))('restricts %s to its own field attributes', (_type, field) => {
    for (const key of ['precision', 'scale', 'maxLength', 'fractionalSecondPrecision']) {
      if (key in field) continue
      const definition = draftPayload(fileDraft()).definition
      definition.nodes[0].config.fields = [{ ...field, [key]: 1 }]
      expect(canEditDefinition(definition)).toBe(false)
    }
  })

  it('projects only the file config keys, never the inactive JDBC source or local paths', () => {
    const draft = fileDraft()
    draft.source = { dataSourceId: 99, schema: 'private_schema', table: 'private_table', whereCondition: 'secret_predicate' }
    Object.assign(draft.fileSource, { path: '/private/file.csv', root: '/private', password: 'credential-marker', dataSourceId: 99, source: draft.source })
    const source = draft.source
    const mappings = draft.mappings
    const sink = draft.sink
    const payload = draftPayload(draft)
    expect(payload.definition.nodes[0].config).toEqual({ assetId: draft.fileSource.assetId, format: 'CSV', fields: fileFields })
    expect(Object.keys(payload.definition.nodes[0].config)).toEqual(['assetId', 'format', 'fields'])
    for (const marker of ['/private', 'credential-marker', 'private_schema', 'private_table', 'secret_predicate']) {
      expect(JSON.stringify(payload)).not.toContain(marker)
    }
    expect(draft.source).toBe(source)
    expect(draft.mappings).toBe(mappings)
    expect(draft.sink).toBe(sink)
    draft.sourceKind = 'JDBC_SOURCE'
    expect(draftPayload(draft).definition.nodes[0].config).toEqual(source)
    expect(JSON.stringify(draftPayload(draft))).not.toContain('assetId')
  })

  it('rejects unsupported file values rather than serializing unsafe fields', () => {
    for (const fileSource of [null, [], { format: 'XML' }, { fields: [{}], format: 1 }, { fields: [{ type: 'UUID' }] }, { fields: [{ type: 'BOOLEAN', path: '/private' }] }, { fields: [{ type: 'DECIMAL', precision: NaN }] }]) {
      expect(() => draftPayload({ ...emptyDraft(), sourceKind: 'FILE_SOURCE', fileSource })).toThrow(TypeError)
    }
  })

  it('deep-clones nested schemas on read and serialization, and freezes immutable bodies', () => {
    const draft = fileDraft()
    draft.mappings = [{ source: 'id', target: 'file_id' }]
    const payload = draftPayload(draft)
    const read = readDraft(payload)
    expect(read.fileSource.fields).not.toBe(payload.definition.nodes[0].config.fields)
    read.fileSource.fields[2].precision = 30
    read.mappings[0].target = 'changed'
    expect(payload.definition.nodes[0].config.fields[2].precision).toBe(20)
    expect(payload.definition.nodes[1].config.mappings[0].target).toBe('file_id')
    const body = immutableBody(payload)
    draft.fileSource.fields[0].name = 'edited'
    payload.definition.nodes[0].config.fields[2].scale = 8
    expect(payload.definition.nodes[0].config.fields[0].name).toBe('enabled')
    expect(body.definition.nodes[0].config.fields[2].scale).toBe(4)
    expect(Object.isFrozen(body.definition.nodes[0].config.fields)).toBe(true)
    expect(Object.isFrozen(body.definition.nodes[0].config.fields[2])).toBe(true)
    expect(() => { body.definition.nodes[0].config.fields[2].scale = 6 }).toThrow(TypeError)
    expect(cloneJson(body)).toEqual(body)
  })

  it('preserves the legacy JDBC payload bytes when sourceKind is undefined', () => {
    const draft = emptyDraft()
    delete draft.sourceKind
    const payload = draftPayload(draft)
    expect(JSON.stringify(payload)).toBe([
      '{"name":"","description":"","definition":{"protocolVersion":1,"nodes":[',
      '{"id":"source","kind":"JDBC_SOURCE","config":{"dataSourceId":null,"schema":"","table":"","whereCondition":""}},',
      '{"id":"mapping","kind":"MAP","config":{"mappings":[]}},',
      '{"id":"sink","kind":"JDBC_SINK","config":{"dataSourceId":null,"schema":"","table":"","writeMode":"INSERT","batchSize":200,"maxRows":10000,"timeoutSeconds":300,"maxValueBytes":65536}}',
      '],"edges":[{"id":"source_to_mapping","source":"source","sourcePort":"out","target":"mapping","targetPort":"in"},',
      '{"id":"mapping_to_sink","source":"mapping","sourcePort":"out","target":"sink","targetPort":"in"}]}}'
    ].join(''))
    expect(canEditDefinition(payload.definition)).toBe(true)
    expect(readDraft(payload)).toEqual(emptyDraft())
  })

  it.each(['FUTURE_SOURCE', '', null, false, 1])('never treats the explicit source kind %s as JDBC', sourceKind => {
    expect(() => draftPayload({ ...emptyDraft(), sourceKind })).toThrow(TypeError)
    const definition = draftPayload(fileDraft()).definition
    definition.nodes[0].kind = sourceKind
    expect(canEditDefinition(definition)).toBe(false)
    expect(() => readDraft({ definition })).toThrow(TypeError)
  })
})

const httpDraft = (format = 'JSON_ARRAY') => {
  const draft = emptyDraft()
  draft.sourceKind = 'HTTP_SOURCE'
  draft.httpSource = { url: 'https://example.invalid/rows?token=sample', format, maxBytes: 67108864, fields: cloneJson(fileFields) }
  return draft
}

describe('HTTP_SOURCE exact draft contract', () => {
  it('keeps independent default HTTP, file and JDBC drafts', () => {
    const draft = emptyDraft()
    const other = emptyDraft()
    expect(draft.httpSource).toEqual({ url: '', format: 'JSON_ARRAY', maxBytes: 67108864, fields: [] })
    draft.httpSource.url = 'https://example.invalid/data'
    draft.httpSource.fields.push({ name: 'id', type: 'INT64', nullable: false })
    expect(other.httpSource).toEqual({ url: '', format: 'JSON_ARRAY', maxBytes: 67108864, fields: [] })
    expect(draft.fileSource).toEqual({ assetId: '', format: 'CSV', fields: [] })
    expect(draft.source).toEqual(other.source)
  })

  it.each(['CSV', 'JSON_ARRAY', 'NDJSON'])('round-trips %s and all nine logical types without changing mappings or graph', format => {
    const draft = httpDraft(format)
    draft.name = 'HTTP import'
    draft.mappings = [{ source: 'id', target: 'order_id' }]
    const payload = draftPayload(draft)
    expect(canEditDefinition(payload.definition)).toBe(true)
    expect(payload.definition.nodes[0]).toEqual({ id: 'source', kind: 'HTTP_SOURCE', config: draft.httpSource })
    expect(Object.keys(payload.definition.nodes[0].config)).toEqual(['url', 'format', 'maxBytes', 'fields'])
    expect(payload.definition.nodes[0].config.fields).toEqual(fileFields)
    expect(payload.definition.nodes.slice(1)).toEqual(draftPayload({ ...emptyDraft(), mappings: draft.mappings }).definition.nodes.slice(1))
    expect(payload.definition.edges).toEqual(draftPayload(emptyDraft()).definition.edges)
    expect(readDraft(payload)).toEqual(draft)
  })

  it('round-trips optional HTTP pagination without changing legacy payloads', () => {
    const draft = httpDraft()
    draft.httpSource.maxPages = 7
    const payload = draftPayload(draft)
    expect(canEditDefinition(payload.definition)).toBe(true)
    expect(Object.keys(payload.definition.nodes[0].config)).toEqual(['url', 'format', 'maxBytes', 'maxPages', 'fields'])
    expect(payload.definition.nodes[0].config.maxPages).toBe(7)
    expect(readDraft(payload).httpSource.maxPages).toBe(7)

    const legacy = draftPayload(httpDraft())
    expect(legacy.definition.nodes[0].config).not.toHaveProperty('maxPages')
    expect(readDraft(legacy).httpSource).not.toHaveProperty('maxPages')
  })

  it('rejects malformed optional HTTP pagination without coercion', () => {
    for (const maxPages of [1.5, '7', null, Number.MAX_SAFE_INTEGER + 1, Infinity, NaN]) {
      const draft = httpDraft()
      draft.httpSource.maxPages = maxPages
      const definition = draftPayload(httpDraft()).definition
      definition.nodes[0].config.maxPages = maxPages
      expect(canEditDefinition(definition)).toBe(false)
      expect(() => readDraft({ definition })).toThrow(TypeError)
      expect(() => draftPayload(draft)).toThrow(TypeError)
    }
  })

  it('allows incomplete URL/schema and safe-integer constraint values as drafts, not proof of publishability', () => {
    const draft = emptyDraft()
    draft.sourceKind = 'HTTP_SOURCE'
    expect(readDraft(draftPayload(draft))).toEqual(draft)
    draft.httpSource.fields = [{}, { name: '', type: 'DECIMAL', nullable: false }, { type: 'TIME', fractionalSecondPrecision: 100 }]
    expect(readDraft(draftPayload(draft)).httpSource.fields).toEqual(draft.httpSource.fields)
    for (const maxBytes of [0, -1, 67108865, Number.MAX_SAFE_INTEGER]) {
      draft.httpSource.maxBytes = maxBytes
      expect(canEditDefinition(draftPayload(draft).definition)).toBe(true)
    }
    for (const maxPages of [0, -1, 101, Number.MAX_SAFE_INTEGER]) {
      draft.httpSource.maxPages = maxPages
      expect(canEditDefinition(draftPayload(draft).definition)).toBe(true)
      expect(readDraft(draftPayload(draft)).httpSource.maxPages).toBe(maxPages)
    }
    for (const config of [{}, { url: '', fields: [] }, undefined]) {
      const definition = { protocolVersion: 1, nodes: [{ id: 'source', kind: 'HTTP_SOURCE', config }], edges: [] }
      expect(canEditDefinition(definition)).toBe(true)
      expect(readDraft({ definition }).sourceKind).toBe('HTTP_SOURCE')
    }
  })

  it.each([
    ['null config', () => null],
    ['array config', () => []],
    ['number URL', config => ({ ...config, url: 12 })],
    ['null URL', config => ({ ...config, url: null })],
    ['unknown format', config => ({ ...config, format: 'XML' })],
    ['empty format', config => ({ ...config, format: '' })],
    ['array format', config => ({ ...config, format: ['CSV'] })],
    ['string maxBytes', config => ({ ...config, maxBytes: '1024' })],
    ['null maxBytes', config => ({ ...config, maxBytes: null })],
    ['boolean maxBytes', config => ({ ...config, maxBytes: true })],
    ['fractional maxBytes', config => ({ ...config, maxBytes: 1.5 })],
    ['unsafe maxBytes', config => ({ ...config, maxBytes: Number.MAX_SAFE_INTEGER + 1 })],
    ['infinite maxBytes', config => ({ ...config, maxBytes: Infinity })],
    ['NaN maxBytes', config => ({ ...config, maxBytes: NaN })],
    ['null fields', config => ({ ...config, fields: null })],
    ['object fields', config => ({ ...config, fields: {} })],
    ['null field', config => ({ ...config, fields: [null] })],
    ['array field', config => ({ ...config, fields: [[]] })],
    ['string field', config => ({ ...config, fields: ['id'] })],
    ['unknown type', config => ({ ...config, fields: [{ type: 'UUID' }] })],
    ['prototype type', config => ({ ...config, fields: [{ type: 'toString' }] })],
    ['nontext name', config => ({ ...config, fields: [{ name: 1, type: 'INT64' }] })],
    ['nonboolean nullability', config => ({ ...config, fields: [{ type: 'INT64', nullable: 'false' }] })],
    ['string precision', config => ({ ...config, fields: [{ type: 'DECIMAL', precision: '20' }] })],
    ['fractional scale', config => ({ ...config, fields: [{ type: 'DECIMAL', scale: 0.5 }] })],
    ['unsafe maxLength', config => ({ ...config, fields: [{ type: 'BINARY', maxLength: Number.MAX_SAFE_INTEGER + 1 }] })],
    ['null time precision', config => ({ ...config, fields: [{ type: 'INSTANT', fractionalSecondPrecision: null }] })],
    ['unknown field attribute', config => ({ ...config, fields: [{ type: 'INT64', expression: 'id + 1' }] })]
  ])('refuses malformed %s on read and write without coercion', (_label, mutate) => {
    const config = mutate(httpDraft().httpSource)
    const definition = draftPayload(httpDraft()).definition
    definition.nodes[0].config = config
    expect(canEditDefinition(definition)).toBe(false)
    expect(() => readDraft({ definition })).toThrow(TypeError)
    expect(() => draftPayload({ ...httpDraft(), httpSource: config })).toThrow(TypeError)
  })

  it.each(['assetId', 'dataSourceId', 'username', 'password', 'credentials', 'policyId', 'policyHash', 'allowedOrigins', 'headers', 'auth', 'futureOption'])('makes server HTTP config with %s read-only instead of flattening it', key => {
    const definition = draftPayload(httpDraft()).definition
    definition.nodes[0].config[key] = 'untrusted-value'
    expect(canEditDefinition(definition)).toBe(false)
    expect(() => readDraft({ definition })).toThrow(TypeError)
    expect(definition.nodes[0].config[key]).toBe('untrusted-value')
  })

  it.each(fileFields.map(field => [field.type, field]))('uses only the existing %s field shape for HTTP', (_type, field) => {
    for (const key of ['precision', 'scale', 'maxLength', 'fractionalSecondPrecision']) {
      if (key in field) continue
      const definition = draftPayload(httpDraft()).definition
      definition.nodes[0].config.fields = [{ ...field, [key]: 1 }]
      expect(canEditDefinition(definition)).toBe(false)
    }
  })

  it('projects only url/format/maxBytes/fields, never inactive sources, credentials or operator policy', () => {
    const draft = httpDraft()
    draft.source = { dataSourceId: 99, schema: 'jdbc-private', table: 'jdbc-private', password: 'jdbc-marker' }
    draft.fileSource = { ...draft.fileSource, assetId: 'file-marker' }
    for (const key of ['assetId', 'dataSourceId', 'credentials', 'username', 'password', 'policyId', 'policyHash', 'allowedOrigins', 'headers', 'auth']) draft.httpSource[key] = `excluded-${key}`
    const body = immutableBody(draftPayload(draft))
    expect(body.definition.nodes[0].config).toEqual({ url: draft.httpSource.url, format: 'JSON_ARRAY', maxBytes: 67108864, fields: fileFields })
    expect(Object.keys(body.definition.nodes[0].config)).toEqual(['url', 'format', 'maxBytes', 'fields'])
    expect(JSON.stringify(body)).not.toMatch(/excluded-|jdbc-private|jdbc-marker|file-marker/)
    expect(draft.httpSource.password).toBe('excluded-password')
    draft.sourceKind = 'FILE_SOURCE'
    expect(draftPayload(draft).definition.nodes[0].config.assetId).toBe('file-marker')
    expect(JSON.stringify(draftPayload(draft))).not.toContain('url')
  })

  it('clones HTTP fields and freezes the exact immutable operation body', () => {
    const draft = httpDraft()
    const payload = draftPayload(draft)
    const read = readDraft(payload)
    const body = immutableBody(payload)
    read.httpSource.fields[2].precision = 12
    draft.httpSource.fields[2].scale = 1
    expect(payload.definition.nodes[0].config.fields[2]).toEqual(fileFields[2])
    expect(body.definition.nodes[0].config.fields[2]).toEqual(fileFields[2])
    expect(Object.isFrozen(body.definition.nodes[0].config.fields[2])).toBe(true)
    expect(() => { body.definition.nodes[0].config.fields[2].scale = 6 }).toThrow(TypeError)
  })
})

describe('HTTP status retry draft contract', () => {
  const routes = [
    [1, 'JDBC_SINK', 'CSV'],
    [2, 'JDBC_SINK', 'CSV'],
    [2, 'FILE_SINK', 'CSV'],
    [2, 'FILE_SINK', 'JSON_ARRAY'],
    [2, 'FILE_SINK', 'NDJSON']
  ]
  function retryDraft(protocolVersion, sinkKind, format) {
    const draft = httpDraft()
    if (protocolVersion === 2) draft.chain = { enabled: true, steps: [emptyChainStep()] }
    draft.sinkKind = sinkKind
    draft.fileSink.format = format
    return draft
  }

  it.each(routes)('preserves absent retry in protocol %s with %s / %s', (protocolVersion, sinkKind, format) => {
    const payload = draftPayload(retryDraft(protocolVersion, sinkKind, format))
    expect(payload.definition.nodes[0].config).not.toHaveProperty('retry')
    expect(readDraft(payload).httpSource).not.toHaveProperty('retry')
    expect(draftPayload(readDraft(payload))).toEqual(payload)
  })

  it.each(routes.flatMap(route => [0, 1, 2, 3].map(maxRetries => [...route, maxRetries])))(
    'round-trips protocol %s with %s / %s and explicit retry %s',
    (protocolVersion, sinkKind, format, maxRetries) => {
      const draft = retryDraft(protocolVersion, sinkKind, format)
      draft.httpSource.retry = { policyId: 'http-status-retry-v1', maxRetries }
      const payload = draftPayload(draft)
      expect(canEditDefinition(payload.definition)).toBe(true)
      expect(payload.definition.nodes[0].config.retry).toEqual(draft.httpSource.retry)
      const restored = readDraft(payload)
      expect(restored.httpSource.retry).toEqual(draft.httpSource.retry)
      expect(draftPayload(restored)).toEqual(payload)
      expect(Object.keys(payload)).toEqual(['name', 'description', 'definition'])
      expect(payload).not.toHaveProperty('capabilityVersion')
      restored.httpSource.retry.maxRetries = (maxRetries + 1) % 4
      expect(payload.definition.nodes[0].config.retry.maxRetries).toBe(maxRetries)
      expect(draft.httpSource.retry.maxRetries).toBe(maxRetries)
    }
  )

  it.each([
    ['null', null], ['array', []], ['string', 'retry'], ['boolean', false], ['number', 0],
    ['empty object', {}], ['missing policy', { maxRetries: 0 }],
    ['missing count', { policyId: 'http-status-retry-v1' }],
    ['unknown policy', { policyId: 'http-status-retry-v2', maxRetries: 0 }],
    ['extra field', { policyId: 'http-status-retry-v1', maxRetries: 0, delayMs: 1 }],
    ...[-1, 4, 0.5, '0', true, null, Number.MAX_SAFE_INTEGER + 1].map(maxRetries => [
      `invalid count ${String(maxRetries)}`, { policyId: 'http-status-retry-v1', maxRetries }
    ])
  ])('keeps %s retry read-only and refuses serialization without changing it', (_label, retry) => {
    for (const protocolVersion of [1, 2]) {
      const draft = retryDraft(protocolVersion, 'JDBC_SINK', 'CSV')
      const definition = draftPayload(draft).definition
      definition.nodes[0].config.retry = cloneJson(retry)
      const original = cloneJson(definition)
      expect(canEditDefinition(definition)).toBe(false)
      expect(() => readDraft({ definition })).toThrow(TypeError)
      draft.httpSource.retry = retry
      expect(() => draftPayload(draft)).toThrow(TypeError)
      expect(definition).toEqual(original)
    }
  })

  it.each([1, 2])('rejects retry on non-HTTP protocol %s definitions and excludes inactive retry', protocolVersion => {
    const draft = retryDraft(protocolVersion, 'JDBC_SINK', 'CSV')
    draft.httpSource.retry = { policyId: 'http-status-retry-v1', maxRetries: 0 }
    for (const sourceKind of ['FILE_SOURCE', 'JDBC_SOURCE']) {
      draft.sourceKind = sourceKind
      const payload = draftPayload(draft)
      expect(payload.definition.nodes[0].config).not.toHaveProperty('retry')
      payload.definition.nodes[0].config.retry = cloneJson(draft.httpSource.retry)
      expect(canEditDefinition(payload.definition)).toBe(false)
      expect(() => readDraft(payload)).toThrow(TypeError)
    }
    draft.sourceKind = 'HTTP_SOURCE'
    expect(draftPayload(draft).definition.nodes[0].config.retry.maxRetries).toBe(0)
  })
})

describe('protocol-2 source definitions', () => {
  it.each(['JDBC_SOURCE', 'HTTP_SOURCE'])('round-trips %s without losing transform IDs or predicates', sourceKind => {
    const draft = chainDraft()
    draft.sourceKind = sourceKind
    draft.source = { dataSourceId: 19, schema: 'public', table: 'orders', whereCondition: 'id >= 2' }
    draft.httpSource = { url: 'https://export.example/orders', format: 'NDJSON', maxBytes: 4096, fields: cloneJson(fileFields) }
    const payload = draftPayload(draft)
    const expectedSource = sourceKind === 'JDBC_SOURCE'
      ? { dataSourceId: 19, schema: 'public', table: 'orders', whereCondition: 'id >= 2' }
      : draft.httpSource
    expect(payload.definition.nodes[0]).toEqual({ id: 'source', kind: sourceKind, config: expectedSource })
    expect(payload.definition.protocolVersion).toBe(2)
    expect(canEditDefinition(payload.definition)).toBe(true)
    payload.definition.nodes.reverse()
    const restored = readDraft(payload)
    expect(restored.sourceKind).toBe(sourceKind)
    expect(restored.chain).toEqual(draft.chain)
    expect(restored[sourceKind === 'JDBC_SOURCE' ? 'source' : 'httpSource']).toEqual(sourceKind === 'JDBC_SOURCE'
      ? { ...expectedSource, bindingMode: 'ID', dataSourceRef: '' } : expectedSource)
    expect(draftPayload(restored).definition.nodes.slice(1)).toEqual(draftPayload(draft).definition.nodes.slice(1))
    payload.definition.nodes.find(node => node.kind === sourceKind).config.future = 'not editable'
    expect(canEditDefinition(payload.definition)).toBe(false)
    expect(() => readDraft(payload)).toThrow(TypeError)
  })

  it('derives exact JDBC logical constraints without decimal rounding or temporal guesses', () => {
    const columns = [
      { columnName: 'id', dataType: -5, typeName: 'int8', columnSize: 19, nullable: false },
      { columnName: 'amount', dataType: 2, typeName: 'numeric', precision: 30, scale: 8, nullable: true },
      { columnName: 'label', dataType: 12, typeName: 'varchar', columnSize: 2000000, nullable: true },
      { columnName: 'at', dataType: 2014, typeName: 'timestamptz', columnSize: 35, decimalDigits: 6, nullable: false },
      { columnName: 'day', dataType: 91, typeName: 'date', nullable: true }
    ]
    expect(jdbcChainFields(columns, 'POSTGRESQL')).toEqual([
      { name: 'id', type: 'INT64', nullable: false },
      { name: 'amount', type: 'DECIMAL', nullable: true, precision: 30, scale: 8 },
      { name: 'label', type: 'STRING', nullable: true, maxLength: 1048576 },
      { name: 'at', type: 'INSTANT', nullable: false, fractionalSecondPrecision: 6 },
      { name: 'day', type: 'DATE', nullable: true }
    ])
    expect(columns[2].columnSize).toBe(2000000)
  })

  it.each([['TIME', 92, 12, 'TIME', 3], ['DATETIME', 93, 26, 'LOCAL_DATETIME', 6],
    ['TIMESTAMP', 93, 19, 'INSTANT', 0]])('uses MySQL %s display width for fractional seconds', (typeName, dataType, columnSize, type, digits) => {
    expect(jdbcChainFields([{ columnName: 'at', dataType, typeName, columnSize, decimalDigits: 0, nullable: false }], 'MYSQL'))
      .toEqual([{ name: 'at', type, nullable: false, fractionalSecondPrecision: digits }])
  })

  it('does not advertise unsupported or unsigned JDBC fields as safe chain inputs', () => {
    expect(jdbcChainFields([
      { columnName: 'u', dataType: -5, typeName: 'BIGINT UNSIGNED', columnSize: 20 },
      { columnName: 'bits', dataType: -7, typeName: 'BIT', columnSize: 8 },
      { columnName: 'document', dataType: 1111, typeName: 'jsonb' }
    ], 'POSTGRESQL')).toEqual([])
  })
})

describe('file-chain-v1 definition', () => {
  it.each([
    ['JDBC_SOURCE', 'CSV'], ['JDBC_SOURCE', 'JSON_ARRAY'],
    ['JDBC_SOURCE', 'NDJSON'],
    ['FILE_SOURCE', 'CSV'], ['FILE_SOURCE', 'JSON_ARRAY'],
    ['FILE_SOURCE', 'NDJSON'],
    ['HTTP_SOURCE', 'CSV'], ['HTTP_SOURCE', 'JSON_ARRAY'], ['HTTP_SOURCE', 'NDJSON']
  ])('round-trips %s to %s FILE_SINK without adding client paths', (sourceKind, format) => {
    const draft = chainDraft()
    draft.sourceKind = sourceKind
    if (sourceKind === 'JDBC_SOURCE') draft.source = { dataSourceId: 17, schema: 'app', table: 'orders', whereCondition: '' }
    draft.httpSource = { url: 'https://export.example/rows', format: 'NDJSON', maxBytes: 4096, maxPages: 2, fields: cloneJson(draft.fileSource.fields) }
    draft.sinkKind = 'FILE_SINK'
    draft.fileSink = { format, maxRows: 25, timeoutSeconds: 20, maxValueBytes: 2048, maxBytes: 8388608 }
    const payload = draftPayload(draft)
    const sink = payload.definition.nodes.find(node => node.kind === 'FILE_SINK')
    expect(payload.definition.protocolVersion).toBe(2)
    expect(payload.definition.nodes[0]).toEqual({
      id: 'source',
      kind: sourceKind,
      config: sourceKind === 'JDBC_SOURCE' ? draft.source : sourceKind === 'HTTP_SOURCE' ? draft.httpSource : draft.fileSource
    })
    expect(canEditDefinition(payload.definition)).toBe(true)
    expect(sink.config).toEqual(draft.fileSink)
    expect(JSON.stringify(payload)).not.toMatch(/(?:path|root|fileName|outputDirectory)/i)
    const loaded = readDraft(payload)
    expect(loaded.sourceKind).toBe(sourceKind)
    expect(loaded.sinkKind).toBe('FILE_SINK')
    expect(loaded.fileSink).toEqual(draft.fileSink)
    expect(draftPayload(loaded)).toEqual(payload)
  })

  it.each(['FILE_SOURCE', 'HTTP_SOURCE'])('rejects legacy chains and invalid %s output configuration', sourceKind => {
    const draft = chainDraft()
    draft.sinkKind = 'FILE_SINK'
    draft.sourceKind = sourceKind
    draft.httpSource = { url: 'https://export.example/rows', format: 'JSON_ARRAY', maxBytes: 4096, fields: cloneJson(draft.fileSource.fields) }
    const definition = draftPayload(draft).definition
    for (const [field, value] of [['format', 'AVRO'], ['format', 'toString'], ['format', ['CSV']], ['maxRows', 0], ['timeoutSeconds', 601], ['maxValueBytes', 1], ['maxBytes', 1], ['localPath', '/tmp/out.csv'], ['contentType', 'application/json'], ['filename', 'out.json']]) {
      const changed = cloneJson(definition)
      changed.nodes.find(node => node.kind === 'FILE_SINK').config[field] = value
      expect(canEditDefinition(changed)).toBe(false)
    }
    draft.chain.enabled = false
    expect(() => draftPayload(draft)).toThrow(TypeError)
  })

  it('accepts STRING and NUMBER on supported linear source and sink combinations', () => {
    const jdbcSource = { dataSourceId: 17, schema: 'app', table: 'orders', whereCondition: '' }
    const fileSink = { format: 'CSV', maxRows: 10000, timeoutSeconds: 300, maxValueBytes: 65536, maxBytes: 67108864 }
    const restrictedSteps = [
      { id: 'string_step', kind: 'STRING', config: { fields: [{ name: 'title', action: 'UPPER' }] } },
      { id: 'number_step', kind: 'NUMBER', config: { fields: [{ name: 'id', action: 'ADD', operand: '1', roundingMode: 'HALF_UP' }] } }
    ]

    for (const step of restrictedSteps) {
      const draft = chainDraft()
      draft.chain.steps = [step]
      const fileToJdbc = draftPayload(draft).definition
      expect(canEditDefinition(fileToJdbc)).toBe(true)

      const fileToFile = cloneJson(fileToJdbc)
      const fileOutput = fileToFile.nodes.find(node => node.id === 'sink')
      fileOutput.kind = 'FILE_SINK'
      fileOutput.config = cloneJson(fileSink)
      expect(canEditDefinition(fileToFile)).toBe(true)
      expect(draftPayload(readDraft({ ...draftPayload(draft), definition: fileToFile })).definition).toEqual(fileToFile)

      const jdbcToFile = cloneJson(fileToFile)
      const jdbcInput = jdbcToFile.nodes.find(node => node.id === 'source')
      jdbcInput.kind = 'JDBC_SOURCE'
      jdbcInput.config = cloneJson(jdbcSource)
      expect(canEditDefinition(jdbcToFile)).toBe(true)
      expect(draftPayload(readDraft({ ...draftPayload(draft), definition: jdbcToFile })).definition).toEqual(jdbcToFile)
    }
  })

  it('round-trips each supported transform in graph order without mutating the draft', () => {
    const draft = chainDraft()
    const payload = draftPayload(draft)
    const shuffled = cloneJson(payload)
    shuffled.definition.nodes.reverse()
    expect(canEditDefinition(payload.definition)).toBe(true)
    expect(payload.definition.protocolVersion).toBe(2)
    expect(payload.definition.nodes.map(node => node.kind)).toEqual([
      'FILE_SOURCE', 'MAP', 'FILTER', 'TYPE_CAST', 'NULL_POLICY', 'JDBC_SINK'
    ])
    expect(payload.definition.edges.map(edge => [edge.source, edge.target])).toEqual([
      ['source', 'map_first'], ['map_first', 'filter_second'], ['filter_second', 'cast_third'],
      ['cast_third', 'null_fourth'], ['null_fourth', 'sink']
    ])
    expect(readDraft(shuffled)).toEqual(draft)
    expect(draft.chain.steps[1].config.predicate).toEqual({ op: 'GT', field: 'copy_id', value: 10 })
  })

  it.each(['source', 'sink'])('saves an editable imported chain with a transform named %s', id => {
    const flow = draftPayload(chainDraft())
    const renamed = new Map([['source', 'file_input'], ['sink', 'jdbc_output'], ['map_first', id]])
    for (const node of flow.definition.nodes) node.id = renamed.get(node.id) || node.id
    for (const edge of flow.definition.edges) {
      edge.source = renamed.get(edge.source) || edge.source
      edge.target = renamed.get(edge.target) || edge.target
    }
    expect(canEditDefinition(flow.definition)).toBe(true)
    const draft = readDraft(flow)
    const saved = draftPayload(draft)
    expect(canEditDefinition(saved.definition)).toBe(true)
    expect(saved.definition.nodes[1]).toEqual(flow.definition.nodes[1])
    expect(readDraft(saved)).toEqual(draft)
  })

  it('avoids transform IDs when allocating source and sink IDs', () => {
    const draft = chainDraft()
    draft.chain.steps.forEach((step, index) => { step.id = ['source', 'source_', 'sink', 'sink_'][index] })
    const saved = draftPayload(draft)
    expect(saved.definition.nodes.map(node => node.id)).toEqual(['source__', 'source', 'source_', 'sink', 'sink_', 'sink__'])
    expect(canEditDefinition(saved.definition)).toBe(true)
    expect(readDraft(saved)).toEqual(draft)
    draft.chain.steps[1].id = 'source'
    expect(() => draftPayload(draft)).toThrow('Duplicate chain node')
  })

  it('keeps incomplete transform drafts editable and supplies a safe FILTER draft', () => {
    const draft = fileDraft()
    draft.chain = { enabled: true, steps: [emptyChainStep('FILTER')] }
    expect(canEditDefinition(draftPayload(draft).definition)).toBe(true)
    const definition = draftPayload(draft).definition
    delete definition.nodes[1].config.predicate
    expect(canEditDefinition(definition)).toBe(true)
    expect(readDraft({ definition }).chain.steps[0].config.predicate).toEqual({ op: 'IS_NOT_NULL', field: '' })
  })

  it('rejects empty chains, malformed topology and unsupported transform shapes', () => {
    expect(canEditDefinition({ protocolVersion: 2, nodes: [], edges: [] })).toBe(false)
    expect(() => draftPayload({ ...fileDraft(), chain: { enabled: true, steps: [] } })).toThrow(TypeError)
    const mutations = [
      definition => { definition.nodes[2].id = definition.nodes[1].id },
      definition => { definition.edges[0].target = 'sink' },
      definition => { definition.edges[1].target = 'source' },
      definition => { definition.edges.pop() },
      definition => { definition.nodes[2].config.predicate.future = true },
      definition => { definition.nodes[3].config.fields[0].type = 'UUID' },
      definition => { definition.nodes[4].config.fields[0].action = 'REPLACE' },
      definition => { definition.nodes[1].config.mappings[0].expression = 'id + 1' }
    ]
    for (const mutate of mutations) {
      const definition = draftPayload(chainDraft()).definition
      mutate(definition)
      expect(canEditDefinition(definition)).toBe(false)
      expect(() => readDraft({ definition })).toThrow(TypeError)
    }
  })

  it('creates bounded edge IDs for maximum-length user node IDs', () => {
    const draft = chainDraft()
    draft.chain.steps = [{ id: 'a'.repeat(128), kind: 'MAP', config: { mappings: [{ source: 'id', target: 'id' }] } }]
    const payload = draftPayload(draft)
    expect(payload.definition.edges.map(edge => edge.id)).toEqual(['edge_1', 'edge_2'])
    expect(payload.definition.edges.every(edge => edge.id.length <= 128)).toBe(true)
    expect(canEditDefinition(payload.definition)).toBe(true)
  })
})


describe('dedicated REJECT file topology', () => {
  function rejectDraft() {
    const draft = emptyDraft()
    draft.sourceKind = 'FILE_SOURCE'
    draft.fileSource = { assetId: '8c494b30-0c0f-8a72-aeca-8edfa007bd83', format: 'CSV', fields: [{ name: 'id', type: 'INT64', nullable: false }] }
    draft.sinkKind = 'FILE_SINK'
    draft.fileSink.format = 'NDJSON'
    draft.chain = { enabled: true, steps: [{ id: 'quality_guard', kind: 'ASSERT', config: {
      predicate: { op: 'IS_NOT_NULL', field: 'id' }, quality: parseEtlJson('{"action":"REJECT","maxFailures":9223372036854775807,"maxFailureRatioBps":0}')
    } }] }
    return draft
  }
  it('round-trips the exact three-node DSL with custom IDs and exact/zero thresholds without client budgets or capability', () => {
    const draft = rejectDraft()
    const payload = draftPayload(draft)
    payload.definition.nodes[0].id = 'read_orders'
    payload.definition.edges[0].source = 'read_orders'
    payload.definition.nodes[2].id = 'main_file'
    payload.definition.edges[1].target = 'main_file'
    expect(canEditDefinition(payload.definition)).toBe(true)
    const reloaded = draftPayload(readDraft(payload))
    expect(stringifyEtlJson(reloaded)).toBe(stringifyEtlJson(payload))
    expect(stringifyEtlJson(reloaded)).toContain('"maxFailures":9223372036854775807')
    expect(reloaded.definition.nodes[1].config.quality.maxFailureRatioBps).toBe(0)
    expect(reloaded).not.toHaveProperty('capabilityVersion')
    expect(reloaded.definition.nodes[1].config).not.toHaveProperty('reject')
  })
  it.each([
    ['HTTP source', draft => { draft.sourceKind = 'HTTP_SOURCE' }],
    ['JDBC source', draft => { draft.sourceKind = 'JDBC_SOURCE' }],
    ['JDBC sink without a target table', draft => { draft.sinkKind = 'JDBC_SINK' }],
    ['CSV sink', draft => { draft.fileSink.format = 'CSV' }],
    ['JSON_ARRAY sink', draft => { draft.fileSink.format = 'JSON_ARRAY' }],
    ['extra MAP', draft => { draft.chain.steps.push(emptyChainStep('MAP', 2)) }],
    ['extra ASSERT', draft => { draft.chain.steps.push(emptyChainStep('ASSERT', 2)) }],
    ['FILTER policy', draft => { draft.chain.steps[0].kind = 'FILTER' }]
  ])('blocks %s and preserves the existing REJECT policy', (_name, mutate) => {
    const draft = rejectDraft()
    const original = stringifyEtlJson(draft.chain.steps[0].config.quality)
    mutate(draft)
    expect(() => draftPayload(draft)).toThrow(TypeError)
    expect(stringifyEtlJson(draft.chain.steps[0].config.quality)).toBe(original)
  })
  function jdbcRejectDraft() {
    const draft = rejectDraft()
    draft.sinkKind = 'JDBC_SINK'
    Object.assign(draft.sink, { dataSourceId: 8, schema: 'public', table: 'accepted_rows', writeMode: 'INSERT' })
    return draft
  }
  it('JDBC REJECT round-trips a single file assertion, custom IDs and exact limits without client capabilities', () => {
    const draft = jdbcRejectDraft()
    expect(rejectTopologyAllowed(draft)).toBe(true)
    const payload = draftPayload(draft)
    expect(payload.definition.protocolVersion).toBe(2)
    expect(payload.definition.nodes.map(node => node.kind)).toEqual(['FILE_SOURCE', 'ASSERT', 'JDBC_SINK'])
    const { nodes, edges } = payload.definition
    nodes[2].id = edges[1].target = 'accepted'
    edges[0].id = 'custom_edge'
    expect(nodes[2].config).toMatchObject({ dataSourceId: 8, table: 'accepted_rows', writeMode: 'INSERT' })
    expect(canEditDefinition(payload.definition)).toBe(true)
    const reloaded = draftPayload(readDraft(payload))
    expect(stringifyEtlJson(reloaded)).toBe(stringifyEtlJson(payload))
    expect(stringifyEtlJson(reloaded)).toContain('"maxFailures":9223372036854775807')
    expect(reloaded.definition.nodes[1].config.quality.maxFailureRatioBps).toBe(0)
    expect(stringifyEtlJson(reloaded)).not.toContain('capability')
  })
  it.each([
    ['JDBC QUERY', draft => { draft.sourceKind = 'JDBC_SOURCE'; draft.source.sourceMode = 'QUERY'; draft.source.querySql = 'SELECT id FROM orders'; draft.parameters = [] }],
    ['HTTP', draft => { draft.sourceKind = 'HTTP_SOURCE' }],
    ['UPSERT', draft => { draft.sink.writeMode = 'UPSERT' }],
    ['DELETE_MARKED', draft => { draft.sink.writeMode = 'DELETE_MARKED' }],
    ['missing table', draft => { draft.sink.table = '   ' }],
    ['extra MAP', draft => { draft.chain.steps.push(emptyChainStep('MAP', 2)) }],
    ['extra ASSERT', draft => { draft.chain.steps.push(emptyChainStep('ASSERT', 2)) }]
  ])('JDBC REJECT refuses %s without silently downgrading its policy', (_label, mutate) => {
    const draft = jdbcRejectDraft()
    mutate(draft)
    expect(rejectTopologyAllowed(draft)).toBe(false)
    expect(() => draftPayload(draft)).toThrow(TypeError)
    expect(draft.chain.steps[0].config.quality.action).toBe('REJECT')
  })
  it('JDBC REJECT cannot enter a route DAG by import or serialization; a WARN graph remains valid', () => {
    const draft = jdbcRejectDraft()
    draft.chain.steps[0].config.quality = { action: 'WARN' }
    draft.dag = { enabled: true, definition: createWorkflowDagDefinition(draft) }
    expect(canEditDefinition(draft.dag.definition)).toBe(true)
    expect(draftPayload(draft).definition).toEqual(draft.dag.definition)
    draft.dag.definition.nodes[1].config.quality.action = 'REJECT'
    expect(canEditDefinition(draft.dag.definition)).toBe(false)
    expect(() => readDraft({ definition: draft.dag.definition })).toThrow(TypeError)
    expect(() => draftPayload(draft)).toThrow(TypeError)
  })
  it('JDBC REJECT refuses malformed history instead of inventing a target or a predicate', () => {
    const payload = draftPayload(jdbcRejectDraft())
    for (const mutate of [
      nodes => { nodes[2].config.writeMode = 'UPSERT' },
      nodes => { nodes[2].config.table = '' },
      nodes => { delete nodes[1].config.predicate },
      nodes => { nodes[1].config.quality.targetTable = 'custom_target' },
      nodes => { nodes[0].config.sourceMode = 'QUERY' }
    ]) {
      const copy = cloneJson(payload)
      mutate(copy.definition.nodes)
      expect(canEditDefinition(copy.definition)).toBe(false)
      expect(() => readDraft(copy)).toThrow(TypeError)
    }
  })
  it('keeps malformed, null and future REJECT history read-only instead of repairing it', () => {
    const valid = draftPayload(rejectDraft())
    for (const policy of [null, { action: 'FUTURE_REJECT' }, { action: 'REJECT', extra: true }, { action: 'REJECT', maxFailures: '0' }]) {
      const copy = cloneJson(valid)
      copy.definition.nodes[1].config.quality = policy
      expect(canEditDefinition(copy.definition)).toBe(false)
      expect(() => readDraft(copy)).toThrow(TypeError)
      expect(copy.definition.nodes[1].config.quality).toEqual(policy)
    }
  })
  it('accepts a genuine zero limit rather than treating it as disabled', () => {
    const draft = rejectDraft()
    draft.chain.steps[0].config.quality = { action: 'REJECT', maxFailures: 0, maxFailureRatioBps: 0 }
    expect(draftPayload(readDraft(draftPayload(draft))).definition.nodes[1].config.quality).toEqual(draft.chain.steps[0].config.quality)
  })
})
describe('environment data-source references', () => {
  it('round-trips REF-only legacy definitions without serializing a local id', () => {
    const draft = emptyDraft()
    draft.name = 'env bound'
    Object.assign(draft.source, { bindingMode: 'REF', dataSourceId: 12, dataSourceRef: ' prod-main ', schema: 'public', table: 'orders' })
    Object.assign(draft.sink, { bindingMode: 'REF', dataSourceId: 13, dataSourceRef: 'prod-target', schema: 'archive', table: 'orders_copy' })
    const payload = draftPayload(draft)
    expect(payload.definition.nodes[0].config).toEqual({ dataSourceRef: 'prod-main', schema: 'public', table: 'orders', whereCondition: '' })
    expect(payload.definition.nodes[0].config).not.toHaveProperty('dataSourceId')
    expect(payload.definition.nodes[2].config).toEqual({ dataSourceRef: 'prod-target', schema: 'archive', table: 'orders_copy',
      writeMode: 'INSERT', batchSize: 200, maxRows: 10000, timeoutSeconds: 300, maxValueBytes: 65536 })
    expect(payload.definition.nodes[2].config).not.toHaveProperty('dataSourceId')
    expect(canEditDefinition(payload.definition)).toBe(true)
    const restored = readDraft(payload)
    expect(restored.source.bindingMode).toBe('REF')
    expect(restored.source.dataSourceId).toBeNull()
    expect(restored.source.dataSourceRef).toBe('prod-main')
    expect(restored.sink.bindingMode).toBe('REF')
    expect(restored.sink.dataSourceRef).toBe('prod-target')
    expect(draftPayload(restored)).toEqual(payload)
    expect(JSON.stringify(payload)).not.toContain('dataSourceId')
  })

  it('keeps an old id-only definition byte-identical through a read/write round trip', () => {
    const draft = emptyDraft()
    draft.source.dataSourceId = 7
    const original = draftPayload(draft)
    expect(JSON.stringify(original.definition.nodes[0].config)).toBe('{"dataSourceId":7,"schema":"","table":"","whereCondition":""}')
    expect(JSON.stringify(original.definition.nodes[2].config)).not.toContain('dataSourceRef')
    const restored = readDraft(original)
    expect(restored.source.bindingMode).toBe('ID')
    expect(restored.source.dataSourceRef).toBe('')
    expect(stringifyEtlJson(draftPayload(restored))).toBe(stringifyEtlJson(original))
  })

  it('never emits both binding keys even when the inactive value is still set', () => {
    const draft = emptyDraft()
    Object.assign(draft.source, { bindingMode: 'ID', dataSourceId: 7, dataSourceRef: 'stale-name' })
    Object.assign(draft.sink, { bindingMode: 'REF', dataSourceId: 9, dataSourceRef: 'prod-target' })
    const payload = draftPayload(draft)
    expect(payload.definition.nodes[0].config.dataSourceId).toBe(7)
    expect(payload.definition.nodes[0].config).not.toHaveProperty('dataSourceRef')
    expect(payload.definition.nodes[2].config.dataSourceRef).toBe('prod-target')
    expect(payload.definition.nodes[2].config).not.toHaveProperty('dataSourceId')
  })

  it('rejects id and ref together and unknown ref shapes while keeping incomplete drafts saveable', () => {
    const definition = draftPayload(emptyDraft()).definition
    definition.nodes[0].config = { dataSourceId: 7, dataSourceRef: 'prod-main', schema: 'public', table: 'orders' }
    expect(canEditDefinition(definition)).toBe(false)
    expect(() => readDraft({ definition })).toThrow(TypeError)
    for (const ref of [null, 7, '   ', 'a'.repeat(129), `prod${String.fromCharCode(0)}main`]) {
      definition.nodes[0].config = { dataSourceRef: ref, schema: 'public', table: 'orders' }
      expect(canEditDefinition(definition)).toBe(false)
    }
    definition.nodes[0].config = { dataSourceRef: '', schema: '', table: '' }
    expect(canEditDefinition(definition)).toBe(true)
    definition.nodes[0].config = { dataSourceRef: 'a'.repeat(128), schema: '', table: '' }
    expect(canEditDefinition(definition)).toBe(true)
    expect(draftPayload(readDraft({ definition })).definition.nodes[0].config.dataSourceRef).toBe('a'.repeat(128))
  })

  it('applies the one-key rule to protocol-2 chains and file DAGs', () => {
    const draft = chainDraft()
    Object.assign(draft.sink, { bindingMode: 'REF', dataSourceRef: 'prod-target' })
    const payload = draftPayload(draft)
    const sinkConfig = payload.definition.nodes.find(node => node.kind === 'JDBC_SINK').config
    expect(sinkConfig.dataSourceRef).toBe('prod-target')
    expect(sinkConfig).not.toHaveProperty('dataSourceId')
    expect(canEditDefinition(payload.definition)).toBe(true)

    const dagDraft = fileDraft()
    const dagSink = { ...dagDraft.sink, bindingMode: 'REF', dataSourceRef: 'prod-target' }
    dagDraft.dag = { enabled: true, definition: createFileDagDefinition(dagDraft.fileSource, dagSink) }
    const dagSinkConfig = draftPayload(dagDraft).definition.nodes.find(node => node.kind === 'JDBC_SINK').config
    expect(dagSinkConfig.dataSourceRef).toBe('prod-target')
    expect(dagSinkConfig).not.toHaveProperty('dataSourceId')
  })
})
// EXP-11D: two to four JDBC sinks are a file DAG of their own (no operational kind needed).
describe('multi-sink file DAG definitions', () => {
  const fileSource = { assetId: '8c494b30-0c0f-8a72-aeca-8edfa007bd83', format: 'CSV', fields: [{ name: 'id', type: 'INT64', nullable: false }] }
  const sinkConfig = { ...emptyDraft().sink, dataSourceId: 3, schema: 'public', table: 'rows' }
  const withSinks = count => {
    const definition = createFileDagDefinition(fileSource, sinkConfig)
    definition.nodes.find(node => node.id === 'read_b').config.assetId = '9d595c41-1d1f-8b83-bfdb-9feb018ce94a'
    for (let index = 2; index <= count; index++) {
      definition.nodes.push({ id: `sink_${index}`, kind: 'JDBC_SINK', config: { ...cloneJson(definition.nodes.find(node => node.id === 'sink').config), table: `rows_${index}` } })
      definition.edges.push({ id: `merge_to_sink_${index}`, source: 'merge', sourcePort: 'out', target: `sink_${index}`, targetPort: 'in' })
    }
    return definition
  }
  it('recognizes and orders a two-sink graph without requiring UNION_ALL or any other merge', () => {
    const two = withSinks(2)
    expect(isFileDagDefinition(two)).toBe(true)
    expect(fileDagOrder(two)).not.toBeNull()
    // A v6 graph needs no merge node: read_a -> project -> both sinks (4 nodes, 3 edges).
    const direct = cloneJson(two)
    direct.nodes = [
      cloneJson(two.nodes[0]),
      { id: 'project', kind: 'MAP', config: { mappings: [{ source: 'id', target: 'id' }] } },
      cloneJson(two.nodes[3]),
      cloneJson(two.nodes[4])
    ]
    direct.edges = [
      { id: 'a', source: 'read_a', sourcePort: 'out', target: 'project', targetPort: 'in' },
      { id: 'b', source: 'project', sourcePort: 'out', target: 'sink', targetPort: 'in' },
      { id: 'c', source: 'project', sourcePort: 'out', target: 'sink_2', targetPort: 'in' }
    ]
    expect(isFileDagDefinition(direct)).toBe(true)
    expect(fileDagOrder(direct)).not.toBeNull()
  })
  it('rejects five sinks, a second database, a duplicated table and any SUBFLOW node', () => {
    expect(fileDagOrder(withSinks(5))).toBeNull()
    const crossDatabase = withSinks(2)
    crossDatabase.nodes.find(node => node.id === 'sink_2').config.dataSourceId = 4
    expect(fileDagOrder(crossDatabase)).toBeNull()
    const sameTable = withSinks(2)
    sameTable.nodes.find(node => node.id === 'sink_2').config.table = 'rows'
    expect(fileDagOrder(sameTable)).toBeNull()
    const subflow = withSinks(2)
    subflow.nodes.push({ id: 'sub', kind: 'SUBFLOW', config: emptyFileDagConfig('SUBFLOW') })
    subflow.edges[subflow.edges.length - 1].target = 'sub'
    subflow.edges.push({ id: 'sub_to_sink_2', source: 'sub', sourcePort: 'out', target: 'sink_2', targetPort: 'in' })
    expect(fileDagOrder(subflow)).toBeNull()
  })
  it('keeps the single-sink regression: one sink is still an ordinary file DAG', () => {
    const single = createFileDagDefinition(fileSource, sinkConfig)
    expect(isFileDagDefinition(single)).toBe(true)
    expect(fileDagOrder(single)).not.toBeNull()
    expect(canEditDefinition(single)).toBe(true)
  })
})

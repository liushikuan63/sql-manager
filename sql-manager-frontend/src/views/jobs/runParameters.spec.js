import { describe, expect, it } from 'vitest'
import { canEditDefinition, cloneJson, draftPayload, emptyDraft, readDraft, requiresRunParameters,
  runParameterSchemaError, runParameterSensitive, validateRunParameters } from './flowDefinition'
import { parseEtlJson } from '@/utils/etlJson'

const fileFields = [{ name: 'id', type: 'INT64', nullable: false }]

const fileDraft = () => {
  const draft = emptyDraft()
  draft.sourceKind = 'FILE_SOURCE'
  draft.fileSource = { assetId: '01234567-89ab-8cde-8fab-0123456789ab', format: 'CSV', fields: cloneJson(fileFields) }
  return draft
}

const chainDraft = () => {
  const draft = fileDraft()
  draft.name = 'parameter chain'
  draft.description = 'file to jdbc'
  draft.chain = { enabled: true, steps: [
    { id: 'map_first', kind: 'MAP', config: { mappings: [{ source: 'id', target: 'copy_id' }] } }
  ] }
  draft.sink.dataSourceId = 17
  draft.sink.schema = 'app'
  draft.sink.table = 'orders'
  draft.sink.batchSize = 200
  draft.sink.maxRows = 1000
  draft.sink.timeoutSeconds = 60
  draft.sink.maxValueBytes = 65536
  return draft
}

const legacyDraft = () => {
  const draft = emptyDraft()
  draft.name = 'legacy parameter flow'
  draft.description = ''
  draft.source.dataSourceId = 3
  draft.source.schema = 'app'
  draft.source.table = 'source_orders'
  draft.source.whereCondition = ''
  draft.sink.dataSourceId = 4
  draft.sink.schema = 'app'
  draft.sink.table = 'target_orders'
  draft.sink.batchSize = 200
  draft.sink.maxRows = 1000
  draft.sink.timeoutSeconds = 60
  draft.sink.maxValueBytes = 65536
  draft.mappings = [{ source: 'id', target: 'id' }]
  return draft
}

const schema = [
  { name: 'cutoff', type: 'STRING', required: true, maxLength: 64 },
  { name: 'batch', type: 'INT64', required: false, default: '500', min: '1', max: '5000' },
  { name: 'ratio', type: 'DECIMAL', required: false, default: '0.0000', precision: 9, scale: 4 },
  { name: 'dryRun', type: 'BOOLEAN', required: false, default: false },
  { name: 'note', type: 'STRING', required: false, nullable: true }
]

describe('run parameter declaration shape', () => {
  it('accepts parameters in all three editable definition shapes', () => {
    const declaration = [{ name: 'batch', type: 'INT64' }]
    const legacy = { protocolVersion: 1, nodes: [
      { id: 'source', kind: 'JDBC_SOURCE', config: {} },
      { id: 'mapping', kind: 'MAP', config: { mappings: [] } },
      { id: 'sink', kind: 'JDBC_SINK', config: {} }
    ], edges: [], parameters: declaration }
    expect(canEditDefinition(legacy)).toBe(true)

    // The chain and DAG shapes reject these minimal configs for their own topology/config reasons;
    // what must never happen is an ETL_UNKNOWN_FIELD-style rejection caused by `parameters`.
    const chain = { protocolVersion: 2, nodes: [
      { id: 'source', kind: 'FILE_SOURCE', config: {} },
      { id: 'sink', kind: 'JDBC_SINK', config: {} }
    ], edges: [], parameters: declaration }
    expect(canEditDefinition(chain)).toBe(canEditDefinition({ ...chain, parameters: undefined }))

    const dag = { protocolVersion: 2, nodes: [
      { id: 'a', kind: 'FILE_SOURCE', config: {} },
      { id: 'b', kind: 'UNION_ALL', config: {} },
      { id: 'c', kind: 'FILE_SOURCE', config: {} },
      { id: 'd', kind: 'JDBC_SINK', config: {} }
    ], edges: [], parameters: declaration }
    expect(canEditDefinition(dag)).toBe(canEditDefinition({ ...dag, parameters: undefined }))
  })

  it('still rejects any other unknown definition key', () => {
    const definition = { protocolVersion: 1, nodes: [], edges: [], surprise: [] }
    expect(canEditDefinition(definition)).toBe(false)
  })

  it('reports whether a version needs the run dialog', () => {
    expect(requiresRunParameters({ parameters: schema })).toBe(true)
    expect(requiresRunParameters({ parameters: [] })).toBe(false)
    expect(requiresRunParameters({})).toBe(false)
    expect(requiresRunParameters(undefined)).toBe(false)
  })
})

describe('run parameter round trip', () => {
  it('preserves the declaration through a legacy draft', () => {
    const draft = legacyDraft()
    draft.parameters = cloneJson(schema)
    const payload = draftPayload(draft)
    expect(payload.definition.parameters).toEqual(schema)
    expect(readDraft(payload).parameters).toEqual(schema)
  })

  it('preserves the declaration through a chain draft', () => {
    const draft = chainDraft()
    draft.parameters = cloneJson(schema)
    const payload = draftPayload(draft)
    expect(payload.definition.parameters).toEqual(schema)
    expect(readDraft(payload).parameters).toEqual(schema)
  })

  it('omits parameters entirely when the draft has none', () => {
    const payload = draftPayload(chainDraft())
    expect(Object.prototype.hasOwnProperty.call(payload.definition, 'parameters')).toBe(false)
    expect(readDraft(payload).parameters).toBeNull()
  })
})

describe('run parameter schema validation', () => {
  it('accepts the reference schema', () => {
    expect(runParameterSchemaError({ parameters: schema })).toBeNull()
  })

  it('rejects duplicate, sensitive and malformed declarations', () => {
    expect(runParameterSchemaError({ parameters: [{ name: 'a', type: 'STRING' }, { name: 'a', type: 'INT64' }] }))
      .toBe('ETL_PARAMETER_DUPLICATE')
    expect(runParameterSchemaError({ parameters: [{ name: 'apiKey', type: 'STRING' }] }))
      .toBe('ETL_PARAMETER_SENSITIVE')
    expect(runParameterSchemaError({ parameters: [{ name: 'a', type: 'DATE' }] })).toBe('ETL_PARAMETER_SCHEMA')
    expect(runParameterSchemaError({ parameters: [{ name: 'a', type: 'INT64', maxLength: 4 }] }))
      .toBe('ETL_PARAMETER_SCHEMA')
    expect(runParameterSchemaError({ parameters: [{ name: '1bad', type: 'STRING' }] })).toBe('ETL_PARAMETER_SCHEMA')
    expect(runParameterSchemaError({ parameters: [{ name: 'a', type: 'DECIMAL', precision: 2, scale: 5 }] }))
      .toBe('ETL_PARAMETER_SCHEMA')
    expect(runParameterSchemaError({ parameters: {} })).toBe('ETL_PARAMETER_SCHEMA')
  })

  it('normalises sensitive names the way the server does', () => {
    for (const name of ['password', 'API_KEY', 'jdbc-url', 'clientSecret', 'token']) {
      expect(runParameterSensitive(name)).toBe(true)
    }
    expect(runParameterSensitive('batch')).toBe(false)
    expect(runParameterSensitive('dryRun')).toBe(false)
  })
})

describe('run parameter value resolution', () => {
  it('applies the default when the operator supplied nothing', () => {
    const result = validateRunParameters(schema, { cutoff: '2026-01-01' })
    expect(result.ok).toBe(true)
    expect(result.values.batch).toBe('500')
    expect(result.values.ratio).toBe('0.0000')
    expect(result.values.dryRun).toBe(false)
    // A non-required parameter with no default and no override is absent, not null.
    expect(Object.prototype.hasOwnProperty.call(result.values, 'note')).toBe(false)
  })

  it('lets an explicit override win over the declared default', () => {
    const result = validateRunParameters(schema, { cutoff: 'x', batch: '900' })
    expect(result.values.batch).toBe('900')
  })

  it('keeps zero, false, empty string and nullable null as real values', () => {
    // `batch` deliberately declares no min here: an exact 0 must survive as a value, not as "absent".
    const unconstrained = [
      { name: 'cutoff', type: 'STRING', required: true },
      { name: 'batch', type: 'INT64', required: true },
      { name: 'ratio', type: 'DECIMAL', required: true, precision: 9, scale: 4 },
      { name: 'dryRun', type: 'BOOLEAN', required: true },
      { name: 'note', type: 'STRING', nullable: true }
    ]
    const result = validateRunParameters(unconstrained, { cutoff: '', batch: '0', ratio: '0', dryRun: false, note: null })
    expect(result.ok).toBe(true)
    expect(result.values.cutoff).toBe('')
    expect(result.values.batch).toBe('0')
    expect(result.values.dryRun).toBe(false)
    expect(result.values.note).toBeNull()
    expect(result.values.ratio).toBe('0')
  })

  it('preserves INT64 and DECIMAL exactly as submitted text', () => {
    const exact = [
      { name: 'big', type: 'INT64', required: true },
      { name: 'money', type: 'DECIMAL', required: true, precision: 38, scale: 4 }
    ]
    const result = validateRunParameters(exact, {
      big: '9223372036854775807',
      money: '12345678901234567890123456789012.1234'
    })
    expect(result.ok).toBe(true)
    expect(result.values.big).toBe('9223372036854775807')
    expect(typeof result.values.big).toBe('string')
    expect(result.values.money).toBe('12345678901234567890123456789012.1234')
    // A value that a double would silently round is preserved verbatim.
    expect(validateRunParameters([{ name: 'd', type: 'DECIMAL', precision: 20, scale: 4 }],
      { d: '0.1000' }).values.d).toBe('0.1000')
  })

  it('rejects unknown, missing, mistyped and out-of-range values', () => {
    const codes = (schemaValue, overrides) => validateRunParameters(schemaValue, overrides).errors.map(error => error.code)
    expect(codes(schema, { cutoff: 'x', other: '1' })).toContain('ETL_PARAMETER_UNKNOWN')
    expect(codes(schema, {})).toContain('ETL_PARAMETER_REQUIRED')
    expect(codes(schema, { cutoff: 'x', batch: 500 })).toContain('ETL_PARAMETER_TYPE')
    expect(codes(schema, { cutoff: 'x', dryRun: 'true' })).toContain('ETL_PARAMETER_TYPE')
    expect(codes(schema, { cutoff: 'x', batch: '1.0' })).toContain('ETL_PARAMETER_TYPE')
    expect(codes(schema, { cutoff: 'x', batch: '0' })).toContain('ETL_PARAMETER_RANGE')
    expect(codes(schema, { cutoff: 'x', batch: '5001' })).toContain('ETL_PARAMETER_RANGE')
    expect(codes(schema, { cutoff: 'x', ratio: '1.23456' })).toContain('ETL_PARAMETER_RANGE')
    expect(codes([{ name: 'big', type: 'INT64', required: true }], { big: '9223372036854775808' }))
      .toContain('ETL_PARAMETER_RANGE')
    expect(codes([{ name: 's', type: 'STRING', required: true, maxLength: 3 }], { s: 'abcd' }))
      .toContain('ETL_PARAMETER_RANGE')
    // null requires an explicit nullable declaration.
    expect(codes([{ name: 's', type: 'STRING', required: true }], { s: null })).toContain('ETL_PARAMETER_TYPE')
  })

  it('rejects a declaration defect before resolving any value', () => {
    const result = validateRunParameters([{ name: 'a', type: 'STRING' }, { name: 'a', type: 'INT64' }], { a: 'x' })
    expect(result.ok).toBe(false)
    expect(result.errors[0].code).toBe('ETL_PARAMETER_DUPLICATE')
    expect(result.values).toEqual({})
  })

  it('accepts an exact-zero default parsed from JSON without a float', () => {
    const declaration = parseEtlJson('[{"name":"limit","type":"INT64","default":"9223372036854775807"}]')
    expect(validateRunParameters(declaration, {}).values.limit).toBe('9223372036854775807')
  })
})

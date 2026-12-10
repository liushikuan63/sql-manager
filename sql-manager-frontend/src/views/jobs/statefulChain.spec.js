import { describe, expect, it } from 'vitest'
import { availableChainStepKinds, canEditDefinition, chainFieldsAfter, cloneJson, draftPayload, emptyChainStep, emptyDraft, readDraft, validDedupConfig, validGroupByConfig, validSortConfig } from './flowDefinition'
import zh from '@/i18n/locales/zh-CN'
import en from '@/i18n/locales/en-US'
import { stringifyEtlJson } from '@/utils/etlJson'

const fields = [
  { name: 'id', type: 'INT64', nullable: false },
  { name: 'amount', type: 'DECIMAL', nullable: true, precision: 20, scale: 4 },
  { name: 'title', type: 'STRING', nullable: true, maxLength: 256 },
  { name: 'content', type: 'BINARY', nullable: true, maxLength: 4096 },
  { name: 'day', type: 'DATE', nullable: true }
]

const statefulDraft = (kind, config, extra = {}) => {
  const draft = emptyDraft()
  draft.name = 'stateful chain'
  draft.sourceKind = 'FILE_SOURCE'
  draft.fileSource = { assetId: '01234567-89ab-8cde-8fab-0123456789ab', format: 'CSV', fields: cloneJson(fields) }
  draft.sink.dataSourceId = 17
  draft.sink.schema = 'archive'
  draft.sink.table = 'imported'
  draft.chain = { enabled: true, steps: [{ id: 'stateful_step', kind, config }] }
  return Object.assign(draft, extra)
}

const sortConfig = (overrides = {}) => ({
  keys: [{ field: 'id', direction: 'ASC', nulls: 'LAST' }], maxRows: 10000, maxBufferBytes: 8388608, ...overrides
})
const dedupConfig = (overrides = {}) => ({ keys: ['id'], keep: 'FIRST', maxRows: 10000, maxBufferBytes: 8388608, ...overrides })
const groupByConfig = (overrides = {}) => ({
  groupBy: ['title'], aggregates: [{ name: 'row_count', function: 'COUNT' }], maxGroups: 10000, maxStateBytes: 8388608, ...overrides
})

describe('stateful operator availability', () => {
  it('exposes SORT/DEDUP/GROUP_BY only for the JDBC sink', () => {
    for (const sourceKind of ['FILE_SOURCE', 'HTTP_SOURCE', 'JDBC_SOURCE']) {
      expect(availableChainStepKinds(sourceKind, 'JDBC_SINK')).toEqual(expect.arrayContaining(['SORT', 'DEDUP', 'GROUP_BY']))
      expect(availableChainStepKinds(sourceKind, 'FILE_SINK')).not.toEqual(expect.arrayContaining(['SORT', 'DEDUP', 'GROUP_BY']))
    }
    expect(availableChainStepKinds('JDBC_SOURCE', 'JDBC_SINK')).toEqual(expect.arrayContaining(['MAP', 'FILTER', 'TYPE_CAST', 'NULL_POLICY', 'STRING', 'NUMBER', 'TEXT', 'DATE', 'ASSERT']))
  })

  it('keeps the FILE/HTTP/JDBC source to JDBC sink chain available', () => {
    for (const sourceKind of ['FILE_SOURCE', 'HTTP_SOURCE', 'JDBC_SOURCE']) {
      expect(availableChainStepKinds(sourceKind, 'JDBC_SINK')).toContain('MAP')
      expect(availableChainStepKinds(sourceKind, 'FILE_SINK')).toContain('MAP')
    }
  })

  it('keeps a FILE_SINK graph with a stateful node read-only', () => {
    const payload = draftPayload(statefulDraft('SORT', sortConfig()))
    expect(canEditDefinition(payload.definition)).toBe(true)
    const fileSink = cloneJson(payload.definition)
    const sink = fileSink.nodes.find(node => node.id === 'sink')
    sink.kind = 'FILE_SINK'
    sink.config = { format: 'CSV', maxRows: 10000, timeoutSeconds: 300, maxValueBytes: 65536, maxBytes: 67108864 }
    expect(canEditDefinition(fileSink)).toBe(false)
    expect(() => readDraft({ definition: fileSink })).toThrow(TypeError)
  })

  it('rejects a FILE_SINK draft that carries a stateful step', () => {
    const draft = statefulDraft('SORT', sortConfig())
    draft.sinkKind = 'FILE_SINK'
    draft.fileSink = { format: 'CSV', maxRows: 10000, timeoutSeconds: 300, maxValueBytes: 65536, maxBytes: 67108864 }
    expect(() => draftPayload(draft)).toThrow(TypeError)
  })

  it('accepts a JDBC source chain, whose fields are server metadata and never client-supplied', () => {
    const draft = statefulDraft('GROUP_BY', groupByConfig({ aggregates: [{ name: 'cnt', function: 'COUNT' }] }))
    draft.sourceKind = 'JDBC_SOURCE'
    draft.source = { dataSourceId: 9, schema: 'app', table: 'orders', whereCondition: '' }
    const payload = draftPayload(draft)
    expect(payload.definition.nodes[1]).toEqual({ id: 'stateful_step', kind: 'GROUP_BY', config: draft.chain.steps[0].config })
    expect(JSON.stringify(payload)).not.toContain('fields')
    expect(canEditDefinition(payload.definition)).toBe(true)
    expect(draftPayload(readDraft(payload))).toEqual(payload)
  })

  it('reads a saved stateful definition back as editable steps', () => {
    for (const [kind, config] of [['SORT', sortConfig()], ['DEDUP', dedupConfig()], ['GROUP_BY', groupByConfig()]]) {
      const draft = statefulDraft(kind, config)
      const payload = draftPayload(draft)
      expect(canEditDefinition(payload.definition)).toBe(true)
      const restored = readDraft(payload)
      expect(restored.chain.steps.map(step => step.kind)).toEqual([kind])
      expect(stringifyEtlJson(draftPayload(restored))).toBe(stringifyEtlJson(payload))
    }
  })
})

describe('empty stateful drafts', () => {
  it('provides legal minimal drafts for each kind', () => {
    expect(emptyChainStep('SORT', 1)).toEqual({ id: 'step_1', kind: 'SORT',
      config: { keys: [{ field: '', direction: 'ASC', nulls: 'LAST' }], maxRows: 10000, maxBufferBytes: 8388608 } })
    expect(emptyChainStep('DEDUP', 2)).toEqual({ id: 'step_2', kind: 'DEDUP',
      config: { keys: [''], keep: 'FIRST', maxRows: 10000, maxBufferBytes: 8388608 } })
    expect(emptyChainStep('GROUP_BY', 3)).toEqual({ id: 'step_3', kind: 'GROUP_BY',
      config: { groupBy: [], aggregates: [{ name: 'row_count', function: 'COUNT' }], maxGroups: 10000, maxStateBytes: 8388608 } })
  })

  it('blocks serialization until the empty key is bound to a real field', () => {
    for (const kind of ['SORT', 'DEDUP']) {
      const draft = statefulDraft(kind, emptyChainStep(kind).config)
      expect(() => draftPayload(draft)).toThrow(TypeError)
    }
    // A global aggregate needs no grouping field, so the empty draft is already saveable.
    const groupDraft = statefulDraft('GROUP_BY', emptyChainStep('GROUP_BY').config)
    expect(canEditDefinition(draftPayload(groupDraft).definition)).toBe(true)
  })
})

describe('SORT config validation', () => {
  it.each([
    ['single key', { keys: [{ field: 'id', direction: 'ASC', nulls: 'LAST' }] }],
    ['eight keys', { keys: fields.slice(0, 8).map(field => ({ field: field.name, direction: 'DESC', nulls: 'FIRST' })) }],
    ['budgets omitted', { keys: [{ field: 'id', direction: 'ASC', nulls: 'FIRST' }], maxRows: undefined, maxBufferBytes: undefined }]
  ])('accepts %s', (_label, overrides) => {
    const config = sortConfig()
    for (const [key, value] of Object.entries(overrides)) {
      if (value === undefined) delete config[key]
      else config[key] = value
    }
    expect(validSortConfig(config)).toBe(true)
  })

  it.each([
    ['zero keys', { keys: [] }],
    ['nine keys', { keys: Array.from({ length: 9 }, (_item, index) => ({ field: `f${index}`, direction: 'ASC', nulls: 'LAST' })) }],
    ['duplicate keys', { keys: [{ field: 'id', direction: 'ASC', nulls: 'LAST' }, { field: 'id', direction: 'DESC', nulls: 'FIRST' }] }],
    ['bad direction', { keys: [{ field: 'id', direction: 'UP', nulls: 'LAST' }] }],
    ['missing direction', { keys: [{ field: 'id', nulls: 'LAST' }] }],
    ['bad nulls', { keys: [{ field: 'id', direction: 'ASC', nulls: 'MIDDLE' }] }],
    ['missing nulls', { keys: [{ field: 'id', direction: 'ASC' }] }],
    ['extra key property', { keys: [{ field: 'id', direction: 'ASC', nulls: 'LAST', case: 'CI' }] }],
    ['unknown config key', { order: 'BY_INDEX' }],
    ['maxRows zero', { maxRows: 0 }],
    ['maxRows too large', { maxRows: 100001 }],
    ['maxRows fractional', { maxRows: 1.5 }],
    ['maxBufferBytes too small', { maxBufferBytes: 1023 }],
    ['maxBufferBytes too large', { maxBufferBytes: 67108865 }],
    ['maxBufferBytes text', { maxBufferBytes: '8388608' }],
    ['empty field name', { keys: [{ field: '', direction: 'ASC', nulls: 'LAST' }] }],
    ['non-text field', { keys: [{ field: 7, direction: 'ASC', nulls: 'LAST' }] }]
  ])('rejects %s', (_label, overrides) => {
    expect(validSortConfig({ ...sortConfig(), ...overrides })).toBe(false)
  })

  it('rejects a BINARY sort key and a key missing from the input schema', () => {
    expect(() => draftPayload(statefulDraft('SORT', sortConfig({ keys: [{ field: 'content', direction: 'ASC', nulls: 'LAST' }] }))))
      .toThrow('Unsupported chain sort input')
    expect(() => draftPayload(statefulDraft('SORT', sortConfig({ keys: [{ field: 'missing', direction: 'ASC', nulls: 'LAST' }] }))))
      .toThrow('Unsupported chain sort input')
  })

  it('round-trips exactly, including DESC and NULLS FIRST', () => {
    const config = sortConfig({ keys: [
      { field: 'title', direction: 'DESC', nulls: 'FIRST' },
      { field: 'amount', direction: 'ASC', nulls: 'LAST' }
    ], maxRows: 1, maxBufferBytes: 1024 })
    const payload = draftPayload(statefulDraft('SORT', config))
    expect(payload.definition.nodes[1]).toEqual({ id: 'stateful_step', kind: 'SORT', config })
    expect(draftPayload(readDraft(payload))).toEqual(payload)
  })
})

describe('DEDUP config validation', () => {
  it.each([
    ['single key', { keys: ['id'] }],
    ['eight keys', { keys: fields.map(field => field.name) }],
    ['budgets omitted', { maxRows: undefined, maxBufferBytes: undefined }]
  ])('accepts %s', (_label, overrides) => {
    const config = dedupConfig()
    for (const [key, value] of Object.entries(overrides)) {
      if (value === undefined) delete config[key]
      else config[key] = value
    }
    expect(validDedupConfig(config)).toBe(true)
  })

  it.each([
    ['zero keys', { keys: [] }],
    ['nine keys', { keys: Array.from({ length: 9 }, (_item, index) => `f${index}`) }],
    ['duplicate keys', { keys: ['id', 'id'] }],
    ['empty key', { keys: [''] }],
    ['keep LAST', { keep: 'LAST' }],
    ['keep missing', { keep: undefined }],
    ['keep lowercase', { keep: 'first' }],
    ['unknown config key', { mode: 'EXACT' }],
    ['maxRows zero', { maxRows: 0 }],
    ['maxRows too large', { maxRows: 100001 }],
    ['maxBufferBytes too small', { maxBufferBytes: 1023 }],
    ['maxBufferBytes too large', { maxBufferBytes: 67108864 + 1 }]
  ])('rejects %s', (_label, overrides) => {
    const config = dedupConfig()
    for (const [key, value] of Object.entries(overrides)) {
      if (value === undefined) delete config[key]
      else config[key] = value
    }
    expect(validDedupConfig(config)).toBe(false)
  })

  it('rejects a key missing from the input schema and round-trips the rest exactly', () => {
    expect(() => draftPayload(statefulDraft('DEDUP', dedupConfig({ keys: ['missing'] })))).toThrow('Unsupported chain dedup input')
    const config = dedupConfig({ keys: ['title', 'amount'], maxRows: 1, maxBufferBytes: 1024 })
    const payload = draftPayload(statefulDraft('DEDUP', config))
    expect(payload.definition.nodes[1]).toEqual({ id: 'stateful_step', kind: 'DEDUP', config })
    expect(draftPayload(readDraft(payload))).toEqual(payload)
  })
})

describe('GROUP_BY config validation', () => {
  it.each([
    ['a global aggregate', { groupBy: [] }],
    ['eight grouping fields', { groupBy: fields.map(field => field.name) }],
    ['COUNT with a field', { aggregates: [{ name: 'cnt', function: 'COUNT', field: 'title' }] }],
    ['SUM over INT64', { aggregates: [{ name: 'total', function: 'SUM', field: 'id' }] }],
    ['SUM over DECIMAL', { aggregates: [{ name: 'total', function: 'SUM', field: 'amount' }] }],
    ['MIN and MAX', { aggregates: [{ name: 'mn', function: 'MIN', field: 'day' }, { name: 'mx', function: 'MAX', field: 'title' }] }],
    ['sixteen aggregates', { aggregates: Array.from({ length: 16 }, (_item, index) => ({ name: `a${index}`, function: 'COUNT' })) }],
    ['budgets omitted', { maxGroups: undefined, maxStateBytes: undefined }]
  ])('accepts %s', (_label, overrides) => {
    const config = groupByConfig()
    for (const [key, value] of Object.entries(overrides)) {
      if (value === undefined) delete config[key]
      else config[key] = value
    }
    expect(validGroupByConfig(config)).toBe(true)
  })

  it.each([
    ['no aggregates', { aggregates: [] }],
    ['seventeen aggregates', { aggregates: Array.from({ length: 17 }, (_item, index) => ({ name: `a${index}`, function: 'COUNT' })) }],
    ['nine grouping fields', { groupBy: Array.from({ length: 9 }, (_item, index) => `f${index}`) }],
    ['duplicate grouping fields', { groupBy: ['title', 'title'] }],
    ['empty grouping field', { groupBy: [''] }],
    ['duplicate aggregate names', { aggregates: [{ name: 'cnt', function: 'COUNT' }, { name: 'cnt', function: 'COUNT', field: 'id' }] }],
    ['aggregate colliding with a grouping field', { aggregates: [{ name: 'title', function: 'COUNT' }] }],
    ['SUM without a field', { aggregates: [{ name: 'total', function: 'SUM' }] }],
    ['MIN without a field', { aggregates: [{ name: 'mn', function: 'MIN' }] }],
    ['MAX without a field', { aggregates: [{ name: 'mx', function: 'MAX' }] }],
    ['unknown function', { aggregates: [{ name: 'avg', function: 'AVG', field: 'id' }] }],
    ['missing function', { aggregates: [{ name: 'cnt', field: 'id' }] }],
    ['empty aggregate name', { aggregates: [{ name: '', function: 'COUNT' }] }],
    ['empty aggregate field', { aggregates: [{ name: 'total', function: 'SUM', field: '' }] }],
    ['extra aggregate property', { aggregates: [{ name: 'cnt', function: 'COUNT', distinct: true }] }],
    ['unknown config key', { having: 'x' }],
    ['maxGroups zero', { maxGroups: 0 }],
    ['maxGroups too large', { maxGroups: 100001 }],
    ['maxStateBytes too small', { maxStateBytes: 1023 }],
    ['maxStateBytes too large', { maxStateBytes: 67108865 }]
  ])('rejects %s', (_label, overrides) => {
    expect(validGroupByConfig({ ...groupByConfig(), ...overrides })).toBe(false)
  })

  it('rejects SUM over STRING and a field missing from the input schema', () => {
    const sumString = groupByConfig({ aggregates: [{ name: 'total', function: 'SUM', field: 'title' }] })
    expect(validGroupByConfig(sumString)).toBe(true)
    expect(() => draftPayload(statefulDraft('GROUP_BY', sumString))).toThrow('Unsupported chain group_by input')
    const missing = groupByConfig({ aggregates: [{ name: 'total', function: 'SUM', field: 'missing' }] })
    expect(() => draftPayload(statefulDraft('GROUP_BY', missing))).toThrow('Unsupported chain group_by input')
    expect(() => draftPayload(statefulDraft('GROUP_BY', groupByConfig({ groupBy: ['missing'] })))).toThrow('Unsupported chain group_by input')
  })

  it('rejects MIN/MAX over BINARY but accepts COUNT over it', () => {
    expect(() => draftPayload(statefulDraft('GROUP_BY', groupByConfig({ aggregates: [{ name: 'mn', function: 'MIN', field: 'content' }] }))))
      .toThrow('Unsupported chain group_by input')
    const counted = groupByConfig({ aggregates: [{ name: 'cnt', function: 'COUNT', field: 'content' }] })
    expect(canEditDefinition(draftPayload(statefulDraft('GROUP_BY', counted)).definition)).toBe(true)
  })

  it('round-trips the full contract example exactly', () => {
    const config = groupByConfig({
      groupBy: ['title'],
      aggregates: [
        { name: 'cnt', function: 'COUNT' },
        { name: 'cnt_f', function: 'COUNT', field: 'id' },
        { name: 's', function: 'SUM', field: 'amount' },
        { name: 'mn', function: 'MIN', field: 'day' },
        { name: 'mx', function: 'MAX', field: 'title' }
      ]
    })
    const payload = draftPayload(statefulDraft('GROUP_BY', config))
    expect(payload.definition.nodes[1]).toEqual({ id: 'stateful_step', kind: 'GROUP_BY', config })
    expect(draftPayload(readDraft(payload))).toEqual(payload)
  })

  it('chains with the other operators and binds later steps to the aggregate schema', () => {
    const draft = statefulDraft('GROUP_BY', groupByConfig())
    draft.chain.steps.push({ id: 'sort_after', kind: 'SORT', config: sortConfig({ keys: [{ field: 'row_count', direction: 'DESC', nulls: 'LAST' }] }) })
    const payload = draftPayload(draft)
    expect(payload.definition.nodes.map(node => node.kind)).toEqual(['FILE_SOURCE', 'GROUP_BY', 'SORT', 'JDBC_SINK'])
    expect(draftPayload(readDraft(payload))).toEqual(payload)
    draft.chain.steps[1].config.keys[0].field = 'id'
    expect(() => draftPayload(draft)).toThrow('Unsupported chain sort input')
  })
})

describe('chainFieldsAfter stateful output schemas', () => {
  it('passes SORT and DEDUP input through unchanged, cloned', () => {
    for (const kind of ['SORT', 'DEDUP']) {
      const output = chainFieldsAfter({ kind, config: {} }, fields)
      expect(output).toEqual(fields)
      expect(output).not.toBe(fields)
      expect(output[0]).not.toBe(fields[0])
    }
  })

  it('produces the exact GROUP_BY schema: grouping fields first, then aggregates in order', () => {
    const step = { kind: 'GROUP_BY', config: {
      groupBy: ['title', 'id'],
      aggregates: [
        { name: 'cnt', function: 'COUNT' },
        { name: 'cnt_f', function: 'COUNT', field: 'content' },
        { name: 'total_i', function: 'SUM', field: 'id' },
        { name: 'total_d', function: 'SUM', field: 'amount' },
        { name: 'mn', function: 'MIN', field: 'day' },
        { name: 'mx', function: 'MAX', field: 'title' }
      ]
    } }
    expect(chainFieldsAfter(step, fields)).toEqual([
      { name: 'title', type: 'STRING', nullable: true, maxLength: 256 },
      { name: 'id', type: 'INT64', nullable: false },
      { name: 'cnt', type: 'INT64', nullable: false },
      { name: 'cnt_f', type: 'INT64', nullable: false },
      { name: 'total_i', type: 'INT64', nullable: true },
      { name: 'total_d', type: 'DECIMAL', precision: 38, scale: 4, nullable: true },
      { name: 'mn', type: 'DATE', nullable: true },
      { name: 'mx', type: 'STRING', nullable: true, maxLength: 256 }
    ])
  })

  it('widens DECIMAL to 38 digits while keeping the source scale', () => {
    const wide = [{ name: 'v', type: 'DECIMAL', nullable: false, precision: 20, scale: 7 }]
    const output = chainFieldsAfter({ kind: 'GROUP_BY', config: { groupBy: [], aggregates: [{ name: 's', function: 'SUM', field: 'v' }] } }, wide)
    expect(output).toEqual([{ name: 's', type: 'DECIMAL', precision: 38, scale: 7, nullable: true }])
  })

  it('emits only resolvable drafts and never invents a schema for a global aggregate', () => {
    expect(chainFieldsAfter({ kind: 'GROUP_BY', config: { groupBy: [], aggregates: [{ name: 'cnt', function: 'COUNT' }] } }, fields))
      .toEqual([{ name: 'cnt', type: 'INT64', nullable: false }])
    expect(chainFieldsAfter({ kind: 'GROUP_BY', config: { groupBy: ['missing'], aggregates: [{ name: 's', function: 'SUM', field: 'missing' }] } }, fields))
      .toEqual([])
    expect(chainFieldsAfter({ kind: 'GROUP_BY', config: { groupBy: [], aggregates: [{ name: '', function: 'COUNT' }] } }, fields)).toEqual([])
  })

  it('keeps the aggregate schema addressable for downstream stateful steps', () => {
    let output = chainFieldsAfter({ kind: 'GROUP_BY', config: { groupBy: ['title'], aggregates: [
      { name: 'row_count', function: 'COUNT' }, { name: 'total', function: 'SUM', field: 'amount' }
    ] } }, fields)
    expect(output.map(field => field.name)).toEqual(['title', 'row_count', 'total'])
    output = chainFieldsAfter({ kind: 'DEDUP', config: { keys: ['row_count'] } }, output)
    expect(output.map(field => field.name)).toEqual(['title', 'row_count', 'total'])
  })
})

describe('stateful operator i18n copy', () => {
  const keys = (object, prefix = '') => Object.entries(object).flatMap(([key, value]) => typeof value === 'object' ? keys(value, `${prefix}${key}.`) : `${prefix}${key}`)
  it('provides matching bilingual keys for every new label', () => {
    expect(keys(zh.jobs.chain).sort()).toEqual(keys(en.jobs.chain).sort())
    for (const locale of [zh, en]) {
      for (const key of ['sort', 'dedup', 'groupBy', 'sortHint', 'dedupHint', 'groupByHint', 'bufferedRows', 'bufferedBytes',
        'groupBudget', 'stateBudget', 'sortKeyField', 'sortDirection', 'sortNulls', 'dedupKeyField', 'groupByField',
        'aggregateName', 'aggregateFunction', 'aggregateField', 'statefulJdbcOnly']) {
        expect(locale.jobs.chain[key]).toBeTruthy()
      }
      expect(locale.jobs.chain.sortDirections.ASC).toBeTruthy()
      expect(locale.jobs.chain.sortDirections.DESC).toBeTruthy()
      expect(locale.jobs.chain.sortNullOrders.FIRST).toBeTruthy()
      expect(locale.jobs.chain.sortNullOrders.LAST).toBeTruthy()
      for (const fn of ['COUNT', 'SUM', 'MIN', 'MAX']) expect(locale.jobs.chain.aggregateFunctions[fn]).toBeTruthy()
    }
  })
})

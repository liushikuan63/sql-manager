import { describe, expect, it } from 'vitest'
import { availableChainStepKinds, canEditDefinition, chainStepKinds, cloneJson, draftPayload, emptyChainStep, emptyDraft, readDraft, validFileDagConfig, validNumberConfig, numberActions, numberRoundingModes } from './flowDefinition'

function stringDraft(action = 'TRIM') {
  const draft = emptyDraft()
  draft.name = 'FILE string chain'
  draft.sourceKind = 'FILE_SOURCE'
  draft.fileSource = { assetId: 'asset-1', format: 'CSV', fields: [
    { name: 'id', type: 'INT64', nullable: false },
    { name: 'label', type: 'STRING', nullable: true, maxLength: 40 }
  ] }
  draft.sink = { ...draft.sink, dataSourceId: 3, schema: 'archive', table: 'rows' }
  draft.chain = { enabled: true, steps: [
    { id: 'rename', kind: 'MAP', config: { mappings: [{ source: 'id', target: 'row_id' }, { source: 'label', target: 'title' }] } },
    { id: 'normalize', kind: 'STRING', config: { fields: [{ name: 'title', action }] } }
  ] }
  return draft
}

function numberDraft(action = 'ADD', operand = '9007199254740993.0000000000000000001', roundingMode = 'HALF_EVEN') {
  const draft = stringDraft()
  draft.name = 'FILE number chain'
  draft.fileSource.fields = [
    { name: 'quantity', type: 'DECIMAL', nullable: true, precision: 38, scale: 18 },
    { name: 'count', type: 'INT64', nullable: false }
  ]
  draft.chain.steps[0].config.mappings = [{ source: 'quantity', target: 'amount' }, { source: 'count', target: 'count_copy' }]
  draft.chain.steps[1] = { id: 'calculate', kind: 'NUMBER', config: { fields: [
    { name: 'amount', action, ...(action === 'ABS' || action === 'NEGATE' ? {} : { operand }), roundingMode }
  ] } }
  return draft
}

describe('file-chain-v2 definition boundary', () => {
  it('keeps the legacy base set and offers value transforms across supported linear endpoints', () => {
    expect(chainStepKinds).toEqual(['MAP', 'FILTER', 'TYPE_CAST', 'NULL_POLICY'])
    for (const source of ['FILE_SOURCE', 'HTTP_SOURCE', 'JDBC_SOURCE', undefined]) {
      for (const sink of ['JDBC_SINK', 'FILE_SINK', 'future']) {
        const allowed = availableChainStepKinds(source, sink)
        expect(allowed.includes('STRING')).toBe(source !== undefined && ['JDBC_SINK', 'FILE_SINK'].includes(sink))
        expect(allowed.includes('NUMBER')).toBe(source !== undefined && ['JDBC_SINK', 'FILE_SINK'].includes(sink))
      }
    }
    expect(emptyChainStep('STRING', 3)).toEqual({ id: 'step_3', kind: 'STRING', config: { fields: [] } })
  })
  it.each(['TRIM', 'LOWER', 'UPPER'])('round-trips %s, IDs and constraints without sending capability or mutating input', action => {
    const draft = stringDraft(action)
    const before = cloneJson(draft)
    const payload = draftPayload(draft)
    expect(canEditDefinition(payload.definition)).toBe(true)
    expect(draftPayload(readDraft(payload))).toEqual(payload)
    expect(payload.definition.nodes.map(node => node.kind)).toEqual(['FILE_SOURCE', 'MAP', 'STRING', 'JDBC_SINK'])
    expect(payload.definition.nodes[2]).toEqual(draft.chain.steps[1])
    expect(payload).not.toHaveProperty('capabilityVersion')
    expect(draft).toEqual(before)
  })
  it.each(['JDBC_SOURCE', 'HTTP_SOURCE'])('round-trips STRING for %s without a client-supplied JDBC schema', kind => {
    const draft = stringDraft()
    draft.sourceKind = kind
    draft.httpSource.fields = cloneJson(draft.fileSource.fields)
    const payload = draftPayload(draft)
    expect(canEditDefinition(payload.definition)).toBe(true)
    expect(draftPayload(readDraft(payload))).toEqual(payload)
    if (kind === 'JDBC_SOURCE') expect(payload.definition.nodes[0].config).not.toHaveProperty('fields')
  })
  it.each(['CSV', 'JSON_ARRAY', 'NDJSON'])('round-trips STRING for %s file output', format => {
    const draft = stringDraft()
    draft.sinkKind = 'FILE_SINK'
    draft.fileSink.format = format
    const payload = draftPayload(draft)
    expect(canEditDefinition(payload.definition)).toBe(true)
    expect(draftPayload(readDraft(payload))).toEqual(payload)
  })
  it('rejects protocol 1 and endpoint-free STRING drafts', () => {
    const definition = draftPayload(stringDraft()).definition
    definition.protocolVersion = 1
    expect(canEditDefinition(definition)).toBe(false)
    expect(canEditDefinition({ protocolVersion: 2, nodes: [stringDraft().chain.steps[1]], edges: [] })).toBe(false)
  })
  it.each([
    { fields: [] },
    { fields: [{ name: 'title', action: 'SCRIPT' }] },
    { fields: [{ name: 'title', action: 'LOWER', locale: 'tr' }] },
    { fields: [{ name: 'title', action: 'TRIM' }], expression: 'x' },
    { fields: [{ name: 'title', action: 'TRIM' }, { name: 'title', action: 'UPPER' }] },
    { fields: [{ name: 'title', action: 'FAIL', value: 'x' }] }
  ])('rejects malformed STRING config %j without relaxing DAG validation', config => {
    const draft = stringDraft()
    draft.chain.steps[1].config = config
    expect(() => draftPayload(draft)).toThrow(TypeError)
    expect(validFileDagConfig('STRING', config)).toBe(false)
  })
  it.each(['id', 'row_id', 'missing'])('rejects non-string or missing input field %s', name => {
    const draft = stringDraft()
    draft.chain.steps[1].config.fields[0].name = name
    expect(() => draftPayload(draft)).toThrow(TypeError)
  })
  it('rechecks renamed, dropped and cast fields without silently deleting the STRING rule', () => {
    const draft = stringDraft()
    const rule = cloneJson(draft.chain.steps[1])
    draft.chain.steps[0].config.mappings[1].target = 'other'
    expect(() => draftPayload(draft)).toThrow(TypeError)
    expect(draft.chain.steps[1]).toEqual(rule)
    draft.chain.steps[0].config.mappings.pop()
    expect(() => draftPayload(draft)).toThrow(TypeError)
    draft.chain.steps[0] = { id: 'cast', kind: 'TYPE_CAST', config: { fields: [{ name: 'label', type: 'INT64', nullable: true }] } }
    draft.chain.steps[1].config.fields[0].name = 'label'
    expect(() => draftPayload(draft)).toThrow(TypeError)
    draft.chain.steps.reverse()
    expect(() => draftPayload(draft)).not.toThrow()
  })
  it('does not promote an unchanged legacy chain or weaken its graph checks', () => {
    const draft = stringDraft()
    draft.chain.steps.pop()
    const payload = draftPayload(draft)
    expect(draftPayload(readDraft(payload))).toEqual(payload)
    payload.definition.edges[0].target = 'sink'
    expect(canEditDefinition(payload.definition)).toBe(false)
  })
})

describe('file-chain-v3 NUMBER definition boundary', () => {
  it('keeps the base set stable and offers NUMBER for every supported linear endpoint', () => {
    expect(chainStepKinds).toEqual(['MAP', 'FILTER', 'TYPE_CAST', 'NULL_POLICY'])
    expect(numberActions).toEqual(['ADD', 'SUBTRACT', 'MULTIPLY', 'DIVIDE', 'ABS', 'NEGATE'])
    expect(numberRoundingModes).toEqual(['UP', 'DOWN', 'CEILING', 'FLOOR', 'HALF_UP', 'HALF_DOWN', 'HALF_EVEN', 'UNNECESSARY'])
    for (const source of ['FILE_SOURCE', 'HTTP_SOURCE', 'JDBC_SOURCE', undefined]) {
      for (const sink of ['JDBC_SINK', 'FILE_SINK', 'future']) {
        expect(availableChainStepKinds(source, sink).includes('NUMBER')).toBe(['FILE_SOURCE', 'HTTP_SOURCE', 'JDBC_SOURCE'].includes(source) && ['JDBC_SINK', 'FILE_SINK'].includes(sink))
      }
    }
    expect(emptyChainStep('NUMBER', 4)).toEqual({ id: 'step_4', kind: 'NUMBER', config: { fields: [] } })
  })

  it.each(numberActions)('round-trips %s and preserves operand text without numeric coercion', action => {
    const operand = '9007199254740993.0000000000000000001'
    const draft = numberDraft(action, operand, 'HALF_EVEN')
    const before = cloneJson(draft)
    const payload = draftPayload(draft)
    expect(canEditDefinition(payload.definition)).toBe(true)
    expect(draftPayload(readDraft(payload))).toEqual(payload)
    expect(payload.definition.nodes.map(node => node.kind)).toEqual(['FILE_SOURCE', 'MAP', 'NUMBER', 'JDBC_SINK'])
    expect(payload.definition.nodes[2].config.fields[0].roundingMode).toBe('HALF_EVEN')
    if (['ABS', 'NEGATE'].includes(action)) expect(payload.definition.nodes[2].config.fields[0]).not.toHaveProperty('operand')
    else expect(payload.definition.nodes[2].config.fields[0].operand).toBe(operand)
    expect(payload).not.toHaveProperty('capabilityVersion')
    expect(draft).toEqual(before)
  })

  it.each([
    { fields: [] },
    { fields: [{ name: 'amount', action: 'ROOT', roundingMode: 'HALF_UP' }] },
    { fields: [{ name: 'amount', action: 'ADD', operand: 1, roundingMode: 'HALF_UP' }] },
    { fields: [{ name: 'amount', action: 'ADD', operand: '01', roundingMode: 'HALF_UP' }] },
    { fields: [{ name: 'amount', action: 'ADD', operand: '1e3', roundingMode: 'HALF_UP' }] },
    { fields: [{ name: 'amount', action: 'DIVIDE', operand: '-0.000', roundingMode: 'HALF_UP' }] },
    { fields: [{ name: 'amount', action: 'ABS', operand: '1', roundingMode: 'HALF_UP' }] },
    { fields: [{ name: 'amount', action: 'ADD', operand: '1', roundingMode: 'HALF_EVEN', expression: 'x' }] },
    { fields: [{ name: 'amount', action: 'ADD', operand: '1', roundingMode: 'DEFAULT' }] },
    { fields: [{ name: 'amount', action: 'ADD', operand: '1', roundingMode: 'HALF_UP' }, { name: 'amount', action: 'NEGATE', roundingMode: 'DOWN' }] }
  ])('rejects malformed NUMBER config %j and does not expand DAG validation', config => {
    const draft = numberDraft()
    draft.chain.steps[1].config = config
    expect(() => draftPayload(draft)).toThrow(TypeError)
    expect(validNumberConfig(config)).toBe(false)
    expect(validFileDagConfig('NUMBER', config)).toBe(false)
  })

  it('rejects invalid and nonnumeric inputs after upstream schema changes without deleting rules', () => {
    const draft = numberDraft()
    const numberStep = cloneJson(draft.chain.steps[1])
    draft.chain.steps[0].config.mappings[0].target = 'renamed'
    expect(() => draftPayload(draft)).toThrow(TypeError)
    expect(draft.chain.steps[1]).toEqual(numberStep)
    draft.chain.steps[0].config.mappings[0].target = 'amount'
    draft.chain.steps[0].config.mappings[0].source = 'label'
    expect(() => draftPayload(draft)).toThrow(TypeError)
    draft.chain.steps[0].config.mappings = [{ source: 'label', target: 'amount' }]
    expect(() => draftPayload(draft)).toThrow(TypeError)
    draft.chain.steps[0] = { id: 'cast', kind: 'TYPE_CAST', config: [{ name: 'quantity', type: 'STRING', nullable: true, maxLength: 40 }] }
    expect(() => draftPayload(draft)).toThrow(TypeError)
    expect(draft.chain.steps[1]).toEqual(numberStep)
  })

  it.each(['JDBC_SOURCE', 'HTTP_SOURCE'])('round-trips NUMBER for %s and file output', kind => {
    const draft = numberDraft()
    draft.sourceKind = kind
    draft.httpSource.fields = cloneJson(draft.fileSource.fields)
    const payload = draftPayload(draft)
    expect(canEditDefinition(payload.definition)).toBe(true)
    expect(draftPayload(readDraft(payload))).toEqual(payload)
    const fileOutput = numberDraft()
    fileOutput.sinkKind = 'FILE_SINK'
    fileOutput.fileSink = { format: 'CSV', maxRows: 10, timeoutSeconds: 10, maxValueBytes: 1024, maxBytes: 8388608 }
    expect(draftPayload(readDraft(draftPayload(fileOutput)))).toEqual(draftPayload(fileOutput))
  })

  it('rejects protocol downgrade, endpoint-free NUMBER and NUMBER in a file DAG', () => {
    const definition = draftPayload(numberDraft()).definition
    definition.protocolVersion = 1
    expect(canEditDefinition(definition)).toBe(false)
    expect(canEditDefinition({ protocolVersion: 2, nodes: [numberDraft().chain.steps[1]], edges: [] })).toBe(false)
    const dag = { protocolVersion: 2, nodes: [
      { id: 'read_a', kind: 'FILE_SOURCE', config: { assetId: 'a', format: 'CSV', fields: [{ name: 'amount', type: 'INT64', nullable: false }] } },
      { id: 'read_b', kind: 'FILE_SOURCE', config: { assetId: 'b', format: 'CSV', fields: [{ name: 'amount', type: 'INT64', nullable: false }] } },
      { id: 'merge', kind: 'UNION_ALL', config: {} },
      { id: 'number', kind: 'NUMBER', config: { fields: [{ name: 'amount', action: 'ABS', roundingMode: 'DOWN' }] } },
      { id: 'sink', kind: 'JDBC_SINK', config: { dataSourceId: 3, schema: 'archive', table: 'rows' } }
    ], edges: [
      { id: 'a', source: 'read_a', sourcePort: 'out', target: 'merge', targetPort: 'in0' },
      { id: 'b', source: 'read_b', sourcePort: 'out', target: 'merge', targetPort: 'in1' },
      { id: 'c', source: 'merge', sourcePort: 'out', target: 'number', targetPort: 'in' },
      { id: 'd', source: 'number', sourcePort: 'out', target: 'sink', targetPort: 'in' }
    ] }
    expect(canEditDefinition(dag)).toBe(false)
  })
})

import { describe, expect, it } from 'vitest'
import { canEditDefinition, cloneJson, draftPayload, emptyChainStep, emptyDraft, readDraft, importWorkbenchQuery } from './flowDefinition'

const sql = '  WITH recent AS (SELECT id FROM src WHERE id > :low)\n SELECT r.id FROM recent r JOIN names n ON n.id = r.id  '
function sample() {
  const draft = emptyDraft()
  draft.source = { ...draft.source, sourceMode: 'QUERY', querySql: sql, dataSourceId: 7 }
  draft.chain.enabled = true
  draft.chain.steps = [emptyChainStep()]
  draft.chain.steps[0].config.mappings = [{ source: 'id', target: 'out_id' }]
  Object.assign(draft.sink, { dataSourceId: 7, schema: 'public', table: 'out_rows' })
  draft.parameters = [{ name: 'low', type: 'INT64', required: true }]
  return draft
}

describe('Query source', () => {
  it('keeps the exact SQL and parameters instead of guessing a table', () => {
    const payload = draftPayload(sample())
    expect(payload.definition.nodes[0].config).toEqual({ dataSourceId: 7, sourceMode: 'QUERY', querySql: sql })
    expect(canEditDefinition(payload.definition)).toBe(true)
    expect(draftPayload(readDraft(payload))).toEqual(payload)
  })
  it('initializes the Workbench chain explicitly and never puts SQL into a description', () => {
    const draft = importWorkbenchQuery({ name: 'draft', nodes: [{ kind: 'JDBC_SOURCE', config: { datasourceId: '7', schemaName: '', sourceMode: 'QUERY', querySql: sql } }] })
    expect(draft.source).toMatchObject({ sourceMode: 'QUERY', dataSourceId: 7, querySql: sql, table: '', whereCondition: '' })
    expect(draft.description).toBe('')
    expect(draft.chain.enabled).toBe(true)
    expect(draft.chain.steps[0].kind).toBe('MAP')
    expect(() => importWorkbenchQuery({ nodes: [] })).toThrow()
  })
  it.each([{ schemaName: 'Sales' }, { schemaName: ' ' }, { dbType: 'ORACLE' }])('refuses a legacy workbench binding it would lose %o', patch => {
    const config = { datasourceId: 7, sourceMode: 'QUERY', querySql: 'SELECT id FROM orders', ...patch }
    expect(() => importWorkbenchQuery({ nodes: [{ kind: 'JDBC_SOURCE', config }] })).toThrow()
  })
  it.each([{ querySql: '   ' }, { table: 'src' }, { whereCondition: 'id>2' }, { watermarkColumns: ['id'] }, { deleteFlagColumn: 'd' }, { sourceMode: 'OTHER' }])('rejects mixed inputs %o', patch => {
    const draft = sample()
    Object.assign(draft.source, patch)
    expect(() => draftPayload(draft)).toThrow()
  })
  it('never silently falls back to the legacy path or unsupported sinks', () => {
    const draft = sample()
    const { definition } = draftPayload(draft)
    const mixed = cloneJson(definition)
    mixed.nodes[0].config.table = 'unsafe'
    expect(canEditDefinition(mixed)).toBe(false)
    draft.chain.enabled = false
    expect(() => draftPayload(draft)).toThrow()
    draft.chain.enabled = true
    draft.sink.writeMode = 'UPSERT'
    expect(() => draftPayload(draft)).toThrow()
    draft.sinkKind = 'FILE_SINK'
    expect(() => draftPayload(draft)).toThrow()
  })
})

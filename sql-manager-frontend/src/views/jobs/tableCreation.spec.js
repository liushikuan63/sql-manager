import { describe, expect, it, vi } from 'vitest'
import { canEditDefinition, cloneJson, createWorkflowDagDefinition, draftPayload, emptyDraft, readDraft, validFileDagConfig } from './flowDefinition'
import { buildFlowStart } from './flowTemplates'
import * as api from '@/api/etl'
import request from '@/utils/request'

vi.mock('@/utils/request', () => ({ default: vi.fn() }))
const policy = (mode = 'BEFORE_PUBLISH') => ({ mode, primaryKeys: ['item_id', 'tenant'] })
function linear() {
  const draft = emptyDraft()
  draft.name = 'shipment'
  Object.assign(draft.source, { dataSourceId: 1, schema: 'public', table: 'shipment' })
  Object.assign(draft.sink, { bindingMode: 'REF', dataSourceRef: 'archive', schema: 'reporting', table: 'shipment_summary' })
  draft.mappings = [{ source: 'tenant', target: 'tenant' }, { source: 'id', target: 'item_id' }]
  return draft
}
const sinks = definition => definition.nodes.filter(n => n.kind === 'JDBC_SINK')

describe('W11 table creation contract', () => {
  it('leaves existing-only drafts and their old bindings unchanged', () => {
    const body = draftPayload(linear())
    expect(sinks(body.definition)[0].config).not.toHaveProperty('tableCreation')
    expect(draftPayload(readDraft(body))).toEqual(body)
    expect(sinks(draftPayload(buildFlowStart()).definition)[0].config).not.toHaveProperty('tableCreation')
  })
  it.each(['BEFORE_PUBLISH', 'ON_RUN'])('round trips %s in linear, chain and converted layouts, without copying it to a new branch', mode => {
    const draft = linear()
    draft.sink.tableCreation = policy(mode)
    for (const chain of [false, true]) {
      if (chain) draft.chain = { enabled: true, steps: [{ id: 'project', kind: 'MAP', config: { mappings: draft.mappings } }] }
      const body = draftPayload(draft)
      expect(sinks(body.definition)[0].config).toMatchObject({ dataSourceRef: 'archive', tableCreation: policy(mode) })
      expect(canEditDefinition(body.definition)).toBe(true)
      expect(draftPayload(readDraft(body))).toEqual(body)
      expect(body.definition.nodes.filter(n => n.kind !== 'JDBC_SINK').every(n => !('tableCreation' in n.config))).toBe(true)
      const converted = createWorkflowDagDefinition(draft)
      expect(sinks(converted)[0].config.tableCreation).toEqual(policy(mode))
      expect(sinks(converted).slice(1).every(n => !('tableCreation' in n.config))).toBe(true)
    }
  })
  it('retains independent policies and order across multi-sink editing; removal means omission', () => {
    const draft = buildFlowStart('fanout')
    sinks(draft.dag.definition).forEach((n, i) => {
      Object.assign(n.config, { ...draftPayload(linear()).definition.nodes[2].config, table: `sink_${i}`, tableCreation: policy(i ? 'ON_RUN' : 'BEFORE_PUBLISH') })
      delete n.config.dataSourceId
      draft.dag.definition.nodes.find(node => node.id === `map_${i + 1}`).config.mappings = linear().mappings
    })
    const saved = draftPayload(draft)
    expect(canEditDefinition(saved.definition)).toBe(true)
    const reopened = readDraft(saved)
    delete sinks(reopened.dag.definition)[1].config.tableCreation
    expect(sinks(draftPayload(reopened).definition).map(n => n.config.tableCreation)).toEqual([policy(), undefined])
    expect(sinks(saved.definition)[1].config.tableCreation).toEqual(policy('ON_RUN'))
  })
  it.each([
    null, {}, { ...policy(), mode: 'EXISTING' }, { ...policy(), ddl: 'arbitrary' }, { ...policy(), primaryKeys: [] },
    { ...policy(), primaryKeys: ['x', 'x'] }, { ...policy(), primaryKeys: ['x', 'X'] }, { ...policy(), primaryKeys: ['x y'] },
    { ...policy(), primaryKeys: [null] }, { ...policy(), primaryKeys: ['x'.repeat(129)] }, { ...policy(), primaryKeys: Array.from({ length: 17 }, (_, i) => `k${i}`) }
  ])('does not drop or silently normalize malformed input %#', invalid => {
    const draft = linear()
    const definition = draftPayload(draft).definition
    sinks(definition)[0].config.tableCreation = cloneJson(invalid)
    expect(canEditDefinition(definition)).toBe(false)
    expect(validFileDagConfig('JDBC_SINK', sinks(definition)[0].config, true)).toBe(false)
    draft.sink.tableCreation = invalid
    expect(() => draftPayload(draft)).toThrow()
  })
  it('never accepts a policy on a source or file sink', () => {
    const definition = draftPayload(linear()).definition
    definition.nodes[0].config.tableCreation = policy()
    expect(canEditDefinition(definition)).toBe(false)
    expect(validFileDagConfig('FILE_SINK', { ...emptyDraft().fileSink, tableCreation: policy() })).toBe(false)
  })
  it('uses separate POSTs: only the server plan hash, not the shown SQL, goes back with explicit confirmation and a retry key', async () => {
    const scope = { expectedRevision: 0, nodeId: 'sink_2', environmentCode: 'dev' }
    const planHash = 'b'.repeat(64)
    const payload = { ...scope, planHash, ddl: 'display only', confirm: true }
    await api.previewTargetTable('f/1', payload)
    expect(request).toHaveBeenCalledWith({ url: '/etl/flows/f%2F1/target-table/preview', method: 'post', data: scope, silent: true })
    await api.createTargetTable('f/1', payload, 'key-1')
    expect(request).toHaveBeenLastCalledWith({ url: '/etl/flows/f%2F1/target-table/create', method: 'post',
      data: { ...scope, planHash, confirm: true }, headers: { 'Idempotency-Key': 'key-1' }, silent: true })
    for (const bad of [{ confirm: false }, { confirm: undefined }, { planHash: '' }]) {
      expect(() => api.createTargetTable('f/1', { ...payload, ...bad }, 'key-2')).toThrow()
    }
    expect(() => api.createTargetTable('f/1', payload, '')).toThrow()
    expect(request).toHaveBeenCalledTimes(2)
  })
})

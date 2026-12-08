import { describe, expect, it } from 'vitest'
import { readRejectObservation, rejectRunKey } from './runRejectArtifact'

const flowId = 'f0b9850b-1101-435d-8cd2-94e7ca0bfe01'
const run = (overrides = {}) => ({ id: '0d161abc-6641-452f-9f7b-fc62ed84ee39', flowId,
  versionId: '6ac2e052-98f4-4f6f-904f-d662f2c9197a', executionGeneration: 1,
  snapshotHash: 'e'.repeat(64), status: 'FAILED', ...overrides })
const emptySha = 'e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855'
const descriptor = (overrides = {}) => ({ schemaVersion: 1, role: 'REJECT', format: 'NDJSON_ENVELOPE_V1',
  runId: run().id, generation: 1, snapshotHash: run().snapshotHash, storageIdentity: 'd'.repeat(64),
  nodeId: 'quality_guard', ruleIndex: 0, fieldIndex: null, recordSchemaHash: 'c'.repeat(64),
  artifactId: 'a'.repeat(64), mainArtifactId: 'b'.repeat(64), rowCount: 0, sizeBytes: 0, sha256: emptySha, ...overrides })
const observation = (overrides = {}) => ({ schemaVersion: 1, status: 'CONFIRMED', artifact: descriptor(), ...overrides })

describe('independent REJECT presentation contract', () => {
  it('preserves historical null without manufacturing NOT_PUBLISHED or a zero-row descriptor', () => {
    expect(readRejectObservation(null, run(), flowId)).toEqual({ state: 'unavailable' })
    expect(readRejectObservation(undefined, run(), flowId)).toEqual({ state: 'unsupported' })
  })
  it.each([
    ['NOT_PUBLISHED', null], ['UNKNOWN', null], ['UNKNOWN', descriptor()], ['CONFIRMED', descriptor()]
  ])('retains a genuine %s observation separately from primary outcome (%#)', (status, artifact) => {
    const input = observation({ status, artifact })
    const result = readRejectObservation(input, run(), flowId)
    expect(result).toEqual({ state: 'available', status, artifact })
    expect(Object.isFrozen(result)).toBe(true)
    if (artifact) {
      expect(Object.isFrozen(result.artifact)).toBe(true)
      expect(result.artifact).not.toBe(input.artifact)
    }
    expect(input).not.toHaveProperty('state')
  })
  it.each([null, 0, 255])('preserves fieldIndex %s and actual zero counts', fieldIndex => {
    expect(readRejectObservation(observation({ artifact: descriptor({ fieldIndex }) }), run(), flowId).artifact)
      .toMatchObject({ fieldIndex, ruleIndex: 0, rowCount: 0, sizeBytes: 0, sha256: emptySha })
  })
  it.each([
    ['future observation', value => { value.schemaVersion = 2 }],
    ['string observation schema', value => { value.schemaVersion = '1' }],
    ['extra observation field', value => { value.path = 'PRIVATE_PAYLOAD' }],
    ['missing observation field', value => { delete value.artifact }],
    ['unknown publication state', value => { value.status = 'SUCCEEDED' }],
    ['confirmed without descriptor', value => { value.artifact = null }],
    ['not-published with descriptor', value => { value.status = 'NOT_PUBLISHED' }],
    ['future descriptor', value => { value.artifact.schemaVersion = 2 }],
    ['extra descriptor field', value => { value.artifact.path = 'PRIVATE_PAYLOAD' }],
    ['missing descriptor field', value => { delete value.artifact.mainArtifactId }],
    ['primary role substituted', value => { value.artifact.role = 'PRIMARY' }],
    ['format substituted', value => { value.artifact.format = 'NDJSON' }],
    ['run substituted', value => { value.artifact.runId = '0d161abc-6641-452f-9f7b-fc62ed84ee30' }],
    ['generation substituted', value => { value.artifact.generation = 2 }],
    ['snapshot substituted', value => { value.artifact.snapshotHash = 'f'.repeat(64) }],
    ['unsafe storage identity', value => { value.artifact.storageIdentity = '/tmp/PRIVATE' }],
    ['upper schema hash', value => { value.artifact.recordSchemaHash = 'C'.repeat(64) }],
    ['unsafe node', value => { value.artifact.nodeId = 'PRIVATE VALUE' }],
    ['node trailing newline', value => { value.artifact.nodeId += '\n' }],
    ['node over limit', value => { value.artifact.nodeId = 'x'.repeat(129) }],
    ['wrong rule index', value => { value.artifact.ruleIndex = 1 }],
    ['string rule index', value => { value.artifact.ruleIndex = '0' }],
    ['negative field index', value => { value.artifact.fieldIndex = -1 }],
    ['field index over limit', value => { value.artifact.fieldIndex = 256 }],
    ['string field index', value => { value.artifact.fieldIndex = '0' }],
    ['same PRIMARY identity', value => { value.artifact.mainArtifactId = value.artifact.artifactId }],
    ['invalid PRIMARY identity', value => { value.artifact.mainArtifactId = '../PRIMARY' }],
    ['invalid artifact identity', value => { value.artifact.artifactId = 'A'.repeat(64) }],
    ['row count null', value => { value.artifact.rowCount = null }],
    ['row count string', value => { value.artifact.rowCount = '0' }],
    ['negative rows', value => { value.artifact.rowCount = -1 }],
    ['unsafe rows', value => { value.artifact.rowCount = Number.MAX_SAFE_INTEGER + 1 }],
    ['over-budget rows', value => { value.artifact.rowCount = 100001 }],
    ['fractional bytes', value => { value.artifact.sizeBytes = 0.5 }],
    ['negative bytes', value => { value.artifact.sizeBytes = -1 }],
    ['over-budget bytes', value => { value.artifact.sizeBytes = 67108865 }],
    ['zero rows with bytes', value => { value.artifact.sizeBytes = 1 }],
    ['rows with zero bytes', value => { value.artifact.rowCount = 1 }],
    ['wrong zero SHA', value => { value.artifact.sha256 = 'f'.repeat(64) }],
    ['upper SHA', value => { value.artifact.sha256 = emptySha.toUpperCase() }]
  ])('disables %s without exposing the malformed object', (_label, mutate) => {
    const input = observation()
    mutate(input)
    const before = JSON.stringify(input)
    expect(readRejectObservation(input, run(), flowId)).toEqual({ state: 'unsupported' })
    expect(JSON.stringify(input)).toBe(before)
    if (input.status === 'CONFIRMED' && input.artifact) {
      input.status = 'UNKNOWN'
      expect(readRejectObservation(input, run(), flowId)).toEqual({ state: 'unsupported' })
    }
  })
  it('accepts bounded nonempty candidate counts without treating UNKNOWN as confirmation', () => {
    const result = readRejectObservation(observation({ status: 'UNKNOWN', artifact: descriptor({ rowCount: 100000,
      sizeBytes: 67108864, sha256: 'f'.repeat(64) }) }), run(), flowId)
    expect(result).toMatchObject({ state: 'available', status: 'UNKNOWN', artifact: { rowCount: 100000 } })
  })
})

describe('complete run scope for independent rejection', () => {
  it.each(['FAILED', 'CANCELLED', 'UNKNOWN', 'COMMIT_OUTCOME_UNKNOWN', 'SUCCEEDED', 'RUNNING'])('allows %s without using the PRIMARY success gate', status => {
    expect(rejectRunKey(run({ status }), flowId)).not.toBe('')
    expect(readRejectObservation(observation(), run({ status }), flowId).status).toBe('CONFIRMED')
  })
  it.each([
    { id: '0d161abc-6641-452f-9f7b-fc62ed84ee30' },
    { versionId: '6ac2e052-98f4-4f6f-904f-d662f2c9197b' },
    { executionGeneration: 2 }, { snapshotHash: 'f'.repeat(64) }, { status: 'CANCELLED' }
  ])('changes scope for an identity, generation, snapshot or terminal refresh (%#)', patch => {
    expect(rejectRunKey(run(patch), flowId)).not.toBe(rejectRunKey(run(), flowId))
  })
  it.each([
    { id: 'run' }, { id: `${run().id}\n` }, { flowId: 'other' }, { versionId: '' },
    { executionGeneration: 0 }, { executionGeneration: '1' }, { executionGeneration: Number.MAX_SAFE_INTEGER + 1 },
    { snapshotHash: 'E'.repeat(64) }, { snapshotHash: null }, { status: '' }, { status: null }
  ])('refuses incomplete or invalid run scope (%#)', patch => {
    expect(rejectRunKey(run(patch), flowId)).toBe('')
    expect(readRejectObservation(observation(), run(patch), flowId)).toEqual({ state: 'unsupported' })
  })
  it('does not bind one flow’s run to another route', () => {
    expect(rejectRunKey(run(), 'f0b9850b-1101-435d-8cd2-94e7ca0bfe02')).toBe('')
  })
})

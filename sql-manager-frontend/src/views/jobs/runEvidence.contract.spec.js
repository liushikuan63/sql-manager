import { describe, expect, it } from 'vitest'
import { readEvidenceObservation } from './runEvidence'

const row = (overrides = {}) => ({
  phase: 'BASELINE',
  adapter: 'COUNT_PK_DIGEST',
  verdictClass: 'OBSERVED',
  observation: { count: 2, pkDigest: 'a'.repeat(64), pkDigestAlgo: 'SHA-256', sampledAt: '2026-12-11T00:00:00Z' },
  ...overrides
})
const payload = rows => ({ data: { runId: 'r', generation: 1, rows } })

describe('target evidence contract', () => {
  it('never invents evidence from an unrecognized payload', () => {
    expect(readEvidenceObservation(null)).toEqual({ state: 'unavailable' })
    expect(readEvidenceObservation({ data: {} })).toEqual({ state: 'unavailable' })
    expect(readEvidenceObservation({ data: { rows: 'one' } })).toEqual({ state: 'unavailable' })
  })

  it('reports an empty list as empty rather than observed', () => {
    expect(readEvidenceObservation(payload([]))).toEqual({ state: 'empty' })
  })

  it('maps a known row and drops unknown phases or verdicts', () => {
    const observation = readEvidenceObservation(payload([
      row(),
      row({ phase: 'MIDDLE' }),
      row({ verdictClass: 'GUESSED' })
    ]))
    expect(observation.state).toBe('available')
    expect(observation.rows).toHaveLength(1)
    expect(observation.rows[0].count).toBe(2)
    expect(observation.rows[0].pkDigest).toBe('a'.repeat(64))
  })

  it('keeps a non-hash digest and a missing count as null instead of coercing them', () => {
    const observation = readEvidenceObservation(payload([row({
      observation: { count: '2', pkDigest: 'not-a-hash', sampledAt: 'x' }
    })]))
    expect(observation.rows[0].count).toBeNull()
    expect(observation.rows[0].pkDigest).toBeNull()
    expect(observation.rows[0].sampledAt).toBe('x')
  })
})

import { describe, expect, it } from 'vitest'
import { parseEtlJson } from '@/utils/etlJson'
import { checkpointCursorText, readCheckpointObservation } from './runCheckpoint'

const runId = '30000000-0000-0000-0000-000000000001'
const hash = 'a'.repeat(64)
const view = (overrides = {}) => ({
  stateVersion: 1,
  cursor: { cols: ['id'], typeTags: ['INT64'], values: ['42'] },
  cursorHash: hash,
  committedGeneration: 7,
  committedRunId: runId,
  committedAt: '2026-12-11T00:00:00Z',
  ...overrides
})
const payload = data => ({ data })

describe('checkpoint observation contract', () => {
  it('marks a flow without a watermark as absent', () => {
    expect(readCheckpointObservation(payload({ watermark: false, loaded: null, committed: null })))
      .toEqual({ state: 'absent' })
  })

  it('never invents a checkpoint from an unrecognized payload', () => {
    expect(readCheckpointObservation(null)).toEqual({ state: 'unavailable' })
    expect(readCheckpointObservation(payload({ loaded: null, committed: null }))).toEqual({ state: 'unavailable' })
    expect(readCheckpointObservation(payload({ watermark: 'true' }))).toEqual({ state: 'unavailable' })
  })

  it('accepts an exact committed view and renders the cursor deterministically', () => {
    const observation = readCheckpointObservation(payload({ watermark: true, loaded: null, committed: view() }))
    expect(observation.state).toBe('available')
    expect(observation.committed.committedRunId).toBe(runId)
    expect(checkpointCursorText(observation.committed)).toBe('id=42')
    expect(checkpointCursorText({ cols: ['id', 'name'], values: [1, null] })).toBe('id=1, name=NULL')
  })

  it('preserves exact numeric cursor text from the ETL JSON parser', () => {
    const cursor = parseEtlJson('{"cols":["id","price"],"typeTags":["INT64","DECIMAL"],"values":[9007199254740993,12.50]}')
    const observation = readCheckpointObservation(payload({ watermark: true, loaded: null, committed: view({ cursor }) }))
    expect(checkpointCursorText(observation.committed)).toBe('id=9007199254740993, price=12.50')
  })

  it('only treats explicit nulls as an empty checkpoint', () => {
    for (const data of [{ loaded: null }, { committed: null }, { loaded: {}, committed: null }]) {
      expect(readCheckpointObservation(payload({ watermark: true, ...data })).state).toBe('unavailable')
    }
  })

  it('keeps loaded and committed separate instead of borrowing one for the other', () => {
    const observation = readCheckpointObservation(payload({ watermark: true, loaded: view(), committed: null }))
    expect(observation.loaded.committedGeneration).toBe(7)
    expect(observation.committed).toBeNull()
  })

  it('rejects a cursor whose arrays disagree, an unknown type tag or a non-hash', () => {
    for (const invalid of [
      view({ cursor: { cols: ['id', 'name'], typeTags: ['INT64'], values: [1, 2] } }),
      view({ cursor: { cols: ['id'], typeTags: ['MONEY'], values: [1] } }),
      view({ cursor: { cols: [], typeTags: [], values: [] } }),
      view({ cursorHash: 'not-a-hash' }),
      view({ committedRunId: 'not-a-uuid' }),
      view({ committedGeneration: 0 }),
      view({ stateVersion: 2 })
    ]) {
      const observation = readCheckpointObservation(payload({ watermark: true, loaded: null, committed: invalid }))
      expect(observation.state).toBe('unavailable')
      expect(observation.committed).toBeNull()
    }
  })
})

import { isEtlExactNumber } from '@/utils/etlJson'

// EXP-13C: strict, read-only view of the backend checkpoint response. A missing field is never
// filled in locally: an unrecognized shape is reported as unavailable, not as an empty checkpoint.
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i
const HASH = /^[0-9a-f]{64}$/
const TYPE_TAGS = new Set(['INT64', 'DECIMAL', 'STRING', 'BINARY', 'BOOLEAN', 'DATE', 'TIME', 'LOCAL_DATETIME', 'INSTANT'])

function cursorView(value) {
  if (!value || typeof value !== 'object') return null
  const { cursor, cursorHash, committedRunId, committedAt, committedGeneration, stateVersion } = value
  if (!cursor || typeof cursor !== 'object') return null
  const { cols, typeTags, values } = cursor
  if (!Array.isArray(cols) || !Array.isArray(typeTags) || !Array.isArray(values)) return null
  if (!cols.length || cols.length > 8 || cols.length !== typeTags.length || cols.length !== values.length) return null
  if (!cols.every(name => typeof name === 'string' && name.length > 0 && name.length <= 128)) return null
  if (!typeTags.every(tag => TYPE_TAGS.has(tag))) return null
  const cursorValues = values.map(item => isEtlExactNumber(item) ? item.text : item)
  if (!cursorValues.every(item => item === null || typeof item === 'string' || typeof item === 'boolean' || Number.isFinite(item))) return null
  if (typeof cursorHash !== 'string' || !HASH.test(cursorHash)) return null
  if (typeof committedRunId !== 'string' || !UUID.test(committedRunId)) return null
  if (typeof committedAt !== 'string' || committedAt.length === 0 || committedAt.length > 64) return null
  if (!Number.isInteger(committedGeneration) || committedGeneration < 1) return null
  if (stateVersion !== 1) return null
  return {
    cols: [...cols],
    values: cursorValues,
    cursorHash,
    committedRunId,
    committedAt,
    committedGeneration,
    stateVersion
  }
}

export function readCheckpointObservation(payload) {
  const data = payload?.data
  if (!data || typeof data !== 'object' || typeof data.watermark !== 'boolean') return { state: 'unavailable' }
  if (!data.watermark) return { state: 'absent' }
  const loaded = cursorView(data.loaded)
  const committed = cursorView(data.committed)
  if ((data.loaded !== null && !loaded) || (data.committed !== null && !committed)) {
    return { state: 'unavailable', loaded: null, committed: null }
  }
  return { state: 'available', loaded, committed }
}

/** A stable, readable cursor rendering; values are already bounded by the backend. */
export function checkpointCursorText(view) {
  if (!view) return ''
  return view.cols.map((name, index) => `${name}=${view.values[index] === null ? 'NULL' : view.values[index]}`).join(', ')
}

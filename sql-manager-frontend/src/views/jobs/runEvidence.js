// EXP-16A: strict read-only view of target evidence. Unknown phases/verdicts are dropped rather
// than rendered as if they were observations.
const PHASES = new Set(['BASELINE', 'RECHECK'])
const VERDICTS = new Set(['OBSERVED', 'INSUFFICIENT', 'UNAVAILABLE'])

function rowView(row) {
  if (!row || typeof row !== 'object' || !PHASES.has(row.phase) || !VERDICTS.has(row.verdictClass)) return null
  const observation = row.observation && typeof row.observation === 'object' ? row.observation : {}
  return {
    phase: row.phase,
    verdictClass: row.verdictClass,
    count: Number.isInteger(observation.count) ? observation.count : null,
    pkDigest: typeof observation.pkDigest === 'string' && /^[0-9a-f]{64}$/.test(observation.pkDigest)
      ? observation.pkDigest : null,
    sampledAt: typeof observation.sampledAt === 'string' ? observation.sampledAt : ''
  }
}

export function readEvidenceObservation(payload) {
  const data = payload?.data
  if (!data || !Array.isArray(data.rows)) return { state: 'unavailable' }
  const rows = data.rows.map(rowView).filter(Boolean)
  return rows.length ? { state: 'available', rows } : { state: 'empty' }
}

// These are per-target transaction outcomes, not live observations of the table.
// A batch count on a failed transaction is an attempt, never a committed row count.
export function readSinkReceipts(rows) {
  if (!Array.isArray(rows) || !rows.length || rows.length > 8) return []
  const ids = new Set()
  const receipts = []
  for (const row of rows) {
    if (typeof row?.nodeId !== 'string' || !row.nodeId.trim() || row.nodeId.length > 128
        || ids.has(row.nodeId) || row.commitOrder !== receipts.length + 1) return []
    ids.add(row.nodeId)
    const committed = row.status === 'COMMITTED' && row.targetState === 'COMMITTED'
    let label = 'dfFacts.unknown'
    if (committed) label = 'dfFacts.committed'
    else if (row.status === 'FAILED' && row.targetState === 'ROLLED_BACK') label = 'dfFacts.rolledBack'
    else if (['NOT_STARTED', 'FAILED'].includes(row.status) && row.targetState === 'NOT_STARTED') label = 'dfFacts.notStarted'
    receipts.push({ nodeId: row.nodeId, order: row.commitOrder, label, readRows: row.readRows,
      committedRows: committed ? row.batchedRows : null })
  }
  return receipts
}

export function idempotentEvidenceKey(runId) {
  const crypto = globalThis.crypto
  if (!crypto?.getRandomValues) throw new Error('ETL_EVIDENCE_UNAVAILABLE')
  const bytes = new Uint8Array(24)
  crypto.getRandomValues(bytes)
  return `evidence-${runId}-${Array.from(bytes, byte => byte.toString(16).padStart(2, '0')).join('')}`
}

export function evidenceErrorMessage(error, t) {
  const status = error?.response?.status ?? error?.code
  if (status === 401) return t('jobs.evidence.errors.auth')
  if (status === 403) return t('jobs.evidence.errors.forbidden')
  if (status === 404) return t('jobs.evidence.errors.notFound')
  if (status === 409) return t('jobs.evidence.errors.conflict')
  if (status === 422) return t('jobs.evidence.errors.invalid')
  if (status === 503) return t('jobs.evidence.errors.service')
  return t('jobs.evidence.errors.read')
}

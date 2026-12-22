/** Strict presentation contract for the independent role; PRIMARY keeps its six-field contract. */
const emptySha256 = 'e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855'
const object = value => value !== null && typeof value === 'object' && !Array.isArray(value)
const exactKeys = (value, keys) => object(value) && Object.keys(value).sort().join(',') === [...keys].sort().join(',')
const hash = value => typeof value === 'string' && value.length === 64 && /^[0-9a-f]{64}$/.test(value)
const uuid = value => typeof value === 'string' && value.length === 36
  && /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.test(value)
const integer = (value, min, max) => Number.isSafeInteger(value) && value >= min && value <= max
const descriptorKeys = ['schemaVersion', 'role', 'format', 'runId', 'generation', 'snapshotHash', 'storageIdentity',
  'nodeId', 'ruleIndex', 'fieldIndex', 'recordSchemaHash', 'artifactId', 'mainArtifactId', 'rowCount', 'sizeBytes', 'sha256']

/** Terminal and unresolved primary states remain valid scopes for independent REJECT reads. */
export function rejectRunKey(run, flowId) {
  if (!object(run) || !uuid(run.id) || !uuid(run.flowId) || run.flowId !== flowId || !uuid(run.versionId)
    || !integer(run.executionGeneration, 1, Number.MAX_SAFE_INTEGER) || !hash(run.snapshotHash)
    || typeof run.status !== 'string' || !run.status) return ''
  return JSON.stringify([run.id, run.flowId, run.versionId, run.executionGeneration, run.snapshotHash, run.status])
}

function validDescriptor(value, run) {
  return exactKeys(value, descriptorKeys) && value.schemaVersion === 1 && value.role === 'REJECT'
    && value.format === 'NDJSON_ENVELOPE_V1' && value.runId === run.id && value.generation === run.executionGeneration
    && value.snapshotHash === run.snapshotHash && hash(value.storageIdentity) && hash(value.recordSchemaHash)
    && typeof value.nodeId === 'string' && value.nodeId.length <= 128 && !/[\r\n]/.test(value.nodeId)
    && /^[A-Za-z_][A-Za-z0-9_-]{0,127}$/.test(value.nodeId)
    && value.ruleIndex === 0 && (value.fieldIndex === null || integer(value.fieldIndex, 0, 255))
    && hash(value.artifactId) && hash(value.mainArtifactId) && value.artifactId !== value.mainArtifactId
    && integer(value.rowCount, 0, 100000) && integer(value.sizeBytes, 0, 67108864) && hash(value.sha256)
    && (value.rowCount === 0) === (value.sizeBytes === 0)
    && (value.rowCount !== 0 || value.sha256 === emptySha256)
}

export function readRejectObservation(value, run, flowId) {
  if (value === null) return Object.freeze({ state: 'unavailable' })
  if (!rejectRunKey(run, flowId) || !exactKeys(value, ['schemaVersion', 'status', 'artifact'])
    || value.schemaVersion !== 1 || !['CONFIRMED', 'NOT_PUBLISHED', 'UNKNOWN'].includes(value.status)
    || value.status === 'NOT_PUBLISHED' && value.artifact !== null
    || value.status === 'CONFIRMED' && value.artifact === null
    || value.artifact !== null && !validDescriptor(value.artifact, run)) return Object.freeze({ state: 'unsupported' })
  return Object.freeze({ state: 'available', status: value.status,
    artifact: value.artifact === null ? null : Object.freeze({ ...value.artifact }) })
}

const replayTypes = ['STRING', 'INT64', 'DECIMAL', 'BOOLEAN', 'BINARY', 'DATE', 'TIME', 'LOCAL_DATETIME', 'INSTANT']

/** A legacy list can still be read, but cannot authorize navigation or target writes. */
export function readRejectPage(data, { runId, artifactId, afterLine, limit, total }) {
  if (!object(data) || (data.runId != null && data.runId !== runId)
    || !Array.isArray(data.records) || data.records.length > limit) return null
  let last = afterLine
  for (const row of data.records) {
    if (!object(row) || !integer(row.lineNumber, last + 1, 100000)) return null
    last = row.lineNumber
  }
  const legacy = data.artifactId == null && data.nextAfterLine == null && data.hasMore == null
  if (legacy && afterLine === 0) return { records: data.records, total, hasMore: false, fields: [] }
  if (!hash(artifactId) || data.artifactId !== artifactId || data.nextAfterLine !== last
    || typeof data.hasMore !== 'boolean' || (data.hasMore && last === afterLine)
    || !integer(data.total, last, 100000) || (total != null && data.total !== total)
    || data.hasMore !== (last < data.total)) return null
  const fields = data.replayFields
  const supported = data.replaySupported === true && !data.replayUnavailableReason
    && Array.isArray(fields) && fields.length > 0 && fields.length <= 256
    && fields.every(field => object(field) && typeof field.name === 'string' && field.name.trim()
      && replayTypes.includes(field.type) && typeof field.nullable === 'boolean')
    && new Set(fields.map(field => field.name)).size === fields.length
  return {
    records: data.records, total: data.total, hasMore: data.hasMore, nextAfterLine: last,
    fields: supported ? fields : [],
    reason: typeof data.replayUnavailableReason === 'string' && /^[A-Z0-9_]{1,96}$/.test(data.replayUnavailableReason)
      ? data.replayUnavailableReason : ''
  }
}

/** Never round the user's INT64 or DECIMAL through a JavaScript Number. */
export function replayPatchValue(field, value, setNull, setEmpty = false) {
  if (!field || !replayTypes.includes(field.type)) return undefined
  if (setEmpty) return field.type === 'STRING' && !setNull ? '' : undefined
  if (setNull) return field.nullable === true ? null : undefined
  if (typeof value !== 'string' || value === '') return undefined
  switch (field.type) {
    case 'BOOLEAN': return value === 'true' ? true : value === 'false' ? false : undefined
    case 'INT64': {
      if (!/^(?:0|-?[1-9]\d{0,18})$/.test(value)) return undefined
      const n = BigInt(value)
      return n >= BigInt('-9223372036854775808') && n <= BigInt('9223372036854775807') ? value : undefined
    }
    case 'DECIMAL': {
      if (!/^-?(?:0|[1-9]\d*)(?:\.\d+)?$/.test(value)) return undefined
      const [whole, fraction = ''] = value.replace(/^-/, '').split('.')
      if (field.scale != null && fraction.length > field.scale) return undefined
      if (field.precision != null && whole !== '0' && whole.length > field.precision - (field.scale ?? 0)) return undefined
      return value
    }
    case 'STRING': return field.maxLength != null && Array.from(value).length > field.maxLength ? undefined : value
    default: return value
  }
}

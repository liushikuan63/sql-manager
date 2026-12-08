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

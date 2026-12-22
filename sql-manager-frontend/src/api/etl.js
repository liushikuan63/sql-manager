/** ETL P1: request already unwraps Result.data; errors are rendered by the caller. */
import request from '@/utils/request'
import { translate } from '@/i18n'

const segment = value => encodeURIComponent(value)
const flows = '/etl/flows'
const flowPath = id => `${flows}/${segment(id)}`
const files = '/etl/files'
const uuidPattern = /^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$/

export function isEtlUuid(value) {
  return typeof value === 'string' && value.length === 36 && uuidPattern.test(value)
}

// Download routes accept canonical identities, never encoded path fragments or query strings.
function artifactRunSegment(value) {
  if (!isEtlUuid(value)) {
    throw new TypeError('ETL_ARTIFACT_INVALID_ARGUMENT')
  }
  return value.toLowerCase()
}
function artifactSegment(value) {
  if (typeof value !== 'string' || value.length !== 64 || !/^[0-9a-f]{64}$/.test(value)) {
    throw new TypeError('ETL_ARTIFACT_INVALID_ARGUMENT')
  }
  return value
}

/** File bytes are sent unchanged; the caller owns the frozen upload and retry key. */
export async function uploadEtlFile(file, idempotencyKey, sizeBytes, sha256, { signal } = {}) {
  try {
    return await request({ url: files, method: 'post', data: file, timeout: 300000,
      headers: { 'Content-Type': 'application/octet-stream', 'Idempotency-Key': idempotencyKey, 'X-File-Size': String(sizeBytes), 'X-File-SHA256': sha256.toLowerCase() },
      ...(signal ? { signal } : {}), silent: true })
  } catch (error) {
    // Keep the original status, payload and caller-owned key for read-only reconciliation.
    if (!error.response && ['ECONNABORTED', 'ETIMEDOUT'].includes(error.code)) {
      error.message = translate('dfDeploy.clientTimeout')
    }
    throw error
  }
}

export function getEtlFileUpload(idempotencyKey, { signal } = {}) {
  return request({ url: `${files}/upload`, method: 'get', headers: { 'Idempotency-Key': idempotencyKey }, ...(signal ? { signal } : {}), silent: true })
}

export function getEtlFile(assetId, { signal } = {}) {
  return request({ url: `${files}/${segment(assetId)}`, method: 'get', ...(signal ? { signal } : {}), silent: true })
}

export function getFlows(params = { page: 1, pageSize: 20 }) {
  return request({ url: flows, method: 'get', params, silent: true })
}

export function getFlow(id) {
  return request({ url: flowPath(id), method: 'get', silent: true })
}

export function createFlow(data, idempotencyKey) {
  return request({ url: flows, method: 'post', data, headers: { 'Idempotency-Key': idempotencyKey }, silent: true })
}

export function importFlow(data, idempotencyKey) {
  return request({ url: `${flows}/import`, method: 'post', data, headers: { 'Idempotency-Key': idempotencyKey }, silent: true })
}

export function exportFlow(id) {
  return request({ url: `${flowPath(id)}/export`, method: 'get', silent: true })
}

export function cloneFlow(id, data, idempotencyKey) {
  return request({ url: `${flowPath(id)}/clone`, method: 'post', data, headers: { 'Idempotency-Key': idempotencyKey }, silent: true })
}

export function restoreFlowVersion(id, versionId, data, idempotencyKey) {
  return request({ url: `${flowPath(id)}/versions/${segment(versionId)}/restore`, method: 'post', data,
    headers: { 'Idempotency-Key': idempotencyKey }, silent: true })
}

export function saveFlowDraft(id, data) {
  return request({ url: `${flowPath(id)}/draft`, method: 'put', data, silent: true })
}

// Never echo the projection, SQL, or the editable draft into a DDL request.
function targetTableScope({ expectedRevision, environmentCode, nodeId }) {
  if (!Number.isSafeInteger(expectedRevision) || expectedRevision < 0 || typeof environmentCode !== 'string'
    || !environmentCode.trim() || typeof nodeId !== 'string' || !nodeId.trim()) throw new TypeError('ETL_TABLE_CREATION_INVALID')
  return { expectedRevision, environmentCode, nodeId }
}

export function previewTargetTable(id, scope) {
  return request({ url: `${flowPath(id)}/target-table/preview`, method: 'post', data: targetTableScope(scope), silent: true })
}

export function createTargetTable(id, data, idempotencyKey) {
  const { planHash, confirm } = data
  if (confirm !== true || typeof planHash !== 'string' || !/^[a-f0-9]{64}$/.test(planHash)
    || typeof idempotencyKey !== 'string' || !idempotencyKey.trim()) throw new TypeError('ETL_TABLE_CREATION_INVALID')
  return request({ url: `${flowPath(id)}/target-table/create`, method: 'post', data: { ...targetTableScope(data), planHash, confirm },
    headers: { 'Idempotency-Key': idempotencyKey }, silent: true })
}

export function validateFlow(id, expectedRevision, environmentCode) {
  return request({ url: `${flowPath(id)}/validate`, method: 'post',
    data: { expectedRevision, ...(environmentCode == null ? {} : { environmentCode }) }, silent: true })
}

/** B04: read-only unsaved draft contract check & preview preflight compilation. */
export function validateDraftDefinition(definition) {
  return request({ url: '/etl/drafts/validate', method: 'post', data: { definition }, silent: true })
}

export function compileDraftPreview(definition, nodeId, budgets) {
  return request({ url: '/etl/drafts/preview-compile', method: 'post',
    data: { definition, nodeId, ...(budgets ? { budgets } : {}) }, silent: true })
}

/** B08: read-only ETL engine runtime metrics (schema version, worker pool, notify channel). */
export function getEtlRuntimeMetrics() {
  return request({ url: '/etl/runtime/metrics', method: 'get', silent: true })
}

/** Deployment identity is read-only; an unresolved deployment never becomes a fabricated code. */
export function getEtlEnvironment() {
  return request({ url: '/etl/environment', method: 'get', silent: true })
}

/** Ref mode resolves a data-source name inside this deployment; passwords/usernames are never returned. */
export function resolveEtlDataSource(ref) {
  return request({ url: '/etl/environment/resolve', method: 'post', data: { ref }, silent: true })
}

/** Read-only revalidation of a frozen version; it never creates a draft revision or modifies the version. */
export function validateFlowVersion(id, versionId, environmentCode) {
  return request({ url: `${flowPath(id)}/versions/${segment(versionId)}/validate`, method: 'post',
    data: environmentCode == null ? {} : { environmentCode }, silent: true })
}

export function publishFlow(id, data, idempotencyKey) {
  return request({ url: `${flowPath(id)}/publish`, method: 'post', data, headers: { 'Idempotency-Key': idempotencyKey }, silent: true })
}

export function getFlowVersions(id, params = { page: 1, pageSize: 20 }) {
  return request({ url: `${flowPath(id)}/versions`, method: 'get', params, silent: true })
}

export function getFlowVersion(id, versionId) {
  return request({ url: `${flowPath(id)}/versions/${segment(versionId)}`, method: 'get', silent: true })
}

/** Read-only promotion diff against a target flow's published version. */
export function diffFlowPromotion(data) {
  return request({ url: `${flows}/promotion/diff`, method: 'post', data, silent: true })
}

/** EXP-14A read-only schema diff: the draft is compiled in memory and never persisted. */
export function diffFlowSchema(id, data) {
  return request({ url: `${flowPath(id)}/schema-diff`, method: 'post', data, silent: true })
}

/** Append an immutable RELEASE record for an already published version. */
export function createFlowRelease(id, data, idempotencyKey) {
  return request({ url: `${flowPath(id)}/releases`, method: 'post', data, headers: { 'Idempotency-Key': idempotencyKey }, silent: true })
}

export function getFlowReleases(id, params = { page: 1, pageSize: 20 }) {
  return request({ url: `${flowPath(id)}/releases`, method: 'get', params, silent: true })
}

/** Append an immutable ROLLBACK record pointing the current release at a RELEASE record. */
export function rollbackFlowRelease(id, releaseId, data, idempotencyKey) {
  return request({ url: `${flowPath(id)}/releases/${segment(releaseId)}/rollback`, method: 'post', data,
    headers: { 'Idempotency-Key': idempotencyKey }, silent: true })
}

export function getFlowRuns(id, params = { page: 1, pageSize: 20 }) {
  return request({ url: `${flowPath(id)}/runs`, method: 'get', params, silent: true })
}

export function getEtlRuns(params = { page: 1, pageSize: 20 }) {
  return request({ url: '/etl/runs', method: 'get', params, silent: true })
}

export function getEtlRun(runId) {
  return request({ url: `/etl/runs/${segment(runId)}`, method: 'get', silent: true })
}

/** A replay returns the original acceptance, not the run's current state. */
export function startFlowRun(id, data, idempotencyKey) {
  return request({ url: `${flowPath(id)}/runs`, method: 'post', data, headers: { 'Idempotency-Key': idempotencyKey }, silent: true })
}

export function cancelEtlRun(runId) {
  return request({ url: `/etl/runs/${segment(runId)}/cancel`, method: 'post', data: {}, silent: true })
}

export function getEtlRunArtifacts(runId, { signal } = {}) {
  return request({ url: `/etl/runs/${segment(runId)}/artifacts`, method: 'get', ...(signal ? { signal } : {}), silent: true })
}

/** EXP-13C: read-only checkpoint of one run (loaded cursor + this run's committed cursor). */
export function getEtlRunCheckpoint(runId, { signal } = {}) {
  return request({ url: `/etl/runs/${artifactRunSegment(runId)}/checkpoint`, method: 'get', ...(signal ? { signal } : {}), silent: true })
}

/** EXP-16A: read-only target evidence of one run. */
export function getEtlRunEvidence(runId, { signal } = {}) {
  return request({ url: `/etl/runs/${artifactRunSegment(runId)}/evidence`, method: 'get', ...(signal ? { signal } : {}), silent: true })
}

/** Explicit bounded RECHECK; no status transition or target unlock is performed. */
export function observeEtlRunEvidence(runId, idempotencyKey, { signal } = {}) {
  return request({ url: `/etl/runs/${artifactRunSegment(runId)}/evidence/observe`, method: 'post', data: { phase: 'RECHECK' },
    headers: { 'Idempotency-Key': idempotencyKey }, ...(signal ? { signal } : {}), silent: true })
}

export function downloadEtlArtifact(runId, artifactId, { signal } = {}) {
  return request({ url: `/etl/runs/${artifactRunSegment(runId)}/artifacts/${artifactSegment(artifactId)}/download`, method: 'get', responseType: 'blob', ...(signal ? { signal } : {}), silent: true })
}

/** Independent durable role observation; null is historical absence, not zero rows. */
export function getEtlRunRejectArtifact(runId, { signal } = {}) {
  return request({ url: `/etl/runs/${artifactRunSegment(runId)}/reject-artifact`, method: 'get', ...(signal ? { signal } : {}), silent: true })
}

export function downloadEtlRejectArtifact(runId, artifactId, { signal } = {}) {
  return request({ url: `/etl/runs/${artifactRunSegment(runId)}/reject-artifact/${artifactSegment(artifactId)}/download`, method: 'get', responseType: 'blob', ...(signal ? { signal } : {}), silent: true })
}

function previewIdSegment(value) {
  if (!isEtlUuid(value)) {
    throw new TypeError('ETL_PREVIEW_INVALID_ARGUMENT')
  }
  return value.toLowerCase()
}

export function startFlowPreview(flowId, data, idempotencyKey, { signal } = {}) {
  return request({ url: `${flowPath(previewIdSegment(flowId))}/previews`, method: 'post', data,
    headers: { 'Idempotency-Key': idempotencyKey }, ...(signal ? { signal } : {}), silent: true })
}

export function getFlowPreview(flowId, previewId, { signal } = {}) {
  return request({ url: `${flowPath(previewIdSegment(flowId))}/previews/${previewIdSegment(previewId)}`, method: 'get',
    ...(signal ? { signal } : {}), silent: true })
}

export function cancelFlowPreview(flowId, previewId, { signal } = {}) {
  return request({ url: `${flowPath(previewIdSegment(flowId))}/previews/${previewIdSegment(previewId)}/cancel`, method: 'post',
    data: {}, ...(signal ? { signal } : {}), silent: true })
}

/** EXP-14B read-only field lineage of one published version; never writes or starts work. */
export function getFlowLineage(id, params = {}) {
  return request({ url: `${flowPath(id)}/lineage`, method: 'get', params, silent: true })
}

/** EXP-14B read-only field lineage bound to one run's frozen version identity. */
export function getEtlRunLineage(runId, params = {}) {
  return request({ url: `/etl/runs/${segment(runId)}/lineage`, method: 'get', params, silent: true })
}

/** R5-B3: silent credential listing for DAG secretRef autocomplete. */
export function listEtlSecrets(params = { scopeType: 'GLOBAL' }) {
  const query = params && params.scopeType ? params : { scopeType: 'GLOBAL', ...(params || {}) }
  return request({ url: '/secrets', method: 'get', params: query, silent: true })
}

/** R8-B12: Durable post-run reconciliation report bound to runId. */
export function getEtlRunReconciliation(runId, { signal } = {}) {
  return request({ url: `/etl/runs/${segment(runId)}/reconciliation`, method: 'get', ...(signal ? { signal } : {}), silent: true })
}

/** R8-B12: Trigger post-run reconciliation on demand for one run. */
export function triggerEtlRunReconciliation(runId) {
  return request({ url: `/etl/runs/${segment(runId)}/reconciliation`, method: 'post', data: {}, silent: true })
}

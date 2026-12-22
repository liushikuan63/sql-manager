import { beforeEach, describe, expect, it, vi } from 'vitest'
import request from '@/utils/request'
import { getFlows, getFlow, createFlow, importFlow, exportFlow, cloneFlow, restoreFlowVersion, saveFlowDraft, validateFlow, validateFlowVersion, publishFlow, diffFlowPromotion, createFlowRelease, getFlowReleases, rollbackFlowRelease, getFlowVersions, getFlowVersion, getFlowRuns, getEtlRuns, getEtlRun, startFlowRun, cancelEtlRun, uploadEtlFile, getEtlFileUpload, getEtlFile, getEtlRunArtifacts, downloadEtlArtifact, getEtlRunRejectArtifact, downloadEtlRejectArtifact, startFlowPreview, getFlowPreview, cancelFlowPreview, getEtlEnvironment, resolveEtlDataSource } from './etl'
import { getSourceColumns } from './datasource'

vi.mock('@/utils/request', () => ({ default: vi.fn() }))

beforeEach(() => request.mockReset())
describe('ETL P1 HTTP contract', () => {
  it('requests global run pages and literal filters through the metadata endpoint', async () => {
    const result = { page: 3, pageSize: 20, total: 41, records: [] }
    request.mockResolvedValue(result)
    const params = Object.freeze({ page: 3, pageSize: 20, query: '100%_! order', status: 'FAILED' })
    expect(await getEtlRuns(params)).toBe(result)
    expect(request).toHaveBeenLastCalledWith({ url: '/etl/runs', method: 'get', params, silent: true })
    expect(request.mock.calls.at(-1)[0].params).toBe(params)
    await getEtlRuns()
    expect(request).toHaveBeenLastCalledWith({ url: '/etl/runs', method: 'get', params: { page: 1, pageSize: 20 }, silent: true })
  })
  it('passes unwrapped pagination and encoded UUID path segments through unchanged', async () => {
    const page = { page: 2, pageSize: 20, total: 0, records: [] }
    request.mockResolvedValue(page)
    expect(await getFlows({ page: 2, pageSize: 20 })).toBe(page)
    expect(request).toHaveBeenLastCalledWith({ url: '/etl/flows', method: 'get', params: { page: 2, pageSize: 20 }, silent: true })
    await getFlow('id/segment')
    expect(request).toHaveBeenLastCalledWith({ url: '/etl/flows/id%2Fsegment', method: 'get', silent: true })
  })
  it('sends exact write bodies with caller-owned idempotency keys, never inventing a retry key', async () => {
    const body = Object.freeze({ name: 'draft', description: '', definition: { protocolVersion: 1, nodes: [], edges: [] } })
    await createFlow(body, 'etl-original-key')
    expect(request).toHaveBeenLastCalledWith({ url: '/etl/flows', method: 'post', data: body, headers: { 'Idempotency-Key': 'etl-original-key' }, silent: true })
    await saveFlowDraft('flow-1', { expectedRevision: 2, ...body })
    expect(request).toHaveBeenLastCalledWith({ url: '/etl/flows/flow-1/draft', method: 'put', data: { expectedRevision: 2, ...body }, silent: true })
    await validateFlow('flow-1', 3)
    expect(request).toHaveBeenLastCalledWith({ url: '/etl/flows/flow-1/validate', method: 'post', data: { expectedRevision: 3 }, silent: true })
    await validateFlow('flow-1', 4, 'dev')
    expect(request).toHaveBeenLastCalledWith({ url: '/etl/flows/flow-1/validate', method: 'post', data: { expectedRevision: 4, environmentCode: 'dev' }, silent: true })
    await publishFlow('flow-1', { expectedRevision: 3 }, 'publish-key')
    expect(request).toHaveBeenLastCalledWith({ url: '/etl/flows/flow-1/publish', method: 'post', data: { expectedRevision: 3 }, headers: { 'Idempotency-Key': 'publish-key' }, silent: true })
    const published = Object.freeze({ expectedRevision: 4, environmentCode: 'dev' })
    await publishFlow('flow-1', published, 'publish-env-key')
    expect(request).toHaveBeenLastCalledWith({ url: '/etl/flows/flow-1/publish', method: 'post', data: published, headers: { 'Idempotency-Key': 'publish-env-key' }, silent: true })
    expect(request.mock.calls.at(-1)[0].data).toBe(published)
  })
  it('reads deployment identity and resolves a name through the environment routes', async () => {
    const environment = { code: 'dev', name: 'Development', resolution: 'DATA_SOURCE_NAME' }
    request.mockResolvedValueOnce(environment)
    expect(await getEtlEnvironment()).toBe(environment)
    expect(request).toHaveBeenLastCalledWith({ url: '/etl/environment', method: 'get', silent: true })
    const resolved = { ref: 'prod-main', dataSource: { id: 42, name: 'prod-main', dbType: 'POSTGRESQL', host: 'db.internal', port: 5432, dbName: 'orders' }, configurationHash: 'a'.repeat(64) }
    request.mockResolvedValueOnce(resolved)
    expect(await resolveEtlDataSource('prod-main')).toBe(resolved)
    expect(request).toHaveBeenLastCalledWith({ url: '/etl/environment/resolve', method: 'post', data: { ref: 'prod-main' }, silent: true })
  })
  it('revalidates a published version read-only with an optional environment code', async () => {
    const result = { valid: true, versionId: 'version/2', draftRevision: 3, matchesStoredBinding: false }
    request.mockResolvedValueOnce(result)
    expect(await validateFlowVersion('flow/1', 'version/2', 'dev')).toBe(result)
    expect(request).toHaveBeenLastCalledWith({ url: '/etl/flows/flow%2F1/versions/version%2F2/validate', method: 'post', data: { environmentCode: 'dev' }, silent: true })
    await validateFlowVersion('flow-1', 'version-1')
    expect(request).toHaveBeenLastCalledWith({ url: '/etl/flows/flow-1/versions/version-1/validate', method: 'post', data: {}, silent: true })
    const error = Object.assign(new Error('ETL_ENVIRONMENT_BINDING_CORRUPT'), { response: { status: 503 } })
    request.mockRejectedValueOnce(error)
    await expect(validateFlowVersion('flow-1', 'version-1', 'prod')).rejects.toBe(error)
  })
  it('uses separate paginated histories and snapshot/run detail endpoints', async () => {
    await getFlowVersions('flow-1')
    expect(request).toHaveBeenLastCalledWith({ url: '/etl/flows/flow-1/versions', method: 'get', params: { page: 1, pageSize: 20 }, silent: true })
    await getFlowVersion('flow-1', 'v/2')
    expect(request).toHaveBeenLastCalledWith({ url: '/etl/flows/flow-1/versions/v%2F2', method: 'get', silent: true })
    await getFlowRuns('flow-1', { page: 3, pageSize: 20 })
    expect(request).toHaveBeenLastCalledWith({ url: '/etl/flows/flow-1/runs', method: 'get', params: { page: 3, pageSize: 20 }, silent: true })
    await getEtlRun('run-1')
    expect(request).toHaveBeenLastCalledWith({ url: '/etl/runs/run-1', method: 'get', silent: true })
  })
  it('preserves portable envelopes, CAS revisions and caller keys for lifecycle requests', async () => {
    const envelope = Object.freeze({ format: 'SQL_MANAGER_ETL_FLOW', formatVersion: 1, name: 'Imported', definition: {} })
    await importFlow(envelope, 'import-key')
    expect(request).toHaveBeenLastCalledWith({ url: '/etl/flows/import', method: 'post', data: envelope, headers: { 'Idempotency-Key': 'import-key' }, silent: true })
    expect(request.mock.calls.at(-1)[0].data).toBe(envelope)
    await exportFlow('flow/1')
    expect(request).toHaveBeenLastCalledWith({ url: '/etl/flows/flow%2F1/export', method: 'get', silent: true })
    const body = Object.freeze({ expectedRevision: 3, name: 'Copy' })
    await cloneFlow('flow/1', body, 'clone-key')
    expect(request).toHaveBeenLastCalledWith({ url: '/etl/flows/flow%2F1/clone', method: 'post', data: body, headers: { 'Idempotency-Key': 'clone-key' }, silent: true })
    await restoreFlowVersion('flow/1', 'version/2', { expectedRevision: 5 }, 'restore-key')
    expect(request).toHaveBeenLastCalledWith({ url: '/etl/flows/flow%2F1/versions/version%2F2/restore', method: 'post', data: { expectedRevision: 5 }, headers: { 'Idempotency-Key': 'restore-key' }, silent: true })
  })
  it('uses release and promotion routes with encoded segments and caller-owned keys', async () => {
    const promotion = Object.freeze({ source: { format: 'SQL_MANAGER_ETL_FLOW', formatVersion: 1, name: 'Flow', definition: {} }, targetFlowId: 'flow/1', limit: 200 })
    request.mockResolvedValueOnce({ identical: true, changes: [], truncated: false })
    expect(await diffFlowPromotion(promotion)).toEqual({ identical: true, changes: [], truncated: false })
    expect(request).toHaveBeenLastCalledWith({ url: '/etl/flows/promotion/diff', method: 'post', data: promotion, silent: true })
    expect(request.mock.calls.at(-1)[0].data).toBe(promotion)

    const releasePage = { page: 2, pageSize: 20, total: 0, records: [], currentReleaseId: null }
    request.mockResolvedValueOnce(releasePage)
    expect(await getFlowReleases('flow/1')).toBe(releasePage)
    expect(request).toHaveBeenLastCalledWith({ url: '/etl/flows/flow%2F1/releases', method: 'get', params: { page: 1, pageSize: 20 }, silent: true })
    await getFlowReleases('flow/1', { page: 2, pageSize: 50 })
    expect(request).toHaveBeenLastCalledWith({ url: '/etl/flows/flow%2F1/releases', method: 'get', params: { page: 2, pageSize: 50 }, silent: true })

    const release = Object.freeze({ expectedRevision: 3, versionId: 'version/1', source: { kind: 'MANUAL' } })
    await createFlowRelease('flow/1', release, 'release-key')
    expect(request).toHaveBeenLastCalledWith({ url: '/etl/flows/flow%2F1/releases', method: 'post', data: release, headers: { 'Idempotency-Key': 'release-key' }, silent: true })
    expect(request.mock.calls.at(-1)[0].data).toBe(release)

    const rollback = Object.freeze({ expectedRevision: 5 })
    await rollbackFlowRelease('flow/1', 'release/2', rollback, 'rollback-key')
    expect(request).toHaveBeenLastCalledWith({ url: '/etl/flows/flow%2F1/releases/release%2F2/rollback', method: 'post', data: rollback, headers: { 'Idempotency-Key': 'rollback-key' }, silent: true })
    expect(request.mock.calls.at(-1)[0].data).toBe(rollback)
  })
  it('sends the frozen version-only run body/key and strict empty cancellation body without a key', async () => {
    const body = Object.freeze({ versionId: '6ac2e052-98f4-4f6f-904f-d662f2c9197a' })
    const accepted = { id: 'run-1', status: 'QUEUED' }
    request.mockResolvedValueOnce(accepted)
    expect(await startFlowRun('flow-1', body, 'run-original-key')).toBe(accepted)
    expect(request).toHaveBeenLastCalledWith({ url: '/etl/flows/flow-1/runs', method: 'post', data: body, headers: { 'Idempotency-Key': 'run-original-key' }, silent: true })
    expect(request.mock.calls.at(-1)[0].data).toBe(body)
    await cancelEtlRun('run/1')
    expect(request).toHaveBeenLastCalledWith({ url: '/etl/runs/run%2F1/cancel', method: 'post', data: {}, silent: true })
    const conflict = Object.assign(new Error('ETL_RUN_COMMITTING'), { response: { status: 409 } })
    request.mockRejectedValueOnce(conflict)
    await expect(cancelEtlRun('run-1')).rejects.toBe(conflict)
  })
  it.each(['File', 'Blob'])('uploads raw %s bytes with lowercase digest, exact size and caller-owned key', async kind => {
    const bytes = kind === 'File' ? new File(['id\n1\n'], 'rows.csv', { type: 'text/csv' }) : new Blob(['id\n1\n'], { type: 'text/csv' })
    const sha256 = 'AB'.repeat(32)
    const metadata = { assetId: 'asset-1', sizeBytes: bytes.size, sha256: sha256.toLowerCase() }
    request.mockResolvedValue(metadata)
    expect(await uploadEtlFile(bytes, 'upload-original-key', bytes.size, sha256)).toBe(metadata)
    expect(request).toHaveBeenLastCalledWith({ url: '/etl/files', method: 'post', data: bytes, timeout: 300000,
      headers: { 'Content-Type': 'application/octet-stream', 'Idempotency-Key': 'upload-original-key', 'X-File-Size': String(bytes.size), 'X-File-SHA256': sha256.toLowerCase() }, silent: true })
    expect(request.mock.calls.at(-1)[0].data).toBe(bytes)
    await uploadEtlFile(bytes, 'upload-original-key', bytes.size, sha256)
    expect(request.mock.calls[1][0]).toEqual(request.mock.calls[0][0])
    expect(request.mock.calls[1][0].data).toBe(bytes)
  })
  it('reconciles by the same key, encodes asset IDs, forwards cancellation and preserves file errors', async () => {
    const controller = new AbortController()
    const bytes = new Blob(['rows'])
    await uploadEtlFile(bytes, 'same-key', bytes.size, 'a'.repeat(64), { signal: controller.signal })
    expect(request.mock.calls.at(-1)[0].signal).toBe(controller.signal)
    await getEtlFileUpload('same-key', { signal: controller.signal })
    expect(request).toHaveBeenLastCalledWith({ url: '/etl/files/upload', method: 'get', headers: { 'Idempotency-Key': 'same-key' }, signal: controller.signal, silent: true })
    await getEtlFile('asset/segment')
    expect(request).toHaveBeenLastCalledWith({ url: '/etl/files/asset%2Fsegment', method: 'get', silent: true })
    const error = Object.assign(new Error('ETL_FILE_INCOMPLETE'), { response: { status: 409 } })
    request.mockRejectedValueOnce(error)
    await expect(getEtlFileUpload('same-key')).rejects.toBe(error)
  })
  it('lists run artifacts and downloads only through encoded run-scoped blob requests', async () => {
    const controller = new AbortController()
    const metadata = [{ artifactId: 'a'.repeat(64), format: 'CSV', sizeBytes: 8, rowCount: 1 }]
    const blob = new Blob(['id\\r\\n1\\r\\n'], { type: 'text/csv;charset=UTF-8' })
    request.mockResolvedValueOnce(metadata)
    expect(await getEtlRunArtifacts('run/segment', { signal: controller.signal })).toBe(metadata)
    expect(request).toHaveBeenLastCalledWith({ url: '/etl/runs/run%2Fsegment/artifacts', method: 'get', signal: controller.signal, silent: true })
    request.mockResolvedValueOnce(blob)
    expect(await downloadEtlArtifact('0D161ABC-6641-452F-9F7B-FC62ED84EE39', 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa', { signal: controller.signal })).toBe(blob)
    expect(request).toHaveBeenLastCalledWith({ url: '/etl/runs/0d161abc-6641-452f-9f7b-fc62ed84ee39/artifacts/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/download', method: 'get', responseType: 'blob', signal: controller.signal, silent: true })
  })

  it('preserves backend semantic errors and uses actual column metadata query names', async () => {
    const error = Object.assign(new Error('ETL_PRIMARY_KEY_REQUIRED'), { response: { status: 422 } })
    request.mockRejectedValueOnce(error)
    await expect(validateFlow('flow-1', 0)).rejects.toBe(error)
    await getSourceColumns(4, 'mysql_catalog', 'orders')
    expect(request).toHaveBeenLastCalledWith({ url: '/sources/4/columns', method: 'get', params: { schema: 'mysql_catalog', table: 'orders' } })
  })
})


describe('independent REJECT HTTP contract', () => {
  const runId = '0d161abc-6641-452f-9f7b-fc62ed84ee39'
  const artifactId = 'a'.repeat(64)
  it('uses the frozen independent routes, preserves null and forwards abort without role or path options', async () => {
    const signal = new AbortController().signal
    request.mockResolvedValueOnce(null)
    expect(await getEtlRunRejectArtifact(runId, { signal })).toBeNull()
    expect(request).toHaveBeenLastCalledWith({ url: `/etl/runs/${runId}/reject-artifact`, method: 'get', signal, silent: true })
    const bytes = new Blob([], { type: 'application/x-ndjson' })
    request.mockResolvedValueOnce(bytes)
    expect(await downloadEtlRejectArtifact(runId, artifactId, { signal, role: 'PRIMARY', format: 'CSV', path: '/tmp/private' })).toBe(bytes)
    expect(request).toHaveBeenLastCalledWith({ url: `/etl/runs/${runId}/reject-artifact/${artifactId}/download`, method: 'get', responseType: 'blob', signal, silent: true })
  })
  it.each(['', 'run', '../run', `${runId}/extra`, `${runId}?role=ADMIN`, `${runId}\n`, `${runId}%2f`, null, 7])('refuses malformed run identity before either download request (%#)', value => {
    expect(() => getEtlRunRejectArtifact(value)).toThrow(TypeError)
    expect(() => downloadEtlRejectArtifact(value, artifactId)).toThrow(TypeError)
    expect(() => downloadEtlArtifact(value, artifactId)).toThrow(TypeError)
    expect(request).not.toHaveBeenCalled()
  })
  it.each(['', 'a', 'A'.repeat(64), 'a'.repeat(63), `${artifactId}/extra`, `${artifactId}?role=REJECT`, `${artifactId}\n`, null])('refuses malformed artifact identity before either download request (%#)', value => {
    expect(() => downloadEtlRejectArtifact(runId, value)).toThrow(TypeError)
    expect(() => downloadEtlArtifact(runId, value)).toThrow(TypeError)
    expect(request).not.toHaveBeenCalled()
  })

  it('routes node sample preview create, poll, and cancel requests with silent error handling and path validation', () => {
    const flowId = '11111111-1111-4111-8111-111111111111'
    const previewId = '22222222-2222-4222-8222-222222222222'
    const signal = new AbortController().signal
    startFlowPreview(flowId, { expectedRevision: 2, nodeId: 'step_1' }, 'idem-1', { signal })
    expect(request).toHaveBeenLastCalledWith({
      url: `/etl/flows/${flowId}/previews`,
      method: 'post',
      data: { expectedRevision: 2, nodeId: 'step_1' },
      headers: { 'Idempotency-Key': 'idem-1' },
      signal,
      silent: true
    })
    getFlowPreview(flowId, previewId, { signal })
    expect(request).toHaveBeenLastCalledWith({
      url: `/etl/flows/${flowId}/previews/${previewId}`,
      method: 'get',
      signal,
      silent: true
    })
    cancelFlowPreview(flowId, previewId, { signal })
    expect(request).toHaveBeenLastCalledWith({
      url: `/etl/flows/${flowId}/previews/${previewId}/cancel`,
      method: 'post',
      data: {},
      signal,
      silent: true
    })
    expect(() => startFlowPreview('', { expectedRevision: 1, nodeId: 'source' }, 'k')).toThrow(TypeError)
    expect(() => startFlowPreview('..', { expectedRevision: 1, nodeId: 'source' }, 'k')).toThrow(TypeError)
    expect(() => getFlowPreview(flowId, '../bad')).toThrow(TypeError)
    expect(() => getFlowPreview(flowId, 'not-a-uuid')).toThrow(TypeError)
    expect(() => cancelFlowPreview(flowId, 'bad?query=1')).toThrow(TypeError)
  })
})

import { describe, expect, it, vi } from 'vitest'
import request from '@/utils/request'
import { etlAssetApi } from './etlAsset'

vi.mock('@/utils/request', () => ({ default: { get: vi.fn(), put: vi.fn() } }))

describe('designer asset binding API', () => {
  it('project scope: uses the server-owned scope of a saved flow even without a version', async () => {
    await etlAssetApi.getFlowScope('flow/id')
    expect(request.get).toHaveBeenCalledWith('/etl/assets/flows/flow%2Fid/scope', { silent: true })
  })
  it('reads the full head and submits a CAS replacement with the caller key', async () => {
    const path = '/etl/assets/flows/flow%2Fid/versions/4/refs'
    const body = { expectedHeadRevision: 0, refs: [{ refSlot: 'customer', assetId: 'asset', mode: 'IMMUTABLE', versionNo: 1 }] }
    await etlAssetApi.getFlowVersionRefs('flow/id', 4)
    expect(request.get).toHaveBeenCalledWith(path, { silent: true })
    await etlAssetApi.setFlowVersionRefs('flow/id', 4, body, 'asset-binding-12345')
    expect(request.put).toHaveBeenCalledWith(path, body, { silent: true, headers: { 'Idempotency-Key': 'asset-binding-12345' } })
  })
})

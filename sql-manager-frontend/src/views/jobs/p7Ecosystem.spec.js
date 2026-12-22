import { describe, it, expect } from 'vitest'
import { ecosystemApi } from '@/api/ecosystem'
import { stringifyEtlJson } from '@/utils/etlJson'
import service from '@/utils/request'
import RejectReplayDrawer from './RejectReplayDrawer.vue'

describe('P7 Ecosystem & Reject Replay UI', () => {
  it('exports ecosystem capabilities and reject replay API methods', () => {
    expect(typeof ecosystemApi.getCapabilities).toBe('function')
    expect(typeof ecosystemApi.listRejects).toBe('function')
    expect(typeof ecosystemApi.replayRejects).toBe('function')
  })

  it('keeps physical cursors and exact numeric payloads through the Axios request and response transforms', async () => {
    const original = service.defaults.adapter
    const key = 'replay-request-key'
    const params = { limit: 200, afterLine: 2000, artifactId: 'a'.repeat(64) }
    const payload = '{"record":{"id":9223372036854775807,"price":0.10000000000000000500}}'
    const patch = { artifactId: params.artifactId, patches: [{ lineNumber: 2001, fields: { price: '0.12300000' } }] }
    const controller = new AbortController()
    try {
      const calls = []
      service.defaults.adapter = async config => {
        calls.push(config)
        const data = config.method === 'get' ? `{"records":[{"lineNumber":2001,"payload":${payload}}]}` : '{"status":"SUCCEEDED"}'
        return { data: `{"code":0,"data":${data}}`, status: 200, statusText: 'OK', headers: {}, config }
      }
      const result = await ecosystemApi.listRejects('run-a', params, controller.signal)
      expect(calls[0]).toMatchObject({ url: '/ecosystem/runs/run-a/rejects', params, silent: true })
      expect(calls[0].signal).toBe(controller.signal)
      expect(stringifyEtlJson(result.records[0].payload)).toBe(payload)
      await ecosystemApi.replayRejects('run-a', patch, key)
      expect(calls[1]).toMatchObject({ url: '/ecosystem/runs/run-a/rejects/replay', method: 'post', silent: true })
      expect(calls[1].headers.get('Idempotency-Key')).toBe(key)
      expect(JSON.parse(calls[1].data)).toEqual(patch)
      await ecosystemApi.listReplayReceipts('run-a', controller.signal)
      expect(calls[2].signal).toBe(controller.signal)
      expect(calls[2].url).toBe('/ecosystem/runs/run-a/rejects/receipts')
    } finally {
      service.defaults.adapter = original
    }
  })

  it('mounts RejectReplayDrawer component definition cleanly', () => {
    expect(RejectReplayDrawer).toBeTruthy()
  })
})

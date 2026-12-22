import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { setLocale } from '@/i18n'
import request from '@/utils/request'
import { getEtlFileUpload, uploadEtlFile } from './etl'

const originalAdapter = request.defaults.adapter
const upload = (file, signal) => uploadEtlFile(file, 'same-key', file.size, 'AB'.repeat(32), { signal })

// Replace transport only. Keep the application's Axios transforms, status handling and i18n.
describe('ETL binary upload transport', () => {
  beforeEach(() => {
    localStorage.clear()
    setActivePinia(createPinia())
    setLocale('zh-CN')
  })
  afterEach(() => {
    request.defaults.adapter = originalAdapter
    setLocale('zh-CN')
  })

  it('extends only the raw POST timeout without changing the body, signal, headers or lookup', async () => {
    const configs = []
    request.defaults.adapter = async config => {
      configs.push(config)
      return { config, status: 201, data: { code: 0, data: { assetId: 'created' } } }
    }
    const bytes = new Blob([new Uint8Array(1024 * 1024 + 1)])
    const controller = new AbortController()
    expect(await upload(bytes, controller.signal)).toEqual({ assetId: 'created' })
    await getEtlFileUpload('same-key')
    const [write, lookup] = configs
    expect(write).toMatchObject({ url: '/etl/files', method: 'post', timeout: 300000, silent: true })
    expect(write.signal).toBe(controller.signal)
    expect(write.data).toBe(bytes)
    expect(write.headers.get('Content-Type')).toBe('application/octet-stream')
    expect(write.headers.get('Idempotency-Key')).toBe('same-key')
    expect(write.headers.get('X-File-Size')).toBe('1048577')
    expect(write.headers.get('X-File-SHA256')).toBe('ab'.repeat(32))
    expect(lookup).toMatchObject({ method: 'get', timeout: 30000, url: '/etl/files/upload' })
  })

  it.each([
    [413, { code: 413, messageKey: 'dfDeploy.proxyTooLarge' }, /网关.*64 MiB/],
    [413, '<html>upstream</html>', /413/],
    [413, { code: 413, message: 'ETL_FILE_SIZE_INVALID' }, /^ETL_FILE_SIZE_INVALID$/],
    [408, { code: 408, message: 'ETL_FILE_UPLOAD_TIMEOUT' }, /^ETL_FILE_UPLOAD_TIMEOUT$/],
    [408, { code: 408, messageKey: 'dfDeploy.proxyReadTimeout' }, /网关.*超时/],
    [504, { code: 504, messageKey: 'dfDeploy.proxyUpstreamTimeout' }, /网关.*超时/],
    [422, { code: 422, message: 'ETL_FILE_SIZE_MISMATCH' }, /^ETL_FILE_SIZE_MISMATCH$/]
  ])('keeps gateway vs application rejection diagnostics for %i %j', async (status, data, message) => {
    const error = Object.assign(new Error(), { response: { status, data } })
    let attempts = 0
    request.defaults.adapter = async config => { attempts++; error.config = config; throw error }
    await expect(upload(new Blob(['x']))).rejects.toBe(error)
    expect(error.message).toMatch(message)
    expect(error.response.data).toBe(data)
    expect(attempts).toBe(1)
  })

  it.each(['ECONNABORTED', 'ETIMEDOUT'])('identifies a client timeout without fabricating a response: %s', async code => {
    setLocale('en-US')
    const error = Object.assign(new Error(), { code })
    request.defaults.adapter = async config => { error.config = config; throw error }
    await expect(upload(new Blob(['x']))).rejects.toBe(error)
    expect(error.message).toMatch(/client.*timed out/i)
    expect(error.response).toBeUndefined()
  })
})

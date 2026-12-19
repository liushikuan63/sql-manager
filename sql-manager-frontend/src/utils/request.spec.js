import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { flushPromises } from '@vue/test-utils'
import { useUserStore } from '@/stores/user'
import router from '@/router'
import { translate } from '@/i18n'
import service from '@/utils/request'
import { etlNumericValue, stringifyEtlJson } from '@/utils/etlJson'

const originalAdapter = service.defaults.adapter

function respondWith(payload) {
  service.defaults.adapter = async (config) => ({
    data: payload,
    status: 200,
    statusText: 'OK',
    headers: {},
    config
  })
}

function failWith(failure) {
  service.defaults.adapter = async (config) => {
    failure.config = config
    throw failure
  }
}

describe('request 拦截器', () => {
  beforeEach(async () => {
    await flushPromises()
    localStorage.clear()
    setActivePinia(createPinia())
    vi.spyOn(router, 'push').mockResolvedValue(undefined)
  })

  afterEach(() => {
    service.defaults.adapter = originalAdapter
  })

  it('业务成功时解包 Result 并直接返回 data', async () => {
    respondWith({ code: 0, message: 'ok', data: { id: 7 } })

    await expect(service.get('/demo')).resolves.toEqual({ id: 7 })
  })

  it.each(['/etl/flows', '/etl/flows/flow/draft', '/etl/runs/run'])('preserves exact numeric literals through Axios request and response transforms at %s', async url => {
    const integer = (2n ** 53n + 1n).toString()
    const decimal = '0.10000000000000000500'
    const body = { definition: { value: etlNumericValue(integer), defaultValue: etlNumericValue(decimal) } }
    let sent
    service.defaults.adapter = async config => {
      sent = config.data
      return { data: `{"code":0,"data":${sent}}`, status: 200, statusText: 'OK', headers: {}, config }
    }
    const result = await service.post(url, body)
    expect(sent).toBe(`{"definition":{"value":${integer},"defaultValue":${decimal}}}`)
    expect(stringifyEtlJson(result)).toBe(sent)
    // Saving the returned definition without editing a numeric value must retain its JSON type.
    await service.put(url, result)
    expect(sent).toBe(stringifyEtlJson(body))
  })

  it('原样返回成功的 CSV Blob，并把 JSON Blob 错误还原为业务错误', async () => {
    const csv = new Blob(['id\\r\\n1\\r\\n'], { type: 'text/csv;charset=UTF-8' })
    respondWith(csv)
    await expect(service.get('/etl/runs/0d161abc-6641-452f-9f7b-fc62ed84ee39/artifacts/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/download', { responseType: 'blob', silent: true })).resolves.toBe(csv)

    const xlsxBytes = new Uint8Array(128)
    xlsxBytes[0] = 0x50
    xlsxBytes[1] = 0x4b
    xlsxBytes[2] = 0x03
    xlsxBytes[3] = 0x04
    const xlsx = new Blob([xlsxBytes], {
      type: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet'
    })
    respondWith(xlsx)
    await expect(service.get('/etl/runs/0d161abc-6641-452f-9f7b-fc62ed84ee39/artifacts/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/download', { responseType: 'blob', silent: true })).resolves.toBe(xlsx)

    const truncatedXlsx = new Blob([new Uint8Array([0x50, 0x4b, 0x03, 0x04])], {
      type: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet'
    })
    respondWith(truncatedXlsx)
    await expect(service.get('/etl/runs/0d161abc-6641-452f-9f7b-fc62ed84ee39/artifacts/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/download', { responseType: 'blob', silent: true })).rejects.toThrow('ETL_ARTIFACT_INVALID_RESPONSE')

    const payload = { code: 409, message: 'ETL_ARTIFACT_UNAVAILABLE' }
    respondWith(new Blob([JSON.stringify(payload)], { type: 'application/json' }))
    const error = await service.get('/etl/runs/0d161abc-6641-452f-9f7b-fc62ed84ee39/artifacts/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/download', { responseType: 'blob', silent: true }).catch(failure => failure)
    expect(error.code).toBe(409)
    expect(error.message).toBe(payload.message)
    expect(error.payload).toEqual(payload)
  })

  it('decodes non-2xx JSON Blob errors before applying status localization', async () => {
    const failure = new Error('Request failed with status code 403')
    const payload = { code: 403, message: 'ETL_ARTIFACT_FORBIDDEN' }
    failure.response = { status: 403, data: new Blob([JSON.stringify(payload)], { type: 'application/problem+json' }), headers: {}, config: {} }
    failWith(failure)

    const error = await service.get('/etl/runs/0d161abc-6641-452f-9f7b-fc62ed84ee39/artifacts/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/download', { responseType: 'blob', silent: true }).catch(value => value)
    expect(error.message).toBe(payload.message)
    expect(error.response.data).toEqual(payload)
  })

  it.each(['[]', '[{"id":9007199254740993,"total":0.10000000000000000500,"name":"中文"}]', `["${'x'.repeat(65536)}"]`])('returns JSON_ARRAY bytes unchanged, without applying the error-object size bound (%#)', async body => {
    const blob = new Blob([body], { type: 'application/json;charset=UTF-8' })
    const parse = vi.spyOn(JSON, 'parse')
    respondWith(blob)
    const result = await service.get('/etl/runs/0d161abc-6641-452f-9f7b-fc62ed84ee39/artifacts/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/download', { responseType: 'blob', silent: true })
    expect(result).toBe(blob)
    expect(parse).not.toHaveBeenCalled()
  })

  it.each([
    '',
    '{"id":9223372036854775807,"total":0.10000000000000000500,"name":"中文😀\\n第二行"}\n',
    '{"id":1,"name":null}\n{"id":2,"name":""}\n',
    `{"name":"${'x'.repeat(65536)}"}\n`
  ])('returns NDJSON artifact bytes including empty and large results without numeric parsing (%#)', async body => {
    const blob = new Blob([body], { type: 'application/x-ndjson;charset=UTF-8' })
    const parse = vi.spyOn(JSON, 'parse')
    respondWith(blob)
    const result = await service.get('/etl/runs/0d161abc-6641-452f-9f7b-fc62ed84ee39/artifacts/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/download', { responseType: 'blob', silent: true })
    expect(result).toBe(blob)
    expect(parse).not.toHaveBeenCalled()
  })

  it.each(['{}', '[]\n', '\n', ' {"id":1}\n', '{"id":1}\r'])('rejects malformed NDJSON artifact framing (%#)', async body => {
    respondWith(new Blob([body], { type: 'application/x-ndjson' }))
    await expect(service.get('/etl/runs/0d161abc-6641-452f-9f7b-fc62ed84ee39/artifacts/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/download', { responseType: 'blob', silent: true }))
      .rejects.toThrow('ETL_ARTIFACT_INVALID_RESPONSE')
  })

  it.each([
    ['application/json', '{"code":0,"data":[]}'],
    ['application/json', '{"value":"' + 'x'.repeat(65536) + '"}'],
    ['application/json', 'null'], ['application/json', '['], ['application/json', '1'],
    ['application/ndjson', '{"id":1}\n'], ['text/json', '[]'],
    ['application/problem+json', '[]'], ['application/octet-stream', '[]']
  ])('rejects non-artifact framing or MIME %s (%#)', async (mime, body) => {
    respondWith(new Blob([body], { type: mime }))
    const error = await service.get('/etl/runs/0d161abc-6641-452f-9f7b-fc62ed84ee39/artifacts/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/download', { responseType: 'blob', silent: true }).catch(value => value)
    expect(error.message).toBe('ETL_ARTIFACT_INVALID_RESPONSE')
  })

  it('rejects Result success objects and blob responses outside artifact downloads', async () => {
    respondWith(new Blob([JSON.stringify({ code: 0, data: 'not a CSV' })], { type: 'application/json' }))
    const jsonSuccess = await service.get('/etl/runs/0d161abc-6641-452f-9f7b-fc62ed84ee39/artifacts/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/download', { responseType: 'blob', silent: true }).catch(error => error)
    expect(jsonSuccess.message).toBe('ETL_ARTIFACT_INVALID_RESPONSE')
    respondWith(new Blob(['not a CSV'], { type: 'text/csv' }))
    const unrelated = await service.get('/etl/runs/run/artifacts', { responseType: 'blob', silent: true }).catch(error => error)
    expect(unrelated.message).toBe('ETL_ARTIFACT_INVALID_RESPONSE')
  })

  it('注入 JWT 与当前语言请求头', async () => {
    localStorage.setItem('token', 'jwt-token')
    let seen = null
    service.defaults.adapter = async (config) => {
      seen = config
      return {
        data: { code: 0, data: null },
        status: 200,
        statusText: 'OK',
        headers: {},
        config
      }
    }

    await service.get('/demo')

    expect(seen.headers.Authorization).toBe('Bearer jwt-token')
    expect(seen.headers['Accept-Language']).toBe('zh-CN')
  })

  it('业务失败时按 messageKey 本地化并保留结构化字段', async () => {
    respondWith({
      code: 409,
      messageKey: 'task.dependencyPlan.targetRelationMissing',
      messageArgs: ['public.order_items'],
      message: 'raw fallback'
    })

    const error = await service.get('/demo', { silent: true }).catch((e) => e)

    expect(error.code).toBe(409)
    expect(error.messageKey).toBe('task.dependencyPlan.targetRelationMissing')
    expect(error.message).toContain('public.order_items')
  })

  it('把数字键对象的 messageArgs 归一化为数组后插值', async () => {
    respondWith({
      code: 409,
      messageKey: 'task.dependencyPlan.targetRelationMissing',
      messageArgs: { 1: 'second', 0: 'public.order_items' },
      message: 'raw fallback'
    })

    const error = await service.get('/demo', { silent: true }).catch((e) => e)

    expect(error.message).toContain('public.order_items')
  })

  it('HTTP 404 使用响应体 messageKey 本地化', async () => {
    const failure = new Error('Request failed with status code 404')
    failure.response = {
      status: 404,
      data: { messageKey: 'http.notFound' },
      headers: {},
      config: {}
    }
    failWith(failure)

    const error = await service.get('/demo', { silent: true }).catch((e) => e)

    expect(error.message).toBe(translate('http.notFound'))
  })

  it('把裸字符串 Invalid CORS request 映射为本地化提示', async () => {
    const failure = new Error('Request failed with status code 400')
    failure.response = {
      status: 400,
      data: 'Invalid CORS request',
      headers: {},
      config: {}
    }
    failWith(failure)

    const error = await service.get('/demo', { silent: true }).catch((e) => e)

    expect(error.message).toBe(translate('http.corsRejected'))
  })

  it('请求超时映射为本地化超时提示', async () => {
    const failure = new Error('timeout of 30000ms exceeded')
    failure.code = 'ECONNABORTED'
    failWith(failure)

    const error = await service.get('/demo', { silent: true }).catch((e) => e)

    expect(error.message).toBe(translate('http.timeout'))
  })

  it('会话失效时清理本地登录态并拒绝请求', async () => {
    localStorage.setItem('token', 'expired-token')
    respondWith({ code: 401, message: 'unauthorized' })

    const error = await service.get('/tasks', { silent: true }).catch((e) => e)

    expect(error.code).toBe(401)
    expect(localStorage.getItem('token')).toBeNull()
  })

  it.each(['business', 'http'])('旧请求晚到的 %s 401 不注销新会话', async (kind) => {
    const store = useUserStore()
    store.setToken('old-token')
    store.setUserInfo({ id: 11, username: 'reader', role: 'VIEWER' }, 'old-token')
    let complete
    service.defaults.adapter = config => new Promise((resolve, reject) => {
      complete = () => {
        if (kind === 'business') resolve({ data: { code: 401 }, status: 200, config })
        else {
          const error = new Error('unauthorized')
          error.config = config
          error.response = { status: 401, data: { code: 401 } }
          reject(error)
        }
      }
    })
    const pending = service.get('/auth/userinfo', { silent: true }).catch(error => error)
    await flushPromises()
    store.setToken('new-token')
    store.setUserInfo({ id: 22, username: 'admin', role: 'ADMIN' }, 'new-token')
    complete()
    await pending
    expect(localStorage.getItem('token')).toBe('new-token')
    expect(store.token).toBe('new-token')
    expect(store.isAdmin).toBe(true)
    expect(store.userInfo.id).toBe(22)
  })

  it.each(['business', 'http'])('A→B→A 后旧 A 的 %s 401 不能注销新的 A 会话', async (kind) => {
    const store = useUserStore()
    store.setToken('token-A')
    store.setUserInfo({ id: 11, username: 'old-admin', role: 'ADMIN' }, 'token-A')
    let complete
    service.defaults.adapter = config => new Promise((resolve, reject) => {
      complete = () => {
        if (kind === 'business') resolve({ data: { code: 401 }, status: 200, config })
        else {
          const error = new Error('unauthorized')
          error.config = config
          error.response = { status: 401, data: { code: 401 } }
          reject(error)
        }
      }
    })
    const pending = service.get('/tasks', { silent: true }).catch(error => error)
    await flushPromises()
    store.setToken('token-B')
    store.setToken('token-A')
    store.setUserInfo({ id: 22, username: 'new-reader', role: 'VIEWER' }, 'token-A')
    complete()
    await pending
    expect(store.token).toBe('token-A')
    expect(store.isViewer).toBe(true)
    expect(store.userInfo.id).toBe(22)
    expect(router.push).not.toHaveBeenCalled()
  })

  it('身份恢复的 401 清除会话但不抢原路由守卫的导航', async () => {
    const store = useUserStore()
    store.setToken('expired')
    respondWith({ code: 401, message: 'unauthorized' })
    await service.get('/auth/userinfo', { silent: true }).catch(error => error)
    expect(store.token).toBe('')
    expect(router.push).not.toHaveBeenCalled()
  })

  it('普通业务 401 保留安全的完整业务深链', async () => {
    const originalRoute = router.currentRoute.value
    router.currentRoute.value = { ...originalRoute, path: '/project/23', fullPath: '/project/23?tab=tasks', query: { tab: 'tasks' }, matched: [{}] }
    try {
      useUserStore().setToken('expired')
      respondWith({ code: 401, message: 'unauthorized' })
      await service.get('/tasks', { silent: true }).catch(error => error)
      expect(router.push).toHaveBeenCalledWith({ path: '/login', query: { redirect: '/project/23?tab=tasks' } })
    } finally {
      router.currentRoute.value = originalRoute
    }
  })

  it('storage事件尚未送达时也不将旧页面请求换绑到新账号', async () => {
    const store = useUserStore()
    store.setToken('token-A')
    store.setUserInfo({ id: 11, username: 'operator', role: 'ADMIN' }, 'token-A')
    const adapter = vi.fn()
    service.defaults.adapter = adapter
    localStorage.setItem('token', 'token-B')
    const error = await service.post('/configs/limit', { value: 3 }, { silent: true }).catch(failure => failure)
    expect(error.sessionChanged).toBe(true)
    expect(adapter).not.toHaveBeenCalled()
    expect(store.token).toBe('token-B')
    expect(store.isIdentityReady).toBe(false)
    expect(store.canOperate).toBe(false)
  })
})


describe('precise independent REJECT blob route', () => {
  const runId = '0d161abc-6641-452f-9f7b-fc62ed84ee39'
  const artifactId = 'a'.repeat(64)
  const route = `/etl/runs/${runId}/reject-artifact/${artifactId}/download`
  beforeEach(() => { localStorage.clear(); setActivePinia(createPinia()); vi.spyOn(router, 'push').mockResolvedValue(undefined) })
  afterEach(() => { service.defaults.adapter = originalAdapter })
  it.each(['', '{"record":{"id":9223372036854775807,"amount":0.10000000000000000500}}\n', `{"record":{"name":"${'x'.repeat(65536)}"}}\n`])('preserves empty, typed and large NDJSON as the same raw Blob (%#)', async text => {
    const blob = new Blob([text], { type: 'application/x-ndjson;charset=UTF-8' })
    const parse = vi.spyOn(JSON, 'parse')
    respondWith(blob)
    expect(await service.get(route, { responseType: 'blob', silent: true })).toBe(blob)
    expect(parse).not.toHaveBeenCalled()
  })
  it.each([
    `/etl/runs/run/reject-artifact/${artifactId}/download`,
    `/etl/runs/${runId}/reject-artifact/a/download`, `${route}?format=CSV`, `${route}#download`, `${route}/`, `${route}\n`,
    `/etl/runs/${runId}/reject-artifacts/${artifactId}/download`, `/etl/runs/${runId}/reject-artifact`,
    `/etl/runs/${runId}%2Fother/reject-artifact/${artifactId}/download`,
    `/etl/runs/${runId}/artifacts/${artifactId}%2f/download`,
    `/etl/runs/${runId}/artifacts/${artifactId}/download?format=NDJSON`
  ])('refuses blob responses outside exactly the two frozen download paths (%#)', async url => {
    respondWith(new Blob([], { type: 'application/x-ndjson' }))
    await expect(service.get(url, { responseType: 'blob', silent: true })).rejects.toThrow('ETL_ARTIFACT_INVALID_RESPONSE')
  })
  it('does not allow a non-GET blob on either download path', async () => {
    respondWith(new Blob([], { type: 'application/x-ndjson' }))
    await expect(service.post(route, {}, { responseType: 'blob', silent: true })).rejects.toThrow('ETL_ARTIFACT_INVALID_RESPONSE')
  })
  it.each([['text/csv', 'id\r\n'], ['application/json', '[]'], ['application/octet-stream', '']])('rejects PRIMARY-only or unknown MIME on the REJECT path (%#)', async (type, text) => {
    respondWith(new Blob([text], { type }))
    await expect(service.get(route, { responseType: 'blob', silent: true })).rejects.toThrow('ETL_ARTIFACT_INVALID_RESPONSE')
  })
  it.each([403, 409, 503])('decodes HTTP %s JSON Blob errors without returning a file', async status => {
    const payload = { code: status, messageKey: 'http.forbidden', message: 'Server error' }
    const error = Object.assign(new Error('HTTP error'), { response: { status, data: new Blob([JSON.stringify(payload)], { type: 'application/problem+json' }) } })
    failWith(error)
    const result = await service.get(route, { responseType: 'blob', silent: true }).catch(value => value)
    expect(result.response.data).toEqual(payload)
    expect(result.message).toBe(translate('http.forbidden'))
  })
  it('retains the existing session expiry behavior for REJECT JSON Blob 401', async () => {
    useUserStore().setToken('expired')
    respondWith(new Blob([JSON.stringify({ code: 401, message: 'Unauthorized' })], { type: 'application/json' }))
    await expect(service.get(route, { responseType: 'blob', silent: true })).rejects.toMatchObject({ code: 401 })
    expect(localStorage.getItem('token')).toBeNull()
  })
})

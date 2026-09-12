import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { translate } from '@/i18n'
import service from '@/utils/request'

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
  beforeEach(() => {
    localStorage.clear()
  })

  afterEach(() => {
    service.defaults.adapter = originalAdapter
  })

  it('业务成功时解包 Result 并直接返回 data', async () => {
    respondWith({ code: 0, message: 'ok', data: { id: 7 } })

    await expect(service.get('/demo')).resolves.toEqual({ id: 7 })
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
})

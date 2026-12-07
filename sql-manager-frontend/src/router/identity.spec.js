import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { flushPromises } from '@vue/test-utils'
import router from './index'
import { useUserStore } from '@/stores/user'
import { getUserInfo } from '@/api/auth'
import request from '@/utils/request'

vi.mock('@/api/auth', () => ({ getUserInfo: vi.fn(), getWsTicket: vi.fn() }))

function profile(role = 'VIEWER') { return { userId: 12, username: 'reader', role } }
const originalAdapter = request.defaults.adapter

describe('路由身份确认与访问范围', () => {
  beforeEach(async () => {
    localStorage.clear()
    setActivePinia(createPinia())
    vi.clearAllMocks()
    await router.replace('/login')
  })
  afterEach(() => { request.defaults.adapter = originalAdapter })

  it('直接访问业务深链必须等待真实身份响应', async () => {
    let resolveProfile
    getUserInfo.mockReturnValue(new Promise(resolve => { resolveProfile = resolve }))
    useUserStore().setToken('cached')
    const navigation = router.push('/project/23')
    await flushPromises()
    expect(router.currentRoute.value.path).toBe('/login')
    expect(getUserInfo).toHaveBeenCalledTimes(1)
    resolveProfile(profile())
    await navigation
    expect(router.currentRoute.value.path).toBe('/project/23')
  })

  it('恢复失败进入可重试页面并保留原深链', async () => {
    getUserInfo.mockRejectedValue(new Error('offline'))
    useUserStore().setToken('cached')
    await router.push('/project/23?tab=tasks')
    expect(router.currentRoute.value.path).toBe('/identity')
    expect(router.currentRoute.value.query.redirect).toBe('/project/23?tab=tasks')
    expect(useUserStore().isIdentityReady).toBe(false)
    await router.push('/login')
    expect(router.currentRoute.value.path).toBe('/login')
  })

  it.each(['/project/create', '/audit', '/datasource'])('VIEWER 深链 %s 不能进入受限页面', async (path) => {
    getUserInfo.mockResolvedValue(profile())
    useUserStore().setToken('cached')
    await router.push(path)
    expect(router.currentRoute.value.path).toBe('/dashboard')
  })

  it.each(['ADMIN', 'DBA'])('%s 确认身份后可以进入项目创建', async (role) => {
    getUserInfo.mockResolvedValue(profile(role))
    useUserStore().setToken('cached')
    await router.push('/project/create')
    expect(getUserInfo).toHaveBeenCalledTimes(1)
    expect(router.currentRoute.value.path).toBe('/project/create')
  })

  it('VIEWER 能读取配置与校验报告', async () => {
    getUserInfo.mockResolvedValue(profile())
    useUserStore().setToken('cached')
    await router.push('/config')
    expect(router.currentRoute.value.path).toBe('/config')
    await router.push('/validation/23')
    expect(router.currentRoute.value.path).toBe('/validation/23')
    expect(getUserInfo).toHaveBeenCalledTimes(1)
  })

  it('未登录深链保留登录后返回路径', async () => {
    await router.push('/validation/23')
    expect(router.currentRoute.value.path).toBe('/login')
    expect(router.currentRoute.value.query.redirect).toBe('/validation/23')
  })

  it('真实拦截器处理身份恢复401后由原守卫保留最初深链', async () => {
    useUserStore().setToken('expired')
    request.defaults.adapter = async config => ({ data: { code: 401 }, status: 200, config })
    getUserInfo.mockImplementation(() => request.get('/auth/userinfo', { silent: true }))
    await router.push('/project/23?tab=tasks')
    await flushPromises()
    expect(router.currentRoute.value.path).toBe('/login')
    expect(router.currentRoute.value.query.redirect).toBe('/project/23?tab=tasks')
    expect(useUserStore().token).toBe('')
  })
})

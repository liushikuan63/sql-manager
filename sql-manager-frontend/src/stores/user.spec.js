import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { watch } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { useUserStore } from './user'
import { getUserInfo } from '@/api/auth'

vi.mock('@/api/auth', () => ({ getUserInfo: vi.fn() }))

const viewer = { userId: 12, username: 'reader', realName: 'Read Only', role: 'VIEWER' }
const admin = { userId: 23, username: 'operator', realName: '', role: 'ADMIN' }

function deferred() {
  let resolve
  let reject
  const promise = new Promise((yes, no) => { resolve = yes; reject = no })
  return { promise, resolve, reject }
}

describe('已确认身份与当前会话绑定', () => {
  beforeEach(() => {
    localStorage.clear()
    setActivePinia(createPinia())
    vi.clearAllMocks()
  })

  it('缓存 token 不能默认获得任何角色或写权限', () => {
    localStorage.setItem('token', 'cached')
    const store = useUserStore()
    expect(store.isIdentityReady).toBe(false)
    expect(store.canOperate).toBe(false)
    expect(store.isAdmin).toBe(false)
    expect(store.isViewer).toBe(false)
  })

  it('从服务端恢复 VIEWER 并归一化 userId', async () => {
    localStorage.setItem('token', 'cached')
    getUserInfo.mockResolvedValue(viewer)
    const store = useUserStore()
    await store.ensureIdentity()
    expect(store.isIdentityReady).toBe(true)
    expect(store.userInfo).toEqual({ id: 12, username: 'reader', realName: 'Read Only', role: 'VIEWER' })
    expect(store.isViewer).toBe(true)
    expect(store.canOperate).toBe(false)
  })

  it('并发路由恢复合并为一次身份请求', async () => {
    const pending = deferred()
    getUserInfo.mockReturnValue(pending.promise)
    const store = useUserStore()
    store.setToken('cached')
    const first = store.ensureIdentity()
    const second = store.ensureIdentity()
    await flushPromises()
    expect(getUserInfo).toHaveBeenCalledTimes(1)
    pending.resolve(viewer)
    await Promise.all([first, second])
    expect(store.isViewer).toBe(true)
  })

  it.each(['', 'new-session'])('撤销当前会话为 %s 时同步订阅者不能再读取旧身份', (nextToken) => {
    const store = useUserStore()
    store.setToken('current-session')
    store.setUserInfo(admin, 'current-session')
    const authenticatedReads = []
    const stop = watch([
      () => store.sessionRevision,
      () => store.isIdentityReady,
      () => store.token,
      () => store.userInfo.id,
      () => store.userRole
    ], () => {
      if (store.isIdentityReady && store.token === localStorage.getItem('token')) {
        authenticatedReads.push({ token: store.token, id: store.userInfo.id })
      }
    }, { flush: 'sync' })
    try {
      store.setToken(nextToken)
      expect(authenticatedReads).toEqual([])
      expect(store.isIdentityReady).toBe(false)
      expect(store.userInfo.id).toBeNull()
    } finally {
      stop()
    }
  })

  it('网络失败保留可重试状态但不开放业务权限', async () => {
    getUserInfo.mockRejectedValueOnce(new Error('offline')).mockResolvedValueOnce(viewer)
    const store = useUserStore()
    store.setToken('cached')
    await expect(store.ensureIdentity()).rejects.toThrow('offline')
    expect(store.identityState).toBe('error')
    expect(store.token).toBe('cached')
    expect(store.isIdentityReady).toBe(false)
    expect(store.canOperate).toBe(false)
    await store.ensureIdentity()
    expect(store.identityState).toBe('ready')
    expect(store.isViewer).toBe(true)
    expect(getUserInfo).toHaveBeenCalledTimes(2)
  })

  it.each(['resolve', 'reject'])('旧身份请求晚到 %s 不覆盖新登录', async (completion) => {
    const pending = deferred()
    getUserInfo.mockReturnValue(pending.promise)
    const store = useUserStore()
    store.setToken('old')
    const recovery = store.ensureIdentity()
    await flushPromises()
    store.setToken('new')
    store.setUserInfo(admin, 'new')
    if (completion === 'resolve') pending.resolve(viewer)
    else pending.reject(new Error('old request failed'))
    await recovery
    expect(store.token).toBe('new')
    expect(store.userInfo.id).toBe(23)
    expect(store.isAdmin).toBe(true)
    expect(store.identityState).toBe('ready')
  })

  it('注销后晚到的身份响应不能恢复登录态', async () => {
    const pending = deferred()
    getUserInfo.mockReturnValue(pending.promise)
    const store = useUserStore()
    store.setToken('old')
    const recovery = store.ensureIdentity()
    await flushPromises()
    store.logout()
    pending.resolve(admin)
    await recovery
    expect(store.isIdentityReady).toBe(false)
    expect(store.canOperate).toBe(false)
    expect(store.userInfo.id).toBeNull()
    expect(localStorage.getItem('token')).toBeNull()
  })

  it('更换 token 立即撤销旧身份与写权限', () => {
    const store = useUserStore()
    store.setToken('old')
    store.setUserInfo(admin, 'old')
    store.setToken('new')
    expect(store.isIdentityReady).toBe(false)
    expect(store.isAdmin).toBe(false)
    expect(store.canOperate).toBe(false)
    expect(store.userInfo.username).toBe('')
    expect(store.setUserInfo(admin, 'old')).toBe(false)
  })

  it.each([
    ['ADMIN', true, true, false],
    ['DBA', true, false, false],
    ['VIEWER', false, false, true]
  ])('角色 %s 使用确认后的身份计算能力', (role, canOperate, isAdmin, isViewer) => {
    const store = useUserStore()
    store.setToken('session')
    expect(store.setUserInfo({ id: 12, username: 'user', role }, 'session')).toBe(true)
    expect([store.isIdentityReady, store.canOperate, store.isAdmin, store.isViewer])
      .toEqual([true, canOperate, isAdmin, isViewer])
  })

  it.each([null, { userId: 12, username: 'user', role: 'ROOT' }, { userId: null, username: 'user', role: 'ADMIN' }])(
    '无法确认完整身份时拒绝开放权限', async (profile) => {
      const store = useUserStore()
      store.setToken('cached')
      getUserInfo.mockResolvedValue(profile)
      await expect(store.ensureIdentity()).rejects.toThrow()
      expect(store.isIdentityReady).toBe(false)
      expect(store.canOperate).toBe(false)
      expect(store.isAdmin).toBe(false)
    })
})

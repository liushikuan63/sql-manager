import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { defineComponent, h, reactive } from 'vue'
import { flushPromises, shallowMount } from '@vue/test-utils'
import i18n from '@/i18n'
import { useUserStore } from '@/stores/user'
import App from './App.vue'

const api = vi.hoisted(() => ({ profile: vi.fn(), close: vi.fn(), subscribe: vi.fn(), replace: vi.fn(), route: null }))
vi.mock('@/api/auth', () => ({ getUserInfo: api.profile }))
vi.mock('@/utils/realtime', () => ({ closeRealtime: api.close, subscribeRealtime: api.subscribe }))
vi.mock('vue-router', () => ({
  useRoute: () => api.route,
  useRouter: () => ({ currentRoute: { value: api.route }, replace: api.replace, push: vi.fn() })
}))

const Slot = defineComponent({ setup(_props, { slots }) { return () => h('div', slots.default?.()) } })
let wrapper
let store

async function renderApp() {
  const pinia = createPinia()
  setActivePinia(pinia)
  store = useUserStore()
  store.setToken('token-A')
  store.setUserInfo({ id: 11, username: 'old-admin', role: 'ADMIN' }, 'token-A')
  wrapper = shallowMount(App, { global: {
    plugins: [pinia, i18n],
    stubs: { ElConfigProvider: Slot, ElContainer: Slot, ElAside: Slot, ElHeader: Slot, ElMain: Slot,
      ElMenu: Slot, ElMenuItem: Slot, ElMenuItemGroup: Slot, ElIcon: Slot, ElDropdown: Slot, ElDropdownItem: true, ElDropdownMenu: true, RouterView: true,
      IdentityRecovery: true, ElDrawer: true, ElButton: true, ElBreadcrumb: true,
      ElBreadcrumbItem: true, ElSelect: true, ElOption: true,
      Coin: true, Odometer: true, Connection: true, FolderOpened: true, Position: true, Switch: true, Setting: true,
      Document: true, User: true, ArrowDown: true, Fold: true, Expand: true, Sunny: true, Moon: true }
  } })
  await flushPromises()
  api.close.mockClear()
}

function storageChange(newToken) {
  const oldValue = localStorage.getItem('token')
  if (newToken == null) localStorage.removeItem('token')
  else localStorage.setItem('token', newToken)
  window.dispatchEvent(new StorageEvent('storage', { key: 'token', oldValue, newValue: newToken, storageArea: localStorage }))
}

describe('跨标签会话变动立即撤销旧身份', () => {
  beforeEach(() => {
    localStorage.clear()
    vi.clearAllMocks()
    api.route = reactive({ path: '/project/23', fullPath: '/project/23?tab=tasks', query: { tab: 'tasks' }, meta: {}, matched: [{}] })
    api.replace.mockResolvedValue(undefined)
    api.subscribe.mockReturnValue(vi.fn())
    vi.stubGlobal('matchMedia', () => ({ matches: false, addEventListener: vi.fn(), removeEventListener: vi.fn() }))
  })
  afterEach(() => { wrapper?.unmount(); vi.unstubAllGlobals() })

  it('换账号时同步撤销管理员权限并关WS，随后恢复真实身份与原深链', async () => {
    await renderApp()
    let resolveProfile
    api.profile.mockReturnValue(new Promise(resolve => { resolveProfile = resolve }))
    storageChange('token-B')
    expect(store.isIdentityReady).toBe(false)
    expect(store.canOperate).toBe(false)
    expect(api.close).toHaveBeenCalled()
    await flushPromises()
    expect(api.profile).toHaveBeenCalledTimes(1)
    expect(api.replace).toHaveBeenCalledWith({ path: '/identity', query: { redirect: '/project/23?tab=tasks' } })
    resolveProfile({ userId: 22, username: 'reader', role: 'VIEWER' })
    await flushPromises()
    expect(store.isViewer).toBe(true)
    expect(store.token).toBe('token-B')
    expect(api.replace).toHaveBeenLastCalledWith('/project/23?tab=tasks')
  })

  it('其它标签退出时清除旧身份并携带原业务路径进入登录', async () => {
    await renderApp()
    storageChange(null)
    expect(store.isIdentityReady).toBe(false)
    expect(store.userInfo.username).toBe('')
    expect(api.close).toHaveBeenCalled()
    await flushPromises()
    expect(api.profile).not.toHaveBeenCalled()
    expect(api.replace).toHaveBeenCalledWith({ path: '/login', query: { redirect: '/project/23?tab=tasks' } })
  })

  it('跨标签身份恢复网络失败保持可重试状态而不开放旧角色', async () => {
    await renderApp()
    api.profile.mockRejectedValue(new Error('offline'))
    storageChange('token-B')
    await flushPromises()
    expect(store.identityState).toBe('error')
    expect(store.isIdentityReady).toBe(false)
    expect(store.isAdmin).toBe(false)
    expect(api.replace).toHaveBeenLastCalledWith({ path: '/identity', query: { redirect: '/project/23?tab=tasks' } })
  })

  it('跨标签A→B→A最终token相同时仍以新代次重新确认身份', async () => {
    await renderApp()
    const revision = store.sessionRevision
    api.profile.mockResolvedValue({ userId: 22, username: 'reader', role: 'VIEWER' })
    window.dispatchEvent(new StorageEvent('storage', {
      key: 'token', oldValue: 'token-B', newValue: 'token-A', storageArea: localStorage
    }))
    expect(store.sessionRevision).toBeGreaterThan(revision)
    expect(store.canOperate).toBe(false)
    await flushPromises()
    expect(api.profile).toHaveBeenCalledTimes(1)
    expect(store.isViewer).toBe(true)
    expect(store.token).toBe('token-A')
  })

  it('其它标签清空存储时立即退出旧身份', async () => {
    await renderApp()
    localStorage.clear()
    window.dispatchEvent(new StorageEvent('storage', { key: null, storageArea: localStorage }))
    expect(store.isIdentityReady).toBe(false)
    expect(store.token).toBe('')
    await flushPromises()
    expect(api.replace).toHaveBeenCalledWith({ path: '/login', query: { redirect: '/project/23?tab=tasks' } })
  })
})

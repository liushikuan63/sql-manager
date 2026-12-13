import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import i18n, { setLocale, translate } from '@/i18n'
import { useUserStore } from '@/stores/user'
import { getUserInfo } from '@/api/auth'
import IdentityRecovery from './IdentityRecovery.vue'

vi.mock('@/api/auth', () => ({ getUserInfo: vi.fn() }))
let wrapper
let router
let store

async function mountRecovery(redirect = '/project/23') {
  const pinia = createPinia()
  setActivePinia(pinia)
  store = useUserStore()
  store.setToken('cached')
  getUserInfo.mockRejectedValueOnce(new Error('offline'))
  await store.ensureIdentity().catch(() => {})
  router = createRouter({ history: createMemoryHistory(), routes: [
    { path: '/identity', component: IdentityRecovery },
    { path: '/:pathMatch(.*)*', component: { template: '<div />' } }
  ] })
  await router.push({ path: '/identity', query: { redirect } })
  wrapper = mount(IdentityRecovery, { global: { plugins: [pinia, router, i18n, ElementPlus] } })
  await flushPromises()
}

function button(key) {
  return wrapper.findAll('button').find(candidate => candidate.text() === translate(key))
}

describe('身份恢复失败的可操作页面', () => {
  beforeEach(() => {
    localStorage.clear()
    vi.clearAllMocks()
    setLocale('zh-CN')
  })
  afterEach(() => wrapper?.unmount())

  it('网络错误可见且可再次确认身份后返回原深链', async () => {
    await mountRecovery('/project/23?tab=tasks')
    expect(wrapper.text()).toContain(translate('auth.identityFailed'))
    expect(wrapper.text()).toContain(translate('auth.identityFailedHint'))
    expect(store.isIdentityReady).toBe(false)
    getUserInfo.mockResolvedValueOnce({ userId: 12, username: 'reader', role: 'VIEWER' })
    await button('auth.identityRetry').trigger('click')
    await flushPromises()
    expect(store.isViewer).toBe(true)
    expect(router.currentRoute.value.fullPath).toBe('/project/23?tab=tasks')
  })

  it('重新登录先清除旧会话并保留原业务路径', async () => {
    await mountRecovery('/validation/23')
    await button('auth.identitySignIn').trigger('click')
    await flushPromises()
    expect(localStorage.getItem('token')).toBeNull()
    expect(store.isIdentityReady).toBe(false)
    expect(router.currentRoute.value.path).toBe('/login')
    expect(router.currentRoute.value.query.redirect).toBe('/validation/23')
  })

  it('重试再次失败时留在恢复页而不进入业务页或重定向循环', async () => {
    await mountRecovery()
    getUserInfo.mockRejectedValueOnce(new Error('still offline'))
    await button('auth.identityRetry').trigger('click')
    await flushPromises()
    expect(router.currentRoute.value.path).toBe('/identity')
    expect(store.isIdentityReady).toBe(false)
    expect(button('auth.identityRetry').element.disabled).toBe(false)
    expect(wrapper.text()).toContain(translate('auth.identityFailedHint'))
  })
})

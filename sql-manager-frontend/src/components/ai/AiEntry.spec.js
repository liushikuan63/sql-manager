import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { defineComponent, h, reactive } from 'vue'
import { flushPromises, shallowMount } from '@vue/test-utils'
import i18n, { setLocale, translate } from '@/i18n'
import { useUserStore } from '@/stores/user'
import App from '@/App.vue'
import SystemConfig from '@/views/config/SystemConfig.vue'

const data = vi.hoisted(() => ({ route: null, list: vi.fn(), request: vi.fn() }))
vi.mock('vue-router', () => ({ useRoute: () => data.route, useRouter: () => ({ currentRoute: { value: data.route } }) }))
vi.mock('@/api/auth', () => ({ getUserInfo: vi.fn() }))
vi.mock('@/api/config', () => ({ getConfigList: data.list, updateConfig: vi.fn() }))
vi.mock('@/utils/realtime', () => ({ closeRealtime: vi.fn(), subscribeRealtime: () => vi.fn() }))
vi.mock('@/utils/request', () => ({ default: data.request }))

const Slot = defineComponent({ setup(_props, { slots }) { return () => h('div', [slots.header?.(), slots.default?.()]) } })
const shell = {
  ElConfigProvider: Slot, ElContainer: Slot, ElAside: Slot, ElHeader: Slot, ElMain: Slot,
  ElMenu: Slot, ElMenuItem: Slot, ElMenuItemGroup: Slot, ElIcon: Slot, ElDropdown: Slot, ElDropdownItem: true,
  ElDropdownMenu: true, RouterView: true, IdentityRecovery: true, ElDrawer: true, ElButton: true,
  ElBreadcrumb: true, ElBreadcrumbItem: true, ElSelect: true, ElOption: true,
  Coin: true, Odometer: true, Connection: true, FolderOpened: true, Position: true, Switch: true, Setting: true,
  Document: true, User: true, ArrowDown: true, Fold: true, Expand: true, Sunny: true, Moon: true,
  ElCard: Slot, ElTable: true, ElTableColumn: true, ElDialog: true, ElForm: true, ElFormItem: true, ElInput: true,
  ElTag: true, ElEmpty: true, ElAlert: true
}
let pinia, store, wrapper
async function render(page, role = 'VIEWER', root = App, locale = 'zh-CN') {
  setLocale(locale)
  data.route = reactive({ name: page, path: '/space', fullPath: '/space', query: {}, params: {}, meta: {}, matched: [{}] })
  store.setToken('fixture')
  store.setUserInfo({ id: 7, username: 'tester', role }, 'fixture')
  wrapper = shallowMount(root, { global: { plugins: [pinia, i18n], stubs: shell, directives: { loading() {} } } })
  await flushPromises()
}

beforeEach(() => {
  localStorage.clear()
  pinia = createPinia()
  setActivePinia(pinia)
  store = useUserStore()
  vi.stubGlobal('matchMedia', () => ({ matches: true, addEventListener: vi.fn(), removeEventListener: vi.fn() }))
  data.list.mockResolvedValue([])
  vi.clearAllMocks()
})
afterEach(() => { wrapper?.unmount(); vi.unstubAllGlobals() })

describe('AI entry in the existing application shell', () => {
  it.each(['zh-CN', 'en-US'])('has an accessible mobile launcher and never calls AI on page mount: %s', async locale => {
    await render('Dashboard', 'VIEWER', App, locale)
    const opener = wrapper.get('.header-right [data-testid="ai-trigger"]')
    expect(opener.attributes('aria-label')).toBe(translate('dfAi.title'))
    expect(opener.attributes('aria-haspopup')).toBe('dialog')
    expect(opener.text()).toContain('AI')
    expect(wrapper.find('[data-testid="command-palette-trigger"]').exists()).toBe(true)
    expect(data.request).not.toHaveBeenCalled()
    store.logout()
    await flushPromises()
    expect(wrapper.find('[data-testid="ai-trigger"]').exists()).toBe(false)
  })
  it.each(['Login', 'IdentityRecovery', 'NotFound', 'SecretList', 'Observability', 'DataSource', 'Unknown'])('hides the entry on %s for readers', async page => {
    await render(page)
    expect(wrapper.find('[data-testid="ai-trigger"]').exists()).toBe(false)
  })
  it.each(['VIEWER', 'DBA', 'ADMIN'])('keeps configuration access separate from the policy editor for %s', async role => {
    await render('SystemConfig', role, SystemConfig)
    expect(data.list).toHaveBeenCalledOnce()
    expect(wrapper.get('[data-testid="ai-config-model"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="ai-config-policy"]').exists()).toBe(role === 'ADMIN')
    expect(data.request).not.toHaveBeenCalled()
  })
})

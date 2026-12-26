import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { defineComponent, h, reactive } from 'vue'
import { flushPromises, shallowMount } from '@vue/test-utils'
import i18n, { setLocale, translate } from '@/i18n'
import { useUserStore } from '@/stores/user'
import App from './App.vue'

const api = vi.hoisted(() => ({ route: null, subscribe: vi.fn(), replace: vi.fn() }))
vi.mock('@/api/auth', () => ({ getUserInfo: vi.fn() }))
vi.mock('@/utils/realtime', () => ({ closeRealtime: vi.fn(), subscribeRealtime: api.subscribe }))
vi.mock('vue-router', () => ({ useRoute: () => api.route, useRouter: () => ({ currentRoute: { value: api.route }, replace: api.replace, push: vi.fn() }) }))
const Slot = defineComponent({ setup(_props, { slots }) { return () => h('div', [slots.title?.(), slots.default?.()]) } })
const Menu = defineComponent({ props: ['defaultActive'], setup(props, { slots }) { return () => h('div', { 'data-active': props.defaultActive }, slots.default?.()) } })
const MenuItem = defineComponent({ props: ['index'], setup(props, { slots }) { return () => h('a', { href: props.index }, slots.title?.()) } })
const MenuGroup = defineComponent({ props: ['title'], setup(props, { slots }) { return () => h('div', { 'data-menu-group': props.title }, slots.default?.()) } })
let wrapper
async function render({ mobile = false, locale = 'zh-CN', role = 'VIEWER' } = {}) {
  setLocale(locale)
  vi.stubGlobal('matchMedia', query => ({ matches: mobile && query === '(max-width: 767px)', addEventListener: vi.fn(), removeEventListener: vi.fn() }))
  const pinia = createPinia()
  setActivePinia(pinia)
  const user = useUserStore()
  user.setToken('reader')
  user.setUserInfo({ id: 12, username: 'reader', role }, 'reader')
  wrapper = shallowMount(App, { global: { plugins: [pinia, i18n], stubs: {
    ElConfigProvider: Slot, ElContainer: Slot, ElAside: Slot, ElHeader: Slot, ElMain: Slot,
    ElMenu: Menu, ElMenuItem: MenuItem, ElMenuItemGroup: MenuGroup, ElIcon: Slot, ElDropdown: Slot, ElDropdownItem: true, ElDropdownMenu: true,
    ElDrawer: Slot, ElButton: true, ElSelect: true, ElOption: true,
    RouterLink: { props: ['to'], template: '<a :href="to"><slot /></a>' },
    RouterView: true, IdentityRecovery: true, Coin: true, Odometer: true, Connection: true, FolderOpened: true,
    Position: true, Switch: true, Setting: true, Document: true, User: true, ArrowDown: true, Fold: true, Expand: true, Sunny: true, Moon: true
  } } })
  await flushPromises()
}

beforeEach(() => {
  localStorage.clear()
  vi.clearAllMocks()
  api.subscribe.mockReturnValue(vi.fn())
  api.route = reactive({ path: '/jobs/job-uuid', fullPath: '/jobs/job-uuid', query: {}, meta: { titleKey: 'routes.jobDesigner' }, matched: [{}] })
})
afterEach(() => { wrapper?.unmount(); wrapper = null; vi.unstubAllGlobals() })

describe('P1 jobs entry in the existing workbench menus', () => {
  it('adds the translated jobs entry and active prefix to desktop and drawer without removing /project', async () => {
    await render()
    expect(wrapper.findAll('[data-active] a[href="/jobs"]')).toHaveLength(2)
    expect(wrapper.findAll('[data-active] a[href="/project"]')).toHaveLength(2)
    expect(wrapper.findAll('[data-active="/jobs"]')).toHaveLength(2)
    expect(wrapper.findAll('[data-active] a[href="/jobs"]').every(link => link.text() === translate('nav.jobs'))).toBe(true)
    expect(wrapper.find('[data-active] a[href="/datasource"]').exists()).toBe(false)
    expect(wrapper.find('[data-active] a[href="/audit"]').exists()).toBe(false)
  })
  it('keeps the jobs and quick migration links in the mobile menu in English', async () => {
    await render({ mobile: true, locale: 'en-US' })
    expect(wrapper.findAll('[data-active] a[href="/jobs"]')).toHaveLength(1)
    expect(wrapper.get('a[href="/jobs"]').text()).toBe(translate('nav.jobs'))
    expect(wrapper.get('a[href="/project"]').text()).toBe(translate('nav.project'))
    expect(wrapper.get('[data-active="/jobs"]').exists()).toBe(true)
  })

  it('names the current page and translates both parent links when changing locale', async () => {
    api.route.path = api.route.fullPath = '/config/drivers'
    api.route.meta.titleKey = 'config.driverTitle'
    await render({ role: 'ADMIN' })
    const crumbs = wrapper.get('.breadcrumbs')
    expect(crumbs.attributes('aria-label')).toBe(translate('nav.breadcrumb'))
    expect(crumbs.findAll('a').map(link => link.attributes('href'))).toEqual(['/dashboard', '/config'])
    setLocale('en-US')
    await flushPromises()
    expect(crumbs.get('a[href="/config"]').text()).toBe(translate('nav.config'))
    expect(crumbs.get('[aria-current="page"]').text()).toBe(translate('config.driverTitle'))
  })

  it('shows a single unobtrusive delay notice and clears it after recovery', async () => {
    await render()
    const notify = api.subscribe.mock.calls.at(-1)[1]
    expect(wrapper.find('.realtime-delay').exists()).toBe(false)
    notify(true)
    notify(true)
    await flushPromises()
    expect(wrapper.findAll('.realtime-delay')).toHaveLength(1)
    expect(wrapper.get('.realtime-delay').text()).toBe(translate('app.realtimeDelayed'))
    notify(false)
    await flushPromises()
    expect(wrapper.find('.realtime-delay').exists()).toBe(false)
  })

  it.each(['ADMIN', 'DBA', 'VIEWER'])('groups the same permitted navigation on both surfaces for %s', async role => {
    await render({ role })
    const surfaces = wrapper.findAll('nav[aria-label="' + translate('nav.primary') + '"]')
    expect(surfaces).toHaveLength(2)
    const expected = ['/dashboard', '/jobs', '/project', '/workbench', '/schema-governance', ...(role === 'VIEWER' ? [] : ['/validation', '/datasource']), '/assets', '/typemapping', '/operations', '/operations/schedules', '/observability', '/alerts', ...(role === 'ADMIN' ? ['/config/drivers'] : []), '/config', ...(role === 'ADMIN' ? ['/config/users', '/secrets', '/audit'] : [])]
    for (const surface of surfaces) {
      expect(surface.findAll('a').map(item => item.attributes('href'))).toEqual(expected)
      const groups = surface.findAll('[data-menu-group]')
      expect(groups.map(item => item.attributes('data-menu-group'))).toEqual(['development', 'resources', 'operations', 'administration'].map(key => translate(`nav.groups.${key}`)))
    }
  })

  it.each(['ADMIN', 'DBA', 'VIEWER'])('keeps one menu tab stop on a task report for %s', async role => {
    api.route.path = api.route.fullPath = '/validation/23'
    api.route.meta.titleKey = 'routes.validation'
    await render({ role })
    expect(wrapper.get('.breadcrumbs a[href="/project"]').text()).toBe(translate('nav.project'))
    for (const surface of wrapper.findAll('nav[aria-label="' + translate('nav.primary') + '"]')) {
      const current = surface.findAll('[aria-current="page"]')
      expect(current).toHaveLength(1)
      expect(current[0].attributes('href')).toBe('/project')
      expect(surface.findAll('[tabindex="0"]')).toHaveLength(1)
      expect(current[0].attributes('tabindex')).toBe('0')
    }
  })

  it('activates monitoring on desktop and mobile with translated group labels', async () => {
    api.route.path = api.route.fullPath = '/operations'
    api.route.meta.titleKey = 'routes.operations'
    await render({ mobile: true, locale: 'en-US' })
    expect(wrapper.get('a[href="/operations"]').text()).toBe(translate('nav.operations'))
    expect(wrapper.get('[data-active="/operations"]').exists()).toBe(true)
  })
})

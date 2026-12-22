import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import i18n, { setLocale, translate } from '@/i18n'
import Login from './Login.vue'

const api = vi.hoisted(() => ({ login: vi.fn(), getUserInfo: vi.fn() }))
vi.mock('@/api/auth', () => api)
let wrapper

async function renderLogin() {
  const router = createRouter({ history: createMemoryHistory(), routes: [{ path: '/login', component: Login }] })
  await router.push('/login')
  wrapper = mount(Login, { global: { plugins: [createPinia(), router, i18n, ElementPlus] } })
  await flushPromises()
  return wrapper
}
beforeEach(() => {
  localStorage.clear()
  document.documentElement.classList.remove('dark')
  setLocale('zh-CN')
  vi.clearAllMocks()
})
afterEach(() => {
  wrapper?.unmount()
  document.documentElement.classList.remove('dark')
  localStorage.clear()
})

describe('public sign-in appearance and accessible controls', () => {
  it('keeps visible field labels, autocomplete and an accessible page heading', async () => {
    await renderLogin()
    expect(wrapper.find('main').exists()).toBe(true)
    expect(wrapper.find('h1').text()).toBe(translate('app.name'))
    expect(wrapper.find('#story-title').text()).toContain(translate('auth.landing.headlineAccent'))
    expect(wrapper.find('[aria-label="' + translate('auth.landing.pipeline') + '"]').exists()).toBe(true)
    expect(wrapper.findAll('.login-capabilities li')).toHaveLength(3)
    expect(wrapper.find('input[autocomplete="username"]').attributes('aria-label')).toBe(translate('auth.username'))
    expect(wrapper.find('input[autocomplete="current-password"]').attributes('aria-label')).toBe(translate('auth.password'))
    expect(wrapper.findAll('.el-form-item__label').map(label => label.text())).toEqual([
      translate('auth.username'), translate('auth.password')
    ])
  })
  it('exposes required inputs and attaches translated field errors to the matching control', async () => {
    await renderLogin()
    const fields = wrapper.findAll('.login-form input')
    expect(fields).toHaveLength(2)
    for (const input of fields) {
      expect(input.attributes('aria-required')).toBe('true')
      expect(input.attributes('aria-describedby')).toBeUndefined()
    }
    const form = wrapper.findComponent({ name: 'ElForm' })
    form.vm.$emit('validate', 'username', false, translate('auth.usernameRequired'))
    await flushPromises()
    const errorId = fields[0].attributes('aria-describedby')
    expect(fields[0].attributes('aria-invalid')).toBe('true')
    expect(fields[1].attributes('aria-invalid')).toBe('false')
    expect(wrapper.get(`#${errorId}`).text()).toBe(translate('auth.usernameRequired'))
    setLocale('en-US')
    await flushPromises()
    expect(wrapper.get(`#${errorId}`).text()).toBe(translate('auth.usernameRequired'))
    await fields[0].setValue('demo')
    expect(fields[0].attributes('aria-invalid')).toBe('false')
    expect(fields[0].attributes('aria-describedby')).toBeUndefined()
    expect(api.login).not.toHaveBeenCalled()
  })
  // Real form validation is exercised in the browser: Node's native ESM import of
  // async-validator 4.2.5 exposes { default: Schema } inside externalized Element Plus.
  // These jsdom checks intentionally cover only appearance and public theme behavior.
  it('offers a public theme toggle with localized labels and persists the choice', async () => {
    await renderLogin()
    expect(wrapper.findComponent({ name: 'ElForm' }).props('validateOnRuleChange')).toBe(false)
    expect(wrapper.find('.login-style').attributes('aria-label')).toBe(translate('app.visualStyle'))
    const toggle = wrapper.find('.login-theme')
    expect(toggle.attributes('aria-label')).toBe(translate('app.themeToDark'))
    await toggle.trigger('click')
    expect(document.documentElement.classList.contains('dark')).toBe(true)
    expect(toggle.attributes('aria-pressed')).toBe('true')
    expect(localStorage.getItem('theme')).toBe('dark')
    setLocale('en-US')
    await flushPromises()
    expect(toggle.attributes('aria-label')).toBe('Switch to light theme')
    expect(wrapper.findAll('.el-form-item__label').map(label => label.text())).toEqual(['Username', 'Password'])
    expect(wrapper.findAll('.el-form-item__error')).toHaveLength(0)
  })
})

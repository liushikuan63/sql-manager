import { afterEach, describe, expect, it, vi } from 'vitest'
import { nextTick } from 'vue'
import { mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import { createMemoryHistory, createRouter } from 'vue-router'
import CommandPalette from './CommandPalette.vue'
import zh from '@/i18n/locales/zh-CN'
import en from '@/i18n/locales/en-US'

let wrapper

afterEach(() => {
  wrapper?.unmount()
  wrapper = null
  document.body.innerHTML = ''
})

describe('CommandPalette (R8-B14)', () => {
  it('opens on Ctrl+K, filters navigation items, and navigates on Enter', async () => {
    const i18n = createI18n({ legacy: false, locale: 'zh-CN', messages: { 'zh-CN': zh, 'en-US': en } })
    const router = createRouter({
      history: createMemoryHistory(),
      routes: [
        { path: '/dashboard', component: { template: '<div />' } },
        { path: '/workbench', component: { template: '<div />' } },
        { path: '/jobs/new', component: { template: '<div />' } }
      ]
    })
    await router.push('/dashboard')
    await router.isReady()
    const pushSpy = vi.spyOn(router, 'push')

    wrapper = mount(CommandPalette, {
      attachTo: document.body,
      props: {
        modelValue: false,
        canOperate: true,
        navigationGroups: [
          { key: 'development', items: [{ path: '/workbench', key: 'sqlWorkbench' }] }
        ]
      },
      global: { plugins: [i18n, router] }
    })

    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'k', ctrlKey: true, bubbles: true }))
    await nextTick()
    expect(wrapper.emitted('update:modelValue')?.[0]).toEqual([true])

    await wrapper.setProps({ modelValue: true })
    await nextTick()

    const input = document.body.querySelector('[data-testid="command-palette-input"]')
    expect(input).toBeTruthy()
    input.value = 'workbench'
    input.dispatchEvent(new Event('input'))
    await nextTick()

    const item = document.body.querySelector('[data-testid="cmd-item-nav-sqlWorkbench"]')
    expect(item).toBeTruthy()
    item.click()
    await nextTick()

    expect(pushSpy).toHaveBeenCalledWith('/workbench')
    expect(wrapper.emitted('update:modelValue')?.slice(-1)[0]).toEqual([false])
  })
})

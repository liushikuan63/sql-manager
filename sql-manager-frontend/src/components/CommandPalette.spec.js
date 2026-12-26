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
  delete window.HTMLDialogElement.prototype.showModal
  delete window.HTMLDialogElement.prototype.close
  vi.restoreAllMocks()
  document.body.innerHTML = ''
})

describe('CommandPalette (R8-B14)', () => {
  it('opens on Ctrl+K, filters navigation items, and navigates on Enter', async () => {
    const opener = document.createElement('button')
    document.body.append(opener)
    opener.focus()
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

    // jsdom has no modal focus management. The browser check uses the native methods.
    const prototype = window.HTMLDialogElement.prototype
    const show = vi.fn(function () { this.querySelector('[autofocus]').focus() })
    const close = vi.fn(() => opener.focus())
    Object.defineProperties(prototype, {
      showModal: { configurable: true, value: show },
      close: { configurable: true, value: close }
    })
    await wrapper.setProps({ modelValue: true })
    await nextTick()

    const input = document.body.querySelector('[data-testid="command-palette-input"]')
    expect(show).toHaveBeenCalledTimes(1)
    expect(document.activeElement).toBe(input)
    const closeButton = document.querySelector('.cmd-palette-kbd')
    input.dispatchEvent(new KeyboardEvent('keydown', { key: 'Tab', shiftKey: true, bubbles: true }))
    expect(document.activeElement).toBe(closeButton)
    closeButton.dispatchEvent(new KeyboardEvent('keydown', { key: 'Tab', bubbles: true }))
    expect(document.activeElement).toBe(input)
    input.value = 'workbench'
    input.dispatchEvent(new Event('input'))
    await nextTick()

    const item = document.body.querySelector('[data-testid="cmd-item-nav-sqlWorkbench"]')
    expect(item).toBeTruthy()
    input.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true, isComposing: true }))
    expect(pushSpy).not.toHaveBeenCalled()
    input.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true }))
    await nextTick()

    await wrapper.setProps({ modelValue: false })
    expect(close).toHaveBeenCalledTimes(1)
    expect(pushSpy).toHaveBeenCalledWith('/workbench')
    expect(wrapper.emitted('update:modelValue')?.slice(-1)[0]).toEqual([false])
  })
})

import { afterEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, nextTick, ref } from 'vue'
import { mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import zh from '@/i18n/locales/zh-CN'
import en from '@/i18n/locales/en-US'
import FlowNodeDialog from './FlowNodeDialog.vue'

let wrapper
const Harness = defineComponent({
  components: { FlowNodeDialog }, setup: () => ({ open: ref(false) }),
  template: `<section><button id="edit" @click="open = true">Edit</button>
    <button id="protected" inert>Hidden</button>
    <FlowNodeDialog v-model="open" title="MAP · orders">
      <input id="mapping" aria-label="Alias"><button id="child" @keydown.esc.stop>Choose</button>
    </FlowNodeDialog></section>`
})
async function openDialog(locale = 'zh-CN') {
  wrapper = mount(Harness, { attachTo: document.body, global: { plugins: [createI18n({ legacy: false, locale, messages: { 'zh-CN': zh, 'en-US': en } })] } })
  const button = wrapper.get('#edit')
  expect(wrapper.get('[role=dialog]').isVisible()).toBe(false)
  button.element.focus()
  await button.trigger('click')
  await nextTick()
  expect(wrapper.get('[role=dialog]').isVisible()).toBe(true)
}
afterEach(() => { wrapper?.unmount(); wrapper = null })

describe('Node configuration dialog', () => {
  it.each(['zh-CN', 'en-US'])('labels, confines Tab and restores focus without discarding fields: %s', async locale => {
    await openDialog(locale)
    const modal = wrapper.get('[role=dialog]')
    const close = wrapper.get('[data-testid="node-dialog-close"]')
    const done = wrapper.get('[data-testid="node-dialog-done"]')
    expect(modal.attributes('aria-modal')).toBe('true')
    expect(document.getElementById(modal.attributes('aria-labelledby')).textContent).toContain('MAP · orders')
    expect(done.text()).toBe(locale === 'zh-CN' ? '返回画布' : 'Back to canvas')
    const heading = modal.get('h2')
    expect(heading.attributes('tabindex')).toBe('-1')
    expect(document.activeElement).toBe(heading.element)
    expect(wrapper.get('#edit').element.hasAttribute('inert')).toBe(true)
    expect(heading.element.dispatchEvent(new KeyboardEvent('keydown', { key: 'Tab', bubbles: true, cancelable: true }))).toBe(true)
    await heading.trigger('keydown', { key: 'Tab', shiftKey: true })
    expect(document.activeElement).toBe(done.element)
    close.element.focus()
    await close.trigger('keydown', { key: 'Tab', shiftKey: true })
    expect(document.activeElement).toBe(done.element)
    await done.trigger('keydown', { key: 'Tab' })
    expect(document.activeElement).toBe(close.element)
    const input = wrapper.get('#mapping')
    await input.setValue('new_name')
    await done.trigger('click')
    await nextTick()
    expect(modal.isVisible()).toBe(false)
    expect(document.activeElement).toBe(wrapper.get('#edit').element)
    expect(wrapper.get('#edit').element.hasAttribute('inert')).toBe(false)
    expect(wrapper.get('#protected').element.hasAttribute('inert')).toBe(true)
    await wrapper.get('#edit').trigger('click')
    expect(wrapper.get('#mapping').element).toBe(input.element)
    expect(input.element.value).toBe('new_name')
    await close.trigger('click')
    expect(modal.isVisible()).toBe(false)
  })
  it('leaves nested selectors in charge of Escape, and suppresses page shortcuts only inside', async () => {
    await openDialog()
    const input = wrapper.get('#mapping')
    await wrapper.get('#child').trigger('keydown', { key: 'Escape' })
    await input.trigger('keydown', { key: 'Escape', isComposing: true })
    const shortcut = vi.fn()
    window.addEventListener('keydown', shortcut)
    try {
      await input.trigger('keydown', { key: 'k', ctrlKey: true })
      await input.trigger('keydown', { key: 's', metaKey: true })
      expect(shortcut).not.toHaveBeenCalled()
      expect(wrapper.get('[role=dialog]').isVisible()).toBe(true)
      await input.trigger('keydown', { key: 'Escape' })
      expect(wrapper.get('[role=dialog]').isVisible()).toBe(false)
      await wrapper.get('#edit').trigger('keydown', { key: 'k', ctrlKey: true })
      expect(shortcut).toHaveBeenCalledOnce()
    } finally { window.removeEventListener('keydown', shortcut) }
  })
  it('allows immediate Escape even when the browser drops focus to the document', async () => {
    await openDialog()
    wrapper.get('[role="dialog"] h2').element.blur()
    expect(document.activeElement).toBe(document.body)
    const escape = () => document.body.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true }))
    expect(escape()).toBe(false)
    await nextTick()
    expect(wrapper.get('[role=dialog]').isVisible()).toBe(false)
    expect(document.activeElement).toBe(wrapper.get('#edit').element)
    expect(escape()).toBe(true)
  })

  it('waits for the layer to be displayed before moving focus', async () => {
    const focus = HTMLElement.prototype.focus
    const spy = vi.spyOn(HTMLElement.prototype, 'focus').mockImplementation(function (...args) {
      if (!this.closest('.node-config-layer')?.style.display) focus.apply(this, args)
    })
    try {
      await openDialog()
      expect(document.activeElement).toBe(wrapper.get('[role="dialog"] h2').element)
    } finally { spy.mockRestore() }
  })

  it('leaves the next deliberate keyboard activation of Close available', async () => {
    await openDialog()
    const heading = wrapper.get('[role="dialog"] h2')
    expect(document.activeElement).toBe(heading.element)
    const close = wrapper.get('[data-testid="node-dialog-close"]')
    close.element.focus()
    for (const type of ['keydown', 'keypress']) {
      expect(close.element.dispatchEvent(new KeyboardEvent(type, { key: 'Enter', bubbles: true, cancelable: true }))).toBe(true)
    }
    close.element.dispatchEvent(new MouseEvent('click', { detail: 0, bubbles: true, cancelable: true }))
    await nextTick()
    expect(wrapper.get('[role=dialog]').isVisible()).toBe(false)
    expect(document.activeElement).toBe(wrapper.get('#edit').element)
  })

  it('restores only the background elements it locked on teardown', async () => {
    await openDialog()
    const edit = wrapper.get('#edit').element
    expect(edit.hasAttribute('inert')).toBe(true)
    wrapper.unmount(); wrapper = null
    expect(edit.hasAttribute('inert')).toBe(false)
  })
})

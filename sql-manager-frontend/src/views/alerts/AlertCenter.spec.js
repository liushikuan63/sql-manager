import { afterEach, describe, expect, it, vi } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import AlertCenter from './AlertCenter.vue'
import zh from '@/i18n/locales/zh-CN'
import en from '@/i18n/locales/en-US'

const api = vi.hoisted(() => ({ listChannels: vi.fn(), listRules: vi.fn(), listDeliveries: vi.fn(), saveRule: vi.fn() }))
const notify = vi.hoisted(() => ({ error: vi.fn(), success: vi.fn() }))
vi.mock('@/api/observability', () => ({ alertApi: api }))
vi.mock('@/stores/user', () => ({ useUserStore: () => ({ canOperate: true }) }))
vi.mock('element-plus', () => ({ ElMessage: notify, ElMessageBox: {} }))

const passthrough = { template: '<div><slot /></div>' }
const stubs = {
  ElButton: { template: '<button><slot /></button>' },
  ElDialog: { props: ['modelValue'], template: '<section v-if="modelValue"><slot /><slot name="footer" /></section>' },
  ElTabs: passthrough, ElTabPane: passthrough, ElForm: passthrough, ElFormItem: passthrough, ElTag: passthrough,
  ElInput: { props: ['modelValue'], template: `<input :value="modelValue" @input="$emit('update:modelValue', $event.target.value)" />` },
  ElInputNumber: { props: ['modelValue'], template: `<input type="number" :value="modelValue" @input="$emit('update:modelValue', Number($event.target.value))" />` },
  ElSelect: {
    props: ['modelValue', 'multiple'],
    template: `<select :value="modelValue" @change="$emit('update:modelValue', Array.isArray(modelValue) ? [$event.target.value] : $event.target.value)"><slot /></select>`
  },
  ElOption: { props: ['label', 'value'], template: '<option :value="value">{{ label }}</option>' },
  ElTable: { props: ['data'], template: '<div><slot v-if="data.length" /></div>' },
  ElTableColumn: {
    props: ['prop', 'label'],
    template: '<div>{{ label }}<slot :row="$parent.data[0]">{{ $parent.data[0][prop] }}</slot></div>'
  },
  ElEmpty: true, ElSwitch: true, ElCheckbox: true
}

let wrapper
async function render(locale, threshold = { durationMs: 50 }) {
  api.listChannels.mockResolvedValue([{ id: 'mail', name: 'Ops', channelType: 'EMAIL' }])
  api.listRules.mockResolvedValue([{ id: 'rule-7', name: 'latency', scopeType: 'FLOW', scopeId: 'flow-42', eventType: 'SLA_BREACH', threshold }])
  api.listDeliveries.mockResolvedValue([{ runId: 'run-42', executionGeneration: 15, ruleId: 'rule-7', channelId: 'mail',
    deliveryKey: 'ALERT:stable', attempt: 2, eventType: 'SLA_BREACH', status: 'SENT' }])
  wrapper = mount(AlertCenter, {
    global: {
      plugins: [createI18n({ legacy: false, locale, messages: { 'zh-CN': zh, 'en-US': en } })],
      stubs, directives: { loading: () => {} }
    }
  })
  await flushPromises()
  return wrapper
}

afterEach(() => {
  wrapper?.unmount()
  vi.clearAllMocks()
})

describe.each([['zh-CN', zh], ['en-US', en]])('Alert Center (%s)', (locale, messages) => {
  it('shows the rule threshold and correlates a receipt with its run, rule, generation and retry', async () => {
    const view = await render(locale)
    const text = view.text()
    expect(text).toContain('50 ms')
    expect(text).toContain('run-42')
    expect(text).toContain('rule-7')
    expect(text).toContain('15')
    expect(text).toContain('ALERT:stable')
    expect(text).toContain(messages.dfEvents.attempt)
    expect(text).not.toContain('dfEvents.')
  })

  it('marks a legacy SLA rule as inactive and requires an explicit duration when adding one', async () => {
    const view = await render(locale, null)
    expect(view.text()).toContain(locale === 'zh-CN' ? '缺少 SLA 阈值，规则不生效' : 'Missing SLA threshold; rule inactive')
    expect(view.text()).not.toMatch(/使用运行的 SLA 阈值|Use run SLA threshold/)
    await view.findAll('button').find(b => b.text() === messages.alerts.addRule).trigger('click')
    const dialog = view.get('section')
    await dialog.get('input').setValue('explicit')
    const [, event, channel] = dialog.findAll('select')
    await channel.setValue('mail')
    await event.setValue('SLA_BREACH')
    const duration = dialog.get('input[inputmode="numeric"]')
    expect(duration.element.value).toBe('')
    const save = dialog.findAll('button').find(b => b.text() === messages.alerts.save)
    await save.trigger('click')
    expect(api.saveRule).not.toHaveBeenCalled()
    expect(notify.error).toHaveBeenCalledWith(messages.dfEvents.slaRequired)
    await duration.setValue('0')
    await save.trigger('click')
    expect(api.saveRule).toHaveBeenCalledWith(expect.objectContaining({ threshold: { durationMs: 0 } }), { silent: true })
  })

  it('validates a schedule, preserves a zero threshold and resets values when the metric changes', async () => {
    const view = await render(locale)
    await view.findAll('button').find(b => b.text() === messages.alerts.addRule).trigger('click')
    const dialog = view.get('section')
    await dialog.get('input').setValue('watch')
    const [scope, event, channel] = dialog.findAll('select')
    await scope.setValue('SCHEDULE')
    await channel.setValue('mail')
    await event.setValue('SLA_BREACH')
    const threshold = () => dialog.get('input[inputmode="numeric"]')
    await threshold().setValue('45000')
    const save = dialog.findAll('button').find(b => b.text() === messages.alerts.save)
    await save.trigger('click')
    expect(api.saveRule).not.toHaveBeenCalled()
    expect(notify.error).toHaveBeenCalledWith(messages.dfEvents.scopeRequired)
    await dialog.findAll('input')[1].setValue('  schedule-1  ')
    await event.setValue('REJECT_THRESHOLD')
    expect(threshold().element.value).toBe('0')
    for (const value of ['-1', '', '0.1', '9007199254740992']) {
      await threshold().setValue(value)
      await save.trigger('click')
      expect(api.saveRule).not.toHaveBeenCalled()
      expect(notify.error).toHaveBeenLastCalledWith(messages.dfEvents.invalidThreshold)
    }
    await threshold().setValue('0')
    await save.trigger('click')
    expect(api.saveRule).toHaveBeenCalledTimes(1)
    expect(api.saveRule).toHaveBeenCalledWith({
      name: 'watch', scopeType: 'SCHEDULE', scopeId: 'schedule-1', eventType: 'REJECT_THRESHOLD',
      threshold: { rejectedRows: 0 }, channelIds: ['mail'], cooldownSeconds: 600, enabled: true
    }, { silent: true })
  })

  it('submits a strict duration in milliseconds and does not leak it into a non-metric rule', async () => {
    const view = await render(locale)
    for (const metric of [true, false]) {
      await view.findAll('button').find(b => b.text() === messages.alerts.addRule).trigger('click')
      const dialog = view.get('section')
      await dialog.get('input').setValue('watch')
      const [, event, channel] = dialog.findAll('select')
      await channel.setValue('mail')
      await event.setValue('SLA_BREACH')
      await dialog.get('input[inputmode="numeric"]').setValue('3000')
      if (!metric) await event.setValue('RUN_FAILED')
      await dialog.findAll('button').find(b => b.text() === messages.alerts.save).trigger('click')
      await flushPromises()
      const payload = api.saveRule.mock.calls.at(-1)[0]
      expect(payload.scopeId).toBeNull()
      if (metric) expect(payload.threshold).toEqual({ durationMs: 3000 })
      else expect(payload.threshold).toBeUndefined()
    }
  })
})

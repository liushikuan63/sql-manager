import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import { createPinia, setActivePinia } from 'pinia'
import RejectReplayDrawer from './RejectReplayDrawer.vue'
import { ecosystemApi } from '@/api/ecosystem'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useUserStore } from '@/stores/user'
import zh from '@/i18n/locales/zh-CN'
import en from '@/i18n/locales/en-US'

vi.mock('@/api/ecosystem', () => ({
  ecosystemApi: {
    listRejects: vi.fn(),
    replayRejects: vi.fn(),
    listReplayReceipts: vi.fn(),
    resolveReplayReceipt: vi.fn()
  }
}))
vi.mock('element-plus', async () => {
  const actual = await vi.importActual('element-plus')
  return {
    ...actual,
    ElMessage: { ...actual.ElMessage, success: vi.fn(), warning: vi.fn(), error: vi.fn() },
    ElMessageBox: { ...actual.ElMessageBox, confirm: vi.fn(), prompt: vi.fn() }
  }
})

const rows = [
  { lineNumber: 1, reason: 'BAD_A', payload: { id: 'A', value: 'bad', _rejectReason: 'BAD_A' } },
  { lineNumber: 2, reason: 'BAD_B', payload: { id: 'B', value: 'bad', _rejectReason: 'BAD_B' } }
]
const successful = {
  replayReceiptId: 'replay-receipt-1', status: 'SUCCEEDED', realRunTriggered: false,
  replayed: 1, writtenToTarget: 1, failed: 0, idempotentReplay: false
}
const ElButtonStub = {
  props: ['disabled', 'loading', 'type'],
  emits: ['click'],
  template: '<button v-bind="$attrs" :disabled="disabled" @click="$emit(\'click\')"><slot /></button>'
}
const ElTableStub = {
  props: ['data'],
  emits: ['selection-change'],
  template: '<div><button data-testid="select-first" @click="$emit(\'selection-change\', data.slice(0, 1))">select</button><span v-for="row in data" :key="row.lineNumber">{{ JSON.stringify(row.payload) }}</span><slot /><slot name="empty" /></div>'
}
let wrapper
function mountDrawer(locale = 'zh-CN', runId = 'run-a') {
  setActivePinia(createPinia())
  const user = useUserStore()
  user.setToken('test-session')
  user.setUserInfo({ id: 7, username: 'operator', role: 'ADMIN' })
  wrapper = mount(RejectReplayDrawer, {
    props: { visible: true, runId },
    global: {
      plugins: [createI18n({ legacy: false, locale, messages: { 'zh-CN': zh, 'en-US': en } })],
      stubs: {
        'el-drawer': { template: '<section><slot /></section>' },
        'el-input': {
          props: ['modelValue', 'size', 'placeholder'],
          emits: ['update:modelValue'],
          template: '<input :value="modelValue" :placeholder="placeholder" @input="$emit(\'update:modelValue\', $event.target.value)" />'
        },
        'el-table': ElTableStub,
        'el-table-column': { template: '<div><slot name="default" /></div>' },
        'el-alert': { template: '<aside><slot /></aside>' },
        'el-button': ElButtonStub,
        'el-empty': { template: '<div />' }
      }
    }
  })
  return wrapper
}
async function selectFirstRow() {
  await wrapper.get('[data-testid="select-first"]').trigger('click')
}
async function enterPatch() {
  const inputs = wrapper.findAll('input')
  await inputs[0].setValue('value')
  await inputs[1].setValue('fixed')
}

beforeEach(() => {
  ecosystemApi.listRejects.mockReset().mockResolvedValue({ data: { records: rows } })
  ecosystemApi.replayRejects.mockReset()
  ecosystemApi.listReplayReceipts.mockReset().mockResolvedValue({ data: { receipts: [] } })
  ecosystemApi.resolveReplayReceipt.mockReset()
  ElMessage.success.mockReset(); ElMessage.warning.mockReset(); ElMessage.error.mockReset()
  ElMessageBox.confirm.mockReset().mockResolvedValue(true)
  ElMessageBox.prompt.mockReset().mockResolvedValue({ value: 'Verified target table' })
  sessionStorage.clear()
})
afterEach(() => { wrapper?.unmount(); wrapper = null; vi.restoreAllMocks() })

describe('RejectReplayDrawer replay safety', () => {
  it('blocks replay with an empty patch before confirmation or request', async () => {
    mountDrawer()
    await flushPromises()
    await selectFirstRow()
    await wrapper.get('[data-testid="reject-replay-btn"]').trigger('click')
    expect(ElMessageBox.confirm).not.toHaveBeenCalled()
    expect(ecosystemApi.replayRejects).not.toHaveBeenCalled()
  })

  it('requires confirmation and reports a durable receipt rather than a child run', async () => {
    ecosystemApi.replayRejects.mockResolvedValue({ data: successful })
    mountDrawer()
    await flushPromises()
    await selectFirstRow()
    await enterPatch()
    await wrapper.get('[data-testid="reject-replay-btn"]').trigger('click')
    await vi.waitFor(() => expect(ecosystemApi.replayRejects).toHaveBeenCalledOnce())
    await flushPromises()
    expect(ElMessageBox.confirm).toHaveBeenCalledOnce()
    expect(wrapper.text()).toContain('replay-receipt-1')
    expect(wrapper.text()).not.toContain('Created replay run')
    expect(wrapper.find('[data-testid="reject-replay-child-run-id"]').exists()).toBe(false)
    expect(ElMessage.success).toHaveBeenCalledOnce()
  })

  it('renders UNKNOWN as warning and reuses the idempotency key after drawer remount', async () => {
    ecosystemApi.replayRejects.mockResolvedValue({ data: { replayReceiptId: 'replay-unknown-1', status: 'UNKNOWN' } })
    mountDrawer()
    await flushPromises()
    await selectFirstRow()
    await enterPatch()
    await wrapper.get('[data-testid="reject-replay-btn"]').trigger('click')
    await vi.waitFor(() => expect(ecosystemApi.replayRejects).toHaveBeenCalledOnce())
    await flushPromises()
    expect(ElMessage.warning).toHaveBeenCalledOnce()
    expect(ElMessage.success).not.toHaveBeenCalled()
    expect(wrapper.text()).toContain(zh.ecosystem.replayUnknown)
    const key = ecosystemApi.replayRejects.mock.calls[0][2]
    expect(key).toBeTruthy()
    wrapper.unmount()
    wrapper = null
    mountDrawer()
    await flushPromises()
    expect(wrapper.text()).toContain(zh.ecosystem.replayUnknown)
    expect(wrapper.get('[data-testid="reject-replay-btn"]').attributes('disabled')).toBeDefined()
    expect(ecosystemApi.replayRejects).toHaveBeenCalledTimes(1)
  })

  it('normalizes an unknown persisted state to the fail-closed warning', async () => {
    ecosystemApi.replayRejects.mockResolvedValue({ data: { replayReceiptId: 'future-1', status: 'FUTURE_STATE' } })
    mountDrawer()
    await flushPromises()
    await selectFirstRow()
    await enterPatch()
    await wrapper.get('[data-testid="reject-replay-btn"]').trigger('click')
    await vi.waitFor(() => expect(ecosystemApi.replayRejects).toHaveBeenCalledOnce())
    await flushPromises()
    expect(ElMessage.warning).toHaveBeenCalledOnce()
    expect(wrapper.text()).toContain(zh.ecosystem.replayUnknown)
    expect(wrapper.get('[data-testid="reject-replay-btn"]').attributes('disabled')).toBeDefined()
  })


  it('aborts instead of replaying the wrong run when runId changes during confirmation', async () => {
    let resolveConfirm
    ElMessageBox.confirm.mockReturnValue(new Promise(resolve => { resolveConfirm = resolve }))
    mountDrawer()
    await flushPromises()
    await selectFirstRow()
    await enterPatch()
    await wrapper.get('[data-testid="reject-replay-btn"]').trigger('click')
    await wrapper.setProps({ runId: 'run-b' })
    resolveConfirm(true)
    await flushPromises()
    expect(ecosystemApi.replayRejects).not.toHaveBeenCalled()
  })

  it('ignores duplicate confirmation while a replay confirmation is pending', async () => {
    let resolveConfirm
    ElMessageBox.confirm.mockReturnValue(new Promise(resolve => { resolveConfirm = resolve }))
    ecosystemApi.replayRejects.mockResolvedValue({ data: successful })
    mountDrawer()
    await flushPromises()
    await selectFirstRow()
    await enterPatch()
    const button = wrapper.get('[data-testid="reject-replay-btn"]')
    await button.trigger('click')
    await button.trigger('click')
    expect(ElMessageBox.confirm).toHaveBeenCalledOnce()
    expect(ecosystemApi.replayRejects).not.toHaveBeenCalled()
    resolveConfirm(true)
    await vi.waitFor(() => expect(ecosystemApi.replayRejects).toHaveBeenCalledOnce())
    await flushPromises()
    expect(wrapper.text()).toContain('replay-receipt-1')
  })
  it('does not let a delayed replay failure for run A block run B', async () => {
    let rejectReplay
    ecosystemApi.replayRejects.mockImplementation(() => new Promise((resolve, reject) => { rejectReplay = reject }))
    mountDrawer('zh-CN', 'run-a')
    await flushPromises()
    await selectFirstRow()
    await enterPatch()
    await wrapper.get('[data-testid="reject-replay-btn"]').trigger('click')
    await vi.waitFor(() => expect(ecosystemApi.replayRejects).toHaveBeenCalledOnce())
    await flushPromises()
    await wrapper.setProps({ runId: 'run-b' })
    await flushPromises()
    rejectReplay({ response: { status: 500 } })
    await flushPromises()
    expect(ElMessage.warning).not.toHaveBeenCalled()
    expect(wrapper.text()).not.toContain(zh.ecosystem.replayUnknown)
    expect(sessionStorage.getItem('reject-replay-unknown:run-a')).toBeTruthy()
  })

  it('does not let a delayed read for run A replace run B rows', async () => {
    let resolveA
    ecosystemApi.listRejects.mockImplementation(runId => runId === 'run-a'
      ? new Promise(resolve => { resolveA = resolve })
      : Promise.resolve({ data: { records: [{ lineNumber: 9, payload: { id: 'B-only' } }] } }))
    mountDrawer('zh-CN', 'run-a')
    await wrapper.setProps({ runId: 'run-b' })
    await flushPromises()
    resolveA({ data: { records: [{ lineNumber: 1, payload: { id: 'A-only' } }] } })
    await flushPromises()
    expect(wrapper.text()).toContain('B-only')
    expect(wrapper.text()).not.toContain('A-only')
  })

  it('blocks replay and warns once without error toast when status is APPLYING', async () => {
    ecosystemApi.replayRejects.mockResolvedValue({ data: { replayReceiptId: 'replay-applying-1', status: 'APPLYING' } })
    mountDrawer()
    await flushPromises()
    await selectFirstRow()
    await enterPatch()
    await wrapper.get('[data-testid="reject-replay-btn"]').trigger('click')
    await vi.waitFor(() => expect(ecosystemApi.replayRejects).toHaveBeenCalledOnce())
    await flushPromises()
    expect(ElMessage.warning).toHaveBeenCalledOnce()
    expect(ElMessage.error).not.toHaveBeenCalled()
    expect(wrapper.get('[data-testid="reject-replay-btn"]').attributes('disabled')).toBeDefined()
    wrapper.unmount()
    wrapper = null
    mountDrawer()
    await flushPromises()
    expect(wrapper.get('[data-testid="reject-replay-btn"]').attributes('disabled')).toBeDefined()
  })

  it('does not treat HTTP 200 business 4xx apiError without response object as UNKNOWN lock', async () => {
    const bizErr = Object.assign(new Error('Validation rejected'), { code: 422 })
    ecosystemApi.replayRejects.mockRejectedValue(bizErr)
    mountDrawer()
    await flushPromises()
    await selectFirstRow()
    await enterPatch()
    await wrapper.get('[data-testid="reject-replay-btn"]').trigger('click')
    await vi.waitFor(() => expect(ecosystemApi.replayRejects).toHaveBeenCalledOnce())
    await flushPromises()
    expect(ElMessage.error).toHaveBeenCalledWith('Validation rejected')
    expect(ElMessage.warning).not.toHaveBeenCalled()
    expect(sessionStorage.getItem('reject-replay-unknown:run-1')).toBeNull()
    expect(wrapper.get('[data-testid="reject-replay-btn"]').attributes('disabled')).toBeUndefined()
  })

  it('syncs server UNKNOWN receipt and lets ADMIN resolve and unlock replay', async () => {
    ecosystemApi.listReplayReceipts.mockResolvedValueOnce({
      data: { receipts: [{ replayId: 'replay-srv-1', state: 'UNKNOWN' }] }
    })
    ecosystemApi.resolveReplayReceipt.mockResolvedValueOnce({
      data: { replayId: 'replay-srv-1', state: 'FAILED_KNOWN' }
    })
    mountDrawer('zh-CN', 'run-srv')
    await flushPromises()
    expect(wrapper.get('[data-testid="reject-replay-receipt-id"]').text()).toBe('replay-srv-1')
    expect(wrapper.get('[data-testid="reject-replay-btn"]').attributes('disabled')).toBeDefined()
    await wrapper.get('[data-testid="reject-resolve-failed-btn"]').trigger('click')
    await flushPromises()
    expect(ecosystemApi.resolveReplayReceipt).toHaveBeenCalledWith('run-srv', 'replay-srv-1', {
      targetState: 'FAILED_KNOWN',
      reason: 'Verified target table'
    })
    expect(ElMessage.success).toHaveBeenCalledOnce()
    expect(sessionStorage.getItem('reject-replay-unknown:run-srv')).toBeNull()
    await selectFirstRow()
    expect(wrapper.get('[data-testid="reject-replay-btn"]').attributes('disabled')).toBeUndefined()
  })

  it('clears stale local unknown lock when server returns terminal receipt and hides resolve buttons for APPLYING', async () => {
    sessionStorage.setItem('reject-replay-unknown:run-clean', JSON.stringify({
      replayReceiptId: 'replay-term-1', status: 'UNKNOWN', replayed: '—', writtenToTarget: '—', failed: '—'
    }))
    ecosystemApi.listReplayReceipts.mockResolvedValueOnce({
      data: { receipts: [{ replayId: 'replay-term-1', state: 'FAILED_KNOWN' }] }
    })
    mountDrawer('zh-CN', 'run-clean')
    await flushPromises()
    expect(sessionStorage.getItem('reject-replay-unknown:run-clean')).toBeNull()
    await selectFirstRow()
    expect(wrapper.get('[data-testid="reject-replay-btn"]').attributes('disabled')).toBeUndefined()

    ecosystemApi.listReplayReceipts.mockResolvedValueOnce({
      data: { receipts: [{ replayId: 'replay-live-applying', state: 'APPLYING' }] }
    })
    await wrapper.setProps({ runId: 'run-applying' })
    await flushPromises()
    expect(wrapper.get('[data-testid="reject-replay-btn"]').attributes('disabled')).toBeDefined()
    expect(wrapper.find('[data-testid="reject-resolve-failed-btn"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="reject-resolve-succeeded-btn"]').exists()).toBe(false)
  })
})

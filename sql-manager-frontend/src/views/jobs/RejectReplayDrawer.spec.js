import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createHash, webcrypto } from 'node:crypto'
import { parseEtlJson } from '@/utils/etlJson'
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
const artifactId = 'a'.repeat(64)
const replayFields = [
  { name: 'value', type: 'STRING', nullable: false },
  { name: 'amount', type: 'DECIMAL', nullable: false, precision: 30, scale: 8 },
  { name: 'quantity', type: 'INT64', nullable: false },
  { name: 'enabled', type: 'BOOLEAN', nullable: true }
]
const page = (records = rows, extra = {}) => ({
  artifactId, total: records.length, records, replaySupported: true, replayFields,
  nextAfterLine: records.at(-1)?.lineNumber || 0, hasMore: false, ...extra
})
const successful = {
  replayReceiptId: 'replay-receipt-1', status: 'SUCCEEDED', realRunTriggered: false,
  replayed: 1, writtenToTarget: 1, failed: 0, idempotentReplay: false
}
const ElButtonStub = {
  props: ['disabled', 'loading', 'type'],
  emits: ['click'],
  template: '<button v-bind="$attrs" :disabled="disabled" @click="$emit(\'click\')"><slot /></button>'
}
let wrapper
function mountDrawer(locale = 'zh-CN', runId = 'run-a') {
  setActivePinia(createPinia())
  const user = useUserStore()
  user.setToken('test-session')
  user.setUserInfo({ id: 7, username: 'operator', role: 'ADMIN' })
  wrapper = mount(RejectReplayDrawer, {
    attachTo: document.body,
    props: { visible: true, runId, artifactId },
    global: {
      plugins: [createI18n({ legacy: false, locale, messages: { 'zh-CN': zh, 'en-US': en } })],
      stubs: {
        'el-drawer': { template: '<section><slot /></section>' },
        'el-button': ElButtonStub,
        'el-empty': { template: '<div />' }
      }
    }
  })
  return wrapper
}
async function selectFirstRow() {
  await wrapper.get('[data-testid="reject-select-1"]').setValue(true)
}
async function enterPatch(line = 1, name = 'value', value = 'fixed') {
  await wrapper.get(`[data-testid="reject-field-${line}"]`).setValue(name)
  await wrapper.get(`[data-testid="reject-value-${line}"]`).setValue(value)
}
beforeEach(() => {
  ecosystemApi.listRejects.mockReset().mockResolvedValue({ data: page() })
  ecosystemApi.replayRejects.mockReset()
  ecosystemApi.listReplayReceipts.mockReset().mockResolvedValue({ data: { receipts: [] } })
  ecosystemApi.resolveReplayReceipt.mockReset()
  ElMessage.success.mockReset(); ElMessage.warning.mockReset(); ElMessage.error.mockReset()
  ElMessageBox.confirm.mockReset().mockResolvedValue(true)
  ElMessageBox.prompt.mockReset().mockResolvedValue({ value: 'Verified target table' })
  sessionStorage.clear()
  vi.stubGlobal('crypto', webcrypto)
})
afterEach(() => { wrapper?.unmount(); wrapper = null; vi.restoreAllMocks(); vi.unstubAllGlobals() })

describe('replay receipt statistics', () => {
  const receipt = { replayId: successful.replayReceiptId, state: 'SUCCEEDED', parentRunId: 'run-a', artifactId, selectedLines: [1] }
  const counts = { writtenToTarget: 1, failed: 0 }
  const summary = () => wrapper.get('.receipt-summary p').text()

  it('keeps the actual POST counts after reopening, then displays fresh counts per receipt without a second write', async () => {
    ecosystemApi.replayRejects.mockResolvedValue({ data: successful })
    mountDrawer()
    await flushPromises()
    await selectFirstRow()
    await enterPatch()
    await wrapper.get('[data-testid="reject-replay-btn"]').trigger('click')
    await vi.waitFor(() => expect(ElMessage.success).toHaveBeenCalledOnce())
    const expected = '重放回执 replay-receipt-1：状态 SUCCEEDED，选中 1 行，写入 1 行，失败 0 行'
    expect(summary()).toBe(expected)
    expect(wrapper.get('.receipt-history li').text()).toContain(expected)
    await wrapper.setProps({ visible: false })
    expect(wrapper.find('.receipt-summary').exists()).toBe(false)
    const first = { ...receipt, ...counts }
    ecosystemApi.listReplayReceipts.mockResolvedValueOnce({ data: { runId: 'run-a', total: 1, receipts: [first] } })
    await wrapper.setProps({ visible: true })
    await flushPromises()
    expect(summary()).toBe(expected)
    const next = { ...receipt, replayId: 'next', state: 'FAILED_KNOWN', selectedLines: [2], writtenToTarget: 0, failed: 1 }
    ecosystemApi.listReplayReceipts.mockResolvedValueOnce({ receipts: [next, first] })
    await wrapper.get('[data-testid="reject-refresh"]').trigger('click')
    await flushPromises()
    expect(summary()).toContain('next：状态 FAILED_KNOWN，选中 1 行，写入 0 行，失败 1 行')
    const history = wrapper.findAll('.receipt-history li')
    expect(history[0].text()).toContain('写入 0 行，失败 1 行')
    expect(history[1].text()).toContain('写入 1 行，失败 0 行')
    expect(ecosystemApi.listReplayReceipts).toHaveBeenCalledTimes(3)
    expect(ecosystemApi.replayRejects).toHaveBeenCalledOnce()
  })

  it.each([
    [{ state: 'FAILED_KNOWN', writtenToTarget: 0 }, '0', '—'],
    [{ state: 'FAILED_KNOWN', failed: 1 }, '—', '1'],
    [{ state: 'PATCHED_ONLY', writtenToTarget: 0, failed: 0 }, '0', '0'],
    [{ selectedLines: undefined, writtenToTarget: 100000 }, '100000', '—'],
    [{ writtenToTarget: '1', failed: 0 }, '—', '0'],
    [{ writtenToTarget: 1, failed: false }, '1', '—'],
    [{ writtenToTarget: -1, failed: 0.5 }, '—', '—'],
    [{ selectedLines: undefined, writtenToTarget: 100001, failed: Number.MAX_SAFE_INTEGER }, '—', '—'],
    [{ writtenToTarget: 1, failed: 1 }, '1', '—'],
    [{ writtenToTarget: 2 }, '—', '—'],
    [{ writtenToTarget: 0, failed: 0 }, '—', '0'],
    [{ selectedLines: [1, 2], ...counts }, '—', '0'],
    [{ selectedLines: undefined, failed: 1 }, '—', '—'],
    [{ state: 'FAILED_KNOWN', writtenToTarget: 1, failed: 1 }, '—', '1'],
    [{ state: 'PATCHED_ONLY', writtenToTarget: 1 }, '—', '—'],
    [{ state: 'PATCHED_ONLY', writtenToTarget: 0, failed: 2 }, '0', '—'],
    [{ selectedLines: [], failed: 0 }, '—', '—'],
    [{ selectedLines: [1, 1], ...counts }, '—', '—'],
    [{ selectedLines: [100001], ...counts }, '—', '—'],
    [{ selectedLines: Array.from({ length: 201 }, (_, i) => i + 1), failed: 0 }, '—', '—'],
    [{ artifactId: 'b'.repeat(64), ...counts }, '—', '—'],
    [{ ...counts, manualResolution: { targetState: 'SUCCEEDED' } }, '—', '—'],
    [{ ...counts, interruption: { reason: 'restart' } }, '—', '—'],
    [{ ...counts, corruptedEnvelope: true }, '—', '—'],
    [{ receipt: counts }, '—', '—'],
    [{}, '—', '—']
  ])('shows only supported top-level counters without inferring missing values %#', async (fields, written, failed) => {
    ecosystemApi.listReplayReceipts.mockResolvedValue({ receipts: [{ ...receipt, ...fields }] })
    mountDrawer('en-US')
    await flushPromises()
    expect(summary()).toContain(`wrote ${written} rows, failed ${failed}`)
    expect(ecosystemApi.replayRejects).not.toHaveBeenCalled()
  })

  it.each(['UNKNOWN', 'APPLYING', 'UNRECOGNIZED'])('does not turn %s counters into evidence or override the write fence', async state => {
    ecosystemApi.listReplayReceipts.mockResolvedValue({ receipts: [{ ...receipt, ...counts, state }] })
    mountDrawer()
    await flushPromises()
    expect(summary()).toContain('写入 — 行，失败 — 行')
    expect(wrapper.get('[data-testid="reject-select-1"]').element.disabled).toBe(true)
    expect(wrapper.get('.receipt-history').text()).not.toContain('写入 1 行')
    const resolve = wrapper.find('[data-testid="reject-resolve-succeeded-btn"]')
    expect(resolve.exists()).toBe(state === 'UNKNOWN')
    if (state === 'UNKNOWN') {
      ecosystemApi.resolveReplayReceipt.mockResolvedValue({ ...receipt, ...counts })
      await resolve.trigger('click')
      await flushPromises()
      expect(summary()).toContain('状态 SUCCEEDED')
      expect(summary()).toContain('写入 — 行，失败 — 行')
      expect(wrapper.get('.receipt-history').text()).not.toContain('写入 1 行')
      expect(wrapper.get('[data-testid="reject-select-1"]').element.disabled).toBe(false)
    }
  })

  it.each([
    { status: 'UNKNOWN' }, { status: 'APPLYING' }, { writtenToTarget: '1', failed: false }
  ])('does not emit or cache unproven POST counts %#', async patch => {
    ecosystemApi.replayRejects.mockResolvedValue({ ...successful, ...patch })
    mountDrawer()
    await flushPromises()
    await selectFirstRow()
    await enterPatch()
    await wrapper.get('[data-testid="reject-replay-btn"]').trigger('click')
    await vi.waitFor(() => expect(wrapper.emitted('replayed')).toHaveLength(1))
    expect(wrapper.emitted('replayed')[0][0]).toMatchObject({ status: patch.status || 'SUCCEEDED', writtenToTarget: '—', failed: '—' })
    expect(summary()).toContain('写入 — 行，失败 — 行')
  })

  it('does not show counters from a delayed receipt after switching runs', async () => {
    let finish
    ecosystemApi.listReplayReceipts.mockReturnValueOnce(new Promise(resolve => { finish = resolve }))
      .mockResolvedValueOnce({ receipts: [{ ...receipt, parentRunId: 'run-b', replayId: 'b', state: 'FAILED_KNOWN', writtenToTarget: 0, failed: 1 }] })
    mountDrawer()
    await wrapper.setProps({ runId: 'run-b' })
    await flushPromises()
    finish({ receipts: [{ ...receipt, ...counts }] })
    await flushPromises()
    expect(summary()).toContain('重放回执 b：状态 FAILED_KNOWN，选中 1 行，写入 0 行，失败 1 行')
    expect(wrapper.get('.receipt-history').text()).not.toContain(receipt.replayId)
  })
})

describe('reject page and receipt eligibility', () => {
  it.each([false, 'true', undefined])('shows rows and historical receipts without write access for capability %s', async replaySupported => {
    ecosystemApi.listRejects.mockResolvedValue(page(rows, { replaySupported, replayUnavailableReason: 'ETL_REPLAY_UNSUPPORTED' }))
    ecosystemApi.listReplayReceipts.mockResolvedValue({ receipts: [
      { replayId: 'older-failure', state: 'FAILED_KNOWN' }, { replayId: 'prior-success', state: 'SUCCEEDED' }
    ] })
    mountDrawer()
    await flushPromises()
    expect(wrapper.text()).toContain('BAD_A')
    expect(wrapper.text()).toContain('older-failure')
    expect(wrapper.text()).toContain('prior-success')
    expect(wrapper.find('[data-testid="reject-replay-btn"]').exists()).toBe(false)
    expect(wrapper.find('input[type="checkbox"]').exists()).toBe(false)
    expect(ecosystemApi.replayRejects).not.toHaveBeenCalled()
  })

  it('binds each cursor to its artifact and loads the last page without renumbering rows', async () => {
    const first = Array.from({ length: 200 }, (_, i) => ({ lineNumber: i + 1, payload: { id: `id-${i + 1}` } }))
    ecosystemApi.listRejects.mockResolvedValueOnce(page(first, { hasMore: true, total: 201 }))
      .mockResolvedValueOnce(page([{ lineNumber: 201, payload: { id: 'last-row' } }], { total: 201 }))
    mountDrawer()
    await flushPromises()
    expect(ecosystemApi.listRejects.mock.calls[0][1]).toEqual({ limit: 200, afterLine: 0, artifactId })
    await wrapper.get('[data-testid="reject-next"]').trigger('click')
    await flushPromises()
    expect(ecosystemApi.listRejects.mock.calls[1][1]).toEqual({ limit: 200, afterLine: 200, artifactId })
    expect(wrapper.text()).toContain('last-row')
    expect(wrapper.text()).not.toContain('id-200')
    expect(wrapper.get('[data-testid="reject-page-status"]').text()).toContain('201')
    expect(wrapper.get('[data-testid="reject-next"]').element.disabled).toBe(true)
  })

  it('jumps to 2001 and 10000 without renumbering, preserving exact per-line edits and review labels', async () => {
    const total = 10000
    ecosystemApi.listRejects.mockImplementation((_runId, { afterLine }) => {
      const lineNumber = afterLine + 1
      return Promise.resolve(page([{ lineNumber, payload: { record: { id: lineNumber } } }], { total, hasMore: lineNumber < total }))
    })
    ecosystemApi.replayRejects.mockResolvedValue({ ...successful, replayed: 3, writtenToTarget: 3 })
    mountDrawer('en-US')
    await flushPromises()
    await selectFirstRow()
    await enterPatch(1, 'quantity', '9223372036854775807')
    for (const line of [2001, 10000]) {
      await wrapper.get('[data-testid="reject-jump-line"]').setValue(String(line))
      await wrapper.get('form').trigger('submit')
      await flushPromises()
      expect(ecosystemApi.listRejects.mock.lastCall[1]).toEqual({ limit: 200, afterLine: line - 1, artifactId })
      expect(document.activeElement).toBe(wrapper.get('[data-testid="reject-page-status"]').element)
      const box = wrapper.get(`[data-testid="reject-select-${line}"]`)
      expect(box.attributes('aria-label')).toBe(`Select line ${line} of run run-a`)
      await box.setValue(true)
      const input = wrapper.get(`[data-testid="reject-value-${line}"]`).element
      expect(input.labels[0].textContent).toContain(en.ecosystem.overrideValue)
      if (line === 2001) await enterPatch(line, 'amount', '12345678901234567890.12300000')
      else await enterPatch(line, 'enabled', 'false')
    }
    await wrapper.get('[data-testid="reject-prev"]').trigger('click')
    await flushPromises()
    expect(wrapper.get('[data-testid="reject-select-2001"]').element.checked).toBe(true)
    await wrapper.get('[data-testid="reject-replay-btn"]').trigger('click')
    await vi.waitFor(() => expect(ecosystemApi.replayRejects).toHaveBeenCalledOnce())
    expect(ElMessageBox.confirm.mock.calls[0][0]).toContain('1, 2001, 10000')
    expect(ecosystemApi.replayRejects.mock.calls[0][1]).toEqual({ artifactId, patches: [
      { lineNumber: 1, fields: { quantity: '9223372036854775807' } },
      { lineNumber: 2001, fields: { amount: '12345678901234567890.12300000' } },
      { lineNumber: 10000, fields: { enabled: false } }
    ] })
  })

  it('displays original DECIMAL and INT64 values rather than surrogate objects or rounded numbers', async () => {
    const literal = '{"id":9223372036854775807,"amount":1.1000000000000000500}'
    ecosystemApi.listRejects.mockResolvedValue(page([{ lineNumber: 1, payload: { record: parseEtlJson(literal) } }]))
    mountDrawer()
    await flushPromises()
    expect(wrapper.get('tbody code').text()).toContain(literal)
  })

  it('exposes unique names, handles deselection and sends explicit null only for nullable fields', async () => {
    ecosystemApi.replayRejects.mockResolvedValue(successful)
    mountDrawer()
    await flushPromises()
    const checkboxes = wrapper.findAll('tbody input')
    expect(checkboxes.map(box => box.attributes('aria-label'))).toEqual(['选择运行 run-a 的第 1 行', '选择运行 run-a 的第 2 行'])
    await selectFirstRow()
    await enterPatch()
    expect(wrapper.find('[data-testid="reject-null-1"]').exists()).toBe(false)
    await checkboxes[1].setValue(true)
    await enterPatch(2, 'enabled', 'true')
    await wrapper.get('[data-testid="reject-null-2"]').setValue(true)
    await checkboxes[0].setValue(false)
    await wrapper.get('[data-testid="reject-replay-btn"]').trigger('click')
    await vi.waitFor(() => expect(ecosystemApi.replayRejects).toHaveBeenCalledOnce())
    expect(ecosystemApi.replayRejects.mock.calls[0][1]).toEqual({ artifactId, patches: [{ lineNumber: 2, fields: { enabled: null } }] })
  })

  it('invalidates edits on artifact change and ignores late receipt data for the old scope', async () => {
    const nextId = 'b'.repeat(64)
    mountDrawer()
    await flushPromises()
    await selectFirstRow()
    await enterPatch()
    let resolveReceipt
    ecosystemApi.listReplayReceipts.mockImplementationOnce(() => new Promise(resolve => { resolveReceipt = resolve }))
    await wrapper.get('[data-testid="reject-refresh"]').trigger('click')
    const signal = ecosystemApi.listReplayReceipts.mock.lastCall[1]
    ecosystemApi.listRejects.mockResolvedValue(page(rows, { artifactId: nextId }))
    await wrapper.setProps({ artifactId: nextId })
    await flushPromises()
    resolveReceipt({ receipts: [{ replayId: 'stale-receipt', state: 'APPLYING' }] })
    await flushPromises()
    expect(signal.aborted).toBe(true)
    expect(wrapper.text()).not.toContain('stale-receipt')
    expect(wrapper.get('[data-testid="reject-select-1"]').element.checked).toBe(false)
    expect(wrapper.find('fieldset').exists()).toBe(false)
    expect(wrapper.get('[data-testid="reject-replay-btn"]').element.disabled).toBe(true)
  })

  it.each([
    { artifactId: 'c'.repeat(64) }, { runId: 'other' }, { nextAfterLine: 1 },
    { records: [rows[0], rows[0]] }, { hasMore: true }, { total: 500000 }
  ])('discards invalid cursor or foreign page %# and recovers by refreshing', async patch => {
    ecosystemApi.listRejects.mockResolvedValueOnce(page(rows, patch))
    mountDrawer()
    await flushPromises()
    expect(wrapper.get('[role="alert"]').text()).toBe(zh.dfDrawer.pageError)
    expect(wrapper.text()).not.toContain('BAD_A')
    expect(wrapper.find('[data-testid="reject-replay-btn"]').exists()).toBe(false)
    await wrapper.get('[data-testid="reject-refresh"]').trigger('click')
    await flushPromises()
    expect(wrapper.get('tbody').text()).toContain('BAD_A')
  })

  it('keeps writes locked while receipt retrieval is unavailable', async () => {
    ecosystemApi.listReplayReceipts.mockRejectedValue(new Error('PRIVATE_SERVER_TEXT'))
    mountDrawer()
    await flushPromises()
    expect(wrapper.get('[role="alert"]').text()).not.toContain('PRIVATE_SERVER_TEXT')
    expect(wrapper.get('[data-testid="reject-replay-btn"]').element.disabled).toBe(true)
    expect(ecosystemApi.replayRejects).not.toHaveBeenCalled()
  })
})

describe('per-line field corrections', () => {
  const control = id => wrapper.get(`[data-testid="reject-${id}"]`)
  async function begin(locale = 'zh-CN') {
    ecosystemApi.replayRejects.mockResolvedValue(successful)
    mountDrawer(locale)
    await flushPromises()
    await selectFirstRow()
  }

  it('submits both positive corrections for a combined assertion once, independent of input order', async () => {
    const replayFields = ['id', 'marker'].map(name => ({ name, type: 'INT64', nullable: false }))
    ecosystemApi.listRejects.mockResolvedValue(page([{ lineNumber: 1, payload: { record: { id: -1, marker: -2 } } }], { replayFields }))
    await begin()
    for (const [first, second] of [['marker', 'id'], ['id', 'marker']]) {
      if (first === 'id') await selectFirstRow()
      await enterPatch(1, first, first === 'id' ? '91' : '7')
      expect(control('add-1').attributes('type')).toBe('button')
      await control('add-1').trigger('click')
      expect(document.activeElement).toBe(control('field-1-2').element)
      expect(control('field-1-2').element.labels[0].textContent).toContain(zh.dfDrawer.field)
      expect(control('field-1-2').get(`option[value="${first}"]`).element.disabled).toBe(true)
      expect(control('add-1').element.disabled).toBe(true)
      await control('field-1-2').setValue(second)
      await control('value-1-2').setValue(second === 'id' ? '91' : '7')
      await control('replay-btn').trigger('click')
      await vi.waitFor(() => expect(ecosystemApi.replayRejects).toHaveBeenCalledTimes(first === 'id' ? 2 : 1))
      expect(ecosystemApi.replayRejects.mock.lastCall[1]).toEqual({ artifactId, patches: [
        { lineNumber: 1, fields: { id: '91', marker: '7' } }
      ] })
    }
    expect(ecosystemApi.replayRejects.mock.calls[1][2]).toBe(ecosystemApi.replayRejects.mock.calls[0][2])
    expect(ElMessageBox.confirm).toHaveBeenCalledTimes(2)
  })

  it('rejects missing, duplicate or invalid second fields, linking errors and keeping other valid edits', async () => {
    await begin()
    await enterPatch()
    await control('add-1').trigger('click')
    await control('replay-btn').trigger('click')
    expect(document.activeElement).toBe(control('field-1-2').element)
    expect(control('field-1-2').attributes('aria-describedby')).toBe(wrapper.get('fieldset [role="alert"]').attributes('id'))
    // Simulate a non-native assignment even though this duplicate option is disabled in the UI.
    await control('field-1-2').setValue('value')
    await control('value-1-2').setValue('duplicate')
    await control('replay-btn').trigger('click')
    expect(control('field-1-2').attributes('aria-invalid')).toBe('true')
    expect(wrapper.text()).toContain(zh.dfDrawer.duplicate)
    await control('field-1-2').setValue('quantity')
    await control('value-1-2').setValue('2.5')
    await control('replay-btn').trigger('click')
    expect(document.activeElement).toBe(control('value-1-2').element)
    expect(control('value-1-2').attributes('aria-describedby')).toBe(wrapper.get('fieldset [role="alert"]').attributes('id'))
    expect(ElMessageBox.confirm).not.toHaveBeenCalled()
    expect(ecosystemApi.replayRejects).not.toHaveBeenCalled()
    await control('remove-1-2').trigger('click')
    expect(document.activeElement).toBe(control('field-1').element)
    expect(control('value-1').element.value).toBe('fixed')
    expect(wrapper.find('fieldset [role="alert"]').exists()).toBe(false)
    await control('replay-btn').trigger('click')
    await vi.waitFor(() => expect(ecosystemApi.replayRejects).toHaveBeenCalledOnce())
    expect(ecosystemApi.replayRejects.mock.lastCall[1].patches).toEqual([{ lineNumber: 1, fields: { value: 'fixed' } }])
  })

  it.each(['zh-CN', 'en-US'])('requires an explicit empty string, distinct from unset and null (%s)', async locale => {
    ecosystemApi.listRejects.mockResolvedValue(page(rows, { replayFields: [{ name: 'value', type: 'STRING', nullable: true }, ...replayFields.slice(1)] }))
    await begin(locale)
    await control('field-1').setValue('value')
    await control('replay-btn').trigger('click')
    expect(document.activeElement).toBe(control('value-1').element)
    expect(ElMessageBox.confirm).not.toHaveBeenCalled()
    expect(control('empty-1').element.labels[0].textContent).toContain((locale === 'en-US' ? en : zh).dfDrawer.setEmpty)
    await control('empty-1').setValue(true)
    expect(control('null-1').element.disabled).toBe(true)
    expect(control('value-1').element.disabled).toBe(true)
    await control('field-1').setValue('quantity')
    expect(wrapper.find('[data-testid="reject-empty-1"]').exists()).toBe(false)
    await control('field-1').setValue('value')
    expect(control('empty-1').element.checked).toBe(false)
    await control('empty-1').setValue(true)
    await control('add-1').trigger('click')
    await control('field-1-2').setValue('enabled')
    await control('value-1-2').setValue('false')
    await control('select-2').setValue(true)
    await control('field-2').setValue('value')
    await control('null-2').setValue(true)
    expect(control('empty-2').element.disabled).toBe(true)
    await control('replay-btn').trigger('click')
    await vi.waitFor(() => expect(ecosystemApi.replayRejects).toHaveBeenCalledOnce())
    expect(ecosystemApi.replayRejects.mock.lastCall[1].patches).toEqual([
      { lineNumber: 1, fields: { value: '', enabled: false } }, { lineNumber: 2, fields: { value: null } }
    ])
  })

  it('keeps subsequent edits and focus when removing the first field or deselecting a line', async () => {
    await begin()
    await enterPatch()
    await control('add-1').trigger('click')
    await control('field-1-2').setValue('quantity')
    await control('value-1-2').setValue('15')
    await control('remove-1-1').trigger('click')
    expect(document.activeElement).toBe(control('field-1').element)
    expect(control('field-1').element.value).toBe('quantity')
    expect(control('value-1').element.value).toBe('15')
    await control('deselect-1').trigger('click')
    expect(document.activeElement).toBe(control('select-1').element)
    expect(wrapper.find('fieldset').exists()).toBe(false)
    expect(ecosystemApi.replayRejects).not.toHaveBeenCalled()
  })
})

describe('RejectReplayDrawer replay safety', () => {
  it('blocks replay with an empty patch before confirmation or request', async () => {
    mountDrawer()
    await flushPromises()
    await selectFirstRow()
    await wrapper.get('[data-testid="reject-replay-btn"]').trigger('click')
    await flushPromises()
    const field = wrapper.get('[data-testid="reject-field-1"]')
    expect(document.activeElement).toBe(field.element)
    expect(field.attributes('aria-describedby')).toBe(wrapper.get('fieldset [role="alert"]').attributes('id'))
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
    expect(sessionStorage.getItem('reject-replay-unknown:run-a')).toBeNull()
    expect(wrapper.get('[data-testid="reject-replay-btn"]').attributes('disabled')).toBeUndefined()
  })

  function firstReceipt(state, extra = {}) {
    const key = ecosystemApi.replayRejects.mock.calls[0][2]
    return { replayId: 'first-receipt', state, artifactId, actorId: 7, parentRunId: 'run-a', selectedLines: [1],
      idempotencyKeyHash: createHash('sha256').update(key).digest('hex'), ...extra }
  }

  async function rejectedPatch(error = { code: 422, message: 'ETL_REPLAY_UNSUPPORTED' }) {
    vi.stubGlobal('crypto', webcrypto)
    ecosystemApi.replayRejects.mockRejectedValueOnce(error).mockResolvedValue(successful)
    mountDrawer()
    await flushPromises()
    await selectFirstRow()
    await enterPatch()
    await wrapper.get('[data-testid="reject-replay-btn"]').trigger('click')
    await vi.waitFor(() => expect(ElMessage.error).toHaveBeenCalledOnce())
    await flushPromises()
    expect(ecosystemApi.replayRejects).toHaveBeenCalledOnce()
    return ecosystemApi.replayRejects.mock.calls[0][2]
  }

  it('reads the receipt after a rolled-back 422 and only retries after explicit confirmation', async () => {
    ecosystemApi.listReplayReceipts.mockResolvedValueOnce({ receipts: [] })
      .mockImplementation(() => Promise.resolve({ receipts: [firstReceipt('FAILED_KNOWN')] }))
    const firstKey = await rejectedPatch({ response: { status: 422 }, message: 'ETL_REPLAY_UNSUPPORTED' })
    expect(wrapper.get('[data-testid="reject-replay-receipt-id"]').text()).toBe('first-receipt')
    expect(wrapper.text()).toContain(zh.ecosystem.replayFailedKnown)
    ElMessageBox.confirm.mockRejectedValueOnce('cancel')
    await wrapper.get('[data-testid="reject-replay-btn"]').trigger('click')
    await flushPromises()
    expect(ecosystemApi.replayRejects).toHaveBeenCalledOnce()
    await wrapper.get('[data-testid="reject-replay-btn"]').trigger('click')
    await vi.waitFor(() => expect(ecosystemApi.replayRejects).toHaveBeenCalledTimes(2))
    expect(ecosystemApi.replayRejects.mock.calls[1][1]).toEqual(ecosystemApi.replayRejects.mock.calls[0][1])
    expect(ecosystemApi.replayRejects.mock.calls[1][2]).not.toBe(firstKey)
    expect(ElMessageBox.confirm).toHaveBeenCalledTimes(3)
  })

  it.each([
    ['exact', {}, true], ['another actor', { actorId: 8 }, false],
    ['another artifact', { artifactId: 'b'.repeat(64) }, false],
    ['another key', { idempotencyKeyHash: 'd'.repeat(64) }, false],
    ['damaged envelope', { corruptedEnvelope: true }, false], ['successful', { state: 'SUCCEEDED' }, false]
  ])('rechecks the stored key after a 422 and a remount: %s receipt', async (_case, extra, replaceKey) => {
    const firstKey = await rejectedPatch()
    wrapper.unmount()
    ecosystemApi.listReplayReceipts.mockResolvedValue({ receipts: [firstReceipt('FAILED_KNOWN', extra)] })
    mountDrawer()
    await flushPromises()
    await selectFirstRow()
    await enterPatch()
    expect(ecosystemApi.replayRejects).toHaveBeenCalledOnce()
    await wrapper.get('[data-testid="reject-replay-btn"]').trigger('click')
    await vi.waitFor(() => expect(ecosystemApi.replayRejects).toHaveBeenCalledTimes(2))
    expect(ecosystemApi.replayRejects.mock.calls[1][2] !== firstKey).toBe(replaceKey)
    expect(ElMessageBox.confirm).toHaveBeenCalledTimes(2)
  })

  it.each(['UNKNOWN', 'APPLYING'])('locks edits if a 409 leaves a %s receipt, without a second write', async state => {
    ecosystemApi.listReplayReceipts.mockResolvedValueOnce({ receipts: [] })
      .mockImplementation(() => Promise.resolve({ receipts: [firstReceipt(state)] }))
    await rejectedPatch({ code: 409, message: 'ETL_REPLAY_IN_PROGRESS' })
    expect(wrapper.get('[data-testid="reject-replay-btn"]').element.disabled).toBe(true)
    expect(wrapper.get('[data-testid="reject-select-1"]').element.disabled).toBe(true)
    await wrapper.get('[data-testid="reject-refresh"]').trigger('click')
    await flushPromises()
    expect(wrapper.get('[data-testid="reject-select-1"]').element.disabled).toBe(true)
    expect(ecosystemApi.replayRejects).toHaveBeenCalledOnce()
    expect(ElMessageBox.confirm).toHaveBeenCalledOnce()
  })

  it('does not unlock or rotate when only the receipt ID matches a pending write', async () => {
    vi.stubGlobal('crypto', webcrypto)
    ecosystemApi.replayRejects.mockResolvedValue({ replayReceiptId: 'first-receipt', status: 'UNKNOWN' })
    mountDrawer()
    await flushPromises()
    await selectFirstRow()
    await enterPatch()
    await wrapper.get('[data-testid="reject-replay-btn"]').trigger('click')
    await vi.waitFor(() => expect(ElMessage.warning).toHaveBeenCalledOnce())
    ecosystemApi.listReplayReceipts.mockResolvedValue({ receipts: [firstReceipt('FAILED_KNOWN', { actorId: 8 })] })
    await wrapper.get('[data-testid="reject-refresh"]').trigger('click')
    await flushPromises()
    expect(wrapper.get('[data-testid="reject-replay-btn"]').element.disabled).toBe(true)
    expect(sessionStorage.getItem('reject-replay-unknown:run-a')).toBeTruthy()
    expect(ecosystemApi.replayRejects).toHaveBeenCalledOnce()
  })

  function blockedPayload(code = 503, claimed = false) {
    return { code, messageKey: code === 503 ? 'etl.error.ETL_REPLAY_OUTCOME_UNKNOWN' : 'etl.error.ETL_REPLAY_IN_PROGRESS',
      data: { replayClaimed: claimed } }
  }

  async function otherTab(error) {
    const other = { replayId: 'tab-b', state: 'UNKNOWN', parentRunId: 'run-a', actorId: 8,
      artifactId, idempotencyKeyHash: 'e'.repeat(64), selectedLines: [2] }
    ecosystemApi.listReplayReceipts.mockResolvedValueOnce({ receipts: [] })
      .mockResolvedValue({ receipts: [other] })
    ecosystemApi.resolveReplayReceipt.mockResolvedValue({ replayId: other.replayId, state: 'FAILED_KNOWN', parentRunId: 'run-a' })
    ecosystemApi.replayRejects.mockRejectedValueOnce(error)
    mountDrawer()
    await flushPromises()
    await selectFirstRow()
    await enterPatch()
    await wrapper.get('[data-testid="reject-replay-btn"]').trigger('click')
    await vi.waitFor(() => expect(ecosystemApi.replayRejects).toHaveBeenCalledOnce())
    await flushPromises()
    expect(wrapper.get('[data-testid="reject-replay-receipt-id"]').text()).toBe('tab-b')
    expect(wrapper.get('[data-testid="reject-replay-btn"]').element.disabled).toBe(true)
    await wrapper.get('[data-testid="reject-resolve-failed-btn"]').trigger('click')
    await flushPromises()
    expect(ecosystemApi.resolveReplayReceipt).toHaveBeenCalledWith('run-a', 'tab-b', {
      targetState: 'FAILED_KNOWN', reason: 'Verified target table'
    })
    expect(ecosystemApi.replayRejects).toHaveBeenCalledOnce()
  }

  it.each([
    { response: { status: 503, data: blockedPayload(503) } },
    { code: 409, payload: blockedPayload(409) }
  ])('reconciles tab B when the server explicitly declined to claim tab A (%#)', async error => {
    await otherTab(error)
    expect(sessionStorage.getItem('reject-replay-unknown:run-a')).toBeNull()
    expect(wrapper.get('[data-testid="reject-select-1"]').element.disabled).toBe(false)
  })

  it.each([
    { response: { status: 503, data: blockedPayload(503, true) } },
    { response: { status: 503, data: blockedPayload(503, 'false') } },
    { response: { status: 503, data: blockedPayload(409) } },
    { code: 409, payload: { ...blockedPayload(409), data: {} } },
    { response: { status: 503, data: { ...blockedPayload(503), messageKey: 'etl.error.ETL_STORE_UNAVAILABLE' } } },
    new Error('lost response')
  ])('allows independent review of tab B without unlocking an unmatched tab A (%#)', async error => {
    await otherTab(error)
    expect(sessionStorage.getItem('reject-replay-unknown:run-a')).toBeTruthy()
    expect(wrapper.get('[data-testid="reject-select-1"]').element.disabled).toBe(true)
    expect(wrapper.text()).toContain(zh.ecosystem.replayUnknown)
    wrapper.unmount()
    ecosystemApi.listReplayReceipts.mockResolvedValue({ receipts: [firstReceipt('SUCCEEDED')] })
    mountDrawer()
    await flushPromises()
    expect(sessionStorage.getItem('reject-replay-unknown:run-a')).toBeNull()
    expect(wrapper.get('[data-testid="reject-select-1"]').element.disabled).toBe(false)
    expect(ecosystemApi.replayRejects).toHaveBeenCalledOnce()
  })

  it('keeps another line editable after an explicit physical-line conflict, without changing the rejected request key', async () => {
    ecosystemApi.listReplayReceipts.mockResolvedValue({ receipts: [{ replayId: 'written', state: 'SUCCEEDED',
      artifactId, actorId: 8, selectedLines: [1], idempotencyKeyHash: 'b'.repeat(64) }] })
    const key = await rejectedPatch({ response: { status: 409, data: { code: 409, messageKey: 'etl.error.ETL_IDEMPOTENCY_CONFLICT' } } })
    expect(sessionStorage.getItem('reject-replay-unknown:run-a')).toBeNull()
    expect(Object.values(sessionStorage)).toContain(key)
    expect(wrapper.get('[data-testid="reject-select-2"]').element.disabled).toBe(false)
    expect(ecosystemApi.replayRejects).toHaveBeenCalledOnce()
  })

  it.each([{ actorId: 8 }, { idempotencyKeyHash: 'f'.repeat(64) }, { corruptedEnvelope: true }])(
    'does not turn a mismatched POST into a local FAILED_KNOWN receipt (%#)', async extra => {
      ecosystemApi.replayRejects.mockResolvedValue({ replayReceiptId: 'foreign', status: 'FAILED_KNOWN', ...extra })
      mountDrawer()
      await flushPromises()
      await selectFirstRow()
      await enterPatch()
      await wrapper.get('[data-testid="reject-replay-btn"]').trigger('click')
      await vi.waitFor(() => expect(ecosystemApi.replayRejects).toHaveBeenCalledOnce())
      await flushPromises()
      expect(wrapper.get('[data-testid="reject-select-1"]').element.disabled).toBe(true)
      expect(sessionStorage.getItem('reject-replay-unknown:run-a')).toBeTruthy()
      expect(wrapper.text()).not.toContain('foreign')
    })

  const unclaimed = [
    ['ETL_TARGET_BUSY', 409], ['ETL_LEGACY_TARGET_UNRESOLVED', 409],
    ['ETL_REPLAY_IN_PROGRESS', 409], ['ETL_REPLAY_OUTCOME_UNKNOWN', 503]
  ]

  it.each(unclaimed)('retries twice-declined %s only on confirmation and succeeds once after reopening', async (reason, code) => {
    const payload = { ...blockedPayload(code), messageKey: `etl.error.${reason}` }
    ecosystemApi.replayRejects.mockRejectedValueOnce({ response: { status: code, data: payload } })
      .mockRejectedValueOnce({ code, payload }).mockResolvedValue(successful)
    const otherSlot = `reject-replay:run-a:${'f'.repeat(32)}`
    sessionStorage.setItem(otherSlot, 'other-patch')
    sessionStorage.setItem('reject-replay-unknown:run-b', 'other-run')
    mountDrawer()
    await flushPromises()
    await selectFirstRow()
    await enterPatch()
    for (const count of [1, 2]) {
      await wrapper.get('[data-testid="reject-replay-btn"]').trigger('click')
      await vi.waitFor(() => expect(ecosystemApi.replayRejects).toHaveBeenCalledTimes(count))
      await flushPromises()
      expect(controlDisabled()).toBe(false)
      expect(sessionStorage.getItem('reject-replay-unknown:run-a')).toBeNull()
      expect(ElMessage.success).not.toHaveBeenCalled()
    }
    const keys = ecosystemApi.replayRejects.mock.calls.map(call => call[2])
    expect(keys[1]).not.toBe(keys[0])
    for (const key of keys) expect(Object.values(sessionStorage)).not.toContain(key)
    expect(sessionStorage.getItem(otherSlot)).toBe('other-patch')
    expect(sessionStorage.getItem('reject-replay-unknown:run-b')).toBe('other-run')
    wrapper.unmount()
    mountDrawer()
    await flushPromises()
    expect(controlDisabled()).toBe(false)
    await selectFirstRow()
    await enterPatch()
    expect(ecosystemApi.replayRejects).toHaveBeenCalledTimes(2)
    await wrapper.get('[data-testid="reject-replay-btn"]').trigger('click')
    await vi.waitFor(() => expect(ElMessage.success).toHaveBeenCalledOnce())
    expect(ecosystemApi.replayRejects).toHaveBeenCalledTimes(3)
    expect(ElMessageBox.confirm).toHaveBeenCalledTimes(3)
    const calls = ecosystemApi.replayRejects.mock.calls
    expect(calls[2][1]).toEqual(calls[1][1])
    expect(calls[2][1]).toEqual(calls[0][1])
    expect(keys).not.toContain(calls[2][2])
    expect(Object.values(sessionStorage)).toContain(calls[2][2])
  })

  it.each(['slot', 'unknown', 'applying'])('does not release a replaced %s on a late pre-claim rejection', async replaced => {
    let decline
    ecosystemApi.replayRejects.mockImplementationOnce(() => new Promise((_, reject) => { decline = reject }))
    mountDrawer()
    await flushPromises()
    await selectFirstRow()
    await enterPatch()
    await wrapper.get('[data-testid="reject-replay-btn"]').trigger('click')
    await vi.waitFor(() => expect(ecosystemApi.replayRejects).toHaveBeenCalledOnce())
    const key = ecosystemApi.replayRejects.mock.calls[0][2]
    const pending = 'reject-replay-unknown:run-a'
    const applying = 'reject-replay-pending:run-a'
    const slot = `reject-replay:run-a:${JSON.parse(sessionStorage.getItem(pending)).attempt.slot}`
    expect(sessionStorage.getItem(slot)).toBe(key)
    if (replaced === 'slot') sessionStorage.setItem(slot, 'replacement')
    if (replaced === 'unknown') sessionStorage.setItem(pending, JSON.stringify({ status: 'UNKNOWN', replayReceiptId: 'other' }))
    if (replaced === 'applying') sessionStorage.setItem(applying, JSON.stringify({ status: 'APPLYING', replayReceiptId: 'other' }))
    const prior = { ...sessionStorage }
    decline({ response: { status: 503, data: blockedPayload() } })
    await flushPromises()
    expect({ ...sessionStorage }).toEqual(prior)
    expect(controlDisabled()).toBe(true)
    expect(ecosystemApi.replayRejects).toHaveBeenCalledOnce()
  })

  it.each(['ETL_TARGET_BUSY', 'ETL_LEGACY_TARGET_UNRESOLVED'])('retains the pending %s request when the flag is missing', async reason => {
    await rejectedPatch({ code: 409, payload: { code: 409, messageKey: `etl.error.${reason}` } })
    expect(controlDisabled()).toBe(true)
    expect(sessionStorage.getItem('reject-replay-unknown:run-a')).toBeTruthy()
  })

  function controlDisabled() {
    return wrapper.get('[data-testid="reject-select-1"]').element.disabled
  }

  it.each(unclaimed)('does not release a reused key on the back of an unclaimed %s response', async (reason, code) => {
    const original = await rejectedPatch()
    const payload = { ...blockedPayload(code), messageKey: `etl.error.${reason}` }
    ecosystemApi.replayRejects.mockRejectedValueOnce({ response: { status: code, data: payload } })
    await wrapper.get('[data-testid="reject-replay-btn"]').trigger('click')
    await vi.waitFor(() => expect(ecosystemApi.replayRejects).toHaveBeenCalledTimes(2))
    await flushPromises()
    expect(ecosystemApi.replayRejects.mock.calls[1][2]).toBe(original)
    expect(sessionStorage.getItem('reject-replay-unknown:run-a')).toBeTruthy()
    expect(wrapper.get('[data-testid="reject-select-1"]').element.disabled).toBe(true)
  })

  it.each(['zh-CN', 'en-US'])('retains browsing and independent review but not writes without WebCrypto (%s)', async locale => {
    vi.stubGlobal('crypto', {})
    const prior = { status: 'UNKNOWN', replayReceiptId: '—', attempt: { actorId: 7, artifactId, idempotencyKeyHash: null } }
    sessionStorage.setItem('reject-replay-unknown:run-a', JSON.stringify(prior))
    ecosystemApi.listReplayReceipts.mockResolvedValue({ receipts: [
      { replayId: 'tab-b', state: 'UNKNOWN', artifactId, actorId: 8, parentRunId: 'run-a' }
    ] })
    ecosystemApi.resolveReplayReceipt.mockResolvedValue({ replayId: 'tab-b', state: 'FAILED_KNOWN', parentRunId: 'run-a' })
    mountDrawer(locale)
    await flushPromises()
    expect(wrapper.text()).toContain('BAD_A')
    expect(wrapper.text()).toContain((locale === 'en-US' ? en : zh).dfDrawer.noDigest)
    await wrapper.get('[data-testid="reject-resolve-failed-btn"]').trigger('click')
    await flushPromises()
    expect(ecosystemApi.resolveReplayReceipt).toHaveBeenCalledOnce()
    expect(JSON.parse(sessionStorage.getItem('reject-replay-unknown:run-a'))).toEqual(prior)
    wrapper.unmount()
    sessionStorage.clear()
    ecosystemApi.listReplayReceipts.mockResolvedValue({ receipts: [] })
    mountDrawer(locale)
    await flushPromises()
    expect(wrapper.get('[data-testid="reject-select-1"]').element.disabled).toBe(true)
    expect(wrapper.get('[data-testid="reject-replay-btn"]').element.disabled).toBe(true)
    expect(ecosystemApi.replayRejects).not.toHaveBeenCalled()
  })

  it('recovers a lost result only from the matching request and reuses the key for the same correction', async () => {
    vi.stubGlobal('crypto', webcrypto)
    ecosystemApi.replayRejects.mockRejectedValueOnce(new Error('response lost')).mockResolvedValue(successful)
    mountDrawer()
    await flushPromises()
    await selectFirstRow()
    await enterPatch()
    await wrapper.get('[data-testid="reject-replay-btn"]').trigger('click')
    await vi.waitFor(() => expect(ElMessage.warning).toHaveBeenCalledOnce())
    const key = ecosystemApi.replayRejects.mock.calls[0][2]
    const idempotencyKeyHash = createHash('sha256').update(key).digest('hex')
    const terminal = { replayId: 'receipt-lost', state: 'SUCCEEDED', artifactId, actorId: 7, selectedLines: [1],
      writtenToTarget: 1, failed: 0 }
    wrapper.unmount()
    ecosystemApi.listReplayReceipts.mockResolvedValueOnce({ receipts: [{ ...terminal, idempotencyKeyHash: 'a'.repeat(64) }] })
      .mockResolvedValueOnce({ receipts: [{ ...terminal, idempotencyKeyHash }] })
    mountDrawer()
    await flushPromises()
    expect(wrapper.get('[data-testid="reject-select-1"]').element.disabled).toBe(true)
    expect(wrapper.find('[data-testid="reject-resolve-failed-btn"]').exists()).toBe(false)
    expect(wrapper.get('.receipt-summary p').text()).toContain('写入 — 行，失败 — 行')
    await wrapper.get('[data-testid="reject-refresh"]').trigger('click')
    await flushPromises()
    expect(wrapper.get('.receipt-summary p').text()).toContain('写入 1 行，失败 0 行')
    expect(wrapper.get('[data-testid="reject-select-1"]').element.disabled).toBe(false)
    expect(sessionStorage.getItem('reject-replay-unknown:run-a')).toBeNull()
    await selectFirstRow()
    await enterPatch()
    await wrapper.get('[data-testid="reject-replay-btn"]').trigger('click')
    await vi.waitFor(() => expect(ecosystemApi.replayRejects).toHaveBeenCalledTimes(2))
    expect(ecosystemApi.replayRejects.mock.calls[1][2]).toBe(key)
  })

  it('starts a new request only after the matching UNKNOWN is explicitly confirmed failed and the user reconfirms', async () => {
    vi.stubGlobal('crypto', webcrypto)
    const replayId = 'replay-review'
    ecosystemApi.replayRejects.mockResolvedValueOnce({ replayReceiptId: replayId, status: 'UNKNOWN' }).mockResolvedValue(successful)
    ecosystemApi.resolveReplayReceipt.mockResolvedValue({ replayId, state: 'FAILED_KNOWN', parentRunId: 'run-a' })
    mountDrawer()
    await flushPromises()
    await selectFirstRow()
    await enterPatch()
    await wrapper.get('[data-testid="reject-replay-btn"]').trigger('click')
    await vi.waitFor(() => expect(ElMessage.warning).toHaveBeenCalledOnce())
    const firstKey = ecosystemApi.replayRejects.mock.calls[0][2]
    await wrapper.get('[data-testid="reject-resolve-failed-btn"]').trigger('click')
    await flushPromises()
    expect(ecosystemApi.resolveReplayReceipt).toHaveBeenCalledOnce()
    expect(ecosystemApi.replayRejects).toHaveBeenCalledOnce()
    await wrapper.get('[data-testid="reject-replay-btn"]').trigger('click')
    await vi.waitFor(() => expect(ecosystemApi.replayRejects).toHaveBeenCalledTimes(2))
    expect(ElMessageBox.confirm).toHaveBeenCalledTimes(2)
    expect(ecosystemApi.replayRejects.mock.calls[1][2]).not.toBe(firstKey)
  })

  it('retains an UNKNOWN from a different artifact for review, but never offers to override it', async () => {
    ecosystemApi.listReplayReceipts.mockResolvedValue({ receipts: [
      { replayId: 'foreign-receipt', state: 'UNKNOWN', parentRunId: 'run-a', artifactId: 'b'.repeat(64) }
    ] })
    mountDrawer()
    await flushPromises()
    expect(wrapper.get('.receipt-history').text()).toContain('foreign-receipt')
    expect(wrapper.get('[data-testid="reject-select-1"]').element.disabled).toBe(true)
    expect(wrapper.find('[data-testid="reject-resolve-failed-btn"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="reject-resolve-succeeded-btn"]').exists()).toBe(false)
  })

  it('prevents manual override of an APPLYING write even when an UNKNOWN receipt appears first', async () => {
    ecosystemApi.listReplayReceipts.mockResolvedValue({ receipts: [
      { replayId: 'unresolved', state: 'UNKNOWN' }, { replayId: 'live', state: 'APPLYING' }
    ] })
    mountDrawer()
    await flushPromises()
    expect(wrapper.get('[data-testid="reject-replay-receipt-id"]').text()).toBe('live')
    expect(wrapper.find('[data-testid="reject-resolve-failed-btn"]').exists()).toBe(false)
    expect(wrapper.get('[data-testid="reject-select-1"]').element.disabled).toBe(true)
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

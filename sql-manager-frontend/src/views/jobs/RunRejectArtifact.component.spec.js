import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createHash, webcrypto } from 'node:crypto'
import { defineComponent, h, nextTick, reactive } from 'vue'
import { DOMWrapper, flushPromises, mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import RunRejectArtifact from './RunRejectArtifact.vue'
import { ElDrawer, ElMessage, ElMessageBox } from 'element-plus'
import { ecosystemApi } from '@/api/ecosystem'
import zh from '@/i18n/locales/zh-CN'
import en from '@/i18n/locales/en-US'

const api = vi.hoisted(() => ({ read: vi.fn(), download: vi.fn(), user: null }))
vi.mock('@/api/etl', () => ({ getEtlRunRejectArtifact: api.read, downloadEtlRejectArtifact: api.download }))
vi.mock('@/stores/user', () => ({ useUserStore: () => api.user }))
vi.mock('@/api/ecosystem', () => ({ ecosystemApi: { listRejects: vi.fn(), listReplayReceipts: vi.fn(), replayRejects: vi.fn() } }))
const Button = defineComponent({ props: ['disabled', 'loading', 'nativeType'], emits: ['click'],
  setup(props, { slots, emit }) { return () => h('button', { type: props.nativeType,
    disabled: props.disabled || props.loading, onClick: () => emit('click') }, slots.default?.()) } })
const flowId = 'f0b9850b-1101-435d-8cd2-94e7ca0bfe01'
const run = (overrides = {}) => ({ id: '0d161abc-6641-452f-9f7b-fc62ed84ee39', flowId,
  versionId: '6ac2e052-98f4-4f6f-904f-d662f2c9197a', executionGeneration: 1,
  snapshotHash: 'e'.repeat(64), status: 'FAILED', ...overrides })
const typedText = '{"role":"REJECT","record":{"id":9223372036854775807,"amount":0.10000000000000000500,"name":"中文"}}\n'
const bytes = text => new TextEncoder().encode(text).buffer
const descriptor = (text = '', overrides = {}) => ({ schemaVersion: 1, role: 'REJECT', format: 'NDJSON_ENVELOPE_V1',
  runId: run().id, generation: 1, snapshotHash: run().snapshotHash, storageIdentity: 'd'.repeat(64), nodeId: 'quality_guard',
  ruleIndex: 0, fieldIndex: null, recordSchemaHash: 'c'.repeat(64), artifactId: 'a'.repeat(64), mainArtifactId: 'b'.repeat(64),
  rowCount: text ? 1 : 0, sizeBytes: bytes(text).byteLength, sha256: createHash('sha256').update(text).digest('hex'), ...overrides })
const confirmed = (text = '', overrides = {}) => ({ schemaVersion: 1, status: 'CONFIRMED', artifact: descriptor(text), ...overrides })
function rawBlob(text = '', type = 'application/x-ndjson;charset=UTF-8') {
  const blob = new Blob([text], { type })
  Object.defineProperty(blob, 'arrayBuffer', { value: vi.fn(() => Promise.resolve(bytes(text))) })
  return blob
}
function deferred() {
  let resolve, reject
  const promise = new Promise((yes, no) => { resolve = yes; reject = no })
  return { promise, resolve, reject }
}
const failure = status => Object.assign(new Error('PRIVATE_PATH_ROW_AND_SERVER_ERROR'), { response: { status } })
let wrapper, createObjectURL, revokeObjectURL, click, anchors
function vm() { return wrapper.vm.$.setupState }
function render(locale = 'zh-CN', props = {}) {
  wrapper = mount(RunRejectArtifact, { attachTo: document.body, props: { run: run(), flowId, active: true, ...props }, global: {
    plugins: [createI18n({ legacy: false, locale, messages: { 'zh-CN': zh, 'en-US': en } })], stubs: { ElButton: Button }
  } })
  return wrapper
}
async function loaded(text = '', locale = 'zh-CN', props = {}) {
  api.read.mockResolvedValue(confirmed(text))
  api.download.mockResolvedValue(rawBlob(text))
  render(locale, props)
  await vm().loadObservation()
  await nextTick()
  return wrapper
}
beforeEach(() => {
  api.read.mockReset(); api.download.mockReset()
  localStorage.clear(); localStorage.setItem('token', 'session-A')
  api.user = reactive({ token: 'session-A', sessionRevision: 1, userInfo: { id: 7 }, userRole: 'DBA', canOperate: true, isIdentityReady: true })
  vi.stubGlobal('crypto', { subtle: { digest: vi.fn((algorithm, buffer) => webcrypto.subtle.digest(algorithm, buffer)) } })
  createObjectURL = vi.fn(() => `blob:reject-${createObjectURL.mock.calls.length}`)
  revokeObjectURL = vi.fn()
  const BrowserURL = globalThis.URL
  vi.stubGlobal('URL', class extends BrowserURL {
    static createObjectURL(blob) { return createObjectURL(blob) }
    static revokeObjectURL(url) { return revokeObjectURL(url) }
  })
  anchors = []
  click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function () {
    anchors.push({ href: this.href, download: this.download, hidden: this.hidden, connected: this.isConnected })
  })
})
afterEach(() => {
  wrapper?.unmount(); wrapper = null
  vi.useRealTimers(); vi.restoreAllMocks(); vi.unstubAllGlobals(); document.body.innerHTML = ''
})

describe.each(['zh-CN', 'en-US'])('independent rejection panel (%s)', locale => {
  const message = locale === 'zh-CN' ? zh.jobs.rejectArtifact : en.jobs.rejectArtifact
  it('requires an explicit read and keeps historical null distinct from not-published and zero', async () => {
    api.read.mockResolvedValue(null)
    render(locale)
    expect(api.read).not.toHaveBeenCalled()
    expect(wrapper.text()).toContain(message.notLoaded)
    await wrapper.get('[data-testid="load-reject-artifact"]').trigger('click')
    await flushPromises()
    expect(api.read).toHaveBeenCalledWith(run().id, { signal: expect.any(AbortSignal) })
    expect(wrapper.text()).toContain(message.unavailable)
    expect(wrapper.text()).not.toContain(message.notPublishedHint)
    expect(wrapper.find('[data-testid="reject-count"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="download-reject-artifact"]').exists()).toBe(false)
  })
  it.each([['NOT_PUBLISHED', null], ['UNKNOWN', null], ['UNKNOWN', descriptor(typedText)]])('shows %s without an authorized download or confirmed candidate count (%#)', async (status, artifact) => {
    api.read.mockResolvedValue({ schemaVersion: 1, status, artifact })
    render(locale)
    await vm().loadObservation()
    await nextTick()
    expect(wrapper.get('[data-testid="reject-status"]').text()).toBe(status === 'UNKNOWN' ? message.unknown : message.notPublished)
    expect(wrapper.text()).toContain(status === 'UNKNOWN' ? message.unknownHint : message.notPublishedHint)
    expect(wrapper.find('[data-testid="reject-count"]').exists()).toBe(false)
    expect(wrapper.find('code').exists()).toBe(false)
    expect(wrapper.find('[data-testid="download-reject-artifact"]').exists()).toBe(false)
    await vm().downloadArtifact()
    expect(api.download).not.toHaveBeenCalled()
  })
  it.each(['FAILED', 'CANCELLED', 'UNKNOWN', 'COMMIT_OUTCOME_UNKNOWN', 'SUCCEEDED'])('downloads a confirmed empty file even when the primary run is %s', async status => {
    await loaded('', locale, { run: run({ status }) })
    expect(wrapper.get('[data-testid="reject-count"]').text()).toContain('0')
    expect(wrapper.text()).toContain(message.empty)
    await vm().downloadArtifact()
    expect(api.download).toHaveBeenCalledWith(run().id, descriptor().artifactId, { signal: expect.any(AbortSignal) })
    expect(createObjectURL).toHaveBeenCalledWith(await api.download.mock.results[0].value)
    expect(anchors).toEqual([{ href: 'blob:reject-1', download: `${descriptor().artifactId}.ndjson`, hidden: true, connected: true }])
    expect(document.querySelector('a[download]')).toBeNull()
    expect(wrapper.find('[role="alert"]').exists()).toBe(false)
  })
  it('preserves the exact typed NDJSON Blob and its numeric bytes', async () => {
    await loaded(typedText, locale)
    const selected = rawBlob(typedText)
    api.download.mockResolvedValue(selected)
    await vm().downloadArtifact()
    expect(createObjectURL).toHaveBeenCalledWith(selected)
    expect(globalThis.crypto.subtle.digest).toHaveBeenCalledWith('SHA-256', bytes(typedText))
    expect(wrapper.get('[data-testid="reject-status"]').text()).toBe(message.confirmed)
  })
  it.each([
    { schemaVersion: 2, status: 'CONFIRMED', artifact: descriptor(), private: 'PRIVATE_PAYLOAD' },
    confirmed('', { path: 'PRIVATE_PAYLOAD' }),
    confirmed('', { artifact: descriptor('', { path: 'PRIVATE_PAYLOAD' }) }),
    confirmed('', { artifact: descriptor('', { role: 'PRIMARY' }) })
  ])('does not display or authorize malformed and future observations (%#)', async value => {
    api.read.mockResolvedValue(value)
    render(locale)
    await vm().loadObservation()
    await nextTick()
    expect(wrapper.text()).toContain(message.unsupported)
    expect(wrapper.text()).not.toContain('PRIVATE_PAYLOAD')
    expect(wrapper.find('[data-testid="reject-count"]').exists()).toBe(false)
    await vm().downloadArtifact()
    expect(api.download).not.toHaveBeenCalled()
  })
  it.each([401, 403, 404, 409, 503, 500])('uses bounded localized HTTP %s errors and preserves a historical confirmation', async status => {
    const key = ({ 401: 'auth', 403: 'forbidden', 404: 'notFound', 409: 'unavailable', 503: 'service' })[status]
    await loaded('', locale)
    api.download.mockRejectedValue(failure(status))
    await vm().downloadArtifact()
    await nextTick()
    expect(wrapper.text()).toContain(message.errors[key || 'download'])
    expect(wrapper.text()).not.toContain('PRIVATE_PATH_ROW_AND_SERVER_ERROR')
    expect(wrapper.get('[data-testid="reject-status"]').text()).toBe(message.confirmed)
    expect(wrapper.find('[data-testid="download-reject-artifact"]').exists()).toBe(true)
    expect(createObjectURL).not.toHaveBeenCalled()
    api.read.mockRejectedValue(failure(status))
    await vm().loadObservation()
    await nextTick()
    expect(wrapper.text()).toContain(message.errors[key || 'read'])
    expect(wrapper.get('[data-testid="reject-status"]').text()).toBe(message.confirmed)
  })
})

describe('confirmed artifact to receipt drawer', () => {
  const artifactId = descriptor().artifactId
  const status = () => document.querySelector('[data-testid="reject-page-status"]')
  async function openDrawer(supported = false) {
    sessionStorage.clear()
    api.read.mockResolvedValue(confirmed(typedText))
    ecosystemApi.listRejects.mockResolvedValue({ artifactId, runId: run().id, records: [{ lineNumber: 1, reason: 'BAD_FIELD' }],
      replaySupported: supported, replayUnavailableReason: supported ? null : 'ETL_REPLAY_UNSUPPORTED',
      replayFields: supported ? [{ name: 'name', type: 'STRING', nullable: false }] : undefined,
      total: 1, hasMore: false, nextAfterLine: 1 })
    ecosystemApi.listReplayReceipts.mockResolvedValue({ receipts: [{ replayId: 'previous', state: 'FAILED_KNOWN' }] })
    wrapper = mount(RunRejectArtifact, {
      attachTo: document.body, props: { run: run(), flowId, active: true }, global: {
        plugins: [createI18n({ legacy: false, locale: 'zh-CN', messages: { 'zh-CN': zh } })],
        components: { ElDrawer }, stubs: { ElButton: Button, transition: false }
      }
    })
    expect(wrapper.find('[data-testid="open-reject-replay-drawer"]').exists()).toBe(false)
    await wrapper.get('[data-testid="load-reject-artifact"]').trigger('click')
    await flushPromises()
    const opener = wrapper.get('[data-testid="open-reject-replay-drawer"]')
    // Keep the real keyboard opener case. Pointer activation may not focus a button;
    // in that case Element Plus has no previous button to restore on our behalf.
    if (!supported) opener.element.focus()
    await opener.trigger('click')
    await vi.waitFor(() => expect(status()?.textContent).toContain('1'), { timeout: 3500 })
    await vi.waitFor(() => expect(document.activeElement).toBe(status()))
    return opener
  }
  it('binds the file and returns keyboard focus to the opener after Escape', async () => {
    const opener = await openDrawer()
    expect(ecosystemApi.listRejects).toHaveBeenCalledWith(run().id, { limit: 200, afterLine: 0, artifactId }, expect.any(AbortSignal))
    expect(document.body.textContent).toContain('previous')
    expect(document.body.textContent).toContain('BAD_FIELD')
    expect(document.querySelector('[data-testid="reject-replay-btn"]')).toBeNull()
    expect(opener.attributes('aria-expanded')).toBe('true')
    await vi.waitFor(() => expect(document.activeElement).toBe(status()))
    status().dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape', bubbles: true }))
    await vi.waitFor(() => expect(status()).toBeNull())
    expect(document.activeElement).toBe(opener.element)
    expect(opener.attributes('aria-expanded')).toBe('false')
    expect(wrapper.get('[data-testid="download-reject-artifact"]').element.disabled).toBe(false)
  })

  it.each(['same artifact', 'user moved', 'user moved then left', 'another run', 'another artifact'])('escapes during a post-replay refresh: %s', async mode => {
    const pending = deferred()
    vi.spyOn(ElMessageBox, 'confirm').mockResolvedValue('confirm')
    vi.spyOn(ElMessage, 'success').mockImplementation(() => {})
    ecosystemApi.replayRejects.mockReset().mockResolvedValue({ replayReceiptId: 'write-1', status: 'SUCCEEDED',
      parentRunId: run().id, writtenToTarget: 1, replayed: 1 })
    const opener = await openDrawer(true)
    api.read.mockReturnValueOnce(pending.promise)
    const field = testId => new DOMWrapper(document.querySelector(`[data-testid="${testId}"]`))
    await field('reject-select-1').setValue(true)
    await field('reject-field-1').setValue('name')
    await field('reject-value-1').setValue('fixed')
    await field('reject-replay-btn').trigger('click')
    await vi.waitFor(() => expect(api.read).toHaveBeenCalledTimes(2))
    expect(ecosystemApi.replayRejects).toHaveBeenCalledOnce()
    expect(opener.element.disabled).toBe(true)
    status().dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape', bubbles: true }))
    await vi.waitFor(() => expect(status()).toBeNull())
    expect(opener.attributes('aria-expanded')).toBe('false')
    const outside = document.body.appendChild(document.createElement('button'))
    if (mode.startsWith('user moved')) outside.focus()
    if (mode === 'user moved then left') outside.blur()
    if (mode === 'another run') await wrapper.setProps({ run: run({ executionGeneration: 2 }) })
    const fresh = mode === 'another artifact' ? descriptor(typedText, { artifactId: 'c'.repeat(64) }) : descriptor(typedText)
    pending.resolve(confirmed(typedText, { artifact: fresh }))
    await flushPromises()
    if (mode === 'same artifact') {
      expect(opener.element.disabled).toBe(false)
      expect(document.activeElement).toBe(opener.element)
    } else if (mode === 'user moved') expect(document.activeElement).toBe(outside)
    else expect(document.activeElement).not.toBe(opener.element)
  })
})

describe('read scope, identity and request ordering', () => {
  it.each(['role', 'permission', 'notReady', 'token', 'inactive', 'invalidRun', 'otherFlow'])('does not read in a disallowed %s scope', async change => {
    const props = {}
    if (change === 'role') api.user.userRole = 'VIEWER'
    if (change === 'permission') api.user.canOperate = false
    if (change === 'notReady') api.user.isIdentityReady = false
    if (change === 'token') localStorage.setItem('token', 'other-session')
    if (change === 'inactive') props.active = false
    if (change === 'invalidRun') props.run = run({ snapshotHash: undefined })
    if (change === 'otherFlow') props.flowId = 'f0b9850b-1101-435d-8cd2-94e7ca0bfe02'
    render('zh-CN', props)
    await vm().loadObservation()
    expect(api.read).not.toHaveBeenCalled()
    expect(wrapper.get('[data-testid="load-reject-artifact"]').element.disabled).toBe(true)
  })
  it.each(['resolve', 'reject'])('ignores an older read that completes by %s after a newer confirmed read', async finish => {
    const old = deferred()
    api.read.mockReturnValueOnce(old.promise).mockResolvedValueOnce(confirmed())
    render()
    const first = vm().loadObservation()
    const signal = api.read.mock.calls[0][1].signal
    await vm().loadObservation()
    expect(signal.aborted).toBe(true)
    if (finish === 'resolve') old.resolve({ schemaVersion: 1, status: 'UNKNOWN', artifact: descriptor(typedText) })
    else old.reject(failure(503))
    await first; await nextTick()
    expect(vm().observation.status).toBe('CONFIRMED')
    expect(vm().loading).toBe(false)
    expect(wrapper.find('[role="alert"]').exists()).toBe(false)
  })
  it.each(['run', 'generation', 'generationABA', 'snapshot', 'version', 'status', 'tab', 'sessionABA', 'identity', 'storage', 'unmount'])('invalidates a pending read after %s changes', async change => {
    const old = deferred()
    api.read.mockReturnValue(old.promise)
    render()
    const state = vm()
    const operation = state.loadObservation()
    const signal = api.read.mock.calls[0][1].signal
    await changeScope(change)
    old.resolve(confirmed())
    await operation
    expect(signal.aborted).toBe(true)
    expect(state.loaded).toBe(false)
    expect(state.loading).toBe(false)
    expect(state.readError).toBe('')
  })
})

async function changeScope(change) {
  const current = wrapper.props('run')
  if (change === 'run') await wrapper.setProps({ run: run({ id: '0d161abc-6641-452f-9f7b-fc62ed84ee30' }) })
  else if (change === 'generation') await wrapper.setProps({ run: { ...current, executionGeneration: 2 } })
  else if (change === 'generationABA') {
    await wrapper.setProps({ run: { ...current, executionGeneration: 2 } })
    await wrapper.setProps({ run: current })
  } else if (change === 'snapshot') await wrapper.setProps({ run: { ...current, snapshotHash: 'f'.repeat(64) } })
  else if (change === 'version') await wrapper.setProps({ run: { ...current, versionId: '6ac2e052-98f4-4f6f-904f-d662f2c9197b' } })
  else if (change === 'status') await wrapper.setProps({ run: { ...current, status: 'CANCELLED' } })
  else if (change === 'tab') await wrapper.setProps({ active: false })
  else if (change === 'sessionABA') {
    api.user.token = 'session-B'; api.user.sessionRevision++
    api.user.token = 'session-A'; api.user.sessionRevision++
  } else if (change === 'identity') api.user.userInfo.id = 8
  else if (change === 'storage') {
    localStorage.setItem('token', 'session-B')
    window.dispatchEvent(new StorageEvent('storage', { key: 'token', newValue: 'session-B' }))
    localStorage.setItem('token', 'session-A')
    window.dispatchEvent(new StorageEvent('storage', { key: 'token', newValue: 'session-A' }))
  } else if (change === 'refresh') { api.read.mockResolvedValue(confirmed()); await vm().loadObservation() }
  else if (change === 'unmount') { wrapper.unmount(); wrapper = null }
  await nextTick()
}

describe('raw download verification, asynchronous invalidation and cleanup', () => {
  it.each(['mime', 'size', 'sha', 'noCrypto'])('refuses %s failures before creating a file URL', async change => {
    await loaded(typedText)
    if (change === 'mime') api.download.mockResolvedValue(rawBlob(typedText, 'application/json'))
    if (change === 'size') api.download.mockResolvedValue(rawBlob(`${typedText}\n`))
    if (change === 'sha') api.download.mockResolvedValue(rawBlob(typedText.replace('中文', '您好')))
    if (change === 'noCrypto') vi.stubGlobal('crypto', {})
    await vm().downloadArtifact(); await nextTick()
    expect(createObjectURL).not.toHaveBeenCalled()
    expect(click).not.toHaveBeenCalled()
    expect(wrapper.text()).toContain(zh.jobs.rejectArtifact.errors.download)
    expect(vm().observation.status).toBe('CONFIRMED')
    expect(vm().downloading).toBe(false)
  })
  it.each(['run', 'generation', 'generationABA', 'snapshot', 'version', 'status', 'tab', 'sessionABA', 'identity', 'storage', 'refresh', 'unmount'])('ignores a pending download after %s changes', async change => {
    await loaded(typedText)
    const pending = deferred()
    api.download.mockReturnValue(pending.promise)
    const state = vm()
    const operation = state.downloadArtifact()
    const signal = api.download.mock.calls[0][2].signal
    await changeScope(change)
    pending.resolve(rawBlob(typedText))
    await operation
    expect(signal.aborted).toBe(true)
    expect(createObjectURL).not.toHaveBeenCalled()
    expect(click).not.toHaveBeenCalled()
    expect(state.downloading).toBe(false)
    expect(state.downloadError).toBe('')
  })
  it.each(['bytes', 'digest'])('invalidates the %s await boundary before saving bytes', async phase => {
    await loaded(typedText)
    const pending = deferred()
    const blob = rawBlob(typedText)
    api.download.mockResolvedValue(blob)
    if (phase === 'bytes') blob.arrayBuffer.mockReturnValue(pending.promise)
    else globalThis.crypto.subtle.digest.mockReturnValue(pending.promise)
    const state = vm()
    const operation = state.downloadArtifact()
    await flushPromises()
    expect(blob.arrayBuffer).toHaveBeenCalledOnce()
    if (phase === 'digest') expect(globalThis.crypto.subtle.digest).toHaveBeenCalledOnce()
    await changeScope('status')
    pending.resolve(phase === 'bytes' ? bytes(typedText) : await webcrypto.subtle.digest('SHA-256', bytes(typedText)))
    await operation
    expect(createObjectURL).not.toHaveBeenCalled()
    expect(click).not.toHaveBeenCalled()
    expect(state.downloading).toBe(false)
    expect(state.downloadError).toBe('')
    if (phase === 'bytes') expect(globalThis.crypto.subtle.digest).not.toHaveBeenCalled()
  })
  it('ignores a late verification error after refreshing the observation', async () => {
    await loaded(typedText)
    const pending = deferred()
    globalThis.crypto.subtle.digest.mockReturnValueOnce(pending.promise)
    const operation = vm().downloadArtifact()
    await flushPromises()
    await changeScope('refresh')
    pending.reject(new Error('PRIVATE_OLD_DIGEST_ERROR'))
    await operation; await nextTick()
    expect(vm().observation.status).toBe('CONFIRMED')
    expect(vm().downloadError).toBe('')
    expect(createObjectURL).not.toHaveBeenCalled()
  })
  it.each(['timer', 'scope', 'unmount'])('releases a generated URL on %s and removes its timer', async change => {
    await loaded()
    vi.useFakeTimers()
    await vm().downloadArtifact()
    expect(createObjectURL).toHaveBeenCalledOnce()
    if (change === 'timer') vi.advanceTimersByTime(60000)
    else if (change === 'scope') await changeScope('tab')
    else await changeScope('unmount')
    expect(revokeObjectURL).toHaveBeenCalledWith('blob:reject-1')
    vi.advanceTimersByTime(60000)
    expect(revokeObjectURL).toHaveBeenCalledTimes(1)
  })
  it('uses labeled native buttons, preserves focus and removes its temporary link', async () => {
    await loaded()
    const button = wrapper.get('[data-testid="download-reject-artifact"]')
    expect(button.attributes('type')).toBe('button')
    expect(button.text()).toBe(zh.jobs.rejectArtifact.download)
    expect(wrapper.get('section').attributes('aria-label')).toBe(zh.jobs.rejectArtifact.title)
    button.element.focus()
    await vm().downloadArtifact()
    expect(document.activeElement).toBe(button.element)
    expect(document.querySelector('a[download]')).toBeNull()
  })
})

describe('independent rejection additional race regressions', () => {
  it('keeps a newer read loading when an old read rejects after switching runs', async () => {
    const stale = deferred()
    const current = deferred()
    api.read.mockReturnValueOnce(stale.promise).mockReturnValueOnce(current.promise)
    render()
    const state = vm()
    const oldRead = state.loadObservation()
    const oldSignal = api.read.mock.calls[0][1].signal
    await changeScope('run')
    const currentRead = state.loadObservation()
    const currentSignal = api.read.mock.calls[1][1].signal
    expect(oldSignal.aborted).toBe(true)
    expect(currentSignal.aborted).toBe(false)
    expect(state.loading).toBe(true)
    stale.reject(failure(503))
    await oldRead; await nextTick()
    expect(state.loading).toBe(true)
    expect(state.loaded).toBe(false)
    expect(state.readError).toBe('')
    expect(wrapper.find('[role="alert"]').exists()).toBe(false)
    const selected = descriptor(typedText, { runId: wrapper.props('run').id })
    current.resolve(confirmed(typedText, { artifact: selected }))
    await currentRead; await nextTick()
    expect(state.loading).toBe(false)
    expect(state.observation.artifact).toEqual(selected)
    expect(wrapper.get('[data-testid="reject-status"]').text()).toBe(zh.jobs.rejectArtifact.confirmed)
    expect(api.read).toHaveBeenCalledTimes(2)
  })

  it.each([['network', 'run'], ['bytes', 'tab'], ['digest', 'run']])('keeps a newer download active when the old %s await rejects after changing %s', async (phase, change) => {
    await loaded(typedText)
    const stale = deferred()
    const current = deferred()
    const oldBlob = rawBlob(typedText)
    if (phase === 'network') api.download.mockReturnValueOnce(stale.promise)
    else {
      api.download.mockResolvedValueOnce(oldBlob)
      if (phase === 'bytes') oldBlob.arrayBuffer.mockReturnValueOnce(stale.promise)
      else globalThis.crypto.subtle.digest.mockReturnValueOnce(stale.promise)
    }
    const state = vm()
    const oldDownload = state.downloadArtifact()
    const oldSignal = api.download.mock.calls[0][2].signal
    await flushPromises()
    if (phase !== 'network') expect(oldBlob.arrayBuffer).toHaveBeenCalledOnce()
    if (phase === 'digest') expect(globalThis.crypto.subtle.digest).toHaveBeenCalledOnce()
    await changeScope(change)
    if (change === 'tab') await wrapper.setProps({ active: true })
    const selected = descriptor(typedText, { runId: wrapper.props('run').id })
    api.read.mockResolvedValue(confirmed(typedText, { artifact: selected }))
    await state.loadObservation()
    api.download.mockReturnValueOnce(current.promise)
    const currentDownload = state.downloadArtifact()
    const currentSignal = api.download.mock.calls[1][2].signal
    await nextTick()
    expect(oldSignal.aborted).toBe(true)
    expect(currentSignal.aborted).toBe(false)
    expect(state.downloading).toBe(true)
    stale.reject(failure(503))
    await oldDownload; await nextTick()
    expect(state.downloading).toBe(true)
    expect(state.downloadError).toBe('')
    expect(state.readError).toBe('')
    expect(state.observation.artifact).toEqual(selected)
    expect(wrapper.find('[role="alert"]').exists()).toBe(false)
    expect(createObjectURL).not.toHaveBeenCalled()
    expect(click).not.toHaveBeenCalled()
    if (phase === 'bytes') expect(globalThis.crypto.subtle.digest).not.toHaveBeenCalled()
    const selectedBlob = rawBlob(typedText)
    current.resolve(selectedBlob)
    await currentDownload; await nextTick()
    expect(state.downloading).toBe(false)
    expect(state.downloadError).toBe('')
    expect(createObjectURL).toHaveBeenCalledOnce()
    expect(createObjectURL).toHaveBeenCalledWith(selectedBlob)
    expect(click).toHaveBeenCalledOnce()
    expect(anchors).toEqual([{ href: 'blob:reject-1', download: `${selected.artifactId}.ndjson`, hidden: true, connected: true }])
    expect(api.download).toHaveBeenCalledTimes(2)
  })

  it.each(['generationABA', 'storage'])('does not revive an old digest after %s and a fresh identical confirmation', async change => {
    await loaded(typedText)
    const pendingDigest = deferred()
    globalThis.crypto.subtle.digest.mockReturnValueOnce(pendingDigest.promise)
    const state = vm()
    const originalArtifact = { ...state.observation.artifact }
    const oldDownload = state.downloadArtifact()
    const oldSignal = api.download.mock.calls[0][2].signal
    await flushPromises()
    expect(globalThis.crypto.subtle.digest).toHaveBeenCalledOnce()
    await changeScope(change)
    expect(state.loaded).toBe(false)
    expect(oldSignal.aborted).toBe(true)
    await state.loadObservation()
    expect(state.observation.artifact).toEqual(originalArtifact)
    pendingDigest.resolve(await webcrypto.subtle.digest('SHA-256', bytes(typedText)))
    await oldDownload; await nextTick()
    expect(createObjectURL).not.toHaveBeenCalled()
    expect(click).not.toHaveBeenCalled()
    expect(state.observation.artifact).toEqual(originalArtifact)
    expect(state.downloadError).toBe('')
    expect(state.downloading).toBe(false)
    const selectedBlob = rawBlob(typedText)
    api.download.mockResolvedValueOnce(selectedBlob)
    await state.downloadArtifact()
    expect(createObjectURL).toHaveBeenCalledOnce()
    expect(createObjectURL).toHaveBeenCalledWith(selectedBlob)
    expect(click).toHaveBeenCalledOnce()
  })

  it('does not revive an old digest when refreshed descriptor identities change from A to B and back to A', async () => {
    await loaded(typedText)
    const pendingDigest = deferred()
    globalThis.crypto.subtle.digest.mockReturnValueOnce(pendingDigest.promise)
    const state = vm()
    const originalArtifact = { ...state.observation.artifact }
    const oldDownload = state.downloadArtifact()
    const oldSignal = api.download.mock.calls[0][2].signal
    await flushPromises()
    expect(globalThis.crypto.subtle.digest).toHaveBeenCalledOnce()
    const otherArtifact = descriptor(typedText, { storageIdentity: 'f'.repeat(64), recordSchemaHash: '9'.repeat(64),
      artifactId: '8'.repeat(64), mainArtifactId: '7'.repeat(64) })
    api.read.mockResolvedValueOnce(confirmed(typedText, { artifact: otherArtifact }))
      .mockResolvedValueOnce(confirmed(typedText, { artifact: originalArtifact }))
    await state.loadObservation()
    expect(state.observation.artifact).toEqual(otherArtifact)
    await state.loadObservation()
    expect(state.observation.artifact).toEqual(originalArtifact)
    expect(oldSignal.aborted).toBe(true)
    pendingDigest.resolve(await webcrypto.subtle.digest('SHA-256', bytes(typedText)))
    await oldDownload; await nextTick()
    expect(createObjectURL).not.toHaveBeenCalled()
    expect(click).not.toHaveBeenCalled()
    expect(state.downloadError).toBe('')
    expect(state.downloading).toBe(false)
    expect(state.observation.artifact).toEqual(originalArtifact)
    const selectedBlob = rawBlob(typedText)
    api.download.mockResolvedValueOnce(selectedBlob)
    await state.downloadArtifact()
    expect(createObjectURL).toHaveBeenCalledOnce()
    expect(createObjectURL).toHaveBeenCalledWith(selectedBlob)
    expect(click).toHaveBeenCalledOnce()
    expect(api.read).toHaveBeenCalledTimes(3)
  })

  it('removes a failed download link and reclaims its URL exactly once after anchor click throws', async () => {
    await loaded(typedText)
    vi.useFakeTimers()
    let failedAnchor
    click.mockImplementationOnce(function () {
      failedAnchor = this
      throw new Error('PRIVATE_ANCHOR_CLICK_FAILURE')
    })
    const state = vm()
    const originalArtifact = { ...state.observation.artifact }
    await state.downloadArtifact(); await nextTick()
    expect(click).toHaveBeenCalledOnce()
    expect(createObjectURL).toHaveBeenCalledOnce()
    expect(failedAnchor).toBeInstanceOf(HTMLAnchorElement)
    expect(failedAnchor.isConnected).toBe(false)
    expect(document.querySelector('a[download]')).toBeNull()
    expect(state.downloading).toBe(false)
    expect(state.observation.artifact).toEqual(originalArtifact)
    expect(state.downloadError).toBe(zh.jobs.rejectArtifact.errors.download)
    expect(wrapper.text()).not.toContain('PRIVATE_ANCHOR_CLICK_FAILURE')
    vi.advanceTimersByTime(60000)
    expect(revokeObjectURL).toHaveBeenCalledOnce()
    expect(revokeObjectURL).toHaveBeenCalledWith('blob:reject-1')
    await changeScope('tab')
    vi.advanceTimersByTime(60000)
    expect(revokeObjectURL).toHaveBeenCalledOnce()
    expect(document.querySelector('a[download]')).toBeNull()
  })
})

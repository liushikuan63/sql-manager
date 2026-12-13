import { afterEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import RunEvidencePanel from './RunEvidencePanel.vue'
import zh from '@/i18n/locales/zh-CN'
import en from '@/i18n/locales/en-US'

const api = vi.hoisted(() => ({ read: vi.fn(), observe: vi.fn() }))
vi.mock('@/api/etl', () => ({ getEtlRunEvidence: api.read, observeEtlRunEvidence: api.observe }))
vi.mock('./flowDefinition', () => ({ idempotencyKey: vi.fn(() => 'evidence-recheck-1') }))

const run = { id: '30000000-0000-0000-0000-000000000001', status: 'SUCCEEDED' }
const row = (overrides = {}) => ({
  phase: 'BASELINE',
  adapter: 'COUNT_PK_DIGEST',
  verdictClass: 'OBSERVED',
  observation: { count: 2, pkDigest: 'a'.repeat(64), sampledAt: '2026-12-11T00:00:00Z' },
  ...overrides
})
const payload = rows => ({ data: { runId: run.id, generation: 1, rows } })
let wrapper
function render(locale, props = {}) {
  wrapper = mount(RunEvidencePanel, {
    props: { run, active: true, ...props },
    global: { plugins: [createI18n({ legacy: false, locale, messages: { 'zh-CN': zh, 'en-US': en } })] }
  })
  return wrapper
}
afterEach(() => {
  wrapper?.unmount()
  wrapper = null
  api.read.mockReset()
  api.observe.mockReset()
})

describe.each(['zh-CN', 'en-US'])('target evidence panel (%s)', locale => {
  const message = locale === 'zh-CN' ? zh.jobs.evidence : en.jobs.evidence

  it('renders the observed rows for an active run', async () => {
    api.read.mockResolvedValue(payload([row(), row({ phase: 'RECHECK' })]))
    render(locale)
    await flushPromises()
    expect(api.read).toHaveBeenCalledWith(run.id, { signal: expect.any(AbortSignal) })
    expect(wrapper.text()).toContain(message.phases.BASELINE)
    expect(wrapper.text()).toContain(message.phases.RECHECK)
    expect(wrapper.text()).toContain('2')
    expect(wrapper.text()).toContain('a'.repeat(12))
  })

  it('shows the empty state on a 404 and the unavailable state on a 503', async () => {
    api.read.mockRejectedValue(Object.assign(new Error('private'), { response: { status: 404 } }))
    render(locale)
    await flushPromises()
    expect(wrapper.get('[data-testid="evidence-empty"]').text()).toContain(message.empty)

    api.read.mockRejectedValue(Object.assign(new Error('private'), { response: { status: 503 } }))
    render(locale)
    await flushPromises()
    expect(wrapper.text()).toContain(message.unavailable)
  })

  it('asks for a recheck with an idempotency key and reports that this is not a status action', async () => {
    api.read.mockResolvedValue(payload([row()]))
    api.observe.mockResolvedValue({ data: { phase: 'RECHECK' } })
    render(locale, { run: { ...run, status: 'COMMIT_OUTCOME_UNKNOWN' } })
    await flushPromises()
    await wrapper.get('[data-testid="recheck-evidence"]').trigger('click')
    await flushPromises()
    expect(api.observe).toHaveBeenCalledWith(run.id, expect.stringMatching(/^evidence-/))
    expect(wrapper.get('[data-testid="evidence-recheck-message"]').text()).toContain(message.recheckDone)
    expect(wrapper.find('[data-testid="reconcile-evidence"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="release-target-lock"]').exists()).toBe(false)
  })

  it('does not offer RECHECK for a queued run', async () => {
    api.read.mockResolvedValue(payload([row()]))
    render(locale, { run: { ...run, status: 'QUEUED' } })
    await flushPromises()
    expect(wrapper.find('[data-testid="recheck-evidence"]').exists()).toBe(false)
  })

  it('shows a stored observation error as a non-empty error state', async () => {
    api.read.mockRejectedValue(Object.assign(new Error('private'), { response: { status: 409 } }))
    render(locale)
    await flushPromises()
    expect(wrapper.text()).toContain(message.errors.conflict)
  })

  it('does not read while the run tab is inactive', async () => {
    render(locale, { active: false })
    await flushPromises()
    expect(api.read).not.toHaveBeenCalled()
  })
})

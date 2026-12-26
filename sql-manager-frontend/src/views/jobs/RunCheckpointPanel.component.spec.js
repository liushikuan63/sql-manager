import { afterEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import RunCheckpointPanel from './RunCheckpointPanel.vue'
import zh from '@/i18n/locales/zh-CN'
import en from '@/i18n/locales/en-US'

const api = vi.hoisted(() => ({ read: vi.fn() }))
vi.mock('@/api/etl', () => ({ getEtlRunCheckpoint: api.read }))

const run = { id: '30000000-0000-0000-0000-000000000001' }
const committed = (overrides = {}) => ({
  stateVersion: 1,
  cursor: { cols: ['id'], typeTags: ['INT64'], values: ['42'] },
  cursorHash: 'a'.repeat(64),
  committedGeneration: 7,
  committedRunId: run.id,
  committedAt: '2026-12-11T00:00:00Z',
  ...overrides
})
const payload = data => ({ data })
let wrapper
function render(locale, props = {}) {
  wrapper = mount(RunCheckpointPanel, {
    props: { run, active: true, ...props },
    global: { plugins: [createI18n({ legacy: false, locale, messages: { 'zh-CN': zh, 'en-US': en } })] }
  })
  return wrapper
}
afterEach(() => {
  wrapper?.unmount()
  wrapper = null
  api.read.mockReset()
})

describe.each(['zh-CN', 'en-US'])('run checkpoint panel (%s)', locale => {
  const message = locale === 'zh-CN' ? zh.jobs.checkpoint : en.jobs.checkpoint

  it('loads once and renders the committed cursor for an active run', async () => {
    api.read.mockResolvedValue(payload({ watermark: true, loaded: null, committed: committed(), snapshotHash: 'b'.repeat(64) }))
    render(locale)
    await flushPromises()
    expect(api.read).toHaveBeenCalledWith(run.id, { signal: expect.any(AbortSignal) })
    expect(wrapper.get('[data-testid="checkpoint-committed"]').text()).toContain('id=42')
    expect(wrapper.text()).toContain(message.committedRun)
    expect(wrapper.text()).toContain('7')
  })

  it('accepts the unwrapped cursor returned by the request interceptor', async () => {
    api.read.mockResolvedValue({ watermark: true, loaded: null, committed: committed() })
    render(locale)
    await flushPromises()
    expect(wrapper.get('[data-testid="checkpoint-committed"]').text()).toContain('id=42')
  })

  it('renders the empty state instead of a fabricated cursor', async () => {
    api.read.mockResolvedValue(payload({ watermark: true, loaded: null, committed: null, snapshotHash: 'b'.repeat(64) }))
    render(locale)
    await flushPromises()
    expect(wrapper.get('[data-testid="checkpoint-empty"]').text()).toContain(message.empty)
    expect(wrapper.find('[data-testid="checkpoint-committed"]').exists()).toBe(false)
  })

  it('shows the loaded-only hint when this run has not committed', async () => {
    api.read.mockResolvedValue(payload({ watermark: true, loaded: committed(), committed: null, snapshotHash: 'b'.repeat(64) }))
    render(locale)
    await flushPromises()
    expect(wrapper.get('[data-testid="checkpoint-loaded"]').text()).toContain(message.loadedOnly)
  })

  it('stays hidden for a non-watermark flow and reports an unavailable read', async () => {
    api.read.mockResolvedValue(payload({ watermark: false, loaded: null, committed: null }))
    render(locale)
    await flushPromises()
    expect(wrapper.find('[data-testid="run-checkpoint"]').exists()).toBe(false)

    api.read.mockRejectedValue(Object.assign(new Error('private'), { response: { status: 503 } }))
    render(locale)
    await flushPromises()
    expect(wrapper.text()).toContain(message.unavailable)
  })

  it('does not read while the run tab is inactive', async () => {
    render(locale, { active: false })
    await flushPromises()
    expect(api.read).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="run-checkpoint"]').exists()).toBe(false)
  })
})

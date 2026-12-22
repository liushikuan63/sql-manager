import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import RunLineage from './RunLineage.vue'
import zh from '@/i18n/locales/zh-CN'
import en from '@/i18n/locales/en-US'

const api = vi.hoisted(() => ({ lineage: vi.fn() }))
vi.mock('@/api/etl', () => ({ getEtlRunLineage: api.lineage }))

const runId = '0d161abc-6641-452f-9f7b-fc62ed84ee39'
const flowId = 'f0b9850b-1101-435d-8cd2-94e7ca0bfe01'
const versionId = '6ac2e052-98f4-4f6f-904f-d662f2c9197a'
const run = (overrides = {}) => ({ id: runId, flowId, versionId, executionGeneration: 1, status: 'SUCCEEDED', ...overrides })
const edge = (overrides = {}) => ({ fromNode: 'map', fromField: 'amount', toNode: 'sink', toField: 'amount',
  edgeKind: 'PASSTHROUGH', collectionState: 'STATIC_DERIVED', ...overrides })
const derived = (overrides = {}) => ({ flowId, versionId, versionNo: 3, snapshotHash: 'a'.repeat(64),
  policyVersion: 'lineage-policy-v1', state: 'STATIC_DERIVED', reason: null, edgeCount: 1, field: null,
  direction: 'down', page: 1, pageSize: 100, total: 1, truncated: false, records: [edge()],
  runId, executionGeneration: 1, runStatus: 'SUCCEEDED', committed: false, ...overrides })
const expectedParams = { direction: 'down', page: 1, pageSize: 100 }
const interleave = (text, total) => text.replace('{total}', String(total))

let wrapper
async function render(locale = 'zh-CN', props = {}) {
  wrapper = mount(RunLineage, { props: { run: run(), ...props }, global: {
    plugins: [createI18n({ legacy: false, locale, messages: { 'zh-CN': zh, 'en-US': en } })]
  } })
  await flushPromises()
  return wrapper
}
const panel = () => wrapper.get('[data-testid="run-lineage"]')

beforeEach(() => { api.lineage.mockReset() })
afterEach(() => { wrapper?.unmount(); wrapper = null })

describe.each(['zh-CN', 'en-US'])('read-only run field lineage (%s)', locale => {
  const message = (locale === 'zh-CN' ? zh : en).jobs.lineage
  const common = (locale === 'zh-CN' ? zh : en).common

  it('renders one row per statically derived edge with translated kinds and the total', async () => {
    api.lineage.mockResolvedValue(derived({ edgeCount: 2, total: 2, records: [edge(),
      edge({ fromNode: 'source', fromField: 'customer', toNode: 'map', toField: 'customer_name', edgeKind: 'MAP' }),
      edge({ fromNode: 'map', fromField: 'amount_text', toNode: 'sink', toField: 'amount', edgeKind: 'CAST' }),
      edge({ fromNode: 'group_by', fromField: 'total', toNode: 'sink', toField: 'total', edgeKind: 'DERIVED' })] }))
    await render(locale)
    expect(api.lineage).toHaveBeenCalledWith(runId, expectedParams)
    expect(api.lineage).toHaveBeenCalledTimes(1)
    expect(panel().get('h3').text()).toBe(message.title)
    const rows = panel().findAll('tbody tr')
    expect(rows).toHaveLength(4)
    expect(rows[0].findAll('code').map(cell => cell.text())).toEqual(['map', 'amount', 'sink', 'amount'])
    expect(rows[0].text()).toContain(message.kinds.PASSTHROUGH)
    expect(rows[1].text()).toContain(message.kinds.MAP)
    expect(rows[2].text()).toContain(message.kinds.CAST)
    expect(rows[3].text()).toContain(message.kinds.DERIVED)
    expect(wrapper.get('[data-testid="run-lineage-count"]').text()).toBe(interleave(message.count, 2))
    const headers = panel().findAll('thead th').map(cell => cell.text())
    expect(headers).toEqual([message.fromNode, message.fromField, message.toNode, message.toField, message.edgeKind])
    expect(panel().findAll('thead th').every(cell => cell.attributes('scope') === 'col')).toBe(true)
    const region = panel().get('[role="region"]')
    expect(region.attributes('tabindex')).toBe('0')
    expect(region.attributes('aria-label')).toBe(message.title)
    expect(wrapper.find('[data-testid="run-lineage-unavailable"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="run-lineage-empty"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="run-lineage-error"]').exists()).toBe(false)
  })

  it.each([['NOT_RECORDED'], [null], [undefined]])('shows only the unavailable hint when state is UNAVAILABLE with reason %s', async reason => {
    api.lineage.mockResolvedValue(derived({ state: 'UNAVAILABLE', reason, edgeCount: 0, total: 0, records: [] }))
    await render(locale)
    expect(wrapper.get('[data-testid="run-lineage-unavailable"]').text()).toBe(message.unavailable)
    expect(panel().find('table').exists()).toBe(false)
    expect(panel().find('tbody tr').exists()).toBe(false)
    expect(panel().find('[role="region"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="run-lineage-count"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="run-lineage-empty"]').exists()).toBe(false)
    // An unavailable version must never be rendered as "0 edges".
    expect(panel().text()).not.toContain('0')
    expect(panel().text()).not.toContain('NOT_RECORDED')
  })

  it('adds the specific unresolvable-plan hint without inventing edges', async () => {
    api.lineage.mockResolvedValue(derived({ state: 'UNAVAILABLE', reason: 'PLAN_UNRESOLVABLE', edgeCount: 0, total: 0, records: [] }))
    await render(locale)
    const text = wrapper.get('[data-testid="run-lineage-unavailable"]').text()
    expect(text).toContain(message.unavailable)
    expect(text).toContain(message.planUnresolvable)
    expect(panel().find('table').exists()).toBe(false)
    expect(panel().text()).not.toContain('PLAN_UNRESOLVABLE')
  })

  it('keeps an available but empty page distinct from the unavailable state', async () => {
    api.lineage.mockResolvedValue(derived({ total: 0, edgeCount: 0, records: [] }))
    await render(locale)
    expect(wrapper.get('[data-testid="run-lineage-empty"]').text()).toBe(message.empty)
    expect(panel().find('table').exists()).toBe(false)
    expect(wrapper.find('[data-testid="run-lineage-unavailable"]').exists()).toBe(false)
    expect(wrapper.get('[data-testid="run-lineage-count"]').text()).toBe(interleave(message.count, 0))
  })

  it('reports a failed read with a localized alert and never the raw server message', async () => {
    api.lineage.mockRejectedValue(new Error('PRIVATE_SERVER_MESSAGE_AND_PATH'))
    await render(locale)
    const alert = wrapper.get('[data-testid="run-lineage-error"]')
    expect(alert.attributes('role')).toBe('alert')
    expect(alert.text()).toBe(common.loadingFailed)
    expect(panel().text()).not.toContain('PRIVATE_SERVER_MESSAGE_AND_PATH')
    expect(panel().find('table').exists()).toBe(false)
    expect(wrapper.find('[data-testid="run-lineage-unavailable"]').exists()).toBe(false)
  })

  it('shows the truncation and not-commit-evidence hints for a partial, non-committed run', async () => {
    api.lineage.mockResolvedValue(derived({ truncated: true, committed: false, runStatus: 'COMMIT_OUTCOME_UNKNOWN' }))
    await render(locale)
    expect(wrapper.get('[data-testid="run-lineage-truncated"]').text()).toBe(message.truncated)
    expect(wrapper.get('[data-testid="run-lineage-not-committed"]').text()).toBe(message.notCommitEvidence)
    const status = wrapper.get('[data-testid="run-lineage-run-status"]').text()
    expect(status).toContain(message.runStatus)
    expect(status).toContain((locale === 'zh-CN' ? zh : en).jobs.status.COMMIT_OUTCOME_UNKNOWN)
    expect(panel().findAll('tbody tr')).toHaveLength(1)
  })

  it('keeps the count and shows no truncation hint when the payload is complete', async () => {
    api.lineage.mockResolvedValue(derived({ truncated: false }))
    await render(locale)
    expect(wrapper.find('[data-testid="run-lineage-truncated"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="run-lineage-not-committed"]').exists()).toBe(true)
  })
})

describe('payload and identity robustness', () => {
  it.each([
    ['missing payload', null],
    ['non-object payload', 'STATIC_DERIVED'],
    ['array payload', []],
    ['unknown state', derived({ state: 'SOMETHING_ELSE' })],
    ['missing records', derived({ records: null })],
    ['non-array records', derived({ records: { 0: edge() } })],
    ['non-object record', derived({ records: ['edge'] })],
    ['non-string field', derived({ records: [edge({ fromField: { name: 'amount' } })] })],
    ['empty node id', derived({ records: [edge({ toNode: '' })] })],
    ['oversized node id', derived({ records: [edge({ toNode: 'n'.repeat(129) })] })],
    ['records shorter than the declared total', derived({ records: [], total: 5 })]
  ])('degrades %s to the unavailable hint instead of a partial table', async (_label, payload) => {
    api.lineage.mockResolvedValue(payload)
    await render('en-US')
    expect(wrapper.get('[data-testid="run-lineage-unavailable"]').text()).toBe(en.jobs.lineage.unavailable)
    expect(panel().find('table').exists()).toBe(false)
    expect(wrapper.find('[data-testid="run-lineage-error"]').exists()).toBe(false)
  })

  it('falls back to the raw edge kind when no label is translated', async () => {
    api.lineage.mockResolvedValue(derived({ records: [edge({ edgeKind: 'LOOKUP_PROJECTION' })] }))
    await render('en-US')
    expect(panel().get('tbody tr').text()).toContain('LOOKUP_PROJECTION')
  })

  it('omits the run status label when the payload does not carry one', async () => {
    api.lineage.mockResolvedValue(derived({ runStatus: null }))
    await render('en-US')
    expect(wrapper.find('[data-testid="run-lineage-run-status"]').exists()).toBe(false)
  })

  it('does not request lineage without a usable run identity', async () => {
    await render('zh-CN', { run: null })
    expect(api.lineage).not.toHaveBeenCalled()
    expect(wrapper.get('[data-testid="run-lineage-unavailable"]').text()).toBe(zh.jobs.lineage.unavailable)
    await wrapper.setProps({ run: { id: '' } })
    await flushPromises()
    expect(api.lineage).not.toHaveBeenCalled()
  })

  it('updates the same run on status and generation changes and ignores a late starting response', async () => {
    let release
    api.lineage.mockReturnValueOnce(new Promise(resolve => { release = resolve }))
      .mockResolvedValueOnce(derived({ runStatus: 'RUNNING' }))
      .mockResolvedValueOnce(derived({ executionGeneration: 2, runStatus: 'SUCCEEDED' }))
    await render('en-US', { run: run({ status: 'STARTING' }) })
    await wrapper.setProps({ run: run({ status: 'RUNNING' }) })
    await flushPromises()
    expect(panel().text()).toContain(en.jobs.status.RUNNING)
    await wrapper.setProps({ run: run({ executionGeneration: 2 }) })
    await wrapper.setProps({ run: run({ executionGeneration: 2, steps: [] }) })
    release(derived({ runStatus: 'STARTING' }))
    await flushPromises()
    expect(api.lineage).toHaveBeenCalledTimes(3)
    expect(panel().text()).toContain(en.jobs.status.SUCCEEDED)
    expect(panel().text()).not.toContain(en.jobs.status.STARTING)
  })

  it.each([{ executionGeneration: 0 }, { runId: 'different-run' }])('does not attribute another attempt to the current run %j', async mismatch => {
    api.lineage.mockResolvedValue(derived(mismatch))
    await render('en-US')
    expect(panel().find('table').exists()).toBe(false)
    expect(panel().text()).toContain(en.jobs.lineage.unavailable)
  })

  it('reloads once for a new run identity and keeps the panel read-only', async () => {
    api.lineage.mockResolvedValue(derived())
    await render('zh-CN')
    expect(api.lineage).toHaveBeenCalledTimes(1)
    await wrapper.setProps({ run: run({ id: '0d161abc-6641-452f-9f7b-fc62ed84ee40' }) })
    await flushPromises()
    expect(api.lineage).toHaveBeenCalledTimes(2)
    expect(api.lineage.mock.calls[1]).toEqual(['0d161abc-6641-452f-9f7b-fc62ed84ee40', expectedParams])
    await wrapper.setProps({ run: run() })
    await flushPromises()
    expect(api.lineage).toHaveBeenCalledTimes(3)
    expect(panel().findAll('input, select, textarea, form').length).toBe(0)
  })

  it('shows the loading state while the read is pending and exposes a labelled refresh button', async () => {
    let resolve
    api.lineage.mockReturnValue(new Promise(yes => { resolve = yes }))
    await render('en-US')
    expect(wrapper.get('[data-testid="run-lineage-loading"]').attributes('role')).toBe('status')
    expect(wrapper.get('[data-testid="run-lineage-loading"]').text()).toBe(en.jobs.lineage.loading)
    const button = wrapper.get('[data-testid="run-lineage-refresh"]')
    expect(button.attributes('type')).toBe('button')
    expect(button.text()).toBe(en.jobs.lineage.refresh)
    expect(button.element.disabled).toBe(true)
    resolve(derived())
    await flushPromises()
    expect(wrapper.find('[data-testid="run-lineage-loading"]').exists()).toBe(false)
    expect(button.element.disabled).toBe(false)
    api.lineage.mockResolvedValue(derived())
    await button.trigger('click')
    await flushPromises()
    expect(api.lineage).toHaveBeenCalledTimes(2)
  })
})

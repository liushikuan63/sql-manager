import { afterEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import RunEvidencePanel from './RunEvidencePanel.vue'
import zh from '@/i18n/locales/zh-CN'
import en from '@/i18n/locales/en-US'

const api = vi.hoisted(() => ({ read: vi.fn(), observe: vi.fn(), getReport: vi.fn(), reconcile: vi.fn() }))
vi.mock('@/api/etl', () => ({
  getEtlRunEvidence: api.read,
  observeEtlRunEvidence: api.observe,
  getEtlRunReconciliation: api.getReport,
  triggerEtlRunReconciliation: api.reconcile
}))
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
  api.getReport.mockReset()
  api.reconcile.mockReset()
})

describe.each(['zh-CN', 'en-US'])('target evidence panel (%s)', locale => {
  const message = locale === 'zh-CN' ? zh.jobs.evidence : en.jobs.evidence

  const labels = locale === 'zh-CN' ? zh.dfFacts : en.dfFacts
  const first = { nodeId: 'jdbc_sink_1', commitOrder: 1, status: 'COMMITTED', targetState: 'COMMITTED', readRows: 2, batchedRows: 2 }
  const second = { ...first, nodeId: 'sink_1', commitOrder: 2, readRows: 1, batchedRows: 1 }
  const dag = { ...run, executionGeneration: 2, snapshotHash: 'a'.repeat(64), sinkReceipts: [first, second] }

  it('shows separate sink receipts, not a single-table observation or a match, on reload and manual reconciliation', async () => {
    const report = {
      runId: run.id, executionGeneration: 2, snapshotHash: dag.snapshotHash, status: 'INCOMPLETE',
      sourceCount: null, targetCount: 3, rejectCount: null, matched: false,
      detail: { mode: 'COUNTER_BASED', factsVersion: 2, counterApplicable: false, coverageMode: 'COUNTERS_ONLY', inconclusiveReason: 'MULTI_ENDPOINT' }
    }
    api.getReport.mockResolvedValue(report)
    api.reconcile.mockResolvedValue(report)
    render(locale, { run: dag })
    await flushPromises()
    const table = wrapper.get('[data-testid="sink-receipts"]')
    expect(table.attributes('tabindex')).toBe('0')
    expect(table.findAll('tbody tr').map(tr => tr.findAll('th,td').map(cell => cell.text()))).toEqual([
      ['1', 'jdbc_sink_1', labels.committed, '2', '2'], ['2', 'sink_1', labels.committed, '1', '1']
    ])
    expect(wrapper.find('[data-testid="recheck-evidence"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="evidence-empty"]').exists()).toBe(false)
    const summary = () => wrapper.get('.reconcile-summary').text()
    expect(summary()).toContain(labels.multiEndpoint)
    expect(summary()).toContain(`${labels.committedRows}: 3`)
    expect(summary()).not.toContain(labels.exactDiffCount)
    expect(summary()).not.toContain(labels.counterGap)
    const before = summary()
    await wrapper.get('[data-testid="trigger-reconciliation"]').trigger('click')
    await flushPromises()
    expect(api.reconcile).toHaveBeenCalledWith(run.id)
    expect(summary()).toBe(before)
    expect(api.read).not.toHaveBeenCalled()
    expect(api.observe).not.toHaveBeenCalled()
  })

  it('keeps the old multi-endpoint error recognizable without conflating it with a failed run or swallowing other errors', async () => {
    api.getReport.mockResolvedValueOnce({ status: 'ERROR', detail: { error: 'RECONCILE_SNAPSHOT_ERROR: ETL_RECONCILE_MULTI_ENDPOINT_UNSUPPORTED' } })
    render(locale, { run: { ...dag, sinkReceipts: [first] } })
    await flushPromises()
    expect(wrapper.text()).toContain(labels.legacyMultiEndpoint)
    expect(wrapper.text()).not.toContain('LEGACY_UNKNOWN')
    expect(wrapper.text()).not.toContain('MATCHED')
    expect(api.reconcile).not.toHaveBeenCalled()
    api.getReport.mockResolvedValueOnce({ status: 'ERROR', detail: { error: 'RECONCILE_SNAPSHOT_ERROR: private detail' } })
    await wrapper.setProps({ run: { ...dag, id: 'other' } })
    await flushPromises()
    expect(wrapper.text()).toContain('ERROR')
    expect(wrapper.text()).not.toContain('private detail')
    expect(wrapper.text()).not.toContain(labels.legacyMultiEndpoint)
  })

  it('keeps commit-only, absent and rolled-back sink counters distinct, and never offers recovery for a partial commit', async () => {
    api.getReport.mockResolvedValue(null)
    render(locale, { run: { ...dag, status: 'PARTIALLY_COMMITTED', sinkReceipts: [
      { ...first, readRows: null, batchedRows: null },
      { ...second, status: 'FAILED', targetState: 'ROLLED_BACK', batchedRows: 914 },
      { ...second, nodeId: 'sink_2', commitOrder: 3, status: 'UNKNOWN', targetState: 'UNKNOWN', readRows: null, batchedRows: null }
    ] } })
    await flushPromises()
    const rows = wrapper.findAll('[data-testid="sink-receipts"] tbody tr')
    expect(rows).toHaveLength(3)
    expect(rows[0].text()).toContain(labels.committed)
    expect(rows[0].text()).toContain(labels.unknown)
    expect(rows[1].text()).toContain(labels.rolledBack)
    expect(rows[1].text()).not.toContain('914')
    expect(rows[2].text()).toContain(labels.unknown)
    expect(wrapper.find('button').exists()).toBe(false)
    expect(api.read).not.toHaveBeenCalled()
  })

  it('preserves a proven zero, rejects duplicates and resets when switching back to a linear run', async () => {
    api.getReport.mockResolvedValue(null)
    api.read.mockResolvedValue(payload([row()]))
    render(locale, { run: { ...dag, sinkReceipts: [{ ...first, readRows: 0, batchedRows: 0 }] } })
    await flushPromises()
    expect(wrapper.get('[data-testid="sink-receipts"] tbody tr td:last-child').text()).toBe('0')
    await wrapper.setProps({ run: { ...dag, sinkReceipts: [first, { ...second, nodeId: first.nodeId }] } })
    expect(wrapper.text()).toContain(labels.invalidReceipts)
    expect(wrapper.find('[data-testid="sink-receipts"]').exists()).toBe(false)
    expect(api.read).not.toHaveBeenCalled()
    await wrapper.setProps({ run: { ...dag, sinkReceipts: undefined } })
    await flushPromises()
    expect(api.read).toHaveBeenCalledTimes(1)
    expect(wrapper.text()).toContain(message.phases.BASELINE)
    expect(wrapper.text()).not.toContain(labels.invalidReceipts)
  })

  it('distinguishes an old checksum flag from exact differences and unknown historical counters', async () => {
    api.read.mockRejectedValue({ response: { status: 404 } })
    api.getReport.mockResolvedValueOnce({
      status: 'MISMATCH', sourceCount: 100, targetCount: 100, rejectCount: 0, diffCount: 1,
      detail: { mode: 'JDBC_TABLE_CHECKSUM', coverageMode: 'FULL', scanComplete: true, checksumMatched: false }
    })
    render(locale)
    await flushPromises()
    const labels = locale === 'zh-CN' ? zh.dfFacts : en.dfFacts
    const text = () => wrapper.get('[data-testid="run-reconciliation-panel"]').text()
    expect(text()).toContain(`${labels.rowCountDelta}: 0`)
    expect(text()).toContain(labels.checksumMismatch)
    expect(text()).toContain(`${labels.exactDiffCount}: ${labels.unknown}`)
    expect(text()).not.toContain(`${message.diffRows}: 1`)
    api.reconcile.mockResolvedValue({
      status: 'INCOMPLETE', sourceCount: 0, targetCount: 0, rejectCount: 0, diffCount: 0,
      detail: { mode: 'COUNTER_BASED', metricsPresent: false }
    })
    await wrapper.get('[data-testid="trigger-reconciliation"]').trigger('click')
    await flushPromises()
    expect(text()).toContain(`${message.sourceRows}: ${labels.unknown}`)
    expect(text()).toContain(`${message.rejectRows}: ${labels.unknown}`)
    expect(text()).not.toContain(`${message.sourceRows}: 0`)
  })

  it('renders the same measured zero and exact counts on POST and reopening GET, not sample totals', async () => {
    const labels = locale === 'zh-CN' ? zh.dfFacts : en.dfFacts
    const measured = {
      status: 'MISMATCH', sourceCount: 100, targetCount: 100, rejectCount: 0,
      diffCountKind: 'EXACT_ROWS', rowCountDelta: 0, exactDiffCount: 20,
      detail: { mode: 'STANDALONE_DUAL_TABLE', coverageMode: 'FULL', scanComplete: true }
    }
    api.read.mockResolvedValue(payload([]))
    api.getReport.mockResolvedValueOnce(null).mockResolvedValueOnce(measured)
    api.reconcile.mockResolvedValueOnce(measured)
    render(locale)
    await flushPromises()
    await wrapper.get('[data-testid="trigger-reconciliation"]').trigger('click')
    await flushPromises()
    const summary = () => wrapper.get('.reconcile-summary').text()
    const first = summary()
    expect(first).toContain(`${labels.exactDiffCount}: 20`)
    expect(first).toContain(`${message.rejectRows}: 0`)
    await wrapper.setProps({ active: false })
    await wrapper.setProps({ active: true })
    await flushPromises()
    expect(summary()).toBe(first)
    api.reconcile.mockResolvedValueOnce({
      ...measured, sampleDiffCount: 2, diffCountKind: 'SAMPLED_ROWS',
      detail: { ...measured.detail, coverageMode: 'BOUNDED_SAMPLE', scanComplete: false }
    })
    await wrapper.get('[data-testid="trigger-reconciliation"]').trigger('click')
    await flushPromises()
    expect(summary()).toContain(`${labels.sampleDiffCount}: 2`)
    expect(summary()).toContain(`${labels.exactDiffCount}: ${labels.unknown}`)
  })

  it.each(['SUCCEEDED', 'FAILED', 'CANCELLED'])('allows manual reconciliation for %s', async status => {
    api.read.mockResolvedValue(payload([]))
    api.getReport.mockResolvedValue(null)
    api.reconcile.mockResolvedValue({ runId: run.id, status: 'INCOMPLETE', sourceCount: 232 })
    render(locale, { run: { ...run, status } })
    await flushPromises()
    await wrapper.get('[data-testid="trigger-reconciliation"]').trigger('click')
    await flushPromises()
    expect(api.reconcile).toHaveBeenCalledTimes(1)
    expect(api.reconcile).toHaveBeenCalledWith(run.id)
    expect(wrapper.get('.reconcile-summary').text()).toContain(`${message.sourceRows}: 232`)
    expect(api.observe).not.toHaveBeenCalled()
  })

  it.each(['RUNNING', 'COMMITTING'])('blocks premature rechecks for %s', async status => {
    api.read.mockResolvedValue(payload([]))
    render(locale, { run: { ...run, status } })
    await flushPromises()
    expect(wrapper.find('[data-testid="recheck-evidence"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="trigger-reconciliation"]').exists()).toBe(false)
    expect(api.observe).not.toHaveBeenCalled()
  })

  it('keeps RECHECK but not reconciliation for an unknown commit', async () => {
    const status = 'COMMIT_OUTCOME_UNKNOWN'
    api.read.mockResolvedValue(payload([]))
    api.observe.mockResolvedValue({ phase: 'RECHECK' })
    render(locale, { run: { ...run, status } })
    await flushPromises()
    expect(wrapper.find('[data-testid="trigger-reconciliation"]').exists()).toBe(false)
    await wrapper.get('[data-testid="recheck-evidence"]').trigger('click')
    await flushPromises()
    expect(api.observe).toHaveBeenCalledWith(run.id, expect.stringMatching(/^evidence-/))
    expect(api.reconcile).not.toHaveBeenCalled()
  })

  it.each(['QUEUED', 'STARTING', 'RUNNING', 'COMMITTING', 'CANCEL_REQUESTED', 'COMMIT_OUTCOME_UNKNOWN',
    'PARTIALLY_COMMITTED', 'UNKNOWN', undefined])('rejects a stale reconciliation handler after a change to %s', async status => {
    api.read.mockResolvedValue(payload([]))
    api.getReport.mockResolvedValue(null)
    render(locale)
    await flushPromises()
    const trigger = wrapper.vm.$.setupState.triggerReconcile
    await wrapper.setProps({ run: { ...run, status } })
    await flushPromises()
    await trigger()
    expect(api.reconcile).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="trigger-reconciliation"]').exists()).toBe(false)
  })

  it('drops a late GET when the status changes for the same id and generation', async () => {
    let finish
    api.read.mockResolvedValue(payload([]))
    api.getReport.mockReturnValueOnce(new Promise(resolve => { finish = resolve }))
      .mockResolvedValueOnce({ runId: run.id, executionGeneration: 2, status: 'INCOMPLETE', sourceCount: 123 })
    const current = { ...run, executionGeneration: 2 }
    render(locale, { run: { ...current, status: 'COMMIT_OUTCOME_UNKNOWN' } })
    await flushPromises()
    await wrapper.setProps({ run: current })
    await flushPromises()
    expect(api.getReport.mock.calls[0][1].signal.aborted).toBe(true)
    finish({ runId: run.id, executionGeneration: 2, status: 'MISMATCH', sourceCount: 8345 })
    await flushPromises()
    expect(wrapper.get('.reconcile-summary').text()).toContain(`${message.sourceRows}: 123`)
    expect(wrapper.text()).not.toContain('8345')
  })

  it.each(['success', 'conflict'])('drops a late POST %s after the same run loses its final status', async result => {
    let finish
    api.read.mockResolvedValue(payload([]))
    api.getReport.mockResolvedValueOnce({ runId: run.id, status: 'INCOMPLETE', sourceCount: 123 }).mockResolvedValueOnce(null)
    api.reconcile.mockReturnValueOnce(new Promise((resolve, reject) => {
      finish = () => result === 'success' ? resolve({ runId: run.id, status: 'MISMATCH', sourceCount: 8345 })
        : reject({ response: { status: 409 } })
    }))
    render(locale)
    await flushPromises()
    expect(wrapper.get('.reconcile-summary').text()).toContain(`${message.sourceRows}: 123`)
    await wrapper.get('[data-testid="trigger-reconciliation"]').trigger('click')
    expect(api.reconcile).toHaveBeenCalledTimes(1)
    await wrapper.setProps({ run: { ...run, status: 'COMMIT_OUTCOME_UNKNOWN' } })
    await flushPromises()
    finish()
    await flushPromises()
    const panel = wrapper.get('[data-testid="run-reconciliation-panel"]')
    expect(panel.text()).toContain(message.reconciliationEmpty)
    expect(panel.find('.reconcile-summary').exists()).toBe(false)
    expect(panel.find('[role="alert"]').exists()).toBe(false)
    expect(wrapper.get('[data-testid="recheck-evidence"]').element.disabled).toBe(false)
  })

  it('still shows a stored same-generation report without offering an active scan', async () => {
    api.read.mockResolvedValue(payload([]))
    api.getReport.mockResolvedValue({ runId: run.id, executionGeneration: 2, status: 'INCOMPLETE', sourceCount: 234 })
    render(locale, { run: { ...run, executionGeneration: 2, status: 'PARTIALLY_COMMITTED' } })
    await flushPromises()
    expect(wrapper.get('.reconcile-summary').text()).toContain(`${message.sourceRows}: 234`)
    expect(wrapper.find('[data-testid="trigger-reconciliation"]').exists()).toBe(false)
    expect(api.reconcile).not.toHaveBeenCalled()
  })

  it.each([
    { executionGeneration: 1 }, { snapshotHash: 'b'.repeat(64) },
    { detail: { executionGeneration: 1 } }, { detail: { snapshotHash: 'b'.repeat(64) } }
  ])('rejects a mismatched GET and POST identity: %o', async stale => {
    const current = { ...run, executionGeneration: 2, snapshotHash: 'a'.repeat(64) }
    const old = { runId: run.id, executionGeneration: 2, snapshotHash: current.snapshotHash, ...stale, status: 'MISMATCH', sourceCount: 8345 }
    api.read.mockResolvedValue(payload([]))
    api.getReport.mockResolvedValue(old)
    api.reconcile.mockResolvedValue(old)
    render(locale, { run: current })
    await flushPromises()
    expect(api.getReport).toHaveBeenCalledTimes(1)
    expect(wrapper.find('.reconcile-summary').exists()).toBe(false)
    await wrapper.get('[data-testid="trigger-reconciliation"]').trigger('click')
    await flushPromises()
    expect(api.reconcile).toHaveBeenCalledTimes(1)
    expect(wrapper.find('.reconcile-summary').exists()).toBe(false)
  })

  it('shows a current reconciliation conflict without retrying or rechecking', async () => {
    api.read.mockResolvedValue(payload([]))
    api.reconcile.mockRejectedValue({ response: { status: 409, data: { code: 'ETL_RECONCILE_CONFLICT' } } })
    render(locale)
    await flushPromises()
    await wrapper.get('[data-testid="trigger-reconciliation"]').trigger('click')
    await flushPromises()
    expect(wrapper.get('[data-testid="run-reconciliation-panel"] [role="alert"]').text()).toContain(message.errors.conflict)
    expect(api.reconcile).toHaveBeenCalledTimes(1)
    expect(api.observe).not.toHaveBeenCalled()
  })

  it('ignores an old generation response even when the run id is reused', async () => {
    let finish
    api.read.mockResolvedValue(payload([]))
    api.getReport.mockResolvedValue(null)
    api.reconcile.mockReturnValue(new Promise(resolve => { finish = resolve }))
    render(locale, { run: { ...run, executionGeneration: 1 } })
    await flushPromises()
    await wrapper.get('[data-testid="trigger-reconciliation"]').trigger('click')
    await wrapper.setProps({ run: { ...run, executionGeneration: 2 } })
    await flushPromises()
    finish({ status: 'MISMATCH', sourceCount: 8345 })
    await flushPromises()
    expect(wrapper.text()).not.toContain('8345')
    expect(api.getReport).toHaveBeenCalledTimes(2)
  })

  it('keeps a forbidden report distinct from an empty one and accepts unwrapped evidence', async () => {
    api.read.mockResolvedValue(payload([row()]).data)
    api.getReport.mockRejectedValueOnce({ response: { status: 403 } })
    render(locale)
    await flushPromises()
    expect(wrapper.text()).toContain(message.phases.BASELINE)
    const panel = wrapper.get('[data-testid="run-reconciliation-panel"]')
    expect(panel.get('[role="alert"]').text()).toContain(message.errors.forbidden)
    expect(panel.text()).not.toContain(message.reconciliationEmpty)
    expect(api.reconcile).not.toHaveBeenCalled()
  })

  it('distinguishes a measured zero from missing writes and a non-applicable counter gap', async () => {
    const labels = locale === 'zh-CN' ? zh.dfFacts : en.dfFacts
    api.read.mockResolvedValue(payload([]))
    api.getReport.mockResolvedValueOnce({
      status: 'INCOMPLETE', sourceCount: 0, rejectCount: 0, diffCountKind: 'UNKNOWN',
      detail: { mode: 'COUNTER_BASED', metricsPresent: false, factsVersion: 2, counterApplicable: true }
    })
    render(locale)
    await flushPromises()
    const text = () => wrapper.get('.reconcile-summary').text()
    expect(text()).toContain(`${message.sourceRows}: 0`)
    expect(text()).toContain(`${message.rejectRows}: 0`)
    expect(text()).toContain(`${message.targetRows}: ${labels.unknown}`)
    expect(text()).toContain(labels.incompleteCounters)
    api.reconcile.mockResolvedValueOnce({
      status: 'INCOMPLETE', sourceCount: 7, targetCount: 5, rejectCount: 0, diffCountKind: 'UNKNOWN',
      detail: { mode: 'COUNTER_BASED', metricsPresent: true, factsVersion: 2, counterApplicable: false }
    })
    await wrapper.get('[data-testid="trigger-reconciliation"]').trigger('click')
    await flushPromises()
    expect(text()).toContain(labels.counterNotApplicable)
    expect(text()).toContain(`${labels.counterGap}: ${labels.unknown}`)
    expect(text()).not.toContain(labels.incompleteCounters)
  })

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

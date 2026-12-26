<template>
  <section class="run-evidence" data-testid="run-evidence"
           :aria-label="t(hasSinks ? 'dfFacts.sinkReceipts' : 'jobs.evidence.title')" :aria-busy="loading || checking || reconciling">
    <header class="evidence-heading">
      <h3>{{ t(hasSinks ? 'dfFacts.sinkReceipts' : 'jobs.evidence.title') }}</h3>
      <button v-if="canRecheck" type="button" class="evidence-recheck-btn" data-testid="recheck-evidence"
              :disabled="loading || checking || reconciling" @click="recheck">{{ t('jobs.evidence.recheck') }}</button>
    </header>
    <template v-if="hasSinks">
      <p class="field-hint">{{ t('dfFacts.receiptHint') }}</p>
      <div v-if="receipts.length" class="evidence-scroll sink-receipts" data-testid="sink-receipts"
           role="region" :aria-label="t('dfFacts.sinkReceipts')" tabindex="0">
        <table :aria-label="t('dfFacts.sinkReceipts')">
          <thead><tr>
            <th scope="col">{{ t('dfFacts.sinkOrder') }}</th>
            <th scope="col">{{ t('jobs.workspace.node') }}</th>
            <th scope="col">{{ t('jobs.workspace.targetState') }}</th>
            <th scope="col" class="numeric">{{ t('dfFacts.sinkInput') }}</th>
            <th scope="col" class="numeric">{{ t('dfFacts.committedRows') }}</th>
          </tr></thead>
          <tbody><tr v-for="row in receipts" :key="row.nodeId">
            <td>{{ row.order }}</td>
            <th scope="row"><code>{{ row.nodeId }}</code></th>
            <td>{{ t(row.label) }}</td>
            <td class="numeric">{{ count(row.readRows) }}</td>
            <td class="numeric">{{ count(row.committedRows) }}</td>
          </tr></tbody>
        </table>
      </div>
      <p v-else role="alert" class="inline-error">{{ t('dfFacts.invalidReceipts') }}</p>
    </template>
    <p v-else-if="loading || checking" role="status" class="field-hint">{{ t('jobs.evidence.loading') }}</p>
    <p v-else-if="observation.state === 'unavailable'" role="status" class="field-hint">{{ t('jobs.evidence.unavailable') }}</p>
    <p v-else-if="observation.state === 'empty'" class="field-hint" data-testid="evidence-empty">{{ t('jobs.evidence.empty') }}</p>
    <p v-else class="field-hint">{{ t('jobs.evidence.hint') }}</p>
    <p v-if="recheckMessage" role="status" class="field-hint" data-testid="evidence-recheck-message">{{ t('jobs.evidence.recheckDone') }}</p>
    <p v-if="actionError" role="alert" class="inline-error" data-testid="evidence-action-error">{{ actionError }}</p>
    <div v-if="observation.state === 'available' && observation.rows.length" class="evidence-scroll"
         role="region" :aria-label="t('jobs.evidence.title')" tabindex="0">
      <table :aria-label="t('jobs.evidence.title')">
        <thead><tr>
          <th scope="col">{{ t('jobs.evidence.phase') }}</th>
          <th scope="col">{{ t('jobs.evidence.verdict') }}</th>
          <th scope="col" class="numeric">{{ t('jobs.evidence.count') }}</th>
          <th scope="col">{{ t('jobs.evidence.digest') }}</th>
          <th scope="col">{{ t('jobs.evidence.sampledAt') }}</th>
        </tr></thead>
        <tbody>
          <tr v-for="(row, index) in observation.rows" :key="index">
            <td>{{ t(`jobs.evidence.phases.${row.phase}`) }}</td>
            <td>{{ t(`jobs.evidence.verdicts.${row.verdictClass}`) }}</td>
            <td class="numeric">{{ row.count === null ? '—' : row.count }}</td>
            <td><code v-if="row.pkDigest">{{ row.pkDigest.slice(0, 12) }}</code><span v-else>—</span></td>
            <td>{{ row.sampledAt || '—' }}</td>
          </tr>
        </tbody>
      </table>
    </div>
    <div class="reconcile-block" data-testid="run-reconciliation-panel">
      <div class="reconcile-header">
        <h4>{{ t('jobs.evidence.reconciliationTitle') }}</h4>
        <button v-if="canReconcile" type="button" class="evidence-recheck-btn" data-testid="trigger-reconciliation"
                :disabled="checking || reconciling" @click="triggerReconcile">{{ t('jobs.evidence.reconcileNow') }}</button>
      </div>
      <p v-if="reconciling" role="status" class="field-hint">{{ t('dfFacts.loading') }}</p>
      <p v-else-if="reconcileError" role="alert" class="inline-error">{{ reconcileError }}</p>
      <p v-else-if="!reconciliation" class="field-hint">{{ t('jobs.evidence.reconciliationEmpty') }}</p>
      <div v-else-if="legacyMultiEndpoint" class="reconcile-summary" role="status">
        {{ t('dfFacts.legacyMultiEndpoint') }}
      </div>
      <div v-else-if="multiEndpoint" class="reconcile-summary">
        <span class="reconcile-note">{{ t('dfFacts.multiEndpoint') }}</span>
        <span>{{ t('dfFacts.committedRows') }}: <strong>{{ count(report.target) }}</strong></span>
      </div>
      <div v-else class="reconcile-summary">
        <span>{{ t('common.status') }}: <strong>{{ reconciliation.status }}</strong></span>
        <span data-testid="reconciliation-coverage">{{ t('jobs.evidence.coverageMode') }}: <strong>{{ reconciliation.detail?.coverageMode || 'LEGACY_UNKNOWN' }}</strong></span>
        <span>{{ t('jobs.evidence.sourceRows') }}: <strong>{{ count(report.source) }}</strong></span>
        <span>{{ t('jobs.evidence.targetRows') }}: <strong>{{ count(report.target) }}</strong></span>
        <span>{{ t('jobs.evidence.rejectRows') }}: <strong>{{ count(report.rejected) }}</strong></span>
        <template v-if="report.counters">
          <span>{{ t('dfFacts.counterGap') }}: <strong>{{ count(report.gap) }}</strong></span>
          <span v-if="reconciliation.detail?.counterApplicable === false" class="reconcile-note">{{ t('dfFacts.counterNotApplicable') }}</span>
          <span v-else-if="reconciliation.detail?.metricsPresent !== true" class="reconcile-note">{{ t('dfFacts.incompleteCounters') }}</span>
          <span v-if="report.rejected > 0" class="reconcile-note">{{ t('dfFacts.runOnly') }}</span>
        </template>
        <template v-else>
          <span>{{ t('dfFacts.rowCountDelta') }}: <strong>{{ count(report.delta) }}</strong></span>
          <span v-if="reconciliation.detail?.schemaCompatible === false" class="inline-error">{{ t('dfFacts.schemaMismatch') }}</span>
          <span>{{ t('dfFacts.checksum') }}: <strong>{{ t(report.checksumLabel) }}</strong></span>
          <span>{{ t('dfFacts.exactDiffCount') }}: <strong>{{ count(report.exact) }}</strong></span>
          <span v-if="report.sample != null">{{ t('dfFacts.sampleDiffCount') }}: <strong>{{ count(report.sample) }}</strong></span>
        </template>
      </div>
    </div>
  </section>
</template>

<script setup>
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { getEtlRunEvidence, observeEtlRunEvidence, getEtlRunReconciliation, triggerEtlRunReconciliation } from '@/api/etl'
import { evidenceErrorMessage, idempotentEvidenceKey, readEvidenceObservation, readSinkReceipts } from './runEvidence'

const props = defineProps({ run: { type: Object, required: true }, active: { type: Boolean, default: false } })
const { t } = useI18n()
const observation = shallowRef({ state: 'empty' })
const loading = ref(false)
const checking = ref(false)
const recheckMessage = ref(false)
const actionError = ref('')
const reconciliation = ref(null)
const reconciling = ref(false)
const reconcileError = ref('')
const hasSinks = computed(() => props.run?.sinkReceipts !== undefined)
const receipts = computed(() => readSinkReceipts(props.run?.sinkReceipts))
const legacyMultiEndpoint = computed(() => hasSinks.value && reconciliation.value?.status === 'ERROR'
  && reconciliation.value.detail?.error === 'RECONCILE_SNAPSHOT_ERROR: ETL_RECONCILE_MULTI_ENDPOINT_UNSUPPORTED')
const multiEndpoint = computed(() => reconciliation.value?.status === 'INCOMPLETE'
  && reconciliation.value.detail?.inconclusiveReason === 'MULTI_ENDPOINT'
  && reconciliation.value.detail.counterApplicable === false)
const measured = value => Number.isSafeInteger(value) && value >= 0
const count = value => measured(value) ? value : t('dfFacts.unknown')
// A legacy diffCount can be just a mismatch flag. Only typed row-by-row results are counts.
const report = computed(() => {
  const result = reconciliation.value || {}
  const detail = result.detail || {}
  const counters = detail.mode === 'COUNTER_BASED'
  const legacy = !result.diffCountKind && detail.factsVersion !== 2
  const oldFallback = legacy && counters && detail.metricsPresent !== true
  const source = oldFallback && result.sourceCount === 0 ? null : result.sourceCount
  const target = oldFallback && result.targetCount === 0 ? null : result.targetCount
  const rejected = legacy && (!counters || oldFallback) && result.rejectCount === 0 ? null : result.rejectCount
  const full = detail.coverageMode === 'FULL' && detail.scanComplete === true
  const sampled = detail.coverageMode === 'BOUNDED_SAMPLE' && detail.scanComplete === false
  const checked = full || (sampled && detail.mode === 'STANDALONE_DUAL_TABLE')
  const checksum = checked ? result.checksumMatched ?? detail.checksumMatched : null
  const delta = result.rowCountDelta ?? (legacy && detail.mode === 'JDBC_TABLE_CHECKSUM' && measured(source) && measured(target)
    ? Math.abs(source - target) : null)
  return {
    counters, source, target, rejected, delta,
    gap: detail.counterApplicable === true && detail.metricsPresent === true ? result.counterGap : null,
    exact: full && result.diffCountKind === 'EXACT_ROWS' ? result.exactDiffCount : null,
    sample: sampled && result.diffCountKind === 'SAMPLED_ROWS' ? result.sampleDiffCount : null,
    checksumLabel: checksum === true ? 'dfFacts.checksumMatch' : checksum === false ? 'dfFacts.checksumMismatch' : 'dfFacts.unknown'
  }
})
const canRecheck = computed(() => !hasSinks.value && ['COMMIT_OUTCOME_UNKNOWN', 'SUCCEEDED', 'FAILED', 'CANCELLED'].includes(props.run?.status))
// An observation is safe during an unresolved commit; a new reconciliation scan is not.
const canReconcile = computed(() => ['SUCCEEDED', 'FAILED', 'CANCELLED'].includes(props.run?.status))
let disposed = false
let seq = 0
let controller = null

function reset() {
  ++seq
  controller?.abort()
  controller = null
  loading.value = false
  checking.value = false
  recheckMessage.value = false
  actionError.value = ''
  reconciliation.value = null
  reconciling.value = false
  reconcileError.value = ''
  observation.value = { state: 'empty' }
}

function acceptReport(result, runId) {
  if (result?.runId != null && result.runId !== runId) return null
  // Legacy reports can omit identity fields. Never accept conflicting known values.
  for (const field of ['executionGeneration', 'snapshotHash']) {
    const known = [props.run?.[field], result?.[field], result?.detail?.[field]].filter(value => value != null)
    if (new Set(known).size > 1) return null
  }
  return result || null
}

async function loadReconciliation(runId, current) {
  reconciling.value = true
  reconcileError.value = ''
  try {
    const res = await getEtlRunReconciliation(runId, { signal: controller?.signal })
    if (disposed || current !== seq || props.run?.id !== runId) return
    reconciliation.value = acceptReport(res, runId)
  } catch (error) {
    if (disposed || current !== seq) return
    if (error?.name === 'CanceledError' || error?.code === 'ERR_CANCELED') return
    reconciliation.value = null
    if ((error?.response?.status ?? error?.code) !== 404) reconcileError.value = evidenceErrorMessage(error, t)
  } finally {
    if (!disposed && current === seq) reconciling.value = false
  }
}

async function triggerReconcile() {
  if (disposed || !props.active || !canReconcile.value || checking.value || reconciling.value || !props.run?.id) return
  const current = seq
  const runId = props.run.id
  reconciling.value = true
  reconcileError.value = ''
  try {
    const res = await triggerEtlRunReconciliation(runId)
    if (!disposed && current === seq && props.run?.id === runId) reconciliation.value = acceptReport(res, runId)
  } catch (error) {
    if (!disposed && current === seq) reconcileError.value = evidenceErrorMessage(error, t)
  } finally {
    if (!disposed && current === seq) reconciling.value = false
  }
}

async function load() {
  if (disposed || !props.active || !props.run?.id) return
  const runId = props.run.id
  const current = ++seq
  controller?.abort()
  controller = new AbortController()
  loading.value = true
  // Report retrieval is independent of optional target observations (often 404 on file runs).
  loadReconciliation(runId, current)
  try {
    // BASELINE and RECHECK observe a single table, not the graph's independent transactions.
    if (hasSinks.value) return
    const result = await getEtlRunEvidence(runId, { signal: controller.signal })
    if (disposed || current !== seq || props.run?.id !== runId) return
    // request() unwraps Result.data; older consumers of the evidence parser pass the envelope.
    observation.value = readEvidenceObservation(Array.isArray(result?.rows) ? { data: result } : result)
  } catch (error) {
    if (disposed || current !== seq) return
    if (error?.name === 'CanceledError' || error?.code === 'ERR_CANCELED') return
    const status = error?.response?.status ?? error?.code
    observation.value = { state: status === 404 ? 'empty' : 'unavailable' }
    actionError.value = status === 404 ? '' : evidenceErrorMessage(error, t)
  } finally {
    if (!disposed && current === seq) loading.value = false
  }
}

async function recheck() {
  if (disposed || !props.active || !canRecheck.value || checking.value || !props.run?.id) return
  const runId = props.run.id
  const current = seq
  checking.value = true
  recheckMessage.value = false
  actionError.value = ''
  try {
    await observeEtlRunEvidence(runId, idempotentEvidenceKey(runId))
    if (disposed || current !== seq || props.run?.id !== runId) return
    recheckMessage.value = true
    checking.value = false
    await load()
  } catch (error) {
    if (disposed || current !== seq) return
    actionError.value = evidenceErrorMessage(error, t)
  } finally {
    if (!disposed && current === seq) checking.value = false
  }
}

watch(() => [props.active, props.run?.id, props.run?.status, props.run?.executionGeneration, props.run?.snapshotHash, hasSinks.value], () => {
  reset()
  if (props.active) load()
}, { immediate: true })

onBeforeUnmount(() => {
  disposed = true
  reset()
})
</script>

<style scoped>
.run-evidence {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: var(--workbench-space-1);
  margin-block: var(--workbench-space-2);
  padding-top: var(--workbench-space-2);
  border-top: 1px solid var(--workbench-border);
  overflow-wrap: anywhere;
}
h3 { margin: 0; font-size: var(--workbench-font-section); font-weight: 650; }
p { margin: 0; font-size: 13px; line-height: 1.6; }
.field-hint { color: var(--workbench-text-muted); }
.evidence-heading, .reconcile-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: var(--workbench-space-1);
}
.inline-error { color: var(--el-color-danger); }
.evidence-recheck-btn {
  max-width: 100%;
  min-height: 34px;
  padding: 5px 12px;
  border: 1px solid var(--workbench-control-border);
  border-radius: 7px;
  background: var(--workbench-panel);
  color: var(--workbench-text-regular);
  font-size: 13px;
  font-weight: 550;
  cursor: pointer;
  scroll-margin-block-start: 200px;
}
.evidence-recheck-btn:hover:enabled {
  border-color: var(--workbench-accent);
  background: var(--workbench-accent-soft);
  color: var(--workbench-accent);
}
.evidence-recheck-btn:disabled { cursor: not-allowed; opacity: .6; }
.evidence-scroll {
  overflow: auto;
  max-height: clamp(144px, 46vh, 400px);
  border: 1px solid var(--workbench-border);
  border-radius: var(--workbench-radius);
  scroll-margin-block: 200px 16px;
}
.evidence-scroll:focus-visible, .evidence-recheck-btn:focus-visible {
  outline: 2px solid var(--workbench-focus);
  outline-offset: 2px;
}
table { width: 100%; min-width: 600px; border-spacing: 0; text-align: start; font-size: 13px; }
th, td { padding: 9px 10px; border-bottom: 1px solid var(--workbench-border); text-align: start; vertical-align: top; }
thead th {
  position: sticky;
  top: 0;
  color: var(--workbench-text-regular);
  background: var(--workbench-panel-muted);
  font-weight: 600;
}
tbody tr:last-child > * { border-bottom: 0; }
tbody tr:hover { background: var(--workbench-accent-soft); }
@media (max-width: 1024px) {
  .evidence-scroll, .evidence-recheck-btn { scroll-margin-block-start: 16px; }
}
.sink-receipts table { min-width: 530px; }
.sink-receipts tbody th { min-width: 130px; max-width: 220px; font-weight: 550; }
.numeric { text-align: end; font-variant-numeric: tabular-nums; }
td.numeric { white-space: nowrap; }
.reconcile-block { margin-top: var(--workbench-space-1); }
.reconcile-header { margin-bottom: var(--workbench-space-1); }
h4 { margin: 0; font-size: var(--workbench-font-body); font-weight: 650; }
.reconcile-summary {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 180px), 1fr));
  gap: 10px var(--workbench-space-2);
  padding: 12px;
  border-radius: var(--workbench-radius);
  background: var(--workbench-panel-muted);
  font-size: 13px;
  color: var(--workbench-text-regular);
  font-variant-numeric: tabular-nums;
}
.reconcile-summary strong { font-weight: 650; color: var(--workbench-text); }
.reconcile-note { grid-column: 1 / -1; }
</style>

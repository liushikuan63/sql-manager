<template>
  <section class="run-evidence" data-testid="run-evidence" :aria-label="t('jobs.evidence.title')" :aria-busy="loading || checking">
    <h3>{{ t('jobs.evidence.title') }}</h3>
    <p v-if="observation.state === 'unavailable'" role="status" class="field-hint">{{ t('jobs.evidence.unavailable') }}</p>
    <p v-else-if="observation.state === 'empty'" class="field-hint" data-testid="evidence-empty">{{ t('jobs.evidence.empty') }}</p>
    <p v-else class="field-hint">{{ t('jobs.evidence.hint') }}</p>
    <button v-if="canRecheck" type="button" class="evidence-recheck-btn" data-testid="recheck-evidence"
            :disabled="loading || checking" @click="recheck">{{ t('jobs.evidence.recheck') }}</button>
    <p v-if="recheckMessage" role="status" class="field-hint" data-testid="evidence-recheck-message">{{ t('jobs.evidence.recheckDone') }}</p>
    <p v-if="actionError" role="alert" class="inline-error" data-testid="evidence-action-error">{{ actionError }}</p>
    <div v-if="observation.state === 'available' && observation.rows.length" class="evidence-scroll"
         role="region" :aria-label="t('jobs.evidence.title')" tabindex="0">
      <table>
        <thead><tr>
          <th scope="col">{{ t('jobs.evidence.phase') }}</th>
          <th scope="col">{{ t('jobs.evidence.verdict') }}</th>
          <th scope="col" class="numeric">{{ t('jobs.evidence.count') }}</th>
          <th scope="col">{{ t('jobs.evidence.digest') }}</th>
          <th scope="col">{{ t('jobs.evidence.sampledAt') }}</th>
        </tr></thead>
        <tbody>
          <tr v-for="row in observation.rows" :key="row.phase">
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
        <button v-if="canRecheck" type="button" class="evidence-recheck-btn" data-testid="trigger-reconciliation"
                :disabled="reconciling" @click="triggerReconcile">{{ t('jobs.evidence.reconcileNow') }}</button>
      </div>
      <p v-if="reconcileError" role="alert" class="inline-error">{{ reconcileError }}</p>
      <p v-else-if="!reconciliation" class="field-hint">{{ t('jobs.evidence.reconciliationEmpty') }}</p>
      <div v-else class="reconcile-summary">
        <span>{{ t('common.status') }}: <strong>{{ reconciliation.status }}</strong></span>
        <span data-testid="reconciliation-coverage">{{ t('jobs.evidence.coverageMode') }}: {{ reconciliation.detail?.coverageMode || 'LEGACY_UNKNOWN' }}</span>
        <span>{{ t('jobs.evidence.sourceRows') }}: {{ reconciliation.sourceCount }}</span>
        <span>{{ t('jobs.evidence.targetRows') }}: {{ reconciliation.targetCount }}</span>
        <span>{{ t('jobs.evidence.rejectRows') }}: {{ reconciliation.rejectCount }}</span>
        <span>{{ t('jobs.evidence.diffRows') }}: {{ reconciliation.diffCount }}</span>
      </div>
    </div>
  </section>
</template>

<script setup>
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { getEtlRunEvidence, observeEtlRunEvidence, getEtlRunReconciliation, triggerEtlRunReconciliation } from '@/api/etl'
import { evidenceErrorMessage, idempotentEvidenceKey, readEvidenceObservation } from './runEvidence'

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
const canRecheck = computed(() => ['RUNNING', 'COMMITTING', 'COMMIT_OUTCOME_UNKNOWN', 'SUCCEEDED', 'FAILED', 'CANCELLED'].includes(props.run?.status))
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

async function loadReconciliation(runId, current) {
  try {
    const res = await getEtlRunReconciliation(runId, { signal: controller?.signal })
    if (disposed || current !== seq || props.run?.id !== runId) return
    reconciliation.value = res || null
  } catch (error) {
    if (disposed || current !== seq) return
    if (error?.name === 'CanceledError' || error?.code === 'ERR_CANCELED') return
    reconciliation.value = null
  }
}

async function triggerReconcile() {
  if (disposed || !props.active || reconciling.value || !props.run?.id) return
  const runId = props.run.id
  reconciling.value = true
  reconcileError.value = ''
  try {
    const res = await triggerEtlRunReconciliation(runId)
    if (!disposed && props.run?.id === runId) reconciliation.value = res || null
  } catch (error) {
    if (!disposed) reconcileError.value = evidenceErrorMessage(error, t)
  } finally {
    if (!disposed) reconciling.value = false
  }
}

async function load() {
  if (disposed || !props.active || !props.run?.id) return
  const runId = props.run.id
  const current = ++seq
  controller?.abort()
  controller = new AbortController()
  loading.value = true
  try {
    const result = await getEtlRunEvidence(runId, { signal: controller.signal })
    if (disposed || current !== seq || props.run?.id !== runId) return
    observation.value = readEvidenceObservation(result)
    loadReconciliation(runId, current)
  } catch (error) {
    if (disposed || current !== seq) return
    if (error?.name === 'CanceledError' || error?.code === 'ERR_CANCELED') return
    const status = error?.response?.status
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
    await load()
  } catch (error) {
    if (disposed || current !== seq) return
    actionError.value = evidenceErrorMessage(error, t)
  } finally {
    if (!disposed && current === seq) checking.value = false
  }
}

watch(() => [props.active, props.run?.id, props.run?.status], () => {
  reset()
  if (props.active) load()
}, { immediate: true })

onBeforeUnmount(() => {
  disposed = true
  reset()
})
</script>

<style scoped>
.run-evidence { display: grid; justify-items: start; min-width: 0; gap: var(--workbench-space-1); margin-block: var(--workbench-space-2); }
h3 { margin: 0 0 8px; font-size: var(--workbench-font-section); }
p { margin: 0; line-height: 1.6; overflow-wrap: anywhere; }
.field-hint { color: var(--workbench-text-muted); }
.inline-error { color: var(--el-color-danger); }
.evidence-recheck-btn { padding: 6px 12px; border: 1px solid var(--workbench-control-border, var(--el-border-color)); border-radius: 4px; background: var(--workbench-panel, var(--el-bg-color)); color: var(--workbench-text-strong, var(--el-text-color-primary)); font-size: 13px; cursor: pointer; transition: border-color 0.15s, color 0.15s; }
.evidence-recheck-btn:hover:not(:disabled) { border-color: var(--el-color-primary); color: var(--el-color-primary); }
.evidence-recheck-btn:disabled { opacity: 0.55; cursor: not-allowed; }
.evidence-scroll { max-width: 100%; overflow-x: auto; border: 1px solid var(--workbench-border); border-radius: 4px; }
table { width: 100%; min-width: 640px; border-collapse: collapse; font-size: 12px; }
th, td { padding: 10px 12px; text-align: start; border-bottom: 1px solid var(--workbench-border); overflow-wrap: anywhere; }
thead th { font-weight: 500; color: var(--workbench-text-muted); background: var(--workbench-panel-muted); }
tbody tr:last-child td { border-bottom: 0; }
.numeric { text-align: end; font-variant-numeric: tabular-nums; }
.reconcile-block { width: 100%; margin-top: 12px; padding-top: 12px; border-top: 1px solid var(--workbench-border); }
.reconcile-header { display: flex; justify-content: space-between; align-items: center; gap: 12px; margin-bottom: 8px; }
.reconcile-header h4 { margin: 0; font-size: 13px; }
.reconcile-summary { display: flex; flex-wrap: wrap; gap: 16px; font-size: 12px; font-variant-numeric: tabular-nums; }
</style>

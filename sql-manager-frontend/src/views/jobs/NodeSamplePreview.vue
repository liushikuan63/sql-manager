<template>
  <section class="node-sample-preview" data-testid="node-sample-preview" :aria-label="t('jobs.preview.title')" :aria-busy="running || cancelling">
    <header class="preview-header">
      <div>
        <h3>{{ t('jobs.preview.title') }}</h3>
        <p class="field-hint">{{ t('jobs.preview.hint') }}</p>
      </div>
      <div v-if="result" class="preview-badges" role="status" aria-atomic="true">
        <span class="preview-badge" data-testid="preview-status">{{ statusText }}</span>
        <span class="preview-badge preview-badge-muted" data-testid="preview-cleanup-state">{{ cleanupText }}</span>
      </div>
    </header>

    <p v-if="!flowId" class="field-hint" data-testid="preview-unsaved-flow-hint">{{ t('jobs.preview.createFirst') }}</p>
    <p v-else-if="rejectBlocked" class="inline-error" role="alert" data-testid="preview-reject-blocked">{{ t('jobs.preview.rejectUnsupported') }}</p>
    <p v-else-if="dirty" class="field-hint" data-testid="preview-dirty-hint">{{ t('jobs.preview.saveBeforeRun') }}</p>

    <div class="budget-grid preview-budget-grid">
      <el-form-item :label="t('jobs.preview.maxReadRows')" :for="`${idPrefix}-max-read`">
        <el-input :id="`${idPrefix}-max-read`" v-model="draftBudgets.maxReadRows" :disabled="controlsDisabled" inputmode="numeric" data-testid="preview-max-read-rows" :aria-label="t('jobs.preview.maxReadRows')" :aria-invalid="budgetInvalid.maxReadRows || undefined" :aria-describedby="budgetInvalid.maxReadRows ? `${idPrefix}-budget-error` : undefined" />
      </el-form-item>
      <el-form-item :label="t('jobs.preview.maxSampleRows')" :for="`${idPrefix}-max-sample`">
        <el-input :id="`${idPrefix}-max-sample`" v-model="draftBudgets.maxSampleRows" :disabled="controlsDisabled" inputmode="numeric" data-testid="preview-max-sample-rows" :aria-label="t('jobs.preview.maxSampleRows')" :aria-invalid="budgetInvalid.maxSampleRows || undefined" :aria-describedby="budgetInvalid.maxSampleRows ? `${idPrefix}-budget-error` : undefined" />
      </el-form-item>
      <el-form-item v-if="sourceKind === 'HTTP_SOURCE'" :label="t('jobs.preview.maxHttpPages')" :for="`${idPrefix}-max-pages`">
        <el-input :id="`${idPrefix}-max-pages`" v-model="draftBudgets.maxHttpPages" :disabled="controlsDisabled" inputmode="numeric" data-testid="preview-max-http-pages" :aria-label="t('jobs.preview.maxHttpPages')" :aria-invalid="budgetInvalid.maxHttpPages || undefined" :aria-describedby="budgetInvalid.maxHttpPages ? `${idPrefix}-budget-error` : undefined" />
      </el-form-item>
      <el-form-item :label="t('jobs.preview.timeoutSeconds')" :for="`${idPrefix}-timeout`">
        <el-input :id="`${idPrefix}-timeout`" v-model="draftBudgets.timeoutSeconds" :disabled="controlsDisabled" inputmode="numeric" data-testid="preview-timeout-seconds" :aria-label="t('jobs.preview.timeoutSeconds')" :aria-invalid="budgetInvalid.timeoutSeconds || undefined" :aria-describedby="budgetInvalid.timeoutSeconds ? `${idPrefix}-budget-error` : undefined" />
      </el-form-item>
    </div>

    <p v-if="budgetError" :id="`${idPrefix}-budget-error`" class="inline-error" role="alert" data-testid="preview-budget-error">{{ budgetError }}</p>

    <div class="preview-actions">
      <el-button type="primary" native-type="button" :disabled="!canRun" :loading="running" data-testid="run-node-preview" @click="runPreview">{{ t('jobs.preview.run') }}</el-button>
      <el-button v-if="isEtlUuid(result?.previewId) && (running || cancelling)" native-type="button" :disabled="cancelling" :loading="cancelling" data-testid="cancel-node-preview" @click="cancelActivePreview">{{ t('jobs.preview.cancel') }}</el-button>
    </div>

    <p v-if="errorMessage" class="inline-error" role="alert" data-testid="preview-error">{{ errorMessage }}</p>

    <p v-if="result && isStaleForDraft" class="preview-banner preview-banner-warn" role="status" data-testid="preview-stale-banner">
      {{ t('jobs.preview.staleDraft', { revision: result.draftRevision }) }}
    </p>

    <p v-if="result && result.status === 'SUCCEEDED' && result.truncated" class="preview-banner" role="status" data-testid="preview-truncation">
      {{ truncationText }}
    </p>

    <template v-if="result && result.status === 'SUCCEEDED' && Array.isArray(result.rows)">
      <p :id="`${idPrefix}-metrics`" class="preview-metrics" data-testid="preview-summary-metrics">
        {{ t('jobs.preview.metricsSummary', { readRows: result.readRows ?? 0, sampleRows: result.sampleRows ?? result.rows.length, bytes: result.valueBytes ?? 0 }) }}
      </p>
      <div v-if="result.rows.length" class="preview-table-wrap" role="region" tabindex="0"
        :aria-label="t('jobs.preview.title')" :aria-describedby="`${idPrefix}-metrics`">
        <table class="output-fields preview-sample-table" data-testid="preview-sample-table" :aria-label="t('jobs.preview.title')">
          <thead>
            <tr>
              <th v-for="field in result.outputFields" :key="field.name" scope="col">
                <code>{{ field.name }}</code>
                <span class="preview-type-tag">{{ field.type }}</span>
              </th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="(row, rowIndex) in result.rows" :key="rowIndex">
              <td v-for="field in result.outputFields" :key="field.name">
                <span v-if="row[field.name] === null" class="preview-null-badge">NULL</span>
                <span v-else-if="row[field.name] === ''" class="preview-empty-badge">{{ t('jobs.preview.emptyString') }}</span>
                <code v-else>{{ formatCell(row[field.name]) }}</code>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <p v-else class="field-hint" data-testid="preview-empty-rows">{{ t('jobs.preview.emptyRows', { readRows: result.readRows ?? 0 }) }}</p>
    </template>

    <div v-if="diagnostics.state === 'available'" class="preview-diagnostics" data-testid="preview-node-counters">
      <RunNodeDiagnostics :diagnostics="result.nodeDiagnostics" />
    </div>
  </section>
</template>

<script setup>
import { computed, onBeforeUnmount, reactive, ref, shallowRef, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { useUserStore } from '@/stores/user'
import { startFlowPreview, getFlowPreview, cancelFlowPreview, isEtlUuid } from '@/api/etl'
import { isEtlExactNumber } from '@/utils/etlJson'
import { idempotencyKey } from './flowDefinition'
import { readNodeDiagnostics } from './runNodeDiagnostics'
import RunNodeDiagnostics from './RunNodeDiagnostics.vue'

const props = defineProps({
  flowId: { type: String, default: '' },
  revision: { type: Number, default: 0 },
  dirty: { type: Boolean, default: false },
  nodeId: { type: String, default: '' },
  sourceKind: { type: String, default: 'JDBC_SOURCE' },
  rejectBlocked: { type: Boolean, default: false },
  active: { type: Boolean, default: false },
  disabled: { type: Boolean, default: false }
})

const { t } = useI18n()
const user = useUserStore()
const draftBudgets = reactive({
  maxReadRows: '200',
  maxSampleRows: '20',
  maxHttpPages: '2',
  timeoutSeconds: '10'
})
const result = shallowRef(null)
const pendingCreateAttempt = shallowRef(null)
const running = ref(false)
const cancelling = ref(false)
const errorMessage = ref('')
const storageRevision = ref(0)
const staleCreateRecoveryCount = ref(0)

let disposed = false
let seq = 0
let controller = null
let pollTimer = null
let activeServerPreview = null

const idPrefix = computed(() => `preview-${props.nodeId || 'node'}`)

const scopeKey = computed(() => {
  const rev = storageRevision.value
  return props.active && user.canOperate && user.isIdentityReady && !!user.token
    && user.token === localStorage.getItem('token')
    && ['ADMIN', 'DBA'].includes(user.userRole)
    && props.flowId && props.nodeId
    ? JSON.stringify([props.flowId, props.nodeId, props.revision, user.token, user.sessionRevision, user.userInfo?.id, user.userRole, rev])
    : ''
})

function parseBoundedInt(text, min, max) {
  const trimmed = String(text ?? '').trim()
  if (!/^\d+$/.test(trimmed)) return null
  const num = Number(trimmed)
  if (!Number.isSafeInteger(num) || num < min || num > max) return null
  return num
}

const budgetValues = computed(() => ({
  maxReadRows: parseBoundedInt(draftBudgets.maxReadRows, 1, 1000),
  maxSampleRows: parseBoundedInt(draftBudgets.maxSampleRows, 1, 100),
  timeoutSeconds: parseBoundedInt(draftBudgets.timeoutSeconds, 1, 30),
  maxHttpPages: props.sourceKind === 'HTTP_SOURCE'
    ? parseBoundedInt(draftBudgets.maxHttpPages, 1, 5)
    : 2
}))

const budgetInvalid = computed(() => Object.fromEntries(
  Object.entries(budgetValues.value).map(([name, value]) => [name, value === null])
))

const parsedBudgets = computed(() => {
  const budgets = budgetValues.value
  return Object.values(budgets).some(value => value === null) ? null : budgets
})

const budgetError = computed(() => parsedBudgets.value ? '' : t('jobs.preview.budgetInvalid'))
const controlsDisabled = computed(() => props.disabled || running.value || cancelling.value || !!pendingCreateAttempt.value
  || staleCreateRecoveryCount.value > 0 || !user.canOperate)
const canRun = computed(() => !!scopeKey.value && !props.dirty && !props.rejectBlocked && !props.disabled
  && props.revision >= 1 && !!parsedBudgets.value && !running.value && !cancelling.value
  && staleCreateRecoveryCount.value === 0)

const isStaleForDraft = computed(() => !!result.value && (props.dirty || props.revision !== result.value.draftRevision))
const diagnostics = computed(() => readNodeDiagnostics(result.value?.nodeDiagnostics))

const statusText = computed(() => {
  const status = result.value?.status
  if (!status) return ''
  const key = `jobs.preview.statuses.${status}`
  return t(key)
})

const cleanupText = computed(() => {
  const state = result.value?.cleanupState
  if (!state) return ''
  return t(`jobs.preview.cleanup.${state}`)
})

const truncationText = computed(() => {
  if (!result.value?.truncated) return ''
  const reason = result.value.truncationReason || 'SAMPLE_ROW_LIMIT'
  return t(`jobs.preview.truncation.${reason}`, {
    readRows: result.value.readRows ?? 0,
    sampleRows: result.value.sampleRows ?? 0
  })
})

function formatCell(value) {
  if (isEtlExactNumber(value)) return value.toString()
  if (typeof value === 'boolean') return value ? 'true' : 'false'
  return String(value)
}

function clearTimer() {
  if (pollTimer !== null) {
    window.clearTimeout(pollTimer)
    pollTimer = null
  }
}

function stopInFlight(cancelRemote = false) {
  ++seq
  clearTimer()
  controller?.abort()
  controller = null
  const previewToCancel = activeServerPreview
  activeServerPreview = null
  if (cancelRemote && previewToCancel?.ownerKey === currentActorKey()) {
    void cancelFlowPreview(previewToCancel.flowId, previewToCancel.previewId).catch(() => {})
  }
  running.value = false
  cancelling.value = false
}

function currentActorKey() {
  if (!user.isIdentityReady || !user.canOperate || !user.token || user.token !== localStorage.getItem('token')) return ''
  return JSON.stringify([user.token, user.sessionRevision, user.userInfo?.id, user.userRole])
}

function cancelAttemptPreview(attempt, previewId) {
  if (!isEtlUuid(previewId)) return Promise.resolve()
  if (!attempt.cancelPromises) attempt.cancelPromises = new Map()
  if (!attempt.cancelPromises.has(previewId)) {
    const cancellation = Promise.resolve()
      .then(() => cancelFlowPreview(attempt.flowId, previewId))
      .catch(() => {})
    attempt.cancelPromises.set(previewId, cancellation)
  }
  return attempt.cancelPromises.get(previewId)
}

function cancelOrRecoverStaleCreate(attempt, created = null) {
  if (!attempt.orphaned || !attempt.ownerKey || attempt.ownerKey !== currentActorKey()) return Promise.resolve()
  if (isEtlUuid(created?.previewId)) {
    return isTerminalDone(created) ? Promise.resolve() : cancelAttemptPreview(attempt, created.previewId)
  }
  if (attempt.recoveryPromise) return attempt.recoveryPromise

  staleCreateRecoveryCount.value += 1
  attempt.recoveryPromise = (async () => {
    try {
      const recovered = await startFlowPreview(attempt.flowId, attempt.payload, attempt.idempotencyKey)
      if (isEtlUuid(recovered?.previewId) && !isTerminalDone(recovered)) {
        await cancelAttemptPreview(attempt, recovered.previewId)
      }
    } catch {
      // A scope change must remain non-blocking even when best-effort recovery fails.
    } finally {
      staleCreateRecoveryCount.value -= 1
    }
  })()
  return attempt.recoveryPromise
}

function resetScope() {
  const staleAttempt = pendingCreateAttempt.value
  if (staleAttempt) staleAttempt.orphaned = true
  stopInFlight(true)
  pendingCreateAttempt.value = null
  result.value = null
  errorMessage.value = ''
  if (staleAttempt) void cancelOrRecoverStaleCreate(staleAttempt)
}

function activeScope(key, expectedSeq) {
  return !disposed && !!key && key === scopeKey.value && expectedSeq === seq && user.token === localStorage.getItem('token')
}

function resolveErrorText(error) {
  const status = error?.response?.status ?? error?.code
  if (status === 401) return t('jobs.preview.errors.auth')
  if (status === 403) return t('jobs.preview.errors.forbidden')
  if (status === 404) return t('jobs.preview.errors.notFound')
  if (status === 409) {
    const msg = String(error?.message || '')
    if (msg.includes('REVISION')) return t('jobs.preview.errors.revisionConflict')
    return t('jobs.preview.errors.busy')
  }
  if (status === 422) return t('jobs.preview.errors.invalid')
  if (status === 503) return t('jobs.preview.errors.service')
  return t('jobs.preview.errors.failed')
}

function isTerminalDone(snapshot) {
  return snapshot && ['SUCCEEDED', 'FAILED', 'CANCELLED'].includes(snapshot.status) && snapshot.cleanupState === 'CLEANED'
}

async function pollUntilSettled(flowId, previewId, key, currentSeq, attemptsLeft = 180) {
  if (!activeScope(key, currentSeq)) return
  if (attemptsLeft <= 0) {
    cancelling.value = false
    errorMessage.value = t('jobs.preview.errors.pollTimeout')
    return
  }
  controller = new AbortController()
  try {
    const latest = await getFlowPreview(flowId, previewId, { signal: controller.signal })
    if (!activeScope(key, currentSeq)) return
    result.value = latest
    if (isTerminalDone(latest)) {
      activeServerPreview = null
      running.value = false
      cancelling.value = false
      if (latest.status === 'FAILED') {
        errorMessage.value = t('jobs.preview.errors.executionFailed', { code: latest.failureCode || 'FAILED' })
      }
      return
    }
    pollTimer = window.setTimeout(() => {
      pollTimer = null
      void pollUntilSettled(flowId, previewId, key, currentSeq, attemptsLeft - 1)
    }, 250)
  } catch (error) {
    if (!activeScope(key, currentSeq)) return
    cancelling.value = false
    errorMessage.value = resolveErrorText(error)
  }
}

async function runPreview() {
  const key = scopeKey.value
  const budgets = parsedBudgets.value
  if (!canRun.value || !key || !budgets) return
  stopInFlight(true)
  const currentSeq = ++seq
  const flowId = props.flowId
  const payload = {
    expectedRevision: props.revision,
    nodeId: props.nodeId,
    budgets
  }
  let attempt = pendingCreateAttempt.value
  if (!attempt || attempt.scopeKey !== key) {
    attempt = {
      scopeKey: key,
      ownerKey: currentActorKey(),
      flowId,
      payload,
      idempotencyKey: idempotencyKey(),
      orphaned: false
    }
    pendingCreateAttempt.value = attempt
  }
  running.value = true
  cancelling.value = false
  errorMessage.value = ''
  result.value = null
  const requestController = new AbortController()
  controller = requestController
  try {
    const created = await startFlowPreview(attempt.flowId, attempt.payload, attempt.idempotencyKey, { signal: requestController.signal })
    if (!activeScope(key, currentSeq)) {
      if (attempt.orphaned) void cancelOrRecoverStaleCreate(attempt, created)
      return
    }
    if (!isEtlUuid(created?.previewId)) {
      running.value = false
      errorMessage.value = t('jobs.preview.errors.failed')
      return
    }
    if (pendingCreateAttempt.value === attempt) pendingCreateAttempt.value = null
    result.value = created
    if (isTerminalDone(created)) {
      running.value = false
      if (created.status === 'FAILED') {
        errorMessage.value = t('jobs.preview.errors.executionFailed', { code: created.failureCode || 'FAILED' })
      }
      return
    }
    activeServerPreview = {
      flowId,
      previewId: created.previewId,
      ownerKey: currentActorKey()
    }
    pollTimer = window.setTimeout(() => {
      pollTimer = null
      void pollUntilSettled(flowId, created.previewId, key, currentSeq)
    }, 150)
  } catch (error) {
    if (!activeScope(key, currentSeq)) {
      if (attempt.orphaned) void cancelOrRecoverStaleCreate(attempt)
      return
    }
    running.value = false
    const status = error?.response?.status
    if ([400, 401, 403, 404, 422].includes(status) && pendingCreateAttempt.value === attempt) {
      pendingCreateAttempt.value = null
    }
    errorMessage.value = resolveErrorText(error)
  }
}

async function cancelActivePreview() {
  const key = scopeKey.value
  const current = result.value
  if (!key || !isEtlUuid(current?.previewId) || (!running.value && !cancelling.value)) return
  clearTimer()
  controller?.abort()
  const currentSeq = ++seq
  cancelling.value = true
  errorMessage.value = ''
  controller = new AbortController()
  try {
    const cancelled = await cancelFlowPreview(props.flowId, current.previewId, { signal: controller.signal })
    if (!activeScope(key, currentSeq)) return
    result.value = cancelled
    if (isTerminalDone(cancelled)) {
      activeServerPreview = null
      running.value = false
      cancelling.value = false
      return
    }
    void pollUntilSettled(props.flowId, current.previewId, key, currentSeq, 25)
  } catch (error) {
    if (!activeScope(key, currentSeq)) return
    cancelling.value = false
    errorMessage.value = resolveErrorText(error)
  }
}

function onStorage(event) {
  if (event.key === 'token' || event.key === null) {
    ++storageRevision.value
    resetScope()
  }
}

watch(scopeKey, (next, prev) => {
  if (next !== prev) resetScope()
}, { flush: 'sync' })

window.addEventListener('storage', onStorage)
onBeforeUnmount(() => {
  const staleAttempt = pendingCreateAttempt.value
  if (staleAttempt) staleAttempt.orphaned = true
  disposed = true
  stopInFlight(true)
  pendingCreateAttempt.value = null
  window.removeEventListener('storage', onStorage)
  if (staleAttempt) void cancelOrRecoverStaleCreate(staleAttempt)
})
</script>

<style scoped>
.node-sample-preview {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: var(--workbench-space-2);
  overflow-wrap: anywhere;
  min-width: 0;
  margin-top: var(--workbench-space-3, 16px);
  padding-top: var(--workbench-space-2, 12px);
  border-top: 1px solid var(--workbench-border);
}
.preview-header {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: var(--workbench-space-1, 8px);
}
.preview-header > div:first-child { flex: 1 1 24rem; }
.preview-header h3, p {
  margin: 0;
}
.preview-header h3 {
  margin-bottom: 4px;
  color: var(--workbench-text);
  font-size: var(--workbench-font-section);
  font-weight: 650;
}
.preview-badges {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}
.preview-badge {
  display: inline-flex;
  align-items: center;
  padding: 2px 8px;
  border-radius: 4px;
  font-size: 12px;
  font-weight: 600;
  background: var(--workbench-panel-muted);
  border: 1px solid var(--workbench-border);
}
.preview-badge-muted {
  font-weight: 500;
  color: var(--workbench-text-muted);
}
.preview-budget-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 200px), 1fr));
  align-items: end;
  gap: var(--workbench-space-2);
}
.preview-budget-grid :deep(.el-form-item) { min-width: 0; margin-bottom: 0; }
.preview-budget-grid :deep(.el-form-item__label) { height: auto; line-height: 1.5; }
.preview-budget-grid :deep(.el-input__wrapper:has([aria-invalid=true])) {
  box-shadow: 0 0 0 1px var(--el-color-danger) inset;
}
.preview-actions {
  display: flex;
  flex-wrap: wrap;
  gap: var(--workbench-space-1, 8px);
}
.preview-actions :deep(.el-button) {
  margin: 0;
  max-width: 100%;
  min-height: 36px;
  height: auto;
  line-height: 1.4;
  white-space: normal;
}
.preview-banner {
  padding: 8px 10px;
  border-radius: 4px;
  background: var(--workbench-panel-muted);
  border: 1px solid var(--workbench-border);
  line-height: 1.5;
  overflow-wrap: anywhere;
}
.preview-banner-warn {
  border-color: var(--el-color-warning);
  background: var(--el-color-warning-light-9);
}
.preview-metrics {
  color: var(--workbench-text-regular);
  font-size: 13px;
  font-variant-numeric: tabular-nums;
}
.preview-table-wrap {
  min-width: 0;
  max-width: 100%;
  max-height: min(46dvh, 26rem);
  overflow: auto;
  border: 1px solid var(--workbench-border);
  border-radius: var(--workbench-radius);
}
.preview-sample-table {
  width: 100%;
  border-spacing: 0;
  font-size: 13px;
  font-variant-numeric: tabular-nums;
}
.preview-sample-table th, .preview-sample-table td {
  min-width: 8rem;
  padding: var(--workbench-space-1) 12px;
  text-align: start;
  vertical-align: top;
}
.preview-sample-table th {
  position: sticky;
  top: 0;
  background: var(--workbench-panel-muted);
  border-bottom: 1px solid var(--workbench-border);
  font-weight: 600;
}
.preview-sample-table tr + tr td { border-top: 1px solid var(--workbench-border); }
.preview-sample-table tbody tr:hover { background: var(--workbench-accent-soft); }
/* Give long identifiers their bounded intrinsic width before the table wraps them. */
.preview-sample-table th code { width: max-content; }
.preview-sample-table code {
  display: block;
  max-width: 40ch;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  font-family: var(--workbench-font-mono, monospace);
}
.preview-type-tag {
  display: block;
  margin-top: 2px;
  font-size: var(--workbench-font-meta);
  font-weight: 400;
  color: var(--workbench-text-muted);
}
.preview-null-badge {
  display: inline-block;
  padding: 1px 6px;
  border-radius: 3px;
  font-size: var(--workbench-font-meta);
  font-family: monospace;
  color: var(--workbench-text-muted);
  border: 1px dashed var(--workbench-border);
}
.preview-empty-badge {
  font-size: 12px;
  font-style: italic;
  color: var(--workbench-text-muted);
}
.field-hint {
  color: var(--workbench-text-muted);
  line-height: 1.5;
  overflow-wrap: anywhere;
}
.inline-error {
  color: var(--el-color-danger);
  line-height: 1.5;
  overflow-wrap: anywhere;
}
.preview-table-wrap:focus-visible {
  outline: 2px solid var(--workbench-focus);
  outline-offset: 2px;
}
@media (max-height: 560px) {
  .preview-sample-table th { position: static; }
}
</style>

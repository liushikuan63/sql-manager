<template>
  <section class="run-monitor" aria-labelledby="run-monitor-title">
    <header class="monitor-heading">
      <h1 id="run-monitor-title">{{ t('operations.title') }}</h1>
      <el-button native-type="button" :icon="Refresh" :loading="loading" :disabled="batchRunning" @click="refreshMonitor">{{ t('common.refresh') }}</el-button>
    </header>

    <form class="monitor-filters" role="search" :aria-label="t('operations.filters')" @submit.prevent="applyFilters">
      <div class="monitor-field monitor-search-field">
        <label for="monitor-query">{{ t('operations.query') }}</label>
        <input id="monitor-query" v-model="query" :disabled="batchRunning" type="search" maxlength="120" :placeholder="t('operations.queryPlaceholder')" />
      </div>
      <div class="monitor-field monitor-status-field">
        <label for="monitor-status">{{ t('common.status') }}</label>
        <select id="monitor-status" v-model="status" :title="status ? statusLabel(status) : t('common.all')" :disabled="batchRunning" @change="applyFilters">
          <option value="">{{ t('common.all') }}</option>
          <option v-for="value in runStatuses" :key="value" :value="value">{{ statusLabel(value) }}</option>
        </select>
      </div>
      <el-button native-type="submit" type="primary" :icon="Search" :loading="loading" :disabled="batchRunning">{{ t('common.search') }}</el-button>
    </form>

    <p v-if="error" class="monitor-error" role="alert">{{ error }}</p>
    <p v-if="userStore.isIdentityReady && !userStore.canOperate" class="monitor-note">{{ t('dfMonitor.readOnly') }}</p>
    <div v-if="selectedRuns.length" class="batch-action-bar" data-testid="run-batch-bar" @keydown.esc.prevent="dismissConfirmation">
      <span role="status">{{ t('dfMonitor.selected', { count: selectedRuns.length }) }}</span>
      <template v-if="confirming">
        <span id="monitor-confirm-message">{{ t('dfMonitor.confirm', { count: selectedRuns.length }) }}</span>
        <el-button ref="confirmButton" type="danger" aria-describedby="monitor-confirm-message" data-testid="run-batch-confirm" @click="submitSelection">
          {{ t('dfMonitor.send') }}
        </el-button>
        <el-button @click="dismissConfirmation">{{ t('dfMonitor.back') }}</el-button>
      </template>
      <template v-else>
        <el-button ref="cancelButton" type="warning" data-testid="run-batch-cancel-btn" @click="askConfirmation">
          {{ t('batch.cancelActiveRuns') }}
        </el-button>
        <el-button text @click="clearSelection">{{ t('batch.clearSelection') }}</el-button>
      </template>
    </div>
    <section v-if="results.length" class="monitor-results" aria-labelledby="monitor-results-title">
      <h2 id="monitor-results-title" ref="resultsTitle" tabindex="-1">{{ t('dfMonitor.results') }}</h2>
      <p class="monitor-note">{{ t('dfMonitor.checkHint') }}</p>
      <ul aria-live="polite" aria-relevant="additions text">
        <li v-for="item in results" :key="item.id" :data-run-result="item.id">
          <router-link :to="runLocation(item)">{{ item.flowName || item.flowId }} · {{ item.id }}</router-link>
          <span class="request-result">{{ t('dfMonitor.request') }} {{ requestLabel(item) }}</span>
          <span class="run-outcome">
            <template v-if="item.checking">{{ t('dfMonitor.checking') }}</template>
            <template v-else-if="item.status">
              {{ settled.has(item.status) ? t('dfMonitor.final') : t('dfMonitor.current') }}
              <el-tag :type="statusType(item.status)">{{ statusLabel(item.status) }}</el-tag>
            </template>
            <template v-else-if="item.readFailed">
              <span v-if="item.forbidden">{{ t('http.forbidden') }} </span>{{ t('dfMonitor.unverified') }}
            </template>
          </span>
          <router-link v-if="needsReview(item.status)" class="monitor-review" :to="runLocation(item)">{{ t('dfMonitor.review') }}</router-link>
          <span v-else-if="item.status && !settled.has(item.status) && !canRetry(item)">{{ guidance(item) }}</span>
          <el-button
            v-if="canRetry(item)" class="retry-cancel" type="warning" :disabled="batchRunning || loading || confirming"
            :aria-label="t('dfMonitor.retryRun', { id: item.id })" @click="retryCancel(item)"
          >{{ t('dfMonitor.retry') }}</el-button>
        </li>
      </ul>
    </section>
    <div class="monitor-table-panel" :aria-busy="loading">
      <div class="monitor-table-scroll" role="region" :aria-label="t('operations.title')" tabindex="0">
        <table class="monitor-table">
          <thead>
            <tr>
              <th scope="col">{{ t('operations.jobAndRun') }}</th>
              <th scope="col">{{ t('common.status') }}</th>
              <th scope="col">{{ t('jobs.versionNo') }}</th>
              <th scope="col">{{ t('operations.submittedBy') }}</th>
              <th scope="col">{{ t('operations.submittedAt') }}</th>
              <th scope="col">{{ t('operations.runTime') }}</th>
              <th scope="col">{{ t('operations.duration') }}</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="row in records" :key="row.id">
              <td class="monitor-job-cell">
                <div class="monitor-job-heading">
                  <input
                    v-if="userStore.canOperate"
                    type="checkbox"
                    class="monitor-row-check"
                    :checked="selectedRunIds.includes(row.id)"
                    :disabled="batchRunning || loading || !selectable(row)"
                    :aria-label="t('dfMonitor.select', { name: row.flowName || row.flowId, id: row.id })"
                    @change="toggleRunSelection(row.id, $event.target.checked)"
                  />
                  <router-link :to="runLocation(row)" :aria-label="t('operations.openRun', { name: row.flowName || row.flowId })" :title="row.flowName || row.flowId">{{ row.flowName || row.flowId }}</router-link>
                </div>
                <code class="monitor-run-id">{{ row.id }}</code>
                <button v-if="userStore.canOperate && Number.isSafeInteger(row.executionGeneration) && row.executionGeneration > 0"
                  type="button" class="monitor-diagnose" data-testid="ai-diagnose-run" :disabled="loading || confirming || batchRunning"
                  :aria-label="`${t('dfAi.tasks.DIAGNOSE')} · ${row.id}`" @click="diagnose(row)">{{ t('dfAi.tasks.DIAGNOSE') }}</button>
              </td>
              <td class="monitor-status-cell">
                <el-tag size="small" :type="statusType(row.status)">{{ statusLabel(row.status) }}</el-tag>
                <router-link v-if="needsReview(row.status)" class="monitor-review" :to="runLocation(row)">{{ t('dfMonitor.review') }}</router-link>
              </td>
              <td class="monitor-number" :data-label="t('jobs.versionNo')">{{ row.versionNo == null ? '—' : `v${row.versionNo}` }}</td>
              <td class="monitor-number" :data-label="t('operations.submittedBy')">{{ row.createBy ?? '—' }}</td>
              <td class="monitor-submitted" :data-label="t('operations.submittedAt')">
                <time v-if="validTime(row.createTime)" :datetime="row.createTime" :title="row.createTime">{{ timeLabel(row.createTime) }}</time><span v-else>—</span>
              </td>
              <td class="monitor-run-times">
                <div><span>{{ t('operations.started') }}</span><time v-if="validTime(row.startTime)" :datetime="row.startTime" :title="row.startTime">{{ timeLabel(row.startTime) }}</time><span v-else>—</span></div>
                <div v-if="validTime(row.endTime)"><span>{{ t('operations.ended') }}</span><time :datetime="row.endTime" :title="row.endTime">{{ timeLabel(row.endTime) }}</time></div>
              </td>
              <td class="monitor-number monitor-duration" :data-label="t('operations.duration')">{{ durationLabel(row) }}</td>
            </tr>
            <tr v-if="records.length === 0">
              <td colspan="7" class="monitor-empty" role="status">{{ loading ? t('operations.loading') : error ? t('common.loadingFailed') : t('operations.empty') }}</td>
            </tr>
          </tbody>
        </table>
      </div>
      <footer class="monitor-pagination">
        <span>{{ t('operations.total', { total }, total) }}</span>
        <el-pagination :current-page="page" :page-size="pageSize" :total="total" layout="prev, pager, next" :pager-count="5" :disabled="loading || batchRunning" @current-change="changePage" />
      </footer>
    </div>
  </section>
</template>

<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { Refresh, Search } from '@element-plus/icons-vue'
import { registerAiPage, openAiAssistant } from '@/components/ai/aiBridge'
import { useI18n } from 'vue-i18n'
import { useUserStore } from '@/stores/user'
import { cancelEtlRun, getEtlRun, getEtlRuns } from '@/api/etl'
import { errorStatus, errorText } from '@/views/jobs/flowDefinition'

const { t, te, locale } = useI18n()
const userStore = useUserStore()
const runStatuses = ['QUEUED', 'STARTING', 'RUNNING', 'COMMITTING', 'CANCEL_REQUESTED', 'SUCCEEDED', 'FAILED', 'CANCELLED', 'COMMIT_OUTCOME_UNKNOWN', 'PARTIALLY_COMMITTED']
const cancellable = new Set(['QUEUED', 'STARTING', 'RUNNING'])
const settled = new Set(['SUCCEEDED', 'FAILED', 'CANCELLED', 'PARTIALLY_COMMITTED'])
const needsReview = status => status === 'PARTIALLY_COMMITTED' || status === 'COMMIT_OUTCOME_UNKNOWN'
const activeStatuses = new Set(['STARTING', 'RUNNING', 'COMMITTING', 'CANCEL_REQUESTED'])
const records = ref([])
const total = ref(0)
const page = ref(1)
const pageSize = 20
const loading = ref(false)
const error = ref('')
const query = ref('')
const status = ref('')
const appliedQuery = ref('')
const appliedStatus = ref('')
const now = ref(Date.now())
const selectedRunIds = ref([])
const confirming = ref(false)
const confirmButton = ref(null)
const cancelButton = ref(null)
const resultsTitle = ref(null)
const batchRunning = ref(false)
const results = ref([])
let identityEpoch = 0

// A previously attempted run must not re-enter a batch, even if the list still shows RUNNING.
function selectable(row) {
  return userStore.canOperate && cancellable.has(row.status) && !results.value.some(item => item.id === row.id)
}
const selectedRuns = computed(() => records.value.filter(row => selectedRunIds.value.includes(row.id) && selectable(row)))

function clearSelection() {
  selectedRunIds.value = []
  confirming.value = false
}
function toggleRunSelection(id, checked) {
  confirming.value = false
  if (checked) {
    if (!selectedRunIds.value.includes(id)) selectedRunIds.value.push(id)
  } else {
    selectedRunIds.value = selectedRunIds.value.filter(x => x !== id)
  }
}
async function askConfirmation() {
  confirming.value = true
  await nextTick()
  confirmButton.value?.$el.focus()
}
async function dismissConfirmation() {
  confirming.value = false
  await nextTick()
  cancelButton.value?.$el.focus()
}

function requestLabel(item) {
  if (item.reply) return t('dfMonitor.reply', { status: statusLabel(item.reply) })
  if (item.code === 409) return t('dfMonitor.conflict')
  if (item.code === 403 || item.code === 401) return t('http.forbidden')
  if (item.code === 408 || item.code === 504) return `${t('dfMonitor.uncertain')} (${item.code})`
  if (item.code) return t('dfMonitor.failed', { code: item.code })
  return t(`dfMonitor.${item.phase}`)
}
function guidance(item) {
  if (item.status === 'COMMITTING' || item.status === 'CANCEL_REQUESTED') return t('dfMonitor.wait')
  return t('dfMonitor.inspect')
}
function canRetry(item) {
  return userStore.canOperate && item.recoverable && cancellable.has(item.status)
}
function recoverableFailure(error, code) {
  if (code === 503) {
    // Snapshot corruption also returns 503. Prefer the stable key over any translated message;
    // older responses without a key must carry the exact raw diagnostic to qualify.
    const key = error?.response?.data?.messageKey ?? error?.payload?.messageKey ?? error?.messageKey
    const raw = error?.response?.data?.message ?? error?.payload?.message ?? error?.message
    return ['etl.error.ETL_RUNTIME_UNAVAILABLE', 'etl.error.ETL_STORE_UNAVAILABLE'].includes(key ?? `etl.error.${raw}`)
  }
  return [408, 429, 502, 504].includes(code)
    || (!code && ['ERR_NETWORK', 'ECONNABORTED', 'ETIMEDOUT'].includes(error?.code))
}

function matchesRun(item, run) {
  if (run?.id !== item.id || run.flowId !== item.flowId || run.versionId !== item.versionId || !runStatuses.includes(run.status)) return false
  // Claiming a queued run advances its generation once; all later transitions keep it.
  return run.executionGeneration === item.executionGeneration || (item.initialStatus === 'QUEUED' && run.status !== 'QUEUED'
    && run.executionGeneration === item.executionGeneration + 1)
}

function recordStatus(item, run) {
  if (!matchesRun(item, run)) {
    item.status = null
    item.readFailed = true
    return
  }
  item.status = run.status
  item.executionGeneration = run.executionGeneration
  item.initialStatus = run.status
  item.readFailed = false
  if (!cancellable.has(run.status)) item.recoverable = false
}

async function checkRun(item, current) {
  item.checking = true
  item.status = null
  item.forbidden = false
  try {
    const run = await getEtlRun(item.id)
    if (current()) recordStatus(item, run)
  } catch (failure) {
    if (current()) {
      item.readFailed = true
      item.forbidden = [401, 403].includes(errorStatus(failure))
    }
  } finally {
    if (current()) item.checking = false
  }
}

// A later list snapshot may show that the run finished while the batch was in flight.
// A missing row (e.g. due to a status filter) is never evidence of cancellation.
function updateResultsFromPage(rows) {
  for (const item of results.value) {
    if (settled.has(item.status)) continue
    const row = rows.find(row => row.id === item.id)
    if (row && (!cancellable.has(row.status) || !matchesRun(item, row))) recordStatus(item, row)
  }
}

async function sendCancel(item, current) {
  Object.assign(item, { phase: 'sending', code: null, reply: null, recoverable: false, readFailed: false, status: null })
  try {
    const reply = await cancelEtlRun(item.id)
    if (!current()) return
    if (matchesRun(item, reply)) item.reply = reply.status
    else item.phase = 'uncertain'
  } catch (failure) {
    if (!current()) return
    item.code = errorStatus(failure)
    item.phase = 'uncertain'
    item.recoverable = recoverableFailure(failure, item.code)
  }
  if (current()) await checkRun(item, current)
}

// Hold the page still during writes. On a session change discard all receipts and
// stop before dispatching the next request, not just before rendering its result.
async function runOperation(work) {
  if (batchRunning.value || loading.value || !userStore.canOperate) return
  const epoch = identityEpoch
  const current = () => !disposed && epoch === identityEpoch && userStore.canOperate
    && userStore.isIdentityReady && userStore.token === localStorage.getItem('token')
  batchRunning.value = true
  clearSelection()
  try {
    if (!current()) return
    await work(current)
    if (current()) await loadRuns()
  } finally {
    if (!disposed && epoch === identityEpoch) {
      batchRunning.value = false
      if (!current()) resetIdentity()
    }
  }
}

function submitSelection() {
  if (!confirming.value || !selectedRuns.value.length) return
  const targets = selectedRuns.value.map(({ id, flowName, flowId, versionId, executionGeneration, status }) =>
    ({ id, flowName, flowId, versionId, executionGeneration, initialStatus: status, phase: 'queued' }))
  runOperation(async current => {
    results.value.unshift(...targets)
    nextTick(() => resultsTitle.value?.focus())
    for (const item of results.value.slice(0, targets.length)) {
      if (!current()) return
      await sendCancel(item, current)
    }
  })
}
function retryCancel(item) {
  if (confirming.value || !results.value.includes(item) || !canRetry(item)) return
  runOperation(async current => {
    resultsTitle.value?.focus()
    // The prior read may be stale. Only this explicit single-run action can issue a second POST.
    await checkRun(item, current)
    if (current() && canRetry(item)) await sendCancel(item, current)
  })
}
function refreshMonitor() {
  if (batchRunning.value) return
  const pending = results.value.filter(item => !settled.has(item.status))
  if (!pending.length) return loadRuns()
  return runOperation(async current => {
    for (const item of pending) {
      if (!current()) return
      await checkRun(item, current)
    }
  })
}

const dateFormatter = computed(() => new Intl.DateTimeFormat(locale.value, {
  year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', second: '2-digit', hour12: false
}))
let request = 0
let disposed = false
let clock = null

function stopClock() {
  if (clock !== null) clearInterval(clock)
  clock = null
}

function applyFilters() {
  if (batchRunning.value) return
  results.value = []
  page.value = 1
  appliedQuery.value = query.value.trim()
  appliedStatus.value = status.value
  loadRuns()
}

async function loadRuns() {
  diagnosisId.value = ''
  clearSelection()
  const sequence = ++request
  stopClock()
  records.value = []
  total.value = 0
  error.value = ''
  if (!userStore.isIdentityReady || userStore.token !== localStorage.getItem('token')) {
    results.value = []
    loading.value = false
    return
  }
  const token = userStore.token
  const revision = userStore.sessionRevision
  const identity = userStore.userInfo.id
  const role = userStore.userRole
  const requestedPage = page.value
  const current = () => !disposed && sequence === request && userStore.isIdentityReady
    && token === userStore.token && token === localStorage.getItem('token')
    && revision === userStore.sessionRevision && identity === userStore.userInfo.id && role === userStore.userRole
  loading.value = true
  try {
    const result = await getEtlRuns({
      page: requestedPage, pageSize,
      ...(appliedQuery.value ? { query: appliedQuery.value } : {}),
      ...(appliedStatus.value ? { status: appliedStatus.value } : {})
    })
    if (!current()) return
    if (!Array.isArray(result?.records) || !Number.isInteger(result.total) || result.total < 0
      || result.page !== requestedPage || result.pageSize !== pageSize || result.records.length > pageSize
      || result.records.some(row => typeof row?.id !== 'string' || !row.id.trim() || !row.flowId)
      || new Set(result.records.map(row => row.id)).size !== result.records.length) {
      throw new Error(t('jobs.invalidResponse'))
    }
    const lastPage = Math.max(1, Math.ceil(result.total / pageSize))
    if (requestedPage > lastPage) {
      page.value = lastPage
      return loadRuns()
    }
    records.value = result.records
    updateResultsFromPage(result.records)
    total.value = result.total
    now.value = Date.now()
    if (records.value.some(row => activeStatuses.has(row.status) && validTime(row.startTime) && !validTime(row.endTime))) {
      clock = setInterval(() => { now.value = Date.now() }, 1000)
    }
  } catch (failure) {
    if (current()) {
      const forbidden = [401, 403].includes(errorStatus(failure))
      if (forbidden) results.value = []
      error.value = forbidden ? t('http.forbidden') : errorText(failure, t('common.loadingFailed'))
    }
  } finally {
    if (!disposed && sequence === request) {
      if (!current()) results.value = []
      loading.value = false
    }
  }
}

function changePage(value) {
  if (batchRunning.value || loading.value || value === page.value) return
  results.value = []
  page.value = value
  loadRuns()
}

function statusLabel(value) {
  return te(`jobs.status.${value}`) ? t(`jobs.status.${value}`) : value || t('common.unknown')
}

function statusType(value) {
  if (value === 'RUNNING' || value === 'STARTING') return 'primary'
  if (value === 'SUCCEEDED') return 'success'
  if (value === 'FAILED') return 'danger'
  if (value === 'COMMITTING' || needsReview(value) || value === 'CANCEL_REQUESTED') return 'warning'
  return 'info'
}

function runLocation(row) {
  return { name: 'FlowDesigner', params: { id: row.flowId }, query: { tab: 'runs', run: row.id } }
}

function timestamp(value) {
  if (typeof value !== 'string' || !value) return null
  const parsed = Date.parse(value)
  return Number.isFinite(parsed) ? parsed : null
}

function validTime(value) {
  return timestamp(value) !== null
}

function timeLabel(value) {
  return dateFormatter.value.format(timestamp(value))
}

function durationLabel(row) {
  const start = timestamp(row.startTime)
  if (start === null) return '—'
  const end = timestamp(row.endTime)
  if (end === null && !activeStatuses.has(row.status)) return '—'
  const elapsed = Math.floor(((end ?? now.value) - start) / 1000)
  if (elapsed < 0) return '—'
  const hours = Math.floor(elapsed / 3600)
  const minutes = Math.floor((elapsed % 3600) / 60)
  const seconds = elapsed % 60
  return [hours, minutes, seconds].map(value => String(value).padStart(2, '0')).join(':')
}

function storageChanged(event) {
  if (event.key === 'token' || event.key === null) resetIdentity()
}
window.addEventListener('storage', storageChanged)

const diagnosisId = ref('')
let unregisterAi
function diagnose(row) {
  if (!userStore.canOperate || loading.value || confirming.value || batchRunning.value) return
  diagnosisId.value = row.id
  if (!openAiAssistant('DIAGNOSE')) diagnosisId.value = ''
}
onMounted(() => {
  unregisterAi = registerAiPage({
    snapshot() {
      const row = userStore.canOperate && records.value.find(record => record.id === diagnosisId.value)
      const stamp = JSON.stringify([identityEpoch, request, page.value, row?.id, row?.status, row?.executionGeneration])
      return row ? { stamp, runId: row.id, flowId: row.flowId, generation: row.executionGeneration } : { stamp }
    }
  })
})
function resetIdentity() {
  identityEpoch++
  results.value = []
  batchRunning.value = false
  query.value = ''
  status.value = ''
  appliedQuery.value = ''
  appliedStatus.value = ''
  page.value = 1
  loadRuns()
}
watch(() => [userStore.token, userStore.sessionRevision, userStore.isIdentityReady, userStore.userRole, userStore.userInfo.id, userStore.canOperate],
  resetIdentity, { immediate: true, flush: 'sync' })

onBeforeUnmount(() => {
  unregisterAi?.()
  disposed = true
  request++
  stopClock()
  window.removeEventListener('storage', storageChanged)
})
</script>

<style scoped>
.monitor-diagnose { min-height: 28px; padding: 0; border: 0; background: transparent; font: inherit; color: var(--workbench-accent); cursor: pointer; }
.monitor-diagnose:disabled { opacity: .55; cursor: default; }
.monitor-diagnose:focus-visible { outline: 2px solid currentColor; outline-offset: 2px; }
.run-monitor {
  container-type: inline-size;
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 16px;
  color: var(--workbench-text);
  font-size: var(--workbench-font-body);
  line-height: 1.5;
}
.monitor-heading { display: flex; align-items: center; justify-content: space-between; gap: 16px; }
.monitor-heading h1 { margin: 0; font-size: var(--workbench-font-title); font-weight: 650; line-height: 1.4; }
.monitor-filters {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 40%) auto;
  align-items: end;
  gap: 16px;
  padding: 16px;
  background: var(--workbench-panel);
  border: 1px solid var(--workbench-border);
  border-radius: var(--workbench-radius);
}
.monitor-field { display: grid; gap: 6px; min-width: 0; }
.monitor-field label { color: var(--workbench-text-regular); font-size: var(--workbench-font-meta); font-weight: 600; }
.monitor-field input, .monitor-field select { box-sizing: border-box; width: 100%; min-width: 0; height: 32px; padding: 5px 10px; border: 1px solid var(--workbench-control-border); border-radius: var(--el-border-radius-base); color: var(--workbench-text); background: var(--workbench-panel); font: inherit; text-overflow: ellipsis; }
.monitor-field :is(input, select):enabled:hover { border-color: var(--workbench-accent); }
.monitor-field :is(input, select):disabled { cursor: not-allowed; background: var(--workbench-panel-muted); }
.monitor-field input::placeholder { color: var(--workbench-text-muted); }
.monitor-field input:focus-visible, .monitor-field select:focus-visible, .monitor-table-scroll:focus-visible { outline: 2px solid var(--workbench-focus); outline-offset: 2px; }
.batch-action-bar { margin: 0; gap: 8px; overflow-wrap: anywhere; }
.batch-action-bar > [role="status"] { font-weight: 600; }
.batch-action-bar :deep(.el-button) { margin: 0; max-width: 100%; height: auto; min-height: 32px; white-space: normal; }
.monitor-error { margin: 0; padding: 10px 12px; white-space: pre-wrap; overflow-wrap: anywhere; border: 1px solid var(--el-color-danger); border-radius: 4px; color: var(--el-color-danger); background: var(--workbench-panel); }
.monitor-note { margin: 0; font-size: var(--workbench-font-meta); color: var(--workbench-text-regular); }
.monitor-results { min-width: 0; padding: 12px 14px; border: 1px solid var(--workbench-border); border-radius: var(--workbench-radius); background: var(--workbench-panel); }
.monitor-results h2 { margin: 0 0 6px; font-size: var(--workbench-font-body); }
.monitor-results ul { padding: 0; margin: 8px 0 0; list-style: none; }
.monitor-results li { display: flex; flex-wrap: wrap; align-items: center; gap: 6px 14px; padding: 8px 0; border-top: 1px solid var(--workbench-border); font-size: var(--workbench-font-body); overflow-wrap: anywhere; }
.monitor-results li > * { min-width: 0; }
.monitor-results li > a:first-child { flex: 1 1 240px; font-weight: 600; }
.monitor-results a, .monitor-review { color: var(--workbench-accent); text-underline-offset: 3px; }
.monitor-table .monitor-review { display: block; margin-top: 6px; }
.monitor-results :deep(.el-tag), .monitor-table :deep(.el-tag) { max-width: 100%; white-space: normal; overflow-wrap: anywhere; height: auto; line-height: 1.5; padding: 3px 8px; font-weight: 600; }
.monitor-row-check:focus-visible, .monitor-results :focus-visible, .monitor-review:focus-visible { outline: 2px solid var(--workbench-focus); outline-offset: 3px; }
.monitor-table-panel { min-width: 0; overflow: hidden; border: 1px solid var(--workbench-border); border-radius: var(--workbench-radius); background: var(--workbench-panel); }
.monitor-table-scroll { max-height: min(65vh, 720px); overflow: auto; }
.monitor-table-scroll:focus-visible { outline-offset: -2px; }
.monitor-table { width: 100%; border-collapse: separate; border-spacing: 0; text-align: start; font-size: var(--workbench-font-body); }
.monitor-table th { position: sticky; top: 0; z-index: 1; padding: 12px; text-align: start; border-bottom: 1px solid var(--workbench-border); color: var(--workbench-text-muted); background: var(--workbench-panel-muted); font-size: var(--workbench-font-meta); font-weight: 600; }
.monitor-table td { padding: 12px; overflow-wrap: anywhere; border-bottom: 1px solid var(--workbench-border); vertical-align: middle; }
.monitor-table tbody tr:last-child td { border-bottom: 0; }
.monitor-table tbody tr:is(:hover, :focus-within) { background: var(--workbench-panel-hover); }
.monitor-table tbody tr:has(.monitor-row-check:checked) { background: var(--workbench-accent-soft); }
.monitor-job-cell { width: 26%; }
.monitor-job-heading { display: flex; align-items: center; gap: 8px; }
.monitor-row-check { flex: none; width: 16px; height: 16px; margin: 0; accent-color: var(--workbench-accent); }
.monitor-status-cell { width: 18%; }
.monitor-job-cell a { display: block; overflow-wrap: anywhere; color: var(--workbench-accent); font-weight: 600; text-underline-offset: 3px; }
.monitor-job-cell a:focus-visible { outline: 2px solid var(--workbench-focus); outline-offset: 3px; }
.monitor-run-id { display: block; margin-top: 4px; overflow-wrap: anywhere; user-select: all; color: var(--workbench-text-muted); font-family: 'IBM Plex Mono', 'Cascadia Code', Consolas, monospace; font-size: var(--workbench-font-meta); }
.monitor-number, .monitor-table time { font-variant-numeric: tabular-nums; }
.monitor-duration { white-space: nowrap; font-family: 'IBM Plex Mono', 'Cascadia Code', Consolas, monospace; font-weight: 600; }
.monitor-table time { overflow-wrap: normal; }
.monitor-run-times > div { display: flex; gap: 8px; align-items: baseline; }
.monitor-run-times > div + div { margin-top: 4px; }
.monitor-run-times > div > span:first-child { flex: none; color: var(--workbench-text-muted); font-size: var(--workbench-font-meta); }
.monitor-table .monitor-empty { height: 180px; color: var(--workbench-text-muted); text-align: center; }
.monitor-pagination { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 12px; padding: 10px 14px; border-top: 1px solid var(--workbench-border); }
.monitor-pagination > span { color: var(--workbench-text-muted); font-size: var(--workbench-font-meta); font-variant-numeric: tabular-nums; }
/* Available width also changes when the navigation rail expands. */
@container (max-width: 980px) {
  .monitor-table { table-layout: fixed; }
  .monitor-table thead { position: absolute; width: 1px; height: 1px; overflow: hidden; clip-path: inset(50%); }
  .monitor-table tbody { display: block; }
  .monitor-table tbody tr {
    display: grid;
    grid-template-columns: repeat(2, minmax(0, 1fr));
    align-items: baseline;
    gap: 8px 16px;
    padding: 16px;
  }
  .monitor-table tbody tr + tr { border-top: 1px solid var(--workbench-border); }
  .monitor-table td { width: auto; min-width: 0; padding: 0; border: 0; }
  .monitor-table [data-label], .monitor-run-times > div { display: flex; justify-content: space-between; gap: 8px; align-items: baseline; }
  .monitor-table [data-label]::before { content: attr(data-label); color: var(--workbench-text-muted); font: 500 var(--workbench-font-meta)/1.5 var(--el-font-family); }
  .monitor-table .monitor-empty { display: grid; place-items: center; grid-column: 1 / -1; }
  .monitor-status-cell { text-align: end; }
  .monitor-table .monitor-duration { grid-column: 1 / -1; padding-top: 8px; border-top: 1px solid var(--workbench-border); }
}
@container (max-width: 640px) {
  .monitor-filters { grid-template-columns: minmax(0, 1fr) auto; gap: 8px; padding: 12px; }
  .monitor-search-field { grid-column: 1 / -1; }
  .monitor-table tbody tr { grid-template-columns: minmax(0, 1fr); gap: 8px; padding: 12px; }
  .monitor-status-cell { text-align: start; }
  .monitor-results li { align-items: flex-start; flex-direction: column; }
  .monitor-results li > a:first-child { flex: none; }
  .monitor-pagination { padding: 12px; gap: 8px; }
}
@container (max-width: 360px) {
  .monitor-filters { grid-template-columns: minmax(0, 1fr); }
}
@media (max-height: 600px) {
  .monitor-table-scroll { max-height: none; }
}
</style>

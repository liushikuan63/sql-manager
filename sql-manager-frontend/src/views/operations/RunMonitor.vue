<template>
  <section class="run-monitor" aria-labelledby="run-monitor-title">
    <header class="monitor-heading">
      <h1 id="run-monitor-title">{{ t('operations.title') }}</h1>
      <el-button native-type="button" :loading="loading" @click="loadRuns">{{ t('common.refresh') }}</el-button>
    </header>

    <form class="monitor-filters" role="search" :aria-label="t('operations.filters')" @submit.prevent="applyFilters">
      <div class="monitor-field monitor-search-field">
        <label for="monitor-query">{{ t('operations.query') }}</label>
        <input id="monitor-query" v-model="query" type="search" maxlength="120" :placeholder="t('operations.queryPlaceholder')" />
      </div>
      <div class="monitor-field monitor-status-field">
        <label for="monitor-status">{{ t('common.status') }}</label>
        <select id="monitor-status" v-model="status" @change="applyFilters">
          <option value="">{{ t('common.all') }}</option>
          <option v-for="value in runStatuses" :key="value" :value="value">{{ statusLabel(value) }}</option>
        </select>
      </div>
      <el-button native-type="submit" type="primary" :loading="loading">{{ t('common.search') }}</el-button>
    </form>

    <p v-if="error" class="monitor-error" role="alert">{{ error }}</p>
    <div v-if="selectedRunIds.length > 0" class="batch-action-bar" data-testid="run-batch-bar">
      <span>{{ t('batch.selectedCount', { count: selectedRunIds.length }) }}</span>
      <el-button
        v-if="userStore.canOperate"
        size="small"
        type="warning"
        :loading="batchRunning"
        data-testid="run-batch-cancel-btn"
        @click="batchCancelSelectedRuns"
      >
        {{ t('batch.cancelActiveRuns') }}
      </el-button>
      <el-button size="small" text @click="selectedRunIds = []">{{ t('batch.clearSelection') }}</el-button>
    </div>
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
                <input
                  v-if="userStore.canOperate"
                  type="checkbox"
                  class="monitor-row-check"
                  :checked="selectedRunIds.includes(row.id)"
                  :aria-label="t('batch.selectItem')"
                  @change="toggleRunSelection(row.id, $event.target.checked)"
                />
                <router-link :to="runLocation(row)" :aria-label="t('operations.openRun', { name: row.flowName || row.flowId })" :title="row.flowName || row.flowId">{{ row.flowName || row.flowId }}</router-link>
                <code class="monitor-run-id" :title="row.id">{{ shortId(row.id) }}</code>
              </td>
              <td><el-tag size="small" :type="statusType(row.status)">{{ statusLabel(row.status) }}</el-tag></td>
              <td class="monitor-number">{{ row.versionNo == null ? '—' : `v${row.versionNo}` }}</td>
              <td class="monitor-number">{{ row.createBy ?? '—' }}</td>
              <td><time v-if="validTime(row.createTime)" :datetime="row.createTime" :title="row.createTime">{{ timeLabel(row.createTime) }}</time><span v-else>—</span></td>
              <td class="monitor-run-times">
                <div><span>{{ t('operations.started') }}</span><time v-if="validTime(row.startTime)" :datetime="row.startTime" :title="row.startTime">{{ timeLabel(row.startTime) }}</time><span v-else>—</span></div>
                <div v-if="validTime(row.endTime)"><span>{{ t('operations.ended') }}</span><time :datetime="row.endTime" :title="row.endTime">{{ timeLabel(row.endTime) }}</time></div>
              </td>
              <td class="monitor-number monitor-duration">{{ durationLabel(row) }}</td>
            </tr>
            <tr v-if="records.length === 0">
              <td colspan="7" class="monitor-empty" role="status">{{ loading ? t('operations.loading') : error ? t('common.loadingFailed') : t('operations.empty') }}</td>
            </tr>
          </tbody>
        </table>
      </div>
      <footer class="monitor-pagination">
        <span>{{ t('operations.total', { total }) }}</span>
        <el-pagination :current-page="page" :page-size="pageSize" :total="total" layout="prev, pager, next" :pager-count="5" :disabled="loading" @current-change="changePage" />
      </footer>
    </div>
  </section>
</template>

<script setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { useUserStore } from '@/stores/user'
import { getEtlRuns } from '@/api/etl'
import { errorText } from '@/views/jobs/flowDefinition'

const { t, te, locale } = useI18n()
const userStore = useUserStore()
const runStatuses = ['QUEUED', 'STARTING', 'RUNNING', 'COMMITTING', 'CANCEL_REQUESTED', 'SUCCEEDED', 'FAILED', 'CANCELLED', 'COMMIT_OUTCOME_UNKNOWN']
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
const batchRunning = ref(false)
function toggleRunSelection(id, checked) {
  if (checked) {
    if (!selectedRunIds.value.includes(id)) selectedRunIds.value.push(id)
  } else {
    selectedRunIds.value = selectedRunIds.value.filter(x => x !== id)
  }
}
async function batchCancelSelectedRuns() {
  if (selectedRunIds.value.length === 0 || batchRunning.value) return
  const targets = records.value.filter(r => selectedRunIds.value.includes(r.id) && (activeStatuses.has(r.status) || r.status === 'QUEUED'))
  if (targets.length === 0) {
    selectedRunIds.value = []
    return
  }
  batchRunning.value = true
  try {
    const etlApi = await import('@/api/etl')
    if (typeof etlApi.cancelEtlRun === 'function') {
      for (const row of targets) {
        try {
          await etlApi.cancelEtlRun(row.id)
        } catch {
          // continue cancelling remaining selected active runs
        }
      }
    }
    selectedRunIds.value = []
    await loadRuns()
  } finally {
    batchRunning.value = false
  }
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
  page.value = 1
  appliedQuery.value = query.value.trim()
  appliedStatus.value = status.value
  loadRuns()
}

async function loadRuns() {
  const sequence = ++request
  stopClock()
  records.value = []
  total.value = 0
  error.value = ''
  if (!userStore.isIdentityReady || userStore.token !== localStorage.getItem('token')) {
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
      || result.page !== requestedPage || result.pageSize !== pageSize || result.records.length > pageSize) {
      throw new Error(t('jobs.invalidResponse'))
    }
    const lastPage = Math.max(1, Math.ceil(result.total / pageSize))
    if (requestedPage > lastPage) {
      page.value = lastPage
      loadRuns()
      return
    }
    records.value = result.records
    total.value = result.total
    now.value = Date.now()
    if (records.value.some(row => activeStatuses.has(row.status) && validTime(row.startTime) && !validTime(row.endTime))) {
      clock = setInterval(() => { now.value = Date.now() }, 1000)
    }
  } catch (failure) {
    if (current()) error.value = errorText(failure, t('common.loadingFailed'))
  } finally {
    if (!disposed && sequence === request) loading.value = false
  }
}

function changePage(value) {
  if (loading.value || value === page.value) return
  page.value = value
  loadRuns()
}

function statusLabel(value) {
  return te(`jobs.status.${value}`) ? t(`jobs.status.${value}`) : value || t('common.unknown')
}

function statusType(value) {
  if (value === 'SUCCEEDED') return 'success'
  if (value === 'FAILED') return 'danger'
  if (value === 'COMMITTING' || value === 'COMMIT_OUTCOME_UNKNOWN' || value === 'CANCEL_REQUESTED') return 'warning'
  return 'info'
}

function shortId(value) {
  const id = String(value || '')
  return id.length > 16 ? `${id.slice(0, 8)}…${id.slice(-4)}` : id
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
  if (event.key === 'token' || event.key === null) loadRuns()
}
window.addEventListener('storage', storageChanged)

watch(() => [userStore.token, userStore.sessionRevision, userStore.isIdentityReady, userStore.userRole, userStore.userInfo.id], () => {
  query.value = ''
  status.value = ''
  appliedQuery.value = ''
  appliedStatus.value = ''
  page.value = 1
  loadRuns()
}, { immediate: true, flush: 'sync' })

onBeforeUnmount(() => {
  disposed = true
  request++
  stopClock()
  window.removeEventListener('storage', storageChanged)
})
</script>

<style scoped>
.run-monitor { display: grid; gap: 16px; min-width: 0; color: var(--workbench-text); }
.monitor-heading { display: flex; align-items: center; justify-content: space-between; gap: 16px; }
.monitor-heading h1 { margin: 0; font-size: var(--workbench-font-title); line-height: 1.4; }
.monitor-filters { display: flex; align-items: flex-end; flex-wrap: wrap; gap: 12px; }
.monitor-field { display: grid; gap: 6px; min-width: 0; }
.monitor-field label { color: var(--workbench-text-regular); font-size: var(--workbench-font-meta); font-weight: 600; }
.monitor-search-field { flex: 1 1 260px; max-width: 440px; }
.monitor-status-field { flex: 0 1 280px; }
.monitor-field input, .monitor-field select { box-sizing: border-box; width: 100%; min-width: 0; height: 32px; padding: 5px 10px; border: 1px solid var(--workbench-control-border); border-radius: 4px; color: var(--workbench-text); background: var(--workbench-panel); font: inherit; font-size: var(--workbench-font-body); }
.monitor-field input::placeholder { color: var(--workbench-text-muted); }
.monitor-field input:focus-visible, .monitor-field select:focus-visible, .monitor-table-scroll:focus-visible { outline: 2px solid var(--workbench-focus); outline-offset: 2px; }
.monitor-error { margin: 0; padding: 10px 12px; white-space: pre-wrap; overflow-wrap: anywhere; border: 1px solid var(--el-color-danger); border-radius: 4px; color: var(--el-color-danger); background: var(--workbench-panel); }
.monitor-table-panel { min-width: 0; overflow: hidden; border: 1px solid var(--workbench-border); border-radius: var(--workbench-radius); background: var(--workbench-panel); }
.monitor-table-scroll { max-height: min(65vh, 720px); overflow: auto; }
.monitor-table-scroll:focus-visible { outline-offset: -2px; }
.monitor-table { width: 100%; min-width: 1160px; border-collapse: separate; border-spacing: 0; text-align: start; font-size: var(--workbench-font-body); }
.monitor-table th { position: sticky; top: 0; z-index: 1; padding: 11px 14px; border-bottom: 1px solid var(--workbench-border); color: var(--workbench-text-muted); background: var(--workbench-panel-muted); font-size: var(--workbench-font-meta); font-weight: 600; white-space: nowrap; }
.monitor-table td { padding: 10px 14px; border-bottom: 1px solid var(--workbench-border); vertical-align: middle; }
.monitor-table tbody tr:last-child td { border-bottom: 0; }
.monitor-table tbody tr:hover { background: var(--workbench-panel-hover); }
.monitor-job-cell { max-width: 300px; min-width: 220px; }
.monitor-job-cell a { display: block; overflow: hidden; color: var(--workbench-accent); font-weight: 600; text-overflow: ellipsis; white-space: nowrap; text-underline-offset: 3px; }
.monitor-job-cell a:focus-visible { outline: 2px solid var(--workbench-focus); outline-offset: 3px; }
.monitor-run-id { display: block; margin-top: 4px; color: var(--workbench-text-muted); font-family: 'IBM Plex Mono', 'Cascadia Code', Consolas, monospace; font-size: var(--workbench-font-meta); }
.monitor-number, .monitor-table time { font-variant-numeric: tabular-nums; white-space: nowrap; }
.monitor-run-times > div { display: flex; gap: 8px; align-items: baseline; white-space: nowrap; }
.monitor-run-times > div + div { margin-top: 4px; }
.monitor-run-times > div > span:first-child { color: var(--workbench-text-muted); font-size: var(--workbench-font-meta); }
.monitor-table .monitor-empty { height: 180px; color: var(--workbench-text-muted); text-align: center; }
.monitor-pagination { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 12px; padding: 10px 14px; border-top: 1px solid var(--workbench-border); }
.monitor-pagination > span { color: var(--workbench-text-muted); font-size: var(--workbench-font-meta); font-variant-numeric: tabular-nums; }
@media (max-width: 600px) {
  .monitor-search-field, .monitor-status-field { flex-basis: 100%; max-width: none; }
  .monitor-filters > :deep(.el-button) { margin: 0; }
}
@media (max-height: 600px) {
  .monitor-table-scroll { max-height: none; }
}
</style>

<template>
  <section class="schedule-list" aria-labelledby="schedule-title">
    <header class="workbench-heading schedule-heading">
      <h1 id="schedule-title">{{ t('schedules.title') }}</h1>
      <div class="schedule-actions">
        <el-button native-type="button" :icon="Refresh" :loading="loading" @click="load">{{ t('common.refresh') }}</el-button>
        <el-button v-if="canOperate" type="primary" :icon="Plus" @click="openCreate">{{ t('schedules.create') }}</el-button>
      </div>
    </header>

    <form class="schedule-filters" role="search" :aria-label="t('schedules.filters')" @submit.prevent="applyFilters">
      <label for="schedule-query">{{ t('schedules.query') }}</label>
      <input id="schedule-query" v-model="query" type="search" maxlength="120" :placeholder="t('schedules.queryPlaceholder')" />
      <el-button native-type="submit" type="primary" :icon="Search" :loading="loading">{{ t('common.search') }}</el-button>
    </form>

    <el-alert v-if="error" :title="error" type="error" :closable="false" role="alert" />
    <p v-if="dependencyDecision" class="schedule-result" role="status" data-testid="deps-result">{{ t('dfSchedule.result', dependencyDecision) }}</p>
    <el-alert v-if="actionError" :title="actionError" type="error" :closable="false" role="alert" />

    <div v-if="canOperate && selectedSchedules.length > 0" class="batch-action-bar" data-testid="schedule-batch-bar">
      <span role="status">{{ t('batch.selectedCount', { count: selectedSchedules.length }) }}</span>
      <el-button type="success" plain :loading="batchRunning" data-testid="schedule-batch-enable-btn" @click="batchSetScheduleEnabled(true)">
        {{ t('batch.enableSelected') }}
      </el-button>
      <el-button type="warning" plain :loading="batchRunning" data-testid="schedule-batch-disable-btn" @click="batchSetScheduleEnabled(false)">
        {{ t('batch.disableSelected') }}
      </el-button>
      <el-button text @click="clearScheduleSelection">{{ t('batch.clearSelection') }}</el-button>
    </div>

    <el-table v-table-scroll="t('schedules.title')" ref="scheduleTableRef" v-loading="loading" :data="records" :empty-text="t('schedules.empty')" class="schedule-table" @selection-change="onScheduleSelectionChange">
      <el-table-column v-if="canOperate" type="selection" width="44" />
      <el-table-column prop="name" :label="t('schedules.name')" min-width="180" show-overflow-tooltip>
        <template #default="{ row }"><strong class="schedule-name">{{ row.name }}</strong></template>
      </el-table-column>
      <el-table-column :label="t('schedules.enabled')" width="110">
        <template #default="{ row }">
          <el-tag :type="row.enabled ? 'success' : 'info'">
            {{ row.enabled ? t('schedules.enabledYes') : t('schedules.enabledNo') }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column :label="t('schedules.flow')" min-width="170" show-overflow-tooltip>
        <template #default="{ row }">{{ row.flowName || row.flowId }}</template>
      </el-table-column>
      <el-table-column :label="t('schedules.version')" width="120">
        <template #default="{ row }">v{{ row.versionNo }}</template>
      </el-table-column>
      <el-table-column prop="cronExpr" :label="t('schedules.cron')" min-width="160" show-overflow-tooltip>
        <template #default="{ row }"><code>{{ row.cronExpr }}</code></template>
      </el-table-column>
      <el-table-column prop="timezone" :label="t('schedules.timezone')" width="170" show-overflow-tooltip />
      <el-table-column :label="t('schedules.misfirePolicy')" width="170" show-overflow-tooltip>
        <template #default="{ row }">{{ policyLabel(row.misfirePolicy) }}</template>
      </el-table-column>
      <el-table-column :label="t('schedules.overlapPolicy')" width="150" show-overflow-tooltip>
        <template #default="{ row }">{{ policyLabel(row.overlapPolicy) }}</template>
      </el-table-column>
      <el-table-column prop="updateTime" :label="t('schedules.updatedAt')" min-width="200">
        <template #default="{ row }">{{ formatTime(row.updateTime) }}</template>
      </el-table-column>
      <el-table-column v-if="canOperate" :label="t('schedules.actions')" width="276" fixed="right">
        <template #default="{ row }">
          <div class="row-actions" role="group" :aria-label="row.name">
            <el-button link :type="row.enabled ? 'warning' : 'success'" @click="toggle(row)">{{ row.enabled ? t('schedules.disable') : t('schedules.enable') }}</el-button>
            <el-button link type="primary" data-testid="schedule-deps-btn" @click="openDependencies(row)">{{ t('schedules.dependencies.action') }}</el-button>
            <el-button link type="primary" data-testid="schedule-backfill-btn" @click="openBackfill(row)">{{ t('schedules.backfill.action') }}</el-button>
          </div>
        </template>
      </el-table-column>
    </el-table>

    <footer class="schedule-pagination">
      <span>{{ t('schedules.total', { total }) }}</span>
      <el-pagination :current-page="page" :page-size="pageSize" :total="total" layout="prev, pager, next"
                     :pager-count="5" :disabled="loading" @current-change="changePage" />
    </footer>

    <el-dialog v-model="dialogVisible" class="workbench-form-dialog" :title="t('schedules.createTitle')" width="min(720px, 94vw)">
      <el-alert v-if="actionError" class="dialog-error" :title="actionError" type="error" :closable="false" />
      <el-form class="schedule-form" label-position="top" @submit.prevent>
        <el-form-item class="full-row" :label="t('schedules.form.name')">
          <el-input v-model="form.name" maxlength="120" />
        </el-form-item>
        <el-form-item :label="t('schedules.form.flowId')">
          <el-input v-model="form.flowId" maxlength="36" list="schedule-flow-options" @change="onFlowSelected" />
          <datalist id="schedule-flow-options">
            <option v-for="flowItem in availableFlows" :key="flowItem.id" :value="flowItem.id">{{ flowItem.name }} ({{ flowItem.id }})</option>
          </datalist>
        </el-form-item>
        <el-form-item :label="t('schedules.form.versionId')">
          <el-input v-model="form.versionId" maxlength="36" list="schedule-version-options" />
          <datalist id="schedule-version-options">
            <option v-for="ver in availableVersions" :key="ver.id" :value="ver.id">v{{ ver.versionNo }} ({{ ver.id }})</option>
          </datalist>
        </el-form-item>
        <el-form-item :label="t('schedules.form.cronExpr')">
          <el-input v-model="form.cronExpr" maxlength="128" />
        </el-form-item>
        <el-form-item :label="t('schedules.form.timezone')">
          <el-input v-model="form.timezone" maxlength="64" list="schedule-timezone-options" />
          <datalist id="schedule-timezone-options">
            <option value="Asia/Shanghai" />
            <option value="UTC" />
            <option value="Asia/Tokyo" />
            <option value="America/New_York" />
            <option value="Europe/London" />
          </datalist>
        </el-form-item>
        <el-form-item :label="t('schedules.form.misfirePolicy')">
          <el-select v-model="form.misfirePolicy">
            <el-option v-for="value in misfirePolicies" :key="value" :label="policyLabel(value)" :value="value" />
          </el-select>
        </el-form-item>
        <el-form-item :label="t('schedules.form.maxCatchupSlots')">
          <el-input-number v-model="form.maxCatchupSlots" :min="1" :max="100" />
        </el-form-item>
        <el-form-item :label="t('schedules.form.misfireGraceSeconds')">
          <el-input-number v-model="form.misfireGraceSeconds" :min="0" :max="86400" />
        </el-form-item>
        <el-form-item :label="t('schedules.form.overlapPolicy')">
          <el-select v-model="form.overlapPolicy">
            <el-option v-for="value in overlapPolicies" :key="value" :label="policyLabel(value)" :value="value" />
          </el-select>
        </el-form-item>
        <el-form-item class="full-row retry-field" :label="t('schedules.form.retryMaxRetries')">
          <el-input-number v-model="form.retryMaxRetries" :min="0" :max="10" :precision="0" aria-describedby="schedule-retry-scope" />
          <p id="schedule-retry-scope" class="retry-scope">{{ t('schedules.form.retryScope') }}</p>
        </el-form-item>
        <template v-if="form.retryMaxRetries > 0">
          <el-form-item class="full-row" :label="t('schedules.form.retryBackoffMode')">
            <el-select v-model="form.retryBackoffMode">
              <el-option value="EXPONENTIAL" :label="t('schedules.backoff.EXPONENTIAL')" />
              <el-option value="LINEAR" :label="t('schedules.backoff.LINEAR')" />
              <el-option value="FIXED" :label="t('schedules.backoff.FIXED')" />
            </el-select>
          </el-form-item>
          <el-form-item :label="t('schedules.form.retryInitialDelayMs')">
            <el-input-number v-model="form.retryInitialDelayMs" :min="1000" :max="3600000" :step="1000" :precision="0" />
          </el-form-item>
          <el-form-item :label="t('schedules.form.retryMaxDelayMs')">
            <el-input-number v-model="form.retryMaxDelayMs" data-testid="retry-max-delay" :min="form.retryInitialDelayMs || 1000" :max="86400000" :step="5000" :precision="0" />
          </el-form-item>
        </template>
        <el-form-item class="full-row json-field" :label="t('schedules.form.parameters')">
          <el-input v-model="form.parametersText" type="textarea" :rows="4" :placeholder="t('schedules.form.parametersPlaceholder')" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">{{ t('common.cancel') }}</el-button>
        <el-button type="primary" :loading="saving" @click="submitCreate">{{ t('common.confirm') }}</el-button>
      </template>
    </el-dialog>

    <ScheduleDependencyDialog v-if="canOperate" ref="dependencies" :schedules="records" @saved="dependenciesSaved" />

    <el-dialog v-model="backfillDialogVisible" class="workbench-form-dialog" :title="t('schedules.backfill.title')" width="min(640px, 94vw)">
      <el-alert v-if="backfillError" class="dialog-error" :title="backfillError" type="error" :closable="false" />
      <p v-if="activeSchedule" class="dialog-hint">
        <strong>{{ activeSchedule.name }}</strong>
        <span><code>{{ activeSchedule.cronExpr }}</code> · {{ activeSchedule.timezone }}</span>
      </p>
      <el-form class="schedule-form" label-position="top">
        <el-form-item :label="t('schedules.backfill.from')">
          <el-input v-model="backfillForm.from" placeholder="2026-12-01T00:00:00Z" />
        </el-form-item>
        <el-form-item :label="t('schedules.backfill.to')">
          <el-input v-model="backfillForm.to" placeholder="2026-12-02T00:00:00Z" />
        </el-form-item>
      </el-form>
      <div v-if="backfillPreview" class="backfill-result" data-testid="backfill-preview-box">
        <el-alert
          :type="backfillPreview.dryRun ? 'info' : 'success'"
          :closable="false"
          :title="backfillPreview.dryRun
            ? t('schedules.backfill.previewSummary', { considered: backfillPreview.considered, wouldCreate: backfillPreview.wouldCreate ?? backfillPreview.considered, skippedGap: backfillPreview.skippedGap ?? 0 })
            : t('schedules.backfill.executedSummary', { created: backfillPreview.created, existing: backfillPreview.existing, skippedGap: backfillPreview.skippedGap ?? 0 })"
        />
        <el-table v-if="Array.isArray(backfillPreview.slots) && backfillPreview.slots.length" v-table-scroll="t('schedules.backfill.title')" :data="backfillPreview.slots" size="small" max-height="200" style="margin-top: 8px">
          <el-table-column prop="plannedAt" :label="t('schedules.backfill.plannedAt')" min-width="180" />
          <el-table-column prop="localPlannedAt" :label="t('schedules.backfill.localPlannedAt')" min-width="160" />
          <el-table-column prop="status" :label="t('common.status')" width="130" />
        </el-table>
      </div>
      <template #footer>
        <div class="backfill-actions">
          <el-button @click="backfillDialogVisible = false">{{ t('common.close') }}</el-button>
          <el-button type="primary" plain :loading="backfillRunning" data-testid="backfill-dryrun-btn" @click="runBackfill(true)">{{ t('schedules.backfill.dryRun') }}</el-button>
          <el-button type="warning" :loading="backfillRunning" data-testid="backfill-confirm-btn" @click="runBackfill(false)">{{ t('schedules.backfill.execute') }}</el-button>
        </div>
      </template>
    </el-dialog>
  </section>
</template>

<script setup>
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { Plus, Refresh, Search } from '@element-plus/icons-vue'
import { useUserStore } from '@/stores/user'
import {
  backfillSchedule,
  createSchedule,
  disableSchedule,
  enableSchedule,
  getSchedules
} from '@/api/schedule'
import ScheduleDependencyDialog from './ScheduleDependencyDialog.vue'

const { t } = useI18n()
const userStore = useUserStore()
const misfirePolicies = ['SKIP', 'RUN_ONCE', 'CATCH_UP']
const overlapPolicies = ['SKIP', 'ALLOW']
const records = ref([])
const total = ref(0)
const page = ref(1)
const pageSize = 20
const loading = ref(false)
const error = ref('')
const actionError = ref('')
const query = ref('')
const appliedQuery = ref('')
const dialogVisible = ref(false)
const saving = ref(false)
const availableFlows = ref([])
const availableVersions = ref([])
const activeSchedule = ref(null)
const dependencies = ref(null)
const dependencyDecision = ref(null)
const backfillDialogVisible = ref(false)
const backfillRunning = ref(false)
const backfillError = ref('')
const scheduleTableRef = ref(null)
const selectedSchedules = ref([])
const batchRunning = ref(false)
function onScheduleSelectionChange(rows) {
  selectedSchedules.value = Array.isArray(rows) ? rows : []
}
function clearScheduleSelection() {
  selectedSchedules.value = []
  scheduleTableRef.value?.clearSelection?.()
}
async function batchSetScheduleEnabled(targetEnabled) {
  if (!canOperate.value || !selectedSchedules.value.length || batchRunning.value) return
  const changes = selectedSchedules.value.filter(row => Boolean(row.enabled) !== targetEnabled)
  const revision = userStore.sessionRevision
  const active = () => !disposed && canOperate.value && revision === userStore.sessionRevision && userStore.token === localStorage.getItem('token')
  batchRunning.value = true
  actionError.value = ''
  let completed = 0
  try {
    for (const row of changes) {
      if (!active()) return
      await (targetEnabled ? enableSchedule : disableSchedule)(row.id)
      completed++
    }
  } catch (err) {
    if (active()) actionError.value = t('schedules.partialBatch', {
      completed, name: changes[completed].name || changes[completed].id,
      remaining: changes.length - completed - 1, reason: failureText(err, t('common.operationFailed'))
    })
  } finally {
    if (active()) {
      clearScheduleSelection()
      await load()
    }
    batchRunning.value = false
  }
}
const backfillPreview = ref(null)
const backfillForm = reactive({ from: '', to: '' })
const form = reactive({
  name: '', flowId: '', versionId: '', cronExpr: '0 0 2 * * *', timezone: 'Asia/Shanghai',
  misfirePolicy: 'SKIP', maxCatchupSlots: 10, misfireGraceSeconds: 60, overlapPolicy: 'SKIP',
  retryMaxRetries: 0, retryBackoffMode: 'EXPONENTIAL', retryInitialDelayMs: 5000, retryMaxDelayMs: 300000,
  parametersText: ''
})
let request = 0
let disposed = false

const canOperate = computed(() => userStore.canOperate)

function failureText(failure, fallback) {
  return failure?.response?.data?.message || failure?.message || fallback
}

function formatTime(value) {
  if (!value) return '-'
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? String(value) : date.toLocaleString()
}

async function load() {
  const sequence = ++request
  records.value = []
  total.value = 0
  error.value = ''
  if (!userStore.isIdentityReady || userStore.token !== localStorage.getItem('token')) {
    loading.value = false
    return
  }
  const current = () => !disposed && sequence === request && userStore.isIdentityReady
  loading.value = true
  try {
    const result = await getSchedules({
      page: page.value,
      pageSize,
      ...(appliedQuery.value ? { query: appliedQuery.value } : {})
    })
    if (!current()) return
    if (!result || !Array.isArray(result.records) || !Number.isInteger(result.total) || result.total < 0
      || result.page !== page.value || result.pageSize !== pageSize) {
      throw new Error(t('schedules.invalidResponse'))
    }
    records.value = result.records
    total.value = result.total
  } catch (failure) {
    if (current()) error.value = failureText(failure, t('common.loadingFailed'))
  } finally {
    if (!disposed && sequence === request) loading.value = false
  }
}

function applyFilters() {
  page.value = 1
  appliedQuery.value = query.value.trim()
  load()
}

function changePage(value) {
  if (loading.value || value === page.value) return
  page.value = value
  load()
}

let flowRequest = 0
async function openCreate() {
  if (!canOperate.value || saving.value) return
  const seq = ++flowRequest
  const current = () => !disposed && seq === flowRequest && dialogVisible.value && canOperate.value
  actionError.value = ''
  dialogVisible.value = true
  if (form.flowId) void onFlowSelected()
  try {
    const { getFlows } = await import('@/api/etl')
    if (!current()) return
    const res = await getFlows({ page: 1, pageSize: 100 })
    if (!current()) return
    availableFlows.value = Array.isArray(res?.records) ? res.records : (Array.isArray(res?.data?.records) ? res.data.records : [])
  } catch {
    if (current()) availableFlows.value = []
  }
}

let versionRequest = 0
// Input changes before the datalist commits a selection. Never carry a version across flows.
watch(() => form.flowId, () => {
  versionRequest++
  form.versionId = ''
  availableVersions.value = []
}, { flush: 'sync' })
watch(dialogVisible, open => {
  if (!open) {
    flowRequest++
    versionRequest++
  }
}, { flush: 'sync' })

async function onFlowSelected() {
  const flowId = form.flowId
  const seq = ++versionRequest
  const current = () => !disposed && seq === versionRequest && dialogVisible.value && canOperate.value
  if (!flowId || !current()) return
  try {
    const { getFlowVersions } = await import('@/api/etl')
    if (!current()) return
    const res = await getFlowVersions(flowId)
    if (!current()) return
    const list = Array.isArray(res?.records) ? res.records : (Array.isArray(res?.versions) ? res.versions : (Array.isArray(res) ? res : []))
    availableVersions.value = list
    if (!form.versionId && list.length) form.versionId = list[0].id
  } catch {
    if (current()) availableVersions.value = []
  }
}

function openDependencies(row) {
  dependencyDecision.value = null
  dependencies.value?.open(row)
}

function dependenciesSaved(decision) {
  dependencyDecision.value = decision
  load()
}

function openBackfill(row) {
  activeSchedule.value = row
  backfillError.value = ''
  backfillPreview.value = null
  const now = new Date()
  const dayAgo = new Date(now.getTime() - 24 * 3600 * 1000)
  backfillForm.from = dayAgo.toISOString().slice(0, 19) + 'Z'
  backfillForm.to = new Date(now.getTime() - 60 * 1000).toISOString().slice(0, 19) + 'Z'
  backfillDialogVisible.value = true
}

async function runBackfill(dryRun) {
  if (!activeSchedule.value) return
  backfillRunning.value = true
  backfillError.value = ''
  try {
    const res = await backfillSchedule(activeSchedule.value.id, {
      from: backfillForm.from.trim(),
      to: backfillForm.to.trim(),
      dryRun
    })
    backfillPreview.value = res?.data || res || null
  } catch (failure) {
    backfillError.value = failureText(failure, t('schedules.backfill.failed'))
  } finally {
    backfillRunning.value = false
  }
}

async function submitCreate() {
  if (saving.value || !canOperate.value) return
  actionError.value = ''
  if (!form.flowId.trim() || !form.versionId.trim()) {
    actionError.value = t('schedules.selectVersion')
    return
  }
  let parameters
  if (form.parametersText.trim()) {
    try {
      parameters = JSON.parse(form.parametersText)
      if (!parameters || typeof parameters !== 'object' || Array.isArray(parameters)) {
        actionError.value = t('schedules.invalidParameters')
        return
      }
    } catch {
      actionError.value = t('schedules.invalidParameters')
      return
    }
  }
  // Omitting retryPolicy selects the legacy scheduler's uncapped retries.
  const retryPolicy = form.retryMaxRetries > 0 ? {
    maxRetries: form.retryMaxRetries,
    backoffMode: form.retryBackoffMode,
    initialDelayMs: form.retryInitialDelayMs,
    maxDelayMs: form.retryMaxDelayMs
  } : { maxRetries: 0 }
  saving.value = true
  try {
    await createSchedule({
      name: form.name,
      flowId: form.flowId,
      versionId: form.versionId,
      cronExpr: form.cronExpr,
      timezone: form.timezone,
      misfirePolicy: form.misfirePolicy,
      maxCatchupSlots: form.maxCatchupSlots,
      misfireGraceSeconds: form.misfireGraceSeconds,
      overlapPolicy: form.overlapPolicy,
      retryPolicy,
      ...(parameters === undefined ? {} : { parameters })
    })
    dialogVisible.value = false
    await load()
  } catch (failure) {
    actionError.value = failureText(failure, t('schedules.createFailed'))
  } finally {
    saving.value = false
  }
}

async function toggle(row) {
  actionError.value = ''
  try {
    if (row.enabled) await disableSchedule(row.id)
    else await enableSchedule(row.id)
    await load()
  } catch (failure) {
    actionError.value = failureText(failure, t('schedules.toggleFailed'))
  }
}

function policyLabel(value) {
  if (!value) return '—'
  const key = `schedules.policies.${value}`
  return t(key)
}

function storageChanged(event) {
  if (event.key === 'token' || event.key === null) load()
}
window.addEventListener('storage', storageChanged)

watch(() => [userStore.token, userStore.sessionRevision, userStore.isIdentityReady, userStore.userRole, userStore.userInfo.id], () => {
  dependencyDecision.value = null
  dialogVisible.value = false
  form.flowId = ''
  availableFlows.value = []
  clearScheduleSelection()
  query.value = ''
  appliedQuery.value = ''
  page.value = 1
  load()
}, { immediate: true, flush: 'sync' })

onBeforeUnmount(() => {
  disposed = true
  request++
  window.removeEventListener('storage', storageChanged)
})
</script>

<style scoped>
.schedule-list {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: var(--workbench-space-2);
  color: var(--workbench-text);
  overflow-wrap: anywhere;
}
.schedule-heading { margin-bottom: 0; }
.schedule-heading .schedule-actions { flex: 0 1 auto; }
.schedule-actions, .row-actions, .backfill-actions, .batch-action-bar, .schedule-pagination {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--workbench-space-1);
}
.schedule-actions .el-button, .row-actions .el-button, .backfill-actions .el-button,
.batch-action-bar .el-button { margin: 0; }
.row-actions .el-button { min-height: 30px; }
.backfill-actions { justify-content: flex-end; }
.schedule-filters {
  display: grid;
  grid-template-columns: minmax(0, 420px) max-content;
  gap: var(--workbench-space-1);
  padding: var(--workbench-space-2);
  background: var(--workbench-panel);
  border: 1px solid var(--workbench-border);
  border-radius: var(--workbench-radius);
}
.schedule-filters label {
  grid-column: 1 / -1;
  color: var(--workbench-text-regular);
  font-size: var(--workbench-font-meta);
  font-weight: 600;
}
.schedule-filters input {
  min-width: 0;
  height: 32px;
  padding: 5px 10px;
  border: 1px solid var(--workbench-control-border);
  border-radius: var(--el-border-radius-base);
  color: var(--workbench-text);
  background: var(--workbench-panel);
  text-overflow: ellipsis;
}
.schedule-filters input::placeholder { color: var(--workbench-text-muted); }
.schedule-filters input:hover { border-color: var(--workbench-accent); }
.batch-action-bar { margin: 0; }
.batch-action-bar [role="status"], .schedule-name { font-weight: 600; color: var(--workbench-text); }
.schedule-table { border: 1px solid var(--workbench-border); border-radius: var(--workbench-radius); }
.schedule-pagination {
  justify-content: space-between;
  color: var(--workbench-text-muted);
  font-size: var(--workbench-font-meta);
}
.schedule-result, .dialog-hint {
  padding: 12px var(--workbench-space-2);
  border-radius: var(--workbench-radius);
  background: var(--workbench-accent-soft);
  color: var(--workbench-text-regular);
  overflow-wrap: anywhere;
}
.dialog-hint strong { display: block; color: var(--workbench-text); }
.dialog-hint, .dialog-error { margin-bottom: var(--workbench-space-2); }
.schedule-form {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 246px), 1fr));
  align-items: end;
  gap: var(--workbench-space-2);
}
.schedule-form .el-form-item { margin: 0; min-width: 0; }
.schedule-form :deep(.el-form-item__label) { height: auto; line-height: 1.5; }
.schedule-form .el-input-number { width: 100%; }
.schedule-form .full-row { grid-column: 1 / -1; }
.retry-field :deep(.el-form-item__content) { gap: var(--workbench-space-1) var(--workbench-space-2); }
.retry-field .el-input-number { flex: 0 1 164px; }
.retry-scope { flex: 1 1 280px; font-size: 13px; line-height: 1.5; color: var(--workbench-text-muted); }
.json-field :deep(textarea), code {
  font-family: 'IBM Plex Mono', 'Cascadia Code', Consolas, monospace;
  font-size: 13px;
}
.backfill-result { margin-top: var(--workbench-space-2); }
@media (max-width: 480px) {
  .schedule-filters { grid-template-columns: minmax(0, 1fr); padding: 12px; }
  .schedule-actions, .backfill-actions { width: 100%; }
  .schedule-actions .el-button, .backfill-actions .el-button { flex: 1 0 auto; }
}
</style>

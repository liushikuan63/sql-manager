<template>
  <section class="schedule-list" aria-labelledby="schedule-title">
    <header class="schedule-heading">
      <h1 id="schedule-title">{{ t('schedules.title') }}</h1>
      <div class="schedule-actions">
        <el-button native-type="button" :loading="loading" @click="load">{{ t('common.refresh') }}</el-button>
        <el-button v-if="canOperate" type="primary" @click="openCreate">{{ t('schedules.create') }}</el-button>
      </div>
    </header>

    <form class="schedule-filters" role="search" :aria-label="t('schedules.filters')" @submit.prevent="applyFilters">
      <label for="schedule-query">{{ t('schedules.query') }}</label>
      <input id="schedule-query" v-model="query" type="search" maxlength="120" :placeholder="t('schedules.queryPlaceholder')" />
      <el-button native-type="submit" type="primary" :loading="loading">{{ t('common.search') }}</el-button>
    </form>

    <el-alert v-if="error" :title="error" type="error" :closable="false" role="alert" />
    <el-alert v-if="actionError" :title="actionError" type="error" :closable="false" role="alert" />

    <div v-if="canOperate && selectedSchedules.length > 0" class="batch-action-bar" data-testid="schedule-batch-bar">
      <span>{{ t('batch.selectedCount', { count: selectedSchedules.length }) }}</span>
      <el-button size="small" type="success" :loading="batchRunning" data-testid="schedule-batch-enable-btn" @click="batchSetScheduleEnabled(true)">
        {{ t('batch.enableSelected') }}
      </el-button>
      <el-button size="small" type="warning" :loading="batchRunning" data-testid="schedule-batch-disable-btn" @click="batchSetScheduleEnabled(false)">
        {{ t('batch.disableSelected') }}
      </el-button>
      <el-button size="small" text @click="clearScheduleSelection">{{ t('batch.clearSelection') }}</el-button>
    </div>

    <el-table ref="scheduleTableRef" v-loading="loading" :data="records" :empty-text="t('schedules.empty')" class="schedule-table" @selection-change="onScheduleSelectionChange">
      <el-table-column v-if="canOperate" type="selection" width="44" />
      <el-table-column prop="name" :label="t('schedules.name')" min-width="160" />
      <el-table-column :label="t('schedules.flow')" min-width="170">
        <template #default="{ row }">{{ row.flowName || row.flowId }}</template>
      </el-table-column>
      <el-table-column :label="t('schedules.version')" width="100">
        <template #default="{ row }">v{{ row.versionNo }}</template>
      </el-table-column>
      <el-table-column prop="cronExpr" :label="t('schedules.cron')" min-width="140" />
      <el-table-column prop="timezone" :label="t('schedules.timezone')" width="150" />
      <el-table-column :label="t('schedules.misfirePolicy')" width="140">
        <template #default="{ row }">{{ policyLabel(row.misfirePolicy) }}</template>
      </el-table-column>
      <el-table-column :label="t('schedules.overlapPolicy')" width="140">
        <template #default="{ row }">{{ policyLabel(row.overlapPolicy) }}</template>
      </el-table-column>
      <el-table-column :label="t('schedules.enabled')" width="110">
        <template #default="{ row }">
          <el-tag size="small" :type="row.enabled ? 'success' : 'info'">
            {{ row.enabled ? t('schedules.enabledYes') : t('schedules.enabledNo') }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="updateTime" :label="t('schedules.updatedAt')" min-width="180">
        <template #default="{ row }">{{ formatTime(row.updateTime) }}</template>
      </el-table-column>
      <el-table-column v-if="canOperate" :label="t('schedules.actions')" width="280">
        <template #default="{ row }">
          <el-button link type="primary" @click="toggle(row)">{{ row.enabled ? t('schedules.disable') : t('schedules.enable') }}</el-button>
          <el-button link type="primary" data-testid="schedule-deps-btn" @click="openDependencies(row)">{{ t('schedules.dependencies.action') }}</el-button>
          <el-button link type="warning" data-testid="schedule-backfill-btn" @click="openBackfill(row)">{{ t('schedules.backfill.action') }}</el-button>
        </template>
      </el-table-column>
    </el-table>

    <footer class="schedule-pagination">
      <span>{{ t('schedules.total', { total }) }}</span>
      <el-pagination :current-page="page" :page-size="pageSize" :total="total" layout="prev, pager, next"
                     :pager-count="5" :disabled="loading" @current-change="changePage" />
    </footer>

    <el-dialog v-model="dialogVisible" :title="t('schedules.createTitle')" width="640px">
      <el-alert v-if="actionError" :title="actionError" type="error" :closable="false" style="margin-bottom: 12px" />
      <el-form label-position="top" @submit.prevent>
        <el-form-item :label="t('schedules.form.name')">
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
        <el-form-item :label="t('schedules.form.retryMaxRetries')">
          <el-input-number v-model="form.retryMaxRetries" :min="0" :max="10" />
        </el-form-item>
        <template v-if="form.retryMaxRetries > 0">
          <el-form-item :label="t('schedules.form.retryBackoffMode')">
            <el-select v-model="form.retryBackoffMode">
              <el-option value="EXPONENTIAL" :label="t('schedules.backoff.EXPONENTIAL')" />
              <el-option value="LINEAR" :label="t('schedules.backoff.LINEAR')" />
              <el-option value="FIXED" :label="t('schedules.backoff.FIXED')" />
            </el-select>
          </el-form-item>
          <el-form-item :label="t('schedules.form.retryInitialDelayMs')">
            <el-input-number v-model="form.retryInitialDelayMs" :min="1000" :max="3600000" :step="1000" />
          </el-form-item>
          <el-form-item :label="t('schedules.form.retryMaxDelayMs')">
            <el-input-number v-model="form.retryMaxDelayMs" :min="1000" :max="86400000" :step="5000" />
          </el-form-item>
        </template>
        <el-form-item :label="t('schedules.form.parameters')">
          <el-input v-model="form.parametersText" type="textarea" :rows="4" :placeholder="t('schedules.form.parametersPlaceholder')" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">{{ t('common.cancel') }}</el-button>
        <el-button type="primary" :loading="saving" @click="submitCreate">{{ t('common.confirm') }}</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="depsDialogVisible" :title="t('schedules.dependencies.title')" width="560px">
      <el-alert v-if="depsError" :title="depsError" type="error" :closable="false" style="margin-bottom: 12px" />
      <p v-if="activeSchedule" class="dialog-hint">{{ activeSchedule.name }} ({{ activeSchedule.id }})</p>
      <el-form label-position="top">
        <el-form-item :label="t('schedules.dependencies.upstreamLabel')">
          <el-select v-model="selectedUpstreamIds" multiple filterable style="width: 100%" :placeholder="t('schedules.dependencies.placeholder')">
            <el-option
              v-for="item in records.filter((r) => !activeSchedule || r.id !== activeSchedule.id)"
              :key="item.id"
              :label="`${item.name} (${item.flowName || item.flowId})`"
              :value="item.id"
            />
          </el-select>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="depsDialogVisible = false">{{ t('common.cancel') }}</el-button>
        <el-button type="primary" :loading="depsSaving" data-testid="save-deps-btn" @click="saveDependencies">{{ t('common.save') }}</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="backfillDialogVisible" :title="t('schedules.backfill.title')" width="640px">
      <el-alert v-if="backfillError" :title="backfillError" type="error" :closable="false" style="margin-bottom: 12px" />
      <p v-if="activeSchedule" class="dialog-hint">{{ activeSchedule.name }} ({{ activeSchedule.cronExpr }} · {{ activeSchedule.timezone }})</p>
      <el-form label-position="top">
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
        <el-table v-if="Array.isArray(backfillPreview.slots) && backfillPreview.slots.length" :data="backfillPreview.slots" size="small" max-height="200" style="margin-top: 8px">
          <el-table-column prop="plannedAt" :label="t('schedules.backfill.plannedAt')" min-width="180" />
          <el-table-column prop="localPlannedAt" :label="t('schedules.backfill.localPlannedAt')" min-width="160" />
          <el-table-column prop="status" :label="t('common.status')" width="130" />
        </el-table>
      </div>
      <template #footer>
        <el-button @click="backfillDialogVisible = false">{{ t('common.close') }}</el-button>
        <el-button :loading="backfillRunning" data-testid="backfill-dryrun-btn" @click="runBackfill(true)">{{ t('schedules.backfill.dryRun') }}</el-button>
        <el-button type="primary" :loading="backfillRunning" data-testid="backfill-confirm-btn" @click="runBackfill(false)">{{ t('schedules.backfill.execute') }}</el-button>
      </template>
    </el-dialog>
  </section>
</template>

<script setup>
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { useUserStore } from '@/stores/user'
import {
  backfillSchedule,
  createSchedule,
  disableSchedule,
  enableSchedule,
  getScheduleDependencies,
  getSchedules,
  replaceScheduleDependencies
} from '@/api/schedule'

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
const depsDialogVisible = ref(false)
const depsSaving = ref(false)
const depsError = ref('')
const selectedUpstreamIds = ref([])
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
  if (selectedSchedules.value.length === 0 || batchRunning.value) return
  batchRunning.value = true
  actionError.value = ''
  try {
    for (const row of selectedSchedules.value) {
      if (Boolean(row.enabled) !== Boolean(targetEnabled)) {
        if (targetEnabled) {
          await enableSchedule(row.id)
        } else {
          await disableSchedule(row.id)
        }
      }
    }
    clearScheduleSelection()
    await load()
  } catch (err) {
    actionError.value = err?.message || t('common.operationFailed')
  } finally {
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

async function openCreate() {
  actionError.value = ''
  dialogVisible.value = true
  try {
    const { getFlows } = await import('@/api/etl')
    const res = await getFlows({ page: 1, pageSize: 100 })
    availableFlows.value = Array.isArray(res?.records) ? res.records : (Array.isArray(res?.data?.records) ? res.data.records : [])
  } catch {
    availableFlows.value = []
  }
}

async function onFlowSelected() {
  if (!form.flowId) {
    availableVersions.value = []
    return
  }
  try {
    const { getFlowVersions } = await import('@/api/etl')
    const res = await getFlowVersions(form.flowId)
    const list = Array.isArray(res?.records) ? res.records : (Array.isArray(res?.versions) ? res.versions : (Array.isArray(res) ? res : []))
    availableVersions.value = list
    if (!form.versionId && list.length > 0) {
      form.versionId = list[0].id
    }
  } catch {
    availableVersions.value = []
  }
}

async function openDependencies(row) {
  activeSchedule.value = row
  depsError.value = ''
  selectedUpstreamIds.value = []
  depsDialogVisible.value = true
  try {
    const res = await getScheduleDependencies(row.id)
    const data = res?.data || res || {}
    const up = Array.isArray(data.upstream) ? data.upstream : (Array.isArray(data.upstreamScheduleIds) ? data.upstreamScheduleIds : [])
    selectedUpstreamIds.value = up.map((item) => (typeof item === 'string' ? item : item.id)).filter(Boolean)
  } catch (failure) {
    depsError.value = failureText(failure, t('common.loadingFailed'))
  }
}

async function saveDependencies() {
  if (!activeSchedule.value) return
  depsSaving.value = true
  depsError.value = ''
  try {
    await replaceScheduleDependencies(activeSchedule.value.id, selectedUpstreamIds.value)
    depsDialogVisible.value = false
    await load()
  } catch (failure) {
    depsError.value = failureText(failure, t('schedules.dependencies.saveFailed'))
  } finally {
    depsSaving.value = false
  }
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
  actionError.value = ''
  let parameters
  if (form.parametersText.trim()) {
    try {
      parameters = JSON.parse(form.parametersText)
    } catch {
      actionError.value = t('schedules.invalidParameters')
      return
    }
  }
  if (form.retryMaxRetries > 0) {
    parameters = {
      ...(parameters && typeof parameters === 'object' && !Array.isArray(parameters) ? parameters : {}),
      retryPolicy: {
        maxRetries: form.retryMaxRetries,
        backoffMode: form.retryBackoffMode,
        initialDelayMs: form.retryInitialDelayMs,
        maxDelayMs: form.retryMaxDelayMs
      }
    }
  }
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
  const key = `schedules.policies.${value}`
  return t(key)
}

function storageChanged(event) {
  if (event.key === 'token' || event.key === null) load()
}
window.addEventListener('storage', storageChanged)

watch(() => [userStore.token, userStore.sessionRevision, userStore.isIdentityReady, userStore.userRole, userStore.userInfo.id], () => {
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
.schedule-list { display: grid; gap: 16px; min-width: 0; color: var(--workbench-text); }
.schedule-heading { display: flex; align-items: center; justify-content: space-between; gap: 16px; }
.schedule-heading h1 { margin: 0; font-size: var(--workbench-font-title); line-height: 1.4; }
.schedule-actions { display: flex; gap: 8px; }
.schedule-filters { display: flex; align-items: flex-end; flex-wrap: wrap; gap: 12px; }
.schedule-filters label { color: var(--workbench-text-regular); font-size: var(--workbench-font-meta); font-weight: 600; }
.schedule-filters input { box-sizing: border-box; min-width: 260px; height: 32px; padding: 5px 10px; border: 1px solid var(--workbench-control-border); border-radius: 4px; color: var(--workbench-text); background: var(--workbench-panel); font: inherit; }
.schedule-filters input:focus-visible { outline: 2px solid var(--workbench-focus); outline-offset: 2px; }
.schedule-table { width: 100%; }
.schedule-pagination { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 12px; color: var(--workbench-text-muted); font-size: var(--workbench-font-meta); }
@media (max-width: 600px) {
  .schedule-heading { align-items: flex-start; flex-direction: column; }
  .schedule-filters input { min-width: 0; width: 100%; }
}
</style>

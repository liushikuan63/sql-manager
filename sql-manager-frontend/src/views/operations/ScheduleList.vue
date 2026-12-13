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

    <el-table v-loading="loading" :data="records" :empty-text="t('schedules.empty')" class="schedule-table">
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
      <el-table-column prop="updateTime" :label="t('schedules.updatedAt')" min-width="180" />
      <el-table-column v-if="canOperate" :label="t('schedules.actions')" width="140">
        <template #default="{ row }">
          <el-button link type="primary" @click="toggle(row)">{{ row.enabled ? t('schedules.disable') : t('schedules.enable') }}</el-button>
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
          <el-input v-model="form.flowId" maxlength="36" />
        </el-form-item>
        <el-form-item :label="t('schedules.form.versionId')">
          <el-input v-model="form.versionId" maxlength="36" />
        </el-form-item>
        <el-form-item :label="t('schedules.form.cronExpr')">
          <el-input v-model="form.cronExpr" maxlength="128" />
        </el-form-item>
        <el-form-item :label="t('schedules.form.timezone')">
          <el-input v-model="form.timezone" maxlength="64" />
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
              <el-option value="EXPONENTIAL" label="EXPONENTIAL" />
              <el-option value="LINEAR" label="LINEAR" />
              <el-option value="FIXED" label="FIXED" />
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
  </section>
</template>

<script setup>
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { useUserStore } from '@/stores/user'
import { createSchedule, disableSchedule, enableSchedule, getSchedules } from '@/api/schedule'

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

function openCreate() {
  actionError.value = ''
  dialogVisible.value = true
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

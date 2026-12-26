<template>
  <section class="flow-list" aria-labelledby="jobs-title">
    <header class="jobs-heading">
      <div>
        <h1 id="jobs-title">{{ t('jobs.title') }}</h1>
        <p>{{ t('jobs.listHint') }}</p>
      </div>
      <div v-if="userStore.canOperate" class="jobs-actions">
        <el-button :icon="Upload" :disabled="!!pending" @click="openImport">{{ t('jobs.lifecycle.import') }}</el-button>
        <el-button type="primary" :icon="Plus" @click="router.push('/jobs/new')">{{ t('jobs.create') }}</el-button>
      </div>
    </header>
    <el-alert v-if="!userStore.canOperate" :title="t('jobs.readOnly')" type="info" :closable="false" show-icon />
    <el-alert v-if="error" :title="error" type="error" :closable="false" show-icon role="alert" />
    <el-card shadow="never">
      <form class="jobs-search" role="search" @submit.prevent="searchFlows">
        <el-input v-model="query" maxlength="120" clearable :aria-label="t('jobs.lifecycle.search')" :placeholder="t('jobs.lifecycle.search')" @clear="searchFlows" />
        <el-button native-type="submit" :icon="Search" :disabled="loading">{{ t('common.search') }}</el-button>
        <el-button :icon="Refresh" :disabled="loading" @click="loadFlows">{{ t('common.refresh') }}</el-button>
      </form>
      <div v-if="selectedFlows.length > 0" class="batch-action-bar" data-testid="flow-batch-bar">
        <span>{{ t('batch.selectedCount', { count: selectedFlows.length }) }}</span>
        <el-button size="small" :loading="batchRunning" data-testid="flow-batch-export-btn" @click="batchExportFlows">
          {{ t('batch.exportFlows') }}
        </el-button>
        <el-button size="small" text @click="clearFlowSelection">{{ t('batch.clearSelection') }}</el-button>
      </div>
      <div v-loading="loading" class="jobs-table-scroll" :aria-busy="loading">
        <el-table v-table-scroll="t('jobs.title')" ref="flowTableRef" :data="records" row-key="id" @selection-change="onFlowSelectionChange">
          <template #empty>
            <span v-if="error">{{ t('common.loadingFailed') }}</span>
            <span v-else-if="!loading">{{ appliedQuery ? t('common.noData') : t('jobs.noFlows') }}</span>
          </template>
          <el-table-column type="selection" width="44" />
          <el-table-column :label="t('common.name')" min-width="210">
            <template #default="{ row }">
              <div class="job-object">
                <router-link :to="{ name: 'FlowDesigner', params: { id: row.id } }">{{ row.name }}</router-link>
                <span v-if="row.description" :title="row.description">{{ row.description }}</span>
              </div>
            </template>
          </el-table-column>
          <el-table-column prop="revision" :label="t('jobs.revision')" width="128" align="center" />
          <el-table-column prop="updateTime" :label="t('jobs.updateTime')" width="200">
            <template #default="{ row }">{{ formatTime(row.updateTime) }}</template>
          </el-table-column>
          <el-table-column :label="t('common.operation')" :width="userStore.canOperate ? 332 : 232">
            <template #default="{ row }">
              <div class="job-row-actions">
                <router-link :to="{ name: 'FlowDesigner', params: { id: row.id } }">{{ t('jobs.workspace.open') }}</router-link>
                <el-button link :disabled="!!exporting" @click="download(row)">{{ t('jobs.lifecycle.export') }}</el-button>
                <el-button v-if="userStore.canOperate" link :disabled="!!pending" @click="openClone(row)">{{ t('jobs.lifecycle.clone') }}</el-button>
              </div>
            </template>
          </el-table-column>
        </el-table>
      </div>
      <div v-if="total > 0" class="jobs-pagination">
        <el-pagination :current-page="page" :page-size="pageSize" :total="total" layout="prev, pager, next" :pager-count="5" :disabled="loading" @current-change="changePage" />
        <span>{{ t('jobs.total', { total }) }}</span>
      </div>
    </el-card>
    <el-dialog class="workbench-form-dialog" v-model="dialog" :title="t(mode === 'clone' ? 'jobs.lifecycle.clone' : 'jobs.lifecycle.import')" width="min(540px, 92vw)" :close-on-click-modal="!pending" :close-on-press-escape="!pending" :show-close="!pending" :before-close="closeDialog">
      <el-form label-position="top" @submit.prevent="submit">
        <el-form-item v-if="mode === 'import'" :label="t('jobs.lifecycle.definitionFile')" for="flow-import-file">
          <input id="flow-import-file" type="file" accept="application/json,.json" :disabled="!!pending || submitting" @change="selectImport" />
        </el-form-item>
        <p v-if="mode === 'import'" class="lifecycle-hint">{{ t('jobs.lifecycle.importHint') }}</p>
        <el-form-item :label="t('common.name')" for="lifecycle-name" required>
          <el-input id="lifecycle-name" v-model="name" maxlength="120" :disabled="!!pending || submitting" />
        </el-form-item>
        <el-alert v-if="mutationError" :title="mutationError" type="error" :closable="false" show-icon role="alert" />
        <el-alert v-if="pending && !submitting" :title="t('jobs.uncertainOperation')" type="warning" :closable="false" show-icon />
      </el-form>
      <template #footer>
        <el-button :disabled="!!pending || submitting" @click="dialog = false">{{ t('common.cancel') }}</el-button>
        <el-button type="primary" :loading="submitting" :disabled="!name.trim() || (mode === 'import' && !imported)" @click="submit">{{ t(pending ? 'jobs.retrySameOperation' : 'common.confirm') }}</el-button>
      </template>
    </el-dialog>
  </section>
</template>

<script setup>
import { onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { onBeforeRouteLeave, useRouter } from 'vue-router'
import { ElMessageBox } from 'element-plus'
import { Plus, Refresh, Search, Upload } from '@element-plus/icons-vue'
import { useI18n } from 'vue-i18n'
import { useUserStore } from '@/stores/user'
import { cloneFlow, exportFlow, getFlows, importFlow } from '@/api/etl'
import { errorText, idempotencyKey, immutableBody, uncertainFailure } from './flowDefinition'
import { parseEtlJson } from '@/utils/etlJson'
import { downloadFlowDefinition } from './flowLifecycle'

const { t } = useI18n()
const router = useRouter()
const userStore = useUserStore()
const records = ref([])
const total = ref(0)
const page = ref(1)
const pageSize = 20
const loading = ref(false)
const error = ref('')
const query = ref('')
const appliedQuery = ref('')
const dialog = ref(false)
const mode = ref('clone')
const name = ref('')
const source = shallowRef(null)
const imported = shallowRef(null)
const pending = shallowRef(null)
const submitting = ref(false)
const mutationError = ref('')
const exporting = ref('')
const flowTableRef = ref(null)
const selectedFlows = ref([])
const batchRunning = ref(false)
function onFlowSelectionChange(rows) {
  selectedFlows.value = Array.isArray(rows) ? rows : []
}
function clearFlowSelection() {
  selectedFlows.value = []
  flowTableRef.value?.clearSelection?.()
}
async function batchExportFlows() {
  if (selectedFlows.value.length === 0 || batchRunning.value) return
  batchRunning.value = true
  try {
    for (const row of selectedFlows.value) {
      await download(row)
    }
  } finally {
    batchRunning.value = false
  }
}
let mutationEpoch = 0
let importRequest = 0
let request = 0
let disposed = false

function formatTime(value) {
  if (!value) return '-'
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? String(value) : date.toLocaleString()
}

function currentMutation() {
  const epoch = mutationEpoch
  const revision = userStore.sessionRevision
  const token = userStore.token
  const identity = userStore.userInfo.id
  return () => !disposed && epoch === mutationEpoch && userStore.isIdentityReady
    && revision === userStore.sessionRevision && identity === userStore.userInfo.id
    && token === userStore.token && token === localStorage.getItem('token')
}
function openImport() { if (pending.value) return; importRequest++; mode.value = 'import'; name.value = ''; imported.value = null; mutationError.value = ''; dialog.value = true }
function openClone(row) { if (pending.value) return; importRequest++; mode.value = 'clone'; source.value = row; name.value = t('jobs.lifecycle.copyName', { name: row.name }).slice(0, 120); mutationError.value = ''; dialog.value = true }
function closeDialog(done) { if (!pending.value && !submitting.value) done() }
async function selectImport(event) {
  if (pending.value || submitting.value) return
  const seq = ++importRequest
  const current = currentMutation()
  imported.value = null
  mutationError.value = ''
  const file = event.target.files?.[0]
  if (!file) return
  try {
    if (file.size > 1048576) throw new Error(t('jobs.lifecycle.invalidFile'))
    const data = parseEtlJson(await file.text())
    if (!current() || seq !== importRequest || !dialog.value || mode.value !== 'import') return
    if (data?.format !== 'SQL_MANAGER_ETL_FLOW' || data.formatVersion !== 1 || typeof data.name !== 'string' || !data.definition) throw new Error(t('jobs.lifecycle.invalidFile'))
    imported.value = data
    name.value = data.name.slice(0, 120)
  } catch (failure) { if (current() && seq === importRequest) mutationError.value = errorText(failure, t('jobs.lifecycle.invalidFile')) }
}
async function submit() {
  if (submitting.value || !userStore.canOperate || !userStore.isIdentityReady || userStore.token !== localStorage.getItem('token') || !name.value.trim()) return
  const current = currentMutation()
  if (!pending.value) {
    if (mode.value === 'import' && !imported.value) return
    pending.value = { kind: mode.value, id: source.value?.id, key: idempotencyKey(),
      body: immutableBody(mode.value === 'clone' ? { expectedRevision: source.value.revision, name: name.value.trim() } : { ...imported.value, name: name.value.trim() }) }
  }
  const operation = pending.value
  submitting.value = true
  mutationError.value = ''
  try {
    const result = operation.kind === 'clone' ? await cloneFlow(operation.id, operation.body, operation.key) : await importFlow(operation.body, operation.key)
    if (!current() || pending.value !== operation) return
    if (typeof result?.id !== 'string' || result.revision !== 1) throw new Error(t('jobs.invalidResponse'))
    pending.value = null
    dialog.value = false
    submitting.value = false
    await router.push({ name: 'FlowDesigner', params: { id: result.id } })
  } catch (failure) {
    if (!current() || pending.value !== operation) return
    mutationError.value = errorText(failure, t('common.operationFailed'))
    if (!uncertainFailure(failure)) pending.value = null
  } finally { if (current()) submitting.value = false }
}
async function download(row) {
  if (exporting.value || !userStore.isIdentityReady) return
  const current = currentMutation()
  exporting.value = row.id
  error.value = ''
  try {
    const data = await exportFlow(row.id)
    if (current()) downloadFlowDefinition(data, row.id)
  } catch (failure) { if (current()) error.value = errorText(failure, t('common.operationFailed')) }
  finally { if (current()) exporting.value = '' }
}
function searchFlows() { page.value = 1; appliedQuery.value = query.value.trim(); loadFlows() }
async function leaveGuard() {
  if (!pending.value && !submitting.value) return true
  try {
    await ElMessageBox.confirm(t('jobs.leaveUncertain'), t('jobs.leaveTitle'), { confirmButtonText: t('jobs.leave'), cancelButtonText: t('common.cancel'), type: 'warning' })
    return true
  } catch { return false }
}
function beforeUnload(event) { if (pending.value || submitting.value) { event.preventDefault(); event.returnValue = '' } }
onBeforeRouteLeave(leaveGuard)
window.addEventListener('beforeunload', beforeUnload)

async function loadFlows() {
  const seq = ++request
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
  const current = () => !disposed && seq === request && userStore.isIdentityReady
    && token === userStore.token && token === localStorage.getItem('token')
    && revision === userStore.sessionRevision && identity === userStore.userInfo.id
  loading.value = true
  try {
    const result = await getFlows({ page: page.value, pageSize, ...(appliedQuery.value ? { query: appliedQuery.value } : {}) })
    if (!current()) return
    if (!Array.isArray(result?.records) || !Number.isInteger(result.total) || result.total < 0) throw new Error(t('jobs.invalidResponse'))
    records.value = result.records
    total.value = result.total
  } catch (failure) {
    if (current()) error.value = errorText(failure, t('common.loadingFailed'))
  } finally {
    if (current()) loading.value = false
  }
}

function changePage(value) {
  if (loading.value) return
  page.value = value
  loadFlows()
}

watch(() => [userStore.sessionRevision, userStore.isIdentityReady, userStore.userRole, userStore.userInfo.id], () => {
  mutationEpoch++; importRequest++
  dialog.value = false; pending.value = null; imported.value = null; submitting.value = false; exporting.value = ''
  page.value = 1
  loadFlows()
}, { immediate: true })
onBeforeUnmount(() => { disposed = true; request++; importRequest++; window.removeEventListener('beforeunload', beforeUnload) })
</script>

<style scoped>
.flow-list { display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--workbench-space-2); min-width: 0; }
.jobs-heading, .jobs-actions, .job-row-actions, .jobs-pagination {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--workbench-space-1);
}
.jobs-heading { justify-content: space-between; gap: var(--workbench-space-2); }
.jobs-heading > div:first-child { flex: 1 1 320px; }
.jobs-heading h1 { font-size: var(--workbench-font-title); font-weight: 650; line-height: 1.4; }
.jobs-heading p { margin-top: 4px; font-size: var(--workbench-font-body); color: var(--workbench-text-muted); }
.jobs-search {
  display: grid;
  grid-template-columns: minmax(0, 440px) auto 1fr;
  gap: var(--workbench-space-1);
  margin-bottom: var(--workbench-space-2);
}
.jobs-search :deep(.el-input) { min-width: 0; }
.jobs-search :deep(.el-button:last-child) { justify-self: end; }
.batch-action-bar { margin-bottom: var(--workbench-space-2); }
:is(.jobs-actions, .jobs-search, .batch-action-bar, .job-row-actions) :deep(.el-button + .el-button) { margin-left: 0; }
.lifecycle-hint { color: var(--workbench-text-muted); line-height: 1.7; margin-bottom: var(--workbench-space-2); }
#flow-import-file { max-width: 100%; }
.jobs-table-scroll :deep(.el-table__empty-block) { min-height: 144px; }
.jobs-table-scroll :deep(.el-table__empty-text) { width: 100%; padding: var(--workbench-space-2); line-height: 1.6; }
.job-object { display: grid; grid-template-columns: minmax(0, 1fr); gap: 2px; }
.job-object > a { justify-self: start; font-weight: 600; overflow-wrap: anywhere; word-break: normal; }
.job-object > span { overflow: hidden; color: var(--workbench-text-muted); text-overflow: ellipsis; white-space: nowrap; font-size: var(--workbench-font-meta); line-height: 1.5; }
.job-row-actions > a { white-space: nowrap; }
a { color: var(--workbench-accent); text-underline-offset: 3px; }
.jobs-pagination { margin-top: var(--workbench-space-2); justify-content: flex-end; }
.jobs-pagination span { color: var(--workbench-text-muted); font-size: var(--workbench-font-meta); font-variant-numeric: tabular-nums; }
@media (max-width: 600px) {
  .jobs-actions { width: 100%; }
  .jobs-actions :deep(.el-button) { flex-grow: 1; }
  .jobs-search { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .jobs-search :deep(.el-input) { grid-column: 1 / -1; }
  .jobs-search :deep(.el-button:last-child) { justify-self: stretch; }
  .jobs-pagination { justify-content: flex-start; }
}
</style>

<template>
  <section class="flow-list" aria-labelledby="jobs-title">
    <header class="jobs-heading">
      <div>
        <h1 id="jobs-title">{{ t('jobs.title') }}</h1>
        <p>{{ t('jobs.listHint') }}</p>
      </div>
      <div class="jobs-actions">
        <el-button :loading="loading" @click="loadFlows">{{ t('common.refresh') }}</el-button>
        <el-button v-if="userStore.canOperate" :disabled="!!pending" @click="openImport">{{ t('jobs.lifecycle.import') }}</el-button>
        <el-button v-if="userStore.canOperate" type="primary" @click="router.push('/jobs/new')">{{ t('jobs.create') }}</el-button>
      </div>
    </header>
    <el-alert v-if="!userStore.canOperate" :title="t('jobs.readOnly')" type="info" :closable="false" show-icon />
    <el-alert v-if="error" :title="error" type="error" :closable="false" show-icon role="alert" />
    <form class="jobs-search" role="search" @submit.prevent="searchFlows">
      <el-input v-model="query" maxlength="120" clearable :aria-label="t('jobs.lifecycle.search')" :placeholder="t('jobs.lifecycle.search')" />
      <el-button native-type="submit" :loading="loading">{{ t('common.search') }}</el-button>
    </form>
    <div v-if="selectedFlows.length > 0" class="batch-action-bar" data-testid="flow-batch-bar">
      <span>{{ t('batch.selectedCount', { count: selectedFlows.length }) }}</span>
      <el-button size="small" :loading="batchRunning" data-testid="flow-batch-export-btn" @click="batchExportFlows">
        {{ t('batch.exportFlows') }}
      </el-button>
      <el-button size="small" text @click="clearFlowSelection">{{ t('batch.clearSelection') }}</el-button>
    </div>
    <el-card shadow="never" v-loading="loading" :aria-busy="loading">
      <div class="jobs-table-scroll" role="region" :aria-label="t('jobs.title')" tabindex="0">
        <el-table ref="flowTableRef" :data="records" row-key="id" :empty-text="error ? t('common.loadingFailed') : t('jobs.noFlows')" @selection-change="onFlowSelectionChange">
          <el-table-column type="selection" width="44" />
          <el-table-column :label="t('common.name')" min-width="210">
            <template #default="{ row }"><div class="job-object"><router-link :to="{ name: 'FlowDesigner', params: { id: row.id } }">{{ row.name }}</router-link><span v-if="row.description" :title="row.description">{{ row.description }}</span></div></template>
          </el-table-column>
          <el-table-column prop="revision" :label="t('jobs.revision')" width="100" />
          <el-table-column prop="updateTime" :label="t('jobs.updateTime')" min-width="180">
            <template #default="{ row }">{{ formatTime(row.updateTime) }}</template>
          </el-table-column>
          <el-table-column :label="t('common.operation')" min-width="250">
            <template #default="{ row }">
              <router-link :to="{ name: 'FlowDesigner', params: { id: row.id } }">{{ t('jobs.workspace.open') }}</router-link>
              <el-button link :disabled="!!exporting" @click="download(row)">{{ t('jobs.lifecycle.export') }}</el-button>
              <el-button v-if="userStore.canOperate" link :disabled="!!pending" @click="openClone(row)">{{ t('jobs.lifecycle.clone') }}</el-button>
            </template>
          </el-table-column>
        </el-table>
      </div>
      <div class="jobs-pagination">
        <el-pagination :current-page="page" :page-size="pageSize" :total="total" layout="prev, pager, next" :pager-count="5" :disabled="loading" @current-change="changePage" />
        <span>{{ t('jobs.total', { total }) }}</span>
      </div>
    </el-card>
    <el-dialog v-model="dialog" :title="t(mode === 'clone' ? 'jobs.lifecycle.clone' : 'jobs.lifecycle.import')" width="min(540px, 92vw)" :close-on-click-modal="!pending" :close-on-press-escape="!pending" :show-close="!pending" :before-close="closeDialog">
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
.job-object { display: grid; gap: 3px; min-width: 0; }
.job-object a { font-weight: 600; }
.job-object span { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; color: var(--workbench-text-muted); font-size: 12px; }
.flow-list { display: grid; gap: var(--workbench-space-3); min-width: 0; }
.jobs-heading { display: flex; align-items: center; justify-content: space-between; gap: var(--workbench-space-2); flex-wrap: wrap; padding: 8px 0 20px; border-bottom: 1px solid var(--workbench-border); }
.jobs-heading > div:first-child { min-width: 0; padding-inline-start: 16px; border-inline-start: 4px solid var(--workbench-accent); }
.jobs-heading h1 { margin: 0; font-size: clamp(var(--workbench-font-title), 2vw, 26px); line-height: 1.35; letter-spacing: -.02em; }
.jobs-heading p { max-width: 68ch; color: var(--workbench-text-muted); margin-top: var(--workbench-space-1); line-height: 1.7; }
.jobs-actions { display: flex; flex-wrap: wrap; gap: var(--workbench-space-1); }
.jobs-actions :deep(.el-button + .el-button) { margin-left: 0; }
.jobs-search { display: flex; gap: var(--workbench-space-1); max-width: 600px; }
.lifecycle-hint { color: var(--workbench-text-muted); line-height: 1.7; }
.flow-list > :deep(.el-card) { border-radius: var(--workbench-radius); }
.flow-list > :deep(.el-card > .el-card__body) { padding: 0; }
.jobs-table-scroll { overflow-x: auto; }
.jobs-table-scroll:focus-visible { outline: 2px solid var(--workbench-focus); outline-offset: -2px; }
.jobs-table-scroll :deep(.el-table) { min-width: 740px; --el-table-header-bg-color: var(--workbench-panel-muted); }
.jobs-table-scroll :deep(th.el-table__cell) { height: 48px; color: var(--workbench-text-muted); font-weight: 600; }
.jobs-table-scroll :deep(td.el-table__cell) { height: 60px; }
.jobs-table-scroll :deep(.cell) { padding-inline: 20px; }
.jobs-table-scroll :deep(td:first-child a) { font-weight: 600; }
a { color: var(--workbench-accent); text-underline-offset: 3px; overflow-wrap: anywhere; }
.jobs-pagination { display: flex; align-items: center; justify-content: flex-end; flex-wrap: wrap; gap: var(--workbench-space-2); padding: 16px 20px; border-top: 1px solid var(--workbench-border); }
.jobs-pagination span { color: var(--workbench-text-muted); font-size: var(--workbench-font-meta); font-variant-numeric: tabular-nums; }
@media (max-width: 767px) {
  .jobs-heading { align-items: flex-start; }
  .jobs-actions { width: 100%; padding-inline-start: 20px; }
  .jobs-pagination { justify-content: flex-start; padding: 16px; }
}
</style>

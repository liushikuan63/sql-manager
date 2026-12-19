<template>
  <div class="page-container">
    <div class="page-header">
      <div>
        <h2>{{ t('secrets.title') }}</h2>
        <p class="page-subtitle">{{ t('secrets.subtitle') }}</p>
      </div>
      <el-button v-if="userStore.isAdmin" type="primary" @click="openCreateDialog">
        <el-icon><Plus /></el-icon>
        {{ t('secrets.create') }}
      </el-button>
    </div>

    <el-card shadow="never" class="search-card">
      <el-form :inline="true" :model="query" class="search-form">
        <el-form-item :label="t('secrets.scopeType')">
          <el-select v-model="query.scopeType" style="width: 150px" @change="handleScopeChange">
            <el-option :label="t('secrets.scopes.GLOBAL')" value="GLOBAL" />
            <el-option :label="t('secrets.scopes.PROJECT')" value="PROJECT" />
          </el-select>
        </el-form-item>
        <el-form-item v-if="query.scopeType === 'PROJECT'" :label="t('secrets.project')">
          <el-select v-model="query.scopeId" style="width: 220px" :placeholder="t('secrets.selectProject')" @change="loadSecrets">
            <el-option v-for="project in projects" :key="project.id" :label="project.name" :value="project.id" />
          </el-select>
        </el-form-item>
        <el-form-item>
          <el-button type="primary" @click="loadSecrets">{{ t('common.refresh') }}</el-button>
        </el-form-item>
      </el-form>
    </el-card>

    <el-card shadow="never" class="table-card">
      <el-table v-loading="loading" :data="secrets" stripe>
        <el-table-column prop="name" :label="t('secrets.name')" min-width="160" />
        <el-table-column :label="t('secrets.reference')" min-width="240">
          <template #default="{ row }">
            <div class="secret-ref-cell">
              <code class="secret-ref-code">{{ formatSecretRef(row) }}</code>
              <el-button link type="primary" size="small" data-testid="copy-secret-ref" @click="copySecretRef(row)">
                {{ t('secrets.copyRef') }}
              </el-button>
            </div>
          </template>
        </el-table-column>
        <el-table-column prop="scopeType" :label="t('secrets.scopeType')" width="120">
          <template #default="{ row }">
            <el-tag size="small" effect="plain">{{ t(`secrets.scopes.${row.scopeType}`) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="lifecycleState" :label="t('common.status')" width="110">
          <template #default="{ row }">
            <el-tag :type="statusTagType(row.lifecycleState)" size="small">
              {{ t(`secrets.statuses.${row.lifecycleState}`) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="activeVersionNo" :label="t('secrets.currentVersion')" width="110" />
        <el-table-column prop="revision" :label="t('secrets.revision')" width="95" />
        <el-table-column prop="updatedAt" :label="t('common.updatedAt')" width="180">
          <template #default="{ row }">{{ formatTime(row.updatedAt) }}</template>
        </el-table-column>
        <el-table-column :label="t('common.actions')" width="260" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" @click="openVersions(row)">{{ t('secrets.versions') }}</el-button>
            <el-button v-if="userStore.isAdmin && row.lifecycleState === 'ACTIVE'" link type="primary" @click="openRotateDialog(row)">
              {{ t('secrets.rotate') }}
            </el-button>
            <el-button v-if="userStore.isAdmin && row.lifecycleState === 'ACTIVE'" link type="warning" @click="handleToggleStatus(row, 'disable')">
              {{ t('secrets.disable') }}
            </el-button>
            <el-button v-if="userStore.isAdmin && row.lifecycleState === 'DISABLED'" link type="success" @click="handleToggleStatus(row, 'restore')">
              {{ t('secrets.restore') }}
            </el-button>
            <el-button v-if="userStore.isAdmin && row.lifecycleState !== 'DELETED'" link type="danger" @click="handleDelete(row)">
              {{ t('common.delete') }}
            </el-button>
          </template>
        </el-table-column>
        <template #empty>
          <el-empty :description="t('secrets.empty')" />
        </template>
      </el-table>
    </el-card>

    <el-dialog v-model="createVisible" :title="t('secrets.createTitle')" width="480px" @closed="createForm.value = ''">
      <el-form :model="createForm" label-width="100px">
        <el-form-item :label="t('secrets.scopeType')">
          <el-select v-model="createForm.scopeType" style="width: 100%">
            <el-option :label="t('secrets.scopes.GLOBAL')" value="GLOBAL" />
            <el-option :label="t('secrets.scopes.PROJECT')" value="PROJECT" />
          </el-select>
        </el-form-item>
        <el-form-item v-if="createForm.scopeType === 'PROJECT'" :label="t('secrets.project')">
          <el-select v-model="createForm.scopeId" style="width: 100%" :placeholder="t('secrets.selectProject')">
            <el-option v-for="project in projects" :key="project.id" :label="project.name" :value="project.id" />
          </el-select>
        </el-form-item>
        <el-form-item :label="t('secrets.name')">
          <el-input v-model="createForm.name" :placeholder="t('secrets.namePlaceholder')" />
        </el-form-item>
        <el-form-item :label="t('secrets.value')">
          <el-input v-model="createForm.value" type="password" show-password :placeholder="t('secrets.valuePlaceholder')" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">{{ t('common.cancel') }}</el-button>
        <el-button type="primary" :loading="submitting" @click="submitCreate">{{ t('common.confirm') }}</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="rotateVisible" :title="t('secrets.rotateTitle')" width="460px" @closed="rotateForm.value = ''">
      <el-form :model="rotateForm" label-width="100px">
        <el-form-item :label="t('secrets.name')">
          <el-input :model-value="rotateTarget?.name || ''" disabled />
        </el-form-item>
        <el-form-item :label="t('secrets.newValue')">
          <el-input v-model="rotateForm.value" type="password" show-password :placeholder="t('secrets.valuePlaceholder')" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="rotateVisible = false">{{ t('common.cancel') }}</el-button>
        <el-button type="primary" :loading="submitting" @click="submitRotate">{{ t('common.confirm') }}</el-button>
      </template>
    </el-dialog>

    <el-drawer v-model="versionsVisible" :title="t('secrets.versionsTitle')" size="460px">
      <el-table v-loading="versionsLoading" :data="versions" size="small" stripe>
        <el-table-column prop="versionNo" :label="t('secrets.version')" width="90" />
        <el-table-column prop="createdAt" :label="t('common.createdAt')">
          <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
        </el-table-column>
        <template #empty>
          <el-empty :description="t('common.empty')" />
        </template>
      </el-table>
    </el-drawer>
  </div>
</template>

<script setup>
import { onMounted, reactive, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Plus } from '@element-plus/icons-vue'
import { secretApi } from '@/api/secret'
import { getProjectList } from '@/api/project'
import { useUserStore } from '@/stores/user'

const { t } = useI18n()
const userStore = useUserStore()

const loading = ref(false)
const submitting = ref(false)
const secrets = ref([])
const projects = ref([])
const query = reactive({ scopeType: 'GLOBAL', scopeId: null })

const createVisible = ref(false)
const createForm = reactive({ scopeType: 'GLOBAL', scopeId: null, name: '', value: '' })

const rotateVisible = ref(false)
const rotateTarget = ref(null)
const rotateForm = reactive({ value: '' })

const versionsVisible = ref(false)
const versionsLoading = ref(false)
const versions = ref([])

function statusTagType(status) {
  if (status === 'ACTIVE') return 'success'
  if (status === 'DISABLED') return 'warning'
  return 'info'
}

function formatTime(value) {
  if (!value) return '-'
  const date = typeof value === 'number' ? new Date(value) : new Date(value)
  return Number.isNaN(date.getTime()) ? String(value) : date.toLocaleString()
}

function formatSecretRef(row) {
  const id = row?.secretId || row?.id || ''
  const ver = row?.activeVersionNo || row?.latestVersionNo || 1
  return id ? `secret://${id}@${ver}` : '-'
}

async function copySecretRef(row) {
  const uri = formatSecretRef(row)
  if (!uri || uri === '-') return
  if (typeof navigator === 'undefined' || typeof navigator.clipboard?.writeText !== 'function') {
    ElMessage.info(uri)
    return
  }
  try {
    await navigator.clipboard.writeText(uri)
    ElMessage.success(t('secrets.copyRefSuccess'))
  } catch {
    ElMessage.info(uri)
  }
}

function unwrapList(res, fallbackKey) {
  if (Array.isArray(res)) return res
  if (Array.isArray(res?.[fallbackKey])) return res[fallbackKey]
  if (Array.isArray(res?.records)) return res.records
  if (Array.isArray(res?.list)) return res.list
  if (Array.isArray(res?.data)) return res.data
  if (Array.isArray(res?.data?.[fallbackKey])) return res.data[fallbackKey]
  if (Array.isArray(res?.data?.records)) return res.data.records
  if (Array.isArray(res?.data?.list)) return res.data.list
  return []
}

async function loadProjects() {
  try {
    const res = await getProjectList({ page: 1, size: 100 }, { silent: true })
    projects.value = unwrapList(res, 'records')
  } catch {
    projects.value = []
  }
}

async function loadSecrets() {
  if (query.scopeType === 'PROJECT' && !query.scopeId) {
    secrets.value = []
    return
  }
  loading.value = true
  try {
    const params = { scopeType: query.scopeType }
    if (query.scopeType === 'PROJECT') params.scopeId = query.scopeId
    const res = await secretApi.list(params)
    secrets.value = unwrapList(res, 'items')
  } catch {
    secrets.value = []
  } finally {
    loading.value = false
  }
}

function handleScopeChange() {
  if (query.scopeType === 'PROJECT' && !query.scopeId && projects.value.length > 0) {
    query.scopeId = projects.value[0].id
  }
  loadSecrets()
}

function openCreateDialog() {
  createForm.scopeType = query.scopeType
  createForm.scopeId = query.scopeType === 'PROJECT' ? (query.scopeId || projects.value[0]?.id || null) : null
  createForm.name = ''
  createForm.value = ''
  createVisible.value = true
}

async function submitCreate() {
  if (!createForm.name.trim() || !createForm.value) {
    ElMessage.warning(t('secrets.validationRequired'))
    return
  }
  if (createForm.scopeType === 'PROJECT' && !createForm.scopeId) {
    ElMessage.warning(t('secrets.selectProject'))
    return
  }
  submitting.value = true
  try {
    await secretApi.create({
      scopeType: createForm.scopeType,
      scopeId: createForm.scopeType === 'PROJECT' ? createForm.scopeId : null,
      name: createForm.name.trim(),
      value: createForm.value
    })
    ElMessage.success(t('secrets.createSuccess'))
    createVisible.value = false
    query.scopeType = createForm.scopeType
    query.scopeId = createForm.scopeId
    await loadSecrets()
  } finally {
    submitting.value = false
  }
}

function openRotateDialog(row) {
  rotateTarget.value = row
  rotateForm.value = ''
  rotateVisible.value = true
}

async function submitRotate() {
  if (!rotateTarget.value || !rotateForm.value) {
    ElMessage.warning(t('secrets.validationRequired'))
    return
  }
  submitting.value = true
  try {
    await secretApi.rotate(rotateTarget.value.secretId, {
      value: rotateForm.value,
      expectedRevision: rotateTarget.value.revision
    })
    ElMessage.success(t('secrets.rotateSuccess'))
    rotateVisible.value = false
    await loadSecrets()
  } finally {
    submitting.value = false
  }
}

async function handleToggleStatus(row, action) {
  if (action === 'disable') {
    await secretApi.disable(row.secretId, row.revision)
    ElMessage.success(t('secrets.disableSuccess'))
  } else {
    await secretApi.restore(row.secretId, row.revision)
    ElMessage.success(t('secrets.restoreSuccess'))
  }
  await loadSecrets()
}

async function handleDelete(row) {
  try {
    await ElMessageBox.confirm(t('secrets.deleteConfirm', { name: row.name }), t('common.tip'), { type: 'warning' })
  } catch {
    return
  }
  await secretApi.remove(row.secretId, row.revision)
  ElMessage.success(t('common.deleteSuccess'))
  await loadSecrets()
}

async function openVersions(row) {
  versionsVisible.value = true
  versionsLoading.value = true
  try {
    const res = await secretApi.versions(row.secretId)
    versions.value = unwrapList(res, 'versions')
  } catch {
    versions.value = []
  } finally {
    versionsLoading.value = false
  }
}

onMounted(async () => {
  await loadProjects()
  await loadSecrets()
})
</script>

<style scoped>
.page-container { padding: 0; }
.page-header { display: flex; justify-content: space-between; align-items: flex-start; gap: 16px; margin-bottom: 16px; }
.page-header h2 { margin: 0; font-size: 20px; font-weight: 600; color: var(--workbench-text-strong); }
.page-subtitle { margin: 4px 0 0; font-size: 13px; color: var(--workbench-text-muted); }
.search-card { margin-bottom: 16px; }
.search-form { margin-bottom: -18px; }
.secret-ref-cell { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.secret-ref-code { font-family: ui-monospace, SFMono-Regular, Menlo, monospace; font-size: 12px; color: var(--workbench-text-strong); background: var(--workbench-panel-muted); padding: 2px 6px; border-radius: 4px; word-break: break-all; }
</style>

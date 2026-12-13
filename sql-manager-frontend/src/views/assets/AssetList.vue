<template>
  <div class="page-container">
    <div class="page-header">
      <div>
        <h2>{{ t('assets.title') }}</h2>
        <p class="page-subtitle">{{ t('assets.subtitle') }}</p>
      </div>
      <el-button v-if="userStore.canOperate" type="primary" @click="openCreateDialog">
        <el-icon><Plus /></el-icon>
        {{ t('assets.create') }}
      </el-button>
    </div>

    <el-card shadow="never" class="search-card">
      <el-form :inline="true" :model="query" class="search-form">
        <el-form-item :label="t('assets.scopeType')">
          <el-select v-model="query.scopeType" style="width: 150px" @change="handleScopeChange">
            <el-option :label="t('secrets.scopes.GLOBAL')" value="GLOBAL" />
            <el-option :label="t('secrets.scopes.PROJECT')" value="PROJECT" />
          </el-select>
        </el-form-item>
        <el-form-item v-if="query.scopeType === 'PROJECT'" :label="t('secrets.project')">
          <el-select v-model="query.scopeId" style="width: 220px" :placeholder="t('secrets.selectProject')" @change="loadAssets">
            <el-option v-for="project in projects" :key="project.id" :label="project.name" :value="project.id" />
          </el-select>
        </el-form-item>
        <el-form-item>
          <el-button type="primary" @click="loadAssets">{{ t('common.refresh') }}</el-button>
        </el-form-item>
      </el-form>
    </el-card>

    <el-card shadow="never" class="table-card">
      <el-table v-loading="loading" :data="assets" stripe>
        <el-table-column prop="name" :label="t('assets.name')" min-width="180" />
        <el-table-column prop="kind" :label="t('assets.kind')" width="140">
          <template #default="{ row }">
            <el-tag size="small" effect="plain">{{ row.kind }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="lifecycleState" :label="t('common.status')" width="120">
          <template #default="{ row }">
            <el-tag :type="statusTagType(row.lifecycleState)" size="small">{{ row.lifecycleState }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="currentVersionNo" :label="t('assets.latestVersion')" width="110" />
        <el-table-column prop="revision" :label="t('secrets.revision')" width="95" />
        <el-table-column prop="updatedAt" :label="t('common.updatedAt')" width="180">
          <template #default="{ row }">{{ formatTime(row.updatedAt) }}</template>
        </el-table-column>
        <el-table-column :label="t('common.actions')" width="260" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" @click="openVersions(row)">{{ t('secrets.versions') }}</el-button>
            <el-button v-if="userStore.canOperate && row.lifecycleState === 'DRAFT'" link type="success" @click="handlePublish(row)">
              {{ t('assets.publish') }}
            </el-button>
            <el-button v-if="userStore.canOperate && row.lifecycleState !== 'ARCHIVED'" link type="warning" @click="handleArchive(row)">
              {{ t('assets.archive') }}
            </el-button>
            <el-button v-if="userStore.canOperate && row.lifecycleState === 'ARCHIVED'" link type="primary" @click="handleUnarchive(row)">
              {{ t('assets.unarchive') }}
            </el-button>
          </template>
        </el-table-column>
        <template #empty>
          <el-empty :description="t('assets.empty')" />
        </template>
      </el-table>
    </el-card>

    <el-dialog v-model="createVisible" :title="t('assets.createTitle')" width="560px">
      <el-form :model="createForm" label-width="100px">
        <el-form-item :label="t('assets.scopeType')">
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
        <el-form-item :label="t('assets.name')">
          <el-input v-model="createForm.name" :placeholder="t('assets.namePlaceholder')" />
        </el-form-item>
        <el-form-item :label="t('assets.kind')">
          <el-select v-model="createForm.kind" style="width: 100%">
            <el-option label="SCHEMA" value="SCHEMA" />
            <el-option label="MAPPING" value="MAPPING" />
            <el-option label="TEMPLATE" value="TEMPLATE" />
          </el-select>
        </el-form-item>
        <el-form-item :label="t('assets.definitionJson')">
          <el-input v-model="createForm.definitionJson" type="textarea" :rows="6" placeholder='{"fields": []}' />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">{{ t('common.cancel') }}</el-button>
        <el-button type="primary" :loading="submitting" @click="submitCreate">{{ t('common.confirm') }}</el-button>
      </template>
    </el-dialog>

    <el-drawer v-model="versionsVisible" :title="t('assets.versionsTitle')" size="460px">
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
import { ElMessage } from 'element-plus'
import { Plus } from '@element-plus/icons-vue'
import { etlAssetApi } from '@/api/etlAsset'
import { getProjectList } from '@/api/project'
import { useUserStore } from '@/stores/user'

const { t } = useI18n()
const userStore = useUserStore()

const loading = ref(false)
const submitting = ref(false)
const assets = ref([])
const projects = ref([])
const query = reactive({ scopeType: 'GLOBAL', scopeId: null })

const createVisible = ref(false)
const createForm = reactive({ scopeType: 'GLOBAL', scopeId: null, name: '', kind: 'SCHEMA', definitionJson: '{}' })

const versionsVisible = ref(false)
const versionsLoading = ref(false)
const versions = ref([])

function statusTagType(status) {
  if (status === 'PUBLISHED') return 'success'
  if (status === 'DRAFT') return 'warning'
  return 'info'
}

function formatTime(value) {
  if (!value) return '-'
  const date = typeof value === 'number' ? new Date(value) : new Date(value)
  return Number.isNaN(date.getTime()) ? String(value) : date.toLocaleString()
}

async function loadProjects() {
  try {
    const res = await getProjectList({ page: 1, size: 100 })
    projects.value = res.data?.list || []
  } catch {
    projects.value = []
  }
}

async function loadAssets() {
  if (query.scopeType === 'PROJECT' && !query.scopeId) {
    assets.value = []
    return
  }
  loading.value = true
  try {
    const params = { scopeType: query.scopeType }
    if (query.scopeType === 'PROJECT') params.scopeId = query.scopeId
    const res = await etlAssetApi.list(params)
    assets.value = Array.isArray(res.data) ? res.data : (res.data?.items || [])
  } catch {
    assets.value = []
  } finally {
    loading.value = false
  }
}

function handleScopeChange() {
  if (query.scopeType === 'PROJECT' && !query.scopeId && projects.value.length > 0) {
    query.scopeId = projects.value[0].id
  }
  loadAssets()
}

function openCreateDialog() {
  createForm.scopeType = query.scopeType
  createForm.scopeId = query.scopeType === 'PROJECT' ? (query.scopeId || projects.value[0]?.id || null) : null
  createForm.name = ''
  createForm.kind = 'SCHEMA'
  createForm.definitionJson = '{}'
  createVisible.value = true
}

async function submitCreate() {
  if (!createForm.name.trim()) {
    ElMessage.warning(t('assets.validationRequired'))
    return
  }
  if (createForm.scopeType === 'PROJECT' && !createForm.scopeId) {
    ElMessage.warning(t('secrets.selectProject'))
    return
  }
  const rawJson = (createForm.definitionJson || '{}').trim()
  try {
    JSON.parse(rawJson)
  } catch {
    ElMessage.warning(t('assets.validationRequired'))
    return
  }
  submitting.value = true
  try {
    await etlAssetApi.create({
      scopeType: createForm.scopeType,
      scopeId: createForm.scopeType === 'PROJECT' ? createForm.scopeId : null,
      name: createForm.name.trim(),
      kind: createForm.kind,
      definitionJson: rawJson
    })
    ElMessage.success(t('assets.createSuccess'))
    createVisible.value = false
    query.scopeType = createForm.scopeType
    query.scopeId = createForm.scopeId
    await loadAssets()
  } finally {
    submitting.value = false
  }
}

async function handlePublish(row) {
  await etlAssetApi.publish(row.assetId, row.revision)
  ElMessage.success(t('assets.publishSuccess'))
  await loadAssets()
}

async function handleArchive(row) {
  await etlAssetApi.archive(row.assetId, row.revision)
  ElMessage.success(t('assets.archiveSuccess'))
  await loadAssets()
}

async function handleUnarchive(row) {
  await etlAssetApi.unarchive(row.assetId, row.revision)
  ElMessage.success(t('assets.unarchiveSuccess'))
  await loadAssets()
}

async function openVersions(row) {
  versionsVisible.value = true
  versionsLoading.value = true
  try {
    const res = await etlAssetApi.versions(row.assetId)
    versions.value = Array.isArray(res.data) ? res.data : (res.data?.versions || [])
  } catch {
    versions.value = []
  } finally {
    versionsLoading.value = false
  }
}

onMounted(async () => {
  await loadProjects()
  await loadAssets()
})
</script>

<style scoped>
.page-container { padding: 0; }
.page-header { display: flex; justify-content: space-between; align-items: flex-start; gap: 16px; margin-bottom: 16px; }
.page-header h2 { margin: 0; font-size: 20px; font-weight: 600; color: var(--workbench-text-strong); }
.page-subtitle { margin: 4px 0 0; font-size: 13px; color: var(--workbench-text-muted); }
.search-card { margin-bottom: 16px; }
.search-form { margin-bottom: -18px; }
</style>

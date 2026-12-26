<template>
  <section class="page-container inventory-page" aria-labelledby="assets-title">
    <div class="page-header workbench-heading">
      <div>
        <h1 id="assets-title">{{ t('assets.title') }}</h1>
        <p>{{ t('assets.subtitle') }}</p>
      </div>
      <el-button v-if="canWriteCurrentScope" type="primary" :icon="Plus" data-testid="asset-create-btn" @click="openCreateDialog">
        {{ t('assets.create') }}
      </el-button>
    </div>

    <el-card shadow="never" class="table-card">
      <template #header>
        <el-form :model="query" class="search-form" label-position="top">
          <el-form-item :label="t('assets.scopeType')">
            <el-select v-model="query.scopeType" @change="handleScopeChange">
              <el-option :label="t('secrets.scopes.GLOBAL')" value="GLOBAL" />
              <el-option :label="t('secrets.scopes.PROJECT')" value="PROJECT" />
            </el-select>
          </el-form-item>
          <el-form-item v-if="query.scopeType === 'PROJECT'" class="project-filter" :label="t('secrets.project')">
            <el-select v-model="query.scopeId" fit-input-width :placeholder="t('secrets.selectProject')" @change="loadAssets">
              <el-option v-for="project in projects" :key="project.id" :label="project.name" :value="project.id" :title="project.name" />
            </el-select>
          </el-form-item>
          <el-button :icon="Refresh" @click="loadAssets">{{ t('common.refresh') }}</el-button>
        </el-form>
      </template>
      <el-table v-table-scroll="t('assets.title')" v-loading="loading" :data="assets" stripe>
        <el-table-column prop="name" :label="t('assets.name')" min-width="180" />
        <el-table-column prop="kind" :label="t('assets.kind')" width="140">
          <template #default="{ row }">
            <el-tag size="small" effect="plain">{{ kindLabel(row.kind) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="lifecycleState" :label="t('common.status')" width="120">
          <template #default="{ row }">
            <el-tag :type="statusTagType(row.lifecycleState)" size="small">{{ stateLabel(row.lifecycleState) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="currentVersionNo" :label="t('assets.latestVersion')" width="140" />
        <el-table-column prop="revision" :label="t('secrets.revision')" width="95" />
        <el-table-column prop="updatedAt" :label="t('common.updatedAt')" width="180">
          <template #default="{ row }">{{ formatTime(row.updatedAt) }}</template>
        </el-table-column>
        <el-table-column :label="t('common.actions')" class-name="inventory-actions" width="380" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" @click="openVersions(row)">{{ t('secrets.versions') }}</el-button>
            <el-button v-if="canWriteRow(row) && row.lifecycleState !== 'ARCHIVED'" link type="primary" data-testid="asset-edit-draft-btn" :loading="draftLoading === row.assetId" @click="openDraftDialog(row)">
              {{ t('assets.editDraft') }}
            </el-button>
            <el-button link type="primary" data-testid="asset-shares-btn" @click="openSharesDrawer(row)">
              {{ t('assets.sharesAndConsumers') }}
            </el-button>
            <el-button v-if="canWriteRow(row) && row.lifecycleState === 'DRAFT'" link type="success" @click="handlePublish(row)">
              {{ t('assets.publish') }}
            </el-button>
            <el-button v-if="canWriteRow(row) && row.lifecycleState === 'PUBLISHED'" link type="warning" @click="handleArchive(row)">
              {{ t('assets.archive') }}
            </el-button>
            <el-button v-if="canWriteRow(row) && row.lifecycleState === 'ARCHIVED'" link type="primary" @click="handleUnarchive(row)">
              {{ t('assets.unarchive') }}
            </el-button>
          </template>
        </el-table-column>
        <template #empty>
          <el-empty :description="t('assets.empty')" />
        </template>
      </el-table>
    </el-card>

    <el-dialog class="workbench-form-dialog" v-model="createVisible" :title="t('assets.createTitle')" width="min(560px, 94vw)">
      <el-form :model="createForm" label-position="top">
        <el-form-item :label="t('assets.scopeType')">
          <el-select v-model="createForm.scopeType" style="width: 100%">
            <el-option v-if="userStore.isAdmin" :label="t('secrets.scopes.GLOBAL')" value="GLOBAL" />
            <el-option :label="t('secrets.scopes.PROJECT')" value="PROJECT" />
          </el-select>
        </el-form-item>
        <el-form-item v-if="createForm.scopeType === 'PROJECT'" :label="t('secrets.project')">
          <el-select v-model="createForm.scopeId" fit-input-width :placeholder="t('secrets.selectProject')">
            <el-option v-for="project in projects" :key="project.id" :label="project.name" :value="project.id" :title="project.name" />
          </el-select>
        </el-form-item>
        <el-form-item :label="t('assets.name')">
          <el-input v-model="createForm.name" :placeholder="t('assets.namePlaceholder')" />
        </el-form-item>
        <el-form-item :label="t('assets.kind')">
          <el-select v-model="createForm.kind" style="width: 100%">
            <el-option :label="t('assets.kinds.SCHEMA')" value="SCHEMA" />
            <el-option :label="t('assets.kinds.MAPPING')" value="MAPPING" />
            <el-option :label="t('assets.kinds.TEMPLATE')" value="TEMPLATE" />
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
      <el-table v-table-scroll="t('assets.versionsTitle')" v-loading="versionsLoading" :data="versions" size="small" stripe>
        <el-table-column prop="versionNo" :label="t('secrets.version')" width="90" />
        <el-table-column prop="createdAt" :label="t('common.createdAt')">
          <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
        </el-table-column>
        <template #empty>
          <el-empty :description="t('common.empty')" />
        </template>
      </el-table>
    </el-drawer>

    <el-dialog class="workbench-form-dialog" v-model="draftVisible" :title="t('assets.editDraftTitle')" width="min(560px, 94vw)">
      <p class="page-subtitle">{{ t('assets.newDefinitionHint') }}</p>
      <el-form :model="draftForm" label-position="top" @submit.prevent>
        <el-form-item :label="t('assets.name')">
          <span>{{ draftForm.name }}</span>
        </el-form-item>
        <el-form-item :label="t('assets.definitionJson')">
          <el-input v-model="draftForm.definitionJson" type="textarea" :rows="8" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="draftVisible = false">{{ t('common.cancel') }}</el-button>
        <el-button type="primary" :disabled="!draftForm.definitionJson.trim()" :loading="draftSaving" data-testid="save-asset-draft-btn" @click="submitDraft">{{ t('common.save') }}</el-button>
      </template>
    </el-dialog>

    <el-drawer v-model="sharesVisible" :title="t('assets.sharesAndConsumers')" size="540px">
      <div v-if="activeAsset" data-testid="asset-shares-panel">
        <h4 class="drawer-section-title">{{ t('assets.projectShares') }}</h4>
        <div v-if="canWriteRow(activeAsset)" class="share-grant-row">
          <el-select v-model="shareTargetProjectId" fit-input-width style="width: min(100%, 240px)" :placeholder="t('secrets.selectProject')">
            <el-option v-for="project in projects" :key="project.id" :label="project.name" :value="project.id" />
          </el-select>
          <el-button type="primary" :loading="shareBusy" data-testid="grant-share-btn" @click="handleGrantShare">
            {{ t('assets.grantShare') }}
          </el-button>
        </div>
        <el-table v-table-scroll="t('assets.projectShares')" v-loading="sharesLoading" :data="shares" size="small" stripe style="margin-bottom: 20px">
          <el-table-column prop="targetProjectId" :label="t('secrets.project')" min-width="140">
            <template #default="{ row }">{{ projectName(row.targetProjectId) }}</template>
          </el-table-column>
          <el-table-column prop="createdAt" :label="t('common.createdAt')" min-width="150">
            <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
          </el-table-column>
          <el-table-column v-if="canWriteRow(activeAsset)" :label="t('common.actions')" width="100">
            <template #default="{ row }">
              <el-button link type="danger" @click="handleRevokeShare(row)">{{ t('assets.revokeShare') }}</el-button>
            </template>
          </el-table-column>
          <template #empty>
            <el-empty :description="t('assets.noShares')" :image-size="48" />
          </template>
        </el-table>

        <h4 class="drawer-section-title">{{ t('assets.consumersTitle') }}</h4>
        <el-table v-table-scroll="t('assets.consumersTitle')" v-loading="sharesLoading" :data="consumers" size="small" stripe>
          <el-table-column prop="flowId" :label="t('schedules.flow')" min-width="180">
            <template #default="{ row }">{{ row.flowName || row.flowId }}</template>
          </el-table-column>
          <el-table-column prop="flowVersionNo" :label="t('secrets.version')" width="100">
            <template #default="{ row }">v{{ row.flowVersionNo }}</template>
          </el-table-column>
          <template #empty>
            <el-empty :description="t('assets.noConsumers')" :image-size="48" />
          </template>
        </el-table>
      </div>
    </el-drawer>
  </section>
</template>

<script setup>
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { Plus, Refresh } from '@element-plus/icons-vue'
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
const canWriteCurrentScope = computed(() => (query.scopeType === 'GLOBAL' ? userStore.isAdmin : userStore.canOperate))
function canWriteRow(row) {
  const scope = row?.scopeType || query.scopeType
  return scope === 'GLOBAL' ? userStore.isAdmin : userStore.canOperate
}

const createVisible = ref(false)
const createForm = reactive({ scopeType: 'GLOBAL', scopeId: null, name: '', kind: 'SCHEMA', definitionJson: '{}' })

const versionsVisible = ref(false)
const versionsLoading = ref(false)
const versions = ref([])
const activeAsset = ref(null)
const draftVisible = ref(false)
const draftSaving = ref(false)
const draftForm = reactive({ assetId: '', name: '', definitionJson: '', expectedRevision: 0 })
const draftLoading = ref('')
let draftRequest = 0
let listRequest = 0
onBeforeUnmount(() => { listRequest++; draftRequest++ })
const sharesVisible = ref(false)
const sharesLoading = ref(false)
const shareBusy = ref(false)
const shareTargetProjectId = ref(null)
const shares = ref([])
const consumers = ref([])

function projectName(id) {
  const found = projects.value.find((p) => String(p.id) === String(id))
  return found ? `${found.name} (#${found.id})` : `#${id}`
}

function kindLabel(kind) {
  const key = `assets.kinds.${kind}`
  return t(key) === key ? kind : t(key)
}

function stateLabel(state) {
  const key = `assets.statuses.${state}`
  return t(key) === key ? state : t(key)
}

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

async function loadAssets() {
  const seq = ++listRequest
  draftRequest++
  draftLoading.value = ''
  assets.value = []
  loading.value = false
  if (query.scopeType === 'PROJECT' && !query.scopeId) {
    assets.value = []
    return
  }
  loading.value = true
  try {
    const params = { scopeType: query.scopeType }
    if (query.scopeType === 'PROJECT') params.scopeId = query.scopeId
    const res = await etlAssetApi.list(params)
    if (seq === listRequest) assets.value = unwrapList(res, 'items')
  } catch {
    // The request layer reports load failures. Never retain another scope's rows.
  } finally {
    if (seq === listRequest) loading.value = false
  }
}

function handleScopeChange() {
  if (query.scopeType === 'PROJECT' && !query.scopeId && projects.value.length > 0) {
    query.scopeId = projects.value[0].id
  }
  loadAssets()
}

function openCreateDialog() {
  const defaultScope = query.scopeType === 'GLOBAL' && !userStore.isAdmin ? 'PROJECT' : query.scopeType
  createForm.scopeType = defaultScope
  createForm.scopeId = defaultScope === 'PROJECT' ? (query.scopeId || projects.value[0]?.id || null) : null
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
  const rawJson = createForm.definitionJson.trim()
  try {
    JSON.parse(rawJson)
  } catch {
    ElMessage.warning(t('assets.invalidJson'))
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
    versions.value = unwrapList(res, 'versions')
  } catch {
    versions.value = []
  } finally {
    versionsLoading.value = false
  }
}

async function openDraftDialog(row) {
  if (draftSaving.value || !canWriteRow(row) || row.lifecycleState === 'ARCHIVED') return
  const seq = ++draftRequest
  draftLoading.value = row.assetId
  try {
    const res = await etlAssetApi.detail(row.assetId)
    if (seq !== draftRequest || !canWriteRow(row)) return
    const detail = res?.data ?? res
    if (detail?.assetId !== row.assetId || !Number.isSafeInteger(detail.revision) || detail.revision < 0 ||
        detail.lifecycleState === 'ARCHIVED' || !canWriteRow(detail)) {
      ElMessage.warning(t('assets.refreshRequired'))
      return
    }
    // The detail endpoint returns version metadata only, not the definition body.
    Object.assign(draftForm, { assetId: row.assetId, name: detail.name || row.name,
      expectedRevision: detail.revision, definitionJson: '' })
    draftVisible.value = true
  } catch {
    // The request layer reports the error. Never open a fallback draft.
  } finally {
    if (seq === draftRequest) draftLoading.value = ''
  }
}

async function submitDraft() {
  if (!draftVisible.value || draftSaving.value || !canWriteCurrentScope.value) return
  const raw = draftForm.definitionJson.trim()
  try {
    JSON.parse(raw)
  } catch {
    ElMessage.warning(t('assets.invalidJson'))
    return
  }
  draftSaving.value = true
  try {
    await etlAssetApi.saveDraft(draftForm.assetId, {
      definitionJson: raw,
      expectedRevision: draftForm.expectedRevision
    })
    ElMessage.success(t('assets.draftSaved'))
    draftVisible.value = false
    await loadAssets()
  } catch {
    // The request layer reports the error; retain the entered definition for review.
  } finally {
    draftSaving.value = false
  }
}

async function openSharesDrawer(row) {
  activeAsset.value = row
  shareTargetProjectId.value = projects.value[0]?.id || null
  sharesVisible.value = true
  await reloadSharesAndConsumers(row.assetId)
}

async function reloadSharesAndConsumers(assetId) {
  sharesLoading.value = true
  try {
    const [shareRes, consumerRes] = await Promise.allSettled([
      etlAssetApi.listShares(assetId),
      etlAssetApi.listConsumers(assetId)
    ])
    shares.value = shareRes.status === 'fulfilled' ? unwrapList(shareRes.value, 'shares') : []
    consumers.value = consumerRes.status === 'fulfilled' ? unwrapList(consumerRes.value, 'consumers') : []
  } finally {
    sharesLoading.value = false
  }
}

async function handleGrantShare() {
  if (!activeAsset.value || !shareTargetProjectId.value) {
    ElMessage.warning(t('secrets.selectProject'))
    return
  }
  shareBusy.value = true
  try {
    await etlAssetApi.grantShare(activeAsset.value.assetId, { targetProjectId: shareTargetProjectId.value })
    ElMessage.success(t('assets.shareGranted'))
    await reloadSharesAndConsumers(activeAsset.value.assetId)
  } finally {
    shareBusy.value = false
  }
}

async function handleRevokeShare(row) {
  if (!activeAsset.value) return
  shareBusy.value = true
  try {
    await etlAssetApi.revokeShare(activeAsset.value.assetId, row.targetProjectId)
    ElMessage.success(t('assets.shareRevoked'))
    await reloadSharesAndConsumers(activeAsset.value.assetId)
  } finally {
    shareBusy.value = false
  }
}

onMounted(async () => {
  await loadProjects()
  await loadAssets()
})
</script>

<style scoped>
.drawer-section-title { margin: 0 0 10px; font-size: 14px; font-weight: 600; }
.share-grant-row { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; margin-bottom: 12px; }
</style>

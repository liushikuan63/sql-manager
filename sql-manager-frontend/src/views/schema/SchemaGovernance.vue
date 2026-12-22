<template>
  <div class="schema-governance">
    <div class="gov-header">
      <h2>{{ t('schemaGov.title') }}</h2>
    </div>

    <el-alert v-if="!userStore.canOperate" type="info" :closable="false" :title="t('schemaGov.viewerHint')" />
    <el-alert v-else-if="sourcesFailed" type="error" :closable="false" :title="t('wizard.sourcesUnavailable')" />
    <el-tabs v-model="activeTab">
      <el-tab-pane v-if="userStore.canOperate" :label="t('schemaGov.diffTab')" name="diff">
        <div class="gov-toolbar">
          <el-select v-model="srcDatasourceId" :placeholder="t('schemaGov.sourceDatasource')" style="width: 210px">
            <el-option v-for="ds in datasources" :key="ds.id" :label="ds.name" :value="ds.id" />
          </el-select>
          <el-input v-model="srcSchema" :placeholder="t('schemaGov.sourceSchema')" style="width: 140px" />
          <el-select v-model="dstDatasourceId" :placeholder="t('schemaGov.targetDatasource')" style="width: 210px">
            <el-option v-for="ds in datasources" :key="ds.id" :label="ds.name" :value="ds.id" />
          </el-select>
          <el-input v-model="dstSchema" :placeholder="t('schemaGov.targetSchema')" style="width: 140px" />
          <el-button type="primary" :loading="loading" @click="executeDiff">
            {{ t('schemaGov.runDiff') }}
          </el-button>
        </div>

        <div v-if="diffResult" class="diff-output">
          <div class="diff-summary">
            <el-tag type="success">+{{ diffResult.addedTableCount }} {{ t('schemaGov.added') }}</el-tag>
            <el-tag type="warning">~{{ diffResult.modifiedTableCount }} {{ t('schemaGov.modified') }}</el-tag>
            <el-tag type="danger">-{{ diffResult.droppedTableCount }} {{ t('schemaGov.dropped') }}</el-tag>
            <el-button
              v-if="canInspect"
              size="small"
              type="warning"
              plain
              data-testid="schema-ddl-dryrun-btn"
              :loading="ddlBusy"
              @click="runDdlDryRun"
            >
              {{ t('schemaGov.dryRunDdl') }}
            </el-button>
            <el-button
              v-if="canInspect && ddlInspection"
              size="small"
              type="danger"
              data-testid="schema-ddl-apply-btn"
              :disabled="confirmationPending"
              :loading="ddlBusy"
              @click="executeDdlApply"
            >
              {{ t('schemaGov.applyDdl') }}
            </el-button>
          </div>
          <el-alert
            v-if="diffResult.blocked || pgChanges.length"
            class="ddl-impact"
            data-testid="schema-ddl-impact"
            :type="diffResult.blocked ? 'error' : 'warning'"
            :title="diffResult.blocked ? t('dfSchema.blocked') : t('dfSchema.lock')"
            :closable="false"
            show-icon
          >
            <div v-if="diffResult.blocked">{{ t('dfSchema.lock') }}</div>
            <div v-for="change in pgChanges" :key="change.name">
              <strong>{{ change.name }}</strong> · {{ change.nullabilityAction || 'TYPE' }}
              <span v-if="change.beforeType && change.afterType"> · {{ change.beforeType }} → {{ change.afterType }}</span>
              <span v-if="change.nullCount != null"> · NULL: {{ change.nullCount }}</span>
              <span v-if="change.blockedReason === 'NULL_BACKFILL_REQUIRED'"> · {{ t('dfSchema.backfill') }}</span>
              <span v-else-if="change.blockedReason"> · {{ t('dfSchema.unavailable') }}</span>
            </div>
          </el-alert>
          <div v-if="canInspect && ddlInspection" class="ddl-inspection-box" data-testid="schema-ddl-inspection">
            <el-alert
              :type="ddlInspection.destructive ? 'warning' : 'info'"
              :title="inspectionTitle"
              :description="ddlInspection.otherDestructive ? t('schemaGov.destructiveWarning') : undefined"
              show-icon
              :closable="false"
            />
            <el-checkbox
              v-if="ddlInspection.destructive"
              v-model="confirmDestructive"
              data-testid="schema-ddl-confirm-checkbox"
              style="margin-top: 8px"
            >
              {{ t('schemaGov.confirmDestructiveLabel') }}
            </el-checkbox>
          </div>
          <el-table :data="diffResult.tables || []" border size="small" style="margin-top: 10px">
            <el-table-column prop="tableName" :label="t('schemaGov.tableName')" width="220" />
            <el-table-column prop="changeType" :label="t('schemaGov.changeType')" width="120">
              <template #default="{ row }">
                <el-tag :type="changeTagType(row.changeType)" size="small">{{ changeTypeLabel(row.changeType) }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column :label="t('schemaGov.ddlPreview')">
              <template #default="{ row }">
                <pre class="ddl-pre">{{ (row.ddl || []).join('\n') }}</pre>
              </template>
            </el-table-column>
          </el-table>
        </div>
        <el-empty v-else :description="t('schemaGov.emptyDiff')" :image-size="64" />
      </el-tab-pane>

      <el-tab-pane v-if="userStore.canOperate" :label="t('schemaGov.dictionaryTab')" name="dictionary">
        <div class="gov-toolbar">
          <el-select v-model="dictDatasourceId" :placeholder="t('schemaGov.sourceDatasource')" style="width: 220px">
            <el-option v-for="ds in datasources" :key="ds.id" :label="ds.name" :value="ds.id" />
          </el-select>
          <el-input v-model="dictSchema" :placeholder="t('schemaGov.sourceSchema')" style="width: 150px" />
          <el-button type="primary" :loading="loading" @click="loadDictionary">
            {{ t('schemaGov.generateDict') }}
          </el-button>
          <el-button v-if="dictMarkdown" @click="downloadMarkdown">
            {{ t('schemaGov.downloadMd') }}
          </el-button>
        </div>
        <pre v-if="dictMarkdown" class="markdown-preview">{{ dictMarkdown }}</pre>
        <el-empty v-else :description="t('schemaGov.emptyDict')" :image-size="64" />
      </el-tab-pane>

      <el-tab-pane v-if="userStore.canOperate" :label="t('schemaGov.erTab')" name="er">
        <div class="gov-toolbar">
          <el-select v-model="erDatasourceId" :placeholder="t('schemaGov.sourceDatasource')" style="width: 220px">
            <el-option v-for="ds in datasources" :key="ds.id" :label="ds.name" :value="ds.id" />
          </el-select>
          <el-input v-model="erSchema" :placeholder="t('schemaGov.sourceSchema')" style="width: 150px" />
          <el-button type="primary" :loading="loading" @click="loadErGraph">
            {{ t('schemaGov.loadEr') }}
          </el-button>
        </div>
        <div v-if="erGraph" class="er-canvas-wrap">
          <VueFlow :nodes="erGraph.nodes || []" :edges="erGraph.edges || []" fit-view-on-init>
            <template #node-erTable="{ data }">
              <div class="er-node">
                <div class="er-node-title">{{ data.tableName }}</div>
                <div v-for="col in (data.columns || []).slice(0, 10)" :key="col.name" class="er-node-col">
                  <span>{{ col.primaryKey ? '🔑 ' : '' }}{{ col.name }}</span>
                  <span class="er-col-type">{{ col.type }}</span>
                </div>
                <div v-if="(data.columns || []).length > 10" class="er-node-more">
                  {{ t('schemaGov.moreColumns', { count: data.columns.length - 10 }) }}
                </div>
              </div>
            </template>
          </VueFlow>
        </div>
        <el-empty v-else :description="t('schemaGov.emptyEr')" :image-size="64" />
      </el-tab-pane>

      <el-tab-pane :label="t('schemaGov.baselinesTab')" name="baselines">
        <div class="gov-toolbar">
          <el-select v-if="userStore.canOperate" v-model="baselineDatasourceId" :placeholder="t('schemaGov.targetDatasource')" clearable style="width: 220px">
            <el-option v-for="ds in datasources" :key="ds.id" :label="ds.name" :value="ds.id" />
          </el-select>
          <el-input v-else v-model.trim="baselineDatasourceId" inputmode="numeric" maxlength="16"
            :aria-label="t('schemaGov.authorizedSourceId')" :placeholder="t('schemaGov.authorizedSourceId')" clearable style="width: 220px" />
          <el-button type="primary" :disabled="!baselineId" :loading="baselinesLoading" data-testid="schema-baselines-refresh-btn" @click="loadBaselines">
            {{ t('schemaGov.loadBaselines') }}
          </el-button>
        </div>
        <el-table :data="baselines" border size="small" data-testid="schema-baselines-table" :empty-text="baselineId ? undefined : t('schemaGov.selectForHistory')">
          <el-table-column prop="id" :label="t('schemaGov.baselineId')" width="220" show-overflow-tooltip />
          <el-table-column prop="datasourceId" :label="t('schemaGov.targetDatasource')" width="120" />
          <el-table-column prop="schemaName" :label="t('schemaGov.targetSchema')" width="140" />
          <el-table-column prop="ddlExecuted" :label="t('schemaGov.ddlExecuted')" min-width="240" show-overflow-tooltip />
          <el-table-column prop="createdAt" :label="t('schemaGov.createdAt')" width="180" />
        </el-table>
      </el-tab-pane>
    </el-tabs>
  </div>
</template>

<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { VueFlow } from '@vue-flow/core'
import { ElMessage } from 'element-plus'
import { useI18n } from 'vue-i18n'
import { useUserStore } from '@/stores/user'
import { loadSourceOptions } from '@/utils/sourceOptions'
import {
  applySchemaDdl,
  dryRunSchemaDdl,
  getSchemaDictionary,
  getSchemaErGraph,
  listSchemaBaselines,
  runSchemaDiff
} from '@/api/workbench'

const { t } = useI18n()

const userStore = useUserStore()
const activeTab = ref(userStore.canOperate ? 'diff' : 'baselines')
const datasources = ref([])
const sourcesFailed = ref(false)
const loading = ref(false)

const srcDatasourceId = ref(null)
const srcSchema = ref('')
const dstDatasourceId = ref(null)
const dstSchema = ref('')
const diffResult = ref(null)
const ddlInspection = ref(null)
const confirmDestructive = ref(false)
const ddlBusy = ref(false)
const canInspect = computed(() => !diffResult.value?.blocked && diffResult.value?.ddlStatements?.length > 0)
const confirmationPending = computed(() => Boolean(ddlInspection.value?.destructive && !confirmDestructive.value))
const inspectionTitle = computed(() => {
  if (ddlInspection.value?.temporalPrecisionReview) return t('dfSchema.temporalPrecision')
  return ddlInspection.value?.destructive ? t('schemaGov.destructiveWarning') : t('schemaGov.safeDdlNotice')
})
const pgChanges = computed(() => (diffResult.value?.tables || []).flatMap(table =>
  (table.columnChanges || []).filter(change => change.lockMode === 'ACCESS EXCLUSIVE')
    .map(change => ({ ...change, name: `${table.tableName}.${change.columnName}` }))
))
let diffVersion = 0

function invalidateDiff() {
  diffVersion++
  diffResult.value = null
  ddlInspection.value = null
  confirmDestructive.value = false
}

watch([srcDatasourceId, srcSchema, dstDatasourceId, dstSchema], invalidateDiff, { flush: 'sync' })
const baselineDatasourceId = ref(null)
const baselines = ref([])
const baselinesLoading = ref(false)
const baselineId = computed(() => {
  const value = baselineDatasourceId.value
  return /^[1-9]\d*$/.test(String(value)) && Number.isSafeInteger(Number(value)) ? Number(value) : null
})
let baselineRequest = 0
watch(baselineDatasourceId, () => {
  baselineRequest++
  baselinesLoading.value = false
  baselines.value = []
}, { flush: 'sync' })

const dictDatasourceId = ref(null)
const dictSchema = ref('')
const dictMarkdown = ref('')

const erDatasourceId = ref(null)
const erSchema = ref('')
const erGraph = ref(null)

function unwrap(res) {
  return res && typeof res === 'object' && 'code' in res && 'data' in res ? res.data : res
}

function changeTagType(type) {
  if (type === 'ADDED') return 'success'
  if (type === 'DROPPED') return 'danger'
  return 'warning'
}

function changeTypeLabel(type) {
  if (type === 'ADDED') return t('schemaGov.added')
  if (type === 'MODIFIED') return t('schemaGov.modified')
  if (type === 'DROPPED') return t('schemaGov.dropped')
  return type || '-'
}

let disposed = false
onBeforeUnmount(() => { disposed = true })
async function loadDatasources() {
  if (!userStore.canOperate) return
  const current = () => !disposed && userStore.canOperate
  try {
    const options = await loadSourceOptions({ silent: true, current })
    if (current()) datasources.value = options
  } catch {
    if (current()) sourcesFailed.value = true
  }
}

async function executeDiff() {
  if (!srcDatasourceId.value || !dstDatasourceId.value) {
    ElMessage.warning(t('schemaGov.selectBoth'))
    return
  }
  invalidateDiff()
  const version = diffVersion
  loading.value = true
  try {
    const res = await runSchemaDiff({
      sourceDatasourceId: srcDatasourceId.value,
      sourceSchema: srcSchema.value,
      targetDatasourceId: dstDatasourceId.value,
      targetSchema: dstSchema.value
    })
    if (version === diffVersion) diffResult.value = unwrap(res) || null
  } finally {
    loading.value = false
  }
}

async function runDdlDryRun() {
  if (!dstDatasourceId.value || !canInspect.value) return
  const version = diffVersion
  ddlInspection.value = null
  ddlBusy.value = true
  try {
    const res = await dryRunSchemaDdl({
      datasourceId: dstDatasourceId.value,
      schemaName: dstSchema.value,
      statements: diffResult.value.ddlStatements
    })
    if (version !== diffVersion) return
    ddlInspection.value = unwrap(res) || null
    confirmDestructive.value = false
  } catch (err) {
    if (version === diffVersion) ElMessage.error(err?.message || t('schemaGov.ddlDryRunFailed'))
  } finally {
    ddlBusy.value = false
  }
}

async function executeDdlApply() {
  if (!userStore.canOperate || !dstDatasourceId.value || !canInspect.value || !ddlInspection.value || confirmationPending.value) return
  const version = diffVersion
  const targetId = dstDatasourceId.value
  ddlBusy.value = true
  try {
    await applySchemaDdl({
      datasourceId: targetId,
      schemaName: dstSchema.value,
      statements: ddlInspection.value.statements || diffResult.value?.ddlStatements || [],
      confirmDestructive: confirmDestructive.value,
      confirmToken: ddlInspection.value.confirmToken
    })
    ElMessage.success(t('schemaGov.ddlApplySuccess'))
    if (version === diffVersion && !disposed && userStore.canOperate) {
      invalidateDiff()
      baselineDatasourceId.value = targetId
      await loadBaselines()
    }
  } catch (err) {
    if (err?.message?.includes('NULL_BACKFILL_REQUIRED')) {
      if (version === diffVersion) invalidateDiff()
      ElMessage.error(t('dfSchema.backfill'))
    } else {
      ElMessage.error(err?.message || t('schemaGov.ddlApplyFailed'))
    }
  } finally {
    ddlBusy.value = false
  }
}

async function loadBaselines() {
  const datasourceId = baselineId.value
  if (!datasourceId || disposed || baselinesLoading.value) return
  const request = ++baselineRequest
  const current = () => !disposed && request === baselineRequest
  baselinesLoading.value = true
  try {
    const payload = unwrap(await listSchemaBaselines({ datasourceId }))
    if (current()) baselines.value = Array.isArray(payload) ? payload : []
  } catch {
    if (current()) baselines.value = []
  } finally {
    if (current()) baselinesLoading.value = false
  }
}

async function loadDictionary() {
  if (!dictDatasourceId.value) return
  loading.value = true
  try {
    const res = await getSchemaDictionary({
      datasourceId: dictDatasourceId.value,
      schemaName: dictSchema.value,
      format: 'MARKDOWN'
    })
    const payload = unwrap(res)
    dictMarkdown.value = typeof payload === 'string' ? payload : (payload?.markdown || '')
  } finally {
    loading.value = false
  }
}

function downloadMarkdown() {
  const blob = new Blob([dictMarkdown.value], { type: 'text/markdown;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = 'data-dictionary.md'
  a.click()
  URL.revokeObjectURL(url)
}

async function loadErGraph() {
  if (!erDatasourceId.value) return
  loading.value = true
  try {
    const res = await getSchemaErGraph({
      datasourceId: erDatasourceId.value,
      schemaName: erSchema.value
    })
    erGraph.value = unwrap(res) || null
  } finally {
    loading.value = false
  }
}

watch(() => userStore.canOperate, allowed => {
  if (!allowed) {
    activeTab.value = 'baselines'
    datasources.value = []
    baselineDatasourceId.value = null
    invalidateDiff()
  }
})

onMounted(loadDatasources)
</script>

<style scoped>
.schema-governance {
  padding: 16px;
}
.gov-toolbar {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 12px;
}
.diff-summary {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}
.ddl-impact {
  margin-top: 10px;
  overflow-wrap: anywhere;
}
.ddl-pre,
.markdown-preview {
  margin: 0;
  padding: 10px;
  background: var(--el-fill-color-light);
  border-radius: 6px;
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  font-size: 12px;
  white-space: pre-wrap;
}
.er-canvas-wrap {
  height: 520px;
  border: 1px solid var(--el-border-color-light);
  border-radius: 8px;
}
.er-node {
  min-width: 200px;
  background: var(--el-bg-color);
  border: 1px solid var(--el-border-color);
  border-radius: 6px;
  overflow: hidden;
  font-size: 12px;
}
.er-node-title {
  background: var(--el-color-primary-light-9);
  font-weight: 600;
  padding: 6px 10px;
  border-bottom: 1px solid var(--el-border-color-lighter);
}
.er-node-col {
  display: flex;
  justify-content: space-between;
  padding: 4px 10px;
  gap: 12px;
}
.er-col-type {
  color: var(--el-text-color-secondary);
}
.er-node-more {
  padding: 4px 10px 6px;
  font-size: 11px;
  color: var(--el-text-color-secondary);
  border-top: 1px dashed var(--el-border-color-lighter);
}
</style>

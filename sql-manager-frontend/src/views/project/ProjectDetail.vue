<!--
  ProjectDetail.vue - 项目详情与任务监控
  功能：任务列表展示、实时进度条（5秒轮询）、启停控制按钮、断点续传状态展示
-->
<template>
  <section class="project-detail" aria-labelledby="project-detail-title">
    <!-- 项目信息 -->
    <el-card shadow="never" class="info-card">
      <template #header>
        <div class="card-header">
          <h1 id="project-detail-title">{{ t('project.detail') }}</h1>
          <div>
            <el-button v-if="canOperate" type="primary" :disabled="!projectReady" @click="editVisible = true">{{ t('common.edit') }}</el-button>
            <el-button @click="$router.back()">{{ t('common.back') }}</el-button>
          </div>
        </div>
      </template>
      <el-descriptions v-if="project" :column="isMobile ? 1 : 3" border>
        <el-descriptions-item :label="t('project.name')">{{ project.name }}</el-descriptions-item>
        <el-descriptions-item :label="t('common.status')">
          <el-tag :type="statusTagType(project.status)" size="small">{{ statusLabel(project.status) }}</el-tag>
        </el-descriptions-item>
        <el-descriptions-item :label="t('project.createdAt')">{{ project.createTime }}</el-descriptions-item>
        <el-descriptions-item :label="t('project.sourceDatasource')">{{ srcSourceName }}</el-descriptions-item>
        <el-descriptions-item :label="t('project.targetDatasource')">{{ destSourceName }}</el-descriptions-item>
        <el-descriptions-item :label="t('project.tableStrategy')">{{ createTableStrategyLabel }}</el-descriptions-item>
        <el-descriptions-item :label="t('common.remark')" :span="isMobile ? 1 : 3">{{ project.description || '-' }}</el-descriptions-item>
      </el-descriptions>
    </el-card>

    <!-- 项目成员与 ACL 管理 -->
    <ProjectMembersPanel v-if="projectId" :project-id="projectId" :can-manage="canOperate" />

    <!-- 任务列表 -->
    <el-card shadow="never" class="task-card">
      <template #header>
        <div class="card-header">
          <span>{{ t('task.title') }}</span>
          <el-button type="primary" size="small" @click="loadTasks">
            <el-icon><Refresh /></el-icon> {{ t('task.refresh') }}
          </el-button>
        </div>
      </template>

      <div class="refresh-status" role="status" aria-live="polite">
        <span>{{ lastSuccessfulAt
          ? t('task.lastSuccessfulRefresh', { time: lastSuccessfulLabel }) : t('task.refreshNever') }}</span>
        <span :class="{ 'failed-tasks': failedTaskCount > 0 }">
          {{ t('task.projectFailedCount', { count: failedCountLabel }) }}
        </span>
        <span v-if="refreshFailed" class="refresh-warning">{{ t('task.refreshFailed') }}</span>
        <span v-if="isStale" class="refresh-warning">{{ t('task.refreshStale') }}</span>
        <span v-if="progressFailedCount" class="refresh-warning">{{ t('task.progressRefreshPartial', { count: progressFailedCount }) }}</span>
      </div>

      <!-- 状态筛选栏：常用分组 + 具体状态独立筛选（后端 statusGroup 支持直接传状态码数字） -->
      <div class="filter-bar">
        <span class="filter-label">{{ t('task.filter') }}</span>
        <el-radio-group v-model="statusGroup" size="small" @change="onFilterChange">
          <el-radio-button value="all">{{ t('common.all') }}</el-radio-button>
          <el-radio-button value="unfinished">{{ t('task.unfinished') }}</el-radio-button>
          <el-radio-button value="completed">{{ statusLabel(3) }}</el-radio-button>
          <el-radio-button value="8">{{ statusLabel(8) }}</el-radio-button>
          <el-radio-button value="7">{{ statusLabel(7) }}</el-radio-button>
          <el-radio-button value="2">{{ statusLabel(2) }}</el-radio-button>
          <el-radio-button value="1">{{ statusLabel(1) }}</el-radio-button>
          <el-radio-button value="4">{{ statusLabel(4) }}</el-radio-button>
          <el-radio-button value="5">{{ statusLabel(5) }}</el-radio-button>
          <el-radio-button value="6">{{ statusLabel(6) }}</el-radio-button>
        </el-radio-group>
        <span class="filter-hint">{{ t('task.filterHint') }}</span>
      </div>

      <!-- 批量操作栏 -->
      <div v-if="canOperate" class="batch-bar">
        <span class="batch-info">{{ t('task.selected', { count: selectedTasks.length }) }}</span>
        <el-button type="success" size="small" :loading="batchActioning" :disabled="batchActioning || selectedTasks.length === 0" @click="handleBatchAction('start')">
          {{ t('task.batchStart') }}
        </el-button>
        <el-button type="warning" size="small" :loading="batchActioning" :disabled="batchActioning || selectedTasks.length === 0" @click="handleBatchAction('pause')">
          {{ t('task.batchPause') }}
        </el-button>
        <el-button type="danger" size="small" :loading="batchActioning" :disabled="batchActioning || selectedTasks.length === 0" @click="handleBatchAction('cancel')">
          {{ t('task.batchCancel') }}
        </el-button>
      </div>

      <el-table
        v-table-scroll="t('task.title')"
        :data="tasks"
        v-loading="loading"
        @selection-change="onSelectionChange"
        max-height="600"
      >
        <el-table-column v-if="canOperate" type="selection" width="45" />
        <el-table-column prop="id" label="ID" width="70" />
        <el-table-column :label="t('task.sourceTable')" min-width="160" show-overflow-tooltip>
          <template #default="{ row }">
            {{ row.srcSchema ? row.srcSchema + '.' : '' }}{{ row.srcTable }}
          </template>
        </el-table-column>
        <el-table-column :label="t('task.targetTable')" min-width="160" show-overflow-tooltip>
          <template #default="{ row }">
            {{ row.destSchema ? row.destSchema + '.' : '' }}{{ row.destTable }}
          </template>
        </el-table-column>
        <el-table-column :label="t('task.mode')" width="80" align="center">
          <template #default="{ row }">
            {{ migrateModeLabel(row.migrateMode) }}
          </template>
        </el-table-column>
        <el-table-column :label="t('common.status')" width="120" align="center">
          <template #default="{ row }">
            <!-- 失败任务：悬浮展示「分类+修复建议+原始报错」三段式诊断信息（对标 DTS 失败诊断） -->
            <el-tooltip
              v-if="row.status === 4 && (row.lastError || row.failureCode)"
              :content="failedDiagnosisHtml(row)"
              placement="top"
              :show-after="300"
              raw-content
              popper-class="error-tooltip"
            >
              <div style="display: flex; flex-direction: column; align-items: center; gap: 4px; cursor: pointer">
                <el-tag :type="statusTagType(row.status)" size="small">
                  {{ statusLabel(row.status) }}
                  <el-icon style="margin-left: 2px"><WarningFilled /></el-icon>
                </el-tag>
                <!-- 分类标签：无需悬浮即可看出失败归因，颜色与失败标签呼应 -->
                <el-tag v-if="diag(row).category" size="small" type="danger" effect="plain">
                  {{ diag(row).category }}
                </el-tag>
              </div>
            </el-tooltip>
            <el-tag v-else :type="statusTagType(row.status)" size="small" :class="{ 'status-running': row.status === 2 }">{{ statusLabel(row.status) }}</el-tag>
            <el-tag v-if="row.status === 3 && row.failureCode === 'deferredConstraintFailed'" type="warning" size="small">{{ t('task.constraintWarningShort') }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column :label="t('task.progress')" min-width="240">
          <template #default="{ row }">
            <!-- 未开始执行（非运行中）且总行数尚未统计的任务：显示占位，避免误导性的 xxx/0 行 -->
            <div v-if="!hasProgress(row)" class="progress-placeholder">{{ t('task.pendingStatistics') }}</div>
            <template v-else>
              <el-progress
                :percentage="getProgress(row)"
                :status="row.status === 3 ? 'success' : row.status === 4 ? 'exception' : null"
                :stroke-width="16"
              />
              <div class="progress-detail">
                <span>{{ t('task.rows', { count: `${formatNumber(row.migratedRows || 0)} / ${formatNumber(row.totalRows || 0)}` }) }}</span>
                <span v-if="row.speed != null && row.speed > 0" class="speed-info">
                  {{ t('task.rowsPerSecond', { count: formatNumber(row.speed) }) }}
                </span>
                <span v-if="row.estimatedRemainingSec > 0" class="eta-info">
                  {{ t('task.remaining', { duration: formatDuration(row.estimatedRemainingSec) }) }}
                </span>
              </div>
            </template>
          </template>
        </el-table-column>
        <el-table-column :label="t('task.checkpoint')" width="160">
          <template #default="{ row }">
            <div v-if="row.status === 2 || row.status === 7 || row.status === 8 || row.lastPkValue">
              <div v-if="row.currentBatch">{{ t('task.currentBatch', { batch: row.currentBatch }) }}</div>
              <el-tooltip v-if="row.lastPkValue" :content="t('task.checkpointPrimaryKey', { value: row.lastPkValue })" placement="top">
                <el-tag type="info" size="small" effect="plain" class="pk-tag">
                  <el-icon><Position /></el-icon>
                  <span class="pk-text">{{ row.lastPkValue }}</span>
                </el-tag>
              </el-tooltip>
              <span v-if="!row.currentBatch && !row.lastPkValue" style="color: var(--el-text-color-secondary)">-</span>
            </div>
            <span v-else style="color: var(--el-text-color-secondary)">-</span>
          </template>
        </el-table-column>
        <el-table-column :label="t('common.operation')" width="120" fixed="right" align="center">
          <template #default="{ row }">
            <template v-if="requiresManualReconciliation(row)">
              <span style="color: var(--el-color-warning); font-size: 12px">{{ t('task.manualReconciliation') }}</span>
            </template>
            <template v-else-if="canOperate && (row.status === 1 || row.status === 4)">
              <el-button link type="success" size="small" :loading="actioningTaskId === row.id" :disabled="!!actioningTaskId || batchActioning" @click="taskAction(row.id, 'start')">{{ t('task.start') }}</el-button>
            </template>
            <template v-else-if="canOperate && (row.status === 2 || row.status === 7)">
              <el-button link type="warning" size="small" :loading="actioningTaskId === row.id" :disabled="!!actioningTaskId || batchActioning" @click="taskAction(row.id, 'pause')">{{ t('task.pause') }}</el-button>
            </template>
            <template v-else-if="canOperate && row.status === 5">
              <el-button link type="primary" size="small" :loading="actioningTaskId === row.id" :disabled="!!actioningTaskId || batchActioning" @click="taskAction(row.id, 'resume')">{{ t('task.resume') }}</el-button>
            </template>
            <template v-else-if="canOperate && row.status === 3">
              <el-button link type="primary" size="small" :disabled="!!actioningTaskId || batchActioning" @click="handleValidation(row.id)">{{ t('task.validate') }}</el-button>
            </template>
            <template v-else-if="row.status === 6 || row.status === 8">
              <span style="color: var(--el-text-color-secondary); font-size: 12px">-</span>
            </template>
            <el-dropdown trigger="click" size="small" style="margin-left: 4px">
              <el-button link type="info" size="small" :aria-label="t('task.moreActions', { id: row.id })">
                <el-icon><ArrowDown /></el-icon>
              </el-button>
              <template #dropdown>
                <el-dropdown-menu>
                  <el-dropdown-item @click="openPhases(row)">{{ t('task.phaseDetails') }}</el-dropdown-item>
                  <el-dropdown-item v-if="row.status === 3" @click="$router.push(`/validation/${row.id}`)">
                    {{ t('validation.viewReport') }}
                  </el-dropdown-item>
                  <el-dropdown-item
                    v-if="canOperate && (row.status === 2 || row.status === 5 || row.status === 7)"
                    :disabled="!!actioningTaskId || batchActioning"
                    @click="taskAction(row.id, 'cancel')"
                  >
                    {{ t('task.cancelTask') }}
                  </el-dropdown-item>
                  <el-dropdown-item
                    v-if="canOperate && row.status === 4 && !requiresManualReconciliation(row)"
                    :disabled="!!actioningTaskId || batchActioning"
                    @click="taskAction(row.id, 'retry')"
                  >
                    {{ t('task.retryTask') }}
                  </el-dropdown-item>
                  <el-dropdown-item
                    v-if="canOperate && (row.status === 1 || row.status === 4 || row.status === 5) && !requiresManualReconciliation(row)"
                    :disabled="!!actioningTaskId || batchActioning"
                    @click="taskAction(row.id, 'start')"
                  >
                    {{ t('task.startTask') }}
                  </el-dropdown-item>
                </el-dropdown-menu>
              </template>
            </el-dropdown>
          </template>
        </el-table-column>
      </el-table>

      <!-- 分页 -->
      <el-pagination
        v-model:current-page="taskPage"
        v-model:page-size="taskSize"
        :total="taskTotal"
        :page-sizes="[10, 20, 50, 100]"
        :pager-count="isMobile ? 5 : 7"
        layout="total, sizes, prev, pager, next, jumper"
        style="margin-top: 16px; justify-content: flex-end"
        @size-change="loadTasks"
        @current-change="loadTasks"
      />

      <el-empty v-if="!loading && tasks.length === 0" :description="t('task.empty')" />
    </el-card>

    <el-dialog class="workbench-form-dialog" v-model="phaseDialogVisible" :title="t('task.phaseDetails')" width="min(680px, calc(100vw - 32px))" @closed="closePhases">
      <div v-loading="phaseLoading" data-testid="task-phase-details">
        <p v-if="phaseTask">{{ t('task.phaseIdentity', { id: phaseTask.id, generation: phaseData?.executionGeneration ?? '-' }) }}</p>
        <el-alert v-if="phaseError" :title="t('task.phaseLoadFailed')" type="error" :closable="false" />
        <el-alert v-else-if="phaseData?.phases?.some(phase => phase.status === 'UNKNOWN')"
          :title="t('task.phaseUnknownHint')" type="info" :closable="false" />
        <el-alert v-if="phaseTask?.failureCode === 'deferredConstraintFailed'"
          :title="t('task.constraintWarning')" type="warning" :closable="false" />
        <el-alert v-if="requiresManualReconciliation(phaseTask)" :title="t('task.manualReconciliation')" type="warning" :closable="false" />
        <el-table v-table-scroll="t('task.phaseDetails')" :data="phaseData?.phases || []">
          <el-table-column :label="t('task.phaseName')" min-width="100">
            <template #default="{ row }">{{ t(`task.phaseNames.${row.phase}`) }}</template>
          </el-table-column>
          <el-table-column :label="t('common.status')" min-width="110">
            <template #default="{ row }"><el-tag :type="phaseTagType(row.status)">{{ t(`task.phaseStates.${row.status}`) }}</el-tag></template>
          </el-table-column>
          <el-table-column prop="updatedAt" :label="t('task.phaseUpdatedAt')" min-width="180">
            <template #default="{ row }">{{ row.updatedAt || '-' }}</template>
          </el-table-column>
        </el-table>
      </div>
      <template #footer>
        <el-button :disabled="phaseBusy || phaseLoading" @click="refreshPhases">{{ t('task.refresh') }}</el-button>
        <el-button v-if="canOperate" :loading="phaseBusy" :disabled="phaseBusy || phaseLoading || !phaseData" @click="downloadDiagnostics">{{ t('task.downloadDiagnostics') }}</el-button>
        <el-button v-if="canRetryConstraints" type="primary" :loading="phaseBusy" :disabled="phaseBusy || phaseLoading" @click="retryConstraints">{{ t('task.retryConstraints') }}</el-button>
        <el-button :disabled="phaseBusy" @click="phaseDialogVisible = false">{{ t('common.cancel') }}</el-button>
      </template>
    </el-dialog>

    <!-- 项目修改弹窗 -->
    <ProjectEditDialog v-if="canOperate && projectReady" v-model="editVisible" :project="project" @saved="loadProject" />
  </section>
</template>

<script setup>
/**
 * 项目详情与任务监控
 * 支持实时进度轮询、速率/ETA 展示、断点续传状态显示
 */
import { ref, computed, inject, onMounted, onBeforeUnmount, onUnmounted, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { ArrowDown, WarningFilled } from '@element-plus/icons-vue'
import { getProjectDetail } from '@/api/project'
import { getTaskList, getTaskProgress, taskAction as apiTaskAction, batchTaskAction,
  getTaskPhases, getTaskDiagnostics, retryTaskConstraints } from '@/api/task'
import { loadSourceOptions } from '@/utils/sourceOptions'
import { taskStatusLabel as getTaskStatusLabel, taskStatusTagType, migrateModeLabel as constMigrateModeLabel, createTableStrategyLabel as constCreateTableStrategyLabel, classifyMigrationError, dbTypeLabel, TASK_STATUS } from '@/constants'
import { confirmDanger } from '@/utils/confirm'
import { usePolling } from '@/composables/usePolling'
import { useTaskMonitor } from '@/composables/useTaskMonitor'
import { useUserStore } from '@/stores/user'
import { subscribeRealtime } from '@/utils/realtime'
import { formatNumber, formatDuration } from '@/utils/format'
import ProjectEditDialog from './ProjectEditDialog.vue'
import ProjectMembersPanel from './ProjectMembersPanel.vue'

const isMobile = inject('isMobile', false)
const route = useRoute()
const router = useRouter()
const { t, te, locale } = useI18n()
const projectId = computed(() => route.params.id)
const userStore = useUserStore()
const canOperate = computed(() => userStore.canOperate === true)
let disposed = false
let projectRequest = 0

const project = ref(null)
const projectReady = computed(() => project.value?.id != null && String(project.value.id) === String(projectId.value))
const sourceList = ref([])
// 项目修改弹窗显隐
const editVisible = ref(false)
const phaseDialogVisible = ref(false)
const phaseTask = ref(null)
const phaseData = ref(null)
const phaseLoading = ref(false)
const phaseError = ref(false)
const phaseBusy = ref(false)
let phaseRequest = 0
const canRetryConstraints = computed(() => canOperate.value && phaseTask.value?.status === 3
  && [1, 3].includes(phaseTask.value?.migrateMode) && !requiresManualReconciliation(phaseTask.value)
  && phaseData.value?.executionGeneration != null)

function phaseTagType(status) {
  if (status === 'SUCCEEDED') return 'success'
  if (status === 'FAILED') return 'danger'
  if (status === 'RUNNING' || status === 'PENDING') return 'warning'
  return 'info'
}

async function openPhases(task) {
  closePhases()
  phaseTask.value = { ...task }
  phaseDialogVisible.value = true
  await refreshPhases()
}

function closePhases() {
  phaseRequest++
  phaseData.value = null
  phaseTask.value = null
  phaseError.value = false
  phaseLoading.value = false
}

async function refreshPhases() {
  if (!phaseTask.value || disposed || !phaseDialogVisible.value) return
  const request = ++phaseRequest
  const id = phaseTask.value.id
  const project = projectId.value
  phaseLoading.value = true
  phaseError.value = false
  try {
    const response = await getTaskPhases(id)
    if (!disposed && request === phaseRequest && project === projectId.value && phaseDialogVisible.value) phaseData.value = response
  } catch (error) {
    if (!disposed && request === phaseRequest) phaseError.value = true
  } finally {
    if (!disposed && request === phaseRequest) phaseLoading.value = false
  }
}

async function downloadDiagnostics() {
  if (!canOperate.value || !phaseTask.value || !phaseData.value || phaseLoading.value || phaseError.value || phaseBusy.value || disposed) return
  const request = phaseRequest
  const taskId = phaseTask.value.id
  const generation = phaseData.value?.executionGeneration
  phaseBusy.value = true
  try {
    const data = await getTaskDiagnostics(taskId)
    if (disposed || !canOperate.value || request !== phaseRequest || !phaseDialogVisible.value) return
    if (data.taskId !== taskId || data.executionGeneration !== generation) {
      ElMessage.warning(t('task.phaseScopeChanged'))
      await refreshPhases()
      return
    }
    const url = URL.createObjectURL(new Blob([JSON.stringify(data, null, 2)], { type: 'application/json' }))
    try {
      const link = document.createElement('a')
      link.href = url
      link.download = `task-${taskId}-generation-${generation}-diagnostics.json`
      link.click()
    } finally { URL.revokeObjectURL(url) }
  } catch (error) {
    // request.js presents the server failure.
  } finally { phaseBusy.value = false }
}

async function retryConstraints() {
  if (!canRetryConstraints.value || phaseLoading.value || phaseError.value || phaseBusy.value || disposed) return
  const request = phaseRequest
  const id = phaseTask.value.id
  const generation = phaseData.value.executionGeneration
  phaseBusy.value = true
  try {
    await retryTaskConstraints(id, generation)
    if (disposed || request !== phaseRequest || !canOperate.value) return
    if (phaseTask.value.failureCode === 'deferredConstraintFailed') phaseTask.value.failureCode = null
    ElMessage.success(t('task.constraintRetrySucceeded'))
    await refreshPhases()
    await loadTasks({ force: true })
  } catch (error) {
    if (!disposed && request === phaseRequest) await refreshPhases()
  } finally { phaseBusy.value = false }
}
// ========== 轮询（企业化升级：自适应节奏 + 防重入 + 页面不可见暂停） ==========
/** 存在运行中/排队中任务时的高频轮询间隔（毫秒） */
const POLL_ACTIVE_MS = 5000
/** 无活跃任务时的低频轮询间隔（毫秒），降低服务端空转负载 */
const POLL_IDLE_MS = 30000

// ========== 分页 ==========
const taskPage = ref(1)
const taskSize = ref(20)

// ========== 状态筛选 ==========
// all=全部 / unfinished=未完成(待执行/排队中/运行中/失败/已暂停/取消中/已取消) / completed=已完成
// 也支持具体状态码（'1'~'8'）独立筛选，后端 taskList 的 statusGroup 参数直接兼容数字
const statusGroup = ref('all')

/** 切换筛选条件时重置到第一页并重新加载 */
function onFilterChange() {
  taskPage.value = 1
  return loadTasks()
}

// ========== 多选 ==========
const selectedTasks = ref([])
// v3.32：单任务操作 loading（防重复点击/并发操作同一任务）
const actioningTaskId = ref(null)
// v3.32：批量操作 loading（防重复点击）
const batchActioning = ref(false)

const { tasks, total: taskTotal, loading, lastSuccessfulAt, refreshFailed,
  progressFailedCount, failedTaskCount, failedCountForbidden, isStale, refresh: refreshTasks } = useTaskMonitor({
  getQuery: () => ({ projectId: projectId.value, page: taskPage.value, size: taskSize.value,
    statusGroup: statusGroup.value, sessionRevision: userStore.sessionRevision }),
  fetchList: ({ projectId: id, page, size, statusGroup }) => getTaskList(id, { page, size, statusGroup },
    { silent: true, timeout: 10000 }),
  fetchProgress: id => getTaskProgress(id, { timeout: 5000 }),
  onIdentityChange: () => { selectedTasks.value = [] }
})
const lastSuccessfulLabel = computed(() => lastSuccessfulAt.value == null ? ''
  : new Date(lastSuccessfulAt.value).toLocaleTimeString(locale.value))
const failedCountLabel = computed(() => {
  if (failedCountForbidden.value) return t('http.forbidden')
  return failedTaskCount.value == null ? t('common.unknown') : formatNumber(failedTaskCount.value)
})

watch(canOperate, allowed => {
  if (!allowed) {
    selectedTasks.value = []
    editVisible.value = false
    phaseDialogVisible.value = false
    closePhases()
  }
})

watch(() => userStore.sessionRevision, () => {
  phaseDialogVisible.value = false
  closePhases()
})

function onSelectionChange(selection) {
  selectedTasks.value = canOperate.value ? selection : []
}

function requiresManualReconciliation(task) {
  const code = task?.failureCode?.replace(/^task\./, '')
  return ['commitPending', 'commitOutcomeUnknown', 'targetRowMismatch', 'checkpointReconciliationRequired'].includes(code)
}

const srcSourceName = computed(() => {
  if (!project.value) return '-'
  const ds = sourceList.value.find(s => s.id === project.value.srcSourceId)
  return ds ? `${ds.name} (${dbTypeLabel(ds.dbType, t)})` : (project.value.srcSourceId ?? '-')
})

const destSourceName = computed(() => {
  if (!project.value) return '-'
  const ds = sourceList.value.find(s => s.id === project.value.destSourceId)
  return ds ? `${ds.name} (${dbTypeLabel(ds.dbType, t)})` : (project.value.destSourceId ?? '-')
})

const createTableStrategyLabel = computed(() => {
  if (!project.value) return '-'
  // 存量项目未设置建表策略(NULL)时，默认行为等同自动建表（见 constants）
  return constCreateTableStrategyLabel(project.value.createTableStrategy, t)
})

// 状态映射统一从 constants 取（与后端 1~8 状态字典一致，避免多页重复定义）
const statusTagType = taskStatusTagType
const statusLabel = (status) => getTaskStatusLabel(status, t)
const migrateModeLabel = (mode) => constMigrateModeLabel(mode, t)

// ========== 失败诊断（对标 DTS 失败分类提示） ==========

/** 对失败任务的 last_error 自动归类（规则口径见 constants.classifyMigrationError） */
function diag(row) {
  const match = classifyMigrationError(row.lastError)
  return {
    category: match.categoryKey ? t(match.categoryKey) : '',
    advice: match.adviceKey ? t(match.adviceKey) : ''
  }
}

function failureReason(row) {
  const key = row.failureCode ? `task.failure.${row.failureCode}` : ''
  const args = row.failureArgs && typeof row.failureArgs === 'object' && !Array.isArray(row.failureArgs)
    ? row.failureArgs
    : undefined
  return key && te(key) ? t(key, args) : (row.lastError || t('common.unknownReason'))
}

/** HTML 转义，防止 last_error 中的特殊字符破坏 tooltip 的 raw-content 结构 */
function escapeHtml(str) {
  return String(str || '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
}

/** 失败任务悬浮内容：已分类时展示「分类 + 修复建议 + 原始报错」三段式 */
function failedDiagnosisHtml(row) {
  const d = diag(row)
  const reasonHtml = escapeHtml(failureReason(row))
  const rawHtml = row.lastError ? escapeHtml(row.lastError) : ''
  const diagnosisHtml = d.category
    ? `<b>${escapeHtml(t('task.failureCategory', { category: d.category }))}</b><br/><span style="color:var(--el-color-primary)">${escapeHtml(t('task.recommendation', { advice: d.advice }))}</span><br/><br/>`
    : ''
  const rawDetails = rawHtml && rawHtml !== reasonHtml
    ? `<br/><span style="opacity:.8">${escapeHtml(t('task.rawDetails', { details: row.lastError }))}</span>`
    : ''
  return `${diagnosisHtml}${reasonHtml}${rawDetails}`
}

/** 任务是否已有可展示的进度：运行中(2)始终展示（实时进度），已完成(3)始终展示（含 0 行空表）；
 * 其他状态仅在总行数已统计(totalRows>0)时展示，避免未开始任务显示 xxx/0 行 */
function hasProgress(row) {
  if (row.status === 2 || row.status === 3) return true
  return !!row.totalRows && row.totalRows > 0
}

function getProgress(row) {
  if (!row.totalRows || row.totalRows === 0) {
    // 已完成的空表视为 100%，其他未统计总量的任务显示 0%
    return row.status === 3 ? 100 : 0
  }
  return Math.min(100, Math.round((row.migratedRows || 0) / row.totalRows * 100))
}

async function loadProject() {
  const request = ++projectRequest
  const id = projectId.value
  try {
    const result = await getProjectDetail(id)
    if (!disposed && request === projectRequest && id === projectId.value) project.value = result
  } catch (err) {
    // request.js 已展示加载失败原因。
  }
}

async function loadTasks(options = {}) {
  await refreshTasks({ force: options.force === true })
  if (!disposed) adjustPollingInterval()
}

/**
 * 每轮重新读取当前页，发现其他浏览器的操作；实时进度每轮最多20项、最多4并发。
 * WebSocket 只是加速提示，轮询不依赖当前页是否已有活跃任务。
 */
async function pollProgress() {
  await loadTasks()
}

/**
 * 任务操作
 * 危险操作（取消/重试）二次确认；启动/暂停/继续为可逆操作，直接执行不弹窗，
 * 降低高频操作的确认摩擦
 * @param {number} taskId 任务 ID
 * @param {string} action start / pause / resume / cancel / retry
 */
async function taskAction(taskId, action) {
  if (!canOperate.value || disposed) return
  // v3.32：防重入——同一任务或批量操作进行中时忽略新点击
  if (actioningTaskId.value || batchActioning.value) return
  const actionLabel = {
    start: t('task.start'),
    pause: t('task.pause'),
    resume: t('task.resume'),
    cancel: t('task.cancel'),
    retry: t('task.retry')
  }
  // 取消会中断迁移；重试会重新进入执行流程，但保留已提交断点。
  if (action === 'cancel' || action === 'retry') {
    const confirmed = await confirmDanger(t('task.actionConfirm', { action: actionLabel[action] }), {
      title: t('task.actionTitle'),
      confirmText: actionLabel[action]
    })
    if (!confirmed || !canOperate.value || disposed) return
  }
  actioningTaskId.value = taskId
  try {
    await apiTaskAction(taskId, action)
    ElMessage.success(t('task.actionSuccess', { action: actionLabel[action] }))
    loadTasks({ force: true })
  } catch (err) {
    // request.js 已展示操作失败原因。
  } finally {
    actioningTaskId.value = null
  }
}

/**
 * 批量操作（启动/暂停/取消）
 * 1. 取消为危险操作需二次确认（含数量），启动/暂停用 info 级轻确认；
 * 2. 批量提交前按后端状态机规则预过滤（启动仅 1/4/5；暂停仅 2/7；取消仅 2/5/7），
 *    给出准确的预期执行数提示，不符合的任务仍交给后端二次校验（双保险）；
 * 3. 后端 batch-action 内部按 taskId 去重，防止重复提交。
 */
async function handleBatchAction(action) {
  if (!canOperate.value || disposed) return
  // v3.32：防重入——单任务操作或批量操作进行中时忽略
  if (actioningTaskId.value || batchActioning.value) return
  if (selectedTasks.value.length === 0) return
  const actionLabel = { start: t('task.start'), pause: t('task.pause'), cancel: t('task.cancel') }
  // 前端预过滤：仅保留符合状态机规则的任务，给出准确提示
  const statusRule = {
    start: [TASK_STATUS.PENDING, TASK_STATUS.FAILED, TASK_STATUS.PAUSED],
    pause: [TASK_STATUS.RUNNING, TASK_STATUS.QUEUED],
    cancel: [TASK_STATUS.RUNNING, TASK_STATUS.PAUSED, TASK_STATUS.QUEUED]
  }[action]
  const validTasks = selectedTasks.value.filter(t => statusRule.includes(t.status)
    && !(action === 'start' && requiresManualReconciliation(t)))
  if (validTasks.length === 0) {
    ElMessage.warning(t('task.noEligibleTask'))
    return
  }
  const skipCount = selectedTasks.value.length - validTasks.length
  const message = t('task.batchActionConfirm', { action: actionLabel[action], count: validTasks.length }) +
    (skipCount > 0 ? t('task.batchActionSkipped', { count: skipCount }) : '')
  const confirmed = await confirmDanger(message, {
    title: t('task.batchActionTitle'),
    confirmText: actionLabel[action],
    type: action === 'cancel' ? 'warning' : 'info'
  })
  if (!confirmed || !canOperate.value || disposed) return
  batchActioning.value = true
  try {
    const taskIds = validTasks.map(t => t.id)
    const res = await batchTaskAction(taskIds, action)
    ElMessage.success(t('task.batchActionSuccess', { action: actionLabel[action], count: res.successCount }) + (res.skipCount > 0 ? t('task.batchActionSkipped', { count: res.skipCount }) : ''))
    if (Array.isArray(res.dependencyWarnings) && res.dependencyWarnings.length > 0) {
      const message = res.dependencyWarnings.map((warning) => {
        const params = warning?.messageArgs && typeof warning.messageArgs === 'object'
          ? warning.messageArgs
          : undefined
        const reason = warning?.messageKey && te(warning.messageKey)
          ? t(warning.messageKey, params)
          : (warning?.message || t('common.unknownReason'))
        return t('task.dependencyProjectWarning', {
          projectId: warning?.projectId ?? '-',
          reason
        })
      }).join('; ')
      ElMessage.warning({ message, duration: 8000, showClose: true })
    }
    loadTasks({ force: true })
  } catch (err) {
    // request.js 已展示操作失败原因。
  } finally {
    batchActioning.value = false
  }
}

/**
 * 在报告页先选择校验策略，再提交异步作业；导航本身不提前发起默认策略。
 */
function handleValidation(taskId) {
  if (!canOperate.value || disposed) return
  router.push(`/validation/${taskId}`)
}

/**
 * 自适应轮询间隔：存在运行中(2)/排队中(7)/取消中(8)任务时高频轮询（5s），
 * 否则降为低频（30s）。仅在节奏变化时重建定时器，避免频繁 clearInterval 开销
 */
function adjustPollingInterval() {
  const hasActive = tasks.value.some(t => t.status === TASK_STATUS.RUNNING
    || t.status === TASK_STATUS.QUEUED || t.status === TASK_STATUS.CANCELLING)
  setIntervalMs(hasActive ? POLL_ACTIVE_MS : POLL_IDLE_MS)
}

// 通用轮询控制器（防重入 + 页面不可见暂停 + 节奏切换 + 卸载自动清理）
// 初次挂载及从隐藏恢复时立即读取；初始列表加载也走同一防重入入口。
const { setIntervalMs } = usePolling(
  pollProgress,
  { interval: POLL_ACTIVE_MS, immediate: true }
)

onMounted(async () => {
  await loadProject()
  // 加载数据源列表用于显示名称
  // 数据源控制器仅允许 ADMIN/DBA；VIEWER 使用项目里已有的 ID，不发会返回403的请求。
  if (canOperate.value && !disposed) {
    try {
      const current = () => !disposed && canOperate.value
      const options = await loadSourceOptions({ current })
      if (current()) sourceList.value = options
    } catch (err) {}
  }
})

watch(projectId, () => {
  project.value = null
  editVisible.value = false
  phaseDialogVisible.value = false
  closePhases()
  loadProject()
})
onBeforeUnmount(() => { disposed = true; closePhases() })

// ========== v3.21：WebSocket 事件联动 ==========
/**
 * 收到本项目的任务状态事件：
 * - 事件只提示读取当前权威快照，不将缺乏版本号的旧事件直接写回行数据；
 * - 合并刷新整表，保持排序、筛选和分页身份一致，并调整轮询节奏；
 * - 批量启动会成批到达事件，pendingRefresh + 800ms 窗口合并为一次刷新。
 * WS 故障时此联动静默失效，退化为纯轮询，功能不受损。
 */
let unsubscribeRealtime = null
let refreshTimer = null

function handleRealtimeEvent(event) {
  if (disposed || event.type !== 'TASK_STATUS') return
  // projectId 类型对齐（事件为 number，路由参数为 string）
  if (Number(event.projectId) !== Number(projectId.value)) return
  // 状态跃迁触发节流整表刷新（排序/筛选可能变化）
  if (refreshTimer) clearTimeout(refreshTimer)
  refreshTimer = setTimeout(() => {
    refreshTimer = null
    loadTasks({ force: true })
  }, 800)
}

onMounted(() => {
  unsubscribeRealtime = subscribeRealtime(handleRealtimeEvent)
})

onUnmounted(() => {
  if (unsubscribeRealtime) {
    unsubscribeRealtime()
    unsubscribeRealtime = null
  }
  if (refreshTimer) {
    clearTimeout(refreshTimer)
    refreshTimer = null
  }
})
</script>

<style scoped>
.project-detail { display: flex; flex-direction: column; gap: 16px; }
.card-header { display: flex; flex-wrap: wrap; gap: 8px; justify-content: space-between; align-items: center; font-size: 16px; font-weight: 600; }
.card-header h1 { font: inherit; }
.batch-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  padding: 10px 16px;
  margin-bottom: 12px;
  background: var(--workbench-panel-muted);
  border-radius: 4px;
}
.batch-bar .el-button + .el-button { margin-left: 0; }
.batch-info { font-size: 14px; color: var(--el-text-color-regular); }
.batch-info b { color: var(--el-color-primary); }
.filter-bar {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 12px;
  flex-wrap: wrap;
}
.filter-bar .el-radio-group { gap: 6px; }
.filter-bar :deep(.el-radio-button__inner) {
  border-inline-start: var(--el-border);
  border-radius: 5px;
  box-shadow: none;
}
@media (max-width: 767px) {
  .batch-bar { padding: 10px; }
  .batch-info { flex-basis: 100%; }
}
.filter-label { font-size: 14px; color: var(--el-text-color-regular); }
.refresh-status { display: flex; flex-wrap: wrap; gap: 8px 16px; margin-bottom: 12px; font-size: 12px; color: var(--el-text-color-secondary); }
.refresh-warning { color: var(--el-color-warning-dark-2); }
.failed-tasks { color: var(--el-color-danger); }
.filter-hint { font-size: 12px; color: var(--el-text-color-secondary); margin-left: auto; }
.progress-detail { font-size: 12px; color: var(--el-text-color-secondary); margin-top: 4px; display: flex; gap: 12px; align-items: center; }
.speed-info { color: var(--el-color-primary); }
.eta-info { color: var(--el-color-warning); }
:deep(.error-tooltip) {
  max-width: 400px;
  line-height: 1.5;
  word-break: break-all;
}
/* 运行中状态标签：蓝色呼吸动画，与排队中的静态灰色标签区分 */
.status-running {
  animation: status-pulse 1.6s ease-in-out infinite;
}
/* 未开始执行任务的进度占位：避免显示误导性的 xxx/0 行 */
.progress-placeholder {
  color: var(--el-text-color-secondary);
  font-size: 12px;
  padding: 6px 0;
}
/* 断点值可能很长（UUID/复合主键拼接），标签必须限宽省略，
   否则会撑破列宽挤压相邻列布局；完整值悬浮 tooltip 展示 */
.pk-tag { max-width: 100%; }
.pk-text {
  display: inline-block;
  max-width: 104px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  vertical-align: middle;
}
@keyframes status-pulse {
  0%, 100% { opacity: 1; box-shadow: 0 0 0 0 var(--el-color-primary-light-7); }
  50% { opacity: 0.75; box-shadow: 0 0 0 5px transparent; }
}
</style>

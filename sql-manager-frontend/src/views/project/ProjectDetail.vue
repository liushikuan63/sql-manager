<!--
  ProjectDetail.vue - 项目详情与任务监控
  功能：任务列表展示、实时进度条（5秒轮询）、启停控制按钮、断点续传状态展示
-->
<template>
  <div class="project-detail">
    <!-- 项目信息 -->
    <el-card shadow="never" class="info-card">
      <template #header>
        <div class="card-header">
          <span>{{ t('project.detail') }}</span>
          <div>
            <el-button type="primary" @click="editVisible = true">{{ t('common.edit') }}</el-button>
            <el-button @click="$router.back()">{{ t('common.back') }}</el-button>
          </div>
        </div>
      </template>
      <el-descriptions v-if="project" :column="3" border>
        <el-descriptions-item :label="t('project.name')">{{ project.name }}</el-descriptions-item>
        <el-descriptions-item :label="t('common.status')">
          <el-tag :type="statusTagType(project.status)" size="small">{{ statusLabel(project.status) }}</el-tag>
        </el-descriptions-item>
        <el-descriptions-item :label="t('project.createdAt')">{{ project.createTime }}</el-descriptions-item>
        <el-descriptions-item :label="t('project.sourceDatasource')">{{ srcSourceName }}</el-descriptions-item>
        <el-descriptions-item :label="t('project.targetDatasource')">{{ destSourceName }}</el-descriptions-item>
        <el-descriptions-item :label="t('project.tableStrategy')">{{ createTableStrategyLabel }}</el-descriptions-item>
        <el-descriptions-item :label="t('common.remark')" :span="3">{{ project.description || '-' }}</el-descriptions-item>
      </el-descriptions>
    </el-card>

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

      <!-- 状态筛选栏：常用分组 + 具体状态独立筛选（后端 statusGroup 支持直接传状态码数字） -->
      <div class="filter-bar">
        <span class="filter-label">{{ t('task.filter') }}</span>
        <el-radio-group v-model="statusGroup" size="small" @change="onFilterChange">
          <el-radio-button label="all">{{ t('common.all') }}</el-radio-button>
          <el-radio-button label="unfinished">{{ t('task.unfinished') }}</el-radio-button>
          <el-radio-button label="completed">{{ statusLabel(3) }}</el-radio-button>
          <el-radio-button label="8">{{ statusLabel(8) }}</el-radio-button>
          <el-radio-button label="7">{{ statusLabel(7) }}</el-radio-button>
          <el-radio-button label="2">{{ statusLabel(2) }}</el-radio-button>
          <el-radio-button label="1">{{ statusLabel(1) }}</el-radio-button>
          <el-radio-button label="4">{{ statusLabel(4) }}</el-radio-button>
          <el-radio-button label="5">{{ statusLabel(5) }}</el-radio-button>
          <el-radio-button label="6">{{ statusLabel(6) }}</el-radio-button>
        </el-radio-group>
        <span class="filter-hint">{{ t('task.filterHint') }}</span>
      </div>

      <!-- 批量操作栏 -->
      <div class="batch-bar">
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
        :data="tasks"
        v-loading="loading"
        @selection-change="onSelectionChange"
        max-height="600"
      >
        <el-table-column type="selection" width="45" />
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
              <span v-if="!row.currentBatch && !row.lastPkValue" style="color: #999">-</span>
            </div>
            <span v-else style="color: #999">-</span>
          </template>
        </el-table-column>
        <el-table-column :label="t('common.operation')" width="120" fixed="right" align="center">
          <template #default="{ row }">
            <template v-if="requiresManualReconciliation(row)">
              <span style="color: var(--el-color-warning); font-size: 12px">{{ t('task.manualReconciliation') }}</span>
            </template>
            <template v-else-if="row.status === 1 || row.status === 4">
              <el-button link type="success" size="small" :loading="actioningTaskId === row.id" :disabled="!!actioningTaskId || batchActioning" @click="taskAction(row.id, 'start')">{{ t('task.start') }}</el-button>
            </template>
            <template v-else-if="row.status === 2 || row.status === 7">
              <el-button link type="warning" size="small" :loading="actioningTaskId === row.id" :disabled="!!actioningTaskId || batchActioning" @click="taskAction(row.id, 'pause')">{{ t('task.pause') }}</el-button>
            </template>
            <template v-else-if="row.status === 5">
              <el-button link type="primary" size="small" :loading="actioningTaskId === row.id" :disabled="!!actioningTaskId || batchActioning" @click="taskAction(row.id, 'resume')">{{ t('task.resume') }}</el-button>
            </template>
            <template v-else-if="row.status === 3">
              <el-button link type="primary" size="small" :loading="validatingId === row.id" :disabled="!!validatingId || !!actioningTaskId || batchActioning" @click="handleValidation(row.id)">{{ t('task.validate') }}</el-button>
            </template>
            <template v-else-if="row.status === 6 || row.status === 8">
              <span style="color: #999; font-size: 12px">-</span>
            </template>
            <el-dropdown v-if="!requiresManualReconciliation(row)" trigger="click" size="small" style="margin-left: 4px">
              <el-button link type="info" size="small">
                <el-icon><ArrowDown /></el-icon>
              </el-button>
              <template #dropdown>
                <el-dropdown-menu>
                  <el-dropdown-item
                    v-if="row.status === 2 || row.status === 5 || row.status === 7"
                    :disabled="!!actioningTaskId || batchActioning"
                    @click="taskAction(row.id, 'cancel')"
                  >
                    {{ t('task.cancelTask') }}
                  </el-dropdown-item>
                  <el-dropdown-item
                    v-if="row.status === 4"
                    :disabled="!!actioningTaskId || batchActioning"
                    @click="taskAction(row.id, 'retry')"
                  >
                    {{ t('task.retryTask') }}
                  </el-dropdown-item>
                  <el-dropdown-item
                    v-if="row.status === 1 || row.status === 4 || row.status === 5"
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
        layout="total, sizes, prev, pager, next, jumper"
        style="margin-top: 16px; justify-content: flex-end"
        @size-change="loadTasks"
        @current-change="loadTasks"
      />

      <el-empty v-if="!loading && tasks.length === 0" :description="t('task.empty')" />
    </el-card>

    <!-- 项目修改弹窗 -->
    <ProjectEditDialog v-model="editVisible" :project="project" @saved="loadProject" />
  </div>
</template>

<script setup>
/**
 * 项目详情与任务监控
 * 支持实时进度轮询、速率/ETA 展示、断点续传状态显示
 */
import { ref, computed, onMounted, onUnmounted } from 'vue'
import { useI18n } from 'vue-i18n'
import { useRoute } from 'vue-router'
import { ElMessage } from 'element-plus'
import { ArrowDown, WarningFilled } from '@element-plus/icons-vue'
import { getProjectDetail } from '@/api/project'
import { getTaskList, getTaskProgress, taskAction as apiTaskAction, batchTaskAction } from '@/api/task'
import { startValidation as apiStartValidation } from '@/api/validation'
import { getSourceList } from '@/api/datasource'
import { taskStatusLabel as getTaskStatusLabel, taskStatusTagType, migrateModeLabel as constMigrateModeLabel, createTableStrategyLabel as constCreateTableStrategyLabel, classifyMigrationError, dbTypeLabel, TASK_STATUS } from '@/constants'
import { confirmDanger } from '@/utils/confirm'
import { usePolling } from '@/composables/usePolling'
import { subscribeRealtime } from '@/utils/realtime'
import { formatNumber, formatDuration } from '@/utils/format'
import ProjectEditDialog from './ProjectEditDialog.vue'

const route = useRoute()
const { t, te } = useI18n()
const projectId = route.params.id

const loading = ref(false)
const project = ref(null)
const tasks = ref([])
const sourceList = ref([])
// 项目修改弹窗显隐
const editVisible = ref(false)
// ========== 轮询（企业化升级：自适应节奏 + 防重入 + 页面不可见暂停） ==========
/** 存在运行中/排队中任务时的高频轮询间隔（毫秒） */
const POLL_ACTIVE_MS = 5000
/** 无活跃任务时的低频轮询间隔（毫秒），降低服务端空转负载 */
const POLL_IDLE_MS = 30000

// ========== 分页 ==========
const taskPage = ref(1)
const taskSize = ref(20)
const taskTotal = ref(0)

// ========== 状态筛选 ==========
// all=全部 / unfinished=未完成(待执行/排队中/运行中/失败/已暂停/取消中/已取消) / completed=已完成
// 也支持具体状态码（'1'~'8'）独立筛选，后端 taskList 的 statusGroup 参数直接兼容数字
const statusGroup = ref('all')

/** 切换筛选条件时重置到第一页并重新加载 */
function onFilterChange() {
  taskPage.value = 1
  loadTasks()
}

// ========== 多选 ==========
const selectedTasks = ref([])
// 校验按钮 loading（防重复点击）
const validatingId = ref(null)
// v3.32：单任务操作 loading（防重复点击/并发操作同一任务）
const actioningTaskId = ref(null)
// v3.32：批量操作 loading（防重复点击）
const batchActioning = ref(false)

function onSelectionChange(selection) {
  selectedTasks.value = selection
}

function requiresManualReconciliation(task) {
  return task?.failureCode === 'commitPending'
    || task?.failureCode === 'commitOutcomeUnknown'
    || task?.failureCode === 'targetRowMismatch'
    || task?.failureCode === 'checkpointReconciliationRequired'
}

const srcSourceName = computed(() => {
  if (!project.value) return '-'
  const ds = sourceList.value.find(s => s.id === project.value.srcSourceId)
  return ds ? `${ds.name} (${dbTypeLabel(ds.dbType, t)})` : '-'
})

const destSourceName = computed(() => {
  if (!project.value) return '-'
  const ds = sourceList.value.find(s => s.id === project.value.destSourceId)
  return ds ? `${ds.name} (${dbTypeLabel(ds.dbType, t)})` : '-'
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
  try {
    project.value = await getProjectDetail(projectId)
  } catch (err) {
    // request.js 已展示加载失败原因。
  }
}

async function loadTasks() {
  loading.value = true
  try {
    const res = await getTaskList(projectId, {
      page: taskPage.value,
      size: taskSize.value,
      statusGroup: statusGroup.value
    })
    tasks.value = res.records || []
    taskTotal.value = res.total || 0
  } catch (err) {
    console.error('加载任务失败：', err)
  } finally {
    loading.value = false
  }
}

/**
 * 轮询所有运行中任务的实时进度
 * 后端返回增强字段：speed、estimatedRemainingSec、currentBatch、lastPkValue、checkpointTime
 */
async function pollProgress() {
  for (const task of tasks.value) {
    // 运行中(2)轮询实时进度；排队中(7)/取消中(8)轮询状态以感知 worker 状态转变
    if (task.status === 2 || task.status === 7 || task.status === 8) {
      try {
        const progress = await getTaskProgress(task.id)
        const oldStatus = task.status
        task.status = progress.status
        task.totalRows = progress.totalRows
        task.migratedRows = progress.migratedRows
        // 增强字段
        task.speed = progress.speed
        task.estimatedRemainingSec = progress.estimatedRemainingSec
        task.currentBatch = progress.currentBatch
        task.lastPkValue = progress.lastPkValue
        task.checkpointTime = progress.checkpointTime
        task.errorRows = progress.errorRows
        task.lastError = progress.lastError
        task.failureCode = progress.failureCode
        task.failureArgs = progress.failureArgs
        // 状态发生变化（排队中→运行中、运行中→失败等）时刷新列表，保证排序与筛选准确
        if (progress.status !== oldStatus) {
          loadTasks()
        }
      } catch (err) {
        // 静默失败，下次轮询再试
      }
    }
  }
  // 自适应轮询节奏：有活跃任务时 5s 高频，空闲时 30s 低频，降低服务端空转负载
  adjustPollingInterval()
}

/**
 * 任务操作
 * 危险操作（取消/重试）二次确认；启动/暂停/继续为可逆操作，直接执行不弹窗，
 * 降低高频操作的确认摩擦
 * @param {number} taskId 任务 ID
 * @param {string} action start / pause / resume / cancel / retry
 */
async function taskAction(taskId, action) {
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
    if (!confirmed) return
  }
  actioningTaskId.value = taskId
  try {
    await apiTaskAction(taskId, action)
    ElMessage.success(t('task.actionSuccess', { action: actionLabel[action] }))
    loadTasks()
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
  if (!confirmed) return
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
    loadTasks()
  } catch (err) {
    // request.js 已展示操作失败原因。
  } finally {
    batchActioning.value = false
  }
}

/**
 * 发起数据校验（仅已完成任务可发起）
 * validatingId 防止同一任务重复点击并发校验
 */
async function handleValidation(taskId) {
  if (validatingId.value) return
  validatingId.value = taskId
  try {
    const res = await apiStartValidation(taskId, { checkTypes: [1] })
    ElMessage.success(t('task.validationCompleted', { result: res.result }))
    loadTasks()
  } catch (err) {
    // request.js 已展示校验失败原因。
  } finally {
    validatingId.value = null
  }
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
// immediate=false / autoStart=false：等 onMounted 完成初始加载后再手动启动，避免空列表无谓轮询
const { startPolling, setIntervalMs } = usePolling(
  pollProgress,
  { interval: POLL_ACTIVE_MS, immediate: false, autoStart: false }
)

onMounted(async () => {
  await Promise.all([loadProject(), loadTasks()])
  // 加载数据源列表用于显示名称
  try {
    const res = await getSourceList({ page: 1, size: 100 })
    sourceList.value = res.records || []
  } catch (err) {}
  // 初始数据就绪后启动轮询（usePolling 的 immediate/autoStart 已关闭，此处手动启动）
  startPolling()
})

// ========== v3.21：WebSocket 事件联动 ==========
/**
 * 收到本项目的任务状态事件：
 * - 当前页可见该任务时就地更新行数据（status/行数/错误），无需等下一轮轮询；
 * - 状态跃迁（进入或离开运行中/排队中/取消中）时节流刷新整表（保排序/筛选准确）
 *   并自适应调整轮询节奏；
 * - 批量启动会成批到达事件，pendingRefresh + 800ms 窗口合并为一次刷新。
 * WS 故障时此联动静默失效，退化为纯轮询，功能不受损。
 */
let unsubscribeRealtime = null
let refreshTimer = null

function handleRealtimeEvent(event) {
  if (event.type !== 'TASK_STATUS') return
  // projectId 类型对齐（事件为 number，路由参数为 string）
  if (Number(event.projectId) !== Number(projectId)) return

  const row = tasks.value.find(t => t.id === event.taskId)
  if (row) {
    row.status = event.status
    if (event.migratedRows != null) row.migratedRows = event.migratedRows
    if (event.totalRows != null) row.totalRows = event.totalRows
    if (event.lastError != null) row.lastError = event.lastError
    if (event.failureCode != null) row.failureCode = event.failureCode
    if (event.failureArgs != null) row.failureArgs = event.failureArgs
  }
  // 状态跃迁触发节流整表刷新（排序/筛选可能变化）
  if (refreshTimer) clearTimeout(refreshTimer)
  refreshTimer = setTimeout(() => {
    refreshTimer = null
    loadTasks().then(adjustPollingInterval)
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
.card-header { display: flex; justify-content: space-between; align-items: center; font-size: 16px; font-weight: 600; }
.info-card :deep(.el-card__body) { padding-bottom: 0; }
.batch-bar {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 10px 16px;
  margin-bottom: 12px;
  background: #f5f7fa;
  border-radius: 4px;
}
.batch-info { font-size: 13px; color: #606266; }
.batch-info b { color: #409eff; }
.filter-bar {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 12px;
  flex-wrap: wrap;
}
.filter-label { font-size: 13px; color: var(--el-text-color-regular); }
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
  color: #909399;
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
  0%, 100% { opacity: 1; box-shadow: 0 0 0 0 rgba(64, 158, 255, 0.45); }
  50% { opacity: 0.75; box-shadow: 0 0 0 5px rgba(64, 158, 255, 0); }
}
</style>

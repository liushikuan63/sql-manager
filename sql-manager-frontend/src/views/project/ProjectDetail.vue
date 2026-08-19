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
          <span>项目详情</span>
          <div>
            <el-button type="primary" @click="editVisible = true">修改</el-button>
            <el-button @click="$router.back()">返回</el-button>
          </div>
        </div>
      </template>
      <el-descriptions v-if="project" :column="3" border>
        <el-descriptions-item label="项目名称">{{ project.name }}</el-descriptions-item>
        <el-descriptions-item label="状态">
          <el-tag :type="statusTagType(project.status)" size="small">{{ statusLabel(project.status) }}</el-tag>
        </el-descriptions-item>
        <el-descriptions-item label="创建时间">{{ project.createTime }}</el-descriptions-item>
        <el-descriptions-item label="源数据源">{{ srcSourceName }}</el-descriptions-item>
        <el-descriptions-item label="目标数据源">{{ destSourceName }}</el-descriptions-item>
        <el-descriptions-item label="建表策略">{{ createTableStrategyLabel }}</el-descriptions-item>
        <el-descriptions-item label="备注" :span="3">{{ project.description || '-' }}</el-descriptions-item>
      </el-descriptions>
    </el-card>

    <!-- 任务列表 -->
    <el-card shadow="never" class="task-card">
      <template #header>
        <div class="card-header">
          <span>迁移任务</span>
          <el-button type="primary" size="small" @click="loadTasks">
            <el-icon><Refresh /></el-icon> 刷新
          </el-button>
        </div>
      </template>

      <!-- 状态筛选栏：常用分组 + 具体状态独立筛选（后端 statusGroup 支持直接传状态码数字） -->
      <div class="filter-bar">
        <span class="filter-label">状态筛选：</span>
        <el-radio-group v-model="statusGroup" size="small" @change="onFilterChange">
          <el-radio-button label="all">全部</el-radio-button>
          <el-radio-button label="unfinished">未完成</el-radio-button>
          <el-radio-button label="completed">已完成</el-radio-button>
          <el-radio-button label="7">排队中</el-radio-button>
          <el-radio-button label="2">运行中</el-radio-button>
          <el-radio-button label="1">待执行</el-radio-button>
          <el-radio-button label="4">失败</el-radio-button>
          <el-radio-button label="5">已暂停</el-radio-button>
          <el-radio-button label="6">已取消</el-radio-button>
        </el-radio-group>
        <span class="filter-hint">按状态优先级排序：运行中 &gt; 排队中 &gt; 失败 &gt; 待执行 &gt; 已暂停 &gt; 已取消 &gt; 已完成</span>
      </div>

      <!-- 批量操作栏 -->
      <div class="batch-bar">
        <span class="batch-info">已选 <b>{{ selectedTasks.length }}</b> 项</span>
        <el-button type="success" size="small" :disabled="selectedTasks.length === 0" @click="handleBatchAction('start')">
          批量启动
        </el-button>
        <el-button type="warning" size="small" :disabled="selectedTasks.length === 0" @click="handleBatchAction('pause')">
          批量暂停
        </el-button>
        <el-button type="danger" size="small" :disabled="selectedTasks.length === 0" @click="handleBatchAction('cancel')">
          批量取消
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
        <el-table-column label="源表" min-width="160" show-overflow-tooltip>
          <template #default="{ row }">
            {{ row.srcSchema ? row.srcSchema + '.' : '' }}{{ row.srcTable }}
          </template>
        </el-table-column>
        <el-table-column label="目标表" min-width="160" show-overflow-tooltip>
          <template #default="{ row }">
            {{ row.destSchema ? row.destSchema + '.' : '' }}{{ row.destTable }}
          </template>
        </el-table-column>
        <el-table-column label="模式" width="80" align="center">
          <template #default="{ row }">
            {{ migrateModeLabel(row.migrateMode) }}
          </template>
        </el-table-column>
        <el-table-column label="状态" width="120" align="center">
          <template #default="{ row }">
            <el-tooltip
              v-if="row.status === 4 && row.lastError"
              :content="row.lastError"
              placement="top"
              :show-after="300"
              raw-content
              popper-class="error-tooltip"
            >
              <el-tag :type="statusTagType(row.status)" size="small" style="cursor: pointer">
                {{ statusLabel(row.status) }}
                <el-icon style="margin-left: 2px"><WarningFilled /></el-icon>
              </el-tag>
            </el-tooltip>
            <el-tag v-else :type="statusTagType(row.status)" size="small" :class="{ 'status-running': row.status === 2 }">{{ statusLabel(row.status) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="进度" min-width="240">
          <template #default="{ row }">
            <!-- 未开始执行（非运行中）且总行数尚未统计的任务：显示占位，避免误导性的 xxx/0 行 -->
            <div v-if="!hasProgress(row)" class="progress-placeholder">待统计</div>
            <template v-else>
              <el-progress
                :percentage="getProgress(row)"
                :status="row.status === 3 ? 'success' : row.status === 4 ? 'exception' : null"
                :stroke-width="16"
              />
              <div class="progress-detail">
                <span>{{ formatNumber(row.migratedRows || 0) }} / {{ formatNumber(row.totalRows || 0) }} 行</span>
                <span v-if="row.speed != null && row.speed > 0" class="speed-info">
                  {{ formatNumber(row.speed) }} 行/秒
                </span>
                <span v-if="row.estimatedRemainingSec > 0" class="eta-info">
                  剩余 {{ formatDuration(row.estimatedRemainingSec) }}
                </span>
              </div>
            </template>
          </template>
        </el-table-column>
        <el-table-column label="断点" width="160">
          <template #default="{ row }">
            <div v-if="row.status === 2 || row.status === 7 || row.lastPkValue">
              <div v-if="row.currentBatch">第 {{ row.currentBatch }} 批</div>
              <el-tooltip v-if="row.lastPkValue" :content="'断点主键: ' + row.lastPkValue" placement="top">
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
        <el-table-column label="操作" width="120" fixed="right" align="center">
          <template #default="{ row }">
            <template v-if="row.status === 1 || row.status === 4">
              <el-button link type="success" size="small" @click="taskAction(row.id, 'start')">启动</el-button>
            </template>
            <template v-else-if="row.status === 2 || row.status === 7">
              <el-button link type="warning" size="small" @click="taskAction(row.id, 'pause')">暂停</el-button>
            </template>
            <template v-else-if="row.status === 5">
              <el-button link type="primary" size="small" @click="taskAction(row.id, 'resume')">继续</el-button>
            </template>
            <template v-else-if="row.status === 3">
              <el-button link type="primary" size="small" @click="handleValidation(row.id)">校验</el-button>
            </template>
            <template v-else-if="row.status === 6">
              <span style="color: #999; font-size: 12px">-</span>
            </template>
            <el-dropdown trigger="click" size="small" style="margin-left: 4px">
              <el-button link type="info" size="small">
                <el-icon><ArrowDown /></el-icon>
              </el-button>
              <template #dropdown>
                <el-dropdown-menu>
                  <el-dropdown-item
                    v-if="row.status === 2 || row.status === 5 || row.status === 7"
                    @click="taskAction(row.id, 'cancel')"
                  >
                    取消任务
                  </el-dropdown-item>
                  <el-dropdown-item
                    v-if="row.status === 4"
                    @click="taskAction(row.id, 'retry')"
                  >
                    重试任务
                  </el-dropdown-item>
                  <el-dropdown-item
                    v-if="row.status === 1 || row.status === 4 || row.status === 5"
                    @click="taskAction(row.id, 'start')"
                  >
                    启动任务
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

      <el-empty v-if="!loading && tasks.length === 0" description="暂无任务" />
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
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { ArrowDown, WarningFilled } from '@element-plus/icons-vue'
import { getProjectDetail } from '@/api/project'
import { getTaskList, getTaskProgress, taskAction as apiTaskAction, batchTaskAction } from '@/api/task'
import { startValidation as apiStartValidation } from '@/api/validation'
import { getSourceList } from '@/api/datasource'
import ProjectEditDialog from './ProjectEditDialog.vue'

const route = useRoute()
const router = useRouter()
const projectId = route.params.id

const loading = ref(false)
const project = ref(null)
const tasks = ref([])
const sourceList = ref([])
// 项目修改弹窗显隐
const editVisible = ref(false)
let pollTimer = null

// ========== 分页 ==========
const taskPage = ref(1)
const taskSize = ref(20)
const taskTotal = ref(0)

// ========== 状态筛选 ==========
// all=全部 / unfinished=未完成(待执行/排队中/运行中/失败/已暂停/已取消) / completed=已完成
// 也支持具体状态码（'1'~'7'）独立筛选，后端 taskList 的 statusGroup 参数直接兼容数字
const statusGroup = ref('all')

/** 切换筛选条件时重置到第一页并重新加载 */
function onFilterChange() {
  taskPage.value = 1
  loadTasks()
}

// ========== 多选 ==========
const selectedTasks = ref([])

function onSelectionChange(selection) {
  selectedTasks.value = selection
}

const srcSourceName = computed(() => {
  if (!project.value) return '-'
  const ds = sourceList.value.find(s => s.id === project.value.srcSourceId)
  return ds ? `${ds.name} (${ds.dbType})` : '-'
})

const destSourceName = computed(() => {
  if (!project.value) return '-'
  const ds = sourceList.value.find(s => s.id === project.value.destSourceId)
  return ds ? `${ds.name} (${ds.dbType})` : '-'
})

const createTableStrategyLabel = computed(() => {
  if (!project.value) return '-'
  // 存量项目未设置建表策略(NULL)时，默认行为等同自动建表
  const map = { 1: '自动建表', 2: '覆盖建表', 3: '跳过建表', 4: '仅当不存在时建表' }
  return map[project.value.createTableStrategy] || '自动建表'
})

function statusTagType(status) {
  // 排队中(7)用灰色 info 标签；运行中(2)用默认蓝色（叠加动画）
  const map = { 1: 'info', 2: '', 3: 'success', 4: 'danger', 5: 'warning', 6: 'info', 7: 'info' }
  return map[status] || 'info'
}

function statusLabel(status) {
  const map = { 1: '待执行', 2: '运行中', 3: '已完成', 4: '失败', 5: '已暂停', 6: '已取消', 7: '排队中' }
  return map[status] || '未知'
}

function migrateModeLabel(mode) {
  const map = { 1: '仅结构', 2: '仅数据', 3: '结构+数据' }
  return map[mode] || '-'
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

/** 数字千分位格式化 */
function formatNumber(num) {
  if (num == null) return '0'
  return Number(num).toLocaleString()
}

/** 秒数转可读时长 */
function formatDuration(seconds) {
  if (!seconds || seconds <= 0) return '-'
  if (seconds < 60) return `${seconds}秒`
  if (seconds < 3600) return `${Math.floor(seconds / 60)}分${seconds % 60}秒`
  const h = Math.floor(seconds / 3600)
  const m = Math.floor((seconds % 3600) / 60)
  return `${h}时${m}分`
}

async function loadProject() {
  try {
    project.value = await getProjectDetail(projectId)
  } catch (err) {
    ElMessage.error('加载项目失败')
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
    // 运行中(2)轮询实时进度；排队中(7)轮询状态以感知 worker 开始执行后的状态转变
    if (task.status === 2 || task.status === 7) {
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
        // 状态发生变化（排队中→运行中、运行中→失败等）时刷新列表，保证排序与筛选准确
        if (progress.status !== oldStatus) {
          loadTasks()
        }
      } catch (err) {
        // 静默失败，下次轮询再试
      }
    }
  }
}

async function taskAction(taskId, action) {
  const actionLabel = { start: '启动', pause: '暂停', resume: '继续', cancel: '取消', retry: '重试' }
  try {
    await ElMessageBox.confirm(`确认${actionLabel[action]}该任务？`, '操作确认', { type: 'warning' })
    await apiTaskAction(taskId, action)
    ElMessage.success(`${actionLabel[action]}成功`)
    loadTasks()
  } catch (err) {
    if (err !== 'cancel') {
      ElMessage.error(`${actionLabel[action]}失败: ` + (err.response?.data?.message || err.message || '未知错误'))
    }
  }
}

/** 批量操作（启动/暂停/取消） */
async function handleBatchAction(action) {
  if (selectedTasks.value.length === 0) return
  const actionLabel = { start: '启动', pause: '暂停', cancel: '取消' }
  try {
    await ElMessageBox.confirm(
      `确认${actionLabel[action]}选中的 ${selectedTasks.value.length} 个任务？不符合状态条件的任务将自动跳过。`,
      '批量操作确认',
      { type: 'warning' }
    )
    const taskIds = selectedTasks.value.map(t => t.id)
    const res = await batchTaskAction(taskIds, action)
    ElMessage.success(`成功${actionLabel[action]} ${res.successCount} 个任务` + (res.skipCount > 0 ? `，跳过 ${res.skipCount} 个` : ''))
    loadTasks()
  } catch (err) {
    if (err !== 'cancel') {
      ElMessage.error('操作失败: ' + (err.message || '未知错误'))
    }
  }
}

async function handleValidation(taskId) {
  try {
    const res = await apiStartValidation(taskId, { checkTypes: [1] })
    ElMessage.success('校验完成: ' + res.result)
    loadTasks()
  } catch (err) {
    ElMessage.error('校验失败: ' + (err.message || '未知错误'))
  }
}

function startPolling() {
  pollTimer = setInterval(pollProgress, 5000)
}

function stopPolling() {
  if (pollTimer) {
    clearInterval(pollTimer)
    pollTimer = null
  }
}

onMounted(async () => {
  await Promise.all([loadProject(), loadTasks()])
  // 加载数据源列表用于显示名称
  try {
    const res = await getSourceList({ page: 1, size: 100 })
    sourceList.value = res.records || []
  } catch (err) {}
  startPolling()
})

onUnmounted(() => {
  stopPolling()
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
.filter-label { font-size: 13px; color: #606266; }
.filter-hint { font-size: 12px; color: #999; margin-left: auto; }
.progress-detail { font-size: 12px; color: #999; margin-top: 4px; display: flex; gap: 12px; align-items: center; }
.speed-info { color: #409eff; }
.eta-info { color: #e6a23c; }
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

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
          <el-button @click="$router.back()">返回</el-button>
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
        <el-descriptions-item label="冲突策略">{{ conflictLabel }}</el-descriptions-item>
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

      <el-table :data="tasks" v-loading="loading">
        <el-table-column prop="id" label="ID" width="70" />
        <el-table-column label="源表" min-width="130">
          <template #default="{ row }">
            {{ row.srcSchema ? row.srcSchema + '.' : '' }}{{ row.srcTable }}
          </template>
        </el-table-column>
        <el-table-column label="目标表" min-width="130">
          <template #default="{ row }">
            {{ row.destSchema ? row.destSchema + '.' : '' }}{{ row.destTable }}
          </template>
        </el-table-column>
        <el-table-column label="迁移模式" width="90">
          <template #default="{ row }">
            {{ migrateModeLabel(row.migrateMode) }}
          </template>
        </el-table-column>
        <el-table-column label="状态" width="90">
          <template #default="{ row }">
            <el-tag :type="statusTagType(row.status)" size="small">{{ statusLabel(row.status) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="进度" width="260">
          <template #default="{ row }">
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
        </el-table-column>
        <el-table-column label="批次/断点" width="160">
          <template #default="{ row }">
            <div v-if="row.status === 2 || row.lastPkValue">
              <div v-if="row.currentBatch">第 {{ row.currentBatch }} 批</div>
              <el-tooltip v-if="row.lastPkValue" :content="'断点主键: ' + row.lastPkValue" placement="top">
                <el-tag type="info" size="small" effect="plain">
                  <el-icon><Position /></el-icon> 位点: {{ row.lastPkValue }}
                </el-tag>
              </el-tooltip>
              <span v-if="!row.currentBatch && !row.lastPkValue" style="color: #999">-</span>
            </div>
            <span v-else style="color: #999">-</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="220" fixed="right">
          <template #default="{ row }">
            <el-button v-if="row.status === 1 || row.status === 4" link type="success" size="small" @click="taskAction(row.id, 'start')">启动</el-button>
            <el-button v-if="row.status === 2" link type="warning" size="small" @click="taskAction(row.id, 'pause')">暂停</el-button>
            <el-button v-if="row.status === 5" link type="primary" size="small" @click="taskAction(row.id, 'resume')">继续</el-button>
            <el-button v-if="row.status === 2 || row.status === 5" link type="danger" size="small" @click="taskAction(row.id, 'cancel')">取消</el-button>
            <el-button v-if="row.status === 4" link type="info" size="small" @click="taskAction(row.id, 'retry')">重试</el-button>
            <el-button v-if="row.status === 3" link type="primary" size="small" @click="handleValidation(row.id)">校验</el-button>
          </template>
        </el-table-column>
      </el-table>

      <el-empty v-if="!loading && tasks.length === 0" description="暂无任务" />
    </el-card>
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
import { getProjectDetail } from '@/api/project'
import { getTaskList, getTaskProgress, taskAction as apiTaskAction } from '@/api/task'
import { startValidation as apiStartValidation } from '@/api/validation'
import { getSourceList } from '@/api/datasource'

const route = useRoute()
const router = useRouter()
const projectId = route.params.id

const loading = ref(false)
const project = ref(null)
const tasks = ref([])
const sourceList = ref([])
let pollTimer = null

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

const conflictLabel = computed(() => {
  if (!project.value) return '-'
  const map = { 1: '跳过', 2: '覆盖', 3: '报错' }
  return map[project.value.conflictStrategy] || '-'
})

function statusTagType(status) {
  const map = { 1: 'info', 2: '', 3: 'success', 4: 'danger', 5: 'warning', 6: 'info' }
  return map[status] || 'info'
}

function statusLabel(status) {
  const map = { 1: '待执行', 2: '运行中', 3: '已完成', 4: '失败', 5: '已暂停', 6: '已取消' }
  return map[status] || '未知'
}

function migrateModeLabel(mode) {
  const map = { 1: '仅结构', 2: '仅数据', 3: '结构+数据' }
  return map[mode] || '-'
}

function getProgress(row) {
  if (!row.totalRows || row.totalRows === 0) return 0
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
    tasks.value = await getTaskList(projectId)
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
    if (task.status === 2) {
      try {
        const progress = await getTaskProgress(task.id)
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
      ElMessage.error(`${actionLabel[action]}失败`)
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
.progress-detail { font-size: 12px; color: #999; margin-top: 4px; display: flex; gap: 12px; align-items: center; }
.speed-info { color: #409eff; }
.eta-info { color: #e6a23c; }
</style>

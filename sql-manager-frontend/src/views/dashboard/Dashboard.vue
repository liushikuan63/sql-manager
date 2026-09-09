<!--
  Dashboard.vue - 工作台首页
  对标阿里云 DTS 控制台首页：任务总览统计卡 + 异常项目速览 + 最近项目列表，
  让 DBA 打开系统即可掌握全局迁移态势，异常一键直达项目详情。
-->
<template>
  <div class="dashboard">
    <!-- 顶部欢迎区 -->
    <div class="dash-header">
      <div class="dash-title">
        <h2>{{ t('dashboard.title') }}</h2>
        <span class="dash-subtitle">{{ t('dashboard.greeting', { greeting, username: userStore.userInfo.username || t('common.administrator') }) }}</span>
      </div>
      <div class="dash-actions">
        <el-button :icon="Refresh" :loading="loading" @click="loadAll">{{ t('common.refresh') }}</el-button>
        <el-button type="primary" :icon="Plus" @click="router.push('/project/create')">{{ t('dashboard.createProject') }}</el-button>
      </div>
    </div>

    <!-- 统计卡片 -->
    <el-row :gutter="16" class="stat-row">
      <el-col :xs="12" :sm="6">
        <el-card shadow="never" class="stat-card" @click="router.push('/project')">
          <div class="stat-inner">
            <div class="stat-icon stat-icon--blue"><el-icon :size="26"><FolderOpened /></el-icon></div>
            <div class="stat-meta">
              <div class="stat-value">{{ stats.projectCount }}</div>
              <div class="stat-label">{{ t('dashboard.projectCount') }}</div>
            </div>
          </div>
        </el-card>
      </el-col>
      <el-col :xs="12" :sm="6">
        <el-card shadow="never" class="stat-card">
          <div class="stat-inner">
            <div class="stat-icon stat-icon--primary"><el-icon :size="26"><VideoPlay /></el-icon></div>
            <div class="stat-meta">
              <div class="stat-value">
                {{ stats.runningCount }}
                <span v-if="stats.queuedCount > 0" class="stat-extra">+{{ stats.queuedCount }} {{ t('dashboard.queued') }}</span>
              </div>
              <div class="stat-label">{{ t('dashboard.runningTasks') }}</div>
            </div>
          </div>
        </el-card>
      </el-col>
      <el-col :xs="12" :sm="6">
        <el-card shadow="never" class="stat-card" :class="{ 'stat-card--alert': stats.failedCount > 0 }">
          <div class="stat-inner">
            <div class="stat-icon stat-icon--danger"><el-icon :size="26"><CircleCloseFilled /></el-icon></div>
            <div class="stat-meta">
              <div class="stat-value">{{ stats.failedCount }}</div>
              <div class="stat-label">{{ t('dashboard.failedTasks') }}</div>
            </div>
          </div>
        </el-card>
      </el-col>
      <el-col :xs="12" :sm="6">
        <el-card shadow="never" class="stat-card">
          <div class="stat-inner">
            <div class="stat-icon stat-icon--success"><el-icon :size="26"><CircleCheckFilled /></el-icon></div>
            <div class="stat-meta">
              <div class="stat-value">{{ stats.completedCount }}<span class="stat-extra">/{{ stats.taskTotalCount }}</span></div>
              <div class="stat-label">{{ t('dashboard.completedTasks') }}</div>
            </div>
          </div>
        </el-card>
      </el-col>
    </el-row>

    <!-- 异常项目速览 -->
    <el-alert
      v-for="p in alertProjects"
      :key="p.id"
      type="error"
      :closable="false"
      class="fail-alert"
    >
      <template #title>
        <span>
          {{ t('dashboard.projectBlocked', { name: p.name, count: p.taskFailed }) }}
        </span>
        <el-link type="danger" style="margin-left: 8px" @click="router.push(`/project/${p.id}`)">{{ t('dashboard.handle') }}</el-link>
      </template>
    </el-alert>

    <!-- 最近项目 -->
    <el-card shadow="never" class="recent-card">
      <template #header>
        <div class="recent-header">
          <span>{{ t('dashboard.recentProjects') }}</span>
          <el-button link type="primary" @click="router.push('/project')">{{ t('dashboard.viewAll') }}</el-button>
        </div>
      </template>
      <el-table :data="recentProjects" v-loading="loading" stripe size="small">
        <el-table-column prop="name" :label="t('dashboard.projectName')" min-width="150" show-overflow-tooltip />
        <el-table-column :label="t('dashboard.sourceToTarget')" min-width="180">
          <template #default="{ row }">
            <span>{{ sourceName(row.srcSourceId) }}</span>
            <el-icon style="margin: 0 4px; color: var(--el-color-primary); vertical-align: -2px"><Right /></el-icon>
            <span>{{ sourceName(row.destSourceId) }}</span>
          </template>
        </el-table-column>
        <el-table-column :label="t('common.status')" width="90" align="center">
          <template #default="{ row }">
            <el-tag :type="taskStatusTagType(row.status)" size="small">{{ taskStatusLabel(row.status) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column :label="t('dashboard.taskProgress')" min-width="200">
          <template #default="{ row }">
            <template v-if="row.taskTotal > 0">
              <el-tag v-if="row.taskRunning > 0" type="primary" size="small" effect="plain">{{ t('dashboard.runningCount', { count: row.taskRunning }) }}</el-tag>
              <el-tag v-if="row.taskFailed > 0" type="danger" size="small" effect="plain" style="margin-left: 4px">{{ t('dashboard.failedCount', { count: row.taskFailed }) }}</el-tag>
              <el-tag v-if="row.taskCompleted > 0" type="success" size="small" effect="plain" style="margin-left: 4px">{{ t('dashboard.completedCount', { completed: row.taskCompleted, total: row.taskTotal }) }}</el-tag>
            </template>
            <span v-else style="color: var(--el-text-color-secondary)">-</span>
          </template>
        </el-table-column>
        <el-table-column prop="createTime" :label="t('dashboard.createdAt')" width="170" show-overflow-tooltip />
        <el-table-column :label="t('common.operation')" width="90" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" @click="router.push(`/project/${row.id}`)">{{ t('common.details') }}</el-button>
          </template>
        </el-table-column>
      </el-table>
      <div v-if="statsTruncated" class="truncated-hint">
        {{ t('dashboard.truncated', { limit: STAT_FETCH_SIZE }) }}
      </div>
    </el-card>
  </div>
</template>

<script setup>
/**
 * 工作台首页
 * 数据来源：GET /api/projects（一次拉取前 N 条用于聚合统计）。
 * 聚合指标与项目详情口径一致：running=ΣtaskRunning 等；
 * 存在活跃任务时以 5s 高频自刷新（复用 usePolling 防重入/后台暂停），空闲降为 30s。
 */
import { ref, reactive, computed, onMounted, onUnmounted, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { useRouter } from 'vue-router'
import { Refresh, Plus } from '@element-plus/icons-vue'
import { getProjectList } from '@/api/project'
import { getSourceList } from '@/api/datasource'
import { taskStatusLabel as getTaskStatusLabel, taskStatusTagType, dbTypeLabel } from '@/constants'
import { usePolling } from '@/composables/usePolling'
import { useUserStore } from '@/stores/user'
import { subscribeRealtime } from '@/utils/realtime'

/** 统计拉取上限：超过则提示截断，避免超大部署下全量聚合耗时 */
const STAT_FETCH_SIZE = 500

const router = useRouter()
const userStore = useUserStore()
const { t } = useI18n()

const loading = ref(false)
const projects = ref([])
const projectTotal = ref(0)
const sourceMap = ref({})

const stats = reactive({
  projectCount: 0,
  runningCount: 0,
  queuedCount: 0,
  failedCount: 0,
  completedCount: 0,
  taskTotalCount: 0
})

/** 统计是否被截断（total 大于实际拉取条数时提示用户） */
const statsTruncated = computed(() => projectTotal.value > projects.value.length)

/** 存在失败任务的项目速览（最多展示 5 条避免刷屏） */
const alertProjects = computed(() =>
  projects.value.filter(p => p.taskFailed > 0).slice(0, 5)
)

/** 最近创建的项目：按 id 倒序取前 8 条 */
const recentProjects = computed(() =>
  [...projects.value].sort((a, b) => b.id - a.id).slice(0, 8)
)

const greeting = computed(() => {
  const h = new Date().getHours()
  if (h < 6) return t('dashboard.lateNight')
  if (h < 12) return t('dashboard.morning')
  if (h < 14) return t('dashboard.noon')
  if (h < 18) return t('dashboard.afternoon')
  return t('dashboard.evening')
})

function taskStatusLabel(status) {
  return getTaskStatusLabel(status, t)
}

function sourceName(sourceId) {
  const ds = sourceMap.value[sourceId]
  return ds ? `${ds.name} (${dbTypeLabel(ds.dbType, t)})` : t('dashboard.sourceFallback', { id: sourceId })
}

/** 拉取项目列表并聚合统计 */
async function loadAll() {
  loading.value = true
  try {
    const [projRes, srcRes] = await Promise.all([
      getProjectList({ page: 1, size: STAT_FETCH_SIZE }),
      loadSourcesSilently()
    ])
    projects.value = projRes.records || []
    projectTotal.value = projRes.total || 0
    if (srcRes) sourceMap.value = srcRes
    aggregate()
  } catch (err) {
    console.error('加载工作台数据失败：', err)
  } finally {
    loading.value = false
  }
}

/** 数据源单独加载且静默失败（不阻断项目统计主链路），返回 id→数据源映射 */
async function loadSourcesSilently() {
  try {
    const res = await getSourceList({ page: 1, size: 100 })
    const map = {}
    for (const ds of res.records || []) map[ds.id] = ds
    return map
  } catch (err) {
    console.error('加载数据源失败：', err)
    return null
  }
}

/** 聚合任务统计（口径与项目列表页任务进度列一致） */
function aggregate() {
  let running = 0, queued = 0, failed = 0, completed = 0, total = 0
  for (const p of projects.value) {
    running += p.taskRunning || 0
    queued += p.taskQueued || 0
    failed += p.taskFailed || 0
    completed += p.taskCompleted || 0
    total += p.taskTotal || 0
  }
  stats.runningCount = running
  stats.queuedCount = queued
  stats.failedCount = failed
  stats.completedCount = completed
  stats.taskTotalCount = total
  stats.projectCount = projectTotal.value
}

// 自适应轮询：存在运行中任务 5s 高频，空闲 30s 低频（页面切后台自动暂停）
const { setIntervalMs } = usePolling(loadAll, { interval: 30000 })

watch(() => stats.runningCount + stats.queuedCount, () => {
  setIntervalMs((stats.runningCount + stats.queuedCount) > 0 ? 5000 : 30000)
})

// ========== v3.21：WebSocket 事件联动 ==========
/**
 * 收到任意任务状态事件即刷新统计（统计卡片依赖项目维度计数，需整表拉取）。
 * 批量启动/完成会成批到达事件，用 1s 节流窗口合并为一次刷新；
 * WS 故障时联动静默失效，退化为纯轮询，功能不受损。
 */
let unsubscribeRealtime = null
let refreshTimer = null

function handleRealtimeEvent(event) {
  if (event.type !== 'TASK_STATUS') return
  if (refreshTimer) clearTimeout(refreshTimer)
  refreshTimer = setTimeout(() => {
    refreshTimer = null
    loadAll()
  }, 1000)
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

onMounted(loadAll)
</script>

<style scoped>
.dashboard { display: flex; flex-direction: column; gap: 16px; }

.dash-header { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 12px; }
.dash-title h2 { margin: 0; font-size: 20px; font-weight: 600; }
.dash-subtitle { font-size: 13px; color: var(--el-text-color-secondary); }

.stat-row .el-col { margin-bottom: 2px; }
.stat-card { cursor: default; transition: transform 0.2s, box-shadow 0.2s; }
.stat-card:hover { transform: translateY(-2px); }
.stat-card--alert { border-color: var(--el-color-danger-light-5); }
.stat-inner { display: flex; align-items: center; gap: 14px; }
.stat-icon { width: 52px; height: 52px; border-radius: 10px; display: flex; align-items: center; justify-content: center; color: #fff; }
.stat-icon--blue { background: linear-gradient(135deg, #36a3f7, #3b7df9); }
.stat-icon--primary { background: linear-gradient(135deg, #409eff, #2a6fd6); }
.stat-icon--danger { background: linear-gradient(135deg, #f56c6c, #d63b3b); }
.stat-icon--success { background: linear-gradient(135deg, #67c23a, #4da01e); }
.stat-meta { min-width: 0; }
.stat-value { font-size: 24px; font-weight: 600; line-height: 1.2; color: var(--el-text-color-primary); }
.stat-extra { font-size: 12px; font-weight: normal; color: var(--el-text-color-secondary); margin-left: 2px; }
.stat-label { font-size: 13px; color: var(--el-text-color-secondary); }

.fail-alert { --el-alert-bg-color: var(--el-color-danger-light-9); }
.fail-alert .el-link { vertical-align: baseline; }

.recent-header { display: flex; align-items: center; justify-content: space-between; font-weight: 600; }
.truncated-hint { margin-top: 10px; font-size: 12px; color: var(--el-text-color-secondary); text-align: right; }
</style>

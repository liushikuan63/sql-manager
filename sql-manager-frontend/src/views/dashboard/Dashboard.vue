<!--
  Dashboard.vue - 工作台首页
  对标阿里云 DTS 控制台首页：任务总览统计卡 + 异常项目速览 + 最近项目列表，
  让 DBA 打开系统即可掌握全局迁移态势，异常一键直达项目详情。
-->
<template>
  <main class="dashboard">
    <section class="dash-hero" aria-labelledby="dashboard-title">
      <div class="dash-title">
        <span class="dash-kicker"><span class="dash-kicker-dot"></span>{{ t('app.name') }}</span>
        <h1 id="dashboard-title">{{ t('dashboard.title') }}</h1>
        <p class="dash-subtitle">{{ t('dashboard.greeting', { greeting, username: userStore.userInfo.username || t('common.administrator') }) }}</p>
      </div>
      <div class="dash-actions">
        <el-button :icon="Refresh" :loading="loading" @click="loadAll()">{{ t('common.refresh') }}</el-button>
        <el-button v-if="userStore.canOperate" type="primary" :icon="Plus" @click="router.push('/project/create')">{{ t('dashboard.createProject') }}</el-button>
      </div>
      <div class="hero-grid" aria-hidden="true"></div>
      <span class="hero-orbit hero-orbit--outer" aria-hidden="true"></span>
      <span class="hero-orbit hero-orbit--inner" aria-hidden="true"></span>
    </section>

    <el-alert v-if="projectRefreshFailed" type="warning" :closable="false" :title="t('dashboard.refreshFailed')" data-testid="project-refresh-error" />

    <!-- 统计卡片 -->
    <el-row :gutter="16" class="stat-row">
      <el-col :xs="12" :sm="6">
        <el-card
          shadow="never"
          class="stat-card stat-card--action"
          role="link"
          tabindex="0"
          :aria-label="t('dashboard.projectCount')"
          @click="router.push('/project')"
          @keyup.enter.space.prevent="router.push('/project')"
        >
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
        <el-card
          shadow="never"
          class="stat-card stat-card--action"
          role="link"
          tabindex="0"
          :aria-label="t('dashboard.runningTasks')"
          @click="router.push('/operations')"
          @keyup.enter.space.prevent="router.push('/operations')"
        >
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
        <el-card
          shadow="never"
          class="stat-card stat-card--action"
          :class="{ 'stat-card--alert': stats.failedCount > 0 }"
          role="link"
          tabindex="0"
          :aria-label="t('dashboard.failedTasks')"
          @click="router.push('/operations')"
          @keyup.enter.space.prevent="router.push('/operations')"
        >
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
        <el-card
          shadow="never"
          class="stat-card stat-card--action"
          role="link"
          tabindex="0"
          :aria-label="t('dashboard.completedTasks')"
          @click="router.push('/operations')"
          @keyup.enter.space.prevent="router.push('/operations')"
        >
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

    <!-- B08: ETL 引擎运行态健康栏 -->
    <el-card v-if="runtimeMetrics || runtimeUnavailable" shadow="never" class="runtime-health-card" data-testid="etl-runtime-metrics">
      <div class="runtime-health-bar">
        <div class="runtime-health-title">
          <span class="section-marker" aria-hidden="true"></span>
          <strong>{{ t('jobs.runtime.title') }}</strong>
          <el-tag v-if="!runtimeMetrics" type="warning" size="small" role="status">{{ t('jobs.runtime.unavailable') }}</el-tag>
          <el-tag v-else :type="runtimeMetrics.runtimeReady ? 'success' : 'danger'" size="small" effect="light">
            {{ runtimeMetrics.runtimeReady ? t('jobs.runtime.ready') : t('jobs.runtime.notReady') }}
          </el-tag>
        </div>
        <div v-if="runtimeMetrics" class="runtime-health-items">
          <span>{{ t('jobs.runtime.schema') }}: <strong>v{{ runtimeMetrics.schemaVersion ?? '-' }}</strong></span>
          <span>{{ t('jobs.runtime.workerPool') }}: <strong>{{ runtimeMetrics.worker?.workerActiveThreads ?? 0 }}/{{ runtimeMetrics.worker?.workerMaxConcurrency ?? '-' }} ({{ runtimeMetrics.worker?.workerQueuedTasks ?? 0 }}/{{ runtimeMetrics.worker?.workerQueueCapacity ?? '-' }})</strong></span>
          <span>{{ t('jobs.runtime.workerHeap') }}: <strong>{{ runtimeMetrics.worker?.workerXms ?? '-' }} ~ {{ runtimeMetrics.worker?.workerXmx ?? '-' }}</strong></span>
          <span>{{ t('jobs.runtime.notifyChannel') }}: <strong>{{ notifyChannelLabel(runtimeMetrics.notifyChannel) }}</strong></span>
        </div>
      </div>
    </el-card>

    <div class="dashboard-main-grid">
      <el-card shadow="never" class="recent-card">
      <template #header>
        <div class="recent-header">
          <div class="recent-title">
            <span class="section-marker" aria-hidden="true"></span>
            <span>{{ t('dashboard.recentProjects') }}</span>
          </div>
          <el-button link type="primary" @click="router.push('/project')">{{ t('dashboard.viewAll') }}</el-button>
        </div>
      </template>
      <el-table :data="recentProjects" v-loading="loading" stripe size="small">
        <el-table-column prop="name" :label="t('dashboard.projectName')" min-width="150" show-overflow-tooltip />
        <el-table-column v-if="userStore.canOperate" :label="t('dashboard.sourceToTarget')" min-width="180">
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
        <el-table-column prop="createTime" :label="t('dashboard.createdAt')" width="170" show-overflow-tooltip>
          <template #default="{ row }">{{ formatTime(row.createTime) }}</template>
        </el-table-column>
        <el-table-column :label="t('common.operation')" width="90" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" @click="router.push(`/project/${row.id}`)">{{ t('common.details') }}</el-button>
          </template>
        </el-table-column>
        <template #empty>
          <el-empty :description="t('dashboard.emptyProjects')" :image-size="64">
            <el-button v-if="userStore.canOperate" type="primary" size="small" @click="router.push('/project/create')">
              {{ t('dashboard.createProject') }}
            </el-button>
          </el-empty>
        </template>
      </el-table>
      <div v-if="statsTruncated" class="truncated-hint">
        {{ t('dashboard.truncated', { limit: STAT_FETCH_SIZE }) }}
      </div>
      </el-card>

      <aside class="dashboard-insights">
        <el-card shadow="never" class="execution-card">
          <template #header>
            <div class="insight-heading">
              <div class="recent-title">
                <span class="section-marker" aria-hidden="true"></span>
                <span>{{ t('dashboard.executionOverview') }}</span>
              </div>
              <span class="insight-total">{{ stats.taskTotalCount }}</span>
            </div>
          </template>
          <div class="execution-summary">
            <div
              class="completion-ring"
              :style="{ '--completion': `${completionRate}%` }"
              role="img"
              :aria-label="t('dashboard.taskCompletionRate', { rate: completionRate })"
            >
              <div class="completion-ring-center">
                <strong>{{ completionRate }}%</strong>
                <span>{{ t('dashboard.completionRate') }}</span>
              </div>
            </div>
            <div class="execution-counts">
              <div class="execution-count">
                <span class="execution-label"><i class="status-dot status-dot--running"></i>{{ t('dashboard.runningTasks') }}</span>
                <strong>{{ stats.runningCount }}</strong>
              </div>
              <div class="execution-count">
                <span class="execution-label"><i class="status-dot status-dot--queued"></i>{{ t('dashboard.queued') }}</span>
                <strong>{{ stats.queuedCount }}</strong>
              </div>
              <div class="execution-count">
                <span class="execution-label"><i class="status-dot status-dot--failed"></i>{{ t('dashboard.failedTasks') }}</span>
                <strong>{{ stats.failedCount }}</strong>
              </div>
            </div>
          </div>
          <div class="completion-total">
            <span>{{ t('dashboard.completedTasks') }}</span>
            <strong>{{ stats.completedCount }}<span> / {{ stats.taskTotalCount }}</span></strong>
          </div>
        </el-card>

        <el-card v-if="alertProjects.length" shadow="never" class="attention-card">
          <template #header>
            <div class="insight-heading">
              <div class="recent-title">
                <span class="section-marker section-marker--warning" aria-hidden="true"></span>
                <span>{{ t('dashboard.needsAttention') }}</span>
              </div>
              <span class="attention-total">{{ alertProjects.length }}</span>
            </div>
          </template>
          <div class="attention-list">
            <div v-for="p in alertProjects" :key="p.id" class="attention-item">
              <div class="attention-copy">
                <strong>{{ p.name }}</strong>
                <span>{{ t('dashboard.failedCount', { count: p.taskFailed }) }}</span>
              </div>
              <el-button
                text
                type="danger"
                class="attention-action"
                :aria-label="`${t('dashboard.handle')} ${p.name}`"
                @click="router.push(`/project/${p.id}`)"
              >
                <el-icon><Right /></el-icon>
              </el-button>
            </div>
          </div>
        </el-card>
      </aside>
    </div>
  </main>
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
import { getSourceDetail, getSourceList } from '@/api/datasource'
import { getEtlRuntimeMetrics } from '@/api/etl'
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
const projectRefreshFailed = ref(false)
const sourceMap = ref({})
const runtimeMetrics = ref(null)
const runtimeUnavailable = ref(false)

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
const completionRate = computed(() => stats.taskTotalCount > 0
  ? Math.round((stats.completedCount / stats.taskTotalCount) * 100)
  : 0)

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

function notifyChannelLabel(channel) {
  const code = (channel || 'LOG').toUpperCase()
  const key = `jobs.runtime.channels.${code}`
  return t(key) === key ? code : t(key)
}

function formatTime(value) {
  if (!value) return '-'
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? String(value) : date.toLocaleString()
}

function sourceName(sourceId) {
  const ds = sourceMap.value[sourceId]
  return ds ? `${ds.name} (${dbTypeLabel(ds.dbType, t)})` : t('dashboard.sourceFallback', { id: sourceId })
}

let refreshRevision = 0
let refreshTimer = null
let realtimeInFlight = false
let realtimeQueued = false

function cancelRealtimeRefresh() {
  if (refreshTimer !== null) clearTimeout(refreshTimer)
  refreshTimer = null
  realtimeQueued = false
}

/** 实时刷新可以抢先于慢手动请求，但不能连续作废自己；在途事件只补一轮。 */
async function loadAll(realtime = false) {
  cancelRealtimeRefresh()
  if (realtime && realtimeInFlight) {
    realtimeQueued = true
    return
  }
  realtimeInFlight = realtime
  const revision = ++refreshRevision
  loading.value = true
  try {
    const [projectResult, sourceResult, metricsResult] = await Promise.allSettled([
      getProjectList({ page: 1, size: STAT_FETCH_SIZE }),
      userStore.canOperate ? getSourceList({ page: 1, size: 100 }, { silent: true }) : null,
      getEtlRuntimeMetrics()
    ])
    if (revision !== refreshRevision) return
    const metrics = metricsResult.status === 'fulfilled' ? metricsResult.value : null
    runtimeMetrics.value = metrics?.data ?? metrics ?? null
    runtimeUnavailable.value = !runtimeMetrics.value
    const page = projectResult.status === 'fulfilled' ? projectResult.value : null
    projectRefreshFailed.value = !Array.isArray(page?.records)
    if (!projectRefreshFailed.value) {
      projects.value = page.records
      projectTotal.value = page.total || 0
      aggregate()
    }
    if (!userStore.canOperate) sourceMap.value = {}
    else if (sourceResult.status === 'fulfilled' && sourceResult.value) {
      void updateSourceNames(sourceResult.value, revision)
    }
  } finally {
    if (revision === refreshRevision) {
      realtimeInFlight = false
      if (realtimeQueued) loadAll(true)
      else loading.value = false
    }
  }
}

// 只补查最近八个项目缺失的名称，不在每次轮询时加载整个数据源目录。
const sourceNameCache = new Map()
async function updateSourceNames(page, revision) {
  const rows = page.records || []
  const names = Object.fromEntries(rows.map(({ id, name, dbType }) => [id, { name, dbType }]))
  const ids = new Set(recentProjects.value.flatMap(p => [p.srcSourceId, p.destSourceId]))
  const pending = []
  const now = Date.now()
  for (const [id, entry] of sourceNameCache) {
    if (!ids.has(id) || entry.expires <= now || names[id]) sourceNameCache.delete(id)
  }
  if (page.total > rows.length) {
    for (const id of ids) {
      if (!Number.isSafeInteger(id) || id < 1 || names[id]) continue
      const cached = sourceNameCache.get(id)
      if (cached) names[id] = cached.source
      else pending.push(id)
    }
  }
  sourceMap.value = names
  const current = () => revision === refreshRevision && userStore.canOperate
  for (let i = 0; current() && i < pending.length; i += 4) {
    await Promise.allSettled(pending.slice(i, i + 4).map(async id => {
      const source = await getSourceDetail(id, { silent: true })
      if (!current() || source?.id !== id) return
      const value = { name: source.name, dbType: source.dbType }
      sourceNameCache.set(id, { source: value, expires: Date.now() + 60000 })
      sourceMap.value[id] = value
    }))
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

// 首屏由轮询立即执行一次；定时刷新不与手动或实时刷新争用。
const { setIntervalMs } = usePolling(() => {
  if (!loading.value) return loadAll()
}, { interval: 30000 })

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

function handleRealtimeEvent(event) {
  if (event.type !== 'TASK_STATUS' || realtimeQueued) return
  cancelRealtimeRefresh()
  refreshTimer = setTimeout(() => loadAll(true), 1000)
}

onMounted(() => {
  unsubscribeRealtime = subscribeRealtime(handleRealtimeEvent)
})

onUnmounted(() => {
  refreshRevision++
  cancelRealtimeRefresh()
  if (unsubscribeRealtime) {
    unsubscribeRealtime()
    unsubscribeRealtime = null
  }
})
</script>

<style scoped>
.dashboard { display: grid; gap: clamp(18px, 2vw, 26px); min-width: 0; }
.dash-hero {
  position: relative;
  isolation: isolate;
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto;
  align-items: center;
  gap: 24px;
  min-height: 186px;
  overflow: hidden;
  padding: clamp(26px, 3vw, 40px);
  color: #ffffff;
  border: 1px solid color-mix(in srgb, var(--workbench-hero-detail) 18%, transparent);
  border-radius: calc(var(--workbench-radius) + 4px);
  background:
    radial-gradient(circle at 86% 16%, color-mix(in srgb, var(--workbench-hero-detail) 16%, transparent), transparent 36%),
    linear-gradient(118deg, var(--workbench-hero-from) 0%, color-mix(in srgb, var(--workbench-hero-from) 52%, var(--workbench-hero-to)) 54%, var(--workbench-hero-to) 100%);
  box-shadow: 0 18px 46px color-mix(in srgb, var(--workbench-hero-from) 22%, transparent);
  animation: dashboard-arrive 560ms cubic-bezier(0.2, 0.75, 0.25, 1) both;
}
.dash-title { position: relative; z-index: 2; max-width: 720px; min-width: 0; }
.dash-kicker { display: inline-flex; align-items: center; gap: 9px; margin-bottom: 12px; color: var(--workbench-hero-detail); font-size: 11px; font-weight: 700; letter-spacing: 0.16em; text-transform: uppercase; }
.dash-kicker-dot { width: 7px; height: 7px; border-radius: 50%; background: var(--workbench-hero-detail); box-shadow: 0 0 0 5px color-mix(in srgb, var(--workbench-hero-detail) 16%, transparent), 0 0 18px color-mix(in srgb, var(--workbench-hero-detail) 72%, transparent); }
.dash-title h1 { margin: 0; font-size: clamp(28px, 3.2vw, 38px); font-weight: 650; letter-spacing: -0.04em; line-height: 1.16; }
.dash-subtitle { max-width: 68ch; margin-top: 10px; color: color-mix(in srgb, #ffffff 82%, var(--workbench-hero-detail)); font-size: clamp(13px, 1.1vw, 15px); line-height: 1.65; }
.dash-actions { position: relative; z-index: 2; display: flex; flex-wrap: wrap; justify-content: flex-end; gap: 10px; }
.dash-actions .el-button + .el-button { margin-left: 0; }
.dash-actions .el-button:not(.el-button--primary) { color: #ffffff; border-color: color-mix(in srgb, #ffffff 28%, transparent); background: color-mix(in srgb, #ffffff 9%, transparent); backdrop-filter: blur(10px); }
.dash-actions .el-button:not(.el-button--primary):hover { color: #ffffff; border-color: color-mix(in srgb, #ffffff 46%, transparent); background: color-mix(in srgb, #ffffff 17%, transparent); }
.hero-grid { position: absolute; z-index: -1; inset: 0; background-image: linear-gradient(color-mix(in srgb, var(--workbench-hero-detail) 7%, transparent) 1px, transparent 1px), linear-gradient(90deg, color-mix(in srgb, var(--workbench-hero-detail) 7%, transparent) 1px, transparent 1px); background-size: 38px 38px; mask-image: linear-gradient(90deg, transparent 5%, #000 58%, #000 100%); }
.hero-orbit { position: absolute; z-index: -1; top: 50%; right: 10%; aspect-ratio: 1; border: 1px solid color-mix(in srgb, var(--workbench-hero-detail) 22%, transparent); border-radius: 50%; pointer-events: none; transform: translateY(-50%); }
.hero-orbit--outer { width: 360px; box-shadow: 0 0 0 34px color-mix(in srgb, var(--workbench-hero-detail) 5%, transparent), 0 0 0 80px color-mix(in srgb, var(--workbench-hero-detail) 3%, transparent); animation: orbit-drift 16s ease-in-out infinite alternate; }
.hero-orbit--inner { right: calc(10% + 65px); width: 230px; border-color: color-mix(in srgb, var(--workbench-hero-detail) 31%, transparent); box-shadow: inset 0 0 36px color-mix(in srgb, var(--workbench-hero-detail) 13%, transparent); }
.stat-row { row-gap: 16px; }
.stat-card { position: relative; height: 100%; min-height: 112px; overflow: hidden; cursor: default; animation: dashboard-arrive 460ms cubic-bezier(0.2, 0.75, 0.25, 1) both; }
.stat-row > :nth-child(1) .stat-card { animation-delay: 70ms; }
.stat-row > :nth-child(2) .stat-card { animation-delay: 120ms; }
.stat-row > :nth-child(3) .stat-card { animation-delay: 170ms; }
.stat-row > :nth-child(4) .stat-card { animation-delay: 220ms; }
.stat-card :deep(.el-card__body) { height: 100%; display: flex; align-items: center; padding: 22px; }
.stat-card::after { position: absolute; inset: auto 0 0; height: 3px; background: var(--el-color-primary); opacity: 0.72; transform: scaleX(0.28); transform-origin: left; transition: transform 220ms ease, opacity 220ms ease; content: ''; }
.stat-card:hover { border-color: color-mix(in srgb, var(--workbench-accent) 42%, var(--workbench-border)); box-shadow: var(--workbench-shadow); }
.stat-card:hover::after { opacity: 1; transform: scaleX(1); }
.stat-card--action { cursor: pointer; }
.stat-card--action:focus-visible { outline: 3px solid var(--workbench-focus); outline-offset: 3px; }
.stat-card--alert { border-color: color-mix(in srgb, var(--el-color-danger) 46%, var(--workbench-border)); }
.stat-card--alert::after { background: var(--el-color-danger); }
.stat-inner { display: flex; align-items: center; gap: 16px; width: 100%; min-width: 0; }
.stat-icon { display: grid; width: 48px; height: 48px; flex: 0 0 48px; place-items: center; border: 1px solid color-mix(in srgb, currentColor 12%, transparent); border-radius: 15px; font-size: 21px; }
.stat-icon--blue, .stat-icon--primary { color: var(--el-color-primary); background: var(--el-color-primary-light-9); }
.stat-icon--danger { color: var(--el-color-danger); background: var(--el-color-danger-light-9); }
.stat-icon--success { color: var(--el-color-success); background: var(--el-color-success-light-9); }
.stat-meta { min-width: 0; }
.stat-value { color: var(--workbench-text); font-size: clamp(26px, 2.4vw, 32px); font-weight: 680; letter-spacing: -0.035em; line-height: 1.18; font-variant-numeric: tabular-nums; }
.stat-extra { margin-left: 4px; color: var(--workbench-text-muted); font-size: var(--workbench-font-meta); font-weight: 500; letter-spacing: 0; }
.stat-label { margin-top: 5px; color: var(--workbench-text-muted); font-size: var(--workbench-font-meta); font-weight: 550; }
.dashboard-main-grid { display: grid; grid-template-columns: minmax(0, 1.55fr) minmax(275px, 0.75fr); align-items: start; gap: 20px; min-width: 0; animation: dashboard-arrive 520ms 120ms cubic-bezier(0.2, 0.75, 0.25, 1) both; }
.recent-card, .dashboard-insights { min-width: 0; }
.recent-card :deep(.el-card__body) { padding: 0 20px 16px; }
.recent-header, .insight-heading { display: flex; align-items: center; justify-content: space-between; gap: 12px; }
.recent-header { font-weight: 650; }
.recent-title { display: inline-flex; align-items: center; gap: 10px; min-width: 0; }
.section-marker { width: 4px; height: 20px; flex: 0 0 4px; border-radius: 4px; background: var(--workbench-accent); box-shadow: 0 0 14px color-mix(in srgb, var(--workbench-accent) 38%, transparent); }
.section-marker--warning { background: var(--el-color-warning); box-shadow: 0 0 14px color-mix(in srgb, var(--el-color-warning) 28%, transparent); }
.insight-total, .attention-total { min-width: 34px; padding: 4px 9px; border-radius: 10px; background: var(--workbench-panel-muted); color: var(--workbench-text-regular); text-align: center; font-size: 12px; font-variant-numeric: tabular-nums; }
.attention-total { color: var(--el-color-danger); background: var(--el-color-danger-light-9); }
.dashboard-insights { display: grid; gap: 16px; align-content: start; }
.execution-card :deep(.el-card__body) { padding: 18px 20px 20px; }
.execution-summary { display: grid; grid-template-columns: minmax(108px, 0.9fr) minmax(0, 1.1fr); align-items: center; gap: 16px; }
.completion-ring { display: grid; width: min(100%, 146px); aspect-ratio: 1; place-items: center; justify-self: center; border-radius: 50%; background: conic-gradient(var(--el-color-success) var(--completion), var(--workbench-panel-muted) 0); filter: drop-shadow(0 8px 15px color-mix(in srgb, var(--el-color-success) 12%, transparent)); transition: filter 220ms ease; }
.completion-ring-center { display: flex; width: calc(100% - 18px); height: calc(100% - 18px); flex-direction: column; align-items: center; justify-content: center; gap: 2px; border: 1px solid var(--workbench-border); border-radius: 50%; background: var(--workbench-panel); }
.completion-ring-center strong { color: var(--workbench-text); font-size: clamp(25px, 2.4vw, 32px); font-weight: 700; letter-spacing: -0.04em; line-height: 1.1; font-variant-numeric: tabular-nums; }
.completion-ring-center span { color: var(--workbench-text-muted); font-size: 11px; }
.execution-counts { display: grid; min-width: 0; }
.execution-count { display: flex; align-items: center; justify-content: space-between; gap: 10px; padding: 9px 0; border-bottom: 1px solid var(--workbench-border); }
.execution-count:last-child { border-bottom: 0; }
.execution-label { display: inline-flex; align-items: center; gap: 8px; min-width: 0; color: var(--workbench-text-muted); font-size: 12px; }
.execution-count strong { color: var(--workbench-text); font-size: 15px; font-variant-numeric: tabular-nums; }
.status-dot { width: 8px; height: 8px; flex: 0 0 8px; border-radius: 50%; background: var(--el-color-primary); box-shadow: 0 0 0 4px var(--el-color-primary-light-9); }
.status-dot--queued { background: var(--el-color-warning); box-shadow: 0 0 0 4px var(--el-color-warning-light-9); }
.status-dot--failed { background: var(--el-color-danger); box-shadow: 0 0 0 4px var(--el-color-danger-light-9); }
.completion-total { display: flex; align-items: center; justify-content: space-between; gap: 12px; margin-top: 16px; padding: 12px 14px; border: 1px solid var(--workbench-border); border-radius: 12px; background: var(--workbench-panel-muted); color: var(--workbench-text-muted); font-size: 12px; }
.completion-total strong { color: var(--workbench-text); font-size: 14px; font-variant-numeric: tabular-nums; }
.completion-total strong span { color: var(--workbench-text-muted); font-weight: 500; }
.attention-card :deep(.el-card__body) { padding: 6px 20px 14px; }
.attention-list { display: grid; }
.attention-item { display: flex; align-items: center; justify-content: space-between; gap: 12px; padding: 12px 0; border-bottom: 1px solid var(--workbench-border); }
.attention-item:last-child { border-bottom: 0; }
.attention-copy { display: grid; gap: 3px; min-width: 0; }
.attention-copy strong { overflow: hidden; color: var(--workbench-text); font-size: 13px; font-weight: 600; text-overflow: ellipsis; white-space: nowrap; }
.attention-copy span { color: var(--el-color-danger); font-size: 11px; }
.attention-action { flex: 0 0 auto; }
.truncated-hint { margin-top: 12px; color: var(--workbench-text-muted); font-size: var(--workbench-font-meta); text-align: right; }
.runtime-health-card { margin-bottom: 16px; border-radius: 12px; border: 1px solid var(--el-border-color-lighter); }
.runtime-health-bar { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 12px; font-size: 13px; }
.runtime-health-title { display: flex; align-items: center; gap: 8px; }
.runtime-health-items { display: flex; align-items: center; flex-wrap: wrap; gap: 18px; color: var(--el-text-color-regular); }
.runtime-health-items strong { color: var(--el-text-color-primary); font-family: ui-monospace, monospace; }
@keyframes dashboard-arrive {
  from { opacity: 0; transform: translateY(10px); }
  to { opacity: 1; transform: translateY(0); }
}
@keyframes orbit-drift {
  from { transform: translate3d(0, -50%, 0) rotate(-8deg); }
  to { transform: translate3d(12px, calc(-50% - 7px), 0) rotate(8deg); }
}
@media (max-width: 1360px) {
  .dashboard-main-grid { grid-template-columns: minmax(0, 1fr); }
  .dashboard-insights { grid-template-columns: repeat(auto-fit, minmax(min(100%, 310px), 1fr)); }
}
@media (max-width: 767px) {
  .dash-hero { grid-template-columns: minmax(0, 1fr); gap: 20px; min-height: 0; padding: 24px; }
  .dash-actions { justify-content: flex-start; }
  .hero-orbit--outer { right: -96px; width: 300px; }
  .hero-orbit--inner { right: -28px; width: 180px; }
  .stat-card { min-height: 102px; }
  .stat-card :deep(.el-card__body) { padding: 16px; }
  .stat-inner { gap: 12px; }
  .stat-icon { width: 42px; height: 42px; flex-basis: 42px; border-radius: 13px; }
  .recent-card :deep(.el-card__body) { padding-inline: 14px; }
  .execution-summary { gap: 12px; }
}
@media (max-width: 400px) {
  .dash-hero { padding: 20px; }
  .dash-title h1 { font-size: 28px; }
  .stat-inner { align-items: flex-start; flex-direction: column; gap: 8px; }
  .stat-card { min-height: 138px; }
  .stat-card :deep(.el-card__body) { align-items: flex-start; }
  .execution-summary { grid-template-columns: minmax(0, 1fr); }
  .completion-ring { width: 128px; }
}
@media (prefers-reduced-motion: reduce) {
  .dash-hero, .stat-card, .dashboard-main-grid, .hero-orbit--outer { animation: none; }
}
</style>

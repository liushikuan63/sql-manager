<!--
  Dashboard.vue - 工作台首页
  迁移任务概览与最近项目使用同一份项目快照，ETL 运行态独立加载。
-->
<template>
  <section class="dashboard" aria-labelledby="dashboard-title">
    <header class="dash-hero">
      <div class="dash-title">
        <h1 id="dashboard-title">{{ t('dashboard.title') }}</h1>
        <p class="dash-subtitle">{{ t('dashboard.greeting', { greeting, username: userStore.userInfo.username || t('common.administrator') }) }}</p>
      </div>
      <div class="dash-actions">
        <el-button :icon="Refresh" :loading="loading" @click="loadAll()">{{ t('common.refresh') }}</el-button>
        <el-button v-if="userStore.canOperate" type="primary" :icon="Plus" @click="router.push('/project/create')">{{ t('dashboard.createProject') }}</el-button>
      </div>
      <div class="hero-mesh" aria-hidden="true">
        <span class="layer-stack"><i></i><i></i><i></i></span>
      </div>
    </header>

    <el-alert v-if="projectRefreshFailed" type="warning" :closable="false" :title="t('dashboard.refreshFailed')" data-testid="project-refresh-error" />
    <p v-if="statsTruncated" class="truncated-hint">{{ t('dashboard.truncated', { limit: projects.length }) }}</p>

    <div class="stat-row">
      <el-card
        v-for="metric in metrics"
        :key="metric.key"
        shadow="never"
        class="stat-card"
        role="link"
        tabindex="0"
        @click="router.push('/project')"
        @keydown.enter.space.prevent="router.push('/project')"
      >
        <div class="stat-heading">
          <span>{{ metric.label }}</span>
          <el-icon :class="['stat-icon', metric.tone]" aria-hidden="true"><component :is="metric.icon" /></el-icon>
        </div>
        <div class="stat-value">
          {{ hasSnapshot ? metric.value : '—' }}
          <span v-if="hasSnapshot && metric.detail" class="stat-extra">{{ metric.detail }}</span>
        </div>
      </el-card>
    </div>

    <!-- B08: ETL 引擎运行态健康栏 -->
    <el-card v-if="runtimeMetrics || runtimeUnavailable" shadow="never" class="runtime-health-card" data-testid="etl-runtime-metrics">
      <div class="runtime-health-bar">
        <div class="runtime-health-title">
          <strong>{{ t('jobs.runtime.title') }}</strong>
          <el-tag v-if="runtimeMetrics?.runtimeReady == null" type="warning" size="small" role="status">{{ t('jobs.runtime.unavailable') }}</el-tag>
          <el-tag v-else :type="runtimeMetrics.runtimeReady ? 'success' : 'danger'" size="small" effect="light">
            {{ runtimeMetrics.runtimeReady ? t('jobs.runtime.ready') : t('jobs.runtime.notReady') }}
          </el-tag>
        </div>
        <dl v-if="runtimeMetrics" class="runtime-health-items">
          <div>
            <dt>{{ t('jobs.runtime.schema') }}</dt>
            <dd>{{ runtimeMetrics.schemaVersion != null ? 'v' + runtimeMetrics.schemaVersion : '—' }}</dd>
          </div>
          <div>
            <dt>{{ t('jobs.runtime.workerPool') }}</dt>
            <dd>{{ workerPool }}</dd>
          </div>
          <div>
            <dt>{{ t('jobs.runtime.workerHeap') }}</dt>
            <dd>{{ workerHeap }}</dd>
          </div>
          <div>
            <dt>{{ t('jobs.runtime.notifyChannel') }}</dt>
            <dd>{{ notifyChannelLabel(runtimeMetrics.notifyChannel) }}</dd>
          </div>
        </dl>
      </div>
    </el-card>

    <div v-if="hasSnapshot" class="dashboard-main-grid">
      <el-card shadow="never" class="recent-card">
        <template #header>
          <div class="recent-header">
            <h2 class="recent-title">{{ t('dashboard.recentProjects') }}</h2>
            <el-button link type="primary" @click="router.push('/project')">{{ t('dashboard.viewAll') }}<el-icon><Right /></el-icon></el-button>
          </div>
        </template>
        <template v-if="recentProjects.length">
          <div class="project-fields" aria-hidden="true">
            <span>{{ t('dashboard.projectName') }}</span>
            <span>{{ t('common.status') }}</span>
            <span>{{ t('dashboard.taskProgress') }}</span>
            <span>{{ t('dashboard.createdAt') }}</span>
          </div>
          <ul class="project-list">
            <li v-for="row in recentProjects" :key="row.id" class="project-row">
              <div class="project-info">
                <button type="button" :title="row.name" @click="router.push(`/project/${row.id}`)">{{ row.name }}</button>
                <span v-if="userStore.canOperate" class="source-route" :title="sourceRoute(row)">
                  <span>{{ sourceName(row.srcSourceId) }}</span>
                  <el-icon :aria-label="t('dashboard.sourceToTarget')"><Right /></el-icon>
                  <span>{{ sourceName(row.destSourceId) }}</span>
                </span>
              </div>
              <el-tag class="project-state" :type="taskStatusTagType(row.status)" size="small">{{ taskStatusLabel(row.status) }}</el-tag>
              <div v-if="row.taskTotal > 0" class="project-progress">
                <div class="progress-values">
                  <span :aria-label="t('dashboard.completedCount', { completed: row.taskCompleted ?? 0, total: row.taskTotal })">{{ row.taskCompleted ?? 0 }}/{{ row.taskTotal }}</span>
                  <span v-if="row.taskRunning > 0" class="running">{{ t('dashboard.runningCount', { count: row.taskRunning }) }}</span>
                  <span v-if="row.taskFailed > 0" class="failed">{{ t('dashboard.failedCount', { count: row.taskFailed }) }}</span>
                </div>
                <progress :aria-label="t('dashboard.taskProgress')" :max="row.taskTotal" :value="row.taskCompleted ?? 0"></progress>
              </div>
              <span v-else class="project-progress">—</span>
              <span class="project-date" :title="formatTime(row.createTime)">{{ formatDate(row.createTime) }}</span>
              <el-button link type="primary" class="project-action" :aria-label="`${t('common.details')} ${row.name}`" @click="router.push(`/project/${row.id}`)">
                <el-icon><Right /></el-icon>
              </el-button>
            </li>
          </ul>
        </template>
        <el-empty v-else :description="userStore.canOperate ? t('dashboard.emptyProjects') : t('project.empty')" :image-size="64">
          <el-button v-if="userStore.canOperate" type="primary" size="small" @click="router.push('/project/create')">
            {{ t('dashboard.createProject') }}
          </el-button>
        </el-empty>
      </el-card>

      <aside class="dashboard-insights">
        <el-card shadow="never" class="execution-card">
          <template #header>
            <div class="insight-heading">
              <h2 class="recent-title">{{ t('dashboard.executionOverview') }}</h2>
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
              <h2 class="recent-title">{{ t('dashboard.needsAttention') }}</h2>
              <span class="attention-total">{{ alertProjects.length }}</span>
            </div>
          </template>
          <div class="attention-list">
            <div v-for="p in alertProjects.slice(0, 5)" :key="p.id" class="attention-item">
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
  </section>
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
const { t, te, locale } = useI18n()

const loading = ref(false)
const projects = ref([])
const projectTotal = ref(null)
const hasSnapshot = computed(() => projectTotal.value !== null)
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

// The API sorts by creation time. IDs can be out of order after imports.
const recentProjects = computed(() => projects.value.slice(0, 6))
const alertProjects = computed(() => projects.value.filter(project => project.taskFailed > 0))

const metrics = computed(() => [
  { key: 'projects', label: t('dashboard.projectCount'), value: stats.projectCount, icon: 'FolderOpened', tone: 'projects' },
  {
    key: 'running', label: t('dashboard.runningTasks'), value: stats.runningCount, icon: 'VideoPlay', tone: 'running',
    detail: stats.queuedCount > 0 ? `+${stats.queuedCount} ${t('dashboard.queued')}` : ''
  },
  { key: 'failed', label: t('dashboard.failedTasks'), value: stats.failedCount, icon: 'CircleCloseFilled', tone: 'failed' },
  {
    key: 'completed', label: t('dashboard.completedTasks'), value: stats.completedCount, icon: 'CircleCheckFilled', tone: 'completed',
    detail: `/ ${stats.taskTotalCount}`
  }
])

const workerPool = computed(() => {
  const worker = runtimeMetrics.value?.worker
  if (!worker) return '—'
  const { workerActiveThreads: active, workerMaxConcurrency: max, workerQueuedTasks: queued, workerQueueCapacity: capacity } = worker
  if ([active, max, queued, capacity].every(value => value == null)) return '—'
  return `${active ?? '—'}/${max ?? '—'} (${queued ?? '—'}/${capacity ?? '—'})`
})
const workerHeap = computed(() => {
  const { workerXms, workerXmx } = runtimeMetrics.value?.worker ?? {}
  if (workerXms == null && workerXmx == null) return '—'
  return `${workerXms ?? '—'} ~ ${workerXmx ?? '—'}`
})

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
  if (!channel) return '—'
  const code = channel.toUpperCase()
  const key = `jobs.runtime.channels.${code}`
  return te(key) ? t(key) : code
}

function formatTime(value) {
  if (!value) return '-'
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? String(value) : date.toLocaleString()
}

function formatDate(value) {
  if (!value) return '—'
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? String(value) : date.toLocaleDateString(locale.value)
}

function sourceRoute(row) {
  return `${sourceName(row.srcSourceId)} → ${sourceName(row.destSourceId)}`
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
      getProjectList({ page: 1, size: STAT_FETCH_SIZE }, { silent: true }),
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
      projectTotal.value = page.total ?? page.records.length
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

// 只补查最近六个项目缺失的名称，不在每次轮询时加载整个数据源目录。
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
.dashboard {
  container: dashboard / inline-size;
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: var(--workbench-space-2);
  min-width: 0;
  font-variant-numeric: tabular-nums;
}
.dash-hero {
  position: relative;
  isolation: isolate;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  overflow: hidden;
  padding: 24px 28px;
  color: #fff;
  border-radius: calc(var(--workbench-radius) + 2px);
  background: linear-gradient(108deg, var(--workbench-hero-from), var(--workbench-hero-to));
}
.dash-title { max-width: 47%; overflow-wrap: anywhere; }
.dash-title h1 { font-size: clamp(24px, 2.1vw, 30px); font-weight: 650; line-height: 1.25; }
.dash-subtitle { margin-top: 6px; color: color-mix(in srgb, var(--workbench-hero-detail) 55%, white); }
.dash-actions { display: flex; flex-wrap: wrap; gap: 10px; }
.dash-actions .el-button {
  height: 36px;
  margin: 0;
  background: #ffffff0f;
  color: white;
  border-color: #ffffff70;
}
.dash-actions .el-button:hover { background: #ffffff24; }
.dash-actions .el-button--primary { background: white; border-color: white; color: var(--workbench-hero-to); }
.dash-actions .el-button--primary:hover { background: var(--workbench-hero-detail); }
.dash-actions .el-button:focus-visible { outline-color: white; }

/* The three data layers sit on the same projected grid in every palette. */
.hero-mesh {
  position: absolute;
  z-index: -1;
  top: 50%;
  left: 58%;
  width: 580px;
  height: 300px;
  transform: translate(-50%, -50%);
  background: radial-gradient(ellipse closest-side, color-mix(in srgb, var(--workbench-nav-marker) 33%, transparent), transparent);
  mask-image: linear-gradient(90deg, transparent, black 36% 64%, transparent);
  pointer-events: none;
}
.hero-mesh::before {
  content: '';
  position: absolute;
  inset: 0;
  background-image: repeating-linear-gradient(30deg, #ffffff21 0 1px, transparent 1px 32px),
    repeating-linear-gradient(-30deg, #ffffff21 0 1px, transparent 1px 32px);
}
.layer-stack { position: absolute; left: 50%; top: 50%; }
.layer-stack i {
  position: absolute;
  inset: -41px auto auto -41px;
  width: 82px;
  aspect-ratio: 1;
  border: 1.5px solid var(--workbench-hero-detail);
  background: linear-gradient(135deg, var(--workbench-nav-marker), var(--workbench-hero-to));
  border-radius: 12px;
  transform: translateY(16px) scaleY(.577) rotate(45deg);
  box-shadow: 5px 5px 0 var(--workbench-hero-to), 6px 6px 0 var(--workbench-nav-marker), 6px 6px 22px var(--workbench-nav-marker);
}
.layer-stack i:nth-child(2) { transform: scaleY(.577) rotate(45deg); }
.layer-stack i:last-child {
  transform: translateY(-16px) scaleY(.577) rotate(45deg);
  background: linear-gradient(135deg, var(--workbench-hero-detail), var(--workbench-nav-marker) 62%, var(--workbench-hero-to));
}
.layer-stack i:last-child::after { content: ''; position: absolute; inset: 24%; border-radius: 7px; border: 2px solid #ffffffce; }

.stat-row { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: var(--workbench-space-2); }
.stat-card { cursor: pointer; }
.stat-card :deep(.el-card__body) { padding: 14px 18px; }
.stat-card:hover { border-color: var(--workbench-accent); box-shadow: var(--workbench-shadow); }
.stat-card:focus-visible { outline: 2px solid var(--workbench-focus); outline-offset: 3px; }
.stat-heading, .recent-header, .insight-heading { display: flex; justify-content: space-between; align-items: center; gap: 8px; }
.stat-heading { color: var(--workbench-text-regular); font-weight: 550; }
.stat-icon { flex: none; width: 32px; height: 32px; border-radius: 9px; font-size: 20px; }
.stat-icon.projects { background: var(--workbench-accent-soft); color: var(--workbench-accent); }
.stat-icon.running { background: var(--el-color-info-light-9); color: var(--el-color-info); }
.stat-icon.failed { background: var(--el-color-danger-light-9); }
.failed { color: var(--el-color-danger); }
.stat-icon.completed { background: var(--el-color-success-light-9); color: var(--el-color-success); }
.stat-value { display: flex; align-items: baseline; flex-wrap: wrap; gap: 2px 8px; margin-top: 3px; font-size: 30px; font-weight: 680; line-height: 1.2; overflow-wrap: anywhere; }
.stat-extra { color: var(--workbench-text-muted); font-size: 13px; font-weight: 500; }

.dashboard-main-grid { display: grid; grid-template-columns: minmax(0, 1fr) clamp(315px, 29%, 420px); gap: var(--workbench-space-2); }
.recent-card { display: flex; flex-direction: column; min-width: 0; container-type: inline-size; }
.recent-card :deep(.el-card__body) { display: flex; flex: auto; flex-direction: column; padding: 0; }
.project-list { display: grid; }
.project-list:has(> :nth-child(4)) { flex: auto; }
.recent-title { font: inherit; }
.recent-header, .insight-heading { min-height: 26px; }
.recent-header .el-icon { margin-inline-start: 6px; }
.project-fields, .project-row {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 100px minmax(122px, .55fr) 88px 26px;
  gap: 12px;
  align-items: center;
  padding: 10px 16px;
}
.project-row { padding-block: 7px; }
.project-fields { background: var(--workbench-panel-muted); color: var(--workbench-text-muted); font-size: 13px; font-weight: 550; }
.project-row + .project-row { border-top: 1px solid var(--workbench-border); }
.project-row:hover { background: var(--workbench-accent-soft); }
.project-info { min-width: 0; }
.project-info button, .source-route span { overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
.project-info button { display: block; max-width: 100%; border: 0; background: none; color: var(--workbench-text); font-weight: 600; cursor: pointer; }
.project-info button:hover { color: var(--workbench-accent); text-decoration: underline; }
.source-route { display: flex; gap: 5px; align-items: center; margin-top: 3px; color: var(--workbench-text-muted); font-size: 12px; }
.source-route .el-icon { flex: none; }
.project-state { justify-self: start; max-width: 100%; white-space: normal; height: auto; min-height: 22px; padding-block: 3px; line-height: 1.4; }
.progress-values { display: flex; flex-wrap: wrap; justify-content: space-between; gap: 4px; font-size: 12px; }
.progress-values .running { color: var(--workbench-accent); }
.project-progress progress { display: block; width: 100%; height: 5px; margin-top: 6px; border: none; border-radius: 4px; overflow: hidden; accent-color: var(--el-color-success); }
.project-progress progress::-webkit-progress-bar { background-color: var(--workbench-panel-hover); }
.project-progress progress::-webkit-progress-value { background-color: var(--el-color-success); }
.project-date { font-size: 13px; color: var(--workbench-text-muted); overflow-wrap: anywhere; }
.project-action { min-height: 32px; font-size: 16px; }
@container (max-width: 639px) {
  .project-fields, .project-action { display: none; }
  .project-row { grid-template-columns: minmax(0, 1fr) auto; gap: 10px; padding: 8px 12px; }
  .project-state { justify-self: end; max-width: 100px; }
  .project-date { text-align: right; }
}
.insight-total, .attention-total { min-width: 34px; padding: 4px 9px; border-radius: 10px; background: var(--workbench-panel-muted); color: var(--workbench-text-regular); text-align: center; font-size: 12px; font-variant-numeric: tabular-nums; }
.attention-total { color: var(--el-color-danger); background: var(--el-color-danger-light-9); }
.dashboard-insights { display: grid; gap: var(--workbench-space-2); }
.execution-card { display: flex; flex-direction: column; }
.execution-card :deep(.el-card__body) { display: grid; flex: auto; grid-template-rows: 1fr auto; padding: 18px 20px 20px; }
.execution-summary { display: grid; grid-template-columns: minmax(116px, 0.9fr) minmax(0, 1.1fr); align-items: center; gap: 16px; }
.completion-ring { display: grid; width: min(100%, 146px); aspect-ratio: 1; place-items: center; justify-self: center; border-radius: 50%; background: conic-gradient(var(--el-color-success) var(--completion), var(--workbench-panel-muted) 0); filter: drop-shadow(0 8px 15px color-mix(in srgb, var(--el-color-success) 12%, transparent)); transition: filter 220ms ease; }
.completion-ring-center { display: flex; width: calc(100% - 18px); height: calc(100% - 18px); flex-direction: column; align-items: center; justify-content: center; gap: 2px; border: 1px solid var(--workbench-border); border-radius: 50%; background: var(--workbench-panel); }
.completion-ring-center strong { color: var(--workbench-text); font-size: clamp(25px, 2.4vw, 32px); font-weight: 700; letter-spacing: -0.04em; line-height: 1.1; font-variant-numeric: tabular-nums; }
.completion-ring-center span { color: var(--workbench-text-muted); font-size: 12px; text-align: center; }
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
.attention-copy span { color: var(--el-color-danger); font-size: 12px; }
.attention-action { flex: 0 0 auto; }
.truncated-hint { color: var(--workbench-text-muted); font-size: 13px; }
.runtime-health-bar, .runtime-health-title { display: flex; align-items: center; flex-wrap: wrap; gap: 10px; }
.runtime-health-bar { gap: 14px 28px; }
.runtime-health-items { flex: 1 1 560px; display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 12px; font-size: 13px; }
.runtime-health-items > div { min-width: 0; padding-inline-start: 16px; border-inline-start: 1px solid var(--workbench-border); overflow-wrap: anywhere; }
.runtime-health-items dt { color: var(--workbench-text-muted); font-size: var(--workbench-font-meta); }
.runtime-health-items dd { margin-top: 3px; font-weight: 600; }
/* Target the whole dashboard, including rows inside the nested recent-card container. */
@media (max-height: 884px) and (min-width: 1100px) {
  .dashboard { gap: 12px; }
  @container dashboard (min-width: 981px) {
    .dash-hero { padding-block: 16px; }
    .layer-stack { scale: .84; }
    .stat-card :deep(.el-card__body) { padding-block: 10px; }
    .runtime-health-card :deep(.el-card__body) { padding-block: 12px; }
  }
}
@media (max-height: 840px) and (min-width: 1100px) {
  .dashboard { gap: 10px; }
  @container dashboard (min-width: 981px) {
    .dash-hero { padding-block: 12px; }
    .dash-title h1 { font-size: 24px; }
    .dash-subtitle { margin-top: 4px; line-height: 1.4; }
    .layer-stack { scale: .68; }
    .stat-card :deep(.el-card__body), .runtime-health-card :deep(.el-card__body) { padding-block: 8px; }
    .stat-icon { width: 26px; height: 26px; font-size: 16px; }
    .stat-value { font-size: 26px; }
    .dashboard-main-grid :deep(.el-card__header) { padding-block: 8px; }
    .project-fields { padding-block: 7px; }
    .project-row { padding-block: 5px; }
    .dashboard-insights { gap: 12px; }
    .execution-card :deep(.el-card__body) { padding: 12px 16px; }
    .completion-ring { max-width: 120px; }
    .completion-total { margin-top: 12px; padding-block: 8px; }
    .attention-card :deep(.el-card__body) { padding: 4px 16px 8px; }
    .attention-item { padding-block: 8px; }
  }
}
@container (max-width: 980px) {
  .dashboard-main-grid { grid-template-columns: minmax(0, 1fr); }
  .dashboard-insights { grid-template-columns: repeat(auto-fit, minmax(min(100%, 310px), 1fr)); }
  .hero-mesh { left: 53%; opacity: .6; }
  .dash-title { max-width: 44%; }
}
@container (max-width: 820px) {
  .stat-row { grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px; }
  .dash-hero { padding: 20px; }
  .hero-mesh { width: 450px; left: 85%; opacity: .4; }
  .dash-title { max-width: 52%; }
  .runtime-health-items > div { padding: 0; border: none; }
}
@container (max-width: 620px) {
  .dash-hero { align-items: flex-start; flex-direction: column; gap: 14px; }
  .dash-title { max-width: 100%; }
  .dash-subtitle { font-size: 13px; }
  .hero-mesh { top: 14%; left: 87%; opacity: .25; }
  .dash-actions .el-button { padding-inline: 10px; }
  .stat-card :deep(.el-card__body) { padding: 12px; }
  .stat-value { font-size: 25px; }
  .stat-heading { font-size: 13px; gap: 4px; }
  .stat-icon { width: 26px; height: 26px; font-size: 16px; }
  .runtime-health-items { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .execution-summary { gap: 12px; }
}
@container (max-width: 339px) {
  .stat-icon { display: none; }
  .execution-summary { grid-template-columns: minmax(0, 1fr); }
}
</style>

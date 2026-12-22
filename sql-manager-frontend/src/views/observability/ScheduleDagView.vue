<template>
  <div class="observability-page">
    <div class="page-header">
      <div>
        <h2>{{ t('observability.title') }}</h2>
        <p class="subtitle">{{ t('observability.subtitle') }}</p>
      </div>
      <el-button type="primary" @click="loadAll">{{ t('observability.refresh') }}</el-button>
    </div>

    <div class="kpi-grid">
      <el-card shadow="never">
        <div class="kpi-label">{{ t('observability.totalRuns') }}</div>
        <div class="kpi-val">{{ trends.totalRuns }}</div>
      </el-card>
      <el-card shadow="never">
        <div class="kpi-label">{{ t('observability.successRate') }}</div>
        <div class="kpi-val">{{ trends.totalRuns > 0 ? `${trends.successRate}%` : '—' }}</div>
      </el-card>
      <el-card shadow="never">
        <div class="kpi-label">{{ t('observability.failedRuns') }}</div>
        <div class="kpi-val">{{ trends.failedRuns }}</div>
      </el-card>
      <el-card shadow="never">
        <div class="kpi-label">{{ t('observability.alertCount') }}</div>
        <div class="kpi-val">{{ trends.alertDeliveries }}</div>
      </el-card>
    </div>

    <el-tabs v-model="activeTab" type="border-card">
      <el-tab-pane :label="t('observability.timeseriesTab')" name="trends">
        <div class="trend-toolbar">
          <el-radio-group v-model="trendRange" size="small" @change="loadTimeseries">
            <el-radio-button value="24h">24h</el-radio-button>
            <el-radio-button value="7d">7d</el-radio-button>
          </el-radio-group>
          <span class="trend-legend">
            <span class="legend-dot legend-ok" /> {{ t('observability.succeededLegend') }}
            <span class="legend-dot legend-fail" /> {{ t('observability.failedLegend') }}
          </span>
        </div>
        <div class="svg-chart-wrap">
          <svg
            v-if="timeseriesBuckets.length"
            data-testid="obs-timeseries-svg"
            viewBox="0 0 720 180"
            class="timeseries-svg"
            role="img"
            :aria-label="t('observability.timeseriesTab')"
          >
            <line x1="36" y1="150" x2="704" y2="150" stroke="#d1d5db" stroke-width="1" />
            <g v-for="(bar, idx) in svgBars" :key="idx">
              <rect
                :x="bar.x"
                :y="bar.okY"
                :width="bar.w"
                :height="bar.okH"
                fill="#10b981"
                rx="2"
              >
                <title>{{ bar.label }}: OK {{ bar.succeeded }} / FAIL {{ bar.failed }}</title>
              </rect>
              <rect
                v-if="bar.failH > 0"
                :x="bar.x"
                :y="bar.failY"
                :width="bar.w"
                :height="bar.failH"
                fill="#ef4444"
                rx="2"
              />
            </g>
          </svg>
          <el-empty v-else :description="t('observability.emptyTrends')" :image-size="48" />
        </div>
        <h4 class="slow-nodes-heading">{{ t('observability.slowNodesTitle') }}</h4>
        <el-table
          :data="slowNodes"
          size="small"
          stripe
          data-testid="obs-slow-nodes-table"
        >
          <el-table-column prop="runId" :label="t('observability.colRunId')" min-width="150" />
          <el-table-column prop="nodeId" :label="t('observability.colNodeId')" min-width="130" />
          <el-table-column prop="durationMs" :label="t('observability.colDurationMs')" width="130" />
          <el-table-column prop="rowsRead" :label="t('observability.colRowsRead')" width="120" />
          <el-table-column prop="rowsWritten" :label="t('observability.colRowsWritten')" width="120" />
        </el-table>
      </el-tab-pane>

      <el-tab-pane :label="t('observability.dagTab')" name="dag">
        <div v-if="user.canOperate" class="dag-edge-toolbar" data-testid="dag-edge-toolbar">
          <el-select v-model="edgeUpstreamId" size="small" style="width: 210px" :placeholder="t('observability.edgeUpstream')">
            <el-option v-for="s in scheduleOptions" :key="s.id" :label="`${s.name} (${s.flowName || s.flowId})`" :value="s.id" />
          </el-select>
          <span class="edge-arrow">→</span>
          <el-select v-model="edgeDownstreamId" size="small" style="width: 210px" :placeholder="t('observability.edgeDownstream')">
            <el-option v-for="s in scheduleOptions" :key="s.id" :label="`${s.name} (${s.flowName || s.flowId})`" :value="s.id" />
          </el-select>
          <el-button size="small" type="primary" :disabled="!dependencies" data-testid="dag-add-edge-btn" @click="mutateDagEdge(true)">{{ t('observability.addEdge') }}</el-button>
          <el-button size="small" type="danger" plain :disabled="!dependencies" data-testid="dag-remove-edge-btn" @click="mutateDagEdge(false)">{{ t('observability.removeEdge') }}</el-button>
        </div>
        <ScheduleDependencyDialog v-if="user.canOperate && activeTab === 'dag'" ref="dependencies" :schedules="scheduleOptions" @saved="dependenciesSaved" />
        <p v-if="dependencyDecision" role="status" data-testid="deps-result">{{ t('dfSchedule.result', dependencyDecision) }}</p>
        <div v-if="dagNodes.length" class="dag-container">
          <VueFlow :nodes="dagNodes" :edges="dagEdges" fit-view-on-init />
        </div>
        <el-empty v-else :description="t('observability.emptyDag')" />
      </el-tab-pane>

      <el-tab-pane :label="t('observability.liveLogsTab')" name="logs">
        <div class="log-controls">
          <el-input v-model="runIdInput" :placeholder="t('observability.runIdPlaceholder')" style="width: 260px" size="small" />
          <el-button type="primary" size="small" @click="connectSse">{{ t('observability.connectStream') }}</el-button>
          <el-button size="small" @click="disconnectSse">{{ t('observability.disconnectStream') }}</el-button>
          <el-tag v-if="sseStatus === 'connected'" type="success" size="small">{{ t('observability.sseConnected') }}</el-tag>
          <el-tag v-else type="info" size="small">{{ t('observability.sseDisconnected') }}</el-tag>
        </div>
        <pre class="log-console">{{ logLines.join('\n') || t('observability.noLogs') }}</pre>
      </el-tab-pane>

      <el-tab-pane :label="t('observability.prometheusTab')" name="prometheus">
        <div class="prom-toolbar">
          <el-button size="small" :disabled="!prometheusText" @click="copyPrometheus">
            {{ t('observability.copyMetrics') }}
          </el-button>
        </div>
        <pre v-if="prometheusText" class="prom-box">{{ prometheusText }}</pre>
        <el-empty v-else :description="t('observability.emptyMetrics')" :image-size="64" />
      </el-tab-pane>

      <el-tab-pane :label="t('observability.capabilitiesTab')" name="capabilities">
        <div v-if="capabilities" class="capabilities-grid">
          <el-card shadow="never">
            <template #header>{{ t('observability.capVersion') }}: {{ capabilities.capabilityVersion }}</template>
            <div class="cap-section">
              <div class="cap-title">{{ t('observability.capFileFormats') }}</div>
              <div class="cap-tags">
                <el-tag v-for="fmt in capabilities.fileFormats || []" :key="fmt" size="small">{{ fmt }}</el-tag>
              </div>
            </div>
            <div class="cap-section">
              <div class="cap-title">{{ t('observability.capStorageSchemes') }}</div>
              <div class="cap-tags">
                <el-tag v-for="s in capabilities.storageSchemes || []" :key="s" size="small" type="success">{{ s }}</el-tag>
              </div>
            </div>
            <div class="cap-section">
              <div class="cap-title">{{ t('observability.capNonRelational') }}</div>
              <div class="cap-tags">
                <el-tag v-for="c in capabilities.nonRelationalConnectors || []" :key="c" size="small" type="warning">{{ c }}</el-tag>
              </div>
            </div>
            <div class="cap-section">
              <div class="cap-title">{{ t('observability.capEngineFeatures') }}</div>
              <div class="cap-tags">
                <el-tag size="small" :type="capabilities.externalSpill?.enabled ? 'success' : 'info'">
                  {{ t('observability.capExternalSpill') }} ({{ (capabilities.externalSpill?.operators || []).join(', ') }})
                </el-tag>
                <el-tag size="small" :type="capabilities.rejectReplaySupported ? 'success' : 'info'">
                  {{ t('observability.capRejectReplay') }}
                </el-tag>
              </div>
            </div>
          </el-card>
        </div>
        <el-empty v-else :description="t('observability.capUnavailable')" />
      </el-tab-pane>
    </el-tabs>
  </div>
</template>

<script setup>
import { computed, defineAsyncComponent, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { VueFlow } from '@vue-flow/core'
import { observabilityApi } from '@/api/observability'
import { ecosystemApi } from '@/api/ecosystem'
import { useUserStore } from '@/stores/user'

const ScheduleDependencyDialog = defineAsyncComponent(() => import('@/views/operations/ScheduleDependencyDialog.vue'))

const user = useUserStore()

const { t } = useI18n()
const route = useRoute()
const activeTab = ref('trends')
const trends = reactive({ totalRuns: 0, succeededRuns: 0, failedRuns: 0, successRate: 0, alertDeliveries: 0 })
const trendRange = ref('24h')
const timeseriesBuckets = ref([])
const slowNodes = ref([])
const svgBars = computed(() => {
  const list = timeseriesBuckets.value || []
  if (!list.length) return []
  const maxTotal = Math.max(1, ...list.map((b) => Number(b.succeeded || 0) + Number(b.failed || 0)))
  const chartW = 660
  const chartH = 128
  const step = chartW / list.length
  const barW = Math.max(4, Math.min(22, step - 4))
  return list.map((b, i) => {
    const ok = Number(b.succeeded || 0)
    const fail = Number(b.failed || 0)
    const okH = Math.round((ok / maxTotal) * chartH)
    const failH = Math.round((fail / maxTotal) * chartH)
    const x = Math.round(40 + i * step + (step - barW) / 2)
    return {
      x,
      w: barW,
      okH,
      okY: 150 - okH,
      failH,
      failY: 150 - okH - failH,
      succeeded: ok,
      failed: fail,
      label: String(b.ts || '')
    }
  })
})
const dagNodes = ref([])
const dagEdges = ref([])
const scheduleOptions = ref([])
const edgeUpstreamId = ref('')
const edgeDownstreamId = ref('')
const dependencies = ref(null)
const dependencyDecision = ref(null)
watch(() => [user.canOperate, user.token, user.sessionRevision], () => {
  dependencyDecision.value = null
  edgeUpstreamId.value = ''
  edgeDownstreamId.value = ''
})
const prometheusText = ref('')
const capabilities = ref(null)
const runIdInput = ref('')
const logLines = ref([])
const sseStatus = ref('idle')
let eventSource = null

async function loadTimeseries() {
  const bucket = trendRange.value === '7d' ? '1d' : '1h'
  try {
    const res = await observabilityApi.getTimeseriesTrends(trendRange.value, bucket)
    const data = res?.data || res || {}
    timeseriesBuckets.value = Array.isArray(data.buckets) ? data.buckets : []
    slowNodes.value = Array.isArray(data.slowNodes) ? data.slowNodes : []
  } catch {
    timeseriesBuckets.value = []
    slowNodes.value = []
  }
}

async function loadAll() {
  const [trResult, dagResult, promResult, capResult, schedResult] = await Promise.allSettled([
    observabilityApi.getDashboardTrends(),
    observabilityApi.getScheduleDag(),
    observabilityApi.getPrometheusMetrics(),
    ecosystemApi.getCapabilities(),
    import('@/api/schedule').then(m => m.getSchedules({ page: 1, pageSize: 100 })),
    loadTimeseries()
  ])
  if (schedResult.status === 'fulfilled') {
    const sRes = schedResult.value
    scheduleOptions.value = Array.isArray(sRes?.records) ? sRes.records : (Array.isArray(sRes?.data?.records) ? sRes.data.records : [])
  }
  if (trResult.status === 'fulfilled') {
    const trRes = trResult.value
    const tr = trRes?.data || trRes || {}
    trends.totalRuns = tr.totalRuns || 0
    trends.succeededRuns = tr.succeededRuns || 0
    trends.failedRuns = tr.failedRuns || 0
    trends.successRate = tr.totalRuns > 0 ? (tr.successRate ?? 0) : 0
    trends.alertDeliveries = tr.alertDeliveries || 0
  }
  if (dagResult.status === 'fulfilled') {
    const dagRes = dagResult.value
    const dag = dagRes?.data || dagRes || { nodes: [], edges: [] }
    dagNodes.value = dag.nodes || []
    dagEdges.value = dag.edges || []
  }
  if (promResult.status === 'fulfilled') {
    const promRes = promResult.value
    prometheusText.value = typeof promRes === 'string' ? promRes : (promRes?.data || '')
  }
  if (capResult.status === 'fulfilled') {
    const capRes = capResult.value
    capabilities.value = capRes?.data || capRes || null
  }
}

function mutateDagEdge(addEdge) {
  if (!user.canOperate) return
  if (!edgeUpstreamId.value || !edgeDownstreamId.value) {
    ElMessage.warning(t('observability.selectEdgeSchedules'))
    return
  }
  if (edgeUpstreamId.value === edgeDownstreamId.value) {
    ElMessage.warning(t('observability.edgeCycleError'))
    return
  }
  const upstream = scheduleOptions.value.find(s => s.id === edgeUpstreamId.value)
  const downstream = scheduleOptions.value.find(s => s.id === edgeDownstreamId.value)
  if (!upstream || !downstream) {
    ElMessage.warning(t('observability.selectEdgeSchedules'))
    return
  }
  dependencyDecision.value = null
  dependencies.value?.open(downstream, { id: upstream.id, name: upstream.name, add: addEdge })
}

function dependenciesSaved(decision) {
  dependencyDecision.value = decision
  loadAll()
}

function disconnectSse() {
  if (eventSource) {
    eventSource.close()
    eventSource = null
    sseStatus.value = 'disconnected'
  }
}

async function connectSse() {
  disconnectSse()
  if (!runIdInput.value.trim()) {
    ElMessage.warning(t('observability.enterRunId'))
    return
  }
  logLines.value = []
  let ticket = ''
  try {
    const res = await observabilityApi.issueStreamTicket()
    const payload = res?.data ?? res
    ticket = payload?.ticket || ''
  } catch {
    ticket = ''
  }
  const url = observabilityApi.getRunLogsStreamUrl(runIdInput.value.trim(), ticket)
  eventSource = new EventSource(url)
  eventSource.onopen = () => {
    sseStatus.value = 'connected'
  }
  eventSource.addEventListener('log', (evt) => {
    try {
      const parsed = JSON.parse(evt.data)
      logLines.value.push(`[${parsed.timestamp}] [${parsed.level}] ${parsed.nodeId ? `(${parsed.nodeId}) ` : ''}${parsed.message}`)
    } catch {
      logLines.value.push(evt.data)
    }
  })
  eventSource.onerror = () => {
    // One-time SSE ticket cannot be reused by browser auto-reconnect; close cleanly to stop 401 loops.
    disconnectSse()
  }
}

async function copyPrometheus() {
  if (!prometheusText.value) return
  if (typeof navigator === 'undefined' || typeof navigator.clipboard?.writeText !== 'function') {
    ElMessage.info(t('common.operationFailed'))
    return
  }
  try {
    await navigator.clipboard.writeText(prometheusText.value)
    ElMessage.success(t('observability.copyMetricsSuccess'))
  } catch {
    ElMessage.info(t('common.operationFailed'))
  }
}

onMounted(() => {
  const initialRunId = typeof route.query?.runId === 'string' ? route.query.runId.trim() : ''
  if (initialRunId) {
    runIdInput.value = initialRunId
    activeTab.value = 'logs'
  }
  loadAll()
})
onBeforeUnmount(disconnectSse)
</script>

<style scoped>
.observability-page {
  padding: 16px;
}
.page-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 16px;
}
.subtitle {
  margin: 4px 0 0;
  color: var(--el-text-color-secondary);
  font-size: 13px;
}
.kpi-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(180px, 1fr));
  gap: 12px;
  margin-bottom: 16px;
}
.kpi-label {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
.kpi-val {
  font-size: 24px;
  font-weight: 600;
  margin-top: 4px;
}
.dag-edge-toolbar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 12px;
}
.edge-arrow {
  font-weight: 600;
  color: var(--el-text-color-secondary);
}
.dag-container {
  height: 420px;
  border: 1px solid var(--el-border-color);
  border-radius: 6px;
}
.log-controls {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  margin-bottom: 10px;
}
.prom-toolbar {
  display: flex;
  justify-content: flex-end;
  margin-bottom: 8px;
}
.log-console,
.prom-box {
  background: #111827;
  color: #e5e7eb;
  padding: 12px;
  border-radius: 6px;
  min-height: 260px;
  max-height: 440px;
  overflow: auto;
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 12px;
}
.capabilities-grid {
  padding: 4px 0;
}
.cap-section {
  margin-bottom: 12px;
}
.cap-title {
  font-size: 13px;
  font-weight: 600;
  margin-bottom: 6px;
  color: var(--el-text-color-regular);
}
.cap-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}
.trend-toolbar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 12px;
}
.trend-legend {
  display: flex;
  align-items: center;
  gap: 10px;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
.legend-dot {
  display: inline-block;
  width: 10px;
  height: 10px;
  border-radius: 2px;
}
.legend-ok { background: #10b981; }
.legend-fail { background: #ef4444; }
.svg-chart-wrap {
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 6px;
  padding: 8px;
  margin-bottom: 16px;
}
.timeseries-svg {
  width: 100%;
  height: 180px;
  display: block;
}
.slow-nodes-heading {
  margin: 0 0 8px;
  font-size: 14px;
  font-weight: 600;
}
</style>

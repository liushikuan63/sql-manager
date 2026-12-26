<template>
  <section class="observability-page" aria-labelledby="observability-title">
    <div class="page-header workbench-heading">
      <div>
        <h1 id="observability-title">{{ t('observability.title') }}</h1>
        <p>{{ t('observability.subtitle') }}</p>
      </div>
      <el-button :icon="Refresh" @click="loadAll">{{ t('observability.refresh') }}</el-button>
    </div>

    <div class="kpi-grid">
      <el-card shadow="never">
        <div class="kpi-label">{{ t('observability.totalRuns') }}</div>
        <div class="kpi-val kpi-total">{{ trends.totalRuns }}</div>
      </el-card>
      <el-card shadow="never">
        <div class="kpi-label">{{ t('observability.successRate') }}</div>
        <div class="kpi-val">{{ trends.totalRuns > 0 ? `${trends.successRate}%` : '—' }}</div>
      </el-card>
      <el-card shadow="never">
        <div class="kpi-label">{{ t('observability.failedRuns') }}</div>
        <div class="kpi-val" :class="{ 'kpi-failed': trends.failedRuns > 0 }">{{ trends.failedRuns }}</div>
      </el-card>
      <el-card shadow="never">
        <div class="kpi-label">{{ t('observability.alertCount') }}</div>
        <div class="kpi-val">{{ trends.alertDeliveries }}</div>
      </el-card>
    </div>

    <el-tabs v-model="activeTab" class="observability-tabs">
      <el-tab-pane :label="t('observability.timeseriesTab')" name="trends">
        <div class="trend-toolbar">
          <el-radio-group v-model="trendRange" :aria-label="t('observability.timeseriesTab')" @change="loadTimeseries">
            <el-radio-button value="24h">24h</el-radio-button>
            <el-radio-button value="7d">7d</el-radio-button>
          </el-radio-group>
          <span class="trend-legend">
            <span class="legend-ok">{{ t('observability.succeededLegend') }}</span>
            <span class="legend-fail">{{ t('observability.failedLegend') }}</span>
          </span>
        </div>
        <div v-if="chart.bars.length" class="svg-chart-wrap">
          <div class="trend-scale"><span>{{ chart.peak || '' }}</span><span>0</span></div>
          <svg
            data-testid="obs-timeseries-svg"
            viewBox="0 0 660 128"
            preserveAspectRatio="none"
            class="timeseries-svg"
            role="img"
            :aria-label="t('observability.timeseriesTab')"
          >
            <g v-for="(bar, idx) in chart.bars" :key="idx" :transform="`translate(${bar.x},0)`">
              <title>{{ bar.label }} · {{ t('observability.succeededLegend') }} {{ bar.succeeded }} / {{ t('observability.failedLegend') }} {{ bar.failed }}</title>
              <rect y="0" :width="chart.width" height="128" class="bar-track" rx="2" />
              <rect :y="128 - bar.okH" :width="chart.width" :height="bar.okH" fill="var(--el-color-success)" rx="2" />
              <rect :y="128 - bar.okH - bar.failH" :width="chart.width" :height="bar.failH" fill="var(--el-color-danger)" rx="2" />
            </g>
          </svg>
          <div class="trend-axis">
            <span v-for="(tick, idx) in chart.ticks" :key="idx">{{ tick }}</span>
          </div>
        </div>
        <el-empty v-else :description="t('observability.emptyTrends')" :image-size="48" />
        <h4 class="slow-nodes-heading">{{ t('observability.slowNodesTitle') }}</h4>
        <el-table
          v-table-scroll="t('observability.slowNodesTitle')"
          :data="slowNodes"
          data-testid="obs-slow-nodes-table"
        >
          <el-table-column prop="runId" :label="t('observability.colRunId')" min-width="160" show-overflow-tooltip />
          <el-table-column prop="nodeId" :label="t('observability.colNodeId')" min-width="140" show-overflow-tooltip />
          <el-table-column prop="durationMs" :label="t('observability.colDurationMs')" width="140" align="right" />
          <el-table-column prop="rowsRead" :label="t('observability.colRowsRead')" width="120" align="right" />
          <el-table-column prop="rowsWritten" :label="t('observability.colRowsWritten')" width="130" align="right" />
        </el-table>
      </el-tab-pane>

      <el-tab-pane :label="t('observability.dagTab')" name="dag" lazy>
        <div v-if="user.canOperate" class="dag-edge-toolbar" data-testid="dag-edge-toolbar">
          <el-select v-model="edgeUpstreamId" :aria-label="t('observability.edgeUpstream')" :placeholder="t('observability.edgeUpstream')">
            <el-option v-for="s in scheduleOptions" :key="s.id" :label="`${s.name} (${s.flowName || s.flowId})`" :value="s.id" />
          </el-select>
          <span class="edge-arrow" aria-hidden="true">→</span>
          <el-select v-model="edgeDownstreamId" :aria-label="t('observability.edgeDownstream')" :placeholder="t('observability.edgeDownstream')">
            <el-option v-for="s in scheduleOptions" :key="s.id" :label="`${s.name} (${s.flowName || s.flowId})`" :value="s.id" />
          </el-select>
          <div class="edge-actions">
            <el-button type="primary" :disabled="!dependencies" data-testid="dag-add-edge-btn" @click="mutateDagEdge(true)">{{ t('observability.addEdge') }}</el-button>
            <el-button type="danger" plain :disabled="!dependencies" data-testid="dag-remove-edge-btn" @click="mutateDagEdge(false)">{{ t('observability.removeEdge') }}</el-button>
          </div>
        </div>
        <ScheduleDependencyDialog v-if="user.canOperate && activeTab === 'dag'" ref="dependencies" :schedules="scheduleOptions" @saved="dependenciesSaved" />
        <p v-if="dependencyDecision" role="status" data-testid="deps-result">{{ t('dfSchedule.result', dependencyDecision) }}</p>
        <div v-if="dagNodes.length" class="dag-container">
          <VueFlow :nodes="dagNodes" :edges="dagEdges" :nodes-connectable="false" :min-zoom="0.02" fit-view-on-init>
            <GraphViewControls />
          </VueFlow>
        </div>
        <el-empty v-else :description="t('observability.emptyDag')" />
      </el-tab-pane>

      <el-tab-pane :label="t('observability.liveLogsTab')" name="logs">
        <div class="log-controls">
          <el-input v-model="runIdInput" :aria-label="t('observability.colRunId')" :placeholder="t('observability.runIdPlaceholder')" />
          <el-button type="primary" @click="connectSse">{{ t('observability.connectStream') }}</el-button>
          <el-button @click="disconnectSse">{{ t('observability.disconnectStream') }}</el-button>
          <el-tag v-if="sseStatus === 'connected'" type="success" size="small">{{ t('observability.sseConnected') }}</el-tag>
          <el-tag v-else type="info" size="small">{{ t('observability.sseDisconnected') }}</el-tag>
        </div>
        <pre class="log-console" tabindex="0" :aria-label="t('observability.liveLogsTab')">{{ logLines.join('\n') || t('observability.noLogs') }}</pre>
      </el-tab-pane>

      <el-tab-pane :label="t('observability.prometheusTab')" name="prometheus">
        <div class="prom-toolbar">
          <el-button :disabled="!prometheusText" @click="copyPrometheus">
            {{ t('observability.copyMetrics') }}
          </el-button>
        </div>
        <pre v-if="prometheusText" class="prom-box" tabindex="0" :aria-label="t('observability.prometheusTab')">{{ prometheusText }}</pre>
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
  </section>
</template>

<script setup>
import { computed, defineAsyncComponent, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { Refresh } from '@element-plus/icons-vue'
import { Position, VueFlow } from '@vue-flow/core'
import '@vue-flow/core/dist/style.css'
import '@vue-flow/core/dist/theme-default.css'
import GraphViewControls from '@/components/GraphViewControls.vue'
import { observabilityApi } from '@/api/observability'
import { ecosystemApi } from '@/api/ecosystem'
import { useUserStore } from '@/stores/user'

const ScheduleDependencyDialog = defineAsyncComponent(() => import('@/views/operations/ScheduleDependencyDialog.vue'))

const user = useUserStore()

const { t, locale } = useI18n()
const route = useRoute()
const activeTab = ref('trends')
const trends = reactive({ totalRuns: 0, succeededRuns: 0, failedRuns: 0, successRate: 0, alertDeliveries: 0 })
const trendRange = ref('24h')
const timeseriesBuckets = ref([])
const slowNodes = ref([])
const chart = computed(() => {
  const buckets = timeseriesBuckets.value
  if (!buckets.length) return { bars: [] }
  const peak = Math.max(...buckets.map(b => Number(b.succeeded || 0) + Number(b.failed || 0)))
  const scale = 128 / Math.max(1, peak)
  const step = 660 / buckets.length
  const width = Math.min(40, step * 0.72)
  const bars = buckets.map((bucket, index) => {
    const succeeded = Number(bucket.succeeded || 0)
    const failed = Number(bucket.failed || 0)
    return {
      x: index * step + (step - width) / 2,
      okH: succeeded * scale,
      failH: failed * scale,
      succeeded,
      failed,
      label: String(bucket.ts || '')
    }
  })
  const format = new Intl.DateTimeFormat(locale.value, trendRange.value === '7d'
    ? { month: '2-digit', day: '2-digit' }
    : { hour: '2-digit', minute: '2-digit', hourCycle: 'h23' })
  const last = bars.length - 1
  const ticks = bars.filter((_, index) => index === 0 || index === Math.floor(last / 2) || index === last)
    .map(({ label }) => {
      const value = Date.parse(label)
      return Number.isFinite(value) ? format.format(value) : ''
    })
  return { bars, peak, ticks, width }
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
    // The server lays out dependency layers along the horizontal axis.
    dagNodes.value = (dag.nodes || []).map(node => ({
      ...node,
      sourcePosition: Position.Right,
      targetPosition: Position.Left
    }))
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
.observability-tabs {
  --el-tabs-header-height: 48px;
  padding: 0 var(--workbench-space-2) var(--workbench-space-2);
  background: var(--workbench-panel);
  border: 1px solid var(--workbench-border);
  border-radius: var(--workbench-radius);
}
.kpi-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: var(--workbench-space-2);
  margin-bottom: var(--workbench-space-2);
}
.kpi-label {
  font-size: var(--workbench-font-meta);
  color: var(--workbench-text-muted);
  margin-bottom: var(--workbench-space-1);
}
.kpi-val {
  font-size: clamp(20px, 2.2vw, 28px);
  font-weight: 650;
  line-height: 1.25;
  font-variant-numeric: tabular-nums;
  overflow-wrap: anywhere;
}
.kpi-total {
  color: var(--workbench-accent);
}
.kpi-failed {
  color: var(--el-color-danger);
}
.trend-toolbar,
.dag-edge-toolbar,
.log-controls,
.prom-toolbar,
.edge-actions,
.cap-tags {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--workbench-space-1);
}
.trend-toolbar,
.dag-edge-toolbar,
.log-controls,
.prom-toolbar {
  margin-bottom: var(--workbench-space-2);
}
.trend-toolbar {
  justify-content: space-between;
}
.trend-legend,
.trend-legend span {
  display: flex;
  align-items: center;
  gap: var(--workbench-space-1);
}
.trend-legend,
.svg-chart-wrap {
  font-size: var(--workbench-font-meta);
  color: var(--workbench-text-muted);
}
.trend-legend {
  gap: var(--workbench-space-2);
}
.trend-legend span::before {
  content: '';
  width: 10px;
  height: 10px;
  border-radius: 3px;
}
.legend-ok::before {
  background: var(--el-color-success);
}
.legend-fail::before {
  background: var(--el-color-danger);
}
.svg-chart-wrap {
  display: grid;
  grid-template-columns: auto minmax(0, 1fr);
  gap: var(--workbench-space-1);
  margin-bottom: var(--workbench-space-3);
  font-variant-numeric: tabular-nums;
}
.trend-scale,
.trend-axis {
  display: flex;
  justify-content: space-between;
}
.trend-scale {
  flex-direction: column;
  text-align: right;
}
.trend-axis {
  grid-column: 2;
}
.timeseries-svg {
  width: 100%;
  height: 160px;
  border-bottom: 1px solid var(--workbench-border);
}
.bar-track {
  fill: var(--workbench-panel-muted);
}
.timeseries-svg g:hover .bar-track {
  fill: var(--workbench-accent-soft);
}
.slow-nodes-heading,
.cap-title {
  margin: 0 0 var(--workbench-space-1);
  font-size: var(--workbench-font-body);
  font-weight: 650;
}
.dag-edge-toolbar .el-select {
  flex: 1 1 180px;
  min-width: 0;
}
.edge-arrow {
  color: var(--workbench-accent);
  font-weight: 650;
}
.edge-actions .el-button + .el-button,
.log-controls .el-button + .el-button {
  margin-left: 0;
}
.dag-container {
  height: clamp(280px, min(48vh, 80vw), 520px);
  overflow: hidden;
  border: 1px solid var(--workbench-border);
  border-radius: var(--workbench-radius);
  background: radial-gradient(var(--workbench-border) 1px, transparent 1px) 0 0 / 18px 18px;
}
.dag-container :deep(.vue-flow__node-default) {
  --vf-node-color: var(--workbench-accent);
  width: 180px;
  padding: 12px;
  background: var(--workbench-panel);
  color: var(--workbench-text);
  border-color: var(--workbench-accent);
  border-radius: var(--workbench-radius);
  overflow-wrap: anywhere;
  font-size: var(--workbench-font-body);
}
.dag-container :deep(.vue-flow__node-default:focus-visible) {
  outline: 2px solid var(--workbench-focus);
  outline-offset: 3px;
}
.dag-container :deep(.vue-flow__handle) {
  background: var(--workbench-accent);
  border-color: var(--workbench-panel);
}
.dag-container :deep(.vue-flow__edge-path) {
  stroke: var(--workbench-control-border);
  stroke-width: 1.5;
}
.dag-container :deep(.vue-flow__edge-textbg) {
  fill: var(--workbench-panel);
}
.dag-container :deep(.vue-flow__edge-text) {
  fill: var(--workbench-text);
}
.log-controls .el-input {
  flex: 1 1 260px;
  min-width: 0;
  max-width: 420px;
}
.prom-toolbar {
  justify-content: flex-end;
}
.log-console,
.prom-box {
  margin: 0;
  background: var(--workbench-nav);
  color: var(--workbench-nav-text);
  padding: var(--workbench-space-2);
  border-radius: var(--workbench-radius);
  min-height: 260px;
  max-height: 440px;
  overflow: auto;
  font: 13px/1.7 ui-monospace, SFMono-Regular, Menlo, monospace;
}
.cap-section + .cap-section {
  margin-top: var(--workbench-space-2);
}
.cap-tags .el-tag {
  height: auto;
  max-width: 100%;
  padding-block: 4px;
  line-height: 1.4;
  white-space: normal;
  overflow-wrap: anywhere;
}
@media (max-width: 900px) {
  .kpi-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: var(--workbench-space-1);
  }
}
@media (max-width: 640px) {
  .dag-edge-toolbar .el-select {
    flex-basis: 100%;
  }
  .edge-arrow {
    margin-inline: auto;
    transform: rotate(90deg);
  }
  .edge-actions {
    flex-basis: 100%;
  }
  .edge-actions .el-button {
    flex: 1;
  }
}
</style>

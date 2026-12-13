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
        <div class="kpi-val">{{ trends.successRate }}%</div>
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
      <el-tab-pane :label="t('observability.dagTab')" name="dag">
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
        <pre class="prom-box">{{ prometheusText }}</pre>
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
import { onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { VueFlow } from '@vue-flow/core'
import { observabilityApi } from '@/api/observability'
import { ecosystemApi } from '@/api/ecosystem'

const { t } = useI18n()
const activeTab = ref('dag')
const trends = reactive({ totalRuns: 0, succeededRuns: 0, failedRuns: 0, successRate: 100, alertDeliveries: 0 })
const dagNodes = ref([])
const dagEdges = ref([])
const prometheusText = ref('')
const capabilities = ref(null)
const runIdInput = ref('')
const logLines = ref([])
const sseStatus = ref('idle')
let eventSource = null

async function loadAll() {
  const [trResult, dagResult, promResult, capResult] = await Promise.allSettled([
    observabilityApi.getDashboardTrends(),
    observabilityApi.getScheduleDag(),
    observabilityApi.getPrometheusMetrics(),
    ecosystemApi.getCapabilities()
  ])
  if (trResult.status === 'fulfilled') {
    const trRes = trResult.value
    const tr = trRes?.data || trRes || {}
    trends.totalRuns = tr.totalRuns || 0
    trends.succeededRuns = tr.succeededRuns || 0
    trends.failedRuns = tr.failedRuns || 0
    trends.successRate = tr.successRate ?? 100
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

onMounted(loadAll)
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
  grid-template-columns: repeat(4, 1fr);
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
.dag-container {
  height: 420px;
  border: 1px solid var(--el-border-color);
  border-radius: 6px;
}
.log-controls {
  display: flex;
  gap: 8px;
  margin-bottom: 10px;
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
</style>

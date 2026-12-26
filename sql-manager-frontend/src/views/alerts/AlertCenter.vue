<template>
  <section class="alert-center-page" aria-labelledby="alerts-title">
    <div class="page-header workbench-heading">
      <div>
        <h1 id="alerts-title">{{ t('alerts.title') }}</h1>
        <p>{{ t('alerts.subtitle') }}</p>
      </div>
      <el-button :icon="Refresh" :loading="loading" @click="reloadAll">{{ t('alerts.refresh') }}</el-button>
    </div>

    <el-tabs v-model="activeTab" class="alert-tabs">
      <el-tab-pane :label="t('alerts.channelsTab')" name="channels">
        <div v-if="userStore.canOperate" class="toolbar">
          <el-button type="primary" :icon="Plus" @click="openChannelDialog()">
            {{ t('alerts.addChannel') }}
          </el-button>
        </div>
        <el-table v-table-scroll="t('alerts.channelsTab')" v-loading="loading" :data="channels">
          <el-table-column prop="name" :label="t('alerts.channelName')" min-width="160" show-overflow-tooltip />
          <el-table-column prop="channelType" :label="t('alerts.channelType')" width="130">
            <template #default="{ row }">
              <el-tag size="small" effect="plain">{{ channelTypeLabel(row.channelType) }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column :label="t('alerts.endpoint')" min-width="240" show-overflow-tooltip>
            <template #default="{ row }">
              {{ row.config?.webhookUrl || row.config?.to || '-' }}
            </template>
          </el-table-column>
          <el-table-column prop="enabled" :label="t('alerts.status')" width="90">
            <template #default="{ row }">
              <el-tag :type="row.enabled ? 'success' : 'info'" size="small">
                {{ row.enabled ? t('alerts.enabled') : t('alerts.disabled') }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column v-if="userStore.canOperate" :label="t('alerts.actions')" width="180">
            <template #default="{ row }">
              <el-button link type="primary" size="small" @click="handleTestChannel(row)">
                {{ t('alerts.testSend') }}
              </el-button>
              <el-button link type="danger" size="small" @click="handleDeleteChannel(row)">
                {{ t('alerts.delete') }}
              </el-button>
            </template>
          </el-table-column>
          <template #empty>
            <el-empty :description="t('alerts.emptyChannels')" :image-size="64" />
          </template>
        </el-table>
      </el-tab-pane>

      <el-tab-pane :label="t('alerts.rulesTab')" name="rules">
        <div v-if="userStore.canOperate" class="toolbar">
          <el-button type="primary" :icon="Plus" @click="openRuleDialog()">
            {{ t('alerts.addRule') }}
          </el-button>
        </div>
        <el-table v-table-scroll="t('alerts.rulesTab')" v-loading="loading" :data="rules">
          <el-table-column prop="name" :label="t('alerts.ruleName')" min-width="160" show-overflow-tooltip />
          <el-table-column prop="scopeType" :label="t('alerts.scope')" width="150">
            <template #default="{ row }">
              <el-tag size="small" effect="plain">{{ scopeTypeLabel(row.scopeType) }}</el-tag>
              <span v-if="row.scopeId" class="scope-id-hint"> ({{ row.scopeId }})</span>
            </template>
          </el-table-column>
          <el-table-column prop="eventType" :label="t('alerts.eventType')" width="160">
            <template #default="{ row }">{{ eventTypeLabel(row.eventType) }}</template>
          </el-table-column>
          <el-table-column :label="t('dfEvents.threshold')" min-width="170">
            <template #default="{ row }">{{ thresholdLabel(row) }}</template>
          </el-table-column>
          <el-table-column prop="cooldownSeconds" :label="t('alerts.cooldown')" width="110" />
          <el-table-column v-if="userStore.canOperate" :label="t('alerts.actions')" width="110">
            <template #default="{ row }">
              <el-button link type="danger" size="small" @click="handleDeleteRule(row)">
                {{ t('alerts.delete') }}
              </el-button>
            </template>
          </el-table-column>
          <template #empty>
            <el-empty :description="t('alerts.emptyRules')" :image-size="64" />
          </template>
        </el-table>
      </el-tab-pane>

      <el-tab-pane :label="t('alerts.deliveriesTab')" name="deliveries">
        <el-table v-table-scroll="t('alerts.deliveriesTab')" v-loading="loading" :data="deliveries">
          <el-table-column prop="eventType" :label="t('alerts.eventType')" width="150">
            <template #default="{ row }">{{ eventTypeLabel(row.eventType) }}</template>
          </el-table-column>
          <el-table-column prop="channelId" :label="t('alerts.channelId')" min-width="150" show-overflow-tooltip>
            <template #default="{ row }">{{ channelNameById(row.channelId) }}</template>
          </el-table-column>
          <el-table-column prop="status" :label="t('alerts.status')" width="195">
            <template #default="{ row }">
              <el-tag :type="row.status === 'SENT' ? 'success' : row.status === 'SUPPRESSED_COOLDOWN' ? 'warning' : 'danger'" size="small">
                {{ deliveryStatusLabel(row.status) }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="runId" :label="t('dfEvents.runId')" min-width="180" show-overflow-tooltip />
          <el-table-column prop="executionGeneration" :label="t('dfEvents.generation')" width="105" />
          <el-table-column prop="ruleId" :label="t('dfEvents.ruleId')" min-width="150" show-overflow-tooltip />
          <el-table-column prop="attempt" :label="t('dfEvents.attempt')" width="90" />
          <el-table-column prop="deliveryKey" :label="t('dfEvents.deliveryKey')" min-width="190" show-overflow-tooltip />
          <el-table-column prop="httpStatus" :label="t('alerts.httpStatus')" width="115" />
          <el-table-column prop="errorMessage" :label="t('alerts.detail')" min-width="200" show-overflow-tooltip />
          <el-table-column prop="deliveredAt" :label="t('alerts.time')" width="180">
            <template #default="{ row }">{{ formatTime(row.deliveredAt) }}</template>
          </el-table-column>
          <template #empty>
            <el-empty :description="t('alerts.emptyDeliveries')" :image-size="64" />
          </template>
        </el-table>
      </el-tab-pane>
    </el-tabs>

    <el-dialog class="workbench-form-dialog" v-model="channelDialogVisible" :title="t('alerts.addChannel')" width="520px">
      <el-form :model="channelForm" label-position="top" class="alert-form">
        <el-form-item :label="t('alerts.channelName')">
          <el-input v-model="channelForm.name" />
        </el-form-item>
        <el-form-item :label="t('alerts.channelType')">
          <el-select v-model="channelForm.channelType" style="width: 100%">
            <el-option v-for="ct in channelTypes" :key="ct" :label="channelTypeLabel(ct)" :value="ct" />
          </el-select>
        </el-form-item>
        <el-form-item :label="channelForm.channelType === 'EMAIL' ? t('alerts.recipientEmail') : t('alerts.endpoint')">
          <el-input v-model="channelForm.endpoint" :placeholder="channelForm.channelType === 'EMAIL' ? t('alerts.recipientPlaceholder') : t('alerts.endpointPlaceholder')" />
        </el-form-item>
        <div v-if="channelForm.channelType === 'EMAIL'" class="email-fields">
          <el-form-item :label="t('alerts.smtpHost')">
            <el-input v-model="channelForm.smtpHost" placeholder="smtp.example.com" data-testid="alert-smtp-host" />
          </el-form-item>
          <el-form-item :label="t('alerts.smtpPort')">
            <el-input-number v-model="channelForm.smtpPort" :min="1" :max="65535" data-testid="alert-smtp-port" />
          </el-form-item>
          <el-form-item :label="t('alerts.smtpFrom')">
            <el-input v-model="channelForm.from" placeholder="noreply@example.com" data-testid="alert-smtp-from" />
          </el-form-item>
          <el-form-item :label="t('alerts.smtpUser')">
            <el-input v-model="channelForm.smtpUser" placeholder="alerts@example.com" data-testid="alert-smtp-user" />
          </el-form-item>
          <el-form-item :label="t('alerts.smtpSecurity')">
            <el-checkbox v-model="channelForm.starttls" data-testid="alert-smtp-starttls">STARTTLS</el-checkbox>
            <el-checkbox v-model="channelForm.ssl" data-testid="alert-smtp-ssl">SSL/TLS</el-checkbox>
          </el-form-item>
        </div>
        <el-form-item :label="t('alerts.secretRef')">
          <el-input v-model="channelForm.secretRef" :placeholder="t('alerts.secretRefPlaceholder')" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="channelDialogVisible = false">{{ t('alerts.cancel') }}</el-button>
        <el-button type="primary" @click="submitChannel">{{ t('alerts.save') }}</el-button>
      </template>
    </el-dialog>

    <el-dialog class="workbench-form-dialog" v-model="ruleDialogVisible" :title="t('alerts.addRule')" width="520px">
      <el-form :model="ruleForm" label-position="top" class="alert-form">
        <el-form-item :label="t('alerts.ruleName')">
          <el-input v-model="ruleForm.name" />
        </el-form-item>
        <el-form-item :label="t('alerts.scope')">
          <el-select v-model="ruleForm.scopeType" style="width: 100%">
            <el-option :label="t('alerts.scopes.GLOBAL')" value="GLOBAL" />
            <el-option :label="t('alerts.scopes.FLOW')" value="FLOW" />
            <el-option :label="t('alerts.scopes.SCHEDULE')" value="SCHEDULE" />
          </el-select>
        </el-form-item>
        <el-form-item v-if="ruleForm.scopeType !== 'GLOBAL'" :label="t('alerts.scopeId')" required>
          <el-input v-model="ruleForm.scopeId" :maxlength="64" :placeholder="t('alerts.scopeIdPlaceholder')" />
        </el-form-item>
        <el-form-item :label="t('alerts.eventType')">
          <el-select v-model="ruleForm.eventType" style="width: 100%">
            <el-option v-for="et in eventTypes" :key="et" :label="eventTypeLabel(et)" :value="et" />
          </el-select>
        </el-form-item>
        <el-form-item v-if="metric" :label="metricLabel" required>
          <el-input v-model="thresholdText" inputmode="numeric" :aria-label="metricLabel"
                    aria-describedby="alert-threshold-hint" />
          <span id="alert-threshold-hint" class="threshold-hint">
            {{ metric === 'durationMs' ? t('dfEvents.slaRequired') : '' }} {{ t('dfEvents.thresholdHint') }}
          </span>
        </el-form-item>
        <el-form-item :label="t('alerts.channelsTab')">
          <el-select v-model="ruleForm.channelIds" multiple style="width: 100%">
            <el-option v-for="c in channels" :key="c.id" :label="c.name" :value="c.id" />
          </el-select>
        </el-form-item>
        <el-form-item :label="t('alerts.cooldown')">
          <el-input-number v-model="ruleForm.cooldownSeconds" :min="0" :max="86400" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="ruleDialogVisible = false">{{ t('alerts.cancel') }}</el-button>
        <el-button type="primary" @click="submitRule">{{ t('alerts.save') }}</el-button>
      </template>
    </el-dialog>
  </section>
</template>

<script setup>
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Plus, Refresh } from '@element-plus/icons-vue'
import { alertApi } from '@/api/observability'
import { useUserStore } from '@/stores/user'

const { t, te } = useI18n()
const userStore = useUserStore()
const loading = ref(false)
const activeTab = ref('channels')
const channels = ref([])
const rules = ref([])
const deliveries = ref([])
const channelTypes = ['DINGTALK', 'WECOM', 'FEISHU', 'EMAIL', 'WEBHOOK']
const eventTypes = ['RUN_FAILED', 'RUN_TIMEOUT', 'REJECT_THRESHOLD', 'WORKER_OFFLINE', 'SLA_BREACH']

const channelMap = computed(() => {
  const map = new Map()
  for (const c of channels.value) {
    if (c?.id) map.set(c.id, c.name || c.id)
  }
  return map
})

const channelDialogVisible = ref(false)
const channelForm = reactive({
  name: '',
  channelType: 'WEBHOOK',
  endpoint: '',
  smtpHost: '',
  smtpPort: 587,
  from: '',
  smtpUser: '',
  starttls: true,
  ssl: false,
  secretRef: ''
})

const ruleDialogVisible = ref(false)
const ruleForm = reactive({ name: '', scopeType: 'GLOBAL', scopeId: '', eventType: 'RUN_FAILED', channelIds: [], cooldownSeconds: 600 })

const thresholdText = ref('')
const metrics = { REJECT_THRESHOLD: 'rejectedRows', SLA_BREACH: 'durationMs' }
const metric = computed(() => metrics[ruleForm.eventType])
const metricLabel = computed(() => metric.value === 'rejectedRows' ? t('dfEvents.rejectedRows') : t('dfEvents.durationMs'))
watch(metric, key => {
  thresholdText.value = key === 'rejectedRows' ? '0' : ''
})

function thresholdLabel(rule) {
  const key = metrics[rule.eventType]
  if (key === 'durationMs' && rule.threshold == null) return t('dfEvents.missingSla')
  if (rule.thresholdValid === false) return t('dfEvents.unsupported')
  if (rule.threshold == null) return key === 'rejectedRows' ? t('dfEvents.rowsAbove', { value: 0 }) : '—'
  const value = rule.threshold[key]
  if (!key || Object.keys(rule.threshold).length !== 1 || !Number.isSafeInteger(value) || value < 0) {
    return t('dfEvents.unsupported')
  }
  return key === 'rejectedRows' ? t('dfEvents.rowsAbove', { value }) : t('dfEvents.durationAbove', { value })
}

function channelTypeLabel(ct) {
  const key = `alerts.channelTypes.${ct}`
  return te(key) ? t(key) : (ct || '—')
}

function scopeTypeLabel(scope) {
  const key = `alerts.scopes.${scope}`
  return te(key) ? t(key) : (scope || '—')
}

function eventTypeLabel(et) {
  const key = `alerts.events.${et}`
  return te(key) ? t(key) : (et || '—')
}

function deliveryStatusLabel(status) {
  if (status === 'SKIPPED_DISABLED') return t('dfEvents.skippedDisabled')
  const key = `alerts.deliveryStatuses.${status}`
  return te(key) ? t(key) : (status || '—')
}

function channelNameById(id) {
  return channelMap.value.get(id) || id || '-'
}

function formatTime(value) {
  if (!value) return '-'
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? String(value) : date.toLocaleString()
}

async function reloadAll() {
  loading.value = true
  try {
    const [chRes, ruleRes, dlvRes] = await Promise.all([
      alertApi.listChannels({ silent: true }),
      alertApi.listRules({ silent: true }),
      alertApi.listDeliveries(50, { silent: true })
    ])
    channels.value = Array.isArray(chRes) ? chRes : (chRes?.data || [])
    rules.value = Array.isArray(ruleRes) ? ruleRes : (ruleRes?.data || [])
    deliveries.value = Array.isArray(dlvRes) ? dlvRes : (dlvRes?.data || [])
  } catch (e) {
    ElMessage.error(e?.message || t('alerts.loadFailed'))
  } finally {
    loading.value = false
  }
}

function openChannelDialog() {
  channelForm.name = ''
  channelForm.channelType = 'WEBHOOK'
  channelForm.endpoint = ''
  channelForm.smtpHost = ''
  channelForm.smtpPort = 587
  channelForm.from = ''
  channelForm.smtpUser = ''
  channelForm.starttls = true
  channelForm.ssl = false
  channelForm.secretRef = ''
  channelDialogVisible.value = true
}

async function submitChannel() {
  try {
    const config = channelForm.channelType === 'EMAIL'
      ? {
          to: channelForm.endpoint,
          smtpHost: channelForm.smtpHost,
          smtpPort: channelForm.smtpPort,
          from: channelForm.from,
          smtpUser: channelForm.smtpUser,
          starttls: channelForm.starttls,
          ssl: channelForm.ssl
        }
      : { webhookUrl: channelForm.endpoint }
    await alertApi.saveChannel({
      name: channelForm.name,
      channelType: channelForm.channelType,
      config,
      secretRef: channelForm.secretRef,
      enabled: true
    }, { silent: true })
    channelDialogVisible.value = false
    ElMessage.success(t('alerts.saved'))
    await reloadAll()
  } catch (e) {
    ElMessage.error(e?.response?.data?.message || e?.message || t('common.operationFailed'))
  }
}

async function handleTestChannel(row) {
  try {
    const res = await alertApi.testChannel(row.id, undefined, { silent: true })
    const data = res?.data || res
    ElMessage.info(data?.status ? deliveryStatusLabel(data.status) : t('common.operationFailed'))
    await reloadAll()
  } catch (e) {
    ElMessage.error(e?.response?.data?.message || e?.message || t('common.operationFailed'))
  }
}

async function handleDeleteChannel(row) {
  try {
    await ElMessageBox.confirm(t('common.confirmDelete'), t('common.warning'), { type: 'warning' })
    await alertApi.deleteChannel(row.id, { silent: true })
    await reloadAll()
  } catch (e) {
    if (e !== 'cancel') {
      ElMessage.error(e?.response?.data?.message || e?.message || t('common.operationFailed'))
    }
  }
}

function openRuleDialog() {
  ruleForm.name = ''
  ruleForm.scopeType = 'GLOBAL'
  ruleForm.scopeId = ''
  ruleForm.eventType = 'RUN_FAILED'
  ruleForm.channelIds = []
  ruleForm.cooldownSeconds = 600
  ruleDialogVisible.value = true
}

async function submitRule() {
  try {
    const scopeId = ruleForm.scopeType === 'GLOBAL' ? null : ruleForm.scopeId?.trim()
    if (ruleForm.scopeType !== 'GLOBAL' && !scopeId) {
      ElMessage.error(t('dfEvents.scopeRequired'))
      return
    }
    const payload = { ...ruleForm, scopeId, enabled: true }
    if (metric.value) {
      const text = thresholdText.value.trim()
      if (metric.value === 'durationMs' && !text) {
        ElMessage.error(t('dfEvents.slaRequired'))
        return
      }
      const value = Number(text)
      if (!/^\d+$/.test(text) || !Number.isSafeInteger(value)) {
        ElMessage.error(t('dfEvents.invalidThreshold'))
        return
      }
      payload.threshold = { [metric.value]: value }
    }
    await alertApi.saveRule(payload, { silent: true })
    ruleDialogVisible.value = false
    ElMessage.success(t('alerts.saved'))
    await reloadAll()
  } catch (e) {
    ElMessage.error(e?.response?.data?.message || e?.message || t('common.operationFailed'))
  }
}

async function handleDeleteRule(row) {
  try {
    await ElMessageBox.confirm(t('common.confirmDelete'), t('common.warning'), { type: 'warning' })
    await alertApi.deleteRule(row.id, { silent: true })
    await reloadAll()
  } catch (e) {
    if (e !== 'cancel') {
      ElMessage.error(e?.response?.data?.message || e?.message || t('common.operationFailed'))
    }
  }
}

onMounted(reloadAll)
</script>

<style scoped>
.alert-tabs {
  --el-tabs-header-height: 48px;
  padding: 0 var(--workbench-space-2) var(--workbench-space-2);
  background: var(--workbench-panel);
  border: 1px solid var(--workbench-border);
  border-radius: var(--workbench-radius);
}
.toolbar {
  margin-bottom: var(--workbench-space-2);
}
.alert-form :deep(.el-form-item) {
  margin-bottom: var(--workbench-space-2);
}
.email-fields {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 184px), 1fr));
  column-gap: var(--workbench-space-2);
}
.email-fields > :last-child {
  grid-column: 1 / -1;
}
.threshold-hint {
  color: var(--el-text-color-regular);
  font-size: 12px;
  line-height: 1.5;
  margin-top: 4px;
}
.scope-id-hint {
  display: block;
  overflow-wrap: anywhere;
  font-size: var(--workbench-font-meta);
  color: var(--workbench-text-muted);
}
</style>

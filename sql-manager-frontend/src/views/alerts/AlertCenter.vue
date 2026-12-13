<template>
  <div class="alert-center-page">
    <div class="page-header">
      <div>
        <h2>{{ t('alerts.title') }}</h2>
        <p class="subtitle">{{ t('alerts.subtitle') }}</p>
      </div>
      <el-button type="primary" @click="reloadAll">{{ t('alerts.refresh') }}</el-button>
    </div>

    <el-tabs v-model="activeTab" type="border-card">
      <el-tab-pane :label="t('alerts.channelsTab')" name="channels">
        <div class="toolbar">
          <el-button type="primary" size="small" @click="openChannelDialog()">
            {{ t('alerts.addChannel') }}
          </el-button>
        </div>
        <el-table :data="channels" border size="small">
          <el-table-column prop="name" :label="t('alerts.channelName')" min-width="160" />
          <el-table-column prop="channelType" :label="t('alerts.channelType')" width="130" />
          <el-table-column :label="t('alerts.endpoint')" min-width="240">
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
          <el-table-column :label="t('alerts.actions')" width="180">
            <template #default="{ row }">
              <el-button link type="primary" size="small" @click="handleTestChannel(row)">
                {{ t('alerts.testSend') }}
              </el-button>
              <el-button link type="danger" size="small" @click="handleDeleteChannel(row)">
                {{ t('alerts.delete') }}
              </el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>

      <el-tab-pane :label="t('alerts.rulesTab')" name="rules">
        <div class="toolbar">
          <el-button type="primary" size="small" @click="openRuleDialog()">
            {{ t('alerts.addRule') }}
          </el-button>
        </div>
        <el-table :data="rules" border size="small">
          <el-table-column prop="name" :label="t('alerts.ruleName')" min-width="160" />
          <el-table-column prop="scopeType" :label="t('alerts.scope')" width="120" />
          <el-table-column prop="eventType" :label="t('alerts.eventType')" width="160" />
          <el-table-column prop="cooldownSeconds" :label="t('alerts.cooldown')" width="110" />
          <el-table-column :label="t('alerts.actions')" width="110">
            <template #default="{ row }">
              <el-button link type="danger" size="small" @click="handleDeleteRule(row)">
                {{ t('alerts.delete') }}
              </el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>

      <el-tab-pane :label="t('alerts.deliveriesTab')" name="deliveries">
        <el-table :data="deliveries" border size="small">
          <el-table-column prop="eventType" :label="t('alerts.eventType')" width="150" />
          <el-table-column prop="channelId" :label="t('alerts.channelId')" width="150" />
          <el-table-column prop="status" :label="t('alerts.status')" width="170">
            <template #default="{ row }">
              <el-tag :type="row.status === 'SENT' ? 'success' : row.status === 'SUPPRESSED_COOLDOWN' ? 'warning' : 'danger'" size="small">
                {{ row.status }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="httpStatus" label="HTTP" width="80" />
          <el-table-column prop="errorMessage" :label="t('alerts.detail')" min-width="200" />
          <el-table-column prop="deliveredAt" :label="t('alerts.time')" width="180" />
        </el-table>
      </el-tab-pane>
    </el-tabs>

    <el-dialog v-model="channelDialogVisible" :title="t('alerts.addChannel')" width="520px">
      <el-form :model="channelForm" label-width="110px" size="small">
        <el-form-item :label="t('alerts.channelName')">
          <el-input v-model="channelForm.name" />
        </el-form-item>
        <el-form-item :label="t('alerts.channelType')">
          <el-select v-model="channelForm.channelType" style="width: 100%">
            <el-option v-for="ct in channelTypes" :key="ct" :label="ct" :value="ct" />
          </el-select>
        </el-form-item>
        <el-form-item :label="t('alerts.endpoint')">
          <el-input v-model="channelForm.endpoint" placeholder="https://... or ops@example.com" />
        </el-form-item>
        <el-form-item label="Secret Ref">
          <el-input v-model="channelForm.secretRef" placeholder="optional secret key" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="channelDialogVisible = false">{{ t('alerts.cancel') }}</el-button>
        <el-button type="primary" @click="submitChannel">{{ t('alerts.save') }}</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="ruleDialogVisible" :title="t('alerts.addRule')" width="520px">
      <el-form :model="ruleForm" label-width="110px" size="small">
        <el-form-item :label="t('alerts.ruleName')">
          <el-input v-model="ruleForm.name" />
        </el-form-item>
        <el-form-item :label="t('alerts.scope')">
          <el-select v-model="ruleForm.scopeType" style="width: 100%">
            <el-option label="GLOBAL" value="GLOBAL" />
            <el-option label="FLOW" value="FLOW" />
            <el-option label="SCHEDULE" value="SCHEDULE" />
          </el-select>
        </el-form-item>
        <el-form-item :label="t('alerts.eventType')">
          <el-select v-model="ruleForm.eventType" style="width: 100%">
            <el-option v-for="et in eventTypes" :key="et" :label="et" :value="et" />
          </el-select>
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
  </div>
</template>

<script setup>
import { onMounted, reactive, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage, ElMessageBox } from 'element-plus'
import { alertApi } from '@/api/observability'

const { t } = useI18n()
const activeTab = ref('channels')
const channels = ref([])
const rules = ref([])
const deliveries = ref([])
const channelTypes = ['DINGTALK', 'WECOM', 'FEISHU', 'EMAIL', 'WEBHOOK']
const eventTypes = ['RUN_FAILED', 'RUN_TIMEOUT', 'REJECT_THRESHOLD', 'WORKER_OFFLINE', 'SLA_BREACH']

const channelDialogVisible = ref(false)
const channelForm = reactive({ name: '', channelType: 'WEBHOOK', endpoint: '', secretRef: '' })

const ruleDialogVisible = ref(false)
const ruleForm = reactive({ name: '', scopeType: 'GLOBAL', eventType: 'RUN_FAILED', channelIds: [], cooldownSeconds: 600 })

async function reloadAll() {
  try {
    const [chRes, ruleRes, dlvRes] = await Promise.all([
      alertApi.listChannels(),
      alertApi.listRules(),
      alertApi.listDeliveries(50)
    ])
    channels.value = chRes?.data || chRes || []
    rules.value = ruleRes?.data || ruleRes || []
    deliveries.value = dlvRes?.data || dlvRes || []
  } catch (e) {
    ElMessage.error(e?.message || 'Failed to load alert center')
  }
}

function openChannelDialog() {
  channelForm.name = ''
  channelForm.channelType = 'WEBHOOK'
  channelForm.endpoint = ''
  channelForm.secretRef = ''
  channelDialogVisible.value = true
}

async function submitChannel() {
  try {
    const config = channelForm.channelType === 'EMAIL'
      ? { to: channelForm.endpoint }
      : { webhookUrl: channelForm.endpoint }
    await alertApi.saveChannel({
      name: channelForm.name,
      channelType: channelForm.channelType,
      config,
      secretRef: channelForm.secretRef,
      enabled: true
    })
    channelDialogVisible.value = false
    ElMessage.success(t('alerts.saved'))
    await reloadAll()
  } catch (e) {
    ElMessage.error(e?.response?.data?.message || e?.message || t('common.operationFailed'))
  }
}

async function handleTestChannel(row) {
  try {
    const res = await alertApi.testChannel(row.id)
    const data = res?.data || res
    ElMessage.info(`${data?.status || 'DONE'}`)
    await reloadAll()
  } catch (e) {
    ElMessage.error(e?.response?.data?.message || e?.message || t('common.operationFailed'))
  }
}

async function handleDeleteChannel(row) {
  try {
    await ElMessageBox.confirm(t('common.confirmDelete'), t('common.warning'), { type: 'warning' })
    await alertApi.deleteChannel(row.id)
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
  ruleForm.eventType = 'RUN_FAILED'
  ruleForm.channelIds = []
  ruleForm.cooldownSeconds = 600
  ruleDialogVisible.value = true
}

async function submitRule() {
  try {
    await alertApi.saveRule({ ...ruleForm, enabled: true })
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
    await alertApi.deleteRule(row.id)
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
.alert-center-page {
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
.toolbar {
  margin-bottom: 12px;
}
</style>

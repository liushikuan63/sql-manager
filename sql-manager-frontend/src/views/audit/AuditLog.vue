<!--
  AuditLog.vue - 审计日志与不可变安全事件哈希链双视图
-->
<template>
  <div class="audit-log">
    <el-tabs v-model="activeTab" @tab-change="onTabChange">
      <el-tab-pane :label="t('audit.tabs.operations')" name="operations">
        <el-card shadow="never" class="search-card">
          <el-row :gutter="16" align="middle">
            <el-col :span="5">
              <el-input v-model="searchParams.action" :placeholder="t('audit.actionType')" clearable @clear="loadData" />
            </el-col>
            <el-col :span="5">
              <el-input v-model="searchParams.userId" :placeholder="t('audit.userIdPlaceholder')" clearable @clear="loadData" @input="onUserIdInput" />
            </el-col>
            <el-col :span="4">
              <el-button type="primary" @click="handleSearch"><el-icon><Search /></el-icon> {{ t('common.search') }}</el-button>
            </el-col>
          </el-row>
        </el-card>

        <el-card shadow="never" style="margin-top: 12px">
          <el-table :data="tableData" v-loading="loading" stripe>
            <el-table-column prop="id" label="ID" width="80" />
            <el-table-column prop="userId" :label="t('audit.userId')" width="80" />
            <el-table-column prop="action" :label="t('audit.actionType')" width="150" />
            <el-table-column prop="target" :label="t('audit.target')" min-width="150" show-overflow-tooltip />
            <el-table-column prop="detail" :label="t('audit.detail')" min-width="200" show-overflow-tooltip />
            <el-table-column prop="ipAddress" :label="t('audit.ip')" width="130" />
            <el-table-column prop="createTime" :label="t('audit.time')" width="180" />
            <template #empty>
              <el-empty v-if="!loadError" :description="t('audit.empty')" :image-size="72" />
            </template>
          </el-table>
          <el-pagination
            v-if="total > 0"
            v-model:current-page="searchParams.page"
            v-model:page-size="searchParams.size"
            :total="total"
            :page-sizes="[10, 20, 50]"
            layout="total, sizes, prev, pager, next"
            style="margin-top: 16px; justify-content: flex-end"
            @size-change="loadData"
            @current-change="loadData"
          />
          <el-alert
            v-if="loadError"
            type="error"
            show-icon
            :closable="false"
            :title="t('audit.loadFailed')"
            :description="loadError"
            style="margin-top: 12px"
          >
            <template #default>
              <el-button size="small" type="danger" plain @click="loadData">{{ t('common.reload') }}</el-button>
            </template>
          </el-alert>
        </el-card>
      </el-tab-pane>

      <el-tab-pane :label="t('audit.tabs.events')" name="events">
        <el-card shadow="never">
          <div class="chain-toolbar">
            <el-button size="small" @click="loadEvents">{{ t('common.refresh') }}</el-button>
            <el-button
              type="primary"
              size="small"
              :loading="verifying"
              data-testid="verify-audit-chain"
              @click="handleVerifyChain"
            >
              {{ t('audit.verifyChain') }}
            </el-button>
          </div>

          <el-alert
            v-if="verifyResult"
            :type="verifyResult.valid ? 'success' : 'error'"
            :title="verifyResult.valid ? t('audit.chainValid', { count: verifyResult.checkedCount || 0 }) : t('audit.chainBroken')"
            :description="verifyResult.error || (verifyResult.brokenSequenceNo ? `seq=${verifyResult.brokenSequenceNo}` : '')"
            show-icon
            :closable="false"
            data-testid="audit-verify-banner"
            style="margin-bottom: 12px"
          />

          <el-table :data="eventsData" v-loading="eventsLoading" stripe size="small">
            <el-table-column prop="sequence_no" label="Seq" width="80" />
            <el-table-column prop="action" :label="t('audit.actionType')" width="160" />
            <el-table-column prop="target_type" :label="t('audit.target')" width="130" />
            <el-table-column prop="target_id" label="Target ID" min-width="130" show-overflow-tooltip />
            <el-table-column prop="prev_hash" label="Prev Hash" min-width="150" show-overflow-tooltip />
            <el-table-column prop="event_hash" label="Event Hash" min-width="150" show-overflow-tooltip />
            <el-table-column prop="occurred_at" :label="t('audit.time')" width="180" />
          </el-table>

          <el-pagination
            v-if="eventsTotal > 0"
            v-model:current-page="eventParams.page"
            v-model:page-size="eventParams.size"
            :total="eventsTotal"
            :page-sizes="[20, 50, 100]"
            layout="total, sizes, prev, pager, next"
            style="margin-top: 16px; justify-content: flex-end"
            @size-change="loadEvents"
            @current-change="loadEvents"
          />
        </el-card>
      </el-tab-pane>
    </el-tabs>
  </div>
</template>

<script setup>
import { ref, reactive, onMounted } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { getAuditLogList, getAuditEvents, verifyAuditEventChain } from '@/api/auditLog'

const { t } = useI18n()
const activeTab = ref('operations')
const loading = ref(false)
const loadError = ref('')
const tableData = ref([])
const total = ref(0)
const searchParams = reactive({ action: '', userId: '', page: 1, size: 10 })

const eventsLoading = ref(false)
const verifying = ref(false)
const eventsData = ref([])
const eventsTotal = ref(0)
const verifyResult = ref(null)
const eventParams = reactive({ page: 1, size: 20 })

function onUserIdInput() {
  searchParams.userId = String(searchParams.userId).replace(/\D/g, '')
}

function handleSearch() {
  searchParams.page = 1
  loadData()
}

async function loadData() {
  loading.value = true
  loadError.value = ''
  try {
    const params = { ...searchParams }
    if (params.userId) params.userId = Number(params.userId)
    else delete params.userId
    const res = await getAuditLogList(params, { silent: true })
    tableData.value = res.records || []
    total.value = res.total || 0
  } catch (err) {
    tableData.value = []
    total.value = 0
    loadError.value = err?.message || t('common.unknownError')
  } finally {
    loading.value = false
  }
}

async function loadEvents() {
  eventsLoading.value = true
  try {
    const res = await getAuditEvents(eventParams, { silent: true })
    eventsData.value = (res.records || []).map((row) => ({
      sequence_no: row.sequence_no ?? row.SEQUENCE_NO,
      action: row.action ?? row.ACTION,
      target_type: row.target_type ?? row.TARGET_TYPE,
      target_id: row.target_id ?? row.TARGET_ID,
      prev_hash: row.prev_hash ?? row.PREV_HASH,
      event_hash: row.event_hash ?? row.EVENT_HASH,
      occurred_at: row.occurred_at ?? row.OCCURRED_AT
    }))
    eventsTotal.value = res.total || 0
  } catch (err) {
    eventsData.value = []
    eventsTotal.value = 0
    ElMessage.error(err?.message || t('common.unknownError'))
  } finally {
    eventsLoading.value = false
  }
}

async function handleVerifyChain() {
  verifying.value = true
  try {
    verifyResult.value = await verifyAuditEventChain()
  } catch (err) {
    verifyResult.value = { valid: false, error: err?.message || t('common.unknownError') }
  } finally {
    verifying.value = false
  }
}

function onTabChange(tab) {
  if (tab === 'events' && eventsData.value.length === 0) {
    loadEvents()
  }
}

onMounted(() => { loadData() })
</script>

<style scoped>
.audit-log { display: flex; flex-direction: column; gap: 16px; }
.search-card :deep(.el-card__body) { padding-bottom: 0; }
.chain-toolbar { display: flex; gap: 8px; margin-bottom: 12px; }
</style>

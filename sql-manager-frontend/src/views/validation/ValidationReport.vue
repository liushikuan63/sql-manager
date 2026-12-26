<!--
  ValidationReport.vue - 数据校验报告
  展示校验结论、差异统计、不一致明细
-->
<template>
  <section class="validation-report" aria-labelledby="validation-title">
    <header class="workbench-heading">
      <h1 id="validation-title">{{ standaloneEntry ? t('nav.validation') : t('validation.title') }}</h1>
      <div v-if="!standaloneEntry" class="report-controls">
        <el-button v-if="canOperate" :type="taskId ? 'default' : 'primary'" data-testid="open-standalone-validation" @click="standaloneDialog = true">
          {{ t('validation.standalone.title') }}
        </el-button>
        <el-button v-if="taskId || selectedReportId" :loading="loading || historyLoading" @click="refreshReport">{{ t('common.refresh') }}</el-button>
        <el-button @click="$router.back()">{{ t('common.back') }}</el-button>
      </div>
    </header>
    <el-card v-if="standaloneEntry" shadow="never">
      <StandaloneValidation />
    </el-card>
    <el-card v-else shadow="never">
      <div v-if="taskId && canOperate" class="validation-actions">
        <el-select v-model="checkType" :disabled="submitting" :aria-label="t('validation.checkType')">
          <el-option :value="1" :label="t('validation.rowCount')" />
          <el-option :value="2" :label="t('validation.primaryKeySet')" />
          <el-option :value="3" :label="t('validation.leadingPkSample')" />
        </el-select>
        <label v-if="checkType === 3" class="sample-input">
          {{ t('validation.sampleSize') }}
          <el-input-number v-model="sampleSize" :min="1" :max="1000" :step="100" :disabled="submitting" />
        </label>
        <el-button type="primary" :loading="submitting" :disabled="isActive || !validSampleSize || repairBusy || repairProtected || repairLoading || repairLoadFailed" @click="startJob">{{ t('validation.startJob') }}</el-button>
        <el-button v-if="isActive" type="warning" :loading="cancelling"
          :disabled="cancelling || report.status === 'CANCELLING'" @click="cancelJob">{{ t('validation.cancelJob') }}</el-button>
        <p class="strategy-note">{{ selectedStrategyHint }}</p>
      </div>

      <div v-if="taskId" class="report-history">
        <label>{{ t('validation.history') }}</label>
        <el-select v-model="selectedReportId" :loading="historyLoading" @change="selectReport"
          :aria-label="t('validation.history')" class="history-select">
          <el-option v-for="entry in reportOptions" :key="reportId(entry)" :value="reportId(entry)"
            :label="historyLabel(entry)" />
        </el-select>
        <el-pagination v-if="historyTotal > historySize" v-model:current-page="historyPage"
          :pager-count="isMobile ? 5 : 7"
          :page-size="historySize" :total="historyTotal" layout="prev, pager, next" @current-change="loadHistory" />
      </div>

      <el-alert v-if="historyFailed" :title="t('validation.historyLoadFailed')" type="warning" show-icon :closable="false" />
      <el-alert v-if="reportFailed" :title="t('validation.reportLoadFailed')" type="warning" show-icon :closable="false" />
      <el-empty v-if="!report && !loading && !historyLoading && !historyFailed && !reportFailed" :description="t('validation.empty')" />

      <div v-else-if="report">
        <!-- 校验结论 -->
        <el-result
          :icon="resultIcon"
          :title="resultTitle"
          :sub-title="hasComparisonResult
            ? t('validation.summary', { count: comparisonCount(report.diffCount), duration: report.durationMs ?? t('validation.undetermined') })
            : (isActive ? t('validation.jobPendingHint') : t('validation.executionFailedHint'))"
        />

        <!-- 差异统计 -->
        <el-descriptions :column="isMobile ? 1 : 3" border style="margin-top: 20px">
          <el-descriptions-item :label="t('validation.checkType')">{{ checkTypeLabel }}</el-descriptions-item>
          <el-descriptions-item :label="t('validation.sourceCount')">{{ comparisonCount(report.srcCount) }}</el-descriptions-item>
          <el-descriptions-item :label="t('validation.targetCount')">{{ comparisonCount(report.destCount) }}</el-descriptions-item>
          <el-descriptions-item :label="t('validation.diffCount')">{{ comparisonCount(report.diffCount) }}</el-descriptions-item>
          <el-descriptions-item :label="t('validation.duration')">{{ report.durationMs == null ? t('validation.undetermined') : `${report.durationMs} ms` }}</el-descriptions-item>
          <el-descriptions-item :label="t('validation.time')">{{ report.createTime }}</el-descriptions-item>
        </el-descriptions>

        <section class="scope-section">
          <h2>{{ t('validation.scope') }}</h2>
          <el-alert v-if="isLegacyScope" :title="t('validation.legacyScopeHint')" type="warning" show-icon :closable="false" />
          <el-descriptions v-else :column="1" border>
            <el-descriptions-item :label="t('validation.sourceScope')">{{ qualifiedObject(report.scope?.source) }}</el-descriptions-item>
            <el-descriptions-item :label="t('validation.sourceFilter')">{{ report.scope?.source?.whereCondition || t('validation.noFilter') }}</el-descriptions-item>
            <el-descriptions-item :label="t('validation.timeWindow')">{{ sourceTimeWindow }}</el-descriptions-item>
            <el-descriptions-item :label="t('validation.targetScope')">{{ qualifiedObject(report.scope?.target) }}</el-descriptions-item>
          </el-descriptions>
          <el-alert v-if="report.scope?.target?.mode === 'FULL_TARGET_TABLE'" :title="t('validation.fullTargetHint')"
            type="warning" show-icon :closable="false" />
          <el-alert v-if="report.scope?.consistency === 'LIVE_READS_NO_SHARED_SNAPSHOT'" :title="t('validation.liveReadsHint')"
            type="info" show-icon :closable="false" />
          <p v-if="report.coverage?.strategy === 'PRIMARY_KEY_SET'">{{ t('validation.primaryKeySetHint') }}</p>
          <p v-if="report.coverage?.strategy === 'LEADING_PK_SAMPLE'">
            {{ t('validation.leadingSampleCoverage', { requested: report.coverage.sampleSize ?? t('validation.undetermined'), actual: report.coverage.sampledRows ?? t('validation.undetermined') }) }}
            {{ t('validation.leadingSampleHint') }}
          </p>
          <el-alert v-if="report.coverage?.detailsTruncated" :title="t('validation.detailsTruncated', { limit: report.coverage.detailLimit })"
            type="warning" show-icon :closable="false" />
        </section>

        <!-- 差异明细 -->
        <div v-if="hasComparisonResult && report.result === 2 && detailState.rows.length > 0" style="margin-top: 20px">
          <h2>{{ t('validation.diffDetails') }}</h2>
          <el-table v-table-scroll="t('validation.diffDetails')" :data="detailState.rows" stripe>
            <el-table-column prop="pkValue" :label="t('validation.primaryKey')" />
            <el-table-column :label="t('validation.diffType')">
              <template #default="{ row }">{{ diffTypeLabel(row.diffType) }}</template>
            </el-table-column>
            <el-table-column prop="column" :label="t('validation.column')" />
            <el-table-column prop="srcValue" :label="t('validation.sourceValue')" />
            <el-table-column prop="destValue" :label="t('validation.targetValue')" />
          </el-table>
        </div>

        <el-alert v-if="hasComparisonResult && report.result === 2 && detailState.error" :title="t('validation.detailsUnavailable')"
          type="warning" show-icon :closable="false" style="margin-top: 20px" />

        <section v-if="taskId && canOperate && hasComparisonResult && report.result === 2" class="repair-section">
          <h2>{{ t('validation.repair') }}</h2>
          <el-alert :title="t(isLegacyScope ? 'validation.repairFlow.legacyHint' : 'validation.repairFlow.boundary')"
            type="info" show-icon :closable="false" />
          <el-alert v-if="repairLoadFailed" :title="t('validation.repairFlow.loadFailed')" type="warning" show-icon :closable="false" />
          <div v-if="repair" class="repair-evidence" aria-live="polite">
            <p>{{ t('validation.repairFlow.record', { id: repair.id }) }}</p>
            <el-tag :type="repair.status === 'SUCCEEDED' ? 'success' : repairProtected ? 'danger' : 'info'">{{ repairStatusLabel(repair.status) }}</el-tag>
            <p>{{ t('validation.repairFlow.targetState', { state: repairTargetLabel(repair.targetState) }) }}</p>
            <el-alert v-if="repairProtected" :title="t('validation.repairFlow.outcomeUnknown')" type="warning" show-icon :closable="false" />
            <el-alert v-if="repair.result?.errorKey" :title="t(repair.result.errorKey)" type="warning" show-icon :closable="false" />
            <p v-if="repair.status === 'SUCCEEDED' && repair.result?.verification === 'MATCH'">{{ t('validation.repairFlow.verified', { rows: repair.result.verifiedRows, columns: repair.result.verifiedColumns }) }}</p>
            <p v-if="repair.status === 'SUCCEEDED'">{{ t('validation.repairFlow.originalReport') }}</p>
            <el-button :disabled="repairLoading || repairBusy" @click="openRepair">{{ t('validation.repairFlow.review') }}</el-button>
          </div>
          <el-button type="primary" :loading="repairBusy" :disabled="!canPreviewRepair" @click="previewRepair">{{ t('validation.repairFlow.preview') }}</el-button>
        </section>

        <!-- 操作按钮 -->
        <div style="margin-top: 20px; text-align: center">
          <el-button @click="$router.back()">{{ t('common.back') }}</el-button>
        </div>
      </div>
    </el-card>

    <el-dialog v-model="repairDialog" class="workbench-form-dialog" :title="t('validation.repairFlow.previewTitle')" width="min(1000px, 95vw)"
      :close-on-click-modal="!repairBusy" :close-on-press-escape="!repairBusy" :show-close="!repairBusy" @closed="closeRepair">
      <div v-if="repair" class="repair-preview">
        <p class="repair-summary">{{ t('validation.repairFlow.previewSummary', { source: repair.sourceRows, target: repair.targetRows, changes: repair.changes?.length ?? 0 }) }}</p>
        <p>{{ t('validation.repairFlow.record', { id: repair.id }) }} · {{ repairStatusLabel(repair.status) }}</p>
        <el-alert :title="t('validation.repairFlow.boundary')" type="info" show-icon :closable="false" />
        <el-alert v-if="repairProtected" :title="t('validation.repairFlow.outcomeUnknown')" type="warning" show-icon :closable="false" />
        <el-alert v-if="repair.result?.errorKey" :title="t(repair.result.errorKey)" type="warning" show-icon :closable="false" />
        <template v-if="isMobile && repair.changes?.length">
          <dl v-for="change in repair.changes" :key="change.key" class="repair-change">
            <dt>{{ t('validation.primaryKey') }}</dt>
            <dd>{{ change.key }}</dd>
            <dt>{{ t('validation.diffType') }}</dt>
            <dd>{{ repairOperationLabel(change.operation) }}</dd>
            <dt>{{ t('validation.targetValue') }}</dt>
            <dd><pre>{{ formatRepairRow(change.before) }}</pre></dd>
            <dt>{{ t('validation.sourceValue') }}</dt>
            <dd><pre>{{ formatRepairRow(change.after) }}</pre></dd>
          </dl>
        </template>
        <el-table v-else v-table-scroll="t('validation.repairTitle')" :data="repair.changes || []" max-height="400" stripe class="repair-table">
          <el-table-column prop="key" :label="t('validation.primaryKey')" width="160" />
          <el-table-column :label="t('validation.diffType')" width="120"><template #default="{ row }">{{ repairOperationLabel(row.operation) }}</template></el-table-column>
          <el-table-column :label="t('validation.targetValue')"><template #default="{ row }"><pre>{{ formatRepairRow(row.before) }}</pre></template></el-table-column>
          <el-table-column :label="t('validation.sourceValue')"><template #default="{ row }"><pre>{{ formatRepairRow(row.after) }}</pre></template></el-table-column>
        </el-table>
        <el-checkbox v-if="repair.status === 'PREVIEWED'" v-model="repairConfirmed" class="repair-authorization" :disabled="repairBusy">
          {{ t('validation.repairFlow.confirm') }}
        </el-checkbox>
        <p v-if="repair.status === 'SUCCEEDED'">{{ t('validation.repairFlow.originalReport') }}</p>
      </div>
      <template #footer>
        <div class="repair-footer">
          <p v-if="repairLoadFailed" role="alert">{{ t('validation.repairFlow.loadFailed') }}</p>
          <p v-else-if="repair?.status === 'PREVIEWED' && !repairConfirmed && !repairBusy" role="status">
            {{ t('validation.repairFlow.confirmationRequired') }}
          </p>
          <el-button :disabled="repairBusy" @click="repairDialog = false">{{ t('common.close') }}</el-button>
          <el-button v-if="repair?.status === 'PREVIEWED'" type="danger" :loading="repairBusy"
            :disabled="!repairConfirmed || !canOperate || repairLoading || repairLoadFailed" @click="applyRepair">{{ t('validation.repairFlow.apply') }}</el-button>
        </div>
      </template>
    </el-dialog>

    <el-dialog v-if="canOperate && !standaloneEntry" v-model="standaloneDialog" class="workbench-form-dialog"
      :title="t('validation.standalone.title')" width="680px" data-testid="standalone-validation-panel">
      <StandaloneValidation :key="taskId" />
      <template #footer>
        <el-button @click="standaloneDialog = false">{{ t('common.close') }}</el-button>
      </template>
    </el-dialog>
  </section>
</template>

<script setup>
/**
 * 数据校验报告页
 * 新报告只有 SUCCEEDED + result 1/2 表示完成比较；排队、取消及未知状态不推断一致性。
 * 报告按 ID 固定选择，分页历史和后台查询不得用“最新报告”覆盖用户选中的历史结果。
 * 修复使用服务端持久化的 typed manifest 和固定 UUID，晚到响应必须仍属于当前身份、任务和报告。
 */
import { ref, computed, inject, onMounted, onBeforeUnmount, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import StandaloneValidation from './StandaloneValidation.vue'
import { useRoute } from 'vue-router'
import { getValidationReports, getValidationReportById, startValidation, cancelValidationReport,
  previewValidationRepair, applyValidationRepair, getValidationRepairs, getValidationRepair } from '@/api/validation'
import { useUserStore } from '@/stores/user'
import { usePolling } from '@/composables/usePolling'

const isMobile = inject('isMobile', false)
const route = useRoute()
const { t } = useI18n()
const taskId = computed(() => route.params.taskId)
const userStore = useUserStore()
const canOperate = computed(() => userStore.canOperate === true)

const loading = ref(false)
const report = ref(null)
const selectedReportId = ref(null)
const history = ref([])
const historyPage = ref(1)
const historySize = 20
const historyTotal = ref(0)
const historyLoading = ref(false)
const historyFailed = ref(false)
const reportFailed = ref(false)
const checkType = ref(1)
const sampleSize = ref(100)
const submitting = ref(false)
const cancelling = ref(false)
let disposed = false
let historyGeneration = 0
let detailGeneration = 0
let detailInFlight = null
let detailAgain = false
let runningDetailGeneration = 0
const repair = ref(null)
const repairDialog = ref(false)
const repairConfirmed = ref(false)
const repairBusy = ref(false)
const repairLoading = ref(false)
const repairLoadFailed = ref(false)
const standaloneEntry = computed(() => !taskId.value && !selectedReportId.value && canOperate.value)
const standaloneDialog = ref(false)
watch([taskId, standaloneEntry, canOperate, () => userStore.sessionRevision], () => {
  standaloneDialog.value = false
})
let repairGeneration = 0
const unprotectedRepairStates = new Set(['PREVIEWED', 'SUCCEEDED', 'FAILED', 'INVALIDATED'])
const repairProtected = computed(() => repair.value != null && !unprotectedRepairStates.has(repair.value.status))
const canPreviewRepair = computed(() => !!taskId.value && canOperate.value && hasComparisonResult.value && report.value?.result === 2
  && !isLegacyScope.value && !repairBusy.value && !repairLoading.value && !repairLoadFailed.value && !repairProtected.value)

function repairStatusLabel(value) {
  const keys = { PREVIEWED: 'validation.repairFlow.status.previewed', APPLYING: 'validation.repairFlow.status.applying',
    COMMITTING: 'validation.repairFlow.status.committing', VERIFYING: 'validation.repairFlow.status.verifying',
    SUCCEEDED: 'validation.repairFlow.status.succeeded', FAILED: 'validation.repairFlow.status.failed',
    INVALIDATED: 'validation.repairFlow.status.invalidated', UNKNOWN: 'validation.repairFlow.status.unknown' }
  return keys[value] ? t(keys[value]) : t('validation.resultUnknown')
}

function repairTargetLabel(value) {
  const keys = { UNTOUCHED: 'validation.repairFlow.target.untouched', UNCONFIRMED: 'validation.repairFlow.target.unconfirmed',
    COMMITTED: 'validation.repairFlow.target.committed', ROLLED_BACK: 'validation.repairFlow.target.rolledBack', UNKNOWN: 'validation.repairFlow.target.unknown' }
  return keys[value] ? t(keys[value]) : t('validation.resultUnknown')
}

function repairOperationLabel(value) {
  const keys = { INSERT: 'validation.repairFlow.insert', UPDATE: 'validation.repairFlow.update', DELETE: 'validation.repairFlow.delete' }
  return keys[value] ? t(keys[value]) : value
}

function formatRepairRow(values) {
  if (!values) return t('validation.repairFlow.absent')
  return values.map((cell, index) => `${repair.value?.columns?.[index]?.name || index} (${cell.type}) = ${cell.value === null ? 'NULL' : JSON.stringify(cell.value)}`).join('\n')
}

function repairRequestScope() {
  const generation = ++repairGeneration
  const selected = selectedReportId.value
  const task = taskId.value
  const session = userStore.sessionRevision
  const token = userStore.token
  return () => !disposed && generation === repairGeneration && selected === selectedReportId.value
    && task === taskId.value && canOperate.value && session === userStore.sessionRevision && token === userStore.token
}

function repairMatches(value) {
  return value && String(value.taskId) === String(taskId.value) && String(value.reportId) === String(selectedReportId.value)
}

async function loadRepairs() {
  if (!taskId.value || !canOperate.value || selectedReportId.value == null || disposed) return
  const current = repairRequestScope()
  repairLoading.value = true
  try {
    const values = await getValidationRepairs(selectedReportId.value, { silent: true })
    if (!current()) return
    if (!Array.isArray(values) || values.some(value => !repairMatches(value))) throw new Error('Repair response scope mismatch')
    repair.value = values.find(value => !unprotectedRepairStates.has(value.status)) || values[0] || null
    repairLoadFailed.value = false
  } catch {
    if (current()) repairLoadFailed.value = true
  } finally {
    if (current()) repairLoading.value = false
  }
}

function openRepair() {
  if (!canOperate.value || !repairMatches(repair.value) || repairBusy.value) return
  repairConfirmed.value = false
  repairDialog.value = true
}

function closeRepair() {
  repairConfirmed.value = false
}

async function previewRepair() {
  if (!canPreviewRepair.value || disposed) return
  const current = repairRequestScope()
  repairBusy.value = true
  try {
    const value = await previewValidationRepair(selectedReportId.value)
    if (!current()) return
    if (!repairMatches(value)) throw new Error('Repair response scope mismatch')
    repair.value = value
    repairConfirmed.value = false
    repairDialog.value = true
  } catch {
    // Request errors are localized by the interceptor. A later refresh recovers durable state.
    if (current()) repairLoadFailed.value = true
  } finally {
    if (current()) repairBusy.value = false
  }
}

async function applyRepair() {
  if (!canOperate.value || disposed || !repairDialog.value || !repairConfirmed.value || repairBusy.value
    || repairLoading.value || repairLoadFailed.value || !repairMatches(repair.value) || repair.value.status !== 'PREVIEWED') return
  const id = repair.value.id
  const current = repairRequestScope()
  repairBusy.value = true
  repairConfirmed.value = false
  try {
    const value = await applyValidationRepair(id, true)
    if (!current()) return
    if (!repairMatches(value) || value.id !== id) throw new Error('Repair response scope mismatch')
    repair.value = value
  } catch {
    if (!current()) return
    try {
      const saved = await getValidationRepair(id, { silent: true })
      if (current() && repairMatches(saved) && saved.id === id) repair.value = saved
      else if (current()) repairLoadFailed.value = true
    } catch {
      if (current()) repairLoadFailed.value = true
    }
  } finally {
    if (current()) repairBusy.value = false
  }
}

function resetRepair() {
  repairGeneration++
  repair.value = null
  repairDialog.value = false
  repairConfirmed.value = false
  repairBusy.value = false
  repairLoading.value = false
  repairLoadFailed.value = false
}

const activeStatuses = new Set(['QUEUED', 'RUNNING', 'CANCELLING'])
const failureStatuses = new Set(['FAILED', 'UNSUPPORTED', 'REJECTED', 'CANCELLED', 'INTERRUPTED'])
const statusKeys = {
  QUEUED: 'validation.jobStatus.queued', RUNNING: 'validation.jobStatus.running',
  CANCELLING: 'validation.jobStatus.cancelling', SUCCEEDED: 'validation.jobStatus.succeeded',
  FAILED: 'validation.jobStatus.failed', UNSUPPORTED: 'validation.jobStatus.unsupported',
  REJECTED: 'validation.jobStatus.rejected', CANCELLED: 'validation.jobStatus.cancelled',
  INTERRUPTED: 'validation.jobStatus.interrupted'
}

function reportId(value) {
  return value?.reportId ?? value?.id ?? value?.jobId ?? null
}

// A report can be linked by ID alone. Task-scoped links must also match the task
// before the page exposes cancellation or repair actions.
function matchesReport(value, id) {
  const actual = reportId(value)
  return actual != null && String(actual) === String(id)
    && (!taskId.value || String(value.taskId) === String(taskId.value))
}

function displayReport(value, id) {
  reportFailed.value = !matchesReport(value, id)
  report.value = reportFailed.value ? null : value
}

function effectiveStatus(value) {
  if (typeof value?.status === 'string' && value.status.trim()) return value.status
  // Explicit compatibility for responses from before the job envelope existed.
  if (value?.result === 1 || value?.result === 2) return 'SUCCEEDED'
  if (value?.result === 3) return 'FAILED'
  return 'UNKNOWN'
}

const status = computed(() => effectiveStatus(report.value))
const isActive = computed(() => activeStatuses.has(status.value))
const validSampleSize = computed(() => checkType.value !== 3
  || (Number.isInteger(sampleSize.value) && sampleSize.value >= 1 && sampleSize.value <= 1000))
const hasComparisonResult = computed(() => status.value === 'SUCCEEDED'
  && (report.value?.result === 1 || report.value?.result === 2))
const resultIcon = computed(() => hasComparisonResult.value
  ? (report.value.result === 1 ? 'success' : 'error')
  : (isActive.value ? 'info' : failureStatuses.has(status.value) ? 'error' : 'warning'))
const resultTitle = computed(() => {
  if (hasComparisonResult.value) return t(report.value.result === 1 ? 'validation.passed' : 'validation.failed')
  if (status.value === 'FAILED') return t('validation.executionFailed')
  if (isActive.value || failureStatuses.has(status.value)) return t(statusKeys[status.value])
  return t('validation.resultUnknown')
})

const selectedStrategyHint = computed(() => t({
  1: 'validation.rowCountHint', 2: 'validation.primaryKeySetHint', 3: 'validation.leadingSampleHint'
}[checkType.value] || 'validation.rowCountHint'))
const isLegacyScope = computed(() => !report.value?.scope || report.value.legacy === true
  || report.value.scope.consistency === 'LEGACY_UNKNOWN')
const sourceTimeWindow = computed(() => {
  const source = report.value?.scope?.source
  if (!source?.timeField) return '-'
  return `${source.timeField}: [${source.timeStart || '−∞'}, ${source.timeEnd || '+∞'}]`
})
const reportOptions = computed(() => report.value && !history.value.some(row => reportId(row) === reportId(report.value))
  ? [report.value, ...history.value] : history.value)

function qualifiedObject(value) {
  if (!value?.table) return t('validation.undetermined')
  return value.schema ? `${value.schema}.${value.table}` : value.table
}

function historyLabel(value) {
  const label = t(statusKeys[effectiveStatus(value)] || 'validation.resultUnknown')
  return `#${reportId(value)} · ${value.createTime || '-'} · ${label}`
}

function comparisonCount(value) {
  return hasComparisonResult.value && value != null ? value : t('validation.undetermined')
}

/** 兼容历史报告；非法 JSON、JSON null、非列表或空行都不能进入表格渲染。 */
const detailState = computed(() => {
  if (!hasComparisonResult.value || report.value?.result !== 2) return { rows: [], error: false }
  try {
    const rows = report.value.details != null ? report.value.details
      : (report.value.diffDetail ? JSON.parse(report.value.diffDetail) : [])
    if (!Array.isArray(rows) || rows.some((row) => !row || typeof row !== 'object' || Array.isArray(row))) {
      return { rows: [], error: true }
    }
    return { rows, error: false }
  } catch {
    return { rows: [], error: true }
  }
})

function diffTypeLabel(value) {
  const keys = {
    MISSING_TARGET_ROW: 'validation.diffKinds.missingTarget',
    UNEXPECTED_TARGET_ROW: 'validation.diffKinds.unexpectedTarget',
    FIELD_MISMATCH: 'validation.diffKinds.fieldMismatch',
    ROW_COUNT_MISMATCH: 'validation.diffKinds.rowCountMismatch'
  }
  return keys[value] ? t(keys[value]) : value
}

/** 校验方式字典：1=行数比对 2=主键哈希 3=抽样字段 */
const checkTypeLabel = computed(() => {
  if (!report.value) return '-'
  const map = { 1: 'validation.rowCount', 2: 'validation.primaryKeySet', 3: 'validation.leadingPkSample' }
  return map[report.value.checkType] ? t(map[report.value.checkType]) : '-'
})

async function loadHistory() {
  const request = ++historyGeneration
  const requestedTask = taskId.value
  if (!requestedTask) {
    history.value = []
    historyTotal.value = 0
    historyFailed.value = false
    historyLoading.value = false
    return
  }
  const page = historyPage.value
  const isCurrent = () => !disposed && request === historyGeneration
    && requestedTask === taskId.value && page === historyPage.value
  historyLoading.value = true
  try {
    const response = await getValidationReports(requestedTask, { page, size: historySize }, { silent: true })
    if (!isCurrent()) return
    if (!Array.isArray(response?.records) || response.records.some(row => !matchesReport(row, reportId(row)))) {
      historyFailed.value = true
      return
    }
    history.value = response.records
    historyTotal.value = response.total || 0
    historyFailed.value = false
    // Only choose a default once; refreshing history never replaces a pinned report.
    if (selectedReportId.value == null && history.value.length) {
      selectedReportId.value = reportId(history.value[0])
      report.value = history.value[0]
    }
  } catch {
    if (isCurrent()) historyFailed.value = true
  } finally {
    if (isCurrent()) historyLoading.value = false
  }
}

async function runDetailRequest() {
  do {
    detailAgain = false
    const request = detailGeneration
    runningDetailGeneration = request
    const id = selectedReportId.value
    const requestedTask = taskId.value
    if (id == null) return
    const isCurrent = () => !disposed && request === detailGeneration
      && id === selectedReportId.value && requestedTask === taskId.value
    loading.value = true
    try {
      const response = await getValidationReportById(id, { silent: true })
      if (!isCurrent()) continue
      displayReport(response, id)
    } catch {
      if (isCurrent()) reportFailed.value = true
    } finally {
      if (isCurrent()) loading.value = false
    }
  } while (!disposed && detailAgain)
}

function requestSelectedReport() {
  if (disposed || selectedReportId.value == null) return Promise.resolve()
  if (detailInFlight) {
    if (runningDetailGeneration !== detailGeneration) detailAgain = true
    return detailInFlight
  }
  detailInFlight = runDetailRequest().finally(() => { detailInFlight = null })
  return detailInFlight
}

function selectReport(id) {
  selectedReportId.value = id
  detailGeneration++
  if (reportId(report.value) !== id) report.value = null
  reportFailed.value = false
  return requestSelectedReport()
}

function pollReport() {
  return isActive.value ? requestSelectedReport() : Promise.resolve()
}

async function refreshReport() {
  if (repairBusy.value) return
  await Promise.all([loadHistory(), requestSelectedReport(), loadRepairs()])
}

async function startJob() {
  if (!taskId.value || !canOperate.value || submitting.value || disposed || isActive.value || !validSampleSize.value
    || repairBusy.value || repairProtected.value || repairLoading.value || repairLoadFailed.value) return
  submitting.value = true
  const requestedTask = taskId.value
  const body = { checkType: checkType.value, async: true }
  if (checkType.value === 3) body.sampleSize = sampleSize.value
  try {
    const response = await startValidation(requestedTask, body)
    if (disposed || requestedTask !== taskId.value) return
    detailGeneration++
    loading.value = false
    displayReport(response, reportId(response))
    if (reportFailed.value) return
    selectedReportId.value = reportId(response)
    historyPage.value = 1
    loadHistory()
  } catch {
    // The request interceptor displays the localized submission failure.
  } finally {
    if (!disposed) submitting.value = false
  }
}

async function cancelJob() {
  if (!taskId.value || !canOperate.value || cancelling.value || disposed || !isActive.value || status.value === 'CANCELLING') return
  const id = selectedReportId.value
  const requestedTask = taskId.value
  // A pre-cancel GET must not overwrite the returned cancellation state.
  detailGeneration++
  loading.value = false
  cancelling.value = true
  try {
    const response = await cancelValidationReport(id)
    if (!disposed && requestedTask === taskId.value && id === selectedReportId.value) displayReport(response, id)
  } catch {
    // The request interceptor displays the localized cancellation failure.
  } finally {
    if (!disposed) cancelling.value = false
  }
}

function initialise() {
  historyGeneration++
  detailGeneration++
  loading.value = false
  report.value = null
  history.value = []
  historyTotal.value = 0
  historyPage.value = 1
  historyFailed.value = false
  reportFailed.value = false
  const requestedId = Number(route.query?.reportId)
  selectedReportId.value = Number.isSafeInteger(requestedId) && requestedId > 0 ? requestedId : null
  return Promise.all([loadHistory(), requestSelectedReport()])
}

usePolling(pollReport, { interval: 5000, immediate: true })
onMounted(initialise)
watch(() => [taskId.value, route.query?.reportId], initialise)
watch(() => [selectedReportId.value, taskId.value, canOperate.value, userStore.sessionRevision, userStore.token], () => {
  resetRepair()
  loadRepairs()
})
onBeforeUnmount(() => {
  disposed = true
  historyGeneration++
  detailGeneration++
  resetRepair()
})

</script>

<style scoped>
.validation-report { min-width: 0; overflow-wrap: anywhere; }
.validation-report h2 { margin-bottom: 12px; font-size: var(--workbench-font-section); font-weight: 650; }
.workbench-heading .report-controls { flex: 0 1 auto; display: flex; flex-wrap: wrap; gap: 8px; }
.report-controls, .validation-actions, .repair-footer { min-width: 0; }
:is(.report-controls, .validation-actions, .repair-footer) .el-button + .el-button { margin-left: 0; }
:is(.report-controls, .validation-actions, .repair-section, .repair-footer) .el-button {
  max-width: 100%;
  height: auto;
  min-height: 34px;
  white-space: normal;
  line-height: 1.4;
}
.validation-actions > .el-select { width: min(100%, 300px); }
.validation-actions, .report-history { display: flex; flex-wrap: wrap; align-items: center; gap: 12px; margin-bottom: 16px; }
.strategy-note { width: 100%; margin: 0; color: var(--el-text-color-secondary); }
.sample-input { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; min-width: 0; }
.sample-input .el-input-number { max-width: 100%; }
.history-select { width: min(100%, 440px); }
.scope-section { margin-top: 20px; }
.scope-section :deep(.el-alert) { margin-top: 12px; }
.repair-section { margin-top: 24px; }
.repair-section > .el-alert, .repair-evidence { margin-bottom: 12px; }
.repair-evidence, .repair-preview {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: var(--workbench-space-1);
  overflow-wrap: anywhere;
  line-height: 1.6;
}
.repair-evidence {
  justify-items: start;
  padding: var(--workbench-space-2);
  background: var(--workbench-panel-muted);
  border-radius: var(--workbench-radius);
}
.repair-evidence .el-tag { max-width: 100%; height: auto; padding-block: 4px; white-space: normal; line-height: 1.4; }
.repair-summary { color: var(--workbench-text); font-weight: 600; }
.repair-change {
  padding: 12px;
  background: var(--workbench-panel-muted);
  border: 1px solid var(--workbench-border);
  border-radius: var(--workbench-radius);
}
.repair-change dt { color: var(--workbench-text-muted); font-size: 13px; }
.repair-change dd + dt { margin-top: var(--workbench-space-1); }
.repair-preview pre {
  white-space: pre-wrap;
  word-break: normal;
  overflow-wrap: anywhere;
  font: 13px/1.6 ui-monospace, Consolas, monospace;
}
.repair-authorization.el-checkbox {
  display: flex;
  align-items: flex-start;
  height: auto;
  min-height: 44px;
  margin: var(--workbench-space-1) 0 0;
  padding: 12px;
  white-space: normal;
  background: var(--workbench-panel-muted);
  border: 1px solid var(--workbench-border);
  border-radius: var(--workbench-radius);
}
.repair-authorization :deep(.el-checkbox__input) { flex: none; margin-top: 4px; }
.repair-authorization :deep(.el-checkbox__label) { min-width: 0; line-height: 1.6; overflow-wrap: anywhere; }
.repair-authorization:focus-within { outline: 2px solid var(--workbench-focus); outline-offset: 2px; }
.repair-authorization.is-checked { background: var(--workbench-accent-soft); border-color: var(--workbench-accent); }
.repair-footer { display: flex; flex-wrap: wrap; justify-content: flex-end; align-items: center; gap: var(--workbench-space-1); }
.repair-footer p { flex: 1 1 260px; color: var(--el-color-warning); text-align: start; line-height: 1.5; overflow-wrap: anywhere; }
@media (max-width: 420px) {
  .repair-footer p { flex-basis: 100%; }
  .repair-footer .el-button { min-height: 40px; }
  .repair-footer .el-button--danger { flex: 1 1 124px; }
}
</style>

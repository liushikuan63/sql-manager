<template>
  <section class="comparison" :aria-label="t('validation.standalone.title')">
    <p class="compare-hint"><el-icon aria-hidden="true"><InfoFilled /></el-icon>{{ t('validation.standalone.readOnlyHint') }}</p>
    <el-form class="standalone-form" label-position="top" @submit.prevent="executeStandalone">
      <div class="endpoint">
        <h2><el-icon aria-hidden="true"><Coin /></el-icon>{{ t('validation.sourceScope') }}</h2>
        <el-form-item required :label="t('validation.standalone.sourceDs')">
          <el-input v-model="standaloneForm.sourceDataSourceId" inputmode="numeric"
            :aria-invalid="invalid.sourceId || undefined" :aria-describedby="invalid.sourceId ? 'compare-id-error' : undefined" />
        </el-form-item>
        <el-form-item required :label="t('validation.standalone.sourceTable')">
          <el-input v-model="standaloneForm.sourceTable" :placeholder="t('validation.standalone.tableHint')"
            :aria-invalid="invalid.source || undefined" :aria-describedby="invalid.source ? 'compare-name-error' : undefined" />
        </el-form-item>
      </div>
      <div class="endpoint">
        <h2><el-icon aria-hidden="true"><Aim /></el-icon>{{ t('validation.targetScope') }}</h2>
        <el-form-item required :label="t('validation.standalone.targetDs')">
          <el-input v-model="standaloneForm.targetDataSourceId" inputmode="numeric"
            :aria-invalid="invalid.targetId || undefined" :aria-describedby="invalid.targetId ? 'compare-id-error' : undefined" />
        </el-form-item>
        <el-form-item required :label="t('validation.standalone.targetTable')">
          <el-input v-model="standaloneForm.targetTable" :placeholder="t('validation.standalone.tableHint')"
            :aria-invalid="invalid.target || undefined" :aria-describedby="invalid.target ? 'compare-name-error' : undefined" />
        </el-form-item>
      </div>
      <el-form-item :label="t('validation.standalone.primaryKey')">
        <el-input v-model="standaloneForm.primaryKey" placeholder="id"
          :aria-invalid="invalid.key || undefined" :aria-describedby="invalid.key ? 'compare-name-error' : undefined" />
      </el-form-item>
      <p v-if="invalid.sourceId || invalid.targetId" id="compare-id-error" role="alert">{{ t('validation.standalone.idHint') }}</p>
      <p v-if="invalid.source || invalid.target || invalid.key" id="compare-name-error" role="alert">{{ t('validation.standalone.identifierHint') }}</p>
      <div class="compare-actions">
        <el-button type="primary" native-type="submit" :disabled="!standaloneReady" :loading="standaloneBusy" data-testid="run-standalone-btn">
          {{ t('validation.standalone.run') }}
        </el-button>
        <el-button v-if="canExport" :loading="sqlExportBusy" data-testid="export-repair-sql-btn" @click="exportStandaloneSql">
          {{ t('validation.standalone.exportSql') }}
        </el-button>
      </div>
    </el-form>
    <div v-if="standaloneResult" role="status" class="standalone-result" data-testid="standalone-result">
      <el-descriptions :column="isMobile ? 1 : 2" border>
        <el-descriptions-item :label="t('common.status')">{{ statusLabel }}</el-descriptions-item>
        <el-descriptions-item :label="t('validation.coverageMode')">{{ coverageLabel }}</el-descriptions-item>
        <el-descriptions-item :label="t('validation.sourceCount')">{{ standaloneCount(standaloneResult.sourceCount) }}</el-descriptions-item>
        <el-descriptions-item :label="t('validation.targetCount')">{{ standaloneCount(standaloneResult.targetCount) }}</el-descriptions-item>
        <el-descriptions-item :label="t(difference.label)">{{ difference.text }}</el-descriptions-item>
      </el-descriptions>
      <p v-if="sqlUnavailable" role="alert">{{ t('validation.standalone.sqlUnavailable') }}</p>
      <pre v-if="standaloneRepairSql" class="standalone-sql-box" data-testid="standalone-repair-sql" tabindex="0">{{ standaloneRepairSql }}</pre>
    </div>
  </section>
</template>

<script setup>
import { ref, computed, inject, onBeforeUnmount, watch } from 'vue'
import { Aim, Coin, InfoFilled } from '@element-plus/icons-vue'
import { useI18n } from 'vue-i18n'
import { runStandaloneValidation, getValidationRepairSql } from '@/api/validation'
import { useUserStore } from '@/stores/user'

const isMobile = inject('isMobile', false)
const { t } = useI18n()
const userStore = useUserStore()
const standaloneBusy = ref(false)
const sqlExportBusy = ref(false)
const standaloneResult = ref(null)
const standaloneRepairSql = ref('')
const standaloneForm = ref({
  sourceDataSourceId: '1',
  sourceTable: '',
  targetDataSourceId: '1',
  targetTable: '',
  primaryKey: ''
})

// EtlReconcileService accepts one identifier for each of schema, table and key.
const identifier = /^[A-Za-z_][A-Za-z0-9_$]{0,127}$/
function validTable(value) {
  const parts = value.trim().split('.')
  return parts.length <= 2 && parts.every(part => identifier.test(part.trim()))
}
// Keep the raw input until submission. Numeric steppers round or clamp invalid IDs.
function validSourceId(raw) {
  return /^[1-9][0-9]*$/.test(raw) && Number.isSafeInteger(Number(raw))
}
const invalid = computed(() => {
  const { sourceDataSourceId, targetDataSourceId, sourceTable, targetTable, primaryKey } = standaloneForm.value
  return {
    sourceId: !validSourceId(sourceDataSourceId),
    targetId: !validSourceId(targetDataSourceId),
    source: !!sourceTable.trim() && !validTable(sourceTable),
    target: !!targetTable.trim() && !validTable(targetTable),
    key: !!primaryKey.trim() && !identifier.test(primaryKey.trim())
  }
})
const standaloneReady = computed(() => {
  const { sourceTable, targetTable } = standaloneForm.value
  return !!sourceTable.trim() && !!targetTable.trim() && !Object.values(invalid.value).some(Boolean)
})
const canExport = computed(() => !!standaloneResult.value?.jobId && standaloneResult.value.repairSqlAvailable !== false)
const sqlUnavailable = ref(false)

const statusKeys = {
  MATCHED: 'validation.standalone.match', MISMATCH: 'validation.standalone.mismatch',
  SAMPLED_MATCH: 'validation.standalone.sampleMatch', INCOMPLETE: 'validation.standalone.incomplete'
}
const coverageKeys = {
  FULL: 'validation.standalone.full', BOUNDED_SAMPLE: 'validation.standalone.sample',
  COUNTERS_ONLY: 'validation.standalone.counters'
}
const statusLabel = computed(() => t(statusKeys[standaloneResult.value.status] || 'validation.resultUnknown'))
const coverageLabel = computed(() => t(coverageKeys[standaloneResult.value.detail?.coverageMode] || 'dfFacts.unknown'))

// Legacy diffCount may be a flag. Row counts need both a typed result and matching coverage.
const difference = computed(() => {
  const result = standaloneResult.value
  const detail = result.detail || {}
  const kind = result.diffCountKind
  if (kind === 'SCHEMA_INDICATOR' || detail.schemaCompatible === false) {
    return { label: 'validation.standalone.structure', text: t('dfFacts.schemaMismatch') }
  }
  if (kind === 'EXACT_ROWS' && detail.coverageMode === 'FULL' && detail.scanComplete === true) {
    return { label: 'dfFacts.exactDiffCount', text: standaloneCount(result.exactDiffCount) }
  }
  if (kind === 'SAMPLED_ROWS' && detail.coverageMode === 'BOUNDED_SAMPLE' && detail.scanComplete === false) {
    return { label: 'dfFacts.sampleDiffCount', text: standaloneCount(result.sampleDiffCount) }
  }
  if (kind === 'ROW_COUNT_DELTA') return { label: 'dfFacts.rowCountDelta', text: standaloneCount(result.rowCountDelta) }
  return { label: 'validation.diffCount', text: t('validation.undetermined') }
})

// Both the comparison and the SQL artifact belong to one exact pair of inputs.
let comparisonGeneration = 0
function clearComparison() {
  comparisonGeneration++
  standaloneResult.value = null
  standaloneRepairSql.value = ''
  sqlUnavailable.value = false
  sqlExportBusy.value = false
}
watch(standaloneForm, clearComparison, { deep: true, flush: 'sync' })
watch(() => userStore.sessionRevision, clearComparison, { flush: 'sync' })
onBeforeUnmount(clearComparison)

function standaloneCount(value) {
  return Number.isSafeInteger(value) && value >= 0 ? value : t('validation.undetermined')
}

function splitTableInput(raw) {
  const parts = raw.split('.').map(part => part.trim())
  return { table: parts.pop(), schema: parts[0] }
}

async function executeStandalone() {
  if (!userStore.canOperate || !standaloneReady.value || standaloneBusy.value) return
  clearComparison()
  const generation = comparisonGeneration
  standaloneBusy.value = true
  try {
    const src = splitTableInput(standaloneForm.value.sourceTable)
    const dst = splitTableInput(standaloneForm.value.targetTable)
    const result = await runStandaloneValidation({
      sourceDataSourceId: Number(standaloneForm.value.sourceDataSourceId),
      sourceSchema: src.schema,
      sourceTable: src.table,
      targetDataSourceId: Number(standaloneForm.value.targetDataSourceId),
      targetSchema: dst.schema,
      targetTable: dst.table,
      primaryKey: standaloneForm.value.primaryKey.trim() || undefined
    })
    if (generation === comparisonGeneration) standaloneResult.value = result
  } catch {
    // Error handled by request interceptor
  } finally {
    standaloneBusy.value = false
  }
}

async function exportStandaloneSql() {
  if (!userStore.canOperate || !canExport.value || sqlExportBusy.value) return
  const generation = comparisonGeneration
  const jobId = standaloneResult.value.jobId
  standaloneRepairSql.value = ''
  sqlUnavailable.value = false
  sqlExportBusy.value = true
  try {
    const artifact = await getValidationRepairSql(jobId)
    if (generation !== comparisonGeneration) return
    if (artifact?.jobId !== jobId || typeof artifact.sql !== 'string' || !artifact.sql.trim()) {
      sqlUnavailable.value = true
      return
    }
    standaloneRepairSql.value = artifact.sql
  } catch {
    // Error handled by request interceptor
  } finally {
    if (generation === comparisonGeneration) sqlExportBusy.value = false
  }
}
</script>

<style scoped>
.comparison { container-type: inline-size; min-width: 0; overflow-wrap: anywhere; }
.compare-hint, .endpoint h2 { display: flex; align-items: center; gap: var(--workbench-space-1); }
.compare-hint { align-items: flex-start; line-height: 1.6; color: var(--workbench-text-regular); margin-bottom: var(--workbench-space-2); }
.compare-hint .el-icon { flex: none; margin-top: 3px; color: var(--workbench-accent); font-size: 16px; }
.standalone-form, .endpoint { display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--workbench-space-2); }
.endpoint {
  align-items: end;
  padding: 14px;
  border: 1px solid var(--workbench-border);
  border-radius: var(--workbench-radius);
  background: var(--workbench-panel-muted);
}
.endpoint h2 { grid-column: 1 / -1; font-size: var(--workbench-font-section); font-weight: 650; color: var(--workbench-text); }
.endpoint h2 .el-icon { color: var(--workbench-accent); font-size: 20px; }
.standalone-form .el-form-item { min-width: 0; margin-bottom: 0; }
.standalone-form :deep(.el-form-item__content) { min-width: 0; }
.standalone-form :deep(.el-form-item__label) { height: auto; line-height: 1.5; overflow-wrap: anywhere; }
.compare-actions { display: flex; align-self: end; flex-wrap: wrap; gap: var(--workbench-space-1); }
.compare-actions .el-button { max-width: 100%; height: auto; margin: 0; min-height: 36px; line-height: 1.4; white-space: normal; }
.comparison [role="alert"] { grid-column: 1 / -1; color: var(--el-color-danger); }
.standalone-result { margin-top: var(--workbench-space-2); }
.standalone-result :deep(.el-descriptions__table) { table-layout: fixed; }
.standalone-sql-box {
  margin-top: 12px;
  padding: 12px;
  max-height: 260px;
  overflow: auto;
  white-space: pre-wrap;
  font: 13px/1.6 ui-monospace, Consolas, monospace;
  background: var(--workbench-panel-muted);
  border: 1px solid var(--workbench-border);
  border-radius: var(--workbench-radius);
}
@container (min-width: 420px) {
  .endpoint { grid-template-columns: minmax(154px, 2fr) minmax(0, 3fr); }
}
@container (min-width: 860px) {
  .standalone-form { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .compare-actions { justify-content: flex-end; }
}
@container (max-width: 419px) {
  .endpoint { padding: 12px; gap: 10px; }
  .compare-actions .el-button { width: 100%; min-height: 40px; }
}
</style>

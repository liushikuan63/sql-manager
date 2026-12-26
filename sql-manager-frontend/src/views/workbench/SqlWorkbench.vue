<template>
  <section class="sql-workbench" aria-labelledby="sql-workbench-title">
    <div class="workbench-header">
      <div class="workbench-title">
        <h1 id="sql-workbench-title">{{ t('workbench.title') }}</h1>
        <el-tag :type="allowWrite ? 'danger' : 'success'" size="small">
          {{ allowWrite ? t('workbench.writeMode') : t('workbench.readOnlyMode') }}
        </el-tag>
      </div>
      <div v-if="userStore.canOperate" class="workbench-controls">
        <el-select
          v-model="selectedDatasourceId"
          :placeholder="t('workbench.selectDatasource')"
          class="source-selector"
          :aria-label="t('workbench.selectDatasource')"
        >
          <el-option
            v-for="ds in datasources"
            :key="ds.id"
            :label="`${ds.name} (${ds.dbType})`"
            :value="ds.id"
          />
        </el-select>
        <el-input
          v-model="schemaName"
          :aria-label="t('workbench.schemaPlaceholder')"
          :placeholder="t('workbench.schemaPlaceholder')"
          @change="loadSchema"
          class="schema-input"
          clearable
        />
        <div class="query-limit">
          <span>{{ t('dfWorkbench.queryLimit') }}</span>
          <el-input-number
            v-model="maxRows"
            :aria-label="t('dfWorkbench.queryLimit')"
            :min="1"
            :max="5000"
            :step="100"
            size="small"
            controls-position="right"
            style="width: 115px"
          />
        </div>
        <el-switch
          v-model="allowWrite"
          :aria-label="t('workbench.allowWrite')"
          :active-text="t('workbench.allowWrite')"
        />
      </div>
    </div>

    <el-alert v-if="!userStore.canOperate" :title="t('dfWorkbench.viewerHint')" type="info" :closable="false" />
    <el-alert v-else-if="sourceError" :title="sourceError" type="error" :closable="false" />
    <div v-else-if="sourcesLoading" role="status">{{ t('dfWorkbench.loading') }}</div>
    <el-empty v-else-if="!datasources.length" :description="t('dfWorkbench.noSources')" />
    <div v-else class="workbench-body">
      <aside class="workbench-sidebar">
        <el-tabs v-model="sideTab" stretch>
          <el-tab-pane :label="t('workbench.schemaTree')" name="schema">
            <div class="side-list" data-testid="workbench-schema-tree">
              <button
                v-for="tbl in schemaTables"
                :key="tbl.tableName"
                type="button"
                class="side-item history-item"
                @click="insertTableQuery(tbl.tableName)"
              >
                <span class="side-item-title">{{ tbl.tableName }}</span>
                <span class="side-item-sub">
                  {{ (tbl.columns || []).slice(0, 4).map(c => c.columnName || c.name).join(', ') }}
                </span>
              </button>
              <span v-if="schemaLoading" role="status">{{ t('dfWorkbench.loading') }}</span>
              <el-alert v-else-if="schemaError" :title="schemaError" type="error" :closable="false" />
              <el-empty v-else-if="schemaTables.length === 0" :image-size="48" :description="t('workbench.emptySchemaTree')" />
            </div>
          </el-tab-pane>
          <el-tab-pane :label="t('workbench.snippets')" name="snippets">
            <div class="side-list">
              <span v-if="snippetsLoading" role="status">{{ t('dfWorkbench.loading') }}</span>
              <el-alert v-else-if="snippetsError" :title="snippetsError" type="error" :closable="false">
                <el-button size="small" @click="loadSnippets">{{ t('common.reload') }}</el-button>
              </el-alert>
              <div
                v-for="item in snippets"
                :key="item.id"
                class="side-item"
                @click="applySql(item.sql_text || item.sqlText)"
              >
                <div class="side-item-title">{{ item.title }}</div>
                <div class="side-item-sub">{{ (item.sql_text || item.sqlText || '').slice(0, 60) }}</div>
              </div>
              <el-empty v-if="!snippetsLoading && !snippetsError && !snippets.length" :image-size="48" :description="t('workbench.emptySnippets')" />
            </div>
          </el-tab-pane>
          <el-tab-pane :label="t('workbench.history')" name="history">
            <div class="side-list">
              <span v-if="historyLoading" role="status">{{ t('dfWorkbench.loading') }}</span>
              <el-alert v-else-if="historyError" :title="historyError" type="error" :closable="false" />
              <button
                v-for="item in history"
                :key="item.id"
                type="button"
                class="side-item history-item"
                @click="applySql(item.sql_text)"
              >
                <div class="side-item-title">
                  <el-tag :type="item.status === 'SUCCESS' ? 'success' : 'danger'" size="small">
                    {{ item.statement_type }}
                  </el-tag>
                  <span>{{ item.duration_ms }}ms</span>
                </div>
                <div class="side-item-sub">{{ (item.sql_text || '').slice(0, 60) }}</div>
                <div v-if="item.error_message" class="side-item-sub">{{ t('dfWorkbench.reference', [item.error_message]) }}</div>
              </button>
              <el-empty v-if="!historyLoading && !historyError && history.length === 0" :image-size="48" :description="t('workbench.emptyHistory')" />
            </div>
          </el-tab-pane>
        </el-tabs>
      </aside>

      <div class="workbench-main">
        <el-checkbox v-if="retentionDays" v-model="saveHistory" :disabled="running" data-testid="workbench-history-opt-in">
          {{ t('dfWorkbench.saveHistory', { days: retentionDays }) }}
        </el-checkbox>
        <div class="editor-toolbar">
          <el-button data-testid="workbench-ai" :disabled="running || exporting" @click="openAiAssistant('SQL')">{{ t('dfAi.tasks.SQL') }}</el-button>
          <el-button type="primary" data-testid="workbench-execute" :disabled="exporting" :loading="running" @click="runSql(false)">
            {{ t('workbench.run') }}
          </el-button>
          <el-button :disabled="exporting" :loading="running" @click="runSql(true)">
            {{ t('workbench.explain') }}
          </el-button>
          <el-button @click="openSaveSnippet">{{ t('workbench.saveSnippet') }}</el-button>
          <el-button v-if="userStore.canOperate" type="success" plain :loading="converting" @click="convertToEtl">
            {{ t('workbench.toEtlDraft') }}
          </el-button>
        </div>

        <el-tabs v-model="activeTabName" type="card" editable @edit="handleTabsEdit">
          <el-tab-pane
            v-for="tab in tabs"
            :key="tab.name"
            :label="tab.title"
            :name="tab.name"
          >
            <el-input
              v-model="tab.sql"
              type="textarea"
              :rows="8"
              class="sql-textarea"
              :placeholder="t('workbench.sqlPlaceholder')"
            />
            <div v-if="tab.sql && tab.sql.trim()" class="sql-highlight-preview" data-testid="workbench-sql-highlight">
              <span
                v-for="(tok, idx) in tokenizeSql(tab.sql)"
                :key="idx"
                :class="`sql-tok-${tok.type}`"
              >{{ tok.text }}</span>
            </div>
          </el-tab-pane>
        </el-tabs>

        <section class="export-controls" data-testid="workbench-requery">
          <strong>{{ t('dfWorkbench.requery') }}</strong>
          <span>{{ t('dfWorkbench.scope', [sourceName, schemaName || t('dfWorkbench.defaultScope')]) }}</span>
          <span>{{ t('dfWorkbench.contextNote') }}</span>
          <span>{{ t('dfWorkbench.exportLimit') }}</span>
          <el-input-number v-model="exportMaxRows" :aria-label="t('dfWorkbench.exportLimit')" :min="1" :max="50000" size="small" controls-position="right" />
          <el-button v-for="format in formats" :key="format" :data-testid="`workbench-requery-${format}`"
                     :disabled="running || exporting || !activeTab?.sql?.trim() || !exportMaxRows" size="small" @click="exportResult(format, false)">
            {{ t('dfWorkbench.requeryButton', [format]) }}
          </el-button>
          <span v-if="exporting" role="status">{{ t('dfWorkbench.loading') }}</span>
        </section>
        <el-alert v-if="receipt" data-testid="workbench-export-receipt" :title="receipt.message" :type="receipt.truncated ? 'warning' : 'success'" :closable="false" show-icon />
        <div v-if="receipt?.mapping" class="mapping">{{ receipt.mapping }}</div>

        <div v-if="errorMessage" class="result-alert">
          <el-alert :title="errorMessage" type="error" show-icon :closable="false" />
        </div>

        <div v-if="result" class="result-panel">
          <div class="result-meta" data-testid="workbench-result-scope">
            <span>{{ t('dfWorkbench.scope', [result.sourceName, result.schemaName || t('dfWorkbench.defaultScope')]) }}</span>
            <span>{{ t('dfWorkbench.queryLimit') }}: <strong>{{ result.maxRows }}</strong></span>
            <span>{{ t('workbench.statementType') }}: <strong>{{ result.statementType }}</strong></span>
            <span>{{ t('workbench.rows') }}: <strong>{{ result.rowCount }}</strong></span>
            <span>{{ t('workbench.duration') }}: <strong>{{ result.durationMs }}ms</strong></span>
            <el-tag v-if="result.truncated" type="warning" size="small">
              {{ t('workbench.truncated') }}
            </el-tag>
          </div>
          <div v-if="result.columns?.length" class="export-controls">
            <strong>{{ t('dfWorkbench.snapshot') }}</strong>
            <el-button v-for="format in formats" :key="format" :data-testid="`workbench-snapshot-${format}`"
                       :disabled="running || exporting" size="small" @click="exportResult(format, true)">
              {{ t('dfWorkbench.snapshotButton', [format]) }}
            </el-button>
          </div>
          <div v-if="mappingText(result.columns)" class="mapping">{{ mappingText(result.columns) }}</div>
          <el-table
            v-table-scroll="t('workbench.queryResults')"
            v-if="result.columns && result.columns.length > 0"
            :data="result.rows || []"
            border
            stripe
            max-height="360"
            size="small"
          >
            <el-table-column
              v-for="col in result.columns"
              :key="columnKey(col)"
              :prop="columnKey(col)"
              :label="col.label"
              min-width="120"
              show-overflow-tooltip
            >
              <template #default="{ row }">{{ cellValue(row, col) ?? 'NULL' }}</template>
            </el-table-column>
          </el-table>
        </div>
      </div>
    </div>

    <el-dialog
      v-model="snippetDialogVisible"
      class="workbench-form-dialog"
      :title="t('workbench.saveSnippet')"
      width="min(420px, 94vw)"
      :show-close="!savingSnippet"
      :close-on-press-escape="!savingSnippet"
      :close-on-click-modal="false"
    >
      <el-form label-position="top" :disabled="savingSnippet" @submit.prevent="confirmSaveSnippet">
        <el-form-item :label="t('workbench.snippetTitle')" required :error="snippetTitleInvalid ? t('common.required') : ''">
          <el-input ref="snippetTitleInput" v-model="snippetTitle" :aria-invalid="snippetTitleInvalid" @input="snippetTitleInvalid = false" />
        </el-form-item>
        <el-form-item :label="t('workbench.snippetDescription')">
          <el-input v-model="snippetDescription" />
        </el-form-item>
      </el-form>
      <el-alert v-if="snippetSaveError" :title="snippetSaveError" type="error" :closable="false" show-icon />
      <template #footer>
        <el-button :disabled="savingSnippet" @click="snippetDialogVisible = false">{{ t('common.cancel') }}</el-button>
        <el-button type="primary" :loading="savingSnippet" @click="confirmSaveSnippet">{{ t('common.confirm') }}</el-button>
      </template>
    </el-dialog>
  </section>
</template>

<script setup>
import { computed, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { registerAiPage, openAiAssistant } from '@/components/ai/aiBridge'
import { cellValue, columnKey, downloadExport, snapshotExport } from './workbenchExport'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useI18n } from 'vue-i18n'
import { useUserStore } from '@/stores/user'
import { loadSourceOptions } from '@/utils/sourceOptions'
import { importWorkbenchQuery } from '@/views/jobs/flowDefinition'
import {
  convertWorkbenchSqlToEtlDraft,
  executeWorkbenchSql,
  explainWorkbenchSql,
  exportWorkbenchSql,
  getSchemaDictionary,
  listWorkbenchHistory,
  listWorkbenchSnippets,
  saveWorkbenchSnippet
} from '@/api/workbench'

const { t } = useI18n()
const router = useRouter()
const userStore = useUserStore()

const datasources = ref([])
const selectedDatasourceId = ref(null)
const schemaName = ref('')
const maxRows = ref(500)
const allowWrite = ref(false)
const sideTab = ref('schema')
const schemaTables = ref([])
const snippets = ref([])
const snippetsLoading = ref(false)
const snippetsError = ref('')
const history = ref([])
const running = ref(false)
const converting = ref(false)
const errorMessage = ref('')
const result = shallowRef(null)
const formats = ['CSV', 'JSON']
const exportMaxRows = ref(50000)
const exporting = ref(false)
const receipt = ref(null)
const saveHistory = ref(false)
const retentionDays = ref(null)
const historyError = ref('')
const historyLoading = ref(false)
const sourceError = ref('')
const sourcesLoading = ref(true)
const schemaError = ref('')
const schemaLoading = ref(false)
const selectedSource = computed(() => datasources.value.find(ds => ds.id === selectedDatasourceId.value))
const sourceName = computed(() => selectedSource.value?.name || '')

const tabs = ref([
  { name: 'tab-1', title: t('workbench.queryTab', { index: 1 }), sql: 'SELECT 1 AS ok;' }
])
const activeTabName = ref('tab-1')
let tabCounter = 1

const activeTab = computed(() => tabs.value.find(item => item.name === activeTabName.value) || tabs.value[0])

const snippetDialogVisible = ref(false)
const snippetTitleInput = ref(null)
const snippetTitle = ref('')
const snippetDescription = ref('')
const snippetTitleInvalid = ref(false)
const snippetSaveError = ref('')
const savingSnippet = ref(false)

function handleTabsEdit(targetName, action) {
  if (action === 'add') {
    tabCounter += 1
    const name = `tab-${tabCounter}`
    tabs.value.push({ name, title: t('workbench.queryTab', { index: tabCounter }), sql: '' })
    activeTabName.value = name
  } else if (action === 'remove' && tabs.value.length > 1) {
    tabs.value = tabs.value.filter(item => item.name !== targetName)
    if (activeTabName.value === targetName) {
      activeTabName.value = tabs.value[0].name
    }
  }
}

function applySql(sql) {
  if (activeTab.value && sql) {
    activeTab.value.sql = sql
  }
}

const backtickDialects = new Set(['MYSQL', 'MARIADB', 'TIDB', 'OCEANBASE', 'GBASE8A', 'DORIS', 'STARROCKS', 'HIVE', 'TDENGINE'])

function insertTableQuery(tableName) {
  if (typeof tableName !== 'string' || !tableName) return
  const dialect = selectedSource.value?.dbType?.trim().toUpperCase()
  // Metadata is a single physical name, not a dotted path. Leave resolution to the
  // current JDBC namespace; changing context must never rewrite editor SQL.
  if (dialect === 'SQLSERVER') {
    applySql(`SELECT TOP (50) * FROM [${tableName.replace(/]/g, ']]')}];`)
    return
  }
  const quote = backtickDialects.has(dialect) ? '`' : '"'
  const table = quote + tableName.split(quote).join(quote + quote) + quote
  const limit = ['ORACLE', 'DAMENG', 'OSCAR'].includes(dialect) ? 'WHERE ROWNUM <= 50' : 'LIMIT 50'
  applySql(`SELECT * FROM ${table} ${limit};`)
}

const SQL_KEYWORDS = new Set([
  'SELECT', 'FROM', 'WHERE', 'JOIN', 'LEFT', 'RIGHT', 'INNER', 'OUTER', 'ON', 'AS',
  'AND', 'OR', 'NOT', 'IN', 'IS', 'NULL', 'ORDER', 'BY', 'GROUP', 'HAVING', 'LIMIT',
  'OFFSET', 'WITH', 'UNION', 'ALL', 'DISTINCT', 'CASE', 'WHEN', 'THEN', 'ELSE', 'END',
  'EXPLAIN', 'INSERT', 'INTO', 'VALUES', 'UPDATE', 'SET', 'DELETE', 'CREATE', 'ALTER', 'TABLE'
])

function tokenizeSql(sql) {
  const out = []
  const re = /('(?:''|[^'])*'|--[^\n]*|\b\d+(?:\.\d+)?\b|\b[A-Za-z_][A-Za-z0-9_]*\b|[^A-Za-z0-9_'-]+|.)/g
  let m
  while ((m = re.exec(sql)) !== null) {
    const text = m[0]
    let type = 'plain'
    if (text.startsWith('--')) type = 'comment'
    else if (text.startsWith('\'')) type = 'string'
    else if (/^\d/.test(text)) type = 'number'
    else if (SQL_KEYWORDS.has(text.toUpperCase())) type = 'keyword'
    out.push({ text, type })
  }
  return out
}

function unwrap(res) {
  return res && typeof res === 'object' && 'code' in res && 'data' in res ? res.data : res
}

let session = 0
let sourceRevision = 0
let snippetsRevision = 0
let queryRevision = 0
let historyRevision = 0
let schemaRevision = 0

function safeError(error) {
  const id = error?.messageArgs?.[0]
  if (typeof id === 'string' && /^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$/.test(id)) {
    const keys = ['dfWorkbench.invalid', 'dfWorkbench.failed', 'dfWorkbench.namespaceFailed', 'dfWorkbench.forbidden',
      'dfWorkbench.etlNamespace', 'dfWorkbench.etlQuery', 'dfWorkbench.etlDialect']
    return t(keys.includes(error.messageKey) ? error.messageKey : 'dfWorkbench.failed', [id])
  }
  return error?.code === 403 || error?.response?.status === 403 ? t('dfWorkbench.denied') : t('dfWorkbench.unavailable')
}

function mappingText(columns) {
  const renamed = (columns || []).filter(col => columnKey(col) !== col.label)
  return renamed.length ? t('dfWorkbench.keyMap', [renamed.map(col => `#${col.ordinal} ${col.label} → ${col.key}`).join(', ')]) : ''
}

async function loadDatasources() {
  if (!userStore.canOperate) return
  const version = session
  try {
    const options = await loadSourceOptions({ silent: true, current: () => session === version })
    if (session !== version) return
    datasources.value = options
    selectedDatasourceId.value = datasources.value[0]?.id ?? null
  } catch (error) {
    if (session === version) sourceError.value = safeError(error)
  } finally {
    if (session === version) sourcesLoading.value = false
  }
}

async function loadSnippets() {
  if (!userStore.canOperate || !selectedSource.value) return
  const version = ++snippetsRevision
  snippetsLoading.value = true
  snippetsError.value = ''
  try {
    const data = unwrap(await listWorkbenchSnippets({ datasourceId: selectedDatasourceId.value }))
    if (version === snippetsRevision) snippets.value = Array.isArray(data) ? data : []
  } catch (error) {
    if (version === snippetsRevision) snippetsError.value = safeError(error)
  } finally {
    if (version === snippetsRevision) snippetsLoading.value = false
  }
}

async function loadHistory() {
  const version = ++historyRevision
  historyLoading.value = true
  historyError.value = ''
  try {
    const data = unwrap(await listWorkbenchHistory({ datasourceId: selectedDatasourceId.value, page: 1, pageSize: 20 }))
    if (version !== historyRevision) return
    history.value = Array.isArray(data?.records) ? data.records : []
    retentionDays.value = data?.retentionDays
  } catch (error) {
    if (version !== historyRevision) return
    history.value = []
    saveHistory.value = false
    retentionDays.value = null
    historyError.value = safeError(error)
  } finally {
    if (version === historyRevision) historyLoading.value = false
  }
}

async function loadSchema() {
  const version = ++schemaRevision
  schemaLoading.value = true
  schemaError.value = ''
  try {
    const params = { datasourceId: selectedDatasourceId.value, schemaName: schemaName.value, format: 'JSON' }
    const data = unwrap(await getSchemaDictionary(params, { silent: true }))
    if (version === schemaRevision) schemaTables.value = Array.isArray(data?.tables) ? data.tables : []
  } catch (error) {
    if (version === schemaRevision) schemaError.value = safeError(error)
  } finally {
    if (version === schemaRevision) schemaLoading.value = false
  }
}

function invalidateRequests() {
  ++sourceRevision
  ++snippetsRevision
  ++historyRevision
  ++schemaRevision
  ++queryRevision
  snippetsLoading.value = false
  snippetsError.value = ''
  snippetDialogVisible.value = false
  savingSnippet.value = false
  snippetTitle.value = ''
  snippetDescription.value = ''
  snippetSaveError.value = ''
  snippetTitleInvalid.value = false
}

watch([schemaName, activeTabName], () => {
  ++queryRevision
  errorMessage.value = ''
  receipt.value = null
  saveHistory.value = false
}, { flush: 'sync' })

watch(schemaName, () => {
  ++schemaRevision
  schemaTables.value = []
  schemaError.value = ''
  schemaLoading.value = false
}, { flush: 'sync' })

watch(selectedDatasourceId, id => {
  invalidateRequests()
  schemaName.value = ''
  allowWrite.value = false
  saveHistory.value = false
  retentionDays.value = null
  snippets.value = []
  history.value = []
  schemaTables.value = []
  result.value = null
  errorMessage.value = ''
  receipt.value = null
  if (id) {
    loadSchema()
    loadHistory()
    loadSnippets()
  }
}, { flush: 'sync' })

watch(() => userStore.sessionRevision, () => {
  ++session
  selectedDatasourceId.value = null
  datasources.value = []
  tabs.value.forEach(tab => { tab.sql = '' })
  sourcesLoading.value = false
}, { flush: 'sync' })

onBeforeUnmount(() => {
  ++session
  invalidateRequests()
})

function currentQuery() {
  return { datasourceId: selectedDatasourceId.value, schemaName: schemaName.value, sql: activeTab.value?.sql || '' }
}

async function runSql(explain = false) {
  if (running.value || exporting.value || !selectedDatasourceId.value) return
  const version = ++queryRevision
  const source = sourceName.value
  const query = currentQuery()
  const retain = !explain && saveHistory.value
  if (!explain) saveHistory.value = false
  running.value = true
  errorMessage.value = ''
  result.value = null
  receipt.value = null
  try {
    const res = explain
      ? await explainWorkbenchSql(query)
      : await executeWorkbenchSql({ ...query, allowWrite: allowWrite.value, maxRows: maxRows.value, explain: false, saveHistory: retain })
    if (version !== queryRevision) return
    const payload = unwrap(res)
    if (!Array.isArray(payload?.columns) || !Array.isArray(payload?.rows)) throw new Error('INVALID_RESULT')
    result.value = { ...payload, sourceName: source, schemaName: query.schemaName }
    if (retain && !payload.historySaved) ElMessage.warning(t('dfWorkbench.historyNotSaved'))
  } catch (error) {
    if (version === queryRevision) errorMessage.value = safeError(error)
  } finally {
    running.value = false
    if (version === queryRevision && retain) loadHistory()
  }
}

async function exportResult(format, snapshot) {
  if (running.value || exporting.value || !selectedDatasourceId.value) return
  const version = queryRevision
  const scope = snapshot ? result.value : { ...currentQuery(), sourceName: sourceName.value }
  errorMessage.value = ''
  receipt.value = null
  exporting.value = true
  try {
    const data = snapshot
      ? snapshotExport(result.value, format)
      : unwrap(await exportWorkbenchSql({ ...currentQuery(), maxRows: exportMaxRows.value, format }))
    if (version !== queryRevision) return
    downloadExport(data)
    const mode = snapshot ? t('dfWorkbench.snapshot') : t('dfWorkbench.requery')
    const range = t('dfWorkbench.scope', [scope.sourceName, scope.schemaName || t('dfWorkbench.defaultScope')])
    const message = t(data.truncated ? 'dfWorkbench.partial' : 'dfWorkbench.complete', [mode, format, data.rowCount, data.maxRows, range])
    receipt.value = { message, truncated: data.truncated, mapping: format === 'JSON' ? mappingText(data.columns) : '' }
    if (data.truncated) ElMessage.warning(message)
    else ElMessage.success(message)
  } catch (error) {
    if (version === queryRevision) errorMessage.value = safeError(error)
  } finally {
    exporting.value = false
  }
}

function openSaveSnippet() {
  if (snippetDialogVisible.value || savingSnippet.value || !userStore.canOperate || !selectedSource.value) return
  snippetTitle.value = activeTab.value?.title || t('workbench.defaultSnippetTitle')
  snippetDescription.value = ''
  snippetTitleInvalid.value = false
  snippetSaveError.value = ''
  snippetDialogVisible.value = true
}

async function confirmSaveSnippet() {
  if (!snippetDialogVisible.value || savingSnippet.value || !userStore.canOperate || !selectedSource.value) return
  const title = snippetTitle.value.trim()
  snippetSaveError.value = ''
  snippetTitleInvalid.value = !title
  if (!title) {
    snippetTitleInput.value?.focus()
    return
  }
  const version = sourceRevision
  savingSnippet.value = true
  try {
    await saveWorkbenchSnippet({
      datasourceId: selectedDatasourceId.value,
      title,
      description: snippetDescription.value,
      sqlText: activeTab.value?.sql || '',
      shared: false
    })
  } catch (error) {
    if (version === sourceRevision) snippetSaveError.value = safeError(error)
    return
  } finally {
    if (version === sourceRevision) savingSnippet.value = false
  }
  if (version !== sourceRevision) return
  snippetDialogVisible.value = false
  ElMessage.success(t('workbench.snippetSaved'))
  await loadSnippets()
}

async function convertToEtl() {
  if (converting.value) return
  if (!selectedDatasourceId.value) {
    ElMessage.warning(t('workbench.selectDatasource'))
    return
  }
  const version = queryRevision
  const query = currentQuery()
  const current = () => version === queryRevision && query.sql === activeTab.value?.sql
  const key = 'workbench_etl_draft'
  let pendingDraft
  converting.value = true
  errorMessage.value = ''
  try {
    const payload = unwrap(await convertWorkbenchSqlToEtlDraft(query))
    if (!current()) return
    const draft = importWorkbenchQuery(payload)
    if (draft.source.dataSourceId !== Number(query.datasourceId)) throw new TypeError('Unexpected Workbench datasource')
    const serialized = JSON.stringify(payload)
    sessionStorage.setItem(key, serialized)
    pendingDraft = serialized
    const failure = await router.push('/jobs/new')
    if (failure || router.currentRoute.value.name !== 'FlowCreate') {
      throw new Error('Workbench navigation failed')
    }
    ElMessage.success(t('workbench.draftReady'))
  } catch (error) {
    if (pendingDraft && sessionStorage.getItem(key) === pendingDraft) sessionStorage.removeItem(key)
    if (current()) errorMessage.value = error instanceof TypeError ? t('jobs.query.importInvalid') : safeError(error)
  } finally {
    converting.value = false
  }
}

// A suggestion is always a new tab. Editor text never becomes a context field or a request stamp.
let unregisterAi
const aiEdit = ref(0)
watch([() => activeTab.value?.sql, activeTabName, selectedDatasourceId, schemaName, allowWrite], () => { aiEdit.value++ }, { flush: 'sync' })
function aiSnapshot() {
  const dialect = selectedSource.value?.dbType?.toUpperCase() || 'ANSI'
  return { dialect, canApply: userStore.canOperate && userStore.isIdentityReady && !!selectedSource.value && !running.value && !exporting.value && !snippetDialogVisible.value,
    stamp: JSON.stringify([session, userStore.sessionRevision, userStore.userInfo?.id,
    aiEdit.value, activeTabName.value, running.value, exporting.value, snippetDialogVisible.value]) }
}
onMounted(() => {
  unregisterAi = registerAiPage({
    snapshot: aiSnapshot,
    apply(proposal, stamp) {
      if (!unregisterAi || !aiSnapshot().canApply
        || aiSnapshot().stamp !== stamp || proposal?.type !== 'SQL' || typeof proposal.sql !== 'string'
        || !/^\s*select\b\s*\S/i.test(proposal.sql) || /;|--|\/\*|\*\/|#/.test(proposal.sql)) return false
      handleTabsEdit(null, 'add')
      allowWrite.value = false
      result.value = null
      applySql(proposal.sql)
      return true
    }
  })
})
onBeforeUnmount(() => { unregisterAi?.(); unregisterAi = null })
onMounted(loadDatasources)
</script>

<style scoped>
.sql-workbench {
  display: flex;
  flex-direction: column;
  gap: var(--workbench-space-2);
}
.workbench-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 12px;
}
.workbench-title {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.workbench-title h1 {
  font-size: var(--workbench-font-title);
  font-weight: 650;
  line-height: 1.35;
}
.workbench-controls, .query-limit {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.workbench-controls { gap: 10px 14px; }
.workbench-controls .source-selector { width: 220px; }
.workbench-controls .schema-input { width: 150px; }
@media (max-width: 640px) {
  .workbench-controls { width: 100%; }
  .workbench-controls .source-selector, .workbench-controls .schema-input { flex: 1 1 100%; }
}
.sql-highlight-preview {
  margin-top: 8px;
  padding: 8px 10px;
  border-radius: 6px;
  background: var(--el-fill-color-light);
  border: 1px solid var(--el-border-color-lighter);
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  font-size: 12px;
  line-height: 1.5;
  white-space: pre-wrap;
  word-break: break-word;
}
.sql-tok-keyword {
  color: var(--el-color-primary);
  font-weight: 600;
}
.sql-tok-string {
  color: var(--el-color-success);
}
.sql-tok-number {
  color: var(--el-color-warning-dark-2);
}
.sql-tok-comment {
  color: var(--el-text-color-placeholder);
  font-style: italic;
}
.workbench-body {
  display: grid;
  grid-template-columns: 260px minmax(0, 1fr);
  gap: 14px;
}
@media (max-width: 960px) {
  .workbench-body {
    grid-template-columns: minmax(0, 1fr);
  }
}
.workbench-sidebar, .workbench-main {
  border: 1px solid var(--workbench-border);
  border-radius: var(--workbench-radius);
  background: var(--workbench-panel);
  padding: var(--workbench-space-2);
}
.workbench-sidebar { padding: 0 12px 12px; }
.workbench-sidebar :deep(.el-tabs__item) { padding: 0 12px; }
.side-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
  max-height: min(60vh, 520px);
  overflow-y: auto;
}
@media (max-width: 960px) {
  .side-list { max-height: 185px; }
  .side-list :deep(.el-empty) { padding-block: 12px; }
  .workbench-main { padding: 12px; }
}
.side-item {
  padding: 8px;
  border-radius: 6px;
  border: 1px solid var(--el-border-color-lighter);
  cursor: pointer;
}
.side-item:hover {
  border-color: var(--el-color-primary);
}
.side-item-title {
  font-weight: 600;
  font-size: 13px;
  display: flex;
  justify-content: space-between;
  align-items: center;
}
.side-item-sub {
  font-size: 12px;
  color: var(--el-text-color-secondary);
  margin-top: 4px;
  font-family: monospace;
}
.workbench-main {
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.editor-toolbar {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}
.editor-toolbar .el-button + .el-button, .export-controls .el-button + .el-button {
  margin-inline-start: 0;
}
.sql-textarea :deep(textarea) {
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
}
.history-item {
  font: inherit;
  color: inherit;
  background: transparent;
  text-align: start;
  overflow-wrap: anywhere;
}
.export-controls {
  border-top: 1px solid var(--workbench-border);
  padding-top: 12px;
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  align-items: center;
  font-size: 13px;
  margin-bottom: 8px;
  overflow-wrap: anywhere;
}
.mapping {
  font-size: 13px;
  margin-bottom: 8px;
  overflow-wrap: anywhere;
}
.workbench-main :deep(.el-checkbox) {
  height: auto;
  white-space: normal;
}
.result-meta {
  flex-wrap: wrap;
  overflow-wrap: anywhere;
  display: flex;
  gap: 16px;
  align-items: center;
  margin-bottom: 8px;
  font-size: 13px;
}
</style>

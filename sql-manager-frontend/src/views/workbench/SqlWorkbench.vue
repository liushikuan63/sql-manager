<template>
  <div class="sql-workbench">
    <div class="workbench-header">
      <div class="workbench-title">
        <h2>{{ t('workbench.title') }}</h2>
        <el-tag :type="allowWrite ? 'danger' : 'success'" size="small">
          {{ allowWrite ? t('workbench.writeMode') : t('workbench.readOnlyMode') }}
        </el-tag>
      </div>
      <div class="workbench-controls">
        <el-select
          v-model="selectedDatasourceId"
          :placeholder="t('workbench.selectDatasource')"
          style="width: 220px"
          @change="loadSidePanels"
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
          :placeholder="t('workbench.schemaPlaceholder')"
          style="width: 150px"
          clearable
        />
        <el-input-number
          v-model="maxRows"
          :min="10"
          :max="5000"
          :step="100"
          size="small"
          controls-position="right"
          style="width: 115px"
        />
        <el-switch
          v-model="allowWrite"
          :active-text="t('workbench.allowWrite')"
          inline-prompt
        />
      </div>
    </div>

    <div class="workbench-body">
      <aside class="workbench-sidebar">
        <el-tabs v-model="sideTab" stretch>
          <el-tab-pane :label="t('workbench.snippets')" name="snippets">
            <div class="side-list">
              <div
                v-for="item in snippets"
                :key="item.id"
                class="side-item"
                @click="applySql(item.sql_text || item.sqlText)"
              >
                <div class="side-item-title">{{ item.title }}</div>
                <div class="side-item-sub">{{ (item.sql_text || item.sqlText || '').slice(0, 60) }}</div>
              </div>
              <el-empty v-if="snippets.length === 0" :image-size="48" :description="t('workbench.emptySnippets')" />
            </div>
          </el-tab-pane>
          <el-tab-pane :label="t('workbench.history')" name="history">
            <div class="side-list">
              <div
                v-for="item in history"
                :key="item.id"
                class="side-item"
                @click="applySql(item.sql_text)"
              >
                <div class="side-item-title">
                  <el-tag :type="item.status === 'SUCCESS' ? 'success' : 'danger'" size="small">
                    {{ item.statement_type }}
                  </el-tag>
                  <span>{{ item.duration_ms }}ms</span>
                </div>
                <div class="side-item-sub">{{ (item.sql_text || '').slice(0, 60) }}</div>
              </div>
              <el-empty v-if="history.length === 0" :image-size="48" :description="t('workbench.emptyHistory')" />
            </div>
          </el-tab-pane>
        </el-tabs>
      </aside>

      <main class="workbench-main">
        <div class="editor-toolbar">
          <el-button type="primary" :loading="running" @click="runSql(false)">
            {{ t('workbench.run') }}
          </el-button>
          <el-button :loading="running" @click="runSql(true)">
            {{ t('workbench.explain') }}
          </el-button>
          <el-button @click="exportResult('CSV')">{{ t('workbench.exportCsv') }}</el-button>
          <el-button @click="exportResult('JSON')">{{ t('workbench.exportJson') }}</el-button>
          <el-button @click="openSaveSnippet">{{ t('workbench.saveSnippet') }}</el-button>
          <el-button type="success" plain @click="convertToEtl">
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
          </el-tab-pane>
        </el-tabs>

        <div v-if="errorMessage" class="result-alert">
          <el-alert :title="errorMessage" type="error" show-icon :closable="false" />
        </div>

        <div v-if="result" class="result-panel">
          <div class="result-meta">
            <span>{{ t('workbench.statementType') }}: <strong>{{ result.statementType }}</strong></span>
            <span>{{ t('workbench.rows') }}: <strong>{{ result.rowCount }}</strong></span>
            <span>{{ t('workbench.duration') }}: <strong>{{ result.durationMs }}ms</strong></span>
            <el-tag v-if="result.truncated" type="warning" size="small">
              {{ t('workbench.truncated') }}
            </el-tag>
          </div>
          <el-table
            v-if="result.columns && result.columns.length > 0"
            :data="result.rows || []"
            border
            stripe
            max-height="360"
            size="small"
          >
            <el-table-column
              v-for="col in result.columns"
              :key="col.label"
              :prop="col.label"
              :label="col.label"
              min-width="120"
              show-overflow-tooltip
            />
          </el-table>
        </div>
      </main>
    </div>

    <el-dialog v-model="snippetDialogVisible" :title="t('workbench.saveSnippet')" width="420px">
      <el-form label-position="top">
        <el-form-item :label="t('workbench.snippetTitle')">
          <el-input v-model="snippetTitle" />
        </el-form-item>
        <el-form-item :label="t('workbench.snippetDescription')">
          <el-input v-model="snippetDescription" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="snippetDialogVisible = false">{{ t('common.cancel') }}</el-button>
        <el-button type="primary" @click="confirmSaveSnippet">{{ t('common.confirm') }}</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useI18n } from 'vue-i18n'
import { getSourceList } from '@/api/datasource'
import {
  convertWorkbenchSqlToEtlDraft,
  executeWorkbenchSql,
  exportWorkbenchSql,
  listWorkbenchHistory,
  listWorkbenchSnippets,
  saveWorkbenchSnippet
} from '@/api/workbench'

const { t } = useI18n()
const router = useRouter()

const datasources = ref([])
const selectedDatasourceId = ref(null)
const schemaName = ref('')
const maxRows = ref(500)
const allowWrite = ref(false)
const sideTab = ref('snippets')
const snippets = ref([])
const history = ref([])
const running = ref(false)
const errorMessage = ref('')
const result = ref(null)

const tabs = ref([
  { name: 'tab-1', title: 'Query 1', sql: 'SELECT 1 AS ok;' }
])
const activeTabName = ref('tab-1')
let tabCounter = 1

const activeTab = computed(() => tabs.value.find(item => item.name === activeTabName.value) || tabs.value[0])

const snippetDialogVisible = ref(false)
const snippetTitle = ref('')
const snippetDescription = ref('')

function handleTabsEdit(targetName, action) {
  if (action === 'add') {
    tabCounter += 1
    const name = `tab-${tabCounter}`
    tabs.value.push({ name, title: `Query ${tabCounter}`, sql: '' })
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

function unwrap(res) {
  return res && typeof res === 'object' && 'code' in res && 'data' in res ? res.data : res
}

async function loadDatasources() {
  try {
    const res = await getSourceList({ page: 1, size: 100 }, { silent: true })
    const payload = unwrap(res)
    const records = payload?.records || payload || []
    datasources.value = Array.isArray(records) ? records : []
    if (!selectedDatasourceId.value && datasources.value.length > 0) {
      selectedDatasourceId.value = datasources.value[0].id
      await loadSidePanels()
    }
  } catch {
    datasources.value = []
  }
}

async function loadSidePanels() {
  try {
    const [snipRes, histRes] = await Promise.all([
      listWorkbenchSnippets({ datasourceId: selectedDatasourceId.value }),
      listWorkbenchHistory({ datasourceId: selectedDatasourceId.value, page: 1, pageSize: 20 })
    ])
    const snipData = unwrap(snipRes)
    const histData = unwrap(histRes)
    snippets.value = Array.isArray(snipData) ? snipData : []
    history.value = Array.isArray(histData?.records) ? histData.records : []
  } catch {
    snippets.value = []
    history.value = []
  }
}

async function runSql(explain = false) {
  if (!selectedDatasourceId.value) {
    ElMessage.warning(t('workbench.selectDatasource'))
    return
  }
  running.value = true
  errorMessage.value = ''
  try {
    const res = await executeWorkbenchSql({
      datasourceId: selectedDatasourceId.value,
      schemaName: schemaName.value,
      sql: activeTab.value?.sql || '',
      allowWrite: allowWrite.value,
      maxRows: maxRows.value,
      explain
    })
    const payload = unwrap(res)
    if (payload && typeof payload === 'object') {
      result.value = payload
      await loadSidePanels()
    } else {
      errorMessage.value = res?.message || 'Execution failed'
    }
  } catch (err) {
    errorMessage.value = err?.message || 'Execution failed'
  } finally {
    running.value = false
  }
}

async function exportResult(format) {
  if (!selectedDatasourceId.value) {
    ElMessage.warning(t('workbench.selectDatasource'))
    return
  }
  try {
    const res = await exportWorkbenchSql({
      datasourceId: selectedDatasourceId.value,
      schemaName: schemaName.value,
      sql: activeTab.value?.sql || '',
      format
    })
    const payload = unwrap(res)
    if (payload?.content != null) {
      const blob = new Blob([payload.content], { type: payload.contentType || 'text/plain;charset=utf-8' })
      const url = URL.createObjectURL(blob)
      const a = document.createElement('a')
      a.href = url
      a.download = payload.fileName || `export.${format.toLowerCase()}`
      a.click()
      URL.revokeObjectURL(url)
      ElMessage.success(t('workbench.exportSuccess'))
    }
  } catch (err) {
    ElMessage.error(err?.message || 'Export failed')
  }
}

function openSaveSnippet() {
  snippetTitle.value = activeTab.value?.title || 'Snippet'
  snippetDescription.value = ''
  snippetDialogVisible.value = true
}

async function confirmSaveSnippet() {
  if (!snippetTitle.value.trim()) return
  await saveWorkbenchSnippet({
    datasourceId: selectedDatasourceId.value,
    title: snippetTitle.value.trim(),
    description: snippetDescription.value,
    sqlText: activeTab.value?.sql || '',
    shared: false
  })
  snippetDialogVisible.value = false
  ElMessage.success(t('workbench.snippetSaved'))
  await loadSidePanels()
}

async function convertToEtl() {
  if (!selectedDatasourceId.value) {
    ElMessage.warning(t('workbench.selectDatasource'))
    return
  }
  const res = await convertWorkbenchSqlToEtlDraft({
    datasourceId: selectedDatasourceId.value,
    schemaName: schemaName.value,
    sql: activeTab.value?.sql || ''
  })
  const payload = unwrap(res)
  if (payload && typeof payload === 'object') {
    sessionStorage.setItem('workbench_etl_draft', JSON.stringify(payload))
    ElMessage.success(t('workbench.draftReady'))
    router.push('/jobs/new')
  }
}

onMounted(loadDatasources)
</script>

<style scoped>
.sql-workbench {
  display: flex;
  flex-direction: column;
  gap: 12px;
  padding: 16px;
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
}
.workbench-controls {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.workbench-body {
  display: grid;
  grid-template-columns: 260px 1fr;
  gap: 14px;
}
.workbench-sidebar {
  border: 1px solid var(--el-border-color-light);
  border-radius: 8px;
  padding: 8px;
  background: var(--el-bg-color);
}
.side-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
  max-height: 520px;
  overflow-y: auto;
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
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.editor-toolbar {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}
.sql-textarea :deep(textarea) {
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
}
.result-meta {
  display: flex;
  gap: 16px;
  align-items: center;
  margin-bottom: 8px;
  font-size: 13px;
}
</style>

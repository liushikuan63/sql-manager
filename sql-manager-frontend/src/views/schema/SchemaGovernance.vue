<template>
  <div class="schema-governance">
    <div class="gov-header">
      <h2>{{ t('schemaGov.title') }}</h2>
    </div>

    <el-tabs v-model="activeTab">
      <el-tab-pane :label="t('schemaGov.diffTab')" name="diff">
        <div class="gov-toolbar">
          <el-select v-model="srcDatasourceId" :placeholder="t('schemaGov.sourceDatasource')" style="width: 210px">
            <el-option v-for="ds in datasources" :key="ds.id" :label="ds.name" :value="ds.id" />
          </el-select>
          <el-input v-model="srcSchema" :placeholder="t('schemaGov.sourceSchema')" style="width: 140px" />
          <el-select v-model="dstDatasourceId" :placeholder="t('schemaGov.targetDatasource')" style="width: 210px">
            <el-option v-for="ds in datasources" :key="ds.id" :label="ds.name" :value="ds.id" />
          </el-select>
          <el-input v-model="dstSchema" :placeholder="t('schemaGov.targetSchema')" style="width: 140px" />
          <el-button type="primary" :loading="loading" @click="executeDiff">
            {{ t('schemaGov.runDiff') }}
          </el-button>
        </div>

        <div v-if="diffResult" class="diff-output">
          <div class="diff-summary">
            <el-tag type="success">+{{ diffResult.addedTableCount }} {{ t('schemaGov.added') }}</el-tag>
            <el-tag type="warning">~{{ diffResult.modifiedTableCount }} {{ t('schemaGov.modified') }}</el-tag>
            <el-tag type="danger">-{{ diffResult.droppedTableCount }} {{ t('schemaGov.dropped') }}</el-tag>
          </div>
          <el-table :data="diffResult.tables || []" border size="small" style="margin-top: 10px">
            <el-table-column prop="tableName" :label="t('schemaGov.tableName')" width="220" />
            <el-table-column prop="changeType" :label="t('schemaGov.changeType')" width="120" />
            <el-table-column :label="t('schemaGov.ddlPreview')">
              <template #default="{ row }">
                <pre class="ddl-pre">{{ (row.ddl || []).join('\n') }}</pre>
              </template>
            </el-table-column>
          </el-table>
        </div>
      </el-tab-pane>

      <el-tab-pane :label="t('schemaGov.dictionaryTab')" name="dictionary">
        <div class="gov-toolbar">
          <el-select v-model="dictDatasourceId" :placeholder="t('schemaGov.sourceDatasource')" style="width: 220px">
            <el-option v-for="ds in datasources" :key="ds.id" :label="ds.name" :value="ds.id" />
          </el-select>
          <el-input v-model="dictSchema" :placeholder="t('schemaGov.sourceSchema')" style="width: 150px" />
          <el-button type="primary" :loading="loading" @click="loadDictionary">
            {{ t('schemaGov.generateDict') }}
          </el-button>
          <el-button v-if="dictMarkdown" @click="downloadMarkdown">
            {{ t('schemaGov.downloadMd') }}
          </el-button>
        </div>
        <pre v-if="dictMarkdown" class="markdown-preview">{{ dictMarkdown }}</pre>
      </el-tab-pane>

      <el-tab-pane :label="t('schemaGov.erTab')" name="er">
        <div class="gov-toolbar">
          <el-select v-model="erDatasourceId" :placeholder="t('schemaGov.sourceDatasource')" style="width: 220px">
            <el-option v-for="ds in datasources" :key="ds.id" :label="ds.name" :value="ds.id" />
          </el-select>
          <el-input v-model="erSchema" :placeholder="t('schemaGov.sourceSchema')" style="width: 150px" />
          <el-button type="primary" :loading="loading" @click="loadErGraph">
            {{ t('schemaGov.loadEr') }}
          </el-button>
        </div>
        <div v-if="erGraph" class="er-canvas-wrap">
          <VueFlow :nodes="erGraph.nodes || []" :edges="erGraph.edges || []" fit-view-on-init>
            <template #node-erTable="{ data }">
              <div class="er-node">
                <div class="er-node-title">{{ data.tableName }}</div>
                <div v-for="col in (data.columns || []).slice(0, 10)" :key="col.name" class="er-node-col">
                  <span>{{ col.primaryKey ? '🔑 ' : '' }}{{ col.name }}</span>
                  <span class="er-col-type">{{ col.type }}</span>
                </div>
              </div>
            </template>
          </VueFlow>
        </div>
      </el-tab-pane>
    </el-tabs>
  </div>
</template>

<script setup>
import { onMounted, ref } from 'vue'
import { VueFlow } from '@vue-flow/core'
import { ElMessage } from 'element-plus'
import { useI18n } from 'vue-i18n'
import { getSourceList } from '@/api/datasource'
import { getSchemaDictionary, getSchemaErGraph, runSchemaDiff } from '@/api/workbench'

const { t } = useI18n()

const activeTab = ref('diff')
const datasources = ref([])
const loading = ref(false)

const srcDatasourceId = ref(null)
const srcSchema = ref('')
const dstDatasourceId = ref(null)
const dstSchema = ref('')
const diffResult = ref(null)

const dictDatasourceId = ref(null)
const dictSchema = ref('')
const dictMarkdown = ref('')

const erDatasourceId = ref(null)
const erSchema = ref('')
const erGraph = ref(null)

function unwrap(res) {
  return res && typeof res === 'object' && 'code' in res && 'data' in res ? res.data : res
}

async function loadDatasources() {
  try {
    const res = await getSourceList({ page: 1, size: 100 }, { silent: true })
    const payload = unwrap(res)
    const records = payload?.records || payload || []
    datasources.value = Array.isArray(records) ? records : []
  } catch {
    datasources.value = []
  }
}

async function executeDiff() {
  if (!srcDatasourceId.value || !dstDatasourceId.value) {
    ElMessage.warning(t('schemaGov.selectBoth'))
    return
  }
  loading.value = true
  try {
    const res = await runSchemaDiff({
      sourceDatasourceId: srcDatasourceId.value,
      sourceSchema: srcSchema.value,
      targetDatasourceId: dstDatasourceId.value,
      targetSchema: dstSchema.value
    })
    diffResult.value = unwrap(res) || null
  } finally {
    loading.value = false
  }
}

async function loadDictionary() {
  if (!dictDatasourceId.value) return
  loading.value = true
  try {
    const res = await getSchemaDictionary({
      datasourceId: dictDatasourceId.value,
      schemaName: dictSchema.value,
      format: 'MARKDOWN'
    })
    const payload = unwrap(res)
    dictMarkdown.value = typeof payload === 'string' ? payload : (payload?.markdown || '')
  } finally {
    loading.value = false
  }
}

function downloadMarkdown() {
  const blob = new Blob([dictMarkdown.value], { type: 'text/markdown;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = 'data-dictionary.md'
  a.click()
  URL.revokeObjectURL(url)
}

async function loadErGraph() {
  if (!erDatasourceId.value) return
  loading.value = true
  try {
    const res = await getSchemaErGraph({
      datasourceId: erDatasourceId.value,
      schemaName: erSchema.value
    })
    erGraph.value = unwrap(res) || null
  } finally {
    loading.value = false
  }
}

onMounted(loadDatasources)
</script>

<style scoped>
.schema-governance {
  padding: 16px;
}
.gov-toolbar {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 12px;
}
.diff-summary {
  display: flex;
  gap: 8px;
}
.ddl-pre,
.markdown-preview {
  margin: 0;
  padding: 10px;
  background: var(--el-fill-color-light);
  border-radius: 6px;
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  font-size: 12px;
  white-space: pre-wrap;
}
.er-canvas-wrap {
  height: 520px;
  border: 1px solid var(--el-border-color-light);
  border-radius: 8px;
}
.er-node {
  min-width: 200px;
  background: var(--el-bg-color);
  border: 1px solid var(--el-border-color);
  border-radius: 6px;
  overflow: hidden;
  font-size: 12px;
}
.er-node-title {
  background: var(--el-color-primary-light-9);
  font-weight: 600;
  padding: 6px 10px;
  border-bottom: 1px solid var(--el-border-color-lighter);
}
.er-node-col {
  display: flex;
  justify-content: space-between;
  padding: 4px 10px;
  gap: 12px;
}
.er-col-type {
  color: var(--el-text-color-secondary);
}
</style>

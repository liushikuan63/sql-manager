<!--
  ProjectWizard.vue - 创建项目向导（4步流程）
  步骤：选数据源 → 勾选源库表 → 预览/调整目标DDL → 确认提交
-->
<template>
  <div class="project-wizard">
    <el-card shadow="never">
      <template #header>
        <div class="card-header">
          <span>创建迁移项目</span>
          <el-steps :active="currentStep" finish-status="success" style="margin-left: 40px; flex: 1">
            <el-step title="选择数据源" />
            <el-step title="选择表" />
            <el-step title="预览DDL" />
            <el-step title="确认提交" />
          </el-steps>
        </div>
      </template>

      <!-- 步骤1: 选择数据源 -->
      <div v-show="currentStep === 0" class="step-content">
        <el-form ref="step0FormRef" :model="form" :rules="step0Rules" label-width="120px">
          <el-form-item label="项目名称" prop="name">
            <el-input v-model="form.name" placeholder="请输入项目名称" style="width: 400px" />
          </el-form-item>
          <el-form-item label="源数据源" prop="srcSourceId">
            <el-select v-model="form.srcSourceId" placeholder="请选择源数据源" style="width: 400px" filterable @change="onSrcSourceChange">
              <el-option v-for="ds in sourceList" :key="ds.id" :label="`${ds.name} (${ds.dbType})`" :value="ds.id" />
            </el-select>
          </el-form-item>
          <el-form-item label="源 Schema" prop="srcSchema">
            <el-select v-model="form.srcSchema" placeholder="请选择源 Schema（可多选）" style="width: 400px" filterable
              multiple collapse-tags collapse-tags-tooltip
              :disabled="!form.srcSourceId" :loading="srcSchemaLoading" @change="onSrcSchemaChange">
              <el-option v-for="s in srcSchemaList" :key="s" :label="s" :value="s" />
            </el-select>
          </el-form-item>
          <el-form-item label="目标数据源" prop="destSourceId">
            <el-select v-model="form.destSourceId" placeholder="请选择目标数据源" style="width: 400px" filterable
              :disabled="!form.srcSourceId" @change="onDestSourceChange">
              <el-option v-for="ds in sourceList" :key="ds.id" :label="`${ds.name} (${ds.dbType})`" :value="ds.id" :disabled="ds.id === form.srcSourceId" />
            </el-select>
          </el-form-item>
          <el-form-item label="目标 Schema" prop="destSchema">
            <el-select v-model="form.destSchema" placeholder="请选择目标 Schema（可多选）" style="width: 400px" filterable
              multiple collapse-tags collapse-tags-tooltip
              :disabled="!form.destSourceId" :loading="destSchemaLoading">
              <el-option v-for="s in destSchemaList" :key="s" :label="s" :value="s" />
            </el-select>
          </el-form-item>
          <el-form-item label="迁移模式">
            <el-radio-group v-model="form.migrateMode">
              <el-radio v-for="opt in MIGRATE_MODE_OPTIONS" :key="opt.value" :value="opt.value">{{ opt.label }}</el-radio>
            </el-radio-group>
            <div class="strategy-hint">{{ migrateModeHint }}</div>
          </el-form-item>
          <el-form-item label="建表策略">
            <el-radio-group v-model="form.createTableStrategy" :disabled="form.migrateMode === 2">
              <el-radio v-for="opt in CREATE_TABLE_STRATEGY_OPTIONS" :key="opt.value" :value="opt.value">{{ opt.label }}</el-radio>
            </el-radio-group>
            <div class="strategy-hint">{{ createTableStrategyHint }}</div>
          </el-form-item>
          <el-form-item label="备注">
            <el-input v-model="form.description" type="textarea" :rows="3" style="width: 400px" placeholder="可选，描述本次迁移的目的" />
          </el-form-item>
        </el-form>
      </div>

      <!-- 步骤2: 选择表 -->
      <div v-show="currentStep === 1" class="step-content">
        <el-alert title="请勾选需要迁移的表，支持多选" type="info" :closable="false" style="margin-bottom: 16px" />
        <div style="margin-bottom: 12px; display: flex; align-items: center; gap: 12px">
          <span style="font-size: 13px; color: #606266">源 Schema：</span>
          <template v-if="form.srcSchema.length">
            <el-tag v-for="s in form.srcSchema" :key="s" size="small" type="info" style="margin-right: 4px">{{ s }}</el-tag>
          </template>
          <el-tag v-else size="small" type="info">全部</el-tag>
          <el-input v-model="tableSearch" placeholder="搜索表名" clearable style="width: 220px" size="small" />
          <span style="margin-left: auto; font-size: 13px; color: #909399">共 {{ filteredTableList.length }} 张表</span>
        </div>
        <el-table :data="filteredTableList" v-loading="tableLoading" @selection-change="onTableSelect" style="width: 100%" max-height="480">
          <el-table-column type="selection" width="55" />
          <el-table-column prop="tableName" label="表名" min-width="150" />
          <el-table-column prop="schema" label="Schema" width="120" />
          <el-table-column prop="remarks" label="备注" min-width="200" show-overflow-tooltip />
        </el-table>
        <el-empty v-if="!tableLoading && filteredTableList.length === 0" description="当前 Schema 下无表，请检查数据源配置或切换 Schema" />
      </div>

      <!-- 步骤3: 预览DDL -->
      <div v-show="currentStep === 2" class="step-content">
        <el-alert title="预览目标数据库 DDL，可选择不同表查看" type="info" :closable="false" style="margin-bottom: 16px" />
        <el-select v-model="previewTable" placeholder="选择要预览的表" style="margin-bottom: 16px; width: 300px" @change="loadDDLPreview">
          <el-option v-for="t in selectedTables" :key="t.tableName" :label="t.tableName" :value="t.tableName" />
        </el-select>
        <el-input v-model="ddlPreview" type="textarea" :rows="20" readonly style="font-family: 'Courier New', monospace; font-size: 13px" />
        <el-empty v-if="!previewTable" description="请选择一张表预览 DDL" />
      </div>

      <!-- 步骤4: 确认提交 -->
      <div v-show="currentStep === 3" class="step-content">
        <el-descriptions :column="1" border>
          <el-descriptions-item label="项目名称">{{ form.name }}</el-descriptions-item>
          <el-descriptions-item label="源数据源">{{ srcSourceName }}</el-descriptions-item>
          <el-descriptions-item label="源 Schema">{{ form.srcSchema.length ? form.srcSchema.join(', ') : '-' }}</el-descriptions-item>
          <el-descriptions-item label="目标数据源">{{ destSourceName }}</el-descriptions-item>
          <el-descriptions-item label="目标 Schema">{{ form.destSchema.length ? form.destSchema.join(', ') : '-' }}</el-descriptions-item>
          <el-descriptions-item label="迁移表数">{{ selectedTables.length }} 张</el-descriptions-item>
          <el-descriptions-item label="迁移模式">{{ migrateModeLabel(form.migrateMode) }}</el-descriptions-item>
          <el-descriptions-item label="建表策略">{{ form.migrateMode === 2 ? '不适用（仅数据模式不涉及建表）' : createTableStrategyLabel(form.createTableStrategy) }}</el-descriptions-item>
          <el-descriptions-item label="备注">{{ form.description || '-' }}</el-descriptions-item>
        </el-descriptions>
        <div style="margin-top: 16px">
          <h4>迁移表清单：</h4>
          <el-table :data="selectedTables" stripe size="small" style="margin-top: 8px">
            <el-table-column prop="tableName" label="表名" />
            <el-table-column prop="schema" label="Schema" />
          </el-table>
        </div>
      </div>

      <!-- 底部按钮（固定在可视区域） -->
      <div class="wizard-footer">
        <el-button v-if="currentStep > 0" @click="currentStep--">上一步</el-button>
        <el-button v-if="currentStep < 3" type="primary" @click="nextStep">下一步</el-button>
        <el-button v-if="currentStep === 3" type="primary" :loading="submitting" @click="submitProject">创建项目</el-button>
        <el-button @click="$router.back()">取消</el-button>
      </div>
    </el-card>
  </div>
</template>

<script setup>
/**
 * 创建项目向导 - 4步流程
 * 1. 选择数据源和基本信息
 * 2. 勾选要迁移的表
 * 3. 预览目标 DDL
 * 4. 确认并提交（创建项目 + 批量创建任务）
 */
import { ref, reactive, computed, onMounted } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { getSourceList, getSourceTables, getSourceSchemas } from '@/api/datasource'
import { createProject, previewDDL, batchCreateTasks } from '@/api/project'
import { MIGRATE_MODE_OPTIONS, CREATE_TABLE_STRATEGY_OPTIONS, migrateModeLabel, createTableStrategyLabel } from '@/constants'

/** 批量建任务的默认批次大小（行/批） */
const DEFAULT_BATCH_SIZE = 10000

const router = useRouter()
const currentStep = ref(0)
const tableLoading = ref(false)
const submitting = ref(false)
const sourceList = ref([])
const tableList = ref([])
const selectedTables = ref([])
const previewTable = ref('')
const ddlPreview = ref('')
const step0FormRef = ref(null)
const srcSchemaList = ref([])
const destSchemaList = ref([])
const srcSchemaLoading = ref(false)
const destSchemaLoading = ref(false)
const tableSearch = ref('')

const form = reactive({
  name: '',
  srcSourceId: null,
  destSourceId: null,
  srcSchema: [],      // 多选 Schema，存储为数组
  destSchema: [],     // 多选 Schema，存储为数组
  migrateMode: 3,     // 迁移模式: 1=仅结构 2=仅数据 3=结构+数据
  createTableStrategy: 1,  // 建表策略: 1=自动建表 2=覆盖建表 3=跳过建表 4=仅当不存在时建表（仅 migrateMode=1/3 时生效）
  conflictStrategy: 1, // 旧冲突策略（仅建表策略=自动建表且目标表已存在时作为兼容回退，默认跳过）
  description: ''
})

/** 根据搜索关键字过滤表列表 */
const filteredTableList = computed(() => {
  if (!tableSearch.value) return tableList.value
  const kw = tableSearch.value.toLowerCase()
  return tableList.value.filter(t => t.tableName.toLowerCase().includes(kw))
})

/** 步骤1 表单校验规则 */
const step0Rules = {
  name: [{ required: true, message: '请输入项目名称', trigger: 'blur' }],
  srcSourceId: [{ required: true, message: '请选择源数据源', trigger: 'change' }],
  destSourceId: [{ required: true, message: '请选择目标数据源', trigger: 'change' }]
}

const srcSourceName = computed(() => {
  const ds = sourceList.value.find(s => s.id === form.srcSourceId)
  return ds ? `${ds.name} (${ds.dbType})` : '-'
})

const destSourceName = computed(() => {
  const ds = sourceList.value.find(s => s.id === form.destSourceId)
  return ds ? `${ds.name} (${ds.dbType})` : '-'
})

/** 迁移模式选项说明 */
const migrateModeHint = computed(() => {
  const map = {
    1: '只执行建表 DDL，不迁移数据。',
    2: '跳过建表直接迁移数据，要求目标表已预先存在；此时建表策略不适用。',
    3: '先按建表策略处理目标表结构，再迁移数据。'
  }
  return map[form.migrateMode] || ''
})

/** 建表策略选项说明；仅数据迁移任务不涉及建表，策略自动被忽略 */
const createTableStrategyHint = computed(() => {
  if (form.migrateMode === 2) {
    return '仅数据模式不涉及建表，该策略将被忽略。'
  }
  const map = {
    1: '目标表不存在时自动创建；已存在时按旧冲突策略处理（默认跳过）。与旧冲突策略的关系：仅本选项下冲突策略才生效。',
    2: '无论目标表是否存在，均先 DROP 再 CREATE，确保结构与源端一致。注意：目标表原有数据将被清空！',
    3: '不执行任何 DDL，要求目标表已预先存在，直接进入数据迁移；目标表不存在时任务将报错。',
    4: 'IF NOT EXISTS 语义：目标表存在则跳过建表并保留原数据，不存在则自动创建。'
  }
  return map[form.createTableStrategy] || ''
})

onMounted(async () => {
  try {
    const res = await getSourceList({ page: 1, size: 100 })
    sourceList.value = res.records || []
  } catch (err) {
    // 错误提示已由 request.js 统一弹出
    console.error('加载数据源失败：', err)
  }
})

/** 根据数据源 ID 获取其 dbName，用于默认选中 Schema */
function getDbNameById(sourceId) {
  const ds = sourceList.value.find(s => s.id === sourceId)
  return ds ? ds.dbName : ''
}

/** 源数据源变更时，加载 Schema 列表，默认选中 dbName */
async function onSrcSourceChange() {
  tableList.value = []
  selectedTables.value = []
  srcSchemaList.value = []
  form.srcSchema = []
  if (form.srcSourceId) {
    srcSchemaLoading.value = true
    try {
      const res = await getSourceSchemas(form.srcSourceId)
      srcSchemaList.value = res || []
      // 默认选中数据库名对应的 Schema
      const dbName = getDbNameById(form.srcSourceId)
      if (dbName && srcSchemaList.value.includes(dbName)) {
        form.srcSchema = [dbName]
      }
    } catch (err) {
      // 错误提示已由 request.js 统一弹出
      console.error('获取源 Schema 列表失败：', err)
    } finally {
      srcSchemaLoading.value = false
    }
  }
}

/** 源 Schema 变更时，重新加载表清单 */
async function onSrcSchemaChange() {
  tableList.value = []
  selectedTables.value = []
  if (form.srcSourceId) {
    await loadTables()
  }
}

/** 目标数据源变更时，加载 Schema 列表，默认选中 dbName */
async function onDestSourceChange() {
  destSchemaList.value = []
  form.destSchema = []
  if (form.destSourceId) {
    destSchemaLoading.value = true
    try {
      const res = await getSourceSchemas(form.destSourceId)
      destSchemaList.value = res || []
      // 默认选中数据库名对应的 Schema
      const dbName = getDbNameById(form.destSourceId)
      if (dbName && destSchemaList.value.includes(dbName)) {
        form.destSchema = [dbName]
      }
    } catch (err) {
      // 错误提示已由 request.js 统一弹出
      console.error('获取目标 Schema 列表失败：', err)
    } finally {
      destSchemaLoading.value = false
    }
  }
}

/** 根据当前源数据源和 Schema 加载表清单（支持多 Schema） */
async function loadTables() {
  tableLoading.value = true
  try {
    const schemaParam = form.srcSchema.length > 0 ? form.srcSchema.join(',') : undefined
    const res = await getSourceTables(form.srcSourceId, schemaParam)
    tableList.value = res || []
  } catch (err) {
    // 错误提示已由 request.js 统一弹出
    console.error('获取表清单失败：', err)
  } finally {
    tableLoading.value = false
  }
}

function onTableSelect(selection) {
  selectedTables.value = selection
}

/** 步骤前进校验 */
async function nextStep() {
  if (currentStep.value === 0) {
    const valid = await step0FormRef.value.validate().catch(() => false)
    if (!valid) return
    if (form.srcSourceId === form.destSourceId) {
      ElMessage.warning('源数据源和目标数据源不能相同')
      return
    }
    // 进入步骤2时自动加载表（如果还没加载过）
    if (tableList.value.length === 0 && form.srcSourceId) {
      await loadTables()
    }
  }
  if (currentStep.value === 1) {
    if (selectedTables.value.length === 0) {
      ElMessage.warning('请至少选择一张表')
      return
    }
  }
  currentStep.value++
}

/** 加载 DDL 预览 */
async function loadDDLPreview() {
  if (!previewTable.value) return
  try {
    const destDs = sourceList.value.find(s => s.id === form.destSourceId)
    // 找到当前预览表所属的 schema，或使用第一个选中的 schema
    const selectedTable = selectedTables.value.find(t => t.tableName === previewTable.value)
    const schema = selectedTable?.schema || (form.srcSchema.length > 0 ? form.srcSchema[0] : '')
    const res = await previewDDL({
      sourceId: form.srcSourceId,
      tableName: previewTable.value,
      destDbType: destDs?.dbType || 'MYSQL',
      schema
    })
    ddlPreview.value = res
  } catch (err) {
    // 预览失败：在预览区展示降级文案（接口错误提示已由 request.js 弹出）
    ddlPreview.value = '-- DDL预览失败（源数据源可能不可达）'
  }
}

/** 提交创建项目 + 批量创建任务 */
async function submitProject() {
  submitting.value = true
  try {
    // 将多选 Schema 数组转为逗号分隔字符串存储
    const srcSchemaStr = form.srcSchema.join(',')
    const destSchemaStr = form.destSchema.join(',')

    // 1. 创建项目
    const project = await createProject({
      name: form.name,
      srcSourceId: form.srcSourceId,
      destSourceId: form.destSourceId,
      srcSchema: srcSchemaStr,
      destSchema: destSchemaStr,
      createTableStrategy: form.createTableStrategy,
      conflictStrategy: form.conflictStrategy,
      description: form.description
    })

    // 2. 为每张选中的表创建迁移任务，每张表保留其所属 schema
    const destSchemaFirst = form.destSchema.length > 0 ? form.destSchema[0] : ''
    const taskList = selectedTables.value.map(table => ({
      srcSchema: table.schema || srcSchemaStr,
      srcTable: table.tableName,
      destSchema: destSchemaFirst,
      destTable: table.tableName,
      migrateMode: form.migrateMode,
      batchSize: DEFAULT_BATCH_SIZE
    }))
    await batchCreateTasks(project.id, taskList)

    ElMessage.success('项目创建成功，已生成 ' + taskList.length + ' 个迁移任务')
    router.push('/project')
  } catch (err) {
    // 错误提示已由 request.js 统一弹出（含后端具体原因），避免双重弹窗
    console.error('创建项目失败：', err)
  } finally {
    submitting.value = false
  }
}
</script>

<style scoped>
.project-wizard { padding: 0; padding-bottom: 80px; }
.card-header { display: flex; align-items: center; font-size: 16px; font-weight: 600; gap: 16px; }
.step-content { padding: 20px 0; min-height: 300px; }
.strategy-hint { font-size: 12px; color: #909399; line-height: 1.6; margin-top: 4px; max-width: 560px; }
.wizard-footer {
  position: fixed;
  bottom: 0;
  left: 0;
  right: 0;
  z-index: 100;
  background: #fff;
  padding: 16px 0;
  text-align: center;
  border-top: 2px solid #e4e7ed;
  box-shadow: 0 -2px 8px rgba(0, 0, 0, 0.06);
}
</style>

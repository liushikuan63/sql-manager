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
            <el-input v-model="form.name" placeholder="请输入项目名称" class="wizard-field" />
          </el-form-item>
          <el-form-item label="源数据源" prop="srcSourceId">
            <el-select v-model="form.srcSourceId" placeholder="请选择源数据源" class="wizard-field" filterable @change="onSrcSourceChange">
              <el-option v-for="ds in sourceList" :key="ds.id" :label="`${ds.name} (${ds.dbType})`" :value="ds.id" />
            </el-select>
          </el-form-item>
          <el-form-item label="源 Schema" prop="srcSchema">
            <el-select v-model="form.srcSchema" placeholder="请选择源 Schema（可多选）" class="wizard-field" filterable
              multiple collapse-tags collapse-tags-tooltip
              :disabled="!form.srcSourceId" :loading="srcSchemaLoading" @change="onSrcSchemaChange">
              <el-option v-for="s in srcSchemaList" :key="s" :label="s" :value="s" />
            </el-select>
          </el-form-item>
          <el-form-item label="目标数据源" prop="destSourceId">
            <el-select v-model="form.destSourceId" placeholder="请选择目标数据源" class="wizard-field" filterable
              :disabled="!form.srcSourceId" @change="onDestSourceChange">
              <el-option v-for="ds in sourceList" :key="ds.id" :label="`${ds.name} (${ds.dbType})`" :value="ds.id" :disabled="ds.id === form.srcSourceId" />
            </el-select>
          </el-form-item>
          <el-form-item label="目标 Schema" prop="destSchema">
            <el-select v-model="form.destSchema" placeholder="请选择目标 Schema（可多选）" class="wizard-field" filterable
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
            <el-input v-model="form.description" type="textarea" :rows="3" class="wizard-field" placeholder="可选，描述本次迁移的目的" />
          </el-form-item>
        </el-form>
      </div>

      <!-- 步骤2: 选择表 -->
      <div v-show="currentStep === 1" class="step-content">
        <el-alert title="请勾选需要迁移的表，支持多选；搜索筛选不会丢失已勾选的记录" type="info" :closable="false" style="margin-bottom: 16px" />
        <div style="margin-bottom: 12px; display: flex; align-items: center; gap: 12px">
          <span style="font-size: 13px; color: var(--el-text-color-regular)">源 Schema：</span>
          <template v-if="form.srcSchema.length">
            <el-tag v-for="s in form.srcSchema" :key="s" size="small" type="info" style="margin-right: 4px">{{ s }}</el-tag>
          </template>
          <el-tag v-else size="small" type="info">全部</el-tag>
          <el-input v-model="tableSearch" placeholder="按表名搜索（模糊匹配）" clearable style="width: 240px" size="small" />
          <template v-if="selectedTables.length > 0">
            <el-badge :value="selectedTables.length" type="primary">
              <el-button size="small" @click="clearTableSelection">清空已选</el-button>
            </el-badge>
          </template>
          <el-button v-if="isRenderLimited" size="small" type="warning" plain @click="selectAllTables">
            全选全部 {{ filteredTableList.length }} 张
          </el-button>
          <el-button size="small" type="primary" plain :disabled="selectedTables.length === 0" @click="openBatchTimeDialog">
            批量设置时间窗口
          </el-button>
          <span style="font-size: 13px; color: var(--el-text-color-secondary)">
            已配时间窗口 {{ timeConfiguredCount }} 张
          </span>
          <span style="margin-left: auto; font-size: 13px; color: var(--el-text-color-secondary)">
            共 {{ filteredTableList.length }} 张表<template v-if="isRenderLimited">，当前界面仅勾选展示前 {{ TABLE_RENDER_LIMIT }} 张，「全选全部」可将 {{ filteredTableList.length }} 张全部纳入</template>
          </span>
        </div>
        <el-table ref="tableSelRef" :data="displayTableList" v-loading="tableLoading" @selection-change="onTableSelect" style="width: 100%" max-height="480" :row-key="tableRowKey">
          <el-table-column type="selection" width="55" reserve-selection />
          <el-table-column prop="tableName" label="表名" min-width="150" />
          <el-table-column prop="schema" label="Schema" width="120" />
          <el-table-column prop="remarks" label="备注" min-width="200" show-overflow-tooltip />
          <el-table-column label="时间迁移" width="200">
            <template #default="{ row }">
              <template v-if="getTimeConfig(row)">
                <el-tooltip placement="top" :content="timeConfigTooltip(row)">
                  <el-tag size="small" type="warning" style="cursor: pointer" @click="openTimeDialog(row)">{{ timeConfigSummary(row) }}</el-tag>
                </el-tooltip>
                <el-button link type="danger" size="small" @click="clearTimeConfig(row)">清除</el-button>
              </template>
              <template v-else>
                <el-tag size="small" type="info">整表</el-tag>
                <el-button link type="primary" size="small" @click="openTimeDialog(row)">设置</el-button>
              </template>
            </template>
          </el-table-column>
        </el-table>
        <el-empty v-if="!tableLoading && filteredTableList.length === 0" description="当前 Schema 下无表，请检查数据源配置或切换 Schema" />
      </div>

      <!-- 步骤3: 预览DDL -->
      <div v-show="currentStep === 2" class="step-content">
        <el-alert title="预览目标数据库 DDL，可选择不同表查看" type="info" :closable="false" style="margin-bottom: 16px" />
        <el-select v-model="previewTable" placeholder="选择要预览的表" class="preview-select" @change="loadDDLPreview">
          <el-option v-for="t in selectedTables" :key="t.tableName" :label="t.tableName" :value="t.tableName" />
        </el-select>
        <el-alert v-if="previewError" title="DDL 预览失败" :description="previewError" type="error" show-icon
          style="margin-top: 12px" closable @close="previewError = ''">
          <el-button link type="danger" @click="loadDDLPreview">重新预览</el-button>
        </el-alert>
        <el-input v-else v-model="ddlPreview" v-loading="previewLoading" type="textarea" :rows="20" readonly
          class="ddl-preview" />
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
        <el-alert
          v-if="submitError"
          type="error"
          show-icon
          :closable="true"
          title="项目提交未完成"
          :description="submitError"
          style="margin-top: 16px"
          @close="submitError = ''"
        />
        <div style="margin-top: 16px">
          <h4>迁移表清单：</h4>
          <el-alert v-if="selectedTables.length" :title="timeWindowSummary" type="info" :closable="false"
            style="margin-bottom: 8px" />
          <el-table :data="selectedTables" stripe size="small" style="margin-top: 8px" max-height="320">
            <el-table-column prop="tableName" label="表名" />
            <el-table-column prop="schema" label="Schema" />
            <el-table-column label="时间迁移" width="260">
              <template #default="{ row }">
                <el-tag v-if="getTimeConfig(row)" size="small" type="warning">{{ timeConfigSummary(row) }}</el-tag>
                <el-tag v-else size="small" type="info">整表</el-tag>
              </template>
            </el-table-column>
          </el-table>
        </div>
      </div>

      <!-- v3.23：时间窗口配置对话框（单表/批量共用） -->
      <el-dialog
        v-model="timeDialog.visible"
        :title="timeDialog.mode === 'batch' ? `批量设置时间窗口（${selectedTables.length} 张表）` : `设置时间窗口 - ${timeDialog.table}`"
        width="520px"
        append-to-body
      >
        <el-form label-width="90px">
          <el-form-item label="时间字段">
            <el-select
              v-model="timeDialog.timeField"
              placeholder="选择或输入时间字段列名（留空=整表迁移）"
              style="width: 100%"
              filterable
              allow-create
              default-first-option
              clearable
              :loading="timeDialog.fieldLoading"
            >
              <el-option v-for="f in timeDialog.fieldOptions" :key="f" :label="f" :value="f" />
            </el-select>
            <div class="strategy-hint">候选字段读取自源表的时间/日期类型列；字段名须为合法标识符</div>
          </el-form-item>
          <el-form-item label="开始时间">
            <el-date-picker v-model="timeDialog.timeStart" type="datetime" placeholder="开始时间（含，可只设结束）"
              style="width: 100%" value-format="YYYY-MM-DD HH:mm:ss" />
          </el-form-item>
          <el-form-item label="结束时间">
            <el-date-picker v-model="timeDialog.timeEnd" type="datetime" placeholder="结束时间（含，可只设开始）"
              style="width: 100%" value-format="YYYY-MM-DD HH:mm:ss" />
          </el-form-item>
        </el-form>
        <div class="strategy-hint" style="margin-left: 90px">
          仅迁移「时间字段」在 [开始, 结束] 区间内的数据；清空字段则整表迁移。
          <template v-if="timeDialog.mode === 'batch'">确认后将覆盖全部选中表的既有配置。</template>
        </div>
        <div class="strategy-hint" style="margin-left: 90px; color: var(--el-color-warning)">
          性能提示：Oracle/达梦大表建议「时间字段」为源库索引首列，系统将自动启用时间游标走索引范围扫描（提速可达千倍）。
          若未建索引将退化为 ROWID 全表扫描，速度明显下降。可先在源库执行
          <code>CREATE INDEX idx_xxx ON 表名(时间字段)</code> 后重新启动任务加速。
        </div>
        <template #footer>
          <el-button @click="timeDialog.visible = false">取消</el-button>
          <el-button type="primary" @click="applyTimeDialog">确定</el-button>
        </template>
      </el-dialog>

      <!-- v3.24：批量设置时间窗口（逐表列出默认真实时间列，可逐表修改） -->
      <el-dialog
        v-model="batchDialog.visible"
        :title="`批量设置时间窗口（${batchDialog.rows.length} 张表）`"
        width="880px"
        append-to-body
      >
        <div class="strategy-hint" style="margin-bottom: 12px">
          已按每张表探测源库真实时间列并设为默认「时间字段」（留空=该表整表迁移）；时间范围统一按行填写（可留空）。
          提交时将以本列表为准逐表写入配置，杜绝把不存在的列批量套到所有表。
        </div>
        <div class="strategy-hint" style="margin-bottom: 12px; color: var(--el-color-warning)">
          性能提示：大表时间迁移依赖「时间字段」上的源库索引，未建索引将退化为 ROWID 全表扫描（明显变慢）。
          建议在源库为所选时间列创建索引（如 <code>CREATE INDEX idx_t ON 表(时间列)</code>）后迁移。
        </div>
        <el-table :data="batchDialog.rows" size="small" max-height="420" style="width: 100%" :row-key="tableRowKey">
          <el-table-column prop="tableName" label="表名" min-width="200" show-overflow-tooltip />
          <el-table-column label="时间字段（默认真实时间列，可修改）" min-width="230">
            <template #default="{ row }">
              <el-select v-model="row.timeField" size="small" filterable allow-create default-first-option clearable
                :loading="row.loading" placeholder="整表 / 选择或输入" style="width: 100%">
                <el-option v-for="f in row.fieldOptions" :key="f" :label="f" :value="f" />
              </el-select>
            </template>
          </el-table-column>
          <el-table-column label="开始时间" width="165">
            <template #default="{ row }">
              <el-date-picker v-model="row.timeStart" type="datetime" size="small" value-format="YYYY-MM-DD HH:mm:ss"
                placeholder="开始（含）" style="width: 100%" />
            </template>
          </el-table-column>
          <el-table-column label="结束时间" width="165">
            <template #default="{ row }">
              <el-date-picker v-model="row.timeEnd" type="datetime" size="small" value-format="YYYY-MM-DD HH:mm:ss"
                placeholder="结束（含）" style="width: 100%" />
            </template>
          </el-table-column>
        </el-table>
        <template #footer>
          <el-button @click="batchDialog.visible = false">取消</el-button>
          <el-button type="primary" @click="applyBatchTimeDialog">确定</el-button>
        </template>
      </el-dialog>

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
import { ref, reactive, computed, onMounted, nextTick, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { getSourceList, getSourceTables, getSourceSchemas, getSourceTimeFields } from '@/api/datasource'
import { createProject, previewDDL, batchCreateTasks, deleteProject } from '@/api/project'
import { MIGRATE_MODE_OPTIONS, CREATE_TABLE_STRATEGY_OPTIONS, migrateModeLabel, createTableStrategyLabel } from '@/constants'
import { getErrorMessage } from '@/utils/error'

/** 批量建任务的默认批次大小（行/批） */
const DEFAULT_BATCH_SIZE = 10000

/** 表格渲染上限：源库表过多时截断展示，避免一次性挂载大量 DOM 卡顿（可搜索缩小范围） */
const TABLE_RENDER_LIMIT = 500

const router = useRouter()
const currentStep = ref(0)
const tableLoading = ref(false)
const submitting = ref(false)
const sourceList = ref([])
const tableList = ref([])
const selectedTables = ref([])
const previewTable = ref('')
const ddlPreview = ref('')
const previewLoading = ref(false)
const previewError = ref('')
const submitError = ref('')
const step0FormRef = ref(null)
const srcSchemaList = ref([])
const destSchemaList = ref([])
const srcSchemaLoading = ref(false)
const destSchemaLoading = ref(false)
const tableSearch = ref('')
const tableSelRef = ref(null)
let syncingVisibleTableSelection = false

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

// ========== v3.23：每表独立时间窗口配置 ==========
/**
 * 每张表可独立配置按时间范围迁移（timeField ∈ [timeStart, timeEnd] 闭区间，留空=整表）。
 * 配置以 tableRowKey（schema.tableName）为键存储，提交任务时逐表带入；
 * 支持「批量设置时间窗口」把同一配置一次性应用到全部选中表（同构表场景）。
 */
const tableTimeConfigs = reactive(new Map())

/** 时间窗口配置对话框状态（单表/批量共用） */
const timeDialog = reactive({
  visible: false,
  mode: 'single',      // single=单表 | batch=批量应用到选中表
  targetKey: '',       // single 时的行键
  schema: '',
  table: '',
  timeField: '',
  timeStart: '',
  timeEnd: '',
  fieldOptions: [],    // 时间字段下拉候选（读取自源表时间/日期类型列）
  fieldLoading: false
})

/** v3.24：批量设置时间窗口——逐表列出默认真实时间列（可逐表修改），行结构见 openBatchTimeDialog */
const batchDialog = reactive({
  visible: false,
  rows: []   // [{ key, schema, tableName, timeField, timeStart, timeEnd, fieldOptions, loading }]
})

/** 已配置时间窗口的表数量（工具栏提示） */
const timeConfiguredCount = computed(() => selectedTables.value.filter(t => getTimeConfig(t)).length)

/**
 * v3.31.3：确认页时间窗口摘要——统计已配置时间窗口 / 整表迁移数量，
 * 并提示闭区间边界与大表索引性能注意事项，帮助用户提交前自查。
 */
const timeWindowSummary = computed(() => {
  const total = selectedTables.value.length
  const withTime = selectedTables.value.filter(t => getTimeConfig(t)).length
  const full = total - withTime
  const parts = [`已配置时间窗口 ${withTime} 张，整表迁移 ${full} 张`]
  if (withTime) {
    parts.push('时间范围均为闭区间 [开始, 结束]')
    parts.push('大表请确保时间字段已建源库索引，否则将退化为全表扫描变慢')
  }
  return parts.join('；')
})

/** 读取某表的时间窗口配置（未配置返回 null） */
function getTimeConfig(row) {
  return tableTimeConfigs.get(tableRowKey(row)) || null
}

/** 表格/确认页的配置摘要（紧凑展示） */
function timeConfigSummary(row) {
  const c = getTimeConfig(row)
  if (!c) return '整表'
  const range = c.timeStart || c.timeEnd ? `${c.timeStart || '…'} ~ ${c.timeEnd || '…'}` : '不限时间'
  return `${c.timeField} ${range}`
}

/** 配置完整提示（tooltip） */
function timeConfigTooltip(row) {
  const c = getTimeConfig(row)
  if (!c) return ''
  return `仅迁移 ${c.timeField} 在 [${c.timeStart || '-∞'}, ${c.timeEnd || '+∞'}] 内的数据`
}

/** 加载源表的时间字段候选（后端按 JDBC 类型 + 源类型名识别时间/日期列，失败降级为空可手输） */
async function loadTimeFieldOptions(schema, table) {
  timeDialog.fieldOptions = []
  timeDialog.fieldLoading = true
  try {
    const res = await getSourceTimeFields(form.srcSourceId, schema, table)
    timeDialog.fieldOptions = res || []
  } catch (err) {
    console.error('获取时间字段失败：', err)
  } finally {
    timeDialog.fieldLoading = false
  }
}

/** 单表打开配置对话框（带入既有配置） */
function openTimeDialog(row) {
  const existing = getTimeConfig(row) || { timeField: '', timeStart: '', timeEnd: '' }
  timeDialog.mode = 'single'
  timeDialog.targetKey = tableRowKey(row)
  timeDialog.schema = row.schema || ''
  timeDialog.table = row.tableName
  timeDialog.timeField = existing.timeField
  timeDialog.timeStart = existing.timeStart
  timeDialog.timeEnd = existing.timeEnd
  timeDialog.visible = true
  loadTimeFieldOptions(timeDialog.schema, timeDialog.table)
}

/** v3.24：批量打开配置对话框——逐表探测源库真实时间列作为默认字段（可逐表修改），杜绝把不存在的列套到所有表 */
async function openBatchTimeDialog() {
  if (selectedTables.value.length === 0) {
    ElMessage.warning('请先勾选要应用的表')
    return
  }
  const selected = selectedTables.value
  batchDialog.rows = selected.map(t => {
    const existing = getTimeConfig(t)
    return {
      key: tableRowKey(t),
      schema: t.schema || '',
      tableName: t.tableName,
      timeField: existing?.timeField || '',   // 已有配置沿用，否则待探测默认
      timeStart: existing?.timeStart || '',
      timeEnd: existing?.timeEnd || '',
      fieldOptions: [],
      loading: true
    }
  })
  batchDialog.visible = true
  // 并行预取每张表的时间列候选，默认取首列（真实时间列）
  await Promise.all(batchDialog.rows.map(async row => {
    try {
      const opts = (await getSourceTimeFields(form.srcSourceId, row.schema, row.tableName)) || []
      row.fieldOptions = opts
      if (!row.timeField && opts.length) {
        row.timeField = opts[0]
      }
    } catch (err) {
      console.error('获取时间字段失败：', err)
    } finally {
      row.loading = false
    }
  }))
}

/** v3.24：确认应用批量配置——逐表写入 tableTimeConfigs（该项全空=清除回整表） */
function applyBatchTimeDialog() {
  for (const row of batchDialog.rows) {
    const field = (row.timeField || '').trim()
    if (field && !/^[A-Za-z0-9_$]+$/.test(field)) {
      ElMessage.warning(`表 ${row.tableName} 的时间字段名非法（仅字母/数字/下划线/$）`)
      return
    }
    if (!field && (row.timeStart || row.timeEnd)) {
      ElMessage.warning(`表 ${row.tableName} 已填时间范围但未指定时间字段，请填写字段或清空时间`)
      return
    }
    // v3.31.3：校验时间范围合法性（开始 > 结束 时后端条件恒假，任务会被误判为空表跳过）
    if (field && row.timeStart && row.timeEnd && row.timeStart > row.timeEnd) {
      ElMessage.warning(`表 ${row.tableName} 的开始时间不能晚于结束时间`)
      return
    }
    const config = field
      ? { timeField: field, timeStart: row.timeStart || '', timeEnd: row.timeEnd || '' }
      : null
    if (config) {
      tableTimeConfigs.set(row.key, config)
    } else {
      tableTimeConfigs.delete(row.key)
    }
  }
  batchDialog.visible = false
  ElMessage.success(`已应用到 ${batchDialog.rows.length} 张表`)
}

/** 确认应用：单表写入该表配置；批量覆盖全部选中表配置（三项全空=清除回整表） */
function applyTimeDialog() {
  const field = (timeDialog.timeField || '').trim()
  const start = timeDialog.timeStart || ''
  const end = timeDialog.timeEnd || ''
  if (field && !/^[A-Za-z0-9_$]+$/.test(field)) {
    ElMessage.warning('时间字段名须为合法标识符（字母/数字/下划线/$）')
    return
  }
  if (!field && (start || end)) {
    ElMessage.warning('已填时间范围但未指定时间字段，请填写字段或清空时间')
    return
  }
  // v3.31.3：校验时间范围合法性（开始 > 结束 时后端条件恒假，任务会被误判为空表跳过）
  if (field && start && end && start > end) {
    ElMessage.warning('开始时间不能晚于结束时间')
    return
  }
  const config = field ? { timeField: field, timeStart: start, timeEnd: end } : null
  if (timeDialog.mode === 'single') {
    if (config) {
      tableTimeConfigs.set(timeDialog.targetKey, config)
    } else {
      tableTimeConfigs.delete(timeDialog.targetKey)
    }
  } else {
    selectedTables.value.forEach(t => {
      const key = tableRowKey(t)
      if (config) {
        tableTimeConfigs.set(key, { ...config })
      } else {
        tableTimeConfigs.delete(key)
      }
    })
  }
  timeDialog.visible = false
  ElMessage.success(timeDialog.mode === 'batch'
    ? `已将时间窗口应用到 ${selectedTables.value.length} 张表`
    : `已设置 ${timeDialog.table} 的时间窗口`)
}

/** 清除某表的时间窗口配置（回整表迁移） */
function clearTimeConfig(row) {
  tableTimeConfigs.delete(tableRowKey(row))
}

/** 根据搜索关键字过滤表列表 */
const filteredTableList = computed(() => {
  if (!tableSearch.value) return tableList.value
  const kw = tableSearch.value.toLowerCase()
  return tableList.value.filter(t => t.tableName.toLowerCase().includes(kw))
})

/** 实际渲染的表清单：超过渲染上限时截断，避免一次性挂载大量 DOM 造成卡顿 */
const displayTableList = computed(() => filteredTableList.value.slice(0, TABLE_RENDER_LIMIT))

/** 是否因超出渲染上限而截断展示 */
const isRenderLimited = computed(() => filteredTableList.value.length > TABLE_RENDER_LIMIT)

/** 表行唯一键：schema.tableName（配合 reserve-selection 保证搜索/翻页不丢勾选） */
function tableRowKey(row) {
  return `${row.schema || ''}.${row.tableName}`
}

/** 一键清空全部已选（含因搜索被隐藏但被 reserve-selection 保留的勾选） */
async function clearTableSelection() {
  selectedTables.value = []
  await nextTick()
  tableSelRef.value?.clearSelection()
}

/** v3.24：全选全部 N 张表——表清单超出渲染上限（TABLE_RENDER_LIMIT）时表头全选仅选中展示的前 N 张，
 *  直接按过滤后的全表集纳入选中。可见行还需同步给 el-table，否则下一次勾选
 *  selection-change 会覆盖掉未挂载行的业务选择集，造成静默漏迁。 */
function selectAllTables() {
  if (!isRenderLimited.value) {
    tableSelRef.value?.toggleAllSelection()
    return
  }
  ElMessageBox.confirm(
    `确认全选全部 ${filteredTableList.value.length} 张表？界面仅展示前 ${TABLE_RENDER_LIMIT} 张，全选将把完整清单全部纳入迁移。`,
    '全选全部表',
    { confirmButtonText: '确认全选', cancelButtonText: '取消', type: 'warning' }
  ).then(async () => {
    selectedTables.value = [...filteredTableList.value]
    await syncVisibleTableSelection()
    ElMessage.success(`已全选全部 ${selectedTables.value.length} 张表`)
  }).catch(() => {})
}

/** 将业务选择集投射到当前可见表格，搜索/截断切换后仍能正确显示选中状态。 */
async function syncVisibleTableSelection() {
  await nextTick()
  if (!tableSelRef.value) return
  const selectedKeys = new Set(selectedTables.value.map(tableRowKey))
  syncingVisibleTableSelection = true
  try {
    displayTableList.value.forEach(row => {
      tableSelRef.value.toggleRowSelection(row, selectedKeys.has(tableRowKey(row)))
    })
  } finally {
    syncingVisibleTableSelection = false
  }
}

// reserve-selection 只会记住组件实际处理过的行；用户改变搜索范围时，补齐当前
// 可见行的选择状态，避免“全选全部”后的已选行看起来未勾选。
watch(displayTableList, () => {
  syncVisibleTableSelection()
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
  await nextTick()
  tableSelRef.value?.clearSelection()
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
  if (syncingVisibleTableSelection) return

  const selectedByKey = new Map(selectedTables.value.map(row => [tableRowKey(row), row]))
  const visibleKeys = new Set(displayTableList.value.map(tableRowKey))
  // 当前回调只代表已渲染行；先替换它们的状态，保留被搜索或渲染上限隐藏的已选表。
  visibleKeys.forEach(key => selectedByKey.delete(key))
  selection.forEach(row => selectedByKey.set(tableRowKey(row), row))
  selectedTables.value = tableList.value.filter(row => selectedByKey.has(tableRowKey(row)))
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
    // 先切到步骤2：立即展示表格加载中（v-loading），再异步拉取表清单，
    // 避免表多/库慢时长时间卡在步骤1没有任何反馈
    currentStep.value++
    if (tableList.value.length === 0 && form.srcSourceId) {
      await loadTables()
    }
    return
  }
  if (currentStep.value === 1 && selectedTables.value.length === 0) {
    ElMessage.warning('请至少选择一张表')
    return
  }
  currentStep.value++
}

/** 加载 DDL 预览 */
async function loadDDLPreview() {
  if (!previewTable.value) return
  previewLoading.value = true
  previewError.value = ''
  try {
    const destDs = sourceList.value.find(s => s.id === form.destSourceId)
    const selectedTable = selectedTables.value.find(t => t.tableName === previewTable.value)
    const schema = selectedTable?.schema || (form.srcSchema.length > 0 ? form.srcSchema[0] : '')
    const res = await previewDDL({
      sourceId: form.srcSourceId,
      tableName: previewTable.value,
      destDbType: destDs?.dbType || 'MYSQL',
      schema
    }, { silent: true })
    ddlPreview.value = res
  } catch (err) {
    previewError.value = err?.message || '源数据源可能不可达，请检查连接配置后重试'
    ddlPreview.value = ''
  } finally {
    previewLoading.value = false
  }
}

/** 提交创建项目 + 批量创建任务 */
async function submitProject() {
  submitting.value = true
  submitError.value = ''
  let createdProject = null
  try {
    // 将多选 Schema 数组转为逗号分隔字符串存储
    const srcSchemaStr = form.srcSchema.join(',')
    const destSchemaStr = form.destSchema.join(',')

    // 1. 创建项目
    createdProject = await createProject({
      name: form.name,
      srcSourceId: form.srcSourceId,
      destSourceId: form.destSourceId,
      srcSchema: srcSchemaStr,
      destSchema: destSchemaStr,
      createTableStrategy: form.createTableStrategy,
      conflictStrategy: form.conflictStrategy,
      description: form.description
    }, { silent: true })

    // 2. 为每张选中的表创建迁移任务，每张表保留其所属 schema；
    //    v3.23：时间窗口按每表独立配置带入（批量应用过的表配置相同，未配置的整表迁移）
    const destSchemaFirst = form.destSchema.length > 0 ? form.destSchema[0] : ''
    const taskList = selectedTables.value.map(table => {
      const tc = getTimeConfig(table)
      return {
        srcSchema: table.schema || srcSchemaStr,
        srcTable: table.tableName,
        destSchema: destSchemaFirst,
        destTable: table.tableName,
        migrateMode: form.migrateMode,
        batchSize: DEFAULT_BATCH_SIZE,
        timeField: tc?.timeField || undefined,
        timeStart: tc?.timeStart || undefined,
        timeEnd: tc?.timeEnd || undefined
      }
    })
    await batchCreateTasks(createdProject.id, taskList, { silent: true })

    ElMessage.success('项目创建成功，已生成 ' + taskList.length + ' 个迁移任务')
    router.push('/project')
  } catch (err) {
    const originalMessage = getErrorMessage(err, '迁移任务创建失败')
    if (createdProject?.id) {
      try {
        // 两步调用无法共享后端事务；任务创建失败时尽力删除刚创建的项目，避免遗留无任务项目。
        await deleteProject(createdProject.id, { silent: true })
        submitError.value = `迁移任务创建失败：${originalMessage}。已自动回滚刚创建的项目，可修正配置后重新提交。`
      } catch (rollbackErr) {
        submitError.value = `迁移任务创建失败：${originalMessage}。项目 ID ${createdProject.id} 可能已创建但未生成完整任务，自动回滚失败，请到项目列表人工核查。`
        console.error('创建项目后的补偿回滚失败：', rollbackErr)
      }
    } else {
      submitError.value = `创建项目失败：${originalMessage}`
    }
    console.error('创建项目失败：', err)
  } finally {
    submitting.value = false
  }
}
</script>

<style scoped>
.project-wizard { padding: 0; padding-bottom: 100px; }
.card-header { display: flex; align-items: center; font-size: 16px; font-weight: 600; gap: 16px; }
.step-content { padding: 20px 0; min-height: 300px; }
.wizard-field,
.preview-select { width: 400px; }
.ddl-preview { font-family: 'Courier New', monospace; font-size: 13px; margin-top: 12px; }
.strategy-hint { font-size: 12px; color: #909399; line-height: 1.6; margin-top: 4px; max-width: 560px; }
.wizard-footer {
  position: fixed;
  bottom: 0;
  left: 0;
  right: 0;
  z-index: 100;
  background: var(--el-bg-color);
  padding: 16px 0 calc(16px + env(safe-area-inset-bottom));
  text-align: center;
  border-top: 1px solid var(--el-border-color-lighter);
  box-shadow: 0 -2px 8px rgba(0, 0, 0, 0.06);
}

@media (max-width: 767px) {
  .card-header {
    align-items: flex-start;
    flex-direction: column;
    gap: 12px;
  }

  .card-header .el-steps {
    margin-left: 0 !important;
    width: 100%;
  }

  .step-content :deep(.el-form-item__label) {
    width: 100% !important;
    text-align: left;
  }

  .step-content :deep(.el-form-item__content) {
    margin-left: 0 !important;
  }

  .wizard-field,
  .preview-select {
    width: 100%;
    max-width: 400px;
  }

  .step-content > div[style*="display: flex"] {
    flex-wrap: wrap;
  }

  .step-content > div[style*="display: flex"] > span:last-child {
    width: 100%;
    margin-left: 0 !important;
  }

  .wizard-footer {
    padding-left: 12px;
    padding-right: 12px;
    display: flex;
    justify-content: center;
    flex-wrap: wrap;
    gap: 8px;
  }
}
</style>

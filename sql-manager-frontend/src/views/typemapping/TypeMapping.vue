<!--
  TypeMapping.vue - 类型映射规则管理页
  功能：分页列表、按源/目标库类型搜索、方向覆盖快捷筛选、新增/编辑/删除（系统规则只读）
  规则匹配逻辑：源库+目标库+源类型 → 目标类型，优先级数值越大越先匹配（后端处理）
-->
<template>
  <section class="type-mapping" aria-labelledby="type-mapping-title">
    <header class="workbench-heading">
      <h1 id="type-mapping-title">{{ t('routes.typeMapping') }}</h1>
      <el-button v-if="userStore.canOperate" type="primary" @click="openDialog()">
        <el-icon aria-hidden="true"><Plus /></el-icon>{{ t('typeMapping.add') }}
      </el-button>
    </header>
    <el-card shadow="never">
      <form role="search" class="workbench-filters" :aria-label="t('routes.typeMapping')" @submit.prevent="handleSearch">
        <el-select v-model="searchParams.srcDbType" :aria-label="t('typeMapping.sourceDatabase')" :placeholder="t('typeMapping.sourceDatabase')" clearable @change="handleSearch">
          <el-option v-for="opt in dbTypeOptions" :key="opt.value" :label="opt.label" :value="opt.value" />
        </el-select>
        <el-select v-model="searchParams.destDbType" :aria-label="t('typeMapping.targetDatabase')" :placeholder="t('typeMapping.targetDatabase')" clearable @change="handleSearch">
          <el-option v-for="opt in dbTypeOptions" :key="opt.value" :label="opt.label" :value="opt.value" />
        </el-select>
        <el-button native-type="submit"><el-icon aria-hidden="true"><Search /></el-icon>{{ t('common.search') }}</el-button>
      </form>
    </el-card>

    <!-- 方向覆盖快捷筛选：默认仅聚合已配置方向，避免 306 格零值墙；可一键展开全量矩阵 -->
    <el-card shadow="never" class="direction-card">
      <div class="direction-header">
        <div class="direction-header-main">
          <span class="direction-title">{{ t('typeMapping.directionMatrix') }}</span>
          <el-tag size="small" type="info" effect="plain">
            {{ t('typeMapping.configuredCount', { count: configuredDirectionTotal }) }}
          </el-tag>
          <span class="direction-hint">{{ t('typeMapping.directionHint') }}</span>
        </div>
        <div class="direction-header-actions">
          <el-button v-if="searchParams.srcDbType || searchParams.destDbType" link size="small" @click="clearDirectionFilter">
            {{ t('typeMapping.clearFilter') }}
          </el-button>
          <el-button link type="primary" size="small" data-testid="toggle-all-directions" @click="showAllDirections = !showAllDirections">
            {{ showAllDirections ? t('typeMapping.onlyConfigured') : t('typeMapping.showAllMatrix') }}
          </el-button>
        </div>
      </div>
      <div v-if="visibleDirectionRows.length" class="direction-grid">
        <div v-for="row in visibleDirectionRows" :key="row.src.value" class="direction-row">
          <span class="direction-source">{{ row.src.label }}</span>
          <el-tooltip
            v-for="dest in row.dests"
            :key="dest.value"
            :content="t('typeMapping.directionTooltip', { count: dest.count })"
            placement="top"
          >
            <button
              type="button"
              class="direction-cell"
              :aria-pressed="isCurrentDirection(row.src.value, dest.value)"
              :class="{ 'is-selected': isCurrentDirection(row.src.value, dest.value), 'is-empty': dest.count === 0 }"
              @click="selectDirection(row.src.value, dest.value)"
            >
              <span class="direction-cell-label">{{ dest.label }}</span>
              <span class="direction-cell-count">{{ dest.count }}</span>
            </button>
          </el-tooltip>
        </div>
      </div>
      <p v-else class="direction-empty-hint">{{ t('typeMapping.noConfiguredDirections') }}</p>
    </el-card>

    <!-- 规则列表 -->
    <el-card shadow="never">
      <el-table v-table-scroll="t('routes.typeMapping')" :data="tableData" v-loading="loading" stripe>
        <el-table-column prop="id" label="ID" width="80" />
        <el-table-column prop="srcDbType" :label="t('typeMapping.sourceDatabase')" width="100">
          <template #default="{ row }">{{ dbTypeLabel(row.srcDbType) }}</template>
        </el-table-column>
        <el-table-column prop="destDbType" :label="t('typeMapping.targetDatabase')" width="100">
          <template #default="{ row }">{{ dbTypeLabel(row.destDbType) }}</template>
        </el-table-column>
        <el-table-column prop="srcType" :label="t('typeMapping.sourceType')" min-width="150" />
        <el-table-column prop="destType" :label="t('typeMapping.targetType')" min-width="150" />
        <el-table-column prop="priority" :label="t('typeMapping.priority')" width="80" />
        <el-table-column :label="t('typeMapping.type')" width="80">
          <template #default="{ row }">
            <!-- 系统内置规则不可编辑/删除，仅展示 -->
            <el-tag v-if="row.isSystem" type="info" size="small">{{ t('typeMapping.system') }}</el-tag>
            <el-tag v-else type="success" size="small">{{ t('typeMapping.custom') }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column :label="t('common.operation')" width="160" fixed="right">
          <template #default="{ row }">
            <el-button v-if="userStore.canOperate && !row.isSystem" link type="primary" size="small" @click="openDialog(row)">{{ t('common.edit') }}</el-button>
            <el-button v-if="userStore.canOperate && !row.isSystem" link type="danger" size="small" @click="handleDelete(row)">{{ t('common.delete') }}</el-button>
          </template>
        </el-table-column>
        <template #empty>
          <el-empty v-if="!loading && !loadError" :description="t('typeMapping.empty')" :image-size="72" />
        </template>
      </el-table>
      <el-pagination
        v-if="total > 0"
        v-model:current-page="searchParams.page"
        v-model:page-size="searchParams.size"
        :total="total"
        :page-sizes="[10, 20, 50]"
        :pager-count="isMobile ? 5 : 7"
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
        :title="t('typeMapping.loadFailed')"
        style="margin-top: 12px"
      >
        <template #default>
          <span class="load-error-detail">{{ loadError }}</span>
          <el-button size="small" type="danger" plain @click="loadData">{{ t('common.reload') }}</el-button>
        </template>
      </el-alert>
    </el-card>

    <!-- 新增/编辑规则弹窗 -->
    <el-dialog class="workbench-form-dialog" v-if="userStore.canOperate" v-model="dialogVisible" :title="isEdit ? t('typeMapping.edit') : t('typeMapping.add')" width="500px">
      <el-form ref="formRef" :model="editForm" :rules="formRules" label-position="top">
        <el-form-item :label="t('typeMapping.sourceDatabase')" prop="srcDbType">
          <el-select v-model="editForm.srcDbType" style="width: 100%">
            <el-option v-for="opt in dbTypeOptions" :key="opt.value" :label="opt.label" :value="opt.value" />
          </el-select>
        </el-form-item>
        <el-form-item :label="t('typeMapping.targetDatabase')" prop="destDbType">
          <el-select v-model="editForm.destDbType" style="width: 100%">
            <el-option v-for="opt in dbTypeOptions" :key="opt.value" :label="opt.label" :value="opt.value" />
          </el-select>
        </el-form-item>
        <el-form-item :label="t('typeMapping.sourceType')" prop="srcType">
          <el-input v-model="editForm.srcType" :placeholder="t('typeMapping.sourceTypePlaceholder')" />
        </el-form-item>
        <el-form-item :label="t('typeMapping.targetType')" prop="destType">
          <el-input v-model="editForm.destType" :placeholder="t('typeMapping.targetTypePlaceholder')" />
        </el-form-item>
        <el-form-item :label="t('typeMapping.priority')">
          <el-input-number v-model="editForm.priority" :min="100" :max="999" :step="100" />
          <div class="priority-hint">{{ t('typeMapping.priorityHint') }}</div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">{{ t('common.cancel') }}</el-button>
        <el-button type="primary" :loading="submitting" @click="handleSubmit">{{ t('common.confirm') }}</el-button>
      </template>
    </el-dialog>
  </section>
</template>

<script setup>
/**
 * 类型映射规则管理页
 * 职责：规则分页展示、按源/目标库类型筛选、方向覆盖矩阵快捷筛选、自定义规则的新增/编辑/删除
 * 注意：系统内置规则（isSystem=true）后端禁止修改，前端同时隐藏操作按钮双保险
 */
import { ref, reactive, computed, inject, onMounted } from 'vue'
import { useI18n } from 'vue-i18n'
import { useUserStore } from '@/stores/user'
import { ElMessage } from 'element-plus'
import {
  getTypeMappingList,
  getTypeMappingDirectionSummary,
  createTypeMapping,
  updateTypeMapping,
  deleteTypeMapping
} from '@/api/typeMapping'
import { getDbTypeOptions, dbTypeLabel as getDbTypeLabel } from '@/constants'
import { confirmDanger } from '@/utils/confirm'

const loading = ref(false)
const userStore = useUserStore()
const { t } = useI18n()
const isMobile = inject('isMobile', false)
const dbTypeOptions = computed(() => getDbTypeOptions(t))
const loadError = ref('') // 加载失败原因（区分“无数据”与“请求失败”）
const submitting = ref(false)
const tableData = ref([])
const total = ref(0)
const dialogVisible = ref(false)
const isEdit = ref(false)
const editId = ref(null)
const formRef = ref(null)
const DEFAULT_CUSTOM_PRIORITY = 400
/** 方向规则条数：键为 `SRC->DEST`，数据来自运行时规则快照 */
const directionCounts = ref({})
const showAllDirections = ref(false)

const searchParams = reactive({ srcDbType: '', destDbType: '', page: 1, size: 10 })
const editForm = reactive({ srcDbType: 'MYSQL', destDbType: 'MYSQL', srcType: '', destType: '', priority: DEFAULT_CUSTOM_PRIORITY })

/** 表单校验规则：四个关键字段必填，防止提交空规则 */
const formRules = computed(() => ({
  srcDbType: [{ required: true, message: t('typeMapping.sourceDatabaseRequired'), trigger: 'change' }],
  destDbType: [{ required: true, message: t('typeMapping.targetDatabaseRequired'), trigger: 'change' }],
  srcType: [{ required: true, message: t('typeMapping.sourceTypeRequired'), trigger: 'blur' }],
  destType: [{ required: true, message: t('typeMapping.targetTypeRequired'), trigger: 'blur' }]
}))

function dbTypeLabel(value) {
  return getDbTypeLabel(value, t)
}

/** 某个源库除自身外的目标列：附规则条数，0 条表示尚无内置规则 */
function destOptions(srcDbType) {
  return dbTypeOptions.value
    .filter(opt => opt.value !== srcDbType)
    .map(opt => ({
      value: opt.value,
      label: opt.label,
      count: directionCounts.value[`${srcDbType}->${opt.value}`] || 0
    }))
}

const configuredDirectionTotal = computed(() =>
  Object.values(directionCounts.value).filter(count => Number(count) > 0).length
)

const visibleDirectionRows = computed(() => {
  const rows = []
  for (const src of dbTypeOptions.value) {
    const dests = destOptions(src.value)
    const filtered = showAllDirections.value ? dests : dests.filter(item => item.count > 0 || isCurrentDirection(src.value, item.value))
    if (filtered.length > 0) rows.push({ src, dests: filtered })
  }
  return rows
})

function clearDirectionFilter() {
  searchParams.srcDbType = ''
  searchParams.destDbType = ''
  handleSearch()
}

function isCurrentDirection(srcDbType, destDbType) {
  return searchParams.srcDbType === srcDbType && searchParams.destDbType === destDbType
}

/** 点击矩阵格子：同一格再次点击即取消筛选，否则填入源/目标并回到第一页 */
function selectDirection(srcDbType, destDbType) {
  if (isCurrentDirection(srcDbType, destDbType)) {
    searchParams.srcDbType = ''
    searchParams.destDbType = ''
  } else {
    searchParams.srcDbType = srcDbType
    searchParams.destDbType = destDbType
  }
  handleSearch()
}

function handleSearch() {
  searchParams.page = 1
  loadData()
}

/** 加载方向覆盖条数（失败只影响矩阵展示，不阻塞规则列表） */
async function loadDirections() {
  try {
    const res = await getTypeMappingDirectionSummary({ silent: true })
    const counts = {}
    for (const item of res || []) {
      if (item?.srcDbType && item?.destDbType) {
        counts[`${item.srcDbType}->${item.destDbType}`] = item.ruleCount || 0
      }
    }
    directionCounts.value = counts
  } catch (err) {
    console.error('加载类型映射方向覆盖失败：', err)
    directionCounts.value = {}
  }
}

/** 加载规则列表（分页 + 筛选） */
async function loadData() {
  loading.value = true
  loadError.value = ''
  try {
    const res = await getTypeMappingList(searchParams, { silent: true })
    tableData.value = res.records || []
    total.value = res.total || 0
  } catch (err) {
    console.error('加载类型映射失败：', err)
    tableData.value = []
    total.value = 0
    loadError.value = err?.message || t('common.unknownError')
  } finally {
    loading.value = false
  }
}

/** 打开新增/编辑弹窗：编辑时用行数据回填，新增时沿用当前筛选方向或恢复默认值 */
function openDialog(row) {
  if (!userStore.canOperate) return
  isEdit.value = !!row
  editId.value = row?.id || null
  if (row) {
    Object.assign(editForm, { srcDbType: row.srcDbType, destDbType: row.destDbType, srcType: row.srcType, destType: row.destType, priority: row.priority })
  } else {
    Object.assign(editForm, {
      srcDbType: searchParams.srcDbType || 'MYSQL',
      destDbType: searchParams.destDbType || 'MYSQL',
      srcType: '',
      destType: '',
      priority: DEFAULT_CUSTOM_PRIORITY
    })
  }
  dialogVisible.value = true
}

/** 提交新增/编辑：先走表单校验，submitting 防重复点击，成功后刷新列表与矩阵 */
async function handleSubmit() {
  if (!userStore.canOperate) return
  const valid = await formRef.value.validate().catch(() => false)
  if (!valid || !userStore.canOperate) return

  submitting.value = true
  try {
    if (isEdit.value) {
      await updateTypeMapping(editId.value, editForm)
      ElMessage.success(t('common.updated'))
    } else {
      await createTypeMapping(editForm)
      ElMessage.success(t('common.created'))
    }
    dialogVisible.value = false
    await Promise.all([loadDirections(), loadData()])
  } catch (err) {
    // 错误提示已由 request.js 统一弹出，此处仅记录日志避免双重弹窗
    console.error('保存类型映射失败：', err)
  } finally {
    submitting.value = false
  }
}

/** 删除规则（危险操作：二次确认后执行，取消静默返回） */
async function handleDelete(row) {
  if (!userStore.canOperate) return
  const confirmed = await confirmDanger(t('typeMapping.deleteConfirm', { source: row.srcType, target: row.destType }), {
    title: t('typeMapping.deleteTitle'),
    confirmText: t('common.delete')
  })
  if (!confirmed || !userStore.canOperate) return
  try {
    await deleteTypeMapping(row.id)
    ElMessage.success(t('common.deleted'))
    await Promise.all([loadDirections(), loadData()])
  } catch (err) {
    console.error('删除类型映射失败：', err)
  }
}

onMounted(() => {
  loadDirections()
  loadData()
})
</script>

<style scoped>
.type-mapping { display: flex; flex-direction: column; gap: 16px; }
.type-mapping .workbench-heading { margin-bottom: 0; }
.type-mapping .workbench-heading .el-icon { margin-inline-end: 6px; }
.priority-hint { font-size: 12px; color: var(--el-text-color-secondary); line-height: 1.5; margin-top: 4px; }

.direction-header { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 8px 16px; margin-bottom: 14px; }
.direction-header-main { display: flex; align-items: center; flex-wrap: wrap; gap: 8px 12px; }
.direction-header-actions { display: flex; align-items: center; gap: 8px; }
.direction-title { font-weight: 600; }
.direction-hint { font-size: 12px; color: var(--el-text-color-secondary); }
.direction-empty-hint { margin: 0; font-size: 13px; color: var(--el-text-color-secondary); }
.direction-grid { display: flex; flex-direction: column; gap: 8px; }
.direction-row { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.direction-source { width: 96px; font-size: 14px; color: var(--el-text-color-regular); flex: none; }
.direction-cell {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  min-height: 32px;
  padding: 4px 8px;
  border: 1px solid var(--workbench-control-border);
  border-radius: 4px;
  background: var(--workbench-panel);
  font-size: 12px;
  color: var(--el-text-color-primary);
  cursor: pointer;
  transition: border-color 0.15s, background-color 0.15s;
}
.direction-cell:hover { border-color: var(--el-color-primary); color: var(--el-color-primary); }
.direction-cell.is-selected { border-color: var(--el-color-primary); color: var(--el-color-primary); background: var(--el-color-primary-light-9); }
.direction-cell.is-empty { color: var(--el-text-color-secondary); }
.direction-cell-count { font-variant-numeric: tabular-nums; }
</style>

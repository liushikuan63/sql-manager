<!--
  TypeMapping.vue - 类型映射规则管理页
  功能：分页列表、按源/目标库类型搜索、新增/编辑/删除（系统规则只读）
  规则匹配逻辑：源库+目标库+源类型 → 目标类型，优先级数值越小越先匹配（后端处理）
-->
<template>
  <div class="type-mapping">
    <!-- 搜索栏 -->
    <el-card shadow="never" class="search-card">
      <el-row :gutter="16" align="middle">
        <el-col :span="5">
          <el-select v-model="searchParams.srcDbType" placeholder="源库类型" clearable @change="loadData">
            <el-option v-for="opt in DB_TYPE_OPTIONS" :key="opt.value" :label="opt.label" :value="opt.value" />
          </el-select>
        </el-col>
        <el-col :span="5">
          <el-select v-model="searchParams.destDbType" placeholder="目标库类型" clearable @change="loadData">
            <el-option v-for="opt in DB_TYPE_OPTIONS" :key="opt.value" :label="opt.label" :value="opt.value" />
          </el-select>
        </el-col>
        <el-col :span="4">
          <el-button type="primary" @click="loadData"><el-icon><Search /></el-icon> 查询</el-button>
        </el-col>
        <el-col :span="10" style="text-align: right">
          <el-button type="primary" @click="openDialog()"><el-icon><Plus /></el-icon> 新增规则</el-button>
        </el-col>
      </el-row>
    </el-card>

    <!-- 规则列表 -->
    <el-card shadow="never">
      <el-table :data="tableData" v-loading="loading" stripe>
        <el-table-column prop="id" label="ID" width="80" />
        <el-table-column prop="srcDbType" label="源库" width="100" />
        <el-table-column prop="destDbType" label="目标库" width="100" />
        <el-table-column prop="srcType" label="源类型" min-width="150" />
        <el-table-column prop="destType" label="目标类型" min-width="150" />
        <el-table-column prop="priority" label="优先级" width="80" />
        <el-table-column label="类型" width="80">
          <template #default="{ row }">
            <!-- 系统内置规则不可编辑/删除，仅展示 -->
            <el-tag v-if="row.isSystem" type="info" size="small">系统</el-tag>
            <el-tag v-else type="success" size="small">自定义</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="160" fixed="right">
          <template #default="{ row }">
            <el-button v-if="!row.isSystem" link type="primary" size="small" @click="openDialog(row)">编辑</el-button>
            <el-button v-if="!row.isSystem" link type="danger" size="small" @click="handleDelete(row)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
      <el-pagination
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
        title="类型映射规则加载失败"
        :description="loadError"
        style="margin-bottom: 12px"
      >
        <template #default>
          <el-button size="small" type="danger" plain @click="loadData">重新加载</el-button>
        </template>
      </el-alert>
      <el-empty v-else-if="!loading && tableData.length === 0" description="暂无映射规则，可新增规则" />
    </el-card>

    <!-- 新增/编辑规则弹窗 -->
    <el-dialog v-model="dialogVisible" :title="isEdit ? '编辑规则' : '新增规则'" width="500px">
      <el-form ref="formRef" :model="editForm" :rules="formRules" label-width="100px">
        <el-form-item label="源库类型" prop="srcDbType">
          <el-select v-model="editForm.srcDbType" style="width: 100%">
            <el-option v-for="opt in DB_TYPE_OPTIONS" :key="opt.value" :label="opt.label" :value="opt.value" />
          </el-select>
        </el-form-item>
        <el-form-item label="目标库类型" prop="destDbType">
          <el-select v-model="editForm.destDbType" style="width: 100%">
            <el-option v-for="opt in DB_TYPE_OPTIONS" :key="opt.value" :label="opt.label" :value="opt.value" />
          </el-select>
        </el-form-item>
        <el-form-item label="源类型" prop="srcType">
          <el-input v-model="editForm.srcType" placeholder="如 VARCHAR2、bigint" />
        </el-form-item>
        <el-form-item label="目标类型" prop="destType">
          <el-input v-model="editForm.destType" placeholder="如 VARCHAR、bigint" />
        </el-form-item>
        <el-form-item label="优先级">
          <el-input-number v-model="editForm.priority" :min="100" :max="999" :step="100" />
          <div class="priority-hint">数值越小越先匹配，建议新规则使用较大值避免覆盖系统规则</div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="submitting" @click="handleSubmit">确定</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
/**
 * 类型映射规则管理页
 * 职责：规则分页展示、按源/目标库类型筛选、自定义规则的新增/编辑/删除
 * 注意：系统内置规则（isSystem=true）后端禁止修改，前端同时隐藏操作按钮双保险
 */
import { ref, reactive, onMounted } from 'vue'
import { ElMessage } from 'element-plus'
import { getTypeMappingList, createTypeMapping, updateTypeMapping, deleteTypeMapping } from '@/api/typeMapping'
import { DB_TYPE_OPTIONS } from '@/constants'
import { confirmDanger } from '@/utils/confirm'

const loading = ref(false)
const loadError = ref('') // 加载失败原因（区分“无数据”与“请求失败”）
const submitting = ref(false)
const tableData = ref([])
const total = ref(0)
const dialogVisible = ref(false)
const isEdit = ref(false)
const editId = ref(null)
const formRef = ref(null)

const searchParams = reactive({ srcDbType: '', destDbType: '', page: 1, size: 10 })
const editForm = reactive({ srcDbType: 'MYSQL', destDbType: 'MYSQL', srcType: '', destType: '', priority: 100 })

/** 表单校验规则：四个关键字段必填，防止提交空规则 */
const formRules = {
  srcDbType: [{ required: true, message: '请选择源库类型', trigger: 'change' }],
  destDbType: [{ required: true, message: '请选择目标库类型', trigger: 'change' }],
  srcType: [{ required: true, message: '请输入源类型', trigger: 'blur' }],
  destType: [{ required: true, message: '请输入目标类型', trigger: 'blur' }]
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
    loadError.value = err?.message || '未知错误'
  } finally {
    loading.value = false
  }
}

/** 打开新增/编辑弹窗：编辑时用行数据回填，新增时恢复默认值 */
function openDialog(row) {
  isEdit.value = !!row
  editId.value = row?.id || null
  if (row) {
    Object.assign(editForm, { srcDbType: row.srcDbType, destDbType: row.destDbType, srcType: row.srcType, destType: row.destType, priority: row.priority })
  } else {
    Object.assign(editForm, { srcDbType: 'MYSQL', destDbType: 'MYSQL', srcType: '', destType: '', priority: 100 })
  }
  dialogVisible.value = true
}

/** 提交新增/编辑：先走表单校验，submitting 防重复点击，成功后刷新列表 */
async function handleSubmit() {
  const valid = await formRef.value.validate().catch(() => false)
  if (!valid) return

  submitting.value = true
  try {
    if (isEdit.value) {
      await updateTypeMapping(editId.value, editForm)
      ElMessage.success('更新成功')
    } else {
      await createTypeMapping(editForm)
      ElMessage.success('创建成功')
    }
    dialogVisible.value = false
    loadData()
  } catch (err) {
    // 错误提示已由 request.js 统一弹出，此处仅记录日志避免双重弹窗
    console.error('保存类型映射失败：', err)
  } finally {
    submitting.value = false
  }
}

/** 删除规则（危险操作：二次确认后执行，取消静默返回） */
async function handleDelete(row) {
  const confirmed = await confirmDanger(`确认删除规则「${row.srcType} → ${row.destType}」？`, {
    title: '删除确认',
    confirmText: '删除'
  })
  if (!confirmed) return
  try {
    await deleteTypeMapping(row.id)
    ElMessage.success('删除成功')
    loadData()
  } catch (err) {
    console.error('删除类型映射失败：', err)
  }
}

onMounted(() => { loadData() })
</script>

<style scoped>
.type-mapping { display: flex; flex-direction: column; gap: 16px; }
.search-card :deep(.el-card__body) { padding-bottom: 0; }
.priority-hint { font-size: 12px; color: #909399; line-height: 1.5; margin-top: 4px; }
</style>

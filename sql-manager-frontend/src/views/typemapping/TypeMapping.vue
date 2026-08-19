<!--
  TypeMapping.vue - 类型映射规则管理
  功能：分页列表、搜索、新增/编辑/删除
-->
<template>
  <div class="type-mapping">
    <el-card shadow="never" class="search-card">
      <el-row :gutter="16" align="middle">
        <el-col :span="5">
          <el-select v-model="searchParams.srcDbType" placeholder="源库类型" clearable @change="loadData">
            <el-option label="MySQL" value="MYSQL" /><el-option label="Oracle" value="ORACLE" />
            <el-option label="PostgreSQL" value="POSTGRESQL" /><el-option label="瀚高" value="HIGHGO" />
            <el-option label="达梦" value="DAMENG" /><el-option label="SQL Server" value="SQLSERVER" />
          </el-select>
        </el-col>
        <el-col :span="5">
          <el-select v-model="searchParams.destDbType" placeholder="目标库类型" clearable @change="loadData">
            <el-option label="MySQL" value="MYSQL" /><el-option label="Oracle" value="ORACLE" />
            <el-option label="PostgreSQL" value="POSTGRESQL" /><el-option label="瀚高" value="HIGHGO" />
            <el-option label="达梦" value="DAMENG" /><el-option label="SQL Server" value="SQLSERVER" />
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
      <el-pagination v-model:current-page="searchParams.page" v-model:page-size="searchParams.size" :total="total" :page-sizes="[10, 20, 50]" layout="total, sizes, prev, pager, next" style="margin-top: 16px; justify-content: flex-end" @size-change="loadData" @current-change="loadData" />
    </el-card>

    <el-dialog v-model="dialogVisible" :title="isEdit ? '编辑规则' : '新增规则'" width="500px">
      <el-form :model="editForm" label-width="100px">
        <el-form-item label="源库类型"><el-select v-model="editForm.srcDbType" style="width: 100%"><el-option label="MySQL" value="MYSQL" /><el-option label="Oracle" value="ORACLE" /><el-option label="PostgreSQL" value="POSTGRESQL" /><el-option label="瀚高" value="HIGHGO" /><el-option label="达梦" value="DAMENG" /><el-option label="SQL Server" value="SQLSERVER" /></el-select></el-form-item>
        <el-form-item label="目标库类型"><el-select v-model="editForm.destDbType" style="width: 100%"><el-option label="MySQL" value="MYSQL" /><el-option label="Oracle" value="ORACLE" /><el-option label="PostgreSQL" value="POSTGRESQL" /><el-option label="瀚高" value="HIGHGO" /><el-option label="达梦" value="DAMENG" /><el-option label="SQL Server" value="SQLSERVER" /></el-select></el-form-item>
        <el-form-item label="源类型"><el-input v-model="editForm.srcType" /></el-form-item>
        <el-form-item label="目标类型"><el-input v-model="editForm.destType" /></el-form-item>
        <el-form-item label="优先级"><el-input-number v-model="editForm.priority" :min="100" :max="999" :step="100" /></el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="submitting" @click="handleSubmit">确定</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, reactive, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { getTypeMappingList, createTypeMapping, updateTypeMapping, deleteTypeMapping } from '@/api/typeMapping'

const loading = ref(false); const submitting = ref(false)
const tableData = ref([]); const total = ref(0)
const dialogVisible = ref(false); const isEdit = ref(false); const editId = ref(null)
const searchParams = reactive({ srcDbType: '', destDbType: '', page: 1, size: 10 })
const editForm = reactive({ srcDbType: 'MYSQL', destDbType: 'MYSQL', srcType: '', destType: '', priority: 100 })

async function loadData() {
  loading.value = true
  try { const res = await getTypeMappingList(searchParams); tableData.value = res.records || []; total.value = res.total || 0 }
  catch (err) { console.error(err) } finally { loading.value = false }
}

function openDialog(row) {
  isEdit.value = !!row; editId.value = row?.id || null
  if (row) Object.assign(editForm, { srcDbType: row.srcDbType, destDbType: row.destDbType, srcType: row.srcType, destType: row.destType, priority: row.priority })
  else Object.assign(editForm, { srcDbType: 'MYSQL', destDbType: 'MYSQL', srcType: '', destType: '', priority: 100 })
  dialogVisible.value = true
}

async function handleSubmit() {
  submitting.value = true
  try {
    if (isEdit.value) { await updateTypeMapping(editId.value, editForm); ElMessage.success('更新成功') }
    else { await createTypeMapping(editForm); ElMessage.success('创建成功') }
    dialogVisible.value = false; loadData()
  } catch (err) { ElMessage.error('操作失败') } finally { submitting.value = false }
}

async function handleDelete(row) {
  try { await ElMessageBox.confirm(`确认删除该规则？`, '删除确认', { type: 'warning' }); await deleteTypeMapping(row.id); ElMessage.success('删除成功'); loadData() }
  catch (err) { if (err !== 'cancel') ElMessage.error('删除失败') }
}

onMounted(() => { loadData() })
</script>

<style scoped>
.type-mapping { display: flex; flex-direction: column; gap: 16px; }
.search-card :deep(.el-card__body) { padding-bottom: 0; }
</style>

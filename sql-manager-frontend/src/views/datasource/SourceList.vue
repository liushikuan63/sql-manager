<!--
  SourceList.vue - 数据源管理页面
  功能：分页列表、搜索、新增/编辑/删除、测试连接
-->
<template>
  <div class="source-list">
    <el-card shadow="never" class="search-card">
      <el-row :gutter="16" align="middle">
        <el-col :span="5">
          <el-input v-model="searchParams.name" placeholder="数据源名称" clearable @clear="loadData" />
        </el-col>
        <el-col :span="5">
          <el-select v-model="searchParams.dbType" placeholder="数据库类型" clearable @change="handleSearch">
            <el-option v-for="opt in DB_TYPE_OPTIONS" :key="opt.value" :label="opt.label" :value="opt.value" />
          </el-select>
        </el-col>
        <el-col :span="4">
          <el-button type="primary" @click="handleSearch"><el-icon><Search /></el-icon> 查询</el-button>
        </el-col>
        <el-col :span="10" style="text-align: right">
          <el-button type="primary" @click="openDialog()"><el-icon><Plus /></el-icon> 新增数据源</el-button>
        </el-col>
      </el-row>
    </el-card>

    <el-card shadow="never" class="table-card">
      <el-table :data="tableData" v-loading="loading" stripe>
        <el-table-column prop="id" label="ID" width="80" />
        <el-table-column prop="name" label="名称" min-width="120" />
        <el-table-column prop="dbType" label="类型" width="120">
          <template #default="{ row }">
            <el-tag size="small">{{ row.dbType }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="连接信息" min-width="200">
          <template #default="{ row }">
            {{ row.host }}:{{ row.port }}/{{ row.dbName }}
          </template>
        </el-table-column>
        <el-table-column prop="username" label="用户名" width="120" />
        <el-table-column prop="createTime" label="创建时间" width="180" />
        <el-table-column label="操作" width="310" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" :loading="testingId === row.id" @click="testConn(row)">测试连接</el-button>
            <el-button link type="primary" size="small" @click="openDialog(row)">编辑</el-button>
            <el-button link type="primary" size="small" :loading="copyingId === row.id" @click="handleCopy(row)">复制</el-button>
            <el-button link type="danger" size="small" @click="handleDelete(row)">删除</el-button>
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
        title="数据源列表加载失败"
        :description="loadError"
        style="margin-bottom: 12px"
      >
        <template #default>
          <el-button size="small" type="danger" plain @click="loadData">重新加载</el-button>
        </template>
      </el-alert>
      <el-empty v-else-if="!loading && tableData.length === 0" description="暂无数据源，点击右上角新增" />
    </el-card>

    <!-- 新增/编辑对话框 -->
    <el-dialog v-model="dialogVisible" :title="isEdit ? '编辑数据源' : '新增数据源'" width="520px" destroy-on-close>
      <el-form ref="formRef" :model="editForm" :rules="formRules" label-width="100px">
        <el-form-item label="名称" prop="name">
          <el-input v-model="editForm.name" placeholder="请输入数据源名称" />
        </el-form-item>
        <el-form-item label="数据库类型" prop="dbType">
          <el-select v-model="editForm.dbType" style="width: 100%" @change="onDbTypeChange">
            <el-option v-for="opt in DB_TYPE_OPTIONS" :key="opt.value" :label="opt.label" :value="opt.value" />
          </el-select>
        </el-form-item>
        <el-form-item label="主机" prop="host">
          <el-input v-model="editForm.host" placeholder="IP 地址或域名" />
        </el-form-item>
        <el-form-item label="端口" prop="port">
          <el-input-number v-model="editForm.port" :min="1" :max="65535" style="width: 100%" />
        </el-form-item>
        <el-form-item label="数据库名" prop="dbName">
          <el-input v-model="editForm.dbName" placeholder="数据库名 / SID" />
        </el-form-item>
        <el-form-item label="用户名" prop="username">
          <el-input v-model="editForm.username" placeholder="连接用户名" />
        </el-form-item>
        <el-form-item label="密码" prop="password">
          <el-input v-model="editForm.password" type="password" show-password :placeholder="isEdit ? '留空则不修改' : '连接密码'" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="warning" :loading="dialogTesting" @click="handleTestConnection">测试连接</el-button>
        <el-button type="primary" :loading="submitting" @click="handleSubmit">确定</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
/**
 * 数据源管理页
 * 支持 CRUD + 测试连接 + 表单校验
 */
import { ref, reactive, computed, onMounted } from 'vue'
import { ElMessage } from 'element-plus'
import { getSourceList, createSource, updateSource, deleteSource, testConnection, testConnectionById, copySource } from '@/api/datasource'
import { DB_TYPE_OPTIONS, DB_DEFAULT_PORTS } from '@/constants'
import { confirmDanger } from '@/utils/confirm'
import { getErrorMessage } from '@/utils/error'

const loading = ref(false)
const loadError = ref('') // 加载失败原因（区分“无数据”与“请求失败”）
const submitting = ref(false)
const testingId = ref(null)
const copyingId = ref(null)
const dialogTesting = ref(false)
const tableData = ref([])
const total = ref(0)
const dialogVisible = ref(false)
const isEdit = ref(false)
const editId = ref(null)
const formRef = ref(null)

const searchParams = reactive({ name: '', dbType: '', page: 1, size: 10 })
const editForm = reactive({ name: '', dbType: 'MYSQL', host: 'localhost', port: 3306, dbName: '', username: '', password: '' })

/** 表单校验规则（编辑模式下密码非必填） */
const formRules = computed(() => ({
  name: [{ required: true, message: '请输入数据源名称', trigger: 'blur' }],
  dbType: [{ required: true, message: '请选择数据库类型', trigger: 'change' }],
  host: [{ required: true, message: '请输入主机地址', trigger: 'blur' }],
  port: [{ required: true, message: '请输入端口号', trigger: 'blur' }],
  dbName: [{ required: true, message: '请输入数据库名', trigger: 'blur' }],
  username: [{ required: true, message: '请输入用户名', trigger: 'blur' }],
  password: [{ required: !isEdit.value, message: '请输入密码', trigger: 'blur' }]
}))

/** 数据库类型 → 默认端口映射（新增数据源时自动填充） */
const defaultPorts = DB_DEFAULT_PORTS

function onDbTypeChange(dbType) {
  if (!isEdit.value && defaultPorts[dbType]) {
    editForm.port = defaultPorts[dbType]
  }
}

/** 查询/筛选变化：重置到第一页 */
function handleSearch() {
  searchParams.page = 1
  loadData()
}

async function loadData() {
  loading.value = true
  loadError.value = ''
  try {
    const res = await getSourceList(searchParams, { silent: true })
    tableData.value = res.records || []
    total.value = res.total || 0
  } catch (err) {
    console.error('加载数据源失败：', err)
    tableData.value = []
    total.value = 0
    loadError.value = getErrorMessage(err, '未知错误')
  } finally {
    loading.value = false
  }
}

function openDialog(row) {
  isEdit.value = !!row
  editId.value = row?.id || null
  if (row) {
    Object.assign(editForm, { name: row.name, dbType: row.dbType, host: row.host, port: row.port, dbName: row.dbName, username: row.username, password: '' })
  } else {
    Object.assign(editForm, { name: '', dbType: 'MYSQL', host: 'localhost', port: 3306, dbName: '', username: '', password: '' })
  }
  dialogVisible.value = true
}

async function handleSubmit() {
  const valid = await formRef.value.validate().catch(() => false)
  if (!valid) return

  submitting.value = true
  try {
    if (isEdit.value) {
      await updateSource(editId.value, editForm)
      ElMessage.success('更新成功')
    } else {
      await createSource(editForm)
      ElMessage.success('创建成功')
    }
    dialogVisible.value = false
    loadData()
  } catch (err) {
    // 错误已由 request.js 统一处理
  } finally {
    submitting.value = false
  }
}

/** 删除数据源（危险操作：二次确认后执行，取消静默） */
async function handleDelete(row) {
  const confirmed = await confirmDanger(`确认删除数据源「${row.name}」？`, {
    title: '删除确认',
    confirmText: '删除'
  })
  if (!confirmed) return
  try {
    await deleteSource(row.id)
    ElMessage.success('删除成功')
    loadData()
  } catch (err) {
    // 错误提示已由 request.js 统一弹出，此处仅记录日志
    console.error('删除失败：', err)
  }
}

/** 对话框内测试连接：先校验表单，再调用接口 */
async function handleTestConnection() {
  const valid = await formRef.value.validate().catch(() => false)
  if (!valid) return

  dialogTesting.value = true
  try {
    const params = {
      dbType: editForm.dbType,
      host: editForm.host,
      port: editForm.port,
      dbName: editForm.dbName,
      username: editForm.username,
      password: editForm.password
    }
    // 编辑模式下传递 id，后端可在密码为空/脱敏时回查真实密码
    if (isEdit.value && editId.value) {
      params.id = editId.value
    }
    await testConnection(params)
    ElMessage.success('连接成功')
  } catch (err) {
    // request.js 已展示连接失败原因。
  } finally {
    dialogTesting.value = false
  }
}

/**
 * 复制数据源：后端从 DB 读取真实密码，自动生成不重复名称
 */
async function handleCopy(row) {
  copyingId.value = row.id
  try {
    await copySource(row.id)
    ElMessage.success('数据源复制成功')
    loadData()
  } catch (err) {
    // request.js 已展示复制失败原因。
  } finally {
    copyingId.value = null
  }
}

/**
 * 列表中已保存数据源的测试连接
 * 调用 testConnectionById 接口，后端从 DB 读取真实密码，避免传递脱敏密码
 */
async function testConn(row) {
  testingId.value = row.id
  try {
    await testConnectionById(row.id)
    ElMessage.success('连接成功')
  } catch (err) {
    // request.js 已展示连接失败原因。
  } finally {
    testingId.value = null
  }
}

onMounted(() => { loadData() })
</script>

<style scoped>
.source-list { display: flex; flex-direction: column; gap: 16px; }
.search-card :deep(.el-card__body) { padding-bottom: 0; }
</style>

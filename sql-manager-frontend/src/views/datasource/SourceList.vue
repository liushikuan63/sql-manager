<!--
  SourceList.vue - 数据源管理页面
  功能：分页列表、搜索、新增/编辑/删除、测试连接
-->
<template>
  <section class="source-list" aria-labelledby="sources-title">
    <header class="page-header">
      <h1 id="sources-title">{{ t('datasource.title') }}</h1>
      <el-button v-if="userStore.canOperate" type="primary" @click="openDialog()">
        <el-icon aria-hidden="true"><Plus /></el-icon>{{ t('datasource.add') }}
      </el-button>
    </header>

    <el-card shadow="never" class="table-card">
      <form class="search-card" role="search" :aria-label="t('datasource.title')" @submit.prevent="handleSearch">
        <el-input
          v-model="searchParams.name"
          :aria-label="t('datasource.namePlaceholder')"
          :placeholder="t('datasource.namePlaceholder')"
          clearable
          @clear="handleSearch"
        />
        <el-select
          v-model="searchParams.dbType"
          :aria-label="t('datasource.type')"
          :placeholder="t('datasource.type')"
          clearable
          filterable
          @change="handleSearch"
        >
          <el-option-group v-for="group in groupedDbTypeOptions" :key="group.label" :label="group.label">
            <el-option v-for="opt in group.options" :key="opt.value" :label="opt.label" :value="opt.value">
              <div class="db-type-option">
                <span>{{ opt.label }}</span>
                <el-tag
                  v-if="capabilityOf(opt.value)"
                  size="small"
                  :type="capabilityOf(opt.value).status === 'VERIFIED' ? (capabilityOf(opt.value).level === 'L2' ? 'success' : 'primary') : 'info'"
                  effect="plain"
                >
                  {{ capabilityOf(opt.value).level }}
                </el-tag>
              </div>
            </el-option>
          </el-option-group>
        </el-select>
        <el-button native-type="submit"><el-icon aria-hidden="true"><Search /></el-icon>{{ t('common.search') }}</el-button>
      </form>
      <el-table v-table-scroll="t('datasource.title')" :data="tableData" v-loading="loading" stripe>
        <el-table-column prop="id" label="ID" width="60" />
        <el-table-column prop="name" :label="t('datasource.name')" min-width="120">
          <template #default="{ row }"><strong class="source-name">{{ row.name }}</strong></template>
        </el-table-column>
        <el-table-column prop="dbType" :label="t('datasource.type')" width="160">
          <template #default="{ row }">
            <div class="source-type">
              <el-tag size="small">{{ dbTypeLabel(row.dbType) }}</el-tag>
              <el-tag
                v-if="capabilityOf(row.dbType)"
                size="small"
                :type="capabilityOf(row.dbType).status === 'VERIFIED' ? 'success' : 'info'"
              >
                {{ capabilityOf(row.dbType).level }} ·
                {{ capabilityOf(row.dbType).status === 'VERIFIED'
                  ? t('database.capability.verified')
                  : t('database.capability.researched') }}
              </el-tag>
            </div>
          </template>
        </el-table-column>
        <el-table-column :label="t('datasource.connection')" min-width="164">
          <template #default="{ row }">
            <span class="source-connection">{{ row.host }}:<wbr>{{ row.port }}/<wbr>{{ row.dbName }}</span>
          </template>
        </el-table-column>
        <el-table-column prop="username" :label="t('datasource.username')" width="96" />
        <el-table-column prop="createTime" :label="t('datasource.createdAt')" width="118">
          <template #default="{ row }">
            <span class="source-created">{{ String(row.createTime ?? '').replace('T', ' ') }}</span>
          </template>
        </el-table-column>
        <el-table-column v-if="userStore.canOperate" :label="t('common.operation')" width="248" fixed="right">
          <template #default="{ row }">
            <div class="row-actions">
              <el-button link type="primary" size="small" :loading="testingId === row.id" @click="testConn(row)">{{ t('datasource.test') }}</el-button>
              <el-button link type="primary" size="small" @click="openDialog(row)">{{ t('common.edit') }}</el-button>
              <el-button link type="primary" size="small" :loading="copyingId === row.id" @click="handleCopy(row)">{{ t('datasource.copy') }}</el-button>
              <el-button link type="danger" size="small" @click="handleDelete(row)">{{ t('common.delete') }}</el-button>
            </div>
          </template>
        </el-table-column>
        <template #empty>
          <el-empty v-if="!loading && !loadError" :description="t('datasource.empty')" :image-size="72" />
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
        style="margin-top: var(--workbench-space-2)"
        @size-change="loadData"
        @current-change="loadData"
      />
      <el-alert
        v-if="loadError"
        type="error"
        show-icon
        :closable="false"
        :title="t('datasource.loadFailed')"
        style="margin-top: 12px"
      >
        <template #default>
          <span class="load-error-detail">{{ loadError }}</span>
          <el-button size="small" type="danger" plain @click="loadData">{{ t('common.reload') }}</el-button>
        </template>
      </el-alert>
    </el-card>

    <!-- 新增/编辑对话框 -->
    <el-dialog class="workbench-form-dialog" v-if="userStore.canOperate" v-model="dialogVisible" :title="isEdit ? t('datasource.edit') : t('datasource.add')" width="min(520px, 94vw)" destroy-on-close>
      <el-form ref="formRef" class="source-form" :model="editForm" :rules="formRules" label-position="top">
        <el-form-item v-if="!isEdit" class="full-field" :label="t('datasource.quickParse')">
          <div class="quick-parse-row">
            <el-input
              v-model="connectionUrlInput"
              :placeholder="t('datasource.quickParsePlaceholder')"
              clearable
              @keyup.enter="handleParseUrl"
            />
            <el-button @click="handleParseUrl">{{ t('datasource.parseUrl') }}</el-button>
          </div>
        </el-form-item>
        <el-form-item :label="t('datasource.name')" prop="name">
          <el-input v-model="editForm.name" :placeholder="t('datasource.namePlaceholder')" />
        </el-form-item>
        <el-form-item :label="t('datasource.type')" prop="dbType">
          <el-select v-model="editForm.dbType" filterable style="width: 100%" @change="onDbTypeChange">
            <el-option-group v-for="group in groupedDbTypeOptions" :key="group.label" :label="group.label">
              <el-option v-for="opt in group.options" :key="opt.value" :label="opt.label" :value="opt.value">
                <div class="db-type-option">
                  <span>{{ opt.label }}</span>
                  <el-tag
                    v-if="capabilityOf(opt.value)"
                    size="small"
                    :type="capabilityOf(opt.value).status === 'VERIFIED' ? (capabilityOf(opt.value).level === 'L2' ? 'success' : 'primary') : 'info'"
                    effect="plain"
                  >
                    {{ capabilityOf(opt.value).level }} ·
                    {{ capabilityOf(opt.value).status === 'VERIFIED'
                      ? t('database.capability.verified')
                      : t('database.capability.researched') }}
                  </el-tag>
                </div>
              </el-option>
            </el-option-group>
          </el-select>
        </el-form-item>
        <el-form-item :label="t('datasource.host')" prop="host">
          <el-input v-model="editForm.host" :placeholder="t('datasource.hostPlaceholder')" />
        </el-form-item>
        <el-form-item :label="t('datasource.port')" prop="port">
          <el-input-number v-model="editForm.port" :min="1" :max="65535" style="width: 100%" />
        </el-form-item>
        <el-form-item :label="t('datasource.databaseName')" prop="dbName">
          <el-input v-model="editForm.dbName" :placeholder="t('datasource.databaseNamePlaceholder')" />
        </el-form-item>
        <el-form-item :label="t('datasource.username')" prop="username">
          <el-input v-model="editForm.username" :placeholder="t('datasource.usernamePlaceholder')" />
        </el-form-item>
        <el-form-item class="full-field" :label="t('datasource.password')" prop="password">
          <el-input v-model="editForm.password" type="password" show-password :placeholder="isEdit ? t('datasource.passwordUnchanged') : t('datasource.passwordPlaceholder')" />
        </el-form-item>
      </el-form>
      <template #footer>
        <div class="dialog-actions">
          <el-button @click="dialogVisible = false">{{ t('common.cancel') }}</el-button>
          <el-button type="warning" plain :loading="dialogTesting" @click="handleTestConnection">{{ t('datasource.test') }}</el-button>
          <el-button type="primary" :loading="submitting" @click="handleSubmit">{{ t('common.confirm') }}</el-button>
        </div>
      </template>
    </el-dialog>
  </section>
</template>

<script setup>
/**
 * 数据源管理页
 * 支持 CRUD + 测试连接 + 表单校验
 */
import { ref, reactive, computed, inject, onMounted } from 'vue'
import { useI18n } from 'vue-i18n'
import { useUserStore } from '@/stores/user'
import { ElMessage } from 'element-plus'
import { getSourceList, createSource, updateSource, deleteSource, testConnection, testConnectionById, copySource } from '@/api/datasource'
import { getGroupedDbTypeOptions, dbTypeLabel as getDbTypeLabel, dbCapability, DB_DEFAULT_PORTS } from '@/constants'
import { parseConnectionUrl } from '@/utils/jdbcUrlParser'
import { confirmDanger } from '@/utils/confirm'
import { getErrorMessage } from '@/utils/error'

const loading = ref(false)
const userStore = useUserStore()
const { t } = useI18n()
const isMobile = inject('isMobile', false)
const groupedDbTypeOptions = computed(() => getGroupedDbTypeOptions(t))
const connectionUrlInput = ref('')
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
  name: [{ required: true, message: t('datasource.nameRequired'), trigger: 'blur' }],
  dbType: [{ required: true, message: t('datasource.typeRequired'), trigger: 'change' }],
  host: [{ required: true, message: t('datasource.hostRequired'), trigger: 'blur' }],
  port: [{ required: true, message: t('datasource.portRequired'), trigger: 'blur' }],
  dbName: [{ required: true, whitespace: true, message: t('datasource.databaseRequired'), trigger: 'blur' }],
  username: [{ required: true, message: t('datasource.usernameRequired'), trigger: 'blur' }],
  password: [{ required: !isEdit.value, message: t('datasource.passwordRequired'), trigger: 'blur' }]
}))

function dbTypeLabel(value) {
  return getDbTypeLabel(value, t)
}

function capabilityOf(value) {
  return value ? dbCapability(value) : null
}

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
  if (!userStore.canOperate) { tableData.value = []; total.value = 0; return }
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
    loadError.value = getErrorMessage(err, t('common.unknownError'))
  } finally {
    loading.value = false
  }
}

function openDialog(row) {
  if (!userStore.canOperate) return
  isEdit.value = !!row
  editId.value = row?.id || null
  connectionUrlInput.value = ''
  if (row) {
    Object.assign(editForm, { name: row.name, dbType: row.dbType, host: row.host, port: row.port, dbName: row.dbName, username: row.username, password: '' })
  } else {
    Object.assign(editForm, { name: '', dbType: 'MYSQL', host: 'localhost', port: 3306, dbName: '', username: '', password: '' })
  }
  dialogVisible.value = true
}

function handleParseUrl() {
  const parsed = parseConnectionUrl(connectionUrlInput.value)
  if (!parsed) {
    ElMessage.warning(t('datasource.parseUrlFailed'))
    return
  }
  editForm.dbType = parsed.dbType
  editForm.host = parsed.host
  editForm.port = parsed.port
  editForm.dbName = parsed.dbName
  if (!parsed.dbName) {
    ElMessage.warning(t('datasource.parseUrlMissingDatabase'))
    return
  }
  ElMessage.success(t('datasource.parseUrlSuccess'))
}

async function validateConnectionForm() {
  const valid = await formRef.value.validate().catch(() => false)
  if (!valid || !userStore.canOperate) return false
  // A second URL can change the binding while asynchronous fields are validating.
  if (!editForm.dbName?.trim()) {
    ElMessage.warning(t('datasource.databaseRequired'))
    return false
  }
  return true
}

async function handleSubmit() {
  if (!userStore.canOperate || !await validateConnectionForm()) return

  submitting.value = true
  try {
    if (isEdit.value) {
      await updateSource(editId.value, editForm)
      ElMessage.success(t('common.updated'))
    } else {
      await createSource(editForm)
      ElMessage.success(t('common.created'))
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
  if (!userStore.canOperate) return
  const confirmed = await confirmDanger(t('datasource.deleteConfirm', { name: row.name }), {
    title: t('datasource.deleteTitle'),
    confirmText: t('common.delete')
  })
  if (!confirmed || !userStore.canOperate) return
  try {
    await deleteSource(row.id)
    ElMessage.success(t('common.deleted'))
    loadData()
  } catch (err) {
    // 错误提示已由 request.js 统一弹出，此处仅记录日志
    console.error('删除失败：', err)
  }
}

/** 对话框内测试连接：先校验表单，再调用接口 */
async function handleTestConnection() {
  if (!userStore.canOperate || !await validateConnectionForm()) return

  dialogTesting.value = true
  try {
    const params = {
      name: editForm.name,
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
    ElMessage.success(t('datasource.connectionSuccess'))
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
  if (!userStore.canOperate) return
  copyingId.value = row.id
  try {
    await copySource(row.id)
    ElMessage.success(t('datasource.copySuccess'))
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
  if (!userStore.canOperate) return
  testingId.value = row.id
  try {
    await testConnectionById(row.id)
    ElMessage.success(t('datasource.connectionSuccess'))
  } catch (err) {
    // request.js 已展示连接失败原因。
  } finally {
    testingId.value = null
  }
}

onMounted(() => { loadData() })
</script>

<style scoped>
.source-list { display: flex; flex-direction: column; gap: var(--workbench-space-2); min-width: 0; }
.page-header, .source-type, .row-actions, .dialog-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--workbench-space-1);
}
.page-header { justify-content: space-between; }
.page-header h1 {
  margin: 0;
  color: var(--workbench-text);
  font-size: var(--workbench-font-title);
  font-weight: 650;
  line-height: 1.35;
}
.page-header .el-icon, .search-card .el-icon { margin-inline-end: 6px; }
.table-card { container-type: inline-size; }
.search-card {
  display: grid;
  grid-template-columns: minmax(0, 276px) minmax(0, 220px) max-content;
  gap: var(--workbench-space-1);
  margin-bottom: var(--workbench-space-2);
}
.source-name { color: var(--workbench-text); font-weight: 600; }
.source-connection { color: var(--workbench-text-regular); overflow-wrap: anywhere; }
.source-created { color: var(--workbench-text-muted); font-variant-numeric: tabular-nums; word-break: normal; overflow-wrap: anywhere; }
.source-type { gap: 4px; }
.row-actions { gap: 0 6px; }
.row-actions .el-button, .dialog-actions .el-button { margin: 0; }
.row-actions .el-button { min-height: 32px; }
.db-type-option { display: flex; align-items: center; justify-content: space-between; gap: var(--workbench-space-1); width: 100%; }
.source-form, .quick-parse-row {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  column-gap: var(--workbench-space-2);
}
.source-form .el-form-item { min-width: 0; }
.full-field { grid-column: 1 / -1; }
.quick-parse-row { grid-template-columns: minmax(0, 1fr) auto; width: 100%; gap: var(--workbench-space-1); }
.dialog-actions { justify-content: flex-end; }

@container (max-width: 575px) {
  .search-card { grid-template-columns: minmax(0, 1fr) max-content; }
  .search-card .el-input { grid-column: 1 / -1; }
}
@media (max-width: 520px) {
  .source-form { grid-template-columns: minmax(0, 1fr); }
  .dialog-actions .el-button { flex: 1 0 auto; padding-inline: var(--workbench-space-1); }
}
</style>

<!--
  DriverManagement.vue - JDBC 驱动管理
  功能：查看各数据库产品驱动状态；管理员导入/替换或移除外部 JDBC 驱动 JAR。
-->
<template>
  <div class="driver-management">
    <el-card shadow="never">
      <template #header>
        <span style="font-size: 16px; font-weight: 600">{{ t('config.driverTitle') }}</span>
      </template>
      <el-alert
        type="info"
        :closable="false"
        show-icon
        :title="t('config.driverIntro')"
        style="margin-bottom: 16px"
      />
      <el-alert
        v-if="loadError"
        type="error"
        show-icon
        :closable="false"
        :title="t('config.driverLoadFailed')"
        :description="loadError"
        style="margin-bottom: 12px"
      >
        <template #default>
          <el-button size="small" type="danger" plain @click="loadData">{{ t('common.reload') }}</el-button>
        </template>
      </el-alert>
      <el-table :data="products" v-loading="loading" stripe>
        <el-table-column :label="t('datasource.type')" width="190">
          <template #default="{ row }">
            <el-tag size="small">{{ dbTypeLabel(row.dbType, t) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="driverClass" :label="t('config.driverClass')" min-width="280" />
        <el-table-column :label="t('config.driverStatus')" width="130">
          <template #default="{ row }">
            <el-tag :type="statusTagType(row.status)" size="small">{{ statusLabel(row.status) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="jarFileName" :label="t('config.driverJar')" min-width="190">
          <template #default="{ row }">{{ row.jarFileName || '-' }}</template>
        </el-table-column>
        <el-table-column prop="uploadedAt" :label="t('config.driverUploadedAt')" width="190">
          <template #default="{ row }">{{ formatTime(row.uploadedAt) }}</template>
        </el-table-column>
        <el-table-column v-if="isAdmin" :label="t('common.operation')" width="200" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="openImport(row)">{{ t('config.driverImport') }}</el-button>
            <el-button
              v-if="row.status === 'IMPORTED'"
              link
              type="danger"
              size="small"
              @click="handleRemove(row)"
            >{{ t('config.driverRemove') }}</el-button>
          </template>
        </el-table-column>
        <template #empty>
          <el-empty v-if="!loadError" :description="t('common.noData')" :image-size="64" />
        </template>
      </el-table>
    </el-card>

    <el-dialog v-if="isAdmin" v-model="dialogVisible" :title="t('config.driverImportTitle')" width="560px" destroy-on-close>
      <el-form label-width="130px">
        <el-form-item :label="t('datasource.type')">
          <el-input :model-value="dbTypeLabel(importForm.dbType, t)" disabled />
        </el-form-item>
        <el-form-item :label="t('config.driverClass')">
          <el-input v-model="importForm.driverClass" :placeholder="t('config.driverClassHint')" />
        </el-form-item>
        <el-form-item :label="t('config.driverUrlTemplate')">
          <el-input v-model="importForm.urlTemplate" :placeholder="t('config.driverUrlTemplateHint')" />
        </el-form-item>
        <el-form-item :label="t('config.driverFile')" required>
          <el-upload
            drag
            :auto-upload="false"
            :limit="1"
            :file-list="fileList"
            accept=".jar"
            :on-change="handleFileChange"
            :on-remove="handleFileRemove"
            style="width: 100%"
          >
            <div class="el-upload__text">{{ t('config.driverFileRequired') }}</div>
          </el-upload>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">{{ t('common.cancel') }}</el-button>
        <el-button type="primary" :loading="submitting" @click="handleSubmit">{{ t('common.confirm') }}</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, reactive, computed, onMounted } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { useUserStore } from '@/stores/user'
import { listDrivers, importDriver, removeDriver } from '@/api/driver'
import { dbTypeLabel } from '@/constants'
import { confirmDanger } from '@/utils/confirm'

const { t } = useI18n()
const userStore = useUserStore()
const isAdmin = computed(() => userStore.isAdmin)
const loading = ref(false)
const loadError = ref('')
const products = ref([])
const submitting = ref(false)
const dialogVisible = ref(false)
const fileList = ref([])
const selectedFile = ref(null)
const importForm = reactive({ dbType: '', driverClass: '', urlTemplate: '' })

function statusLabel(status) {
  if (status === 'BUNDLED') return t('config.driverStatusBundled')
  if (status === 'IMPORTED') return t('config.driverStatusImported')
  return t('config.driverStatusMissing')
}

function formatTime(value) {
  if (!value) return '-'
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? String(value) : date.toLocaleString()
}

function statusTagType(status) {
  if (status === 'BUNDLED') return 'info'
  if (status === 'IMPORTED') return 'success'
  return 'danger'
}

async function loadData() {
  loading.value = true
  loadError.value = ''
  try {
    products.value = await listDrivers({ silent: true })
  } catch (err) {
    console.error('加载驱动列表失败：', err)
    products.value = []
    loadError.value = err?.message || t('common.unknownError')
  } finally {
    loading.value = false
  }
}

function openImport(row) {
  importForm.dbType = row.dbType
  importForm.driverClass = row.driverClass || ''
  importForm.urlTemplate = row.urlTemplate || ''
  fileList.value = []
  selectedFile.value = null
  dialogVisible.value = true
}

function handleFileChange(uploadFile) {
  selectedFile.value = uploadFile.raw || null
  fileList.value = [uploadFile]
}

function handleFileRemove() {
  selectedFile.value = null
  fileList.value = []
}

async function handleSubmit() {
  if (!selectedFile.value) {
    ElMessage.warning(t('config.driverFileRequired'))
    return
  }
  submitting.value = true
  try {
    await importDriver(importForm.dbType, selectedFile.value, importForm.driverClass, importForm.urlTemplate)
    ElMessage.success(t('config.driverImported'))
    dialogVisible.value = false
    await loadData()
  } catch (err) {
    // request.js 已统一提示错误
    console.error('导入驱动失败：', err)
  } finally {
    submitting.value = false
  }
}

async function handleRemove(row) {
  if (!(await confirmDanger(t('config.driverRemoveConfirm')))) return
  try {
    await removeDriver(row.dbType)
    ElMessage.success(t('config.driverRemoved'))
    await loadData()
  } catch (err) {
    console.error('移除驱动失败：', err)
  }
}

onMounted(() => { loadData() })
</script>

<style scoped>
.driver-management { padding: 0; }
</style>

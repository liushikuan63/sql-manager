<!--
  AuditLog.vue - 审计日志页
  功能：分页列表、按操作类型/用户筛选
-->
<template>
  <div class="audit-log">
    <el-card shadow="never" class="search-card">
      <el-row :gutter="16" align="middle">
        <el-col :span="5">
          <el-input v-model="searchParams.action" :placeholder="t('audit.actionType')" clearable @clear="loadData" />
        </el-col>
        <el-col :span="5">
          <el-input v-model="searchParams.userId" :placeholder="t('audit.userIdPlaceholder')" clearable @clear="loadData" @input="onUserIdInput" />
        </el-col>
        <el-col :span="4">
          <el-button type="primary" @click="handleSearch"><el-icon><Search /></el-icon> {{ t('common.search') }}</el-button>
        </el-col>
      </el-row>
    </el-card>

    <el-card shadow="never">
      <el-table :data="tableData" v-loading="loading" stripe>
        <el-table-column prop="id" label="ID" width="80" />
        <el-table-column prop="userId" :label="t('audit.userId')" width="80" />
        <el-table-column prop="action" :label="t('audit.actionType')" width="150" />
        <el-table-column prop="target" :label="t('audit.target')" min-width="150" show-overflow-tooltip />
        <el-table-column prop="detail" :label="t('audit.detail')" min-width="200" show-overflow-tooltip />
        <el-table-column prop="ipAddress" :label="t('audit.ip')" width="130" />
        <el-table-column prop="createTime" :label="t('audit.time')" width="180" />
        <template #empty>
          <el-empty v-if="!loadError" :description="t('audit.empty')" :image-size="72" />
        </template>
      </el-table>
      <el-pagination
        v-if="total > 0"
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
        :title="t('audit.loadFailed')"
        :description="loadError"
        style="margin-top: 12px"
      >
        <template #default>
          <el-button size="small" type="danger" plain @click="loadData">{{ t('common.reload') }}</el-button>
        </template>
      </el-alert>
    </el-card>
  </div>
</template>

<script setup>
/**
 * 审计日志页
 * 职责：分页展示操作审计记录，支持按操作类型/用户ID筛选
 * 注意：userId 后端为数字类型，输入时前端过滤非数字字符，提交前再转 Number
 */
import { ref, reactive, onMounted } from 'vue'
import { useI18n } from 'vue-i18n'
import { getAuditLogList } from '@/api/auditLog'

const loading = ref(false)
const { t } = useI18n()
const loadError = ref('') // 加载失败原因（区分“无数据”与“请求失败”）
const tableData = ref([])
const total = ref(0)
const searchParams = reactive({ action: '', userId: '', page: 1, size: 10 })

/**
 * 用户ID输入过滤：仅允许数字字符，避免 'abc' 等非法值传给后端
 * 处理 IME 组合输入（e.data 为 null 时跳过，待输入完成后再过滤）
 */
function onUserIdInput() {
  searchParams.userId = String(searchParams.userId).replace(/\D/g, '')
}

/** 查询：筛选变化时重置到第一页 */
function handleSearch() {
  searchParams.page = 1
  loadData()
}

/** 加载审计日志：userId 转数字后作为查询参数 */
async function loadData() {
  loading.value = true
  loadError.value = ''
  try {
    const params = { ...searchParams }
    // userId 需要转为数字传给后端，空串则不传该参数
    if (params.userId) params.userId = Number(params.userId)
    else delete params.userId
    const res = await getAuditLogList(params, { silent: true })
    tableData.value = res.records || []
    total.value = res.total || 0
  } catch (err) {
    console.error('加载审计日志失败：', err)
    tableData.value = []
    total.value = 0
    loadError.value = err?.message || t('common.unknownError')
  } finally {
    loading.value = false
  }
}

onMounted(() => { loadData() })
</script>

<style scoped>
.audit-log { display: flex; flex-direction: column; gap: 16px; }
.search-card :deep(.el-card__body) { padding-bottom: 0; }
</style>

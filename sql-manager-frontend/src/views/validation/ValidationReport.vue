<!--
  ValidationReport.vue - 数据校验报告
  展示校验结论、差异统计、不一致明细
-->
<template>
  <div class="validation-report">
    <el-card shadow="never">
      <template #header>
        <div class="card-header">
          <span>{{ t('validation.title') }}</span>
          <el-button @click="$router.back()">{{ t('common.back') }}</el-button>
        </div>
      </template>

      <el-empty v-if="!report && !loading" :description="t('validation.empty')" />

      <div v-else-if="report">
        <!-- 校验结论 -->
        <el-result
          :icon="report.result === 1 ? 'success' : 'error'"
          :title="report.result === 1 ? t('validation.passed') : t('validation.failed')"
          :sub-title="t('validation.summary', { count: report.diffCount, duration: report.durationMs })"
        />

        <!-- 差异统计 -->
        <el-descriptions :column="3" border style="margin-top: 20px">
          <el-descriptions-item :label="t('validation.checkType')">{{ checkTypeLabel }}</el-descriptions-item>
          <el-descriptions-item :label="t('validation.sourceCount')">{{ report.srcCount }}</el-descriptions-item>
          <el-descriptions-item :label="t('validation.targetCount')">{{ report.destCount }}</el-descriptions-item>
          <el-descriptions-item :label="t('validation.diffCount')">{{ report.diffCount }}</el-descriptions-item>
          <el-descriptions-item :label="t('validation.duration')">{{ report.durationMs }} ms</el-descriptions-item>
          <el-descriptions-item :label="t('validation.time')">{{ report.createTime }}</el-descriptions-item>
        </el-descriptions>

        <!-- 差异明细 -->
        <div v-if="report.result !== 1 && diffDetails.length > 0" style="margin-top: 20px">
          <h4>{{ t('validation.diffDetails') }}</h4>
          <el-table :data="diffDetails" stripe>
            <el-table-column prop="pkValue" :label="t('validation.primaryKey')" />
            <el-table-column prop="diffType" :label="t('validation.diffType')" />
            <el-table-column prop="srcValue" :label="t('validation.sourceValue')" />
            <el-table-column prop="destValue" :label="t('validation.targetValue')" />
          </el-table>
        </div>

        <!-- 操作按钮 -->
        <div style="margin-top: 20px; text-align: center">
          <el-button v-if="report.result !== 1" type="primary" :loading="repairing" @click="handleRepair">{{ t('validation.repair') }}</el-button>
          <el-button @click="$router.back()">{{ t('common.back') }}</el-button>
        </div>
      </div>
    </el-card>
  </div>
</template>

<script setup>
/**
 * 数据校验报告页
 * 职责：展示校验结论（通过/不通过）、差异统计与差异明细，不通过时可发起差异修复
 * 注意：diffDetail 为后端 JSON 字符串，解析失败时静默降级为空明细（不阻塞结论展示）
 */
import { ref, computed, onMounted } from 'vue'
import { useI18n } from 'vue-i18n'
import { useRoute } from 'vue-router'
import { ElMessage } from 'element-plus'
import { getValidationReport, repairDiff } from '@/api/validation'
import { confirmDanger } from '@/utils/confirm'

const route = useRoute()
const { t } = useI18n()
const taskId = route.params.taskId

const loading = ref(false)
const repairing = ref(false)
const report = ref(null)
const diffDetails = ref([])

/** 校验方式字典：1=行数比对 2=主键哈希 3=抽样字段 */
const checkTypeLabel = computed(() => {
  if (!report.value) return '-'
  const map = { 1: 'validation.rowCount', 2: 'validation.primaryKeyHash', 3: 'validation.sampleFields' }
  return map[report.value.checkType] ? t(map[report.value.checkType]) : '-'
})

onMounted(async () => {
  loading.value = true
  try {
    report.value = await getValidationReport(taskId)
    if (report.value && report.value.diffDetail) {
      try {
        diffDetails.value = JSON.parse(report.value.diffDetail)
      } catch (e) {
        // diffDetail 解析失败：降级为空明细，不影响校验结论展示
        diffDetails.value = []
      }
    }
  } catch (err) {
    // 错误提示已由 request.js 统一弹出
    console.error('加载校验报告失败：', err)
  } finally {
    loading.value = false
  }
})

/**
 * 发起差异修复（危险操作：会改写目标端数据，二次确认后执行）
 * repairing 防重复点击；取消时静默返回
 */
async function handleRepair() {
  const confirmed = await confirmDanger(t('validation.repairConfirm'), {
    title: t('validation.repairTitle'),
    confirmText: t('validation.repairAction')
  })
  if (!confirmed) return

  repairing.value = true
  try {
    await repairDiff(report.value.id)
    ElMessage.success(t('validation.repairSubmitted'))
  } catch (err) {
    // 错误提示已由 request.js 统一弹出
    console.error('发起差异修复失败：', err)
  } finally {
    repairing.value = false
  }
}
</script>

<style scoped>
.validation-report { padding: 0; }
.card-header { display: flex; justify-content: space-between; align-items: center; font-size: 16px; font-weight: 600; }
</style>

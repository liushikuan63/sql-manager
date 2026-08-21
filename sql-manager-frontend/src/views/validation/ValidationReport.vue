<!--
  ValidationReport.vue - 数据校验报告
  展示校验结论、差异统计、不一致明细
-->
<template>
  <div class="validation-report">
    <el-card shadow="never">
      <template #header>
        <div class="card-header">
          <span>数据校验报告</span>
          <el-button @click="$router.back()">返回</el-button>
        </div>
      </template>

      <el-empty v-if="!report && !loading" description="暂无校验报告" />

      <div v-else-if="report">
        <!-- 校验结论 -->
        <el-result
          :icon="report.result === 1 ? 'success' : 'error'"
          :title="report.result === 1 ? '校验通过' : '校验不通过'"
          :sub-title="`差异行数: ${report.diffCount} | 耗时: ${report.durationMs}ms`"
        />

        <!-- 差异统计 -->
        <el-descriptions :column="3" border style="margin-top: 20px">
          <el-descriptions-item label="校验方式">{{ checkTypeLabel }}</el-descriptions-item>
          <el-descriptions-item label="源端记录数">{{ report.srcCount }}</el-descriptions-item>
          <el-descriptions-item label="目标端记录数">{{ report.destCount }}</el-descriptions-item>
          <el-descriptions-item label="差异行数">{{ report.diffCount }}</el-descriptions-item>
          <el-descriptions-item label="校验耗时">{{ report.durationMs }} ms</el-descriptions-item>
          <el-descriptions-item label="校验时间">{{ report.createTime }}</el-descriptions-item>
        </el-descriptions>

        <!-- 差异明细 -->
        <div v-if="report.result !== 1 && diffDetails.length > 0" style="margin-top: 20px">
          <h4>差异明细</h4>
          <el-table :data="diffDetails" stripe>
            <el-table-column prop="pkValue" label="主键值" />
            <el-table-column prop="diffType" label="差异类型" />
            <el-table-column prop="srcValue" label="源端值" />
            <el-table-column prop="destValue" label="目标端值" />
          </el-table>
        </div>

        <!-- 操作按钮 -->
        <div style="margin-top: 20px; text-align: center">
          <el-button v-if="report.result !== 1" type="primary" :loading="repairing" @click="handleRepair">差异修复</el-button>
          <el-button @click="$router.back()">返回</el-button>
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
import { useRoute } from 'vue-router'
import { ElMessage } from 'element-plus'
import { getValidationReport, repairDiff } from '@/api/validation'
import { confirmDanger } from '@/utils/confirm'

const route = useRoute()
const taskId = route.params.taskId

const loading = ref(false)
const repairing = ref(false)
const report = ref(null)
const diffDetails = ref([])

/** 校验方式字典：1=行数比对 2=主键哈希 3=抽样字段 */
const checkTypeLabel = computed(() => {
  if (!report.value) return '-'
  const map = { 1: '行数比对', 2: '主键哈希', 3: '抽样字段' }
  return map[report.value.checkType] || '-'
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
  const confirmed = await confirmDanger('确认发起差异修复？修复将按源端数据修正目标端差异行。', {
    title: '修复确认',
    confirmText: '确认修复'
  })
  if (!confirmed) return

  repairing.value = true
  try {
    await repairDiff(report.value.id)
    ElMessage.success('修复任务已提交')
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

<!--
  SystemConfig.vue - 系统配置页
  功能：配置项列表展示、编辑配置值
-->
<template>
  <div class="system-config">
    <el-card shadow="never">
      <template #header><span style="font-size: 16px; font-weight: 600">系统配置</span></template>
      <el-table :data="configList" v-loading="loading" stripe>
        <el-table-column prop="configKey" label="配置键" width="200" />
        <el-table-column prop="configLabel" label="配置名称" width="180" />
        <el-table-column prop="configValue" label="当前值" min-width="150">
          <template #default="{ row }">
            <el-tag>{{ row.configValue }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="description" label="说明" min-width="200" />
        <el-table-column label="操作" width="120" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="openEdit(row)">编辑</el-button>
          </template>
        </el-table-column>
      </el-table>
      <el-alert
        v-if="loadError"
        type="error"
        show-icon
        :closable="false"
        title="系统配置加载失败"
        :description="loadError"
        style="margin-bottom: 12px"
      >
        <template #default>
          <el-button size="small" type="danger" plain @click="loadData">重新加载</el-button>
        </template>
      </el-alert>
      <el-empty v-else-if="!loading && configList.length === 0" description="暂无系统配置" />
    </el-card>

    <el-dialog v-model="dialogVisible" title="编辑配置" width="400px">
      <el-form :model="editForm" label-width="100px">
        <el-form-item label="配置名称">{{ editForm.configLabel }}</el-form-item>
        <el-form-item label="配置值">
          <el-select v-if="editForm.options" v-model="editForm.configValue" style="width: 100%">
            <el-option v-for="opt in parsedOptions" :key="opt.value" :label="opt.label" :value="opt.value" />
          </el-select>
          <el-input v-else v-model="editForm.configValue" />
        </el-form-item>
        <el-form-item label="说明">{{ editForm.description }}</el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="submitting" @click="handleSave">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
/**
 * 系统配置页
 * 职责：展示全部配置项；编辑时若配置项带有 options（JSON 枚举），渲染为下拉选择，否则渲染为文本输入
 * 注意：配置值修改即时保存（单键更新），错误提示由 request.js 统一弹出
 */
import { ref, reactive, computed, onMounted } from 'vue'
import { ElMessage } from 'element-plus'
import { getConfigList, updateConfig } from '@/api/config'

const loading = ref(false)
const loadError = ref('') // 加载失败原因（区分“无数据”与“请求失败”）
const submitting = ref(false)
const configList = ref([])
const dialogVisible = ref(false)
const editForm = reactive({ configKey: '', configLabel: '', configValue: '', options: '', description: '' })

/**
 * 解析配置项的 options JSON 为下拉选项
 * 兼容两种格式：[{"v1":"标签1"},...] 与 ["v1","v2"]；解析失败时降级为空数组（渲染为文本输入）
 */
const parsedOptions = computed(() => {
  if (!editForm.options) return []
  try {
    const arr = JSON.parse(editForm.options)
    return arr.map(item => {
      if (typeof item === 'object') {
        const [value, label] = Object.entries(item)[0]
        return { value, label }
      }
      return { value: item, label: item }
    })
  } catch { return [] }
})

/** 加载配置列表 */
async function loadData() {
  loading.value = true
  loadError.value = ''
  try {
    configList.value = await getConfigList({ silent: true })
  } catch (err) {
    console.error('加载系统配置失败：', err)
    configList.value = []
    loadError.value = err?.message || '未知错误'
  } finally {
    loading.value = false
  }
}

/** 打开编辑弹窗：整行回填，含 options 原始 JSON（供 parsedOptions 解析） */
function openEdit(row) {
  Object.assign(editForm, { ...row })
  dialogVisible.value = true
}

/** 保存配置值：submitting 防重复点击，成功后刷新列表 */
async function handleSave() {
  submitting.value = true
  try {
    await updateConfig(editForm.configKey, editForm.configValue)
    ElMessage.success('保存成功')
    dialogVisible.value = false
    loadData()
  } catch (err) {
    // 错误提示已由 request.js 统一弹出，避免双重弹窗
    console.error('保存配置失败：', err)
  } finally { submitting.value = false }
}

onMounted(() => { loadData() })
</script>

<style scoped>
.system-config { padding: 0; }
</style>

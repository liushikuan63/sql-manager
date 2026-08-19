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
import { ref, reactive, computed, onMounted } from 'vue'
import { ElMessage } from 'element-plus'
import { getConfigList, updateConfig } from '@/api/config'

const loading = ref(false); const submitting = ref(false)
const configList = ref([]); const dialogVisible = ref(false)
const editForm = reactive({ configKey: '', configLabel: '', configValue: '', options: '', description: '' })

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

async function loadData() {
  loading.value = true
  try { configList.value = await getConfigList() }
  catch (err) { console.error(err) } finally { loading.value = false }
}

function openEdit(row) {
  Object.assign(editForm, { ...row })
  dialogVisible.value = true
}

async function handleSave() {
  submitting.value = true
  try { await updateConfig(editForm.configKey, editForm.configValue); ElMessage.success('保存成功'); dialogVisible.value = false; loadData() }
  catch (err) { ElMessage.error('保存失败') } finally { submitting.value = false }
}

onMounted(() => { loadData() })
</script>

<style scoped>
.system-config { padding: 0; }
</style>

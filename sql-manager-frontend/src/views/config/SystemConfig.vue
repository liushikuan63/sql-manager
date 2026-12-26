<!--
  SystemConfig.vue - 系统配置页
  功能：配置项列表展示、编辑配置值
-->
<template>
  <section class="system-config" aria-labelledby="system-config-title">
    <header class="workbench-heading config-heading">
      <h1 id="system-config-title">{{ t('config.title') }}</h1>
      <div class="config-actions">
        <button type="button" aria-haspopup="dialog" data-testid="ai-config-model" @click="openAiAssistant('MODEL')">{{ t('dfAi.MODEL') }}</button>
        <button v-if="userStore.isAdmin" type="button" aria-haspopup="dialog" data-testid="ai-config-policy" @click="openAiAssistant('POLICY')">{{ t('dfAi.POLICY') }}</button>
      </div>
    </header>
    <el-card shadow="never">
      <p class="config-hint">{{ t('config.wizardDefaultsHint') }}</p>
      <el-table v-table-scroll="t('config.title')" :data="configList" v-loading="loading" stripe>
        <el-table-column prop="configKey" :label="t('config.key')" width="200" />
        <el-table-column :label="t('config.name')" width="180">
          <template #default="{ row }">{{ getConfigLabel(row) }}</template>
        </el-table-column>
        <el-table-column prop="configValue" :label="t('config.currentValue')" min-width="150">
          <template #default="{ row }">
            <el-tag>{{ row.configValue }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column :label="t('config.description')" min-width="200">
          <template #default="{ row }">{{ getConfigDescription(row) }}</template>
        </el-table-column>
        <el-table-column :label="t('common.operation')" width="120" fixed="right">
          <template #default="{ row }">
            <el-button v-if="userStore.isAdmin" link type="primary" size="small" @click="openEdit(row)">{{ t('common.edit') }}</el-button>
          </template>
        </el-table-column>
        <template #empty>
          <el-empty v-if="!loading && !loadError" :description="t('config.empty')" :image-size="72" />
        </template>
      </el-table>
      <el-alert
        v-if="loadError"
        type="error"
        show-icon
        :closable="false"
        :title="t('config.loadFailed')"
        style="margin-top: 12px"
      >
        <template #default>
          <span class="load-error-detail">{{ loadError }}</span>
          <el-button size="small" type="danger" plain @click="loadData">{{ t('common.reload') }}</el-button>
        </template>
      </el-alert>
    </el-card>

    <el-dialog class="workbench-form-dialog" v-if="userStore.isAdmin" v-model="dialogVisible" :title="t('config.edit')" width="400px">
      <el-form :model="editForm" label-position="top">
        <el-form-item :label="t('config.name')">{{ getConfigLabel(editForm) }}</el-form-item>
        <el-form-item :label="t('config.value')">
          <el-select v-if="editForm.options" v-model="editForm.configValue" style="width: 100%">
            <el-option v-for="opt in parsedOptions" :key="opt.value" :label="opt.label" :value="opt.value" />
          </el-select>
          <el-input v-else v-model="editForm.configValue" />
        </el-form-item>
        <el-form-item :label="t('config.description')">{{ getConfigDescription(editForm) }}</el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">{{ t('common.cancel') }}</el-button>
        <el-button type="primary" :loading="submitting" @click="handleSave">{{ t('common.save') }}</el-button>
      </template>
    </el-dialog>
  </section>
</template>

<script setup>
/**
 * 系统配置页
 * 职责：展示全部配置项；编辑时若配置项带有 options（JSON 枚举），渲染为下拉选择，否则渲染为文本输入
 * 注意：配置值修改即时保存（单键更新），错误提示由 request.js 统一弹出
 */
import { ref, reactive, computed, onMounted } from 'vue'
import { useI18n } from 'vue-i18n'
import { useUserStore } from '@/stores/user'
import { openAiAssistant } from '@/components/ai/aiBridge'
import { ElMessage } from 'element-plus'
import { getConfigList, updateConfig } from '@/api/config'
import { configLabel, configDescription, configOptionLabel } from '@/utils/configDisplay'

const loading = ref(false)
const userStore = useUserStore()
const { t, te } = useI18n()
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
        return {
          value,
          label: configOptionLabel(editForm.configKey, value, t, te, label)
        }
      }
      return {
        value: String(item),
        label: configOptionLabel(editForm.configKey, item, t, te, item)
      }
    })
  } catch { return [] }
})

function getConfigLabel(config) {
  return configLabel(config, t, te)
}

function getConfigDescription(config) {
  return configDescription(config, t, te)
}

/** 加载配置列表 */
async function loadData() {
  loading.value = true
  loadError.value = ''
  try {
    configList.value = await getConfigList({ silent: true })
  } catch (err) {
    console.error('加载系统配置失败：', err)
    configList.value = []
    loadError.value = err?.message || t('common.unknownError')
  } finally {
    loading.value = false
  }
}

/** 打开编辑弹窗：整行回填，含 options 原始 JSON（供 parsedOptions 解析） */
function openEdit(row) {
  if (!userStore.isAdmin) return
  Object.assign(editForm, { ...row, configValue: String(row.configValue ?? '') })
  dialogVisible.value = true
}

/** 保存配置值：submitting 防重复点击，成功后刷新列表 */
async function handleSave() {
  if (!userStore.isAdmin) return
  submitting.value = true
  try {
    await updateConfig(editForm.configKey, editForm.configValue)
    ElMessage.success(t('common.saved'))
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
.config-hint { margin: 0 0 12px; color: var(--el-text-color-regular); line-height: 1.6; }
.config-heading { justify-content: flex-start; gap: 8px; flex-wrap: wrap; }
.config-heading h1 { margin-right: auto; }
.config-actions { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
.config-heading button {
  border: 1px solid var(--workbench-border); background: var(--workbench-panel); color: var(--workbench-text);
  border-radius: 6px; font: inherit; cursor: pointer; min-height: 36px; padding: 4px 12px;
}
.config-heading button:hover { background: var(--workbench-accent-soft); }
.config-heading button:focus-visible { outline: 2px solid var(--workbench-accent); outline-offset: 2px; }
</style>

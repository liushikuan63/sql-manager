<!--
  ProjectEditDialog.vue - 项目修改弹窗
  功能：修改项目名称、建表策略、冲突策略、备注
  说明：源/目标数据源与 Schema 已被项目下任务引用，不支持中途修改
-->
<template>
  <el-dialog
    :model-value="modelValue"
    :title="t('project.edit')"
    width="min(560px, 94vw)"
    :close-on-click-modal="false"
    @update:model-value="$emit('update:modelValue', $event)"
    @open="initForm"
  >
    <el-form :model="form" label-width="90px">
      <el-form-item :label="t('project.name')" required>
        <el-input v-model="form.name" maxlength="100" :placeholder="t('project.namePlaceholder')" />
      </el-form-item>
      <el-form-item :label="t('project.tableStrategy')">
        <el-radio-group v-model="form.createTableStrategy">
          <el-radio v-for="opt in createTableStrategyOptions" :key="opt.value" :value="opt.value">{{ opt.label }}</el-radio>
        </el-radio-group>
        <div class="strategy-hint">{{ createTableStrategyHint }}</div>
      </el-form-item>
      <el-form-item :label="t('project.conflictStrategy')">
        <el-radio-group v-model="form.conflictStrategy" :disabled="form.createTableStrategy !== 1">
          <el-radio v-for="opt in conflictStrategyOptions" :key="opt.value" :value="opt.value">{{ opt.label }}</el-radio>
        </el-radio-group>
        <div class="strategy-hint">
          {{ form.createTableStrategy === 1
            ? t('project.conflictStrategyHint')
            : t('project.conflictStrategyDisabledHint') }}
        </div>
      </el-form-item>
      <el-form-item :label="t('common.remark')">
        <el-input v-model="form.description" type="textarea" :rows="3" :placeholder="t('project.descriptionPlaceholder')" />
      </el-form-item>
    </el-form>
    <el-alert
      v-if="form.createTableStrategy === 2"
      type="warning"
      :closable="false"
      show-icon
      :title="t('project.overwriteWarning')"
      style="margin-bottom: 8px"
    />
    <template #footer>
      <el-button @click="$emit('update:modelValue', false)">{{ t('common.cancel') }}</el-button>
      <el-button type="primary" :loading="saving" @click="submit">{{ t('common.save') }}</el-button>
    </template>
  </el-dialog>
</template>

<script setup>
/**
 * 项目修改弹窗：v-model 控制显隐，:project 传入当前项目数据，保存成功后触发 saved 事件
 */
import { reactive, ref, computed } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { updateProject } from '@/api/project'
import { getCreateTableStrategyOptions, getConflictStrategyOptions } from '@/constants'

const props = defineProps({
  modelValue: { type: Boolean, default: false },
  project: { type: Object, default: null }
})

const emit = defineEmits(['update:modelValue', 'saved'])
const { t } = useI18n()
const createTableStrategyOptions = computed(() => getCreateTableStrategyOptions(t))
const conflictStrategyOptions = computed(() => getConflictStrategyOptions(t))

const saving = ref(false)
const editingId = ref(null)
const form = reactive({
  name: '',
  createTableStrategy: 1,
  conflictStrategy: 1,
  description: ''
})

/** 打开弹窗时用当前项目数据回填（建表策略 NULL 时默认按自动建表展示） */
function initForm() {
  editingId.value = props.project?.id ?? null
  if (editingId.value == null) return
  form.name = props.project.name || ''
  form.createTableStrategy = props.project.createTableStrategy || 1
  form.conflictStrategy = props.project.conflictStrategy || 1
  form.description = props.project.description || ''
}

/** 建表策略说明文案（策略字典见 constants/CREATE_TABLE_STRATEGY_OPTIONS） */
const createTableStrategyHint = computed(() => {
  const map = {
    1: 'project.tableStrategyHint.auto',
    2: 'project.tableStrategyHint.overwrite',
    3: 'project.tableStrategyHint.skip',
    4: 'project.tableStrategyHint.ifNotExists'
  }
  return map[form.createTableStrategy] ? t(map[form.createTableStrategy]) : ''
})

/**
 * 提交修改：名称空校验 → 调 updateProject → 触发 saved 事件刷新父页
 * saving 防重复点击；错误提示由 request.js 统一弹出（此处仅提取文案补充上下文）
 */
async function submit() {
  if (saving.value || !props.modelValue || editingId.value == null || props.project?.id !== editingId.value) return
  if (!form.name.trim()) {
    ElMessage.warning(t('project.updateNameRequired'))
    return
  }
  saving.value = true
  try {
    await updateProject(props.project.id, {
      name: form.name.trim(),
      createTableStrategy: form.createTableStrategy,
      conflictStrategy: form.conflictStrategy,
      description: form.description
    })
    ElMessage.success(t('project.editSuccess'))
    emit('update:modelValue', false)
    emit('saved')
  } catch (err) {
    // request.js 已弹出后端错误；此处再弹会重复，直接记录日志
    console.error('项目修改失败：', err)
  } finally {
    saving.value = false
  }
}
</script>

<style scoped>
.strategy-hint {
  font-size: 12px;
  color: var(--el-text-color-secondary);
  line-height: 1.5;
  margin-top: 4px;
}
</style>

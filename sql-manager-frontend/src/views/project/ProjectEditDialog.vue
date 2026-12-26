<!--
  ProjectEditDialog.vue - 项目修改弹窗
  功能：修改项目名称、建表策略、冲突策略、备注
  说明：源/目标数据源与 Schema 已被项目下任务引用，不支持中途修改
-->
<template>
  <el-dialog
    class="workbench-form-dialog"
    :model-value="modelValue"
    :title="t('project.edit')"
    width="min(560px, 94vw)"
    :close-on-click-modal="false"
    :close-on-press-escape="!saving"
    :show-close="!saving"
    @update:model-value="$emit('update:modelValue', $event)"
    @open="initForm"
  >
    <el-form class="project-edit-form" :model="form" :disabled="saving" label-position="top" @submit.prevent>
      <el-form-item :label="t('project.name')" required>
        <el-input v-model="form.name" :aria-invalid="nameRequired || undefined"
          :aria-describedby="nameRequired ? 'edit-project-error' : undefined" @input="nameRequired = false"
          maxlength="100" show-word-limit :placeholder="t('project.namePlaceholder')" />
      </el-form-item>
      <el-form-item :label="t('project.tableStrategy')">
        <el-radio-group v-model="form.createTableStrategy" class="strategy-options" :aria-label="t('project.tableStrategy')">
          <el-radio v-for="opt in createTableStrategyOptions" :key="opt.value" :value="opt.value">{{ opt.label }}</el-radio>
        </el-radio-group>
        <div class="strategy-hint">{{ createTableStrategyHint }}</div>
        <el-alert
          v-if="form.createTableStrategy === 2"
          type="warning"
          :closable="false"
          show-icon
          :title="t('project.overwriteWarning')"
        />
      </el-form-item>
      <el-form-item :label="t('project.conflictStrategy')">
        <el-radio-group
          v-model="form.conflictStrategy"
          class="strategy-options conflict-options"
          :aria-label="t('project.conflictStrategy')"
          :disabled="form.createTableStrategy !== 1"
        >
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
    <template #footer>
      <div v-if="nameRequired || saveError" id="edit-project-error" class="edit-error" role="alert">
        <span>{{ nameRequired ? t('project.updateNameRequired') : saveError }}</span>
      </div>
      <div class="edit-actions">
        <el-button :disabled="saving" @click="$emit('update:modelValue', false)">{{ t('common.cancel') }}</el-button>
        <el-button type="primary" :loading="saving" @click="submit">{{ t('common.save') }}</el-button>
      </div>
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
const nameRequired = ref(false)
const saveError = ref('')
const editingId = ref(null)
const form = reactive({
  name: '',
  createTableStrategy: 1,
  conflictStrategy: 1,
  description: ''
})

/** 打开弹窗时用当前项目数据回填（建表策略 NULL 时默认按自动建表展示） */
function initForm() {
  nameRequired.value = false
  saveError.value = ''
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

// 表单错误留在操作区，避免窄屏全局消息覆盖标题和关闭按钮。
async function submit() {
  const id = editingId.value
  if (saving.value || !props.modelValue || id == null || props.project?.id !== id) return
  saveError.value = ''
  nameRequired.value = !form.name.trim()
  if (nameRequired.value) return
  saving.value = true
  try {
    await updateProject(id, {
      name: form.name.trim(),
      createTableStrategy: form.createTableStrategy,
      conflictStrategy: form.conflictStrategy,
      description: form.description
    }, { silent: true })
    if (props.project?.id !== id || !props.modelValue) return
    ElMessage.success(t('project.editSuccess'))
    emit('update:modelValue', false)
    emit('saved')
  } catch (err) {
    if (props.project?.id === id && props.modelValue) saveError.value = err?.message || t('common.operationFailed')
  } finally {
    saving.value = false
  }
}
</script>

<style scoped>
.project-edit-form {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: var(--workbench-space-2);
}
.project-edit-form .el-form-item {
  min-width: 0;
  margin-bottom: 0;
}
.project-edit-form :deep(.el-form-item__label) {
  font-weight: 600;
  line-height: 1.4;
}
.strategy-options {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: var(--workbench-space-1);
  width: 100%;
}
.conflict-options {
  grid-template-columns: repeat(3, minmax(0, 1fr));
}
.strategy-options .el-radio {
  min-height: 38px;
  height: auto;
  margin: 0;
  padding: 6px var(--workbench-space-1);
  border: 1px solid var(--workbench-border);
  border-radius: var(--el-border-radius-base);
  white-space: normal;
  overflow-wrap: anywhere;
  line-height: 1.4;
}
.strategy-options .el-radio:not(.is-disabled):hover {
  border-color: var(--workbench-accent);
}
.strategy-options .el-radio.is-checked:not(.is-disabled) {
  background: var(--workbench-accent-soft);
  border-color: var(--workbench-accent);
}
.strategy-options .el-radio.is-disabled {
  background: var(--workbench-panel-muted);
}
.strategy-hint, .project-edit-form .el-alert {
  margin-top: var(--workbench-space-1);
}
.strategy-hint {
  font-size: var(--workbench-font-meta);
  color: var(--workbench-text-muted);
  line-height: 1.5;
  overflow-wrap: anywhere;
}
.edit-error {
  max-height: 18vh;
  overflow: auto;
  margin-bottom: var(--workbench-space-1);
  text-align: start;
  color: var(--el-color-danger);
  line-height: 1.45;
  overflow-wrap: anywhere;
}
.edit-actions {
  display: flex;
  flex-wrap: wrap;
  justify-content: flex-end;
  gap: var(--workbench-space-1);
}
.edit-actions .el-button { margin: 0; }
@media (max-width: 420px) {
  .strategy-options {
    grid-template-columns: minmax(0, 1fr);
  }
  .edit-actions .el-button { flex: 1 0 auto; min-height: 38px; }
}
</style>

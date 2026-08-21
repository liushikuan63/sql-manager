<!--
  ProjectEditDialog.vue - 项目修改弹窗
  功能：修改项目名称、建表策略、冲突策略、备注
  说明：源/目标数据源与 Schema 已被项目下任务引用，不支持中途修改
-->
<template>
  <el-dialog
    :model-value="modelValue"
    title="修改项目"
    width="560px"
    :close-on-click-modal="false"
    @update:model-value="$emit('update:modelValue', $event)"
    @open="initForm"
  >
    <el-form :model="form" label-width="90px">
      <el-form-item label="项目名称" required>
        <el-input v-model="form.name" maxlength="100" placeholder="请输入项目名称" />
      </el-form-item>
      <el-form-item label="建表策略">
        <el-radio-group v-model="form.createTableStrategy">
          <el-radio v-for="opt in CREATE_TABLE_STRATEGY_OPTIONS" :key="opt.value" :value="opt.value">{{ opt.label }}</el-radio>
        </el-radio-group>
        <div class="strategy-hint">{{ createTableStrategyHint }}</div>
      </el-form-item>
      <el-form-item label="冲突策略">
        <el-radio-group v-model="form.conflictStrategy" :disabled="form.createTableStrategy !== 1">
          <el-radio v-for="opt in CONFLICT_STRATEGY_OPTIONS" :key="opt.value" :value="opt.value">{{ opt.label }}</el-radio>
        </el-radio-group>
        <div class="strategy-hint">
          {{ form.createTableStrategy === 1
            ? '仅在建表策略为"自动建表"且目标表已存在时生效：跳过=保留原表，覆盖=删除重建，报错=任务失败'
            : '当前建表策略下冲突策略不生效' }}
        </div>
      </el-form-item>
      <el-form-item label="备注">
        <el-input v-model="form.description" type="textarea" :rows="3" placeholder="可选，描述本次迁移的目的" />
      </el-form-item>
    </el-form>
    <el-alert
      v-if="form.createTableStrategy === 2"
      type="warning"
      :closable="false"
      show-icon
      title="覆盖建表会先删除再重建目标表，目标表原有数据将被清空，请谨慎选择"
      style="margin-bottom: 8px"
    />
    <template #footer>
      <el-button @click="$emit('update:modelValue', false)">取消</el-button>
      <el-button type="primary" :loading="saving" @click="submit">保存</el-button>
    </template>
  </el-dialog>
</template>

<script setup>
/**
 * 项目修改弹窗：v-model 控制显隐，:project 传入当前项目数据，保存成功后触发 saved 事件
 */
import { reactive, ref, computed } from 'vue'
import { ElMessage } from 'element-plus'
import { updateProject } from '@/api/project'
import { CREATE_TABLE_STRATEGY_OPTIONS, CONFLICT_STRATEGY_OPTIONS } from '@/constants'

const props = defineProps({
  modelValue: { type: Boolean, default: false },
  project: { type: Object, default: null }
})

const emit = defineEmits(['update:modelValue', 'saved'])

const saving = ref(false)
const form = reactive({
  name: '',
  createTableStrategy: 1,
  conflictStrategy: 1,
  description: ''
})

/** 打开弹窗时用当前项目数据回填（建表策略 NULL 时默认按自动建表展示） */
function initForm() {
  if (!props.project) return
  form.name = props.project.name || ''
  form.createTableStrategy = props.project.createTableStrategy || 1
  form.conflictStrategy = props.project.conflictStrategy || 1
  form.description = props.project.description || ''
}

/** 建表策略说明文案（策略字典见 constants/CREATE_TABLE_STRATEGY_OPTIONS） */
const createTableStrategyHint = computed(() => {
  const map = {
    1: '目标表不存在时自动创建；已存在时按冲突策略处理',
    2: '无论是否存在均先 DROP 再 CREATE，目标表原有数据将被清空',
    3: '不执行任何 DDL，要求目标表已预先存在，否则任务报错',
    4: 'IF NOT EXISTS 语义：存在则跳过，不存在则自动创建'
  }
  return map[form.createTableStrategy] || ''
})

/**
 * 提交修改：名称空校验 → 调 updateProject → 触发 saved 事件刷新父页
 * saving 防重复点击；错误提示由 request.js 统一弹出（此处仅提取文案补充上下文）
 */
async function submit() {
  if (!form.name.trim()) {
    ElMessage.warning('项目名称不能为空')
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
    ElMessage.success('项目修改成功')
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
  color: #909399;
  line-height: 1.5;
  margin-top: 4px;
}
</style>

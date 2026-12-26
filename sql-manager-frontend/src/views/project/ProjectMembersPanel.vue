<template>
  <el-card shadow="never" class="members-card" data-testid="project-members-panel">
    <template #header>
      <div class="card-header">
        <span>{{ t('project.members.title') }}</span>
        <div class="header-actions">
          <el-button size="small" @click="loadMembers">{{ t('common.refresh') }}</el-button>
          <el-button
            v-if="canManage"
            type="primary"
            size="small"
            data-testid="add-project-member-btn"
            @click="dialogVisible = true"
          >
            {{ t('project.members.add') }}
          </el-button>
        </div>
      </div>
    </template>

    <el-alert
      v-if="loadError"
      type="warning"
      :title="loadError"
      :closable="false"
      show-icon
      style="margin-bottom: 12px"
    />

    <el-table v-table-scroll="t('project.members.title')" :data="members" v-loading="loading" stripe size="small">
      <el-table-column prop="userId" :label="t('project.members.userId')" width="100" />
      <el-table-column prop="username" :label="t('project.members.username')" min-width="140" />
      <el-table-column :label="t('project.members.role')" width="180">
        <template #default="{ row }">
          <el-select
            v-if="canManage"
            :model-value="row.role"
            size="small"
            style="width: 130px"
            @change="(role) => changeRole(row, role)"
          >
            <el-option label="OWNER" value="OWNER" />
            <el-option label="EDITOR" value="EDITOR" />
            <el-option label="VIEWER" value="VIEWER" />
          </el-select>
          <el-tag v-else size="small">{{ row.role }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="revision" :label="t('project.members.revision')" width="90" />
      <el-table-column v-if="canManage" :label="t('common.actions')" width="120" align="center">
        <template #default="{ row }">
          <el-button type="danger" link size="small" @click="removeMember(row)">
            {{ t('common.delete') }}
          </el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-dialog class="workbench-form-dialog" v-model="dialogVisible" :title="t('project.members.add')" width="420px">
      <el-form label-position="top">
        <el-form-item :label="t('project.members.userId')">
          <el-input v-model="form.userId" type="number" />
        </el-form-item>
        <el-form-item :label="t('project.members.role')">
          <el-select v-model="form.role" style="width: 100%">
            <el-option label="OWNER" value="OWNER" />
            <el-option label="EDITOR" value="EDITOR" />
            <el-option label="VIEWER" value="VIEWER" />
          </el-select>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">{{ t('common.cancel') }}</el-button>
        <el-button type="primary" :loading="saving" @click="submitAdd">{{ t('common.confirm') }}</el-button>
      </template>
    </el-dialog>
  </el-card>
</template>

<script setup>
import { ref, reactive, watch, onMounted } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage, ElMessageBox } from 'element-plus'

async function getMemberApi() {
  const mod = await import('@/api/projectMember')
  return mod.projectMemberApi
}

const props = defineProps({
  projectId: {
    type: [String, Number],
    required: true
  },
  canManage: {
    type: Boolean,
    default: false
  }
})

const { t } = useI18n()
const loading = ref(false)
const saving = ref(false)
const loadError = ref('')
const members = ref([])
const dialogVisible = ref(false)
const form = reactive({ userId: '', role: 'EDITOR' })

async function loadMembers() {
  if (!props.projectId) return
  loading.value = true
  loadError.value = ''
  try {
    const api = await getMemberApi()
    const res = await api.list(props.projectId)
    members.value = Array.isArray(res) ? res : (res?.members || res?.records || [])
  } catch (err) {
    members.value = []
    loadError.value = err?.message || t('common.unknownError')
  } finally {
    loading.value = false
  }
}

async function submitAdd() {
  const uid = Number(form.userId)
  if (!uid || uid <= 0) {
    ElMessage.warning(t('project.members.userIdRequired'))
    return
  }
  saving.value = true
  try {
    const api = await getMemberApi()
    await api.add(props.projectId, { userId: uid, role: form.role })
    ElMessage.success(t('project.members.added'))
    dialogVisible.value = false
    form.userId = ''
    form.role = 'EDITOR'
    await loadMembers()
  } catch (err) {
    ElMessage.error(err?.message || t('common.unknownError'))
  } finally {
    saving.value = false
  }
}

async function changeRole(row, role) {
  try {
    const api = await getMemberApi()
    await api.update(props.projectId, row.id || row.userId, {
      role,
      expectedRevision: row.revision
    })
    ElMessage.success(t('project.members.updated'))
    await loadMembers()
  } catch (err) {
    ElMessage.error(err?.message || t('common.unknownError'))
  }
}

async function removeMember(row) {
  try {
    await ElMessageBox.confirm(t('project.members.removeConfirm'), t('common.confirm'), { type: 'warning' })
    const api = await getMemberApi()
    await api.remove(props.projectId, row.id || row.userId, row.revision)
    ElMessage.success(t('project.members.removed'))
    await loadMembers()
  } catch (err) {
    if (err !== 'cancel' && err !== 'close') {
      ElMessage.error(err?.message || t('common.unknownError'))
    }
  }
}

watch(() => props.projectId, () => { loadMembers() })
onMounted(() => { loadMembers() })
</script>

<style scoped>
.card-header { display: flex; flex-wrap: wrap; gap: 8px; justify-content: space-between; align-items: center; font-size: 16px; font-weight: 600; }
.header-actions { display: flex; flex-wrap: wrap; gap: 8px; }
.header-actions .el-button + .el-button { margin-left: 0; }
</style>

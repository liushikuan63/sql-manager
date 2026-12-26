<template>
  <section v-if="userStore.isAdmin" class="user-management-page" data-testid="user-management-page" aria-labelledby="user-management-title">
    <header class="user-heading">
      <h1 id="user-management-title">{{ t('nav.userManagement') }}</h1>
      <el-button
        type="primary"
        data-testid="create-user-btn"
        :disabled="submitting || loading || updating != null"
        @click="createVisible = true"
      >
        <el-icon aria-hidden="true"><Plus /></el-icon>
        <span>{{ t('common.create') }}</span>
      </el-button>
    </header>

    <el-card shadow="never">
      <el-table v-table-scroll="t('nav.userManagement')" v-loading="loading" :data="users" stripe>
        <el-table-column prop="id" label="ID" width="76" />
        <el-table-column prop="username" :label="t('auth.username')" min-width="156" class-name="username" />
        <el-table-column prop="realName" :label="t('users.realName')" min-width="140" class-name="real-name" />
        <el-table-column prop="role" :label="t('users.role')" min-width="144">
          <template #default="{ row }">
            <el-tag size="small">{{ te(`app.roles.${row.role}`) ? t(`app.roles.${row.role}`) : row.role }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="status" :label="t('common.status')" width="120">
          <template #default="{ row }">
            <el-tag :type="row.enabled ? 'success' : 'info'" size="small">
              {{ t(row.enabled == null ? 'common.unknown' : row.enabled ? 'users.active' : 'users.inactive') }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column :label="t('common.actions')" width="124">
          <template #default="{ row }">
            <el-button
              plain
              :type="row.enabled ? 'warning' : 'success'"
              :disabled="row.enabled == null || loading || submitting || updating != null"
              :loading="updating === row.id"
              @click="toggleStatus(row)"
            >
              {{ t(row.enabled ? 'schedules.disable' : 'schedules.enable') }}
            </el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <el-dialog class="workbench-form-dialog" v-model="createVisible" :title="t('users.create')" width="min(440px, 94vw)" @closed="resetForm">
      <p id="user-create-hint" class="user-create-hint">{{ t('users.required') }}</p>
      <el-form :model="form" label-position="top" @submit.prevent>
        <el-form-item :label="t('auth.username')" required>
          <el-input v-model="form.username" maxlength="64" autocomplete="off" data-testid="new-user-username" aria-describedby="user-create-hint" />
        </el-form-item>
        <el-form-item :label="t('users.realName')">
          <el-input v-model="form.realName" />
        </el-form-item>
        <el-form-item :label="t('users.role')">
          <el-select v-model="form.role">
            <el-option :label="t('app.roles.ADMIN')" value="ADMIN" />
            <el-option :label="t('app.roles.DBA')" value="DBA" />
            <el-option :label="t('app.roles.VIEWER')" value="VIEWER" />
          </el-select>
        </el-form-item>
        <el-form-item :label="t('users.initialPassword')" required>
          <el-input v-model="form.initialSecret" maxlength="128" autocomplete="new-password" type="password" show-password aria-describedby="user-create-hint" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">{{ t('common.cancel') }}</el-button>
        <el-button type="primary" :loading="submitting" @click="submitCreate">{{ t('common.confirm') }}</el-button>
      </template>
    </el-dialog>
  </section>
</template>

<script setup>
import { onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { userApi } from '@/api/user'
import { useUserStore } from '@/stores/user'

const { t, te } = useI18n()
const userStore = useUserStore()
const updating = ref(null)
const loading = ref(false)
const submitting = ref(false)
const createVisible = ref(false)
const users = ref([])
const form = reactive({
  username: '',
  realName: '',
  role: 'DBA',
  initialSecret: ''
})

function resetForm() {
  Object.assign(form, { username: '', realName: '', role: 'DBA', initialSecret: '' })
}

function enabledStatus(row) {
  if (row.statusCode === 1 || row.status === 'ACTIVE' || row.status === 1) return true
  if (row.statusCode === 0 || row.status === 'DISABLED' || row.status === 0) return false
  return null
}

let listRequest = 0
let disposed = false
onBeforeUnmount(() => { disposed = true; listRequest++ })

async function loadUsers() {
  if (!userStore.isAdmin || disposed) return
  const request = ++listRequest
  const current = () => request === listRequest && userStore.isAdmin
  loading.value = true
  try {
    const res = await userApi.list()
    const rows = Array.isArray(res) ? res : res?.records
    if (current()) users.value = Array.isArray(rows) ? rows.map(row => ({ ...row, enabled: enabledStatus(row) })) : []
  } catch {
    // Request errors are already reported by the shared client.
    if (current()) users.value = []
  } finally {
    if (request === listRequest) loading.value = false
  }
}

async function submitCreate() {
  if (!userStore.isAdmin || submitting.value || !createVisible.value || disposed) return
  if (!/^[A-Za-z0-9._-]{1,64}$/.test(form.username.trim()) || form.initialSecret.length < 8) {
    ElMessage.warning(t('users.required'))
    return
  }
  submitting.value = true
  try {
    await userApi.create({
      username: form.username.trim(),
      realName: form.realName.trim() || form.username.trim(),
      role: form.role,
      password: form.initialSecret
    })
    createVisible.value = false
    resetForm()
    ElMessage.success(t('common.created'))
    await loadUsers()
  } catch {
    // The shared client has already shown the error.
  } finally {
    submitting.value = false
  }
}

async function toggleStatus(row) {
  if (!userStore.isAdmin || disposed || submitting.value || loading.value || updating.value != null || row.enabled == null) return
  updating.value = row.id
  try {
    await userApi.updateStatus(row.id, row.enabled ? 0 : 1)
    ElMessage.success(t('common.updated'))
    await loadUsers()
  } catch {
    // The shared client has already shown the error.
  } finally {
    updating.value = null
  }
}

onMounted(loadUsers)
</script>

<style scoped>
.user-heading {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: var(--workbench-space-1);
  margin-bottom: var(--workbench-space-2);
}
.user-heading h1 {
  margin: 0;
  font-size: var(--workbench-font-title);
  font-weight: 650;
  line-height: 1.4;
  overflow-wrap: anywhere;
}
.user-management-page :deep(td.username .cell) {
  color: var(--workbench-text);
  font-weight: 600;
}
.user-management-page :deep(td.username .cell),
.user-management-page :deep(td.real-name .cell) {
  word-break: normal;
  overflow-wrap: anywhere;
}
.user-create-hint {
  margin: 0 0 var(--workbench-space-2);
  color: var(--workbench-text-muted);
  font-size: var(--workbench-font-body);
  line-height: 1.6;
}
</style>

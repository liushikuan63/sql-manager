<template>
  <section class="user-management-page" data-testid="user-management-page">
    <el-card shadow="never">
      <template #header>
        <div class="card-header">
          <span>User Management</span>
          <el-button type="primary" size="small" data-testid="create-user-btn" @click="createVisible = true">
            {{ t('common.create') }}
          </el-button>
        </div>
      </template>

      <el-table v-loading="loading" :data="users" stripe>
        <el-table-column prop="id" label="ID" width="80" />
        <el-table-column prop="username" label="Username" min-width="140" />
        <el-table-column prop="nickname" label="Nickname" min-width="140" />
        <el-table-column prop="role" label="Role" width="120">
          <template #default="{ row }">
            <el-tag size="small">{{ row.role }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="status" label="Status" width="120">
          <template #default="{ row }">
            <el-tag :type="row.status === 1 ? 'success' : 'danger'" size="small">
              {{ row.status === 1 ? 'ENABLED' : 'DISABLED' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="Actions" width="220">
          <template #default="{ row }">
            <el-button
              size="small"
              :type="row.status === 1 ? 'warning' : 'success'"
              @click="toggleStatus(row)"
            >
              {{ row.status === 1 ? 'Disable' : 'Enable' }}
            </el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <el-dialog v-model="createVisible" title="Create User" width="440px">
      <el-form :model="form" label-width="100px">
        <el-form-item label="Username" required>
          <el-input v-model="form.username" data-testid="new-user-username" />
        </el-form-item>
        <el-form-item label="Nickname">
          <el-input v-model="form.nickname" />
        </el-form-item>
        <el-form-item label="Role">
          <el-select v-model="form.role">
            <el-option label="ADMIN" value="ADMIN" />
            <el-option label="DBA" value="DBA" />
            <el-option label="VIEWER" value="VIEWER" />
          </el-select>
        </el-form-item>
        <el-form-item label="Initial Key" required>
          <el-input v-model="form.initialSecret" type="password" show-password />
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
import { onMounted, reactive, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { userApi } from '@/api/user'

const { t } = useI18n()
const loading = ref(false)
const submitting = ref(false)
const createVisible = ref(false)
const users = ref([])
const form = reactive({
  username: '',
  nickname: '',
  role: 'DBA',
  initialSecret: ''
})

async function loadUsers() {
  loading.value = true
  try {
    const res = await userApi.list()
    users.value = Array.isArray(res?.data) ? res.data : (res?.data?.records || [])
  } catch (err) {
    ElMessage.error(err?.message || 'Failed to load users')
  } finally {
    loading.value = false
  }
}

async function submitCreate() {
  if (!form.username || !form.initialSecret) return
  submitting.value = true
  try {
    await userApi.create({
      username: form.username,
      nickname: form.nickname || form.username,
      role: form.role,
      password: form.initialSecret
    })
    createVisible.value = false
    form.username = ''
    form.nickname = ''
    form.initialSecret = ''
    ElMessage.success('Created')
    await loadUsers()
  } catch (err) {
    ElMessage.error(err?.message || 'Create failed')
  } finally {
    submitting.value = false
  }
}

async function toggleStatus(row) {
  try {
    const nextStatus = row.status === 1 ? 0 : 1
    await userApi.updateStatus(row.id, nextStatus)
    ElMessage.success('Updated')
    await loadUsers()
  } catch (err) {
    ElMessage.error(err?.message || 'Update failed')
  }
}

onMounted(loadUsers)
</script>

<style scoped>
.card-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
}
</style>

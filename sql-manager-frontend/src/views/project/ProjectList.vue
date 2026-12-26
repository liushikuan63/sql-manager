<!--
  ProjectList.vue - 迁移项目列表页

  功能：
  - 分页展示所有迁移项目
  - 显示源→目标链路、状态
  - 支持创建新项目（跳转向导页）
  - 支持进入项目详情、删除项目
-->
<template>
  <section class="project-list" aria-labelledby="projects-title">
    <header class="page-header">
      <h1 id="projects-title">{{ t('project.title') }}</h1>
      <el-button v-if="userStore.canOperate" type="primary" @click="router.push('/project/create')">
        <el-icon><Plus /></el-icon> {{ t('project.create') }}
      </el-button>
    </header>

    <!-- 项目列表 -->
    <el-card shadow="never" class="table-card">
      <form class="search-card" role="search" aria-labelledby="projects-title" @submit.prevent="handleSearch">
        <el-input
          v-model="searchParams.name"
          :aria-label="t('project.name')"
          :placeholder="t('project.namePlaceholder')"
          clearable
          @clear="handleSearch"
        />
        <el-button native-type="submit">
          <el-icon><Search /></el-icon> {{ t('common.search') }}
        </el-button>
      </form>
      <el-table v-table-scroll="t('project.title')" :data="tableData" v-loading="loading" :aria-busy="loading" stripe>
        <el-table-column prop="id" label="ID" width="56" />
        <el-table-column prop="name" :label="t('project.name')" min-width="132">
          <template #default="{ row }">
            <router-link class="project-name" :to="`/project/${row.id}`">{{ row.name }}</router-link>
          </template>
        </el-table-column>
        <el-table-column v-if="userStore.canOperate" :label="t('project.sourceToTarget')" min-width="200">
          <template #default="{ row }">
            <div class="project-path">
              <span>{{ getSourceName(row.srcSourceId) }}</span>
              <el-icon aria-hidden="true"><Right /></el-icon>
              <span>{{ getSourceName(row.destSourceId) }}</span>
            </div>
          </template>
        </el-table-column>
        <el-table-column :label="t('common.status')" width="104" align="center">
          <template #default="{ row }">
            <el-tag :type="statusTagType(row.status)" size="small">
              {{ statusLabel(row.status) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column :label="t('project.taskProgress')" min-width="142">
          <template #default="{ row }">
            <span v-if="row.taskTotal > 0" class="task-stats">
              <el-tag v-if="row.taskRunning > 0" type="primary" size="small" effect="plain">
                {{ t('dashboard.runningCount', { count: row.taskRunning }) }}
              </el-tag>
              <el-tag v-if="row.taskFailed > 0" type="danger" size="small" effect="plain">
                {{ t('dashboard.failedCount', { count: row.taskFailed }) }}
              </el-tag>
              <el-tag
                v-if="row.taskCompleted != null"
                :type="row.taskCompleted > 0 ? 'success' : 'info'"
                size="small"
                effect="plain"
              >
                {{ t('dashboard.completedCount', { completed: row.taskCompleted, total: row.taskTotal }) }}
              </el-tag>
            </span>
            <span v-else style="color: var(--el-text-color-secondary)">-</span>
          </template>
        </el-table-column>
        <el-table-column prop="createTime" :label="t('project.createdAt')" width="112">
          <template #default="{ row }">
            <span class="project-created">{{ String(row.createTime ?? '').replace('T', ' ') }}</span>
          </template>
        </el-table-column>
        <el-table-column :label="t('common.operation')" :width="userStore.canOperate ? 212 : 88" fixed="right">
          <template #default="{ row }">
            <div class="project-actions">
              <el-button link type="primary" @click="router.push(`/project/${row.id}`)">
                {{ t('common.details') }}
              </el-button>
              <el-button v-if="userStore.canOperate" link type="primary" @click="openEdit(row)">
                {{ t('common.edit') }}
              </el-button>
              <el-button
                v-if="userStore.canOperate"
                link type="success"
                :loading="executingId === row.id"
                @click="handleExecuteAll(row)"
              >
                {{ t('project.executeAll') }}
              </el-button>
              <el-button v-if="userStore.canOperate" link type="danger" @click="handleDelete(row)">
                {{ t('common.delete') }}
              </el-button>
            </div>
          </template>
        </el-table-column>
        <template #empty>
          <el-empty v-if="!loading && !loadError" :description="t('project.empty')" :image-size="72">
            <el-button v-if="userStore.canOperate" type="primary" @click="router.push('/project/create')">{{ t('project.create') }}</el-button>
          </el-empty>
        </template>
      </el-table>

      <!-- 分页 -->
      <el-pagination
        v-if="total > 0"
        v-model:current-page="searchParams.page"
        v-model:page-size="searchParams.size"
        :total="total"
        :page-sizes="[10, 20, 50]"
        :pager-count="isMobile ? 5 : 7"
        layout="total, sizes, prev, pager, next, jumper"
        style="margin-top: 16px; justify-content: flex-end"
        @size-change="loadData"
        @current-change="loadData"
      />

      <el-alert
        v-if="loadError"
        type="error"
        show-icon
        :closable="false"
        :title="t('project.loadFailed')"
        style="margin-top: 12px"
      >
        <template #default>
          <span class="load-error-detail">{{ loadError }}</span>
          <el-button size="small" type="danger" plain @click="loadData">{{ t('common.reload') }}</el-button>
        </template>
      </el-alert>
    </el-card>

    <!-- 项目修改弹窗 -->
    <ProjectEditDialog v-if="userStore.canOperate" v-model="editVisible" :project="editingProject" @saved="loadData" />
  </section>
</template>

<script setup>
/**
 * 迁移项目列表页
 * 展示所有项目，支持搜索、创建、删除
 */
import { ref, reactive, inject, onBeforeUnmount, onMounted } from 'vue'
import { useI18n } from 'vue-i18n'
import { useUserStore } from '@/stores/user'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { getProjectList, deleteProject } from '@/api/project'
import { loadSourceOptions } from '@/utils/sourceOptions'
import { executeProjectTasks } from '@/api/task'
import { taskStatusLabel as getTaskStatusLabel, taskStatusTagType, dbTypeLabel } from '@/constants'
import { confirmDanger } from '@/utils/confirm'
import { getErrorMessage } from '@/utils/error'
import ProjectEditDialog from './ProjectEditDialog.vue'

const router = useRouter()
const userStore = useUserStore()
const { t } = useI18n()
const isMobile = inject('isMobile', false)

// ========== 状态 ==========
const loading = ref(false)
const loadError = ref('') // 加载失败原因（区分“无数据”与“请求失败”）
const tableData = ref([])
const total = ref(0)
const sourceMap = ref({}) // id → DataSource 映射
const executingId = ref(null) // 当前正在执行一键执行的项目 ID

// ========== 项目修改弹窗 ==========
const editVisible = ref(false)
const editingProject = ref(null)

/** 打开修改弹窗 */
function openEdit(row) {
  if (!userStore.canOperate) return
  editingProject.value = row
  editVisible.value = true
}

/** 搜索参数 */
const searchParams = reactive({
  name: '',
  page: 1,
  size: 10
})

// ========== 方法 ==========

/** 搜索：筛选条件变化时重置到第一页 */
function handleSearch() {
  searchParams.page = 1
  loadData()
}

/** 加载项目列表 */
async function loadData() {
  loading.value = true
  loadError.value = ''
  try {
    const res = await getProjectList(searchParams, { silent: true })
    tableData.value = res.records || []
    total.value = res.total || 0
  } catch (err) {
    console.error('加载项目列表失败：', err)
    tableData.value = []
    total.value = 0
    loadError.value = getErrorMessage(err, t('common.unknownError'))
  } finally {
    loading.value = false
  }
}

/** 加载数据源列表（用于显示名称） */
let disposed = false
onBeforeUnmount(() => { disposed = true })
async function loadSources() {
  if (!userStore.canOperate) { sourceMap.value = {}; return }
  try {
    const list = await loadSourceOptions({ current: () => !disposed && userStore.canOperate })
    if (disposed || !userStore.canOperate) return
    const map = {}
    list.forEach(ds => { map[ds.id] = ds })
    sourceMap.value = map
  } catch (err) {
    console.error('加载数据源失败：', err)
  }
}

/** 根据数据源 ID 获取展示名称 */
function getSourceName(sourceId) {
  const ds = sourceMap.value[sourceId]
  if (!ds) return t('dashboard.sourceFallback', { id: sourceId })
  return `${ds.name} (${dbTypeLabel(ds.dbType, t)})`
}

/** 删除项目（危险操作：二次确认后执行，取消静默） */
async function handleDelete(row) {
  if (!userStore.canOperate) return
  const confirmed = await confirmDanger(t('project.deleteConfirm', { name: row.name }), {
    title: t('project.deleteTitle'),
    confirmText: t('common.delete')
  })
  if (!confirmed || !userStore.canOperate) return
  try {
    await deleteProject(row.id)
    ElMessage.success(t('common.deleted'))
    loadData()
  } catch (err) {
    // 错误提示已由 request.js 统一弹出，此处仅记录日志
    console.error('删除失败：', err)
  }
}

/** 一键执行项目下所有待执行任务（危险操作：二次确认 + 按钮 loading 防重复提交） */
async function handleExecuteAll(row) {
  if (!userStore.canOperate) return
  const confirmed = await confirmDanger(t('project.executeConfirm', { name: row.name }), {
    title: t('project.executeTitle'),
    confirmText: t('task.start')
  })
  if (!confirmed || !userStore.canOperate) return
  executingId.value = row.id
  try {
    const res = await executeProjectTasks(row.id)
    ElMessage.success(t('project.executeStarted', { count: res.startedCount }))
    loadData()
  } catch (err) {
    // request.js 已展示执行失败原因。
  } finally {
    executingId.value = null
  }
}

// 状态标签映射统一从 constants 取（与后端 1~7 状态字典一致，避免多页重复定义）
const statusTagType = taskStatusTagType
const statusLabel = (status) => getTaskStatusLabel(status, t)

// ========== 生命周期 ==========
onMounted(() => {
  loadData()
  loadSources()
})
</script>

<style scoped>
.project-list {
  display: flex;
  flex-direction: column;
  gap: var(--workbench-space-2);
  min-width: 0;
}

.page-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: var(--workbench-space-1);
}
.page-header h1 {
  font-size: var(--workbench-font-title);
  font-weight: 650;
  line-height: 1.35;
}
.search-card {
  display: grid;
  grid-template-columns: minmax(0, 320px) auto;
  justify-content: start;
  gap: var(--workbench-space-1);
  margin-bottom: var(--workbench-space-2);
}
.project-name,
.project-path,
.project-created {
  word-break: normal;
  overflow-wrap: anywhere;
}
.project-name {
  color: var(--workbench-accent);
  font-weight: 600;
  text-decoration: none;
  text-underline-offset: 3px;
}
.project-name:hover, .project-name:focus-visible {
  text-decoration: underline;
}
.project-path {
  display: grid;
  grid-template-columns: auto minmax(0, 1fr);
  align-items: center;
  column-gap: var(--workbench-space-1);
}
.project-path > span:first-child {
  grid-column: 1 / -1;
}
.project-path .el-icon {
  color: var(--workbench-accent);
}
.project-created {
  font-variant-numeric: tabular-nums;
  color: var(--workbench-text-muted);
}
.task-stats,
.project-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px var(--workbench-space-1);
}
.project-actions .el-button + .el-button {
  margin-inline-start: 0;
}
</style>

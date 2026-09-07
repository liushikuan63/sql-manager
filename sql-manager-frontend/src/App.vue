<!--
  App.vue - 根组件 & 经典后台管理布局
  
  布局结构：
  ┌──────────────────────────────────────────┐
  │ Header（顶部导航栏：系统名称 + 用户信息） │
  ├────────┬─────────────────────────────────┤
  │        │                                 │
  │ Sidebar│         Main Content            │
  │ (菜单) │      <router-view />            │
  │        │                                 │
  │        │                                 │
  └────────┴─────────────────────────────────┘
-->
<template>
  <!-- 全局中文语言包（Element Plus 按需引入后不再在 main.js 配置 locale，改由此处提供） -->
  <el-config-provider :locale="zhCn">
    <!-- 登录页：不显示布局框架 -->
    <router-view v-if="isPublicPage" />
    <!-- 业务页：经典后台管理布局 -->
    <el-container v-else class="app-container">
    <!-- 左侧菜单栏 -->
    <el-aside :width="isCollapse ? '64px' : '220px'" class="app-aside">
      <!-- 系统 Logo -->
      <div class="logo-area">
        <el-icon :size="24" color="#409eff"><Coin /></el-icon>
        <span v-show="!isCollapse" class="logo-text">SQL 管理系统</span>
      </div>

      <!-- 导航菜单 -->
      <el-menu
        :default-active="activeMenu"
        :collapse="isCollapse"
        :collapse-transition="false"
        router
        background-color="#304156"
        text-color="#bfcbd9"
        active-text-color="#409eff"
        class="sidebar-menu"
      >
        <el-menu-item index="/dashboard">
          <el-icon><Odometer /></el-icon>
          <template #title>工作台</template>
        </el-menu-item>

        <el-menu-item index="/datasource">
          <el-icon><Connection /></el-icon>
          <template #title>数据源管理</template>
        </el-menu-item>

        <el-menu-item index="/project">
          <el-icon><FolderOpened /></el-icon>
          <template #title>迁移项目</template>
        </el-menu-item>

        <el-menu-item index="/typemapping">
          <el-icon><Switch /></el-icon>
          <template #title>类型映射</template>
        </el-menu-item>

        <el-menu-item index="/config">
          <el-icon><Setting /></el-icon>
          <template #title>系统配置</template>
        </el-menu-item>

        <el-menu-item index="/audit">
          <el-icon><Document /></el-icon>
          <template #title>审计日志</template>
        </el-menu-item>
      </el-menu>
    </el-aside>

    <!-- 右侧内容区 -->
    <el-container class="main-container">
      <!-- 顶部导航栏 -->
      <el-header class="app-header">
        <div class="header-left">
          <!-- 菜单折叠/展开按钮 -->
          <el-icon
            class="collapse-btn"
            :size="20"
            @click="isCollapse = !isCollapse"
          >
            <Fold v-if="!isCollapse" />
            <Expand v-else />
          </el-icon>

          <!-- 面包屑导航 -->
          <el-breadcrumb separator="/">
            <el-breadcrumb-item :to="{ path: '/' }">首页</el-breadcrumb-item>
            <el-breadcrumb-item v-if="currentTitle">
              {{ currentTitle }}
            </el-breadcrumb-item>
          </el-breadcrumb>
        </div>

        <div class="header-right">
          <!-- 用户信息 -->
          <el-dropdown trigger="click">
            <span class="user-info">
              <el-icon><User /></el-icon>
              <span class="username">{{ userStore.userInfo.username || '管理员' }}</span>
              <el-icon class="el-icon--right"><ArrowDown /></el-icon>
            </span>
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item>
                  角色：{{ userStore.userInfo.role || 'ADMIN' }}
                </el-dropdown-item>
                <el-dropdown-item divided @click="handleLogout">
                  退出登录
                </el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
        </div>
      </el-header>

      <!-- 主内容区 -->
      <el-main class="app-main">
        <router-view />
      </el-main>
    </el-container>
    </el-container>
  </el-config-provider>
</template>

<script setup>
/**
 * 根组件 - 经典后台管理布局
 * 包含：左侧菜单栏 + 顶部导航栏 + 主内容区
 */
import { ref, computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useUserStore } from '@/stores/user'
import { ElMessage } from 'element-plus'
import zhCn from 'element-plus/es/locale/lang/zh-cn'

const route = useRoute()
const router = useRouter()
const userStore = useUserStore()

/** 是否为公开页面（登录页等，不显示布局框架） */
const isPublicPage = computed(() => route.meta?.public === true)

/** 菜单是否折叠 */
const isCollapse = ref(false)

/** 当前激活的菜单项（根据路由 path 自动高亮） */
const activeMenu = computed(() => {
  const path = route.path
  // /project/123 高亮 /project，/project/create 高亮 /project
  if (path.startsWith('/project')) return '/project'
  return path
})

/** 当前页面标题（用于面包屑显示） */
const currentTitle = computed(() => route.meta?.title || '')

// ========== 主题切换 ==========
/**
 * 亮/暗主题：Element Plus 暗色方案以 html 根元素 .dark 类激活（main.js 已引入 dark/css-vars.css），
 * 用户选择持久化到 localStorage，刷新后恢复。
 */
const isDark = ref(localStorage.getItem('theme') === 'dark')

/** 应用当前主题到文档根元素 */
function applyTheme() {
  document.documentElement.classList.toggle('dark', isDark.value)
}

/** 切换主题并持久化 */
function toggleTheme() {
  isDark.value = !isDark.value
  localStorage.setItem('theme', isDark.value ? 'dark' : 'light')
  applyTheme()
}
applyTheme()

/** 退出登录：清空登录态后跳转登录页（路由守卫会拦截未登录状态） */
function handleLogout() {
  closeRealtime()
  userStore.logout()
  router.push('/login')
  ElMessage.success('已退出登录')
}

// ========== v3.21：WebSocket 实时事件通道 ==========
/**
 * 任务失败全局通知：
 * - 订阅 TASK_STATUS 事件，status=4（失败）时弹出桌面级通知（右上角），
 *   无论用户当前在哪个页面都能第一时间感知失败；
 * - 事件同时驱动本组件内的失败计数徽标刷新（菜单可见）；
 * - 仅业务页面（已登录）订阅，登录页自动跳过（realtime 内部无 token 不连接）。
 */
let unsubscribeRealtime = null

function handleRealtimeEvent(event) {
  if (event.type === 'TASK_STATUS' && event.status === 4) {
    ElNotification({
      title: '迁移任务失败',
      message: `表 ${event.srcTable || event.taskId} 迁移失败：${event.lastError || '未知原因'}`,
      type: 'error',
      duration: 8000
    })
  }
}

onMounted(() => {
  if (!isPublicPage.value) {
    unsubscribeRealtime = subscribeRealtime(handleRealtimeEvent)
  }
})

// 登录页 <-> 业务页切换时重新挂载订阅（登录成功进入业务页、退出回到登录页）
watch(isPublicPage, (pub) => {
  if (pub) {
    if (unsubscribeRealtime) {
      unsubscribeRealtime()
      unsubscribeRealtime = null
    }
    closeRealtime()
  } else {
    unsubscribeRealtime = subscribeRealtime(handleRealtimeEvent)
  }
})

onUnmounted(() => {
  if (unsubscribeRealtime) {
    unsubscribeRealtime()
    unsubscribeRealtime = null
  }
})
</script>

<style>
/* ========== 全局样式重置 ========== */
* {
  margin: 0;
  padding: 0;
  box-sizing: border-box;
}

html, body, #app {
  width: 100%;
  height: 100%;
  font-family: 'Helvetica Neue', Helvetica, 'PingFang SC', 'Hiragino Sans GB',
    'Microsoft YaHei', Arial, sans-serif;
}

/* ========== 布局容器 ========== */
.app-container {
  height: 100vh;
}

/* ========== 左侧菜单栏 ========== */
.app-aside {
  background-color: #304156;
  transition: width 0.3s;
  overflow: hidden;
}

.logo-area {
  height: 60px;
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 8px;
  background-color: #263445;
  border-bottom: 1px solid #1f2d3d;
}

.logo-text {
  color: #fff;
  font-size: 16px;
  font-weight: 600;
  white-space: nowrap;
}

.sidebar-menu {
  border-right: none;
}

/* ========== 顶部导航栏 ========== */
.app-header {
  height: 60px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 0 20px;
  background: #fff;
  box-shadow: 0 1px 4px rgba(0, 21, 41, 0.08);
  z-index: 1;
}

.header-left {
  display: flex;
  align-items: center;
  gap: 16px;
}

.collapse-btn {
  cursor: pointer;
  color: #606266;
  transition: color 0.2s;
}

.collapse-btn:hover {
  color: #409eff;
}

.header-right {
  display: flex;
  align-items: center;
}

.user-info {
  display: flex;
  align-items: center;
  gap: 6px;
  cursor: pointer;
  color: #606266;
  font-size: 14px;
}

.user-info:hover {
  color: #409eff;
}

.username {
  max-width: 120px;
  overflow: hidden;
  text-overflow: ellipsis;
}

/* ========== 主内容区 ========== */
.main-container {
  background-color: var(--el-bg-color-page);
}

.app-main {
  padding: 20px;
  overflow-y: auto;
}
</style>

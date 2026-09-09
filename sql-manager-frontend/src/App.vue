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
  <el-config-provider :locale="elementLocale">
    <!-- 登录页：不显示布局框架 -->
    <router-view v-if="isPublicPage" />
    <!-- 业务页：经典后台管理布局 -->
    <el-container v-else class="app-container">
    <!-- 桌面端左侧菜单栏 -->
    <el-aside v-if="!isMobile" :width="isCollapse ? '64px' : '220px'" class="app-aside">
      <!-- 系统 Logo -->
      <div class="logo-area">
        <el-icon :size="24" color="#409eff"><Coin /></el-icon>
        <span v-show="!isCollapse" class="logo-text">{{ t('app.name') }}</span>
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
          <template #title>{{ t('nav.dashboard') }}</template>
        </el-menu-item>

        <el-menu-item index="/datasource">
          <el-icon><Connection /></el-icon>
          <template #title>{{ t('nav.datasource') }}</template>
        </el-menu-item>

        <el-menu-item index="/project">
          <el-icon><FolderOpened /></el-icon>
          <template #title>{{ t('nav.project') }}</template>
        </el-menu-item>

        <el-menu-item index="/typemapping">
          <el-icon><Switch /></el-icon>
          <template #title>{{ t('nav.typeMapping') }}</template>
        </el-menu-item>

        <el-menu-item index="/config">
          <el-icon><Setting /></el-icon>
          <template #title>{{ t('nav.config') }}</template>
        </el-menu-item>

        <el-menu-item index="/audit">
          <el-icon><Document /></el-icon>
          <template #title>{{ t('nav.audit') }}</template>
        </el-menu-item>
      </el-menu>
    </el-aside>

    <!-- 移动端导航：Drawer 保留焦点管理、Esc/遮罩关闭与可访问标题 -->
    <el-drawer
      v-model="mobileNavVisible"
      :title="t('nav.menu')"
      direction="ltr"
      size="220px"
      append-to-body
      class="mobile-nav-drawer"
    >
      <nav :aria-label="t('nav.primary')">
        <div class="logo-area">
          <el-icon :size="24" color="#409eff"><Coin /></el-icon>
          <span class="logo-text">{{ t('app.name') }}</span>
        </div>
        <el-menu
          :default-active="activeMenu"
          router
          background-color="#304156"
          text-color="#bfcbd9"
          active-text-color="#409eff"
          class="sidebar-menu mobile-sidebar-menu"
          @select="closeMobileNavigation"
        >
          <el-menu-item index="/dashboard">
            <el-icon><Odometer /></el-icon>
            <template #title>{{ t('nav.dashboard') }}</template>
          </el-menu-item>
          <el-menu-item index="/datasource">
            <el-icon><Connection /></el-icon>
            <template #title>{{ t('nav.datasource') }}</template>
          </el-menu-item>
          <el-menu-item index="/project">
            <el-icon><FolderOpened /></el-icon>
            <template #title>{{ t('nav.project') }}</template>
          </el-menu-item>
          <el-menu-item index="/typemapping">
            <el-icon><Switch /></el-icon>
            <template #title>{{ t('nav.typeMapping') }}</template>
          </el-menu-item>
          <el-menu-item index="/config">
            <el-icon><Setting /></el-icon>
            <template #title>{{ t('nav.config') }}</template>
          </el-menu-item>
          <el-menu-item index="/audit">
            <el-icon><Document /></el-icon>
            <template #title>{{ t('nav.audit') }}</template>
          </el-menu-item>
        </el-menu>
      </nav>
    </el-drawer>

    <!-- 右侧内容区 -->
    <el-container class="main-container">
      <!-- 顶部导航栏 -->
      <el-header class="app-header">
        <div class="header-left">
          <!-- 菜单折叠/展开按钮 -->
          <el-button
            class="collapse-btn"
            text
            :aria-label="navigationToggleLabel"
            :aria-expanded="isMobile ? mobileNavVisible : !isCollapse"
            :title="navigationToggleLabel"
            @click="toggleNavigation"
          >
            <el-icon :size="20">
              <Fold v-if="!isCollapse" />
              <Expand v-else />
            </el-icon>
          </el-button>

          <!-- 面包屑导航 -->
          <el-breadcrumb separator="/">
          <el-breadcrumb-item :to="{ path: '/' }">{{ t('nav.home') }}</el-breadcrumb-item>
            <el-breadcrumb-item v-if="currentTitle">
              {{ currentTitle }}
            </el-breadcrumb-item>
          </el-breadcrumb>
        </div>

        <div class="header-right">
          <el-button
            class="theme-btn"
            text
            :aria-label="isDark ? t('app.themeToLight') : t('app.themeToDark')"
            :title="isDark ? t('app.themeToLight') : t('app.themeToDark')"
            @click="toggleTheme"
          >
            <el-icon><Sunny v-if="isDark" /><Moon v-else /></el-icon>
          </el-button>
          <el-select v-model="selectedLocale" class="locale-select" size="small" :aria-label="t('app.language')">
            <el-option
              v-for="locale in localeOptions"
              :key="locale"
              :label="locale === 'zh-CN' ? t('language.zhCN') : t('language.enUS')"
              :value="locale"
            />
          </el-select>
          <!-- 用户信息 -->
          <el-dropdown trigger="click">
            <span class="user-info" role="button" tabindex="0" :aria-label="t('app.userMenu')">
              <el-icon><User /></el-icon>
              <span class="username">{{ userStore.userInfo.username || t('common.administrator') }}</span>
              <el-icon class="el-icon--right"><ArrowDown /></el-icon>
            </span>
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item>
                  {{ t('app.role', { role: userStore.userInfo.role || 'ADMIN' }) }}
                </el-dropdown-item>
                <el-dropdown-item divided @click="handleLogout">
                  {{ t('app.logout') }}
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
import { ref, computed, onMounted, onUnmounted, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { useRoute, useRouter } from 'vue-router'
import { useUserStore } from '@/stores/user'
import { subscribeRealtime, closeRealtime } from '@/utils/realtime'
import { ElMessage, ElNotification } from 'element-plus'
import { activeLocale, setLocale } from '@/i18n'
import { getElementPlusLocale } from '@/i18n/element-plus'

const route = useRoute()
const router = useRouter()
const userStore = useUserStore()
const { t, te } = useI18n()

const localeOptions = ['zh-CN', 'en-US']
const selectedLocale = computed({
  get: () => activeLocale.value,
  set: (value) => setLocale(value)
})
const elementLocale = computed(() => getElementPlusLocale(activeLocale.value))

/** 是否为公开页面（登录页等，不显示布局框架） */
const isPublicPage = computed(() => route.meta?.public === true)

/** 是否为移动端布局 */
const isMobile = ref(window.matchMedia('(max-width: 767px)').matches)
/** 桌面端菜单是否折叠 */
const isCollapse = ref(false)
/** 移动端 Drawer 是否打开 */
const mobileNavVisible = ref(false)
const mobileMedia = window.matchMedia('(max-width: 767px)')
function updateMobile() {
  isMobile.value = mobileMedia.matches
  if (!isMobile.value) mobileNavVisible.value = false
}

/** 根据当前设备切换桌面侧栏或移动端导航 Drawer */
function toggleNavigation() {
  if (isMobile.value) {
    mobileNavVisible.value = !mobileNavVisible.value
  } else {
    isCollapse.value = !isCollapse.value
  }
}

/** 菜单项选择或路由跳转后关闭移动端 Drawer */
function closeMobileNavigation() {
  mobileNavVisible.value = false
}

const navigationToggleLabel = computed(() => {
  if (isMobile.value) return mobileNavVisible.value ? t('app.navClose') : t('app.navOpen')
  return isCollapse.value ? t('app.sidebarExpand') : t('app.sidebarCollapse')
})

/** 当前激活的菜单项（根据路由 path 自动高亮） */
const activeMenu = computed(() => {
  const path = route.path
  // /project/123 高亮 /project，/project/create 高亮 /project
  if (path.startsWith('/project')) return '/project'
  return path
})

/** 当前页面标题（用于面包屑显示） */
const currentTitle = computed(() => route.meta?.titleKey ? t(route.meta.titleKey) : '')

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
  ElMessage.success(t('app.logoutSuccess'))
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
    const failureKey = event.failureCode ? `task.failure.${event.failureCode}` : ''
    const failureArgs = event.failureArgs && typeof event.failureArgs === 'object' && !Array.isArray(event.failureArgs)
      ? event.failureArgs
      : undefined
    const reason = failureKey && te(failureKey)
      ? t(failureKey, failureArgs)
      : (event.lastError || t('common.unknownReason'))
    ElNotification({
      title: t('app.realtimeTaskFailed'),
      message: t('app.realtimeTaskFailedMessage', {
        table: event.srcTable || event.taskId,
        reason
      }),
      type: 'error',
      duration: 8000
    })
  }
}
onMounted(() => {
  window.addEventListener('resize', updateMobile)
  mobileMedia.addEventListener?.('change', updateMobile)
  updateMobile()
  if (!isPublicPage.value) {
    unsubscribeRealtime = subscribeRealtime(handleRealtimeEvent)
  }
})

// 路由变更后关闭移动端 Drawer，避免跳转后遮挡新页面。
watch(() => route.fullPath, () => {
  closeMobileNavigation()
})

// 登录页 <-> 业务页切换时重新挂载订阅（登录成功进入业务页、退出回到登录页）
watch(isPublicPage, (pub) => {
  if (pub) {
    closeMobileNavigation()
    if (unsubscribeRealtime) {
      unsubscribeRealtime()
      unsubscribeRealtime = null
    }
    closeRealtime()
  } else {
    unsubscribeRealtime = subscribeRealtime(handleRealtimeEvent)
  }
})

watch(activeLocale, (locale) => {
  document.documentElement.lang = locale
}, { immediate: true })

onUnmounted(() => {
  window.removeEventListener('resize', updateMobile)
  mobileMedia.removeEventListener?.('change', updateMobile)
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

.mobile-nav-drawer .el-drawer__body {
  padding: 0;
  background-color: #304156;
}

.mobile-sidebar-menu {
  min-height: 100%;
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

.collapse-btn,
.theme-btn {
  flex-shrink: 0;
  color: #606266;
  transition: color 0.2s;
}

.collapse-btn:hover,
.theme-btn:hover,
.collapse-btn:focus-visible,
.theme-btn:focus-visible {
  color: #409eff;
}

.user-info:focus-visible {
  outline: 2px solid #409eff;
  outline-offset: 4px;
  border-radius: 4px;
}

.header-right {
  display: flex;
  align-items: center;
  gap: 8px;
}

.locale-select {
  width: 132px;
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

@media (max-width: 767px) {
  .app-header {
    padding: 0 12px;
  }

  .header-left {
    gap: 8px;
    min-width: 0;
  }

  .el-breadcrumb {
    min-width: 0;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }

  .username {
    display: none;
  }

  .locale-select {
    width: 108px;
  }

  .app-main {
    padding: 12px;
  }
}

@media (prefers-reduced-motion: reduce) {
  *,
  *::before,
  *::after {
    animation-duration: 0.01ms !important;
    animation-iteration-count: 1 !important;
    scroll-behavior: auto !important;
    transition-duration: 0.01ms !important;
  }
}
</style>

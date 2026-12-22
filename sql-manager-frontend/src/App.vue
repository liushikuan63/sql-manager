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
    <IdentityRecovery v-else-if="!userStore.isIdentityReady" />
    <!-- 业务页：经典后台管理布局 -->
    <el-container v-else class="app-container">
    <!-- 桌面端左侧菜单栏 -->
    <el-aside v-if="!isMobile" :width="isCollapse ? '64px' : '216px'" :class="['app-aside', { 'is-collapsed': isCollapse }]">
      <!-- 系统 Logo -->
      <div class="logo-area">
        <el-icon :size="24" class="logo-icon"><Coin /></el-icon>
        <span v-show="!isCollapse" class="logo-text">{{ t('app.name') }}</span>
      </div>

      <!-- 导航菜单 -->
      <nav :aria-label="t('nav.primary')">
      <el-menu
        :default-active="activeMenu"
        :collapse="isCollapse"
        :collapse-transition="false"
        router
        class="sidebar-menu"
      >
        <el-menu-item index="/dashboard"><el-icon><Odometer /></el-icon><template #title>{{ t('nav.dashboard') }}</template></el-menu-item>
        <el-menu-item-group v-for="group in navigationGroups" :key="group.key" :title="isCollapse ? '' : t(`nav.groups.${group.key}`)">
          <el-menu-item v-for="item in group.items" :key="item.path" :index="item.path">
            <el-icon><component :is="item.icon" /></el-icon>
            <template #title>{{ t(`nav.${item.key}`) }}</template>
          </el-menu-item>
        </el-menu-item-group>
      </el-menu>
      </nav>
    </el-aside>

    <!-- 移动端导航：Drawer 保留焦点管理、Esc/遮罩关闭与可访问标题 -->
    <el-drawer
      v-model="mobileNavVisible"
      :title="t('nav.menu')"
      direction="ltr"
      size="224px"
      append-to-body
      class="mobile-nav-drawer"
    >
      <nav :aria-label="t('nav.primary')">
        <div class="logo-area">
          <el-icon :size="24" class="logo-icon"><Coin /></el-icon>
          <span class="logo-text">{{ t('app.name') }}</span>
        </div>
        <el-menu
          :default-active="activeMenu"
          router
          class="sidebar-menu mobile-sidebar-menu"
          @select="closeMobileNavigation"
        >
          <el-menu-item index="/dashboard"><el-icon><Odometer /></el-icon><template #title>{{ t('nav.dashboard') }}</template></el-menu-item>
          <el-menu-item-group v-for="group in navigationGroups" :key="group.key" :title="t(`nav.groups.${group.key}`)">
            <el-menu-item v-for="item in group.items" :key="item.path" :index="item.path">
              <el-icon><component :is="item.icon" /></el-icon>
              <template #title>{{ t(`nav.${item.key}`) }}</template>
            </el-menu-item>
          </el-menu-item-group>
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
            <el-breadcrumb-item v-if="route.path.startsWith('/jobs/')" :to="{ path: '/jobs' }">{{ t('nav.jobs') }}</el-breadcrumb-item>
            <el-breadcrumb-item v-else-if="route.path.startsWith('/project/')" :to="{ path: '/project' }">{{ t('nav.project') }}</el-breadcrumb-item>
            <el-breadcrumb-item v-else-if="route.path.startsWith('/operations/')" :to="{ path: '/operations' }">{{ t('nav.operations') }}</el-breadcrumb-item>
            <el-breadcrumb-item v-else-if="route.path.startsWith('/config/')" :to="{ path: '/config' }">{{ t('nav.config') }}</el-breadcrumb-item>
            <el-breadcrumb-item v-else-if="route.path.startsWith('/validation/')" :to="{ path: '/project' }">{{ t('nav.project') }}</el-breadcrumb-item>
            <el-breadcrumb-item v-if="currentTitle">
              {{ currentTitle }}
            </el-breadcrumb-item>
          </el-breadcrumb>
        </div>

        <div class="header-right">
          <button
            v-if="assistantAllowed" class="ai-launcher" type="button" aria-haspopup="dialog"
            :aria-label="t('dfAi.title')" :title="t('dfAi.title')" data-testid="ai-trigger"
            @click="openAiAssistant()"
          >
            AI<span>{{ t('dfAi.short') }}</span>
          </button>
          <el-button
            class="cmd-trigger-btn"
            text
            :aria-label="t('commandPalette.title')"
            :title="t('commandPalette.shortcutHint')"
            data-testid="command-palette-trigger"
            @click="commandPaletteOpen = true"
          >
            <span>{{ t('commandPalette.triggerLabel') }}</span>
            <kbd class="header-kbd">Ctrl+K</kbd>
          </el-button>
          <el-dropdown class="appearance-dropdown" trigger="click" @command="selectStyle">
            <el-button
              class="style-btn"
              text
              :aria-label="t('app.visualStyle')"
              :title="t('app.visualStyle')"
            >
              <el-icon><Brush /></el-icon>
            </el-button>
            <template #dropdown>
              <el-dropdown-menu class="appearance-style-menu">
                <el-dropdown-item
                  v-for="style in styleOptions"
                  :key="style"
                  :command="style"
                  :class="{ 'is-active': activeStyle === style }"
                  :aria-current="activeStyle === style ? 'true' : undefined"
                >
                  <span :class="['style-option-swatch', `style-option-swatch--${style}`]" aria-hidden="true"></span>
                  <span>{{ t(`app.styles.${style}`) }}</span>
                  <el-icon v-if="activeStyle === style"><Check /></el-icon>
                </el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
          <el-button
            class="theme-btn"
            text
            :aria-label="isDark ? t('app.themeToLight') : t('app.themeToDark')"
            :title="isDark ? t('app.themeToLight') : t('app.themeToDark')"
            :aria-pressed="isDark"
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
            <button type="button" class="user-info" :aria-label="t('app.userMenu')">
              <el-icon><User /></el-icon>
              <span class="username">{{ userStore.userInfo.username || t('auth.identityUnknown') }}</span>
              <el-icon class="el-icon--right"><ArrowDown /></el-icon>
            </button>
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item disabled class="user-role-item">
                  {{ t('app.role', { role: localizedRole }) }}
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
      <p v-if="realtimeDelayed && userStore.isIdentityReady" class="realtime-delay" role="status">{{ t('app.realtimeDelayed') }}</p>
      <el-main class="app-main">
        <router-view v-slot="{ Component }">
          <component :is="Component" :key="route.path" />
        </router-view>
      </el-main>
    </el-container>
    </el-container>
    <AiAssistant v-if="assistantAllowed" />
    <CommandPalette
      v-if="!isPublicPage && userStore.isIdentityReady"
      v-model="commandPaletteOpen"
      :navigation-groups="navigationGroups"
      :can-operate="userStore.canOperate"
      @toggle-theme="toggleTheme"
      @toggle-locale="toggleLocale"
    />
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
import { Brush, Check, Connection, FolderOpened, Position, Switch, Setting, Document, Monitor, Timer, Collection, Key, Upload, Share, DataAnalysis, Bell, User } from '@element-plus/icons-vue'
import { activeLocale, setLocale } from '@/i18n'
import { getElementPlusLocale } from '@/i18n/element-plus'
import IdentityRecovery from '@/views/IdentityRecovery.vue'
import CommandPalette from '@/components/CommandPalette.vue'
import AiAssistant from '@/components/ai/AiAssistant.vue'
import { aiTasks, openAiAssistant } from '@/components/ai/aiBridge'
import { currentIdentityRedirect } from '@/utils/identityRedirect'
import { useTheme } from '@/composables/useTheme'

const route = useRoute()
const router = useRouter()
const userStore = useUserStore()
const { t, te } = useI18n()
// Both navigation surfaces use the same permitted entries and ordering.
const navigationGroups = computed(() => [
  { key: 'development', items: [
    { path: '/jobs', key: 'jobs', icon: Position },
    { path: '/project', key: 'project', icon: FolderOpened },
    { path: '/workbench', key: 'sqlWorkbench', icon: Document },
    { path: '/schema-governance', key: 'schemaGovernance', icon: Share }
  ] },
  { key: 'resources', items: [
    ...(userStore.canOperate ? [{ path: '/datasource', key: 'datasource', icon: Connection }] : []),
    { path: '/assets', key: 'assets', icon: Collection },
    { path: '/typemapping', key: 'typeMapping', icon: Switch }
  ] },
  { key: 'operations', items: [
    { path: '/operations', key: 'operations', icon: Monitor },
    { path: '/operations/schedules', key: 'schedules', icon: Timer },
    { path: '/observability', key: 'observability', icon: DataAnalysis },
    { path: '/alerts', key: 'alertCenter', icon: Bell }
  ] },
  { key: 'administration', items: [
    ...(userStore.isAdmin ? [{ path: '/config/drivers', key: 'driverManagement', icon: Upload }] : []),
    { path: '/config', key: 'config', icon: Setting },
    ...(userStore.isAdmin ? [{ path: '/config/users', key: 'userManagement', icon: User }, { path: '/secrets', key: 'secrets', icon: Key }, { path: '/audit', key: 'audit', icon: Document }] : [])
  ] }
])
const localizedRole = computed(() => {
  const role = userStore.userRole
  if (!role) return t('auth.identityUnknown')
  const key = `app.roles.${role}`
  return te(key) ? t(key) : role
})
let sessionSyncDisposed = false

/** 跨标签 token 变动立即撤销旧角色；确认新身份后重新经过目标路由的角色守卫。 */
async function onSessionStorage(event) {
  if (event.storageArea && event.storageArea !== window.localStorage) return
  if (event.key !== null && event.key !== 'token') return
  const redirect = currentIdentityRedirect(router)
  userStore.syncSessionFromStorage(true)
  const revision = userStore.sessionRevision
  closeRealtime()
  try {
    if (!userStore.token) {
      await router.replace({ path: '/login', query: { redirect } })
      return
    }
    await router.replace({ path: '/identity', query: { redirect } })
    if (sessionSyncDisposed || revision !== userStore.sessionRevision) return
    try { await userStore.ensureIdentity() } catch { /* 恢复页保留错误与重试入口。 */ }
    if (sessionSyncDisposed) return
    if (!userStore.token && currentIdentityRedirect(router) === redirect) {
      await router.replace({ path: '/login', query: { redirect } })
    } else if (revision === userStore.sessionRevision && userStore.isIdentityReady) {
      await router.replace(redirect)
    }
  } catch { /* 路由加载失败时保留恢复入口，不让异步事件产生未处理拒绝。 */ }
}

const localeOptions = ['zh-CN', 'en-US']
const commandPaletteOpen = ref(false)
function toggleLocale() {
  setLocale(activeLocale.value === 'zh-CN' ? 'en-US' : 'zh-CN')
}
const selectedLocale = computed({
  get: () => activeLocale.value,
  set: (value) => setLocale(value)
})
const elementLocale = computed(() => getElementPlusLocale(activeLocale.value))

/** 是否为公开页面（登录页等，不显示布局框架） */
const isPublicPage = computed(() => route.meta?.public === true)
const assistantAllowed = computed(() => userStore.isIdentityReady && aiTasks(route, userStore.userRole).length > 0)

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
  if (path === '/jobs' || path.startsWith('/jobs/')) return '/jobs'
  return path
})

/** 当前页面标题（用于面包屑显示） */
const currentTitle = computed(() => route.meta?.titleKey ? t(route.meta.titleKey) : '')

// 登录页和业务外壳共用主题状态；不影响会话与路由。
const { isDark, activeStyle, styleOptions, selectStyle, toggleTheme } = useTheme()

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
const realtimeDelayed = ref(false)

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
  window.addEventListener('storage', onSessionStorage)
  window.addEventListener('resize', updateMobile)
  mobileMedia.addEventListener?.('change', updateMobile)
  updateMobile()
})

// 路由变更后关闭移动端 Drawer，避免跳转后遮挡新页面。
watch(() => route.fullPath, () => {
  closeMobileNavigation()
})

// 登录页 <-> 业务页切换时重新挂载订阅（登录成功进入业务页、退出回到登录页）
watch([isPublicPage, () => userStore.isIdentityReady, () => userStore.token], ([pub, ready]) => {
  closeMobileNavigation()
  if (unsubscribeRealtime) {
    unsubscribeRealtime()
    unsubscribeRealtime = null
  }
  closeRealtime()
  realtimeDelayed.value = false
  if (!pub && ready) {
    unsubscribeRealtime = subscribeRealtime(handleRealtimeEvent, value => { realtimeDelayed.value = value })
  }
}, { immediate: true })

watch(activeLocale, (locale) => {
  document.documentElement.lang = locale
}, { immediate: true })

onUnmounted(() => {
  sessionSyncDisposed = true
  window.removeEventListener('storage', onSessionStorage)
  window.removeEventListener('resize', updateMobile)
  mobileMedia.removeEventListener?.('change', updateMobile)
  if (unsubscribeRealtime) {
    unsubscribeRealtime()
    unsubscribeRealtime = null
  }
})
</script>

<style>
.app-container {
  height: 100vh;
  height: 100dvh;
  overflow: hidden;
}
.app-aside {
  display: flex;
  flex-direction: column;
  position: relative;
  z-index: 2;
  flex-shrink: 0;
  background: var(--workbench-nav);
  border-right: 1px solid color-mix(in srgb, var(--workbench-nav-text) 12%, transparent);
  transition: width 0.26s cubic-bezier(0.2, 0.75, 0.25, 1);
  overflow: hidden;
}
.app-aside > nav { flex: 1; min-height: 0; overflow-y: auto; overflow-x: hidden; }
.app-aside::after {
  position: absolute;
  inset: auto 0 0;
  height: 180px;
  background: radial-gradient(ellipse at 50% 100%, color-mix(in srgb, var(--workbench-nav-marker) 18%, transparent), transparent 70%);
  pointer-events: none;
  content: '';
}
.logo-area {
  flex-shrink: 0;
  position: relative;
  height: 56px;
  padding: 0 20px;
  display: flex;
  align-items: center;
  justify-content: flex-start;
  gap: 12px;
  border-bottom: 1px solid color-mix(in srgb, var(--workbench-nav-text) 12%, transparent);
  transition: padding 0.2s ease;
}
.logo-icon {
  width: 30px;
  height: 30px;
  color: var(--workbench-nav-marker);
  flex-shrink: 0;
  border: 1px solid color-mix(in srgb, var(--workbench-nav-marker) 30%, transparent);
  border-radius: 6px;
  background: linear-gradient(145deg, color-mix(in srgb, var(--workbench-nav-marker) 20%, transparent), color-mix(in srgb, var(--workbench-accent) 14%, transparent));
  box-shadow: 0 8px 20px color-mix(in srgb, var(--workbench-nav) 24%, transparent), inset 0 1px color-mix(in srgb, #ffffff 10%, transparent);
}
.logo-lockup { display: flex; min-width: 0; flex-direction: column; gap: 1px; }
.logo-text {
  color: var(--workbench-nav-active);
  font-size: 15px;
  font-weight: 650;
  letter-spacing: 0.01em;
  white-space: nowrap;
}
.logo-caption {
  color: var(--workbench-nav-text);
  font-size: 10px;
  font-weight: 600;
  letter-spacing: 0.14em;
  opacity: 0.68;
  white-space: nowrap;
}
.app-aside.is-collapsed .logo-area { justify-content: center; padding-inline: 0; }
.sidebar-menu {
  --el-menu-bg-color: var(--workbench-nav);
  --el-menu-text-color: var(--workbench-nav-text);
  --el-menu-active-color: var(--workbench-nav-active);
  --el-menu-hover-bg-color: var(--workbench-nav-hover);
  --el-menu-item-height: 38px;
  border-right: 0;
  padding: 8px 0;
  background: transparent;
}
.sidebar-menu .el-menu-item-group__title { padding: 14px 20px 5px; font-size: 11px; letter-spacing: .04em; color: var(--workbench-nav-text); opacity: .75; }
.app-aside.is-collapsed .el-menu-item-group__title { padding: 0; height: 8px; overflow: hidden; }
.sidebar-menu .el-menu-item {
  position: relative;
  height: 38px;
  margin: 2px 8px;
  padding: 0 12px !important;
  gap: 11px;
  border-radius: 5px;
  transition: color 160ms ease, background-color 160ms ease, transform 160ms ease;
}
.sidebar-menu .el-menu-item:hover { transform: translateX(2px); }
.sidebar-menu .el-menu-item::before {
  position: absolute;
  top: 10px;
  bottom: 10px;
  left: 0;
  width: 3px;
  border-radius: 0 4px 4px 0;
  background: var(--workbench-nav-marker);
  opacity: 0;
  transform: scaleY(0.72);
  transition: opacity 160ms ease, transform 160ms ease;
  content: '';
}
.sidebar-menu .el-menu-item.is-active {
  background: var(--workbench-nav-selected);
  font-weight: 600;
  box-shadow: inset 0 0 0 1px color-mix(in srgb, var(--workbench-nav-marker) 14%, transparent);
}
.sidebar-menu .el-menu-item.is-active::before { opacity: 1; transform: scaleY(1); }
.sidebar-menu .el-menu-item .el-icon { font-size: 18px; }
.sidebar-menu.el-menu--collapse .el-menu-item { justify-content: center; margin-inline: 8px; padding: 0 !important; }
.sidebar-menu.el-menu--collapse .el-menu-item:hover { transform: translateY(-1px); }
.sidebar-menu.el-menu--collapse .el-menu-item::before { left: 0; }
.sidebar-menu .el-menu-item:focus-visible {
  outline-color: var(--workbench-nav-marker);
  outline-offset: -3px;
}
.mobile-nav-drawer { background: var(--workbench-nav); }
.mobile-nav-drawer .el-drawer__header {
  margin: 0;
  padding: 20px;
  color: var(--workbench-nav-active);
  border-bottom: 1px solid color-mix(in srgb, var(--workbench-nav-text) 12%, transparent);
}
.mobile-nav-drawer .el-drawer__close-btn { color: var(--workbench-nav-text); }
.mobile-nav-drawer .el-drawer__close-btn:focus-visible { outline-color: var(--workbench-nav-marker); }
.mobile-nav-drawer .el-drawer__body { padding: 0; background: var(--workbench-nav); }
.mobile-sidebar-menu { min-height: 100%; }

.app-header {
  position: relative;
  height: 52px;
  flex-shrink: 0;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--workbench-space-2);
  padding: 0 16px;
  color: var(--workbench-text);
  background: color-mix(in srgb, var(--workbench-panel) 91%, transparent);
  backdrop-filter: blur(18px);
  border-bottom: 1px solid var(--workbench-border);
  z-index: 1;
}
.header-left { display: flex; align-items: center; gap: 16px; min-width: 0; }
.collapse-btn, .theme-btn, .style-btn {
  width: 42px;
  height: 42px;
  flex-shrink: 0;
  color: var(--workbench-text-regular);
  border-radius: 5px;
}
.collapse-btn:hover, .theme-btn:hover, .style-btn:hover { color: var(--workbench-accent); background: var(--workbench-accent-soft); }
.header-right { display: flex; align-items: center; gap: 8px; flex-shrink: 0; }
.ai-launcher {
  display: inline-flex; align-items: center; justify-content: center; gap: 4px;
  min-height: 34px; padding: 3px 10px; font: inherit; font-weight: 600; font-size: 13px;
  background: var(--workbench-accent-soft); color: var(--workbench-accent);
  border: 1px solid var(--workbench-border); border-radius: 6px; cursor: pointer;
}
.ai-launcher:hover { border-color: currentColor; }
.ai-launcher:focus-visible { outline: 2px solid currentColor; outline-offset: 2px; }
@media (max-width: 1100px) {
  .ai-launcher { padding-inline: 6px; min-width: 34px; }
  .ai-launcher span { display: none; }
  .header-right .username { max-width: 68px; }
}
.appearance-dropdown { display: flex; }
.style-btn .el-icon, .theme-btn .el-icon { font-size: 18px; }
.locale-select { width: 132px; }
.user-info {
  display: flex;
  align-items: center;
  gap: 9px;
  min-height: 40px;
  padding: 0 12px;
  border: 0;
  border-radius: 5px;
  background: var(--workbench-panel-muted);
  cursor: pointer;
  color: var(--workbench-text-regular);
  font-size: var(--workbench-font-body);
  transition: color 160ms ease, background-color 160ms ease, box-shadow 160ms ease;
}
.user-info:hover { color: var(--workbench-accent); background: var(--workbench-accent-soft); box-shadow: 0 0 0 1px var(--workbench-border) inset; }
.username { max-width: 120px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.realtime-delay { margin: 0; padding: 6px 16px; font-size: 13px; line-height: 1.5; background: var(--el-color-warning-light-9); color: var(--workbench-text); }
.main-container { min-width: 0; min-height: 0; background: transparent; }
.app-main {
  min-width: 0;
  min-height: 0;
  padding: 16px;
  overflow: auto;
  scrollbar-gutter: stable;
}

@media (max-width: 1024px) {
  .app-main { padding: 14px; }
}
@media (max-width: 767px) {
  .app-header { height: 52px; padding: 0 12px; gap: 8px; }
  .header-left { gap: 8px; }
  .header-left .el-breadcrumb { min-width: 0; white-space: nowrap; overflow: hidden; }
  .header-left .el-breadcrumb__item:first-child { display: none; }
  .header-left .el-breadcrumb__separator { margin: 0 6px; }
  .username { display: none; }
  .header-right { gap: 2px; }
  .collapse-btn, .theme-btn, .style-btn { width: 38px; height: 38px; }
  .locale-select { width: 94px; }
  .app-main { padding: 12px 10px 20px; }
}
@media (max-width: 480px) {
  .header-left .el-breadcrumb { display: none; }
  .header-right { gap: 1px; }
  .app-header { padding-inline: 6px; gap: 3px; }
  .collapse-btn, .theme-btn, .style-btn { width: 34px; height: 36px; }
  .locale-select { width: 82px; }
  .user-info { min-width: 34px; min-height: 36px; justify-content: center; padding-inline: 8px; }
  .user-info .el-icon--right { display: none; }
}
.cmd-trigger-btn {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 4px 10px;
  border: 1px solid var(--el-border-color, #cbd5e1);
  border-radius: 6px;
  font-size: 12px;
}
.header-kbd {
  font-size: 10px;
  padding: 1px 5px;
  border-radius: 4px;
  border: 1px solid var(--el-border-color, #cbd5e1);
  color: var(--el-text-color-secondary, #64748b);
}
@media (min-width: 768px) and (max-width: 940px) {
  .cmd-trigger-btn .header-kbd, .header-right .username { display: none; }
  .header-right { gap: 2px; }
  .header-right .locale-select { width: 100px; }
}
.batch-action-bar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
  padding: 8px 14px;
  margin-bottom: 10px;
  border-radius: 8px;
  background: var(--el-color-primary-light-9, #eff6ff);
  border: 1px solid var(--el-color-primary-light-7, #bfdbfe);
  font-size: 13px;
}
.monitor-row-check {
  margin-right: 6px;
  vertical-align: middle;
}
@media (max-width: 767px) {
  .cmd-trigger-btn { display: none; }
}
</style>

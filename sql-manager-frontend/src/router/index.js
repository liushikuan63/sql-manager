/**
 * Vue Router 路由配置
 *
 * 路由结构：
 * / → 重定向到 /datasource
 * /datasource → 数据源管理
 * /project → 迁移项目（列表 + 创建向导 + 项目详情）
 * /typemapping → 类型映射规则管理
 * /config → 系统配置
 * /audit → 审计日志
 */
import { watch } from 'vue'
import { createRouter, createWebHistory } from 'vue-router'
import { activeLocale, translate } from '@/i18n'

/**
 * 路由表定义
 * 所有业务页面嵌套在 Layout 布局组件内
 */
const routes = [
  {
    path: '/login',
    name: 'Login',
    component: () => import('@/views/Login.vue'),
    meta: { titleKey: 'routes.login', public: true }
  },
  {
    path: '/',
    redirect: '/dashboard'
  },
  {
    path: '/dashboard',
    name: 'Dashboard',
    component: () => import('@/views/dashboard/Dashboard.vue'),
    meta: { titleKey: 'routes.dashboard', icon: 'Odometer' }
  },
  {
    path: '/datasource',
    name: 'DataSource',
    component: () => import('@/views/datasource/SourceList.vue'),
    meta: { titleKey: 'routes.datasource', icon: 'Connection' }
  },
  {
    path: '/project',
    name: 'ProjectList',
    component: () => import('@/views/project/ProjectList.vue'),
    meta: { titleKey: 'routes.project', icon: 'FolderOpened' }
  },
  {
    path: '/project/create',
    name: 'ProjectWizard',
    component: () => import('@/views/project/ProjectWizard.vue'),
    meta: { titleKey: 'routes.projectCreate', icon: 'Plus', hidden: true }
  },
  {
    path: '/project/:id',
    name: 'ProjectDetail',
    component: () => import('@/views/project/ProjectDetail.vue'),
    meta: { titleKey: 'routes.projectDetail', hidden: true }
  },
  {
    path: '/validation/:taskId',
    name: 'ValidationReport',
    component: () => import('@/views/validation/ValidationReport.vue'),
    meta: { titleKey: 'routes.validation', hidden: true }
  },
  {
    path: '/typemapping',
    name: 'TypeMapping',
    component: () => import('@/views/typemapping/TypeMapping.vue'),
    meta: { titleKey: 'routes.typeMapping', icon: 'Switch' }
  },
  {
    path: '/config',
    name: 'SystemConfig',
    component: () => import('@/views/config/SystemConfig.vue'),
    meta: { titleKey: 'routes.config', icon: 'Setting' }
  },
  {
    path: '/audit',
    name: 'AuditLog',
    component: () => import('@/views/audit/AuditLog.vue'),
    meta: { titleKey: 'routes.audit', icon: 'Document' }
  },
  {
    path: '/:pathMatch(.*)*',
    redirect: { name: 'Dashboard' }
  }
]

const router = createRouter({
  // v3.18：路由基址与后端 context-path（/sql-manager）对齐，前端页面部署在 /sql-manager/ 下
  history: createWebHistory('/sql-manager/'),
  routes
})

function updateDocumentTitle(route) {
  const pageTitle = route.meta.titleKey ? translate(route.meta.titleKey) : ''
  document.title = pageTitle
    ? `${pageTitle} - ${translate('app.name')}`
    : translate('app.name')
}

/**
 * 全局前置守卫
 * - 检查是否已登录（localStorage 中是否有 token）
 * - 未登录则跳转登录页
 */
router.beforeEach((to, from, next) => {
  // 鉴权守卫：公开页面放行，否则检查 Token
  const token = localStorage.getItem('token')
  if (to.meta.public) {
    // 已登录用户访问登录页，直接跳转首页
    if (token && to.path === '/login') {
      next('/')
    } else {
      next()
    }
  } else if (!token) {
    next('/login')
  } else {
    next()
  }
})

router.afterEach((to) => {
  updateDocumentTitle(to)
})

watch(activeLocale, () => {
  updateDocumentTitle(router.currentRoute.value)
}, { immediate: true })

export default router

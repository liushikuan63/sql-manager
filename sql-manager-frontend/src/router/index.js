/**
 * Vue Router 路由配置
 *
 * 路由结构：
 * / → 重定向到 /dashboard
 * /validation → 双表校验，/validation/:taskId → 迁移任务校验报告
 * /datasource → 数据源管理
 * /project → 迁移项目（列表 + 创建向导 + 项目详情）
 * /typemapping → 类型映射规则管理
 * /config → 系统配置
 * /audit → 审计日志
 */
import { watch } from 'vue'
import { createRouter, createWebHistory } from 'vue-router'
import { activeLocale, translate } from '@/i18n'
import { useUserStore } from '@/stores/user'
import { identityRedirect } from '@/utils/identityRedirect'
import { ElMessage } from 'element-plus'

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
    path: '/identity',
    name: 'IdentityRecovery',
    component: () => import('@/views/IdentityRecovery.vue'),
    meta: { titleKey: 'routes.identityRecovery', public: true }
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
    meta: { titleKey: 'routes.datasource', icon: 'Connection', roles: ['ADMIN', 'DBA'] }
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
    meta: { titleKey: 'routes.projectCreate', icon: 'Plus', hidden: true, roles: ['ADMIN', 'DBA'] }
  },
  {
    path: '/project/:id',
    name: 'ProjectDetail',
    component: () => import('@/views/project/ProjectDetail.vue'),
    meta: { titleKey: 'routes.projectDetail', hidden: true }
  },
  {
    path: '/jobs',
    name: 'FlowList',
    component: () => import('@/views/jobs/FlowList.vue'),
    meta: { titleKey: 'routes.jobs', icon: 'Position' }
  },
  {
    path: '/jobs/new',
    name: 'FlowCreate',
    component: () => import('@/views/jobs/FlowDesigner.vue'),
    meta: { titleKey: 'routes.jobCreate', hidden: true, roles: ['ADMIN', 'DBA'] }
  },
  {
    path: '/jobs/:id',
    name: 'FlowDesigner',
    component: () => import('@/views/jobs/FlowDesigner.vue'),
    meta: { titleKey: 'routes.jobDesigner', hidden: true }
  },
  {
    path: '/operations',
    name: 'RunMonitor',
    component: () => import('@/views/operations/RunMonitor.vue'),
    meta: { titleKey: 'routes.operations', icon: 'Monitor' }
  },
  {
    path: '/operations/schedules',
    name: 'ScheduleList',
    component: () => import('@/views/operations/ScheduleList.vue'),
    meta: { titleKey: 'routes.schedules', icon: 'Timer' }
  },
  {
    path: '/validation',
    name: 'ValidationStandalone',
    component: () => import('@/views/validation/ValidationReport.vue'),
    meta: { titleKey: 'nav.validation', icon: 'Checked' }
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
    path: '/workbench',
    name: 'SqlWorkbench',
    component: () => import('@/views/workbench/SqlWorkbench.vue'),
    meta: { titleKey: 'routes.sqlWorkbench', icon: 'EditPen' }
  },
  {
    path: '/schema-governance',
    name: 'SchemaGovernance',
    component: () => import('@/views/schema/SchemaGovernance.vue'),
    meta: { titleKey: 'routes.schemaGovernance', icon: 'Connection' }
  },
  {
    path: '/alerts',
    name: 'AlertCenter',
    component: () => import('@/views/alerts/AlertCenter.vue'),
    meta: { titleKey: 'routes.alertCenter', icon: 'Bell' }
  },
  {
    path: '/observability',
    name: 'Observability',
    component: () => import('@/views/observability/ScheduleDagView.vue'),
    meta: { titleKey: 'routes.observability', icon: 'Monitor' }
  },
  {
    path: '/config/drivers',
    name: 'JdbcDriverManagement',
    component: () => import('@/views/config/DriverManagement.vue'),
    meta: { titleKey: 'routes.driverManagement', icon: 'Upload', roles: ['ADMIN'] }
  },
  {
    path: '/config',
    name: 'SystemConfig',
    component: () => import('@/views/config/SystemConfig.vue'),
    meta: { titleKey: 'routes.config', icon: 'Setting' }
  },
  {
    path: '/config/users',
    name: 'UserManagement',
    component: () => import('@/views/config/UserManagement.vue'),
    meta: { titleKey: 'routes.userManagement', icon: 'User', roles: ['ADMIN'] }
  },
  {
    path: '/assets',
    name: 'AssetList',
    component: () => import('@/views/assets/AssetList.vue'),
    meta: { titleKey: 'routes.assets', icon: 'Collection' }
  },
  {
    path: '/secrets',
    name: 'SecretList',
    component: () => import('@/views/secrets/SecretList.vue'),
    meta: { titleKey: 'routes.secrets', icon: 'Key', roles: ['ADMIN'] }
  },
  {
    path: '/audit',
    name: 'AuditLog',
    component: () => import('@/views/audit/AuditLog.vue'),
    meta: { titleKey: 'routes.audit', icon: 'Document', roles: ['ADMIN'] }
  },
  {
    path: '/:pathMatch(.*)*',
    name: 'NotFound',
    component: () => import('@/views/NotFound.vue'),
    meta: { titleKey: 'routes.notFound', hidden: true }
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
 * - 有缓存 token 时，先确认真实身份再开放业务页；网络失败进入可重试公开页。
 * - 前端入口限制只改善交互，服务端鉴权仍是权限边界。
 */
router.beforeEach(async (to) => {
  const userStore = useUserStore()
  if (to.meta.public) {
    if (userStore.isIdentityReady) return identityRedirect(to.query.redirect)
    if (to.path === '/identity' && !userStore.token) return { path: '/login', query: to.query }
    return true
  }
  const login = { path: '/login', query: { redirect: to.fullPath } }
  if (!localStorage.getItem('token')) {
    userStore.logout()
    return login
  }
  try {
    await userStore.ensureIdentity()
  } catch {
    // 保留 token 供重试，不能把网络失败当作管理员或放行业务页。
  }
  if (!userStore.isIdentityReady) {
    return userStore.token ? { path: '/identity', query: { redirect: to.fullPath } } : login
  }
  // /validation?reportId=… is also a read-only link for existing reports.
  if (to.name === 'ValidationStandalone' && !userStore.canOperate) {
    const id = Number(to.query.reportId)
    if (!Number.isSafeInteger(id) || id <= 0) return '/dashboard'
  }
  if (to.meta.roles && !to.meta.roles.includes(userStore.userRole)) {
    ElMessage.warning(translate('http.forbidden'))
    return '/dashboard'
  }
  return true
})

router.afterEach((to) => {
  updateDocumentTitle(to)
})

watch(activeLocale, () => {
  updateDocumentTitle(router.currentRoute.value)
}, { immediate: true })

export default router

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
import { createRouter, createWebHistory } from 'vue-router'

/**
 * 路由表定义
 * 所有业务页面嵌套在 Layout 布局组件内
 */
const routes = [
  {
    path: '/login',
    name: 'Login',
    component: () => import('@/views/Login.vue'),
    meta: { title: '登录', public: true }
  },
  {
    path: '/',
    redirect: '/dashboard'
  },
  {
    path: '/dashboard',
    name: 'Dashboard',
    component: () => import('@/views/dashboard/Dashboard.vue'),
    meta: { title: '工作台', icon: 'Odometer' }
  },
  {
    path: '/datasource',
    name: 'DataSource',
    component: () => import('@/views/datasource/SourceList.vue'),
    meta: { title: '数据源管理', icon: 'Connection' }
  },
  {
    path: '/project',
    name: 'ProjectList',
    component: () => import('@/views/project/ProjectList.vue'),
    meta: { title: '迁移项目', icon: 'FolderOpened' }
  },
  {
    path: '/project/create',
    name: 'ProjectWizard',
    component: () => import('@/views/project/ProjectWizard.vue'),
    meta: { title: '创建项目', icon: 'Plus', hidden: true }
  },
  {
    path: '/project/:id',
    name: 'ProjectDetail',
    component: () => import('@/views/project/ProjectDetail.vue'),
    meta: { title: '项目详情', hidden: true }
  },
  {
    path: '/validation/:taskId',
    name: 'ValidationReport',
    component: () => import('@/views/validation/ValidationReport.vue'),
    meta: { title: '校验报告', hidden: true }
  },
  {
    path: '/typemapping',
    name: 'TypeMapping',
    component: () => import('@/views/typemapping/TypeMapping.vue'),
    meta: { title: '类型映射', icon: 'Switch' }
  },
  {
    path: '/config',
    name: 'SystemConfig',
    component: () => import('@/views/config/SystemConfig.vue'),
    meta: { title: '系统配置', icon: 'Setting' }
  },
  {
    path: '/audit',
    name: 'AuditLog',
    component: () => import('@/views/audit/AuditLog.vue'),
    meta: { title: '审计日志', icon: 'Document' }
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

/**
 * 全局前置守卫
 * - 检查是否已登录（localStorage 中是否有 token）
 * - 未登录则跳转登录页
 */
router.beforeEach((to, from, next) => {
  // 设置页面标题
  document.title = to.meta.title
    ? `${to.meta.title} - SQL 管理系统`
    : 'SQL 管理系统'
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

export default router

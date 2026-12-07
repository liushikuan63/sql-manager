/** 只接受站内业务路径，防止恢复页/登录页互相重定向。 */
export function identityRedirect(value) {
  if (typeof value !== 'string' || !value.startsWith('/') || value.startsWith('//')
      || value.includes('\\') || /^\/(login|identity)(?:[/?#]|$)/.test(value)) return '/dashboard'
  return value
}

/** 初始守卫尚未提交路由时保留浏览器深链；恢复/登录页沿用原业务目标。 */
export function currentIdentityRedirect(router) {
  const route = router.currentRoute.value
  const isRecoveryRoute = route.path === '/login' || route.path === '/identity'
  return identityRedirect((isRecoveryRoute && route.query?.redirect)
    || (route.matched?.length ? route.fullPath : router.options?.history?.location || route.fullPath))
}

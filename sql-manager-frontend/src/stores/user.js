/**
 * 用户状态管理（Pinia Store）
 *
 * 管理当前登录用户信息、JWT Token、角色权限
 */
import { defineStore } from 'pinia'
import { ref, computed } from 'vue'

export const useUserStore = defineStore('user', () => {
  // ========== 状态 ==========
  /** JWT Token（持久化到 localStorage） */
  const token = ref(localStorage.getItem('token') || '')

  /** 当前用户信息 */
  const emptyUser = () => ({
    id: null,
    username: '',
    role: '',        // ADMIN / DBA / VIEWER
    realName: ''
  })
  const userInfo = ref(emptyUser())
  const identityState = ref('idle')
  const identityError = ref('')
  let identityToken = ''
  const sessionRevision = ref(0)
  let pendingIdentity = null

  // ========== 计算属性 ==========
  /** 是否已登录 */
  const isLoggedIn = computed(() => !!token.value)

  /** 缓存 token 本身不证明当前用户身份；权限只来自与当前会话绑定的服务端资料。 */
  const isIdentityReady = computed(() => !!token.value && identityState.value === 'ready' && identityToken === token.value)

  /** 当前用户角色 */
  const userRole = computed(() => isIdentityReady.value ? userInfo.value.role : '')

  const canOperate = computed(() => isIdentityReady.value && ['ADMIN', 'DBA'].includes(userRole.value))

  /** 是否为管理员 */
  const isAdmin = computed(() => isIdentityReady.value && userRole.value === 'ADMIN')

  /** 是否为只读角色 */
  const isViewer = computed(() => isIdentityReady.value && userRole.value === 'VIEWER')

  // ========== 操作 ==========
  /**
   * 设置 Token 并持久化
   * @param {string} newToken JWT Token 字符串
   */
  function setToken(newToken) {
    pendingIdentity = null
    identityToken = ''
    // Revoke readiness before notifying synchronous session observers. They must
    // never issue a read with the old identity while logout clears the token.
    identityState.value = 'idle'
    sessionRevision.value++
    userInfo.value = emptyUser()
    identityError.value = ''
    token.value = typeof newToken === 'string' ? newToken : ''
    if (token.value) localStorage.setItem('token', token.value)
    else localStorage.removeItem('token')
  }

  /** storage 事件包括 A→B→A；即使最终 token 相同，也必须撤销事件前的身份。 */
  function syncSessionFromStorage(force = false) {
    const storedToken = localStorage.getItem('token') || ''
    if (!force && storedToken === token.value) return false
    setToken(storedToken)
    return true
  }

  /**
   * 设置用户信息
   * @param {Object} info 用户信息对象
   */
  function setUserInfo(info, expectedToken = token.value) {
    if (!expectedToken || expectedToken !== token.value) return false
    const id = info?.userId ?? info?.id
    if (id == null || !info?.username || !['ADMIN', 'DBA', 'VIEWER'].includes(info?.role)) return false
    userInfo.value = { id, username: info.username, role: info.role, realName: info.realName || '' }
    identityToken = expectedToken
    identityState.value = 'ready'
    identityError.value = ''
    return true
  }

  /** 同一会话的恢复共用请求；会话切换后晚到的成功和失败都不能修改新身份。 */
  function ensureIdentity() {
    syncSessionFromStorage()
    if (!token.value) return Promise.resolve(false)
    if (isIdentityReady.value) return Promise.resolve(true)
    if (pendingIdentity) return pendingIdentity

    const expectedToken = token.value
    const revision = sessionRevision.value
    const isCurrent = () => revision === sessionRevision.value && expectedToken === token.value
      && expectedToken === localStorage.getItem('token')
    identityState.value = 'loading'
    identityError.value = ''
    const pending = (async () => {
      try {
        // auth -> request -> router -> store 已存在；按需加载防止初始化循环。
        const { getUserInfo } = await import('@/api/auth')
        if (!isCurrent()) return false
        const info = await getUserInfo()
        if (!isCurrent()) return false
        if (!setUserInfo(info, expectedToken)) throw new Error('Identity response is incomplete or has an unsupported role')
        return true
      } catch (error) {
        if (!isCurrent()) return false
        identityState.value = 'error'
        identityError.value = 'auth.identityFailed'
        userInfo.value = emptyUser()
        identityToken = ''
        throw error
      } finally {
        if (pendingIdentity === pending) pendingIdentity = null
      }
    })()
    pendingIdentity = pending
    return pending
  }

  /**
   * 退出登录，清除 Token 和用户信息
   */
  function logout() {
    setToken('')
  }

  return {
    token,
    userInfo,
    isLoggedIn,
    identityState,
    identityError,
    sessionRevision,
    isIdentityReady,
    canOperate,
    userRole,
    isAdmin,
    isViewer,
    setToken,
    setUserInfo,
    ensureIdentity,
    syncSessionFromStorage,
    logout
  }
})

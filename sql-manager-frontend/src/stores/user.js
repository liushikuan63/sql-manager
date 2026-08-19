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
  const userInfo = ref({
    id: null,
    username: '',
    role: '',        // ADMIN / DBA / VIEWER
    realName: ''
  })

  // ========== 计算属性 ==========
  /** 是否已登录 */
  const isLoggedIn = computed(() => !!token.value)

  /** 当前用户角色 */
  const userRole = computed(() => userInfo.value.role)

  /** 是否为管理员 */
  const isAdmin = computed(() => userInfo.value.role === 'ADMIN')

  /** 是否为只读角色 */
  const isViewer = computed(() => userInfo.value.role === 'VIEWER')

  // ========== 操作 ==========
  /**
   * 设置 Token 并持久化
   * @param {string} newToken JWT Token 字符串
   */
  function setToken(newToken) {
    token.value = newToken
    localStorage.setItem('token', newToken)
  }

  /**
   * 设置用户信息
   * @param {Object} info 用户信息对象
   */
  function setUserInfo(info) {
    userInfo.value = { ...userInfo.value, ...info }
  }

  /**
   * 退出登录，清除 Token 和用户信息
   */
  function logout() {
    token.value = ''
    userInfo.value = { id: null, username: '', role: '', realName: '' }
    localStorage.removeItem('token')
  }

  return {
    token,
    userInfo,
    isLoggedIn,
    userRole,
    isAdmin,
    isViewer,
    setToken,
    setUserInfo,
    logout
  }
})

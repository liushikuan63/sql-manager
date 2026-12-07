/**
 * 认证 API
 * 对应后端接口：/api/auth
 */
import request from '@/utils/request'

/**
 * 登录
 * @param {string} username 用户名
 * @param {string} password 密码
 * @returns {Promise<{ token: string, userId: number, username: string, realName: string, role: string }>}
 */
export function login(username, password) {
  return request({
    url: '/auth/login',
    method: 'post',
    data: { username, password },
    // 登录失败提示由本页自行处理（展示在表单上方更符合登录页交互习惯）
    silent: true
  })
}

/** 身份恢复失败由恢复页面持续展示；401 仍由统一拦截器退出当前会话。 */
export function getUserInfo() {
  return request({ url: '/auth/userinfo', method: 'get', silent: true })
}

/**
 * 获取一次性 WebSocket 握手票据。
 * 请求层会在 Authorization 头中携带 JWT；票据接口失败由实时通道静默退避重试，
 * 避免网络波动时反复打断用户操作。
 * @returns {Promise<{ ticket: string }>}
 */
export function getWsTicket() {
  return request({
    url: '/auth/ws-ticket',
    method: 'post',
    silent: true
  })
}

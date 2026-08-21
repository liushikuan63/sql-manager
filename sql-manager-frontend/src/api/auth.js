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

/**
 * Axios 请求工具封装
 *
 * 功能：
 * 1. 统一 baseURL 配置
 * 2. JWT Token 自动携带（请求拦截器注入 Authorization 头）
 * 3. 统一错误拦截（网络错误 / HTTP 状态码 / 业务错误码）
 * 4. 响应体 Result<T> 自动解包（直接返回 data 字段）
 */
import axios from 'axios'
import { ElMessage } from 'element-plus'
import router from '@/router'

// 创建 Axios 实例
const service = axios.create({
  baseURL: '/api',           // 所有请求以 /api 开头，由 Vite 代理转发到后端
  timeout: 30000,            // 请求超时 30 秒（迁移操作可能耗时较长）
  headers: {
    'Content-Type': 'application/json'
  }
})

/**
 * 请求拦截器
 * - 从 localStorage 读取 JWT Token 并注入到 Authorization 头
 * - Token 格式：Bearer <token>
 */
service.interceptors.request.use(
  (config) => {
    const token = localStorage.getItem('token')
    if (token) {
      config.headers['Authorization'] = `Bearer ${token}`
    }
    return config
  },
  (error) => {
    console.error('请求拦截器异常：', error)
    return Promise.reject(error)
  }
)

/**
 * 响应拦截器
 * - 解包后端统一响应体 Result<T>：{ code, message, data }
 * - code === 200 表示成功，返回 data 字段
 * - code !== 200 表示业务错误，弹出提示并返回 Promise.reject
 * - HTTP 错误（401/403/500 等）统一处理
 */
service.interceptors.response.use(
  (response) => {
    const res = response.data

    // 后端统一响应体格式：{ code: number, message: string, data: T }
    // code === 0 表示业务成功
    if (res.code === 0) {
      return res.data  // 直接返回 data 字段（Result<T> 解包）
    }

    // 业务错误：code !== 0
    const errMsg = res.message || '操作失败'

    // Token 过期或无效（401）→ 跳转登录页
    if (res.code === 401) {
      localStorage.removeItem('token')
      ElMessage.error('登录已过期，请重新登录')
      router.push('/login')
      return Promise.reject(new Error(errMsg))
    }

    // 其他业务错误 → 弹出错误提示
    ElMessage.error(errMsg)
    return Promise.reject(new Error(errMsg))
  },
  (error) => {
    // HTTP 层错误（网络断开、超时、服务端 5xx 等）
    let message = '网络异常，请稍后重试'

    if (error.response) {
      const status = error.response.status
      switch (status) {
        case 400:
          message = '请求参数错误'
          break
        case 401:
          message = '未授权，请重新登录'
          localStorage.removeItem('token')
          router.push('/login')
          break
        case 403:
          message = '拒绝访问，权限不足'
          break
        case 404:
          message = '请求资源不存在'
          break
        case 500:
          message = '服务器内部错误'
          break
        default:
          message = `请求失败 (${status})`
      }
    } else if (error.code === 'ECONN_ABORTED') {
      message = '请求超时，请稍后重试'
    }

    ElMessage.error(message)
    return Promise.reject(error)
  }
)

// 导出封装后的 Axios 实例
export default service

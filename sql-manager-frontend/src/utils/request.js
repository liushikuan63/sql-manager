/**
 * Axios 请求工具封装（企业级）
 *
 * 职责：
 * 1. 统一 baseURL 与超时配置
 * 2. JWT Token 自动携带（请求拦截器注入 Authorization 头）
 * 3. 统一响应解包：Result<T> 的 code === 0 时直接返回 data 字段
 * 4. 统一错误处理（业务错误码 / HTTP 状态码 / 网络异常 / 超时）
 * 5. Token 过期自动清理登录态并跳转登录页（防并发请求重复触发）
 * 6. 支持 config.silent 静默降级：跳过自动弹窗，由调用方自行处理错误
 *    （适用于登录页、后台轮询等不需要全局弹窗的场景）
 *
 * 错误提示策略（单点提示原则）：
 * - 默认所有错误由本拦截器统一弹出 ElMessage，页面层无需重复提示；
 * - 页面仅在需要补充业务上下文时再提示（如「连接失败」附带连接参数说明），
 *   或使用 silent 配置完全接管提示。
 */
import axios from 'axios'
import { ElMessage } from 'element-plus'
import router from '@/router'
import { useUserStore } from '@/stores/user'

// 创建 Axios 实例
const service = axios.create({
  // v3.18：API 基址与后端前缀对齐（context-path=/sql-manager + mvc.path=/api = /sql-manager/api），
  // dev 由 Vite 代理转发；生产由 Nginx `location /sql-manager/api` 反代到后端
  baseURL: '/sql-manager/api',
  timeout: 30000,            // 请求超时 30 秒（迁移操作可能耗时较长）
  headers: {
    'Content-Type': 'application/json'
  }
})

// ==================== 请求拦截器 ====================

/**
 * 请求拦截：
 * - 从 localStorage 读取 JWT Token 注入 Authorization: Bearer <token>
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

// ==================== 响应拦截器 ====================

/** 是否正在执行「登录过期跳转」流程（防抖：并发 401 只提示/跳转一次） */
let redirectingToLogin = false
const REALTIME_CLOSE_EVENT = 'sql-manager:close-realtime'

/**
 * 在登录态失效后关闭实时连接。
 *
 * realtime -> auth -> request 已存在依赖链，因此这里不能静态 import realtime，
 * 否则会形成 request -> realtime -> auth -> request 循环。实时模块在初始化时注册该
 * 应用级事件；请求层同步派发事件，使现有 socket、心跳和重连立即失效。
 */
function closeRealtimeAfterUnauthorized() {
  window.dispatchEvent(new Event(REALTIME_CLOSE_EVENT))
}

/**
 * 登录态失效统一处理：
 * - 清理 Token 与用户信息（Pinia + localStorage），并停止实时通道
 * - 仅提示一次并跳转登录页（redirectingToLogin 防抖，避免并发请求各自触发）
 */
function handleUnauthorized() {
  if (redirectingToLogin) return
  redirectingToLogin = true
  try {
    const userStore = useUserStore()
    userStore.logout()
  } catch (e) {
    // Pinia 尚未初始化（理论上不会发生，兜底手动清理 localStorage）
    localStorage.removeItem('token')
  }
  closeRealtimeAfterUnauthorized()
  ElMessage.error('登录已过期，请重新登录')
  router.push('/login').finally(() => {
    // 跳转完成后重置防抖标志，允许下次过期再次触发
    redirectingToLogin = false
  })
}

service.interceptors.response.use(
  (response) => {
    const res = response.data

    // 后端统一响应体格式：{ code: number, message: string, data: T }
    // code === 0 表示业务成功
    if (res.code === 0) {
      return res.data  // 直接返回 data 字段（Result<T> 解包）
    }

    // ===== 业务错误：code !== 0 =====
    const errMsg = res.message || '操作失败'

    // 登录接口的 401 表示凭据错误，由 Login.vue 在表单内展示；其他接口的
    // 401 才表示现有会话失效，需要清理登录态并跳转。
    if (res.code === 401 && response.config.url !== '/auth/login') {
      handleUnauthorized()
      return Promise.reject(new Error(errMsg))
    }

    // 其他业务错误 → 弹窗提示（silent 场景由调用方处理，不自动提示）
    if (!response.config.silent) {
      ElMessage.error(errMsg)
    }
    return Promise.reject(new Error(errMsg))
  },
  (error) => {
    // ===== HTTP 层错误（网络断开、超时、服务端 5xx 等） =====
    let message = '网络异常，请稍后重试'

    if (error.response) {
      const status = error.response.status
      switch (status) {
        case 400:
          message = '请求参数错误'
          break
        case 401:
          // HTTP 401：登录态失效（区别于业务 code=401，两者走同一处理链路）
          handleUnauthorized()
          return Promise.reject(error)
        case 403:
          message = '拒绝访问，权限不足'
          break
        case 404:
          message = '请求资源不存在'
          break
        case 500:
          // 兜底响应已由后端脱敏，message 取后端返回文案（可能为 null，走通用文案）
          message = error.response.data?.message || '服务器内部错误'
          break
        default:
          message = `请求失败 (${status})`
      }
    } else if (error.code === 'ECONNABORTED') {
      message = '请求超时，请稍后重试'
    }

    // silent 场景跳过自动弹窗（如后台轮询静默失败）
    if (!error.config?.silent) {
      ElMessage.error(message)
    }
    return Promise.reject(error)
  }
)

// 导出封装后的 Axios 实例
export default service

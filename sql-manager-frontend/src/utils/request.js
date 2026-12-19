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
import { activeLocale, hasTranslation, translate } from '@/i18n'
import { currentIdentityRedirect } from '@/utils/identityRedirect'
import { parseEtlJson, stringifyEtlJson } from '@/utils/etlJson'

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
    let userStore
    try { userStore = useUserStore() } catch { /* Pinia 初始化前的公开请求没有会话代次。 */ }
    if (userStore && userStore.token !== (token || '')) {
      // 跨标签 storage 事件可能尚未送达，不能把旧页面请求换绑到新账号。
      userStore.syncSessionFromStorage()
      closeRealtimeAfterUnauthorized()
      const error = new axios.CanceledError('Session changed before request dispatch')
      error.config = config
      error.sessionChanged = true
      throw error
    }
    // 记录实际发起请求时的会话，避免旧会话晚到的 401 注销新登录。
    config.identityToken = token
    config.identityRevision = userStore?.sessionRevision
    if (token) {
      config.headers['Authorization'] = `Bearer ${token}`
    }
    config.headers['Accept-Language'] = activeLocale.value
    // Flow definitions and frozen histories may contain INT64/DECIMAL literals beyond IEEE 754.
    if (/^\/etl\/(?:flows|runs)(?:\/|$)/.test(config.url) && config.responseType !== 'blob') {
      config.transformResponse = [parseEtlJson]
      if (config.data && typeof config.data === 'object') config.transformRequest = [data => stringifyEtlJson(data)]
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
function handleUnauthorized(config) {
  if (config && config.identityToken !== undefined && config.identityToken !== localStorage.getItem('token')) return
  let userStore
  try { userStore = useUserStore() } catch { /* 兼容 Pinia 初始化前的兜底。 */ }
  if (config?.identityRevision !== undefined && userStore && config.identityRevision !== userStore.sessionRevision) return
  if (redirectingToLogin) return
  redirectingToLogin = true
  const redirect = currentIdentityRedirect(router)
  try {
    if (userStore) userStore.logout()
    else localStorage.removeItem('token')
  } catch (e) {
    // Pinia 尚未初始化（理论上不会发生，兜底手动清理 localStorage）
    localStorage.removeItem('token')
  }
  closeRealtimeAfterUnauthorized()
  ElMessage.error(translate('auth.expired'))
  // userinfo 是守卫/恢复页本身正在等待的请求；让原流程决定携带哪个深链跳转。
  if (config?.url === '/auth/userinfo') {
    redirectingToLogin = false
    return
  }
  router.push({ path: '/login', query: { redirect } }).finally(() => {
    // 跳转完成后重置防抖标志，允许下次过期再次触发
    redirectingToLogin = false
  })
}

function responseMessage(payload, fallbackKey = 'common.operationFailed') {
  if (typeof payload === 'string' && payload.trim().toLowerCase() === 'invalid cors request') {
    return translate('http.corsRejected')
  }
  if (payload?.messageKey && hasTranslation(payload.messageKey)) {
    return translate(payload.messageKey, normalizedMessageArgs(payload.messageArgs))
  }
  return payload?.message || translate(fallbackKey)
}

/**
 * 后端 messageArgs 是 Object[]，序列化为 JSON 数组，{0}/{1} 占位符按数组插值。
 * 若中间层把数组转成 {"0":..,"1":..} 形式的对象，占位符会静默丢失细节，这里补齐。
 */
function normalizedMessageArgs(value) {
  if (!value || typeof value !== 'object') {
    return undefined
  }
  if (Array.isArray(value)) {
    return value
  }
  const keys = Object.keys(value)
  if (keys.length === 0 || !keys.every((key) => /^\d+$/.test(key))) {
    return value
  }
  return keys
    .sort((left, right) => Number(left) - Number(right))
    .map((key) => value[key])
}

function apiError(payload, fallbackKey) {
  const error = new Error(responseMessage(payload, fallbackKey))
  error.code = payload?.code
  error.messageKey = payload?.messageKey
  error.messageArgs = payload?.messageArgs
  error.fieldErrors = payload?.errors
  error.payload = payload
  return error
}

function isEtlArtifactDownload(config) {
  return config?.responseType === 'blob' && config.method?.toLowerCase() === 'get'
    && /^\/etl\/runs\/[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\/(?:artifacts|reject-artifact)\/[0-9a-f]{64}\/download$/.test(config.url || '')
    && !/[\r\n]/.test(config.url)
}

function blobText(data) {
  return typeof data.text === 'function' ? data.text() : new Promise((resolve, reject) => {
    const reader = new FileReader()
    reader.onload = () => resolve(reader.result)
    reader.onerror = () => reject(new Error('ETL_ARTIFACT_INVALID_RESPONSE'))
    reader.readAsText(data)
  })
}

async function jsonBlobPayload(data) {
  // This is an error-object parsing bound, never the JSON artifact size limit.
  if (typeof Blob === 'undefined' || !(data instanceof Blob) || data.size > 65536
    || !/^(?:application|text)\/(?:[a-z0-9.+-]+\+)?json(?:\s*;|$)/i.test(data.type)) return null
  try {
    const text = await blobText(data)
    if (!text.trimStart().startsWith('{')) return null
    const value = JSON.parse(text)
    return value && typeof value === 'object' && !Array.isArray(value) ? value : null
  } catch { return null }
}

service.interceptors.response.use(
  async (response) => {
    const res = response.data

    // Artifacts stay raw bytes, not Result<T> or parsed/re-encoded JavaScript numbers.
    if (response.config?.responseType === 'blob') {
      if (!isEtlArtifactDownload(response.config)) {
        const error = new Error('ETL_ARTIFACT_INVALID_RESPONSE')
        if (!response.config.silent) ElMessage.error(error.message)
        return Promise.reject(error)
      }
      if (typeof Blob !== 'undefined' && res instanceof Blob) {
        const rejectRole = response.config.url.includes('/reject-artifact/')
        if (!rejectRole && /^text\/csv(?:\s*;|$)/i.test(res.type)) return res
        if (!rejectRole && /^application\/json(?:\s*;|$)/i.test(res.type) && res.size >= 2 && res.size <= 67108864) {
          // Only check the writer's framing. The view verifies the frozen descriptor's size/SHA.
          // Never parse an array, so INT64/DECIMAL bytes survive and >64KiB artifacts work.
          const [first, last] = await Promise.all([blobText(res.slice(0, 1)), blobText(res.slice(-1))])
          if (first === '[' && last === ']') return res
        }
        if (/^application\/x-ndjson(?:\s*;|$)/i.test(res.type) && res.size <= 67108864) {
          // Empty NDJSON is a confirmed zero-row artifact. Keep every numeric literal
          // and escaped newline in the original bytes; the view verifies size/SHA.
          if (res.size === 0) return res
          const [first, last] = await Promise.all([blobText(res.slice(0, 1)), blobText(res.slice(-1))])
          if (first === '{' && last === '\n') return res
        }
        if (!rejectRole
          && /^application\/vnd\.openxmlformats-officedocument\.spreadsheetml\.sheet(?:\s*;|$)/i.test(res.type)
          && res.size >= 64 && res.size <= 67108864) {
          // OOXML .xlsx artifacts are ZIP containers whose first two bytes are 'PK' (0x50 0x4B).
          const head = await blobText(res.slice(0, 2))
          if (head === 'PK') return res
        }
      }
      const payload = await jsonBlobPayload(res)
      if (payload) {
        const error = payload.code === 0 ? new Error('ETL_ARTIFACT_INVALID_RESPONSE') : apiError(payload)
        if (payload.code === 401 && response.config.url !== '/auth/login') {
          handleUnauthorized(response.config)
          return Promise.reject(error)
        }
        if (!response.config.silent) ElMessage.error(error.message)
        return Promise.reject(error)
      }
      const error = new Error('ETL_ARTIFACT_INVALID_RESPONSE')
      if (!response.config.silent) ElMessage.error(error.message)
      return Promise.reject(error)
    }

    // 原始文本响应（如 Prometheus 指标、Markdown 数据字典导出）直接透传；
    // 若服务端返回 JSON 包装体（例如 401/业务错误），仍走下方 Result<T> 解析。
    if (response.config?.responseType === 'text' && typeof res === 'string') {
      const contentType = response.headers?.['content-type'] || ''
      if (!/^(?:application|text)\/(?:[a-z0-9.+-]+\+)?json(?:\s*;|$)/i.test(contentType)) {
        return res
      }
      try {
        const parsed = JSON.parse(res)
        if (parsed && typeof parsed === 'object') {
          if (parsed.code === 0) return parsed.data
          const error = apiError(parsed)
          if (parsed.code === 401 && response.config.url !== '/auth/login') {
            handleUnauthorized(response.config)
            return Promise.reject(error)
          }
          if (!response.config.silent) ElMessage.error(error.message)
          return Promise.reject(error)
        }
      } catch {
        return res
      }
    }

    // 后端统一响应体格式：{ code: number, message: string, data: T }
    // code === 0 表示业务成功
    if (res.code === 0) {
      return res.data  // 直接返回 data 字段（Result<T> 解包）
    }

    // ===== 业务错误：code !== 0 =====
    const error = apiError(res)

    // 登录接口的 401 表示凭据错误，由 Login.vue 在表单内展示；其他接口的
    // 401 才表示现有会话失效，需要清理登录态并跳转。
    if (res.code === 401 && response.config.url !== '/auth/login') {
      handleUnauthorized(response.config)
      return Promise.reject(error)
    }

    // 其他业务错误 → 弹窗提示（silent 场景由调用方处理，不自动提示）
    if (!response.config.silent) {
      ElMessage.error(error.message)
    }
    return Promise.reject(error)
  },
  async (error) => {
    // ===== HTTP 层错误（网络断开、超时、服务端 5xx 等） =====
    if (error.sessionChanged) return Promise.reject(error)
    const config = error.config || error.response?.config
    if (error.response && isEtlArtifactDownload(config)) {
      const payload = await jsonBlobPayload(error.response.data)
      if (payload) {
        error.response.data = payload
        error.payload = payload
      }
    }
    let message = translate('http.network')

    if (error.response) {
      const status = error.response.status
      const payload = error.response.data
      switch (status) {
        case 400:
          message = responseMessage(payload, 'http.invalidRequest')
          break
        case 401:
          // HTTP 401：登录态失效（区别于业务 code=401，两者走同一处理链路）
          if (config?.url !== '/auth/login') {
            handleUnauthorized(config)
            return Promise.reject(error)
          }
          message = responseMessage(payload, 'auth.loginFailed')
          break
        case 403:
          message = responseMessage(payload, 'http.forbidden')
          break
        case 404:
          message = responseMessage(payload, 'http.notFound')
          break
        case 500:
          message = responseMessage(payload, 'http.internal')
          break
        default:
          message = responseMessage(payload, 'http.failed')
          if (!payload?.message && !payload?.messageKey) {
            message = translate('http.failed', { status })
          }
      }
    } else if (error.code === 'ECONNABORTED') {
      message = translate('http.timeout')
    }

    error.message = message

    // silent 场景跳过自动弹窗（如后台轮询静默失败）
    if (!config?.silent) {
      ElMessage.error(message)
    }
    return Promise.reject(error)
  }
)

// 导出封装后的 Axios 实例
export default service

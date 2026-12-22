/**
 * WebSocket 实时事件通道（v3.21，单例）
 *
 * 与后端 WsEventEndpoint 对接：
 * - 先通过受 Authorization 保护的 /auth/ws-ticket 获取一次性短期票据，再连接
 *   /sql-manager/api/ws?ticket=<一次性票据>；JWT 永不进入 URL；
 * - 协议：服务端单向推送 JSON 事件；客户端每 30s 发文本 PING，服务端回 PONG 保活
 *   （穿透 Nginx 的 proxy_read_timeout 空闲断连）
 *
 * 可靠性设计：
 * - 指数退避重连：2s 起步、上限 30s，避免后端重启期间打爆连接；
 * - 未登录（无 token）不连接、不重连；登录页/登出后通道静默关闭；
 * - 页面从后台切回前台时若连接已断，立即重连（配合 usePolling 的可见性策略）；
 * - 订阅者回调异常互相隔离，单个页面出错不影响其他监听方；
 * - 本通道只做「状态变更即时通知」，运行中进度数值仍由既有 /progress 轮询承担，
 *   WS 故障时系统自动退化为纯轮询，功能不受损（尽力而为增强，而非强依赖）。
 */

import { getWsTicket } from '@/api/auth'

const WS_PATH = '/sql-manager/api/ws'
const HEARTBEAT_INTERVAL = 30000
const RECONNECT_BASE = 2000
const RECONNECT_MAX = 30000
const REALTIME_CLOSE_EVENT = 'sql-manager:close-realtime'

let ws = null
let heartbeatTimer = null
let reconnectTimer = null
let reconnectAttempts = 0
let manualClosed = false
/** 正在获取的握手票据，避免多订阅者/可见性事件并发请求票据。 */
let ticketRequest = null
/** 手动关闭时递增，令晚到票据响应和旧 socket 回调立即失效。 */
let connectionEpoch = 0

/** 事件订阅者集合：Set<(event) => void> */
const listeners = new Set()
const connectionListeners = new Set()
let delayed = false

function setDelayed(value) {
  if (delayed === value) return
  delayed = value
  for (const listener of connectionListeners) {
    try { listener(value) } catch { /* UI observers must not affect retries. */ }
  }
}

function buildUrl(ticket) {
  const proto = window.location.protocol === 'https:' ? 'wss:' : 'ws:'
  return `${proto}//${window.location.host}${WS_PATH}?ticket=${encodeURIComponent(ticket)}`
}

function canConnect() {
  return !manualClosed && !!localStorage.getItem('token')
}

function isCurrentTicketRequest(epoch, request, token) {
  return connectionEpoch === epoch && ticketRequest === request && canConnect() && localStorage.getItem('token') === token
}

function startHeartbeat() {
  stopHeartbeat()
  heartbeatTimer = setInterval(() => {
    // readyState=OPEN 才发；CONNECTING/CLOSING 跳过本轮，等重连后恢复
    if (ws && ws.readyState === WebSocket.OPEN) {
      try {
        ws.send('PING')
      } catch (e) {
        // 发送失败由 onclose 统一走重连，不在此处理
      }
    }
  }, HEARTBEAT_INTERVAL)
}

function stopHeartbeat() {
  if (heartbeatTimer) {
    clearInterval(heartbeatTimer)
    heartbeatTimer = null
  }
}

function dispatch(event) {
  listeners.forEach((fn) => {
    try {
      fn(event)
    } catch (e) {
      // 订阅者异常隔离：单个页面回调出错不影响其他监听方与通道本身
      console.warn('实时事件订阅者回调异常（已隔离）:', e)
    }
  })
}

function scheduleReconnect(expectedEpoch = connectionEpoch) {
  if (expectedEpoch !== connectionEpoch || !canConnect()) return
  const delay = Math.min(RECONNECT_BASE * Math.pow(2, reconnectAttempts), RECONNECT_MAX)
  reconnectAttempts++
  if (reconnectAttempts >= 2) setDelayed(true)
  clearTimeout(reconnectTimer)
  reconnectTimer = setTimeout(() => {
    reconnectTimer = null
    if (expectedEpoch === connectionEpoch) connect()
  }, delay)
}

async function connect() {
  if (!canConnect()) return
  if (ws && (ws.readyState === WebSocket.OPEN || ws.readyState === WebSocket.CONNECTING)) return
  if (ws && ws.readyState === WebSocket.CLOSING) return
  if (ws && ws.readyState === WebSocket.CLOSED) ws = null
  if (ticketRequest) return

  const epoch = connectionEpoch
  const token = localStorage.getItem('token')
  if (!token) return

  const pendingTicketRequest = getWsTicket()
  ticketRequest = pendingTicketRequest

  try {
    const result = await pendingTicketRequest
    if (!isCurrentTicketRequest(epoch, pendingTicketRequest, token)) return

    const ticket = result?.ticket
    if (typeof ticket !== 'string' || !ticket) {
      scheduleReconnect(epoch)
      return
    }

    const socket = new WebSocket(buildUrl(ticket))
    if (!isCurrentTicketRequest(epoch, pendingTicketRequest, token)) {
      socket.close()
      return
    }
    ws = socket

    socket.onopen = () => {
      if (connectionEpoch !== epoch || ws !== socket || manualClosed) {
        socket.close()
        return
      }
      reconnectAttempts = 0
      setDelayed(false)
      startHeartbeat()
    }

    socket.onmessage = (ev) => {
      if (connectionEpoch !== epoch || ws !== socket || manualClosed) return
      if (ev.data === 'PONG') return
      let event
      try {
        event = JSON.parse(ev.data)
      } catch (e) {
        return
      }
      if (event && event.type) {
        dispatch(event)
      }
    }

    socket.onclose = () => {
      // 旧 socket 在登出或下一次连接后关闭时，不得停止新心跳或重连新会话。
      if (ws !== socket) return
      ws = null
      stopHeartbeat()
      scheduleReconnect(epoch)
    }

    socket.onerror = () => {
      // 握手被拒（如票据过期）也会触发 onclose，重连统一在 onclose 处理。
    }
  } catch (e) {
    // 票据接口失败和 WebSocket 构造失败都走同一退避链路；silent 请求不会重复弹窗。
    if (isCurrentTicketRequest(epoch, pendingTicketRequest, token)) {
      scheduleReconnect(epoch)
    }
  } finally {
    if (ticketRequest === pendingTicketRequest) {
      ticketRequest = null
    }
  }
}

/** 页面切回前台：连接已断则立即重连（快速恢复，重置退避计数） */
function onVisibilityChange() {
  if (document.visibilityState === 'visible') {
    if ((!ws || ws.readyState === WebSocket.CLOSED) && !ticketRequest) {
      reconnectAttempts = 0
      connect()
    }
  }
}

if (typeof document !== 'undefined') {
  document.addEventListener('visibilitychange', onVisibilityChange)
}

/**
 * 订阅实时事件（可重复调用，返回取消订阅函数）
 *
 * 事件结构（type 区分）：
 * - CONNECTED   { type, online, time }
 * - TASK_STATUS { type, taskId, projectId, srcTable, status, migratedRows?, totalRows?, lastError?, time }
 * - TASK_PROGRESS { type, taskId, projectId, migratedRows, totalRows, progress?, time }
 *
 * status 取值：1=待执行 2=运行中 3=已完成 4=失败 5=已暂停 6=已取消 7=排队中 8=取消中
 */
export function subscribeRealtime(handler, onDelayed) {
  listeners.add(handler)
  if (typeof onDelayed === 'function') connectionListeners.add(onDelayed)
  manualClosed = false
  connect()
  return () => {
    listeners.delete(handler)
    connectionListeners.delete(onDelayed)
  }
}

/** 主动关闭通道（登出时调用） */
export function closeRealtime() {
  manualClosed = true
  connectionEpoch++
  reconnectAttempts = 0
  setDelayed(false)
  clearTimeout(reconnectTimer)
  reconnectTimer = null
  // Axios 请求无法可靠取消；清空引用并提升代次，晚到票据响应只能被安全丢弃。
  ticketRequest = null
  stopHeartbeat()
  if (ws) {
    const socket = ws
    ws = null
    try {
      socket.close()
    } catch (e) {
      // 忽略关闭异常
    }
  }
}

// request.js 不能静态导入本模块（会形成 request -> realtime -> auth -> request 循环）。
// 统一 401 通过该事件同步关闭现有连接；本模块为应用级单例，监听器与其生命周期一致。
window.addEventListener(REALTIME_CLOSE_EVENT, closeRealtime)

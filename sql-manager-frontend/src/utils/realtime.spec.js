import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { closeRealtime, subscribeRealtime } from '@/utils/realtime'

const { getWsTicket } = vi.hoisted(() => ({ getWsTicket: vi.fn() }))
vi.mock('@/api/auth', () => ({ getWsTicket }))

class FakeSocket {
  static OPEN = 1
  static CONNECTING = 0
  static CLOSING = 2
  static CLOSED = 3
  static instances = []

  constructor(url) {
    this.url = url
    this.readyState = FakeSocket.CONNECTING
    this.sent = []
    this.onopen = null
    this.onmessage = null
    this.onclose = null
    this.onerror = null
    FakeSocket.instances.push(this)
  }

  send(payload) {
    this.sent.push(payload)
  }

  close() {
    this.readyState = FakeSocket.CLOSED
  }
}

async function connectWithToken(ticket = 'tk-1') {
  localStorage.setItem('token', 'jwt-token')
  getWsTicket.mockResolvedValue({ ticket })
  const handler = vi.fn()
  const unsubscribe = subscribeRealtime(handler)
  await vi.waitFor(() => expect(FakeSocket.instances).toHaveLength(1))
  return { handler, socket: FakeSocket.instances[0], unsubscribe }
}

describe('realtime 通道', () => {
  beforeEach(() => {
    FakeSocket.instances = []
    getWsTicket.mockReset()
    globalThis.WebSocket = FakeSocket
    localStorage.clear()
    closeRealtime()
  })

  afterEach(() => {
    closeRealtime()
    localStorage.clear()
  })

  it('连续失败才提示重连，恢复连接和主动退出均清除提示', async () => {
    vi.useFakeTimers()
    const state = vi.fn()
    localStorage.setItem('token', 'session-test')
    getWsTicket.mockRejectedValueOnce(new Error('offline')).mockRejectedValueOnce(new Error('offline'))
      .mockResolvedValue({ ticket: 'once' })
    const unsubscribe = subscribeRealtime(vi.fn(), state)
    try {
      await vi.advanceTimersByTimeAsync(1)
      expect(state).not.toHaveBeenCalledWith(true)
      await vi.advanceTimersByTimeAsync(2000)
      expect(state).toHaveBeenLastCalledWith(true)
      await vi.advanceTimersByTimeAsync(4000)
      const socket = FakeSocket.instances[0]
      socket.readyState = FakeSocket.OPEN
      socket.onopen()
      expect(state).toHaveBeenLastCalledWith(false)
      socket.onclose()
      getWsTicket.mockRejectedValueOnce(new Error('offline'))
      await vi.advanceTimersByTimeAsync(2000)
      expect(state).toHaveBeenLastCalledWith(true)
      closeRealtime()
      expect(state).toHaveBeenLastCalledWith(false)
    } finally {
      unsubscribe()
      vi.useRealTimers()
    }
  })

  it('未登录时不申请票据也不建立连接', async () => {
    const handler = vi.fn()
    const unsubscribe = subscribeRealtime(handler)

    await Promise.resolve()

    expect(getWsTicket).not.toHaveBeenCalled()
    expect(FakeSocket.instances).toHaveLength(0)
    unsubscribe()
  })

  it('使用一次性票据建连并分发事件', async () => {
    const { handler, socket, unsubscribe } = await connectWithToken('tk 1')

    expect(socket.url).toContain('/sql-manager/api/ws?ticket=tk%201')
    socket.onmessage({ data: JSON.stringify({ type: 'TASK_STATUS', taskId: 5 }) })

    expect(handler).toHaveBeenCalledWith(
      expect.objectContaining({ type: 'TASK_STATUS', taskId: 5 }))
    unsubscribe()
  })

  it('忽略 PONG、非 JSON 与缺少 type 的载荷', async () => {
    const { handler, socket, unsubscribe } = await connectWithToken()

    socket.onmessage({ data: 'PONG' })
    socket.onmessage({ data: '{not-json' })
    socket.onmessage({ data: JSON.stringify({ taskId: 9 }) })

    expect(handler).not.toHaveBeenCalled()
    unsubscribe()
  })

  it('单个订阅者抛错不影响其他订阅者', async () => {
    localStorage.setItem('token', 'jwt-token')
    getWsTicket.mockResolvedValue({ ticket: 'tk-2' })
    const broken = vi.fn(() => {
      throw new Error('subscriber boom')
    })
    const healthy = vi.fn()
    subscribeRealtime(broken)
    const unsubscribe = subscribeRealtime(healthy)

    await vi.waitFor(() => expect(FakeSocket.instances).toHaveLength(1))
    FakeSocket.instances[0].onmessage({ data: JSON.stringify({ type: 'TASK_STATUS' }) })

    expect(broken).toHaveBeenCalled()
    expect(healthy).toHaveBeenCalled()
    unsubscribe()
  })

  it('主动关闭后不再分发旧连接事件', async () => {
    const { handler, socket, unsubscribe } = await connectWithToken()

    closeRealtime()
    socket.onmessage({ data: JSON.stringify({ type: 'TASK_STATUS' }) })

    expect(handler).not.toHaveBeenCalled()
    unsubscribe()
  })
})

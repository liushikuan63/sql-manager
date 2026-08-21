/**
 * 通用轮询 composable（usePolling）
 *
 * 解决的问题（企业级轮询三要素）：
 * 1. 【防重入】轮询函数可能耗时超过间隔（如网络慢、单次请求 30s 超时），
 *    若不加 in-flight 标志，慢请求会与下一轮重叠执行，造成请求堆积；
 * 2. 【节奏自适应】活跃期高频轮询（如任务运行中 5s）、空闲期低频（30s），
 *    降低服务端空转负载；仅在节奏变化时重建定时器，避免频繁 clearInterval；
 * 3. 【生命周期安全】页面卸载时清除定时器（防内存泄漏）；
 *    页面不可见（切后台标签页）时暂停轮询、恢复可见时立即补一次，
 *    避免后台空转与浏览器节流叠加导致的无效请求。
 *
 * 用法示例：
 * ```js
 * const { startPolling, stopPolling } = usePolling(
 *   async () => { await loadData() },   // 轮询执行体
 *   { interval: 5000, immediate: true } // 间隔与是否立即执行
 * )
 * ```
 */
import { ref, onMounted, onUnmounted } from 'vue'

/**
 * 创建轮询控制器
 * @param {Function} pollFn 轮询执行体（async 函数），返回值被忽略
 * @param {Object} [options] 配置项
 *   @param {number}  [options.interval=5000]   轮询间隔（毫秒）
 *   @param {boolean} [options.immediate=true]  启动后是否立即执行一次
 *   @param {boolean} [options.autoStart=true]  是否在组件挂载时自动启动（false 时由调用方手动 startPolling）
 *   @param {boolean} [options.pauseOnHidden=true] 页面不可见时是否暂停
 * @returns {{ startPolling: Function, stopPolling: Function, setIntervalMs: Function, isPolling: import('vue').Ref<boolean> }}
 */
export function usePolling(pollFn, options = {}) {
  const {
    interval = 5000,
    immediate = true,
    autoStart = true,
    pauseOnHidden = true
  } = options

  /** 定时器句柄（非响应式，避免无意义的重渲染） */
  let timer = null
  /** 当前实际轮询间隔，供节奏调整比较使用 */
  let currentInterval = interval
  /** 是否正在执行轮询体（防重入标志，避免慢请求与下一轮重叠） */
  let inFlight = false
  /** 是否正在轮询（响应式，供组件展示状态） */
  const isPolling = ref(false)

  /**
   * 单轮轮询执行：
   * - inFlight 防重入：上一轮未结束时直接跳过本轮（下一轮自然补上）；
   * - 执行结束后不再启动新定时器（setInterval 已保证周期性触发）。
   */
  async function tick() {
    if (inFlight) return
    inFlight = true
    try {
      await pollFn()
    } catch (err) {
      // 轮询失败静默处理（错误提示由 request.js 按需弹出，避免重复提示刷屏）
    } finally {
      inFlight = false
    }
  }

  /** 页面可见性变化处理：不可见时暂停，恢复可见时立即补一轮 */
  function onVisibilityChange() {
    if (document.hidden) {
      stopPolling()
    } else {
      startPolling()
    }
  }

  /**
   * 启动轮询（幂等：已启动时不会重复创建定时器）
   * - immediate=true 时先执行一轮再启动定时器（首次无需等待 interval）
   */
  function startPolling() {
    if (timer || isPolling.value) return
    isPolling.value = true
    if (immediate) {
      tick()
    }
    timer = setInterval(tick, currentInterval)
  }

  /**
   * 停止轮询（幂等）：清除定时器并复位状态
   * 组件 onUnmounted 时必须调用，防止页面销毁后定时器继续持有组件引用造成内存泄漏
   */
  function stopPolling() {
    if (timer) {
      clearInterval(timer)
      timer = null
    }
    isPolling.value = false
  }

  /**
   * 调整轮询节奏：
   * 仅在新间隔与当前间隔不同时重建定时器（保持运行状态不变），
   * 避免每次轮询结束都 clearInterval/setInterval 的无谓开销
   * @param {number} newInterval 新的轮询间隔（毫秒）
   */
  function setIntervalMs(newInterval) {
    if (newInterval === currentInterval) return
    currentInterval = newInterval
    if (timer) {
      clearInterval(timer)
      timer = setInterval(tick, currentInterval)
    }
  }

  // 生命周期：挂载时自动启动（autoStart=false 时由调用方在数据就绪后手动启动）；
  // 卸载时清理定时器与可见性监听
  onMounted(() => {
    if (pauseOnHidden) {
      document.addEventListener('visibilitychange', onVisibilityChange)
    }
    if (autoStart) {
      startPolling()
    }
  })

  onUnmounted(() => {
    stopPolling()
    if (pauseOnHidden) {
      document.removeEventListener('visibilitychange', onVisibilityChange)
    }
  })

  return {
    /** 启动轮询（幂等） */
    startPolling,
    /** 停止轮询（幂等） */
    stopPolling,
    /** 调整轮询间隔（毫秒），节奏不变时无开销 */
    setIntervalMs,
    /** 是否正在轮询 */
    isPolling
  }
}
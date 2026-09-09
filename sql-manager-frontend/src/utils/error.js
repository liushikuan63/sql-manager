/**
 * 错误信息提取工具
 *
 * 设计意图：
 * 后端错误可能出现在三种形态中，统一从此函数提取用户可读信息：
 * 1. HTTP 层错误（Axios error.response.data.message，如后端直接抛出的 500 响应体）
 * 2. 业务层错误（request.js 拦截器 reject 的 Error，message 为后端 message 或通用文案）
 * 3. 其他未知错误（原生 Error / 字符串）
 *
 * 注意：request.js 拦截器已对绝大多数错误弹出 ElMessage 提示，
 * 页面内再次提示前应先判断是否需要补充上下文（如「连接失败」附带回显参数），
 * 避免双重弹窗刷屏。
 */

import { translate } from '@/i18n'

/**
 * 从任意错误对象中提取用户可读的错误信息
 * @param {*} err 捕获到的错误（Error / AxiosError / 字符串 / 未知）
 * @param {string} fallback 提取失败时的兜底文案，默认「操作失败」
 * @returns {string} 用户可读的错误信息
 */
export function getErrorMessage(err, fallback = translate('common.operationFailed')) {
  if (!err) return fallback
  // 优先级：HTTP 响应体中的后端 message → Error.message → 字符串本身
  const backendMsg = err.response?.data?.message
  if (backendMsg) return backendMsg
  if (typeof err === 'string') return err
  if (err.message) return err.message
  return fallback
}

/**
 * 判断错误是否为用户主动取消（ElMessageBox 取消 reject 的值为 'cancel'）
 * 用于 catch 分支区分「用户取消」与「真实错误」，取消时不弹任何提示
 * @param {*} err 捕获到的错误
 * @returns {boolean} 是否为用户主动取消
 */
export function isCancelError(err) {
  return err === 'cancel' || err === 'close'
}

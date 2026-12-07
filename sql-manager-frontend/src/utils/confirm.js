/**
 * 危险操作二次确认工具
 *
 * 设计意图：
 * 删除/取消/覆盖等不可逆操作在 6+ 个页面重复出现「ElMessageBox.confirm +
 * catch 'cancel' 判断」的样板代码，抽为统一函数后：
 * - 保证确认弹窗样式一致（warning 图标 + 统一的按钮文案「确定/取消」）；
 * - 返回布尔值（true=用户确认，false=用户取消），调用方用 if 短路即可，
 *   无需再写 catch 区分「取消」与「真实错误」。
 */
import { ElMessageBox } from 'element-plus'
import { translate } from '@/i18n'

/**
 * 弹出危险操作二次确认框
 * @param {string} message 确认文案（说明操作对象与后果，如「确认删除数据源「xxx」？」）
 * @param {Object} [options] 可选配置：
 *   @param {string} [options.title='操作确认'] 弹窗标题
 *   @param {string} [options.confirmText='确定'] 确认按钮文案
 *   @param {string} [options.cancelText='取消'] 取消按钮文案
 *   @param {string} [options.type='warning'] 弹窗类型（warning=危险警告）
 * @returns {Promise<boolean>} true=用户点击确认；false=用户取消/关闭（不抛异常）
 */
export async function confirmDanger(message, options = {}) {
  const {
    title = translate('task.actionTitle'),
    confirmText = translate('common.confirm'),
    cancelText = translate('common.cancel'),
    type = 'warning'
  } = options
  try {
    await ElMessageBox.confirm(message, title, {
      type,
      confirmButtonText: confirmText,
      cancelButtonText: cancelText
    })
    return true
  } catch (err) {
    // 用户点击取消或关闭弹窗：返回 false，由调用方决定是否继续
    return false
  }
}

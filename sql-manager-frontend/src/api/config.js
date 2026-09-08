/**
 * 系统配置管理 API
 * 对应后端接口：/api/configs
 */
import request from '@/utils/request'

/** 获取所有系统配置项 */
export function getConfigList({ silent = false } = {}) {
  return request({
    url: '/configs',
    method: 'get',
    silent
  })
}

/**
 * 更新系统配置
 * @param {string} configKey 配置键
 * @param {string} configValue 配置值
 */
export function updateConfig(configKey, configValue) {
  return request({
    url: `/configs/${configKey}`,
    method: 'put',
    data: { configValue }
  })
}

/** 批量更新系统配置 */
export function batchUpdateConfigs(configs) {
  return request({
    url: '/configs/batch',
    method: 'put',
    data: configs
  })
}

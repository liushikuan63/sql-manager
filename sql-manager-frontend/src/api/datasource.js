/**
 * 数据源管理 API
 * 对应后端接口：/api/sources
 */
import request from '@/utils/request'

/**
 * 分页查询数据源列表
 * @param {Object} params - { name, dbType, page, size }
 */
export function getSourceList(params, { silent = false } = {}) {
  return request({
    url: '/sources',
    method: 'get',
    params,
    silent
  })
}

/**
 * 获取单个数据源详情
 * @param {number} id 数据源 ID
 */
export function getSourceDetail(id, { silent = false } = {}) {
  return request({
    url: `/sources/${id}`,
    method: 'get',
    silent
  })
}

/**
 * 新增数据源
 * @param {Object} data 数据源信息
 */
export function createSource(data) {
  return request({
    url: '/sources',
    method: 'post',
    data
  })
}

/**
 * 更新数据源
 * @param {number} id 数据源 ID
 * @param {Object} data 数据源信息
 */
export function updateSource(id, data) {
  return request({
    url: `/sources/${id}`,
    method: 'put',
    data
  })
}

/**
 * 删除数据源（逻辑删除）
 * @param {number} id 数据源 ID
 */
export function deleteSource(id) {
  return request({
    url: `/sources/${id}`,
    method: 'delete'
  })
}

/**
 * 测试数据源连接（提交完整连接信息，用于新增/编辑对话框）
 * @param {Object} data 连接信息（host, port, dbName, username, password, dbType）
 * @returns {Promise<boolean>} 连接是否成功
 */
export function testConnection(data) {
  return request({
    url: '/sources/test',
    method: 'post',
    data
  })
}

/**
 * 根据已保存的数据源 ID 测试连接（后端从 DB 读取真实密码）
 * 用于数据源管理列表中已保存数据源的“测试连接”操作
 * @param {number} id 数据源 ID
 */
export function testConnectionById(id) {
  return request({
    url: `/sources/${id}/test`,
    method: 'post'
  })
}

/**
 * 复制数据源（后端读取真实密码，自动生成不重复名称）
 * @param {number} id 数据源 ID
 */
export function copySource(id) {
  return request({
    url: `/sources/${id}/copy`,
    method: 'post'
  })
}

// 仅允许调用方管理元数据请求的取消和错误提示，不能覆盖路径、方法或查询参数。
function metadataOptions(options) {
  const config = {}
  if (options?.signal) config.signal = options.signal
  if (options?.silent === true) config.silent = true
  return config
}

/**
 * 获取指定数据源下 Schema 列表
 * @param {number} sourceId 数据源 ID
 * @returns {Promise<string[]>} Schema 名称列表
 */
export function getSourceSchemas(sourceId, options) {
  return request({
    url: `/sources/${sourceId}/schemas`,
    method: 'get',
    ...metadataOptions(options)
  })
}

/**
 * 获取指定数据源下的所有表清单
 * @param {number} sourceId 数据源 ID
 * @param {string} [schema] 可选，按 Schema 过滤
 * @returns {Promise<Array>} 表名列表
 */
export function getSourceTables(sourceId, schema, options) {
  return request({
    url: `/sources/${sourceId}/tables`,
    method: 'get',
    params: schema ? { schema } : {},
    ...metadataOptions(options)
  })
}

export function getSourceColumns(sourceId, schema, table, options) {
  return request({
    url: `/sources/${sourceId}/columns`,
    method: 'get',
    params: { schema, table },
    ...metadataOptions(options)
  })
}

/**
 * 获取指定表的时间类型字段列表（v3.23：按时间迁移配置的下拉候选）
 * @param {number} sourceId 数据源 ID
 * @param {string} schema Schema 名称
 * @param {string} table 表名
 * @returns {Promise<string[]>} 时间类型字段名列表（失败降级为空数组，前端可手输）
 */
export function getSourceTimeFields(sourceId, schema, table) {
  return request({
    url: `/sources/${sourceId}/time-fields`,
    method: 'get',
    params: { schema, table }
  })
}

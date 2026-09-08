/**
 * 类型映射规则管理 API
 * 对应后端接口：/api/type-mappings
 */
import request from '@/utils/request'

/** 分页查询映射规则列表 */
export function getTypeMappingList(params, { silent = false } = {}) {
  return request({
    url: '/type-mappings',
    method: 'get',
    params,
    silent
  })
}

/** 新增自定义映射规则 */
export function createTypeMapping(data) {
  return request({
    url: '/type-mappings',
    method: 'post',
    data
  })
}

/** 更新映射规则 */
export function updateTypeMapping(id, data) {
  return request({
    url: `/type-mappings/${id}`,
    method: 'put',
    data
  })
}

/** 删除映射规则（仅自定义规则可删） */
export function deleteTypeMapping(id) {
  return request({
    url: `/type-mappings/${id}`,
    method: 'delete'
  })
}

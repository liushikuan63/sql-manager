/**
 * JDBC 驱动管理 API
 * 对应后端 /drivers 接口。
 */
import request from '@/utils/request'

/** 查询全部 JDBC 产品的驱动状态 */
export function listDrivers({ silent = false } = {}) {
  return request({
    url: '/drivers',
    method: 'get',
    silent
  })
}

/** 导入或替换某产品的驱动 JAR */
export function importDriver(dbType, file, driverClass = '', urlTemplate = '') {
  const data = new FormData()
  data.append('file', file)
  if (driverClass) data.append('driverClass', driverClass)
  if (urlTemplate) data.append('urlTemplate', urlTemplate)
  return request({
    url: `/drivers/${encodeURIComponent(dbType)}/import`,
    method: 'post',
    data,
    headers: { 'Content-Type': 'multipart/form-data' }
  })
}

/** 移除某产品已导入的驱动 */
export function removeDriver(dbType) {
  return request({
    url: `/drivers/${encodeURIComponent(dbType)}`,
    method: 'delete'
  })
}

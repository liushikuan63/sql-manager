/**
 * 迁移项目管理 API
 * 对应后端接口：/api/projects
 */
import request from '@/utils/request'

/** 分页查询项目列表 */
export function getProjectList(params) {
  return request({
    url: '/projects',
    method: 'get',
    params
  })
}

/** 获取项目详情 */
export function getProjectDetail(id) {
  return request({
    url: `/projects/${id}`,
    method: 'get'
  })
}

/** 预览目标 DDL */
export function previewDDL(data) {
  return request({
    url: '/projects/preview-ddl',
    method: 'post',
    data
  })
}

/** 创建迁移项目 */
export function createProject(data) {
  return request({
    url: '/projects',
    method: 'post',
    data
  })
}

/** 删除迁移项目 */
export function deleteProject(id) {
  return request({
    url: `/projects/${id}`,
    method: 'delete'
  })
}

/** 批量创建任务（为项目中的每张表生成任务） */
export function batchCreateTasks(projectId, taskList) {
  return request({
    url: `/projects/${projectId}/tasks`,
    method: 'post',
    data: taskList
  })
}

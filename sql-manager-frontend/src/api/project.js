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

/** 修改迁移项目（名称/备注/建表策略/冲突策略） */
export function updateProject(id, data) {
  return request({
    url: `/projects/${id}`,
    method: 'put',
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

/** 补齐缺失任务（v3.24：按源库表全集比对已存在任务，为缺失表自动创建） */
export function fillMissingTasks(projectId) {
  return request({
    url: `/projects/${projectId}/fill-tasks`,
    method: 'post'
  })
}

/** 批量修复时间列（v3.24：逐表校验 timeField 是否真实存在，自动纠正为真实时间列） */
export function fixTimeFields(projectId) {
  return request({
    url: `/projects/${projectId}/fix-time-fields`,
    method: 'post'
  })
}

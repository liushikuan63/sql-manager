/**
 * SQL 工作台 & Schema 治理 API (P4)
 */
import request from '@/utils/request'

export function executeWorkbenchSql(data) {
  return request({
    url: '/workbench/execute',
    method: 'post',
    data
  })
}

export function exportWorkbenchSql(data) {
  return request({
    url: '/workbench/export',
    method: 'post',
    data
  })
}

export function listWorkbenchHistory(params) {
  return request({
    url: '/workbench/history',
    method: 'get',
    params
  })
}

export function listWorkbenchSnippets(params) {
  return request({
    url: '/workbench/snippets',
    method: 'get',
    params
  })
}

export function saveWorkbenchSnippet(data) {
  return request({
    url: '/workbench/snippets',
    method: 'post',
    data
  })
}

export function deleteWorkbenchSnippet(id) {
  return request({
    url: `/workbench/snippets/${id}`,
    method: 'delete'
  })
}

export function convertWorkbenchSqlToEtlDraft(data) {
  return request({
    url: '/workbench/to-etl-draft',
    method: 'post',
    data
  })
}

export function runSchemaDiff(data) {
  return request({
    url: '/schema/diff',
    method: 'post',
    data
  })
}

export function getSchemaDictionary(params) {
  return request({
    url: '/schema/dictionary',
    method: 'get',
    params
  })
}

export function getSchemaErGraph(params) {
  return request({
    url: '/schema/er-graph',
    method: 'get',
    params
  })
}

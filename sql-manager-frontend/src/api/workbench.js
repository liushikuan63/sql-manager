/**
 * SQL 工作台 & Schema 治理 API (P4)
 */
import request from '@/utils/request'

export function executeWorkbenchSql(data) {
  return request({
    url: '/workbench/execute',
    silent: true,
    method: 'post',
    data
  })
}

export function exportWorkbenchSql(data) {
  return request({
    url: '/workbench/export',
    silent: true,
    method: 'post',
    data
  })
}

export function listWorkbenchHistory(params) {
  return request({
    url: '/workbench/history',
    silent: true,
    method: 'get',
    params
  })
}

export function listWorkbenchSnippets(params) {
  return request({
    url: '/workbench/snippets',
    silent: true,
    method: 'get',
    params
  })
}

export function saveWorkbenchSnippet(data) {
  return request({
    url: '/workbench/snippets',
    silent: true,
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
    silent: true,
    method: 'post',
    data
  })
}

export function explainWorkbenchSql(data) {
  return request({
    url: '/workbench/explain',
    silent: true,
    method: 'post',
    data
  })
}

export function dryRunSchemaDdl(data) {
  return request({
    url: '/schema/ddl/dry-run',
    method: 'post',
    data
  })
}

export function applySchemaDdl(data) {
  return request({
    url: '/schema/ddl/apply',
    method: 'post',
    data
  })
}

export function listSchemaBaselines(params) {
  return request({
    url: '/schema/baselines',
    method: 'get',
    params
  })
}

export function runSchemaDiff(data) {
  return request({
    url: '/schema/diff',
    method: 'post',
    data
  })
}

export function getSchemaDictionary(params, { silent = false } = {}) {
  return request({
    silent,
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

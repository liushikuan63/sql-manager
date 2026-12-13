// @vitest-environment node
import { describe, expect, it } from 'vitest'
import zhCN from '../../i18n/locales/zh-CN.js'
import enUS from '../../i18n/locales/en-US.js'

describe.each([
  ['zh-CN', zhCN.jobs, {
    fileSource: '文件',
    outputSafety: ['NDJSON', '可信根', '路径', '文件名', '覆盖', '权限', '成功运行', '已确认'],
    frozenDownload: ['该次运行的已确认产物', '不随当前草稿改变'],
    pageBudgets: ['同源', '页数', '总正文', '总行数', '总时限'],
    httpRestrictions: ['不允许重定向、代理或动态认证', '浏览器不访问来源 URL', '不做 DNS 查询'],
    retryBoundaries: ['每页', '429', '503', '原有运行总时限', '0 次表示不重试', '收到 200 后读取或解析正文失败时不会重新请求该页']
  }],
  ['en-US', enUS.jobs, {
    fileSource: 'file',
    outputSafety: ['NDJSON', 'trusted root', 'paths', 'filenames', 'overwrite', 'Authorized users', 'successful runs', 'confirmed artifacts'],
    frozenDownload: ['that run’s confirmed format', 'current draft'],
    pageBudgets: ['Same-origin', 'page', 'body-byte', 'row', 'deadline'],
    httpRestrictions: ['Redirects, proxies and dynamic authentication are not allowed', 'browser neither visits the source URL nor performs DNS checks'],
    retryBoundaries: ['only HTTP 429 and 503', 'each page', 'original run timeout', '0 makes no retry attempts', '200 response body is never requested again']
  }]
])('%s file-output guidance', (_locale, jobs, copy) => {
  it('describes the three source choices and three export formats', () => {
    for (const hint of [jobs.scope, jobs.chain.hint, jobs.fileOutput.hint]) {
      expect(hint).toContain('JDBC')
      expect(hint).toContain(copy.fileSource)
      expect(hint).toContain('HTTP')
      expect(hint).toContain('CSV')
      expect(hint).toContain('JSON_ARRAY')
      expect(hint).toContain('NDJSON')
    }
    for (const detail of ['MySQL', 'PostgreSQL', 'CSV', 'JSON_ARRAY', 'NDJSON', 'UNION_ALL']) {
      expect(jobs.scopeLimits).toContain(detail)
    }
  })

  it('explains the trusted output root and confirmed-artifact download requirement', () => {
    for (const detail of copy.outputSafety) {
      expect(jobs.fileOutput.hint.toLowerCase()).toContain(detail.toLowerCase())
    }
    expect(jobs.fileOutput.maxRows).toContain('1–100000')
    expect(jobs.fileOutput.timeoutSeconds).toContain('1–600')
    expect(jobs.fileOutput.maxValueBytes).toContain('1024–1048576')
    expect(jobs.fileOutput.maxBytes).toContain('8–64 MiB')
    expect(jobs.fileOutput.download).toContain('{format}')
  })

  it('binds download guidance to the confirmed run format', () => {
    for (const detail of copy.frozenDownload) {
      expect(jobs.fileOutput.previewHint).toContain(detail)
    }
  })

  it('describes bounded Link pagination in the dedicated HTTP guidance', () => {
    for (const detail of ['Link rel=next', 'GET', '200', 'DNS', 'pinned IP', 'origin allowlist']) {
      expect(jobs.http.hint).toContain(detail)
    }
    for (const detail of [...copy.pageBudgets, ...copy.httpRestrictions]) {
      expect(jobs.http.hint).toContain(detail)
    }
    expect(jobs.http.maxPages).toContain('1–100')
    expect(jobs.http.maxBytes).toContain('1–67108864')
  })

  it('explains bounded status retries without replaying a successful response body', () => {
    for (const detail of copy.retryBoundaries) {
      expect(jobs.http.retryHint).toContain(detail)
    }
    expect(jobs.http.maxRetries).toContain('0–3')
  })
})

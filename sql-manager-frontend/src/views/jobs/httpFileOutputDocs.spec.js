// @vitest-environment node
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'

const read = path => readFileSync(resolve(process.cwd(), '..', path), 'utf8')
const readme = read('README.md')
const deployment = read('docs/wiki/安装与运行.md')
const home = read('docs/wiki/Home.md')
const quality = read('docs/wiki/开发测试与发布.md')

describe('restricted file-output documentation contract', () => {
  it('describes JDBC read-only output, value transforms and trusted storage in the README', () => {
    const row = readme.split(/\r?\n/).find(line => line.startsWith('| ETL 一期 |'))
    expect(row).toContain('JDBC/FILE/HTTP')
    expect(row).toContain('MAP / FILTER / TYPE_CAST / NULL_POLICY / STRING / NUMBER')
    expect(row).toContain('CSV/JSON_ARRAY/NDJSON')
    expect(row).toContain('NDJSON 空结果为零字节')
    expect(row).toContain('操作员配置的可信根')
    expect(row).toContain('Linux/POSIX')
    expect(row).toContain('docs/wiki/ETL完整性对照.md')
  })

  it('documents baseline and value-transform versions for each source and output format', () => {
    const boundary = deployment.split(/\r?\n/).find(line => line.startsWith('- 协议 2 的受限文件输出'))
    expect(boundary).toMatch(/FILE_SOURCE.*HTTP_SOURCE.*JDBC_SOURCE/)
    expect(boundary).toContain('1–16 个 MAP / FILTER / TYPE_CAST / NULL_POLICY / STRING / NUMBER')
    expect(boundary).toMatch(/file-output-v1.*CSV.*file-output-v2.*JSON_ARRAY/)
    expect(boundary).toMatch(/http-file-output-v1.*CSV.*http-file-output-v2.*JSON_ARRAY/)
    expect(boundary).toMatch(/jdbc-file-output-v1.*CSV.*jdbc-file-output-v2.*JSON_ARRAY/)
    expect(boundary).toContain('实际含 STRING 或 NUMBER 的链')
    expect(boundary).toContain('各来源的 v3（CSV）或 v4（JSON_ARRAY）')
    expect(boundary).toContain('v3/v4 必须含值转换且拒绝高级算子')
    expect(boundary).toContain('v7（基础链）、v8（实际含 STRING/NUMBER）或 v9（实际含 TEXT/DATE/ASSERT）')
    expect(boundary).toContain('唯一只读源连接')
    expect(boundary).toContain('不创建临时产物')
    expect(boundary).toContain('拒绝分支、DAG、多汇')
    expect(boundary).toContain('客户端指定的任意路径、文件名或覆盖策略')
  })

  it('keeps the Wiki index and quality gates aligned with the expanded capabilities', () => {
    expect(home).toContain('受限 FILE UNION_ALL DAG')
    expect(home).toContain('JDBC/FILE/HTTP')
    expect(home).toContain('MAP / FILTER / TYPE_CAST / NULL_POLICY / STRING / NUMBER')
    expect(home).toContain('CSV/JSON_ARRAY/NDJSON')
    expect(home).toContain('ETL完整性对照.md')

    const fileOutputGate = quality.split(/\r?\n/).find(line => line.startsWith('- 协议 2 受限文件输出'))
    for (const capability of [
      'file-output-v1', 'file-output-v2',
      'http-file-output-v1', 'http-file-output-v2',
      'jdbc-file-output-v1', 'jdbc-file-output-v2'
    ]) {
      expect(fileOutputGate).toContain('`' + capability + '`')
    }
    expect(fileOutputGate).toContain('含 STRING/NUMBER 时使用对应来源 v3/v4')
    expect(fileOutputGate).toContain('NDJSON 基础链、值转换和高级算子分别使用各来源 v7/v8/v9')
    expect(fileOutputGate).toContain('零字节/零行一致性')
    expect(fileOutputGate).toContain('schema 漂移拒绝')
    expect(fileOutputGate).toContain('预检失败时不创建产物')
    expect(fileOutputGate).toContain('旧版本注入新算子、降级、篡改、无算子伪造新版应拒绝')
    expect(quality).toContain('原生文件发布')
    expect(quality).toContain('模拟 API 页面不证明')
  })

  it('retains bounded pagination, authenticated START and native publication failure handling', () => {
    for (const boundary of [
      'Link rel=next',
      'maxPages',
      'Linux/POSIX',
      '原生 `fileKey`',
      '失败关闭',
      'UNKNOWN',
      'reservation',
      'JDBC 文件输出的 `START`',
      '`sealedConnections`',
      '`output` 携带产物 bootstrap',
      '源读取或资源清理失败时不得发布产物',
      '真实授权下载',
      '实际部署主机的挂载与权限配置'
    ]) {
      expect(deployment).toContain(boundary)
    }
    expect(deployment).toContain('只有源资源成功关闭后才可进入文件提交与发布边界')
    expect(quality).toContain('`START.sealedConnections`')
    expect(quality).toContain('`START.output`')
    expect(quality).toContain('资源清理失败时不会发布产物')
    expect(quality).toContain('真实前端交互、真实后端 API/JDBC 和最终包验证分别留证')
  })

  it('labels retained totals from the earlier worker test run as historical evidence', () => {
    const documents = [
      ['README.md', readme],
      ['docs/wiki/Home.md', home],
      ['docs/wiki/安装与运行.md', deployment],
      ['docs/wiki/开发测试与发布.md', quality]
    ]
    for (const [path, text] of documents) {
      for (const line of text.split(/\r?\n/)) {
        if (/\b(?:1,?878|1,?879)\b/.test(line)) {
          expect(line, path + ' retains an earlier worker total').toMatch(/历史(?:验收|自动化|测试|记录|批次)|此前|先前|旧轮次/)
        }
      }
    }
  })
})

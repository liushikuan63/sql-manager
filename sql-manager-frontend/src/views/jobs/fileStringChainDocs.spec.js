// @vitest-environment node
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'
import enUS from '@/i18n/locales/en-US'
import zhCN from '@/i18n/locales/zh-CN'

const read = path => readFileSync(resolve(process.cwd(), '..', path), 'utf8')
const deployment = read('docs/wiki/安装与运行.md')
const quality = read('docs/wiki/开发测试与发布.md')

describe('ETL value-transform documentation boundaries', () => {
  it.each(['README.md', 'docs/wiki/Home.md'])('links capability details from %s', path => {
    const text = read(path)
    expect(deployment).toContain('`file-chain-v1`')
    expect(deployment).toContain('`file-chain-v2`')
    expect(deployment).toContain('`file-chain-v3`')
    expect(deployment).toContain('`file-dag-v2`')
    expect(text).toContain('MAP / FILTER / TYPE_CAST / NULL_POLICY / STRING / NUMBER')
    expect(text).toContain('CSV/JSON_ARRAY/NDJSON')
    expect(text).toContain('受限 FILE UNION_ALL DAG')
    expect(text).toContain('Linux/POSIX')
    expect(text).toContain('ETL完整性对照.md')
  })

  it('keeps the three FILE-to-JDBC chain versions disjoint', () => {
    const lines = deployment.split(/\r?\n/)
    const basic = lines.find(line => line.startsWith('- 协议 2 的基础线性链：'))
    const string = lines.find(line => line.startsWith('- 协议 2 的 `file-chain-v2`：'))
    const number = lines.find(line => line.startsWith('- 协议 2 的 `file-chain-v3`：'))

    for (const capability of ['jdbc-chain-v1', 'file-chain-v1', 'http-chain-v1']) {
      expect(basic).toContain('`' + capability + '`')
    }
    expect(basic).toContain('v1 能力均拒绝 `STRING` 和 `NUMBER`')
    expect(string).toContain('且必须实际包含 `STRING`')
    expect(string).toContain('不得包含 `NUMBER`')
    expect(string).toContain('后端选择并冻结 capabilityVersion')
    for (const unsupportedOption of ['默认值', '脚本', 'expression', 'locale']) {
      expect(string).toContain(unsupportedOption)
    }
    expect(number).toContain('必须至少包含一个 `NUMBER`')
    expect(number).toContain('可与 `STRING`')
    expect(number).toContain('没有 NUMBER 的 STRING 线性链仍使用 `file-chain-v2`')
    expect(number).toContain('基础链仍使用 `file-chain-v1`')
  })

  it('documents basic and extended HTTP and JDBC chain versions', () => {
    const extended = deployment.split(/\r?\n/).find(line => line.startsWith('- HTTP/JDBC 线性值转换使用'))
    expect(extended).toContain('`http-chain-v2` / `jdbc-chain-v2`')
    expect(extended).toContain('必须实际含 STRING 或 NUMBER')
    expect(extended).toContain('旧 http-chain-v1/jdbc-chain-v1 保持原含义')
    expect(extended).toContain('三类源均可在合法字段配置下切换到 JDBC 或文件目标')

    const stringGate = quality.split(/\r?\n/).find(line => line.startsWith('- 协议 2 FILE 字符串线性链：'))
    expect(stringGate).toContain('HTTP/JDBC 源采用 http-chain-v2/jdbc-chain-v2')
    expect(stringGate).toContain('基础版本继续拒绝值转换，新版拒绝缺少值转换的图')
  })

  it('allows value transforms in file-output chains while retaining the DAG boundary', () => {
    const lines = deployment.split(/\r?\n/)
    const fileOutput = lines.find(line => line.startsWith('- 协议 2 的受限文件输出'))
    expect(fileOutput).toMatch(/FILE_SOURCE.*HTTP_SOURCE.*JDBC_SOURCE/)
    expect(fileOutput).toContain('MAP / FILTER / TYPE_CAST / NULL_POLICY / STRING / NUMBER')
    expect(fileOutput).toContain('实际含 STRING 或 NUMBER 的链')
    expect(fileOutput).toContain('v3（CSV）或 v4（JSON_ARRAY）')
    expect(fileOutput).toContain('v3/v4 必须含值转换且拒绝高级算子')
    expect(fileOutput).toContain('v7（基础链）、v8（实际含 STRING/NUMBER）或 v9（实际含 TEXT/DATE/ASSERT）')
    expect(fileOutput).toContain('拒绝分支、DAG、多汇')

    const dag = lines.find(line => line.startsWith('- 受限 DAG 支持'))
    expect(dag).toContain('使用 `STRING`（`TRIM` / `LOWER` / `UPPER`）时使用 `file-dag-v2`')
    expect(dag).toContain('DAG 不支持 `NUMBER`')
    expect(deployment).toContain('必须包含 `UNION_ALL`')
  })

  it('records NUMBER behavior and the expanded source/output regression matrix', () => {
    const numberGate = quality.split(/\r?\n/).find(line => line.startsWith('- 协议 2 FILE 数值线性链：'))
    expect(numberGate).toContain('`file-chain-v3` 必须实际包含 NUMBER')
    expect(numberGate).toContain('后端 capability 选择、发布快照与 worker 的双向 capability/NUMBER 绑定')
    for (const boundary of [
      '六种动作',
      '八种舍入模式',
      '设计器新建规则默认 `UNNECESSARY` 且可改选',
      '十进制文本操作数边界',
      'NULL 保留',
      'INT64 scale 0',
      '除零',
      '精度/溢出',
      '不可精确舍入失败'
    ]) {
      expect(numberGate).toContain(boundary)
    }
    expect(numberGate).toContain('HTTP/JDBC → JDBC 与三类源 → CSV/JSON_ARRAY')
    expect(numberGate).toContain('STRING-only、NUMBER-only、mixed 正反例')
    expect(numberGate).toContain('保留 FILE DAG 拒绝 NUMBER')
    expect(numberGate).toContain('真实库事务及 Linux/POSIX 文件读取仍须单独验收')
  })

  it('explains available operations and numeric defaults in both jobs locales', () => {
    for (const jobs of [zhCN.jobs, enUS.jobs]) {
      for (const detail of ['JDBC', 'HTTP', 'CSV', 'JSON_ARRAY', '1–16']) {
        expect(jobs.chain.hint).toContain(detail)
      }
      for (const action of ['TRIM', 'LOWER', 'UPPER']) {
        expect(jobs.chain.stringInvalid).toContain(action)
      }
      for (const detail of ['INT64', 'DECIMAL', 'NULL', 'UNNECESSARY']) {
        expect(jobs.chain.numberHint).toContain(detail)
      }
    }
    expect(zhCN.jobs.chain.stringHint).toContain('支持 JDBC、文件和 HTTP 来源，以及 JDBC 或文件目标')
    expect(enUS.jobs.chain.stringHint).toContain('JDBC, file and HTTP sources support JDBC or file targets')
    expect(zhCN.jobs.chain.numberHint).toContain('支持 JDBC、文件和 HTTP 来源，以及 JDBC 或文件目标')
    expect(enUS.jobs.chain.numberHint).toContain('JDBC, file and HTTP sources support JDBC or file targets')
    expect(zhCN.jobs.chain.numberHint).toContain('默认 UNNECESSARY 在需要舍入时失败')
    expect(enUS.jobs.chain.numberHint).toContain('default UNNECESSARY mode fails when rounding is needed')
    expect(zhCN.jobs.chain.numberHint).toContain('除数须非零')
    expect(enUS.jobs.chain.numberHint).toContain('Division requires a nonzero operand')
    expect(zhCN.jobs.chain.numberOperand).toContain('十进制常量文本')
    expect(enUS.jobs.chain.numberOperand).toContain('Decimal operand text')
  })

  it('requires rule invalidation, immutable history and separate native evidence for STRING', () => {
    expect(deployment).toContain('保留规则并阻断保存、预检和发布')
    const stringGate = quality.split(/\r?\n/).find(line => line.startsWith('- 协议 2 FILE 字符串线性链：'))
    expect(stringGate).toContain('双向 capability/STRING 绑定')
    expect(stringGate).toContain('上游改名/丢字段/类型转换/重排')
    expect(stringGate).toContain('只读历史')
    expect(stringGate).toContain('Linux/POSIX')
    expect(stringGate).toContain('组件或 H2 回归不替代')
  })
})

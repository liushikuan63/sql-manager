import zhCN from '../src/i18n/locales/zh-CN.js'
import enUS from '../src/i18n/locales/en-US.js'
import { readdirSync, readFileSync } from 'node:fs'
import path from 'node:path'

function flatten(value, prefix = '', output = new Set()) {
  for (const [key, child] of Object.entries(value)) {
    const path = prefix ? `${prefix}.${key}` : key
    if (child && typeof child === 'object' && !Array.isArray(child)) {
      flatten(child, path, output)
    } else {
      output.add(path)
    }
  }
  return output
}

const zhKeys = flatten(zhCN)
const enKeys = flatten(enUS)
const missingFromEnglish = [...zhKeys].filter((key) => !enKeys.has(key)).sort()
const missingFromChinese = [...enKeys].filter((key) => !zhKeys.has(key)).sort()

function sourceFiles(directory) {
  return readdirSync(directory, { withFileTypes: true }).flatMap((entry) => {
    const filePath = path.join(directory, entry.name)
    if (entry.isDirectory()) {
      return entry.name === 'locales' ? [] : sourceFiles(filePath)
    }
    return /\.(?:js|vue)$/.test(entry.name) ? [filePath] : []
  })
}

function staticMessageReferences() {
  const references = new Set([
    'task.failure.restartInterrupted',
    'task.failure.dataIncomplete',
    'task.failure.executionFailed',
    'task.failure.targetRowMismatch'
  ])
  const pattern = /\b(?:t|te|translate)\(\s*['"]([^'"]+)['"]/g
  const routeTitlePattern = /titleKey:\s*['"]([^'"]+)['"]/g

  for (const filePath of sourceFiles(path.resolve(process.cwd(), 'src'))) {
    const contents = readFileSync(filePath, 'utf8')
    for (const matcher of [pattern, routeTitlePattern]) {
      matcher.lastIndex = 0
      for (let match = matcher.exec(contents); match; match = matcher.exec(contents)) {
        references.add(match[1])
      }
    }
  }
  return [...references].sort()
}

const unknownReferences = staticMessageReferences()
  .filter((key) => !zhKeys.has(key))

if (missingFromEnglish.length || missingFromChinese.length || unknownReferences.length) {
  if (missingFromEnglish.length) console.error(`en-US 缺少词条: ${missingFromEnglish.join(', ')}`)
  if (missingFromChinese.length) console.error(`zh-CN 缺少词条: ${missingFromChinese.join(', ')}`)
  if (unknownReferences.length) console.error(`源码引用了不存在的词条: ${unknownReferences.join(', ')}`)
  process.exitCode = 1
} else {
  console.log(`i18n 词条一致且源码静态引用有效：${zhKeys.size} 个键`)
}

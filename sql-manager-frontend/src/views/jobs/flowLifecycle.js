import { isEtlExactNumber, stringifyEtlJson } from '@/utils/etlJson'

export const FLOW_DIFF_LIMIT = 200

/** Compare exact JSON values by property path. The UI caps output for large definitions. */
export function compareFlowDefinitions(before, after, limit = FLOW_DIFF_LIMIT) {
  const changes = []
  let truncated = false
  const scalar = value => value === null || typeof value !== 'object' || isEtlExactNumber(value)
  function compare(left, right, path) {
    if (truncated || stringifyEtlJson(left) === stringifyEtlJson(right)) return
    if (!scalar(left) && !scalar(right) && Array.isArray(left) === Array.isArray(right)) {
      const keys = new Set([...Object.keys(left), ...Object.keys(right)])
      for (const key of keys) {
        compare(Object.hasOwn(left, key) ? left[key] : undefined,
          Object.hasOwn(right, key) ? right[key] : undefined,
          `${path}/${key.replace(/~/g, '~0').replace(/\//g, '~1')}`)
        if (truncated) break
      }
    } else if (changes.length >= limit) {
      truncated = true
    } else {
      changes.push({ path: path || '/', before: stringifyEtlJson(left) ?? '∅', after: stringifyEtlJson(right) ?? '∅' })
    }
  }
  compare(before, after, '')
  return { changes, truncated }
}

export function downloadFlowDefinition(envelope, id) {
  const url = URL.createObjectURL(new Blob([stringifyEtlJson(envelope)], { type: 'application/json;charset=utf-8' }))
  const link = document.createElement('a')
  link.href = url
  link.download = `etl-flow-${id}.json`
  document.body.appendChild(link)
  try { link.click() } finally { link.remove(); setTimeout(() => URL.revokeObjectURL(url), 1000) }
}

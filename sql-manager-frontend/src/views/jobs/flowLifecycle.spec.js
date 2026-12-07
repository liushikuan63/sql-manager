import { describe, expect, it } from 'vitest'
import { parseEtlJson } from '@/utils/etlJson'
import { compareFlowDefinitions } from './flowLifecycle'

describe('flow definition comparison', () => {
  it('ignores object key order and preserves exact numbers, null and missing values', () => {
    const before = parseEtlJson('{"id":9223372036854775807,"a/b":{"~x":null},"z":false}')
    const after = parseEtlJson('{"z":false,"id":9223372036854775806,"a/b":{}}')
    expect(compareFlowDefinitions(before, after)).toEqual({ truncated: false, changes: [
      { path: '/id', before: '9223372036854775807', after: '9223372036854775806' },
      { path: '/a~1b/~0x', before: 'null', after: '∅' }
    ] })
    expect(compareFlowDefinitions({ a: 1, b: 2 }, { b: 2, a: 1 }).changes).toEqual([])
  })

  it('bounds output and reports additions, removed arrays and type changes', () => {
    expect(compareFlowDefinitions([1, 2], [1, 3, 4], 1)).toEqual({ truncated: true,
      changes: [{ path: '/1', before: '2', after: '3' }] })
    expect(compareFlowDefinitions({ a: [] }, { a: null }).changes).toEqual([{ path: '/a', before: '[]', after: 'null' }])
    expect(compareFlowDefinitions({ a: 1 }, { a: 2 }, 1).truncated).toBe(false)
  })

  it('compares own properties named like inherited JavaScript properties', () => {
    const named = JSON.parse('{"config":{"__proto__":{},"constructor":null,"toString":0}}')
    const added = compareFlowDefinitions({ config: {} }, named)
    expect(added.changes).toEqual([
      { path: '/config/__proto__', before: '∅', after: '{}' },
      { path: '/config/constructor', before: '∅', after: 'null' },
      { path: '/config/toString', before: '∅', after: '0' }
    ])
    expect(compareFlowDefinitions(named, { config: {} }).changes).toEqual(added.changes.map(change => ({
      path: change.path, before: change.after, after: change.before
    })))
  })
})

import { describe, expect, it } from 'vitest'
import { emptyFileDagConfig, maskStrategies, p5TransformKinds, validFileDagConfig } from './flowDefinition'

describe('P5 transform operators (MASK, EXPRESSION, JSON_EXTRACT, UNNEST)', () => {
  it('provides valid default configs for all P5 transform kinds', () => {
    expect(p5TransformKinds).toEqual(['MASK', 'EXPRESSION', 'JSON_EXTRACT', 'UNNEST'])
    expect(maskStrategies).toContain('PHONE')
    expect(maskStrategies).toContain('SHA256')
    for (const kind of p5TransformKinds) {
      const cfg = emptyFileDagConfig(kind)
      expect(cfg).toBeTruthy()
      expect(validFileDagConfig(kind, cfg)).toBe(true)
    }
  })

  it('rejects invalid P5 operator configs', () => {
    expect(validFileDagConfig('MASK', { fields: [{ field: 'p', strategy: 'UNKNOWN' }] })).toBe(false)
    expect(validFileDagConfig('EXPRESSION', { fields: [{ target: 'a', expression: '' }] })).toBe(false)
    expect(validFileDagConfig('JSON_EXTRACT', { sourceField: 'j', extractions: [{ path: 'bad', target: 'x' }] })).toBe(false)
    expect(validFileDagConfig('UNNEST', { sourceField: '', targetField: 'x' })).toBe(false)
  })
})

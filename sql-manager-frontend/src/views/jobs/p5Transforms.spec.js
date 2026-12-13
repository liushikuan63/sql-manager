import { describe, expect, it } from 'vitest'
import {
  availableChainStepKinds,
  emptyChainStep,
  emptyFileDagConfig,
  fileDagNodeKinds,
  maskStrategies,
  p5TransformKinds,
  validFileDagConfig
} from './flowDefinition'

describe('P5 transform operators (MASK, EXPRESSION, JSON_EXTRACT, UNNEST)', () => {
  it('provides valid default configs for all P5 transform kinds', () => {
    expect(p5TransformKinds).toEqual(['MASK', 'EXPRESSION', 'JSON_EXTRACT', 'UNNEST'])
    expect(maskStrategies).toContain('PHONE')
    expect(maskStrategies).toContain('SHA256')
    const jdbcChainKinds = availableChainStepKinds('JDBC_SOURCE', 'JDBC_SINK')
    for (const kind of p5TransformKinds) {
      expect(jdbcChainKinds).not.toContain(kind)
      expect(fileDagNodeKinds).toContain(kind)
      const step = emptyChainStep(kind)
      expect(step.kind).toBe(kind)
      const cfg = emptyFileDagConfig(kind)
      expect(cfg).toBeTruthy()
      expect(validFileDagConfig(kind, cfg)).toBe(true)
    }
  })

  it('matches backend/worker contract keys (rules, targetField) and rejects invalid P5 operator configs', () => {
    expect(emptyFileDagConfig('MASK').rules[0]).toMatchObject({ field: 'phone', strategy: 'PHONE' })
    expect(emptyFileDagConfig('EXPRESSION').rules[0]).toMatchObject({ targetField: 'total_amount', type: 'DECIMAL' })
    expect(emptyFileDagConfig('JSON_EXTRACT').extractions[0]).toMatchObject({ path: '$.user.name', targetField: 'user_name' })
    expect(validFileDagConfig('MASK', { rules: [{ field: 'p', strategy: 'UNKNOWN' }] })).toBe(false)
    expect(validFileDagConfig('MASK', { fields: [{ field: 'p', strategy: 'PHONE' }] })).toBe(false)
    expect(validFileDagConfig('EXPRESSION', { rules: [{ targetField: 'a', type: 'STRING', expression: '' }] })).toBe(false)
    expect(validFileDagConfig('EXPRESSION', { fields: [{ target: 'a', expression: '1+1' }] })).toBe(false)
    expect(validFileDagConfig('JSON_EXTRACT', { sourceField: 'j', extractions: [{ path: 'bad', targetField: 'x' }] })).toBe(false)
    expect(validFileDagConfig('JSON_EXTRACT', { sourceField: 'j', extractions: [{ path: '$.a', target: 'x' }] })).toBe(false)
    expect(validFileDagConfig('UNNEST', { sourceField: '', targetField: 'x' })).toBe(false)
  })
})

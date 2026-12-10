import { describe, expect, it } from 'vitest'
import { cloneJson, validateRunParameters } from './flowDefinition'

/**
 * The designer dialog is a thin shell over validateRunParameters: it collects overrides, gates the
 * submit button on the validation result, and submits the exact resolved values. These cases pin the
 * dialog's contract (touched-vs-absent, exact text submission) without mounting the whole page.
 */
const schema = [
  { name: 'cutoff', type: 'STRING', required: true, maxLength: 64 },
  { name: 'batch', type: 'INT64', required: false, default: '500', min: '1', max: '5000' },
  { name: 'dryRun', type: 'BOOLEAN', required: false, default: false },
  { name: 'note', type: 'STRING', required: false, nullable: true }
]

/** Mirrors the dialog's explicit-tracking: only touched fields become overrides. */
const overrides = (inputs, explicit) => {
  const result = {}
  for (const parameter of schema) {
    if (!explicit[parameter.name]) continue
    const raw = inputs[parameter.name]
    if (raw === null) { result[parameter.name] = null; continue }
    result[parameter.name] = parameter.type === 'BOOLEAN' ? raw === 'true' : raw
  }
  return result
}

describe('run parameter dialog submission', () => {
  it('blocks submission while a required value is missing', () => {
    const validation = validateRunParameters(schema, overrides({}, {}))
    expect(validation.ok).toBe(false)
    expect(validation.errors).toEqual([{ name: 'cutoff', code: 'ETL_PARAMETER_REQUIRED' }])
  })

  it('falls back to the declared default for an untouched field', () => {
    const validation = validateRunParameters(schema, overrides({ cutoff: '2026-01-01' }, { cutoff: true }))
    expect(validation.ok).toBe(true)
    expect(validation.values.batch).toBe('500')
    expect(validation.values.dryRun).toBe(false)
    // Untouched and undeclared-by-default stays absent.
    expect(Object.prototype.hasOwnProperty.call(validation.values, 'note')).toBe(false)
  })

  it('submits exact string values for INT64 and DECIMAL and a real boolean', () => {
    const exact = [
      { name: 'batch', type: 'INT64', required: true },
      { name: 'ratio', type: 'DECIMAL', required: true, precision: 9, scale: 4 },
      { name: 'dryRun', type: 'BOOLEAN', required: true }
    ]
    const inputs = { batch: '9223372036854775807', ratio: '0.1000', dryRun: 'false' }
    const explicit = { batch: true, ratio: true, dryRun: true }
    const resolved = {}
    for (const parameter of exact) {
      if (!explicit[parameter.name]) continue
      const raw = inputs[parameter.name]
      resolved[parameter.name] = parameter.type === 'BOOLEAN' ? raw === 'true' : raw
    }
    const validation = validateRunParameters(exact, resolved)
    expect(validation.ok).toBe(true)
    expect(validation.values.batch).toBe('9223372036854775807')
    expect(typeof validation.values.batch).toBe('string')
    expect(validation.values.ratio).toBe('0.1000')
    expect(validation.values.dryRun).toBe(false)
    expect(typeof validation.values.dryRun).toBe('boolean')
    // The submitted body carries the resolved map verbatim, never a coerced number.
    const body = { versionId: 'version-1', parameters: cloneJson(validation.values) }
    expect(JSON.parse(JSON.stringify(body)).parameters.batch).toBe('9223372036854775807')
  })

  it('keeps an explicitly emptied required string as a real empty value', () => {
    const validation = validateRunParameters(schema, overrides({ cutoff: '' }, { cutoff: true }))
    expect(validation.ok).toBe(true)
    expect(validation.values.cutoff).toBe('')
  })

  it('keeps an explicitly nulled nullable parameter as null', () => {
    const validation = validateRunParameters(schema, overrides({ cutoff: 'x', note: null }, { cutoff: true, note: true }))
    expect(validation.ok).toBe(true)
    expect(validation.values.note).toBeNull()
  })

  it('surfaces a per-field error code for the dialog to localise', () => {
    const validation = validateRunParameters(schema, overrides({ cutoff: 'x', batch: '0' }, { cutoff: true, batch: true }))
    expect(validation.ok).toBe(false)
    const fieldError = name => validation.errors.find(error => error.name === name)?.code
    expect(fieldError('batch')).toBe('ETL_PARAMETER_RANGE')
    expect(fieldError('cutoff')).toBeUndefined()
  })
})

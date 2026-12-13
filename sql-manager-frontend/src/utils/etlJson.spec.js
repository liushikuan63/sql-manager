import { describe, expect, it } from 'vitest'
import { EtlExactNumber, etlNumericValue, isEtlExactNumber, parseEtlJson, stringifyEtlJson } from './etlJson'
import { canEditDefinition, draftPayload, readDraft } from '@/views/jobs/flowDefinition'

describe('ETL exact numeric JSON', () => {
  it.each(['9007199254740993', '9223372036854775807', '-9223372036854775808', '12.3400', '0.0000', '0.1234567890123456789', '1.230000000000000001e-4'])('retains %s through parsing, cloning and name-only edits', text => {
    const raw = `{"name":"before","definition":{"protocolVersion":2,"nodes":[{"id":"source","kind":"JDBC_SOURCE","config":{"dataSourceId":1,"schema":"public","table":"rows"}},{"id":"filter","kind":"FILTER","config":{"predicate":{"op":"GE","field":"v","value":${text}}}},{"id":"sink","kind":"JDBC_SINK","config":{"dataSourceId":2,"schema":"public","table":"target"}}],"edges":[{"id":"e1","source":"source","sourcePort":"out","target":"filter","targetPort":"in"},{"id":"e2","source":"filter","sourcePort":"out","target":"sink","targetPort":"in"}]}}`
    const flow = parseEtlJson(raw)
    expect(canEditDefinition(flow.definition)).toBe(true)
    const draft = readDraft(flow)
    draft.name = 'after'
    const output = stringifyEtlJson(draftPayload(draft))
    expect(output).toContain(`"value":${text}`)
    expect(output).toContain('"name":"after"')
    expect(String(parseEtlJson(output).definition.nodes[1].config.predicate.value)).toBe(text)
  })

  it('retains null defaults, zero, safe legacy values and quoted user strings', () => {
    const raw = '{"zero":0,"safe":42,"decimal":0.1,"value":9007199254740993,"quoted":"9007199254740993","escaped":"\\"__etl_json_number_0","marker":"__etl_json_number_0","nil":null,"flag":true}'
    const value = parseEtlJson(raw)
    expect(value.zero).toBe(0)
    expect(value.decimal).toBe(0.1)
    expect(value.quoted).toBe('9007199254740993')
    expect(isEtlExactNumber(value.value)).toBe(true)
    expect(stringifyEtlJson(value)).toBe(raw)
    expect(stringifyEtlJson({ fields: [{ name: 'v', action: 'DEFAULT', value: new EtlExactNumber('0.1234567890123456789') }] })).toContain('"value":0.1234567890123456789')
  })

  it('constructs editable numeric values without converting precise operands to strings', () => {
    expect(etlNumericValue('0')).toBe(0)
    expect(etlNumericValue('1.25')).toBe(1.25)
    expect(String(etlNumericValue('9007199254740993'))).toBe('9007199254740993')
    expect(stringifyEtlJson({ value: etlNumericValue('0.1234567890123456789') })).toBe('{"value":0.1234567890123456789}')
  })

  it.each(['01', '+1', '1.', 'NaN', 'Infinity', '1,"injected":true', '', '1e'])('rejects invalid token %j', text => {
    expect(() => new EtlExactNumber(text)).toThrow(TypeError)
  })

  it.each(['{"value":01}', '{"value":1,}', '{"value":"unclosed}', '[1e]'])('retains JSON syntax rejection for %j', text => {
    expect(() => parseEtlJson(text)).toThrow()
  })
})

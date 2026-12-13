const numberPattern = /^-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?$/
const jsonTokens = /"(?:\\.|[^"\\])*"|(-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?)/g

/** A JSON number that cannot round-trip through a JavaScript number. */
export class EtlExactNumber {
  constructor(text) {
    if (typeof text !== 'string' || text.length > 4096 || !numberPattern.test(text)) throw new TypeError('ETL_INVALID_JSON_NUMBER')
    this.text = text
    Object.freeze(this)
  }

  toString() { return this.text }
}

export const isEtlExactNumber = value => value instanceof EtlExactNumber

function decimalIdentity(text) {
  const [mantissa, exponent = '0'] = text.toLowerCase().split('e')
  const [whole, fraction = ''] = mantissa.replace(/^-/, '').split('.')
  let digits = (whole + fraction).replace(/^0+/, '')
  if (!digits) return '0'
  const zeros = digits.match(/0+$/)?.[0].length || 0
  digits = digits.slice(0, digits.length - zeros)
  return `${mantissa.startsWith('-') ? '-' : ''}${digits}e${BigInt(exponent) - BigInt(fraction.length) + BigInt(zeros)}`
}

export function etlNumericValue(text) {
  const exact = new EtlExactNumber(text)
  const number = Number(text)
  return Number.isFinite(number) && (!Number.isInteger(number) || Number.isSafeInteger(number))
    && !Object.is(number, -0) && text === String(number)
    && decimalIdentity(text) === decimalIdentity(String(number)) ? number : exact
}

function markerPrefix(strings) {
  let prefix = '__etl_json_number_'
  while (strings.some(text => text.startsWith(prefix))) prefix += '_'
  return prefix
}

export function parseEtlJson(text) {
  if (typeof text !== 'string' || !text.length) return text
  // Validate before replacing tokens, including unquoted numeric keys and malformed literals.
  const ordinary = JSON.parse(text)
  const strings = [...text.matchAll(jsonTokens)].filter(match => match[1] === undefined).map(match => JSON.parse(match[0]))
  const prefix = markerPrefix(strings)
  const numbers = new Map()
  const encoded = text.replace(jsonTokens, (token, numeric) => {
    if (numeric === undefined) return token
    const value = etlNumericValue(numeric)
    if (!isEtlExactNumber(value)) return token
    const marker = `${prefix}${numbers.size}`
    numbers.set(marker, value)
    return JSON.stringify(marker)
  })
  return numbers.size ? JSON.parse(encoded, (_key, value) => typeof value === 'string' && numbers.has(value) ? numbers.get(value) : value) : ordinary
}

/** Emit validated numeric tokens, retaining strings and normal JSON escaping verbatim. */
export function stringifyEtlJson(value, replacer, space) {
  if (typeof space === 'string' && /[^\t\n\r ]/.test(space)) throw new TypeError('ETL_INVALID_JSON_INDENT')
  const propertyList = Array.isArray(replacer) ? new Set(replacer.flatMap(key => {
    if (typeof key === 'string' || typeof key === 'number' || key instanceof String || key instanceof Number) return [String(key)]
    return []
  })) : null
  const tokens = new Map()
  let root = true
  const encoded = JSON.stringify(value, function (key, item) {
    const isRoot = root
    root = false
    if (!isRoot && propertyList && !Array.isArray(this) && !propertyList.has(key)) return undefined
    let replaced = typeof replacer === 'function' ? replacer.call(this, key, item) : item
    if (replaced instanceof String) replaced = String.prototype.valueOf.call(replaced)
    if (!isEtlExactNumber(replaced) && typeof replaced !== 'string') return replaced
    // Encode all string values too, so user strings, toJSON and replacers cannot collide.
    const marker = `__etl_json_token_${tokens.size}`
    tokens.set(marker, isEtlExactNumber(replaced) ? replaced.text : JSON.stringify(replaced))
    return marker
  }, space)
  if (encoded === undefined) return encoded
  return encoded.replace(/"(?:\\.|[^"\\])*"/g, (token, offset) => {
    if (/^\s*:/.test(encoded.slice(offset + token.length))) return token
    return tokens.get(JSON.parse(token)) ?? token
  })
}

import { tableCreationError } from './tableCreation'
import { isEtlExactNumber, parseEtlJson, stringifyEtlJson } from '@/utils/etlJson'

/** The editor writes one JDBC, file, or HTTP source, mapping, and JDBC or file sink. */
export const edges = [
  { id: 'source_to_mapping', source: 'source', sourcePort: 'out', target: 'mapping', targetPort: 'in' },
  { id: 'mapping_to_sink', source: 'mapping', sourcePort: 'out', target: 'sink', targetPort: 'in' }
]

// Stateful operators buffer the whole input, so they only exist for the JDBC sink capability.
export const statefulChainStepKinds = Object.freeze(['SORT', 'DEDUP', 'GROUP_BY'])
export const sortDirections = Object.freeze(['ASC', 'DESC'])
export const sortNullOrders = Object.freeze(['FIRST', 'LAST'])
export const aggregateFunctions = Object.freeze(['COUNT', 'SUM', 'MIN', 'MAX'])
// The linear chain kind list stays the legacy set so the file DAG keeps its exact editable surface.
export const chainStepKinds = ['MAP', 'FILTER', 'TYPE_CAST', 'NULL_POLICY']
export const stringActions = Object.freeze(['TRIM', 'LOWER', 'UPPER'])
export const textActions = Object.freeze([...stringActions, 'LTRIM', 'RTRIM', 'REPLACE', 'PREFIX', 'SUFFIX', 'SUBSTRING'])
export const dateActions = Object.freeze(['ADD', 'TRUNCATE'])
export const dateUnits = Object.freeze(['YEARS', 'MONTHS', 'DAYS', 'HOURS', 'MINUTES', 'SECONDS'])
export function dateFieldUnits(type) {
  if (type === 'DATE') return dateUnits.slice(0, 3)
  if (type === 'TIME') return dateUnits.slice(3)
  return ['LOCAL_DATETIME', 'INSTANT'].includes(type) ? [...dateUnits] : []
}
const valueTransformKinds = ['STRING', 'NUMBER', 'TEXT', 'DATE']
export const p5TransformKinds = Object.freeze(['MASK', 'EXPRESSION', 'JSON_EXTRACT', 'UNNEST'])
export const maskStrategies = Object.freeze(['PHONE', 'ID_CARD', 'EMAIL', 'BANK_CARD', 'NAME', 'SHA256', 'CUSTOM'])
export const numberActions = Object.freeze(['ADD', 'SUBTRACT', 'MULTIPLY', 'DIVIDE', 'ABS', 'NEGATE'])
export const numberRoundingModes = Object.freeze(['UP', 'DOWN', 'CEILING', 'FLOOR', 'HALF_UP', 'HALF_DOWN', 'HALF_EVEN', 'UNNECESSARY'])
export const binaryNumberAction = action => ['ADD', 'SUBTRACT', 'MULTIPLY', 'DIVIDE'].includes(action)

export function availableChainStepKinds(sourceKind, sinkKind) {
  const linear = ['FILE_SOURCE', 'HTTP_SOURCE', 'JDBC_SOURCE'].includes(sourceKind) && ['JDBC_SINK', 'FILE_SINK'].includes(sinkKind)
  const kinds = linear ? [...chainStepKinds, ...valueTransformKinds, 'ASSERT'] : [...chainStepKinds]
  // FILE_SINK graphs never expose SORT/DEDUP/GROUP_BY; the backend rejects them outright.
  return sinkKind === 'JDBC_SINK' ? [...kinds, ...statefulChainStepKinds] : kinds
}

export const filterOperators = ['IS_NULL', 'IS_NOT_NULL', 'EQ', 'NE', 'LT', 'LE', 'GT', 'GE']

export function emptyChainStep(kind = 'MAP', index = 1) {
  const id = `step_${index}`
  if (kind === 'FILTER' || kind === 'ASSERT') return { id, kind, config: { predicate: { op: 'IS_NOT_NULL', field: '' } } }
  if (kind === 'TYPE_CAST') return { id, kind, config: { fields: [] } }
  if (kind === 'SORT') return { id, kind, config: { keys: [{ field: '', direction: 'ASC', nulls: 'LAST' }], maxRows: 10000, maxBufferBytes: 8388608 } }
  if (kind === 'DEDUP') return { id, kind, config: { keys: [''], keep: 'FIRST', maxRows: 10000, maxBufferBytes: 8388608 } }
  if (kind === 'GROUP_BY') return { id, kind, config: { groupBy: [], aggregates: [{ name: 'row_count', function: 'COUNT' }], maxGroups: 10000, maxStateBytes: 8388608 } }
  if (kind === 'NULL_POLICY' || valueTransformKinds.includes(kind)) return { id, kind, config: { fields: [] } }
  if (kind === 'MASK') return { id, kind, config: { rules: [{ field: '', strategy: 'PHONE' }] } }
  if (kind === 'EXPRESSION') return { id, kind, config: { rules: [{ targetField: '', type: 'STRING', expression: '' }] } }
  if (kind === 'JSON_EXTRACT') return { id, kind, config: { sourceField: '', onError: 'NULL', extractions: [{ path: '$.', targetField: '', type: 'STRING' }] } }
  if (kind === 'UNNEST') return { id, kind, config: { sourceField: '', targetField: '', delimiter: '', keepEmpty: false, maxExpandPerRow: 1000 } }
  return { id, kind: 'MAP', config: { mappings: [{ source: '', target: '' }] } }
}

export const writeModes = Object.freeze(['INSERT', 'UPSERT', 'DELETE_MARKED'])
export const watermarkModes = Object.freeze(['APPEND_ONLY'])

export function emptyDraft() {
  return {
    name: '', description: '', legacyDefinition: null, chainDefinition: null, parameters: null,
    sourceKind: 'JDBC_SOURCE',
    source: { dataSourceId: null, bindingMode: 'ID', dataSourceRef: '', schema: '', table: '', whereCondition: '' },
    fileSource: { assetId: '', format: 'CSV', fields: [] },
    httpSource: { url: '', format: 'JSON_ARRAY', maxBytes: 67108864, fields: [] },
    mappings: [],
    chain: { enabled: false, steps: [] },
    dag: { enabled: false, definition: null },
    sinkKind: 'JDBC_SINK',
    sink: { dataSourceId: null, bindingMode: 'ID', dataSourceRef: '', schema: '', table: '', writeMode: 'INSERT', batchSize: 200, maxRows: 10000, timeoutSeconds: 300, maxValueBytes: 65536 },
    fileSink: { format: 'CSV', maxRows: 10000, timeoutSeconds: 300, maxValueBytes: 65536, maxBytes: 67108864 }
  }
}

export function cloneJson(value) {
  return parseEtlJson(stringifyEtlJson(value))
}

const known = { source: ['JDBC_SOURCE', 'FILE_SOURCE', 'HTTP_SOURCE'], mapping: ['MAP'], sink: ['JDBC_SINK'] }
const configKeys = {
  source: ['dataSourceId', 'dataSourceRef', 'schema', 'table', 'whereCondition', 'watermarkMode', 'watermarkColumns', 'deleteFlagColumn', 'sourceMode', 'querySql'],
  mapping: ['mappings'],
  sink: ['dataSourceId', 'dataSourceRef', 'schema', 'table', 'writeMode', 'batchSize', 'maxRows', 'timeoutSeconds', 'maxValueBytes', 'tableCreation']
}

// Generated binding markers are placeholders, not deployment names to look up.
export const unboundAiRef = name => typeof name === 'string' && /^AI_UNBOUND_[a-f0-9]{32}_[A-Za-z0-9_-]+$/.test(name)

/** A name reference is a deployment name, not a credential: 1..128 readable characters. */
export function validDataSourceRefText(value) {
  if (typeof value !== 'string' || value.length > 128) return false
  // An empty reference is an incomplete draft; publish/preflight still requires a resolvable name.
  if (value === '') return true
  if (!value.trim()) return false
  return value.split('').every(character => {
    const code = character.charCodeAt(0)
    return code >= 32 && (code < 127 || code > 159) && (code < 55296 || code > 57343)
  })
}
const hasDataSourceRef = config => typeof config?.dataSourceRef === 'string' && config.dataSourceRef.trim() !== ''
// The editor's mode is explicit; an imported definition without one is inferred from its keys.
function bindingModeOf(config) {
  if (config?.bindingMode === 'REF') return 'REF'
  if (config?.bindingMode === 'ID') return 'ID'
  // A blank REF-only key still selects the reference editor in an unfinished draft.
  return hasDataSourceRef(config) || (config?.dataSourceRef === '' && !('dataSourceId' in config)) ? 'REF' : 'ID'
}
/** A JDBC node carries exactly one of dataSourceId/dataSourceRef; a draft may carry neither. */
function validJdbcBinding(config) {
  if ('dataSourceRef' in config && !validDataSourceRefText(config.dataSourceRef)) return false
  return !(config.dataSourceId != null && hasDataSourceRef(config))
}
/** Serialize exactly one binding key for the selected mode; never id and ref together. */
function jdbcBindingConfig(config, keys) {
  const result = {}
  if (bindingModeOf(config) === 'REF') {
    result.dataSourceRef = typeof config.dataSourceRef === 'string' ? config.dataSourceRef.trim() : config.dataSourceRef
  } else if ('dataSourceId' in config) result.dataSourceId = config.dataSourceId
  for (const key of keys) {
    if (key === 'dataSourceId' || key === 'dataSourceRef') continue
    if (!(key in config)) continue
    const value = config[key]
    if ((key === 'sourceMode' && value === 'TABLE') || (key === 'querySql' && value === '')) continue
    if (key === 'watermarkMode' || key === 'deleteFlagColumn') {
      if (typeof value === 'string' && value.trim()) result[key] = value.trim()
      continue
    }
    if (key === 'watermarkColumns') {
      if (Array.isArray(value)) {
        const cleaned = value.map(item => typeof item === 'string' ? item.trim() : '').filter(Boolean)
        if (cleaned.length) result[key] = cleaned
      }
      continue
    }
    result[key] = value
  }
  return result
}

function validJdbcSourceOptionals(config) {
  if (config.deleteFlagColumn != null && typeof config.deleteFlagColumn !== 'string') return false
  if (config.watermarkMode != null && config.watermarkMode !== '' && !watermarkModes.includes(config.watermarkMode)) return false
  if (config.watermarkColumns != null && (!Array.isArray(config.watermarkColumns)
    || config.watermarkColumns.some(item => typeof item !== 'string'))) return false
  if (config.sourceMode != null && !['TABLE', 'QUERY'].includes(config.sourceMode)) return false
  if (config.querySql != null && typeof config.querySql !== 'string') return false
  if (config.sourceMode === 'QUERY' || (typeof config.querySql === 'string' && config.querySql !== '')) {
    return config.sourceMode === 'QUERY' && typeof config.querySql === 'string'
      && config.querySql.length > 0 && config.querySql.length <= 16384 && !!config.querySql.trim()
      && !['schema', 'table', 'whereCondition', 'watermarkMode', 'watermarkColumns', 'deleteFlagColumn']
        .some(key => key in config && config[key] != null && config[key] !== ''
          && (!Array.isArray(config[key]) || config[key].length > 0))
  }
  return true
}
const explicitSourceKeys = { FILE_SOURCE: ['assetId', 'format', 'fields'], HTTP_SOURCE: ['url', 'format', 'maxBytes', 'maxPages', 'fields', 'retry', 'secretRef', 'authType', 'authHeader'] }
const explicitSourceKinds = Object.keys(explicitSourceKeys)
export const httpRetryPolicyId = 'http-status-retry-v1'
export const httpSourceFormats = ['CSV', 'JSON_ARRAY', 'NDJSON']
export const sourceFormats = ['CSV', 'JSON_ARRAY', 'NDJSON', 'XLSX']
export const fileOutputFormats = Object.freeze({
  CSV: Object.freeze({ extension: '.csv', mime: 'text/csv', minimumBytes: 1 }),
  JSON_ARRAY: Object.freeze({ extension: '.json', mime: 'application/json', minimumBytes: 2 }),
  NDJSON: Object.freeze({ extension: '.ndjson', mime: 'application/x-ndjson', minimumBytes: 0 }),
  XLSX: Object.freeze({ extension: '.xlsx', mime: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet', minimumBytes: 64 })
})
export function fileOutputFormat(format) {
  return typeof format === 'string' && Object.hasOwn(fileOutputFormats, format) ? fileOutputFormats[format] : null
}
export const fieldTypeDefaults = {
  BOOLEAN: {},
  INT64: {},
  DECIMAL: { precision: 38, scale: 0 },
  STRING: { maxLength: 255 },
  BINARY: { maxLength: 255 },
  DATE: {},
  TIME: { fractionalSecondPrecision: 0 },
  LOCAL_DATETIME: { fractionalSecondPrecision: 0 },
  INSTANT: { fractionalSecondPrecision: 0 }
}
export const fieldTypes = Object.keys(fieldTypeDefaults)
export const fieldConstraintKeys = type => fieldTypes.includes(type) ? Object.keys(fieldTypeDefaults[type]) : []

export function jdbcChainFields(columns, dialect) {
  const types = { '-7': 'BOOLEAN', 16: 'BOOLEAN', '-6': 'INT64', 5: 'INT64', 4: 'INT64', '-5': 'INT64',
    2: 'DECIMAL', 3: 'DECIMAL', 1: 'STRING', 12: 'STRING', '-1': 'STRING', '-15': 'STRING', '-9': 'STRING', '-16': 'STRING',
    '-2': 'BINARY', '-3': 'BINARY', '-4': 'BINARY', 91: 'DATE', 92: 'TIME', 93: 'LOCAL_DATETIME', 2014: 'INSTANT' }
  return columns.flatMap(column => {
    const typeName = column.typeName?.toUpperCase() || ''
    let type = types[column.dataType]
    if (!type || typeName.includes('UNSIGNED')) return []
    if (column.dataType === -7 && column.columnSize > 1) return []
    if (column.dataType === 93 && (typeName.includes('TIMESTAMPTZ') || typeName === 'TIMESTAMP WITH TIME ZONE'
      || (dialect === 'MYSQL' && typeName === 'TIMESTAMP'))) type = 'INSTANT'
    const field = { name: column.columnName, type, nullable: column.nullable === true }
    if (type === 'DECIMAL') Object.assign(field, { precision: column.precision, scale: column.scale })
    if (['STRING', 'BINARY'].includes(type)) field.maxLength = Math.min(1048576, column.columnSize)
    if (['TIME', 'LOCAL_DATETIME', 'INSTANT'].includes(type)) {
      const base = typeName === 'TIME' ? 8 : 19
      const digits = dialect === 'MYSQL' ? column.columnSize === base ? 0 : column.columnSize - base - 1 : column.decimalDigits
      if (Number.isSafeInteger(digits) && digits >= 0 && digits <= 9) field.fractionalSecondPrecision = digits
    }
    return [field]
  })
}

const commonFieldKeys = ['name', 'type', 'nullable']
const object = value => value && typeof value === 'object' && !Array.isArray(value)
const chainSinkKinds = ['JDBC_SINK', 'FILE_SINK']
const fileSinkKeys = ['format', 'maxRows', 'timeoutSeconds', 'maxValueBytes', 'maxBytes']
// Recognize the complete supported linear graph before exposing it to editing.
const chainNodeKinds = [...known.source, ...chainStepKinds, ...statefulChainStepKinds, ...valueTransformKinds, ...p5TransformKinds, 'ASSERT', ...chainSinkKinds]
const scalar = value => value === null || typeof value === 'string' || typeof value === 'boolean' || isEtlExactNumber(value) || (typeof value === 'number' && Number.isFinite(value))
const validChainId = value => typeof value === 'string' && /^[A-Za-z_][A-Za-z0-9_-]{0,127}$/.test(value)

export function validHttpRetry(retry) {
  return !!object(retry) && Object.keys(retry).length === 2
    && Object.keys(retry).every(key => ['policyId', 'maxRetries'].includes(key))
    && retry.policyId === httpRetryPolicyId
    && Number.isInteger(retry.maxRetries) && retry.maxRetries >= 0 && retry.maxRetries <= 3
}

export function validQualityPolicy(quality) {
  if (!object(quality) || !['WARN', 'DROP', 'REJECT'].includes(quality.action)
    || Object.keys(quality).some(key => !['action', 'maxFailures', 'maxFailureRatioBps'].includes(key))) return false
  if ('maxFailures' in quality) {
    const value = quality.maxFailures
    if (isEtlExactNumber(value)) {
      // Preserve the JSON integer token; coercing it to Number would round Long.MAX_VALUE.
      if (!/^(0|[1-9][0-9]{0,18})$/.test(value.text) || BigInt(value.text) > 9223372036854775807n) return false
    } else if (!Number.isSafeInteger(value) || value < 0) return false
  }
  return !('maxFailureRatioBps' in quality) || Number.isInteger(quality.maxFailureRatioBps)
    && quality.maxFailureRatioBps >= 0 && quality.maxFailureRatioBps <= 10000
}

/** The server selects file-jdbc-quality-reject-v1; never serialize capability or write-back metadata. */
function rejectSinkAllowed(kind, config) {
  if (kind === 'FILE_SINK') return config?.format === 'NDJSON'
  return kind === 'JDBC_SINK' && (config?.writeMode === 'INSERT' || config?.writeMode === undefined)
    && typeof config?.table === 'string' && config.table.trim().length > 0
}

/** Only two dedicated linear graphs; changing endpoints never rewrites the policy. */
export function rejectTopologyAllowed(draft) {
  return draft?.dag?.enabled !== true && draft?.chain?.enabled === true
    && draft.sourceKind === 'FILE_SOURCE' && rejectSinkAllowed(draft.sinkKind, draft.sinkKind === 'FILE_SINK' ? draft.fileSink : draft.sink)
    && Array.isArray(draft.chain.steps) && draft.chain.steps.length === 1 && draft.chain.steps[0]?.kind === 'ASSERT'
}

// Keep the V2 keys out of linear/chain serializers. Only a v7 DAG freezes and executes them.
const httpDagOptions = ['method', 'requestBody', 'paginationMode', 'pageParam', 'sizeParam', 'startPage', 'pageSize',
  'cursorParam', 'nextCursorPath', 'recordsPath', 'oauthTokenUrl']
const httpBodySensitive = new Set(['password', 'passwd', 'pwd', 'secret', 'clientsecret', 'credential', 'credentials',
  'username', 'token', 'accesstoken', 'refreshtoken', 'apikey', 'accesskey', 'secretkey', 'privatekey', 'url',
  'jdbcurl', 'connectionurl', 'connectionstring', 'authorization', 'cookie', 'session', 'sessionid', 'bearer'])

function validHttpBody(body) {
  if (!body || body.length > 4096) return false
  try {
    JSON.parse(body, (name, value) => {
      if (httpBodySensitive.has(name.replace(/[^a-z0-9]/gi, '').toLowerCase())) throw new TypeError('HTTP_BODY')
      return value
    })
    return true
  } catch { return false }
}

// Generated pagination keys are subject to the same query-name policy as the saved URL.
function validHttpPaginationParam(value) {
  if (!/^[A-Za-z0-9_.-]{1,64}$/.test(value)) return false
  const key = value.replace(/[_.-]/g, '').toLowerCase()
  return !/token|secret|password|credential|apikey|accesskey|privatekey|session|signature|authorization|cookie|bearer/.test(key)
    && !['auth', 'authkey', 'key', 'code', 'pwd', 'passwd', 'username', 'sig', 'sas', 'googleaccessid'].includes(key)
}

function validDagHttpSource(config, historical) {
  if (!object(config)) return false
  const base = Object.fromEntries(Object.entries(config).filter(([key]) => !httpDagOptions.includes(key)))
  if (!canEditExplicitSource('HTTP_SOURCE', base)) return false
  if ((!historical || 'maxBytes' in config) && !statefulBudget(config.maxBytes, 1, 67108864)) return false
  if ('maxPages' in config && !statefulBudget(config.maxPages, 1, 100)) return false
  if (httpDagOptions.some(key => key in config && !['pageSize', 'startPage'].includes(key) && typeof config[key] !== 'string')) return false
  if (['authType', 'secretRef', 'authHeader'].some(key => key in config && typeof config[key] !== 'string')) return false
  // The publisher accepts case-insensitive enums. Preserve their original spelling when reopening a draft.
  const method = (config.method ?? 'GET').toUpperCase()
  const paginationMode = (config.paginationMode ?? 'NONE').toUpperCase()
  const authType = (config.authType ?? '').toUpperCase()
  const recordsPath = config.recordsPath ?? ''
  if (!['GET', 'POST'].includes(method) || !['NONE', 'OFFSET', 'PAGE_NUMBER', 'CURSOR'].includes(paginationMode)) return false
  if ('authType' in config && !['NONE', 'BEARER', 'BASIC', 'API_KEY', 'OAUTH2'].includes(authType)) return false
  if (authType && authType !== 'NONE' && !config.secretRef) return false
  if (authType === 'NONE' && config.secretRef) return false
  if (config.secretRef && !/^[A-Za-z0-9._:/@-]{1,128}$/.test(config.secretRef)) return false
  if (config.authHeader && ((authType && authType !== 'API_KEY') || !/^[A-Za-z0-9_.-]{1,64}$/.test(config.authHeader)
    || /^(host|content-length|transfer-encoding|connection|cookie|proxy-authorization|content-type|accept-encoding)$/i.test(config.authHeader))) return false
  if (authType === 'OAUTH2' ? !/^https?:\/\/.+/.test(config.oauthTokenUrl) : 'oauthTokenUrl' in config) return false
  if ((method === 'POST' || paginationMode !== 'NONE' || recordsPath || authType === 'OAUTH2')
    && (config.format !== 'JSON_ARRAY' || 'retry' in config)) return false
  if ('requestBody' in config && (method !== 'POST' || !validHttpBody(config.requestBody))) return false
  const path = /^(\$\.)?[A-Za-z0-9_-]+(\.[A-Za-z0-9_-]+)*$/
  if (recordsPath && recordsPath !== '$' && (recordsPath.length > 256 || !path.test(recordsPath))) return false
  if (paginationMode === 'CURSOR') {
    // The response must contain both the records array and a cursor field.
    if (!historical && (!recordsPath || recordsPath === '$')) return false
    if (!config.nextCursorPath || config.nextCursorPath.length > 256 || !path.test(config.nextCursorPath)) return false
  } else if ('nextCursorPath' in config || 'cursorParam' in config) return false
  if (!['PAGE_NUMBER', 'OFFSET'].includes(paginationMode)
    && ['pageParam', 'startPage', 'sizeParam', 'pageSize'].some(key => key in config)) return false
  if (['pageParam', 'sizeParam', 'cursorParam'].some(key => key in config && !validHttpPaginationParam(config[key]))) return false
  if ('startPage' in config && (!Number.isInteger(config.startPage) || config.startPage < 0 || config.startPage > 100000)) return false
  if ('sizeParam' in config && !('pageSize' in config)) return false
  if ('pageSize' in config) {
    if (!Number.isInteger(config.pageSize) || config.pageSize < 1 || config.pageSize > 10000) return false
    const offset = paginationMode === 'OFFSET'
    if ((config.pageParam || (offset ? 'offset' : 'page')) === (config.sizeParam || (offset ? 'limit' : 'size'))) return false
  }
  return true
}

// Missing properties and empty names/URLs/assets are drafts; present properties keep their DSL shape.
function canEditExplicitSource(kind, config) {
  if (!object(config) || Object.keys(config).some(key => !explicitSourceKeys[kind].includes(key))) return false
  const identity = kind === 'HTTP_SOURCE' ? 'url' : 'assetId'
  if (identity in config && typeof config[identity] !== 'string') return false
  const allowedFormats = kind === 'HTTP_SOURCE' ? httpSourceFormats : sourceFormats
  if ('format' in config && !allowedFormats.includes(config.format)) return false
  if (kind === 'HTTP_SOURCE' && 'maxBytes' in config && !Number.isSafeInteger(config.maxBytes)) return false
  if (kind === 'HTTP_SOURCE' && 'maxPages' in config && !Number.isSafeInteger(config.maxPages)) return false
  // Retry is optional, but an explicit object has fixed execution semantics, including zero.
  if (kind === 'HTTP_SOURCE' && 'retry' in config && !validHttpRetry(config.retry)) return false
  if (!('fields' in config)) return true
  if (!Array.isArray(config.fields)) return false
  return config.fields.every(field => {
    if (!object(field) || ('type' in field && !fieldTypes.includes(field.type))) return false
    const typeKeys = fieldConstraintKeys(field.type)
    if (Object.keys(field).some(key => !commonFieldKeys.includes(key) && !typeKeys.includes(key))) return false
    if ('name' in field && typeof field.name !== 'string') return false
    if ('nullable' in field && typeof field.nullable !== 'boolean') return false
    return typeKeys.every(key => !(key in field) || Number.isSafeInteger(field[key]))
  })
}

/** Unknown/future graphs are readable, never silently flattened into P1. Incomplete drafts are allowed. */
function canEditLegacyDefinition(definition) {
  if (!object(definition) || definition.protocolVersion !== 1 || !Array.isArray(definition.nodes) || !Array.isArray(definition.edges)) return false
  if (Object.keys(definition).some(key => !['protocolVersion', 'nodes', 'edges', 'parameters'].includes(key))) return false
  const ids = new Set()
  const roles = new Map()
  for (const node of definition.nodes) {
    if (!object(node) || !validChainId(node.id) || ids.has(node.id)) return false
    const role = Object.keys(known).find(key => known[key].includes(node.kind))
    if (!role || roles.has(role)) return false
    roles.set(role, node.id)
    if (Object.keys(node).some(key => !['id', 'kind', 'config'].includes(key))) return false
    if (explicitSourceKinds.includes(node.kind)) {
      if (node.config !== undefined && !canEditExplicitSource(node.kind, node.config)) return false
    } else if (node.config != null && (!object(node.config) || Object.keys(node.config).some(key => !configKeys[role].includes(key)))) return false
    if (role === 'mapping' && node.config?.mappings != null) {
      if (!Array.isArray(node.config.mappings) || node.config.mappings.some(mapping => !object(mapping)
        || Object.keys(mapping).some(key => !['source', 'target'].includes(key))
        || (mapping.source != null && typeof mapping.source !== 'string')
        || (mapping.target != null && typeof mapping.target !== 'string'))) return false
    }
    if (role !== 'mapping' && !explicitSourceKinds.includes(node.kind) && node.config) {
      const config = node.config
      if (!validJdbcBinding(config)) return false
      if (config.dataSourceId != null && !Number.isSafeInteger(config.dataSourceId)) return false
      if (['schema', 'table', 'whereCondition', 'writeMode'].some(key => config[key] != null && typeof config[key] !== 'string')) return false
      if (role === 'source' && !validJdbcSourceOptionals(config)) return false
      if (['batchSize', 'maxRows', 'timeoutSeconds', 'maxValueBytes'].some(key => config[key] != null && !Number.isSafeInteger(config[key]))) return false
    }
    if (role === 'sink' && tableCreationError(node.config)) return false
    if (role === 'sink' && node.config?.writeMode && !writeModes.includes(node.config.writeMode)) return false
    ids.add(node.id)
  }
  const edgeIds = new Set()
  const connections = new Set()
  // Incomplete legacy drafts keep their established default layout.
  if ([...roles].some(([role, id]) => role !== id) && (roles.size !== 3 || definition.edges.length !== 2)) return false
  return definition.edges.every(edge => {
    if (!object(edge) || !validChainId(edge.id) || edgeIds.has(edge.id)) return false
    const expected = edges.find(item => edge.source === (roles.get(item.source) || item.source)
      && edge.target === (roles.get(item.target) || item.target))
    const connection = `${edge.source}:${edge.target}`
    if (!expected || connections.has(connection) || Object.keys(edge).some(key => !(key in expected))
      || edge.sourcePort !== 'out' || edge.targetPort !== 'in') return false
    edgeIds.add(edge.id)
    connections.add(connection)
    return true
  })
}

export function validPredicate(predicate, depth = 1, budget = { count: 0 }) {
  if (!object(predicate) || depth > 8 || ++budget.count > 128 || typeof predicate.op !== 'string') return false
  const allowed = predicate.op === 'AND' || predicate.op === 'OR' ? ['op', 'args']
    : predicate.op === 'NOT' ? ['op', 'arg']
      : ['op', 'field', ...(predicate.op === 'IS_NULL' || predicate.op === 'IS_NOT_NULL' ? [] : ['value'])]
  if (!['AND', 'OR', 'NOT', 'IS_NULL', 'IS_NOT_NULL', 'EQ', 'NE', 'LT', 'LE', 'GT', 'GE'].includes(predicate.op)
    || Object.keys(predicate).some(key => !allowed.includes(key))) return false
  if (predicate.op === 'AND' || predicate.op === 'OR') {
    return Array.isArray(predicate.args) && predicate.args.length >= 2 && predicate.args.length <= 16
      && predicate.args.every(item => validPredicate(item, depth + 1, budget))
  }
  if (predicate.op === 'NOT') return validPredicate(predicate.arg, depth + 1, budget)
  if (typeof predicate.field !== 'string') return false
  return predicate.op === 'IS_NULL' || predicate.op === 'IS_NOT_NULL' || scalar(predicate.value)
}

/** Validate decimal text without converting it through binary floating point. */
export function validNumberConfig(config) {
  return !!object(config) && Object.keys(config).length === 1 && Array.isArray(config.fields)
    && config.fields.length >= 1 && config.fields.length <= 256
    && new Set(config.fields.map(field => field?.name)).size === config.fields.length
    && config.fields.every(field => {
      if (!object(field) || !numberActions.includes(field.action) || !numberRoundingModes.includes(field.roundingMode)
        || Object.keys(field).length !== (binaryNumberAction(field.action) ? 4 : 3)
        || Object.keys(field).some(key => !['name', 'action', 'operand', 'roundingMode'].includes(key))
        || typeof field.name !== 'string' || field.name.length < 1 || field.name.length > 128
        || !field.name.split('').some(character => character.charCodeAt(0) > 32)
        || !field.name.split('').every(character => {
          const code = character.charCodeAt(0)
          return code >= 32 && (code < 127 || code > 159) && (code < 55296 || code > 57343)
        })) return false
      if (!binaryNumberAction(field.action)) return !('operand' in field)
      const operand = field.operand
      return typeof operand === 'string' && operand.length >= 1 && operand.length <= 128
        && operand.match(/^-?(0|[1-9][0-9]*)(\.[0-9]+)?/)?.[0] === operand
        && (field.action !== 'DIVIDE' || !/^-?0(\.0+)?$/.test(operand))
    })
}

function validRuleFields(config, validRule) {
  return !!object(config) && Object.keys(config).length === 1 && Array.isArray(config.fields)
    && config.fields.length >= 1 && config.fields.length <= 256
    && new Set(config.fields.map(field => field?.name)).size === config.fields.length
    && config.fields.every(field => object(field) && typeof field.name === 'string'
      && field.name.trim().length > 0 && field.name.length <= 128 && validRule(field))
}

export function validTextConfig(config) {
  return validRuleFields(config, rule => {
    if (!textActions.includes(rule.action)) return false
    const parameters = rule.action === 'REPLACE' ? ['search', 'replacement']
      : ['PREFIX', 'SUFFIX'].includes(rule.action) ? ['value']
        : rule.action === 'SUBSTRING' ? ['start', 'length'] : []
    if (Object.keys(rule).length !== 2 + parameters.length
      || Object.keys(rule).some(key => !['name', 'action', ...parameters].includes(key))) return false
    if (rule.action === 'SUBSTRING') return parameters.every(key => Number.isSafeInteger(rule[key]) && rule[key] >= 0 && rule[key] <= 1048576)
    return parameters.every(key => typeof rule[key] === 'string' && rule[key].length <= 1024)
      && (rule.action !== 'REPLACE' || rule.search.length > 0)
  })
}

export function validDateConfig(config) {
  return validRuleFields(config, rule => dateActions.includes(rule.action) && dateUnits.includes(rule.unit)
    && Object.keys(rule).length === (rule.action === 'ADD' ? 4 : 3)
    && Object.keys(rule).every(key => ['name', 'action', 'unit', ...(rule.action === 'ADD' ? ['amount'] : [])].includes(key))
    && (rule.action !== 'ADD' || Number.isSafeInteger(rule.amount) && rule.amount >= -366000 && rule.amount <= 366000))
}

const statefulBudget = (value, min, max) => Number.isSafeInteger(value) && value >= min && value <= max
// Field names must be non-empty, exactly like the backend contract: a blank key or aggregate input can
// never be bound, so the draft is rejected and blocks save/preflight/publish (as an empty STRING rule
// does). emptyChainStep still hands back a shape-legal minimal draft the user completes in the designer.
const statefulName = value => typeof value === 'string' && value.length >= 1
const uniqueStatefulNames = (value, min, max) => Array.isArray(value) && value.length >= min && value.length <= max
  && value.every(statefulName) && new Set(value).size === value.length
const bufferBudgetKeys = ['maxRows', 'maxBufferBytes']
const validBufferBudgets = config => (!('maxRows' in config) || statefulBudget(config.maxRows, 1, 100000))
  && (!('maxBufferBytes' in config) || statefulBudget(config.maxBufferBytes, 1024, 67108864))

/** SORT keeps 1..8 unique, typed keys; direction and NULL placement are mandatory (no defaults). */
export function validSortConfig(config) {
  return !!object(config) && Object.keys(config).every(key => ['keys', ...bufferBudgetKeys].includes(key))
    && Array.isArray(config.keys) && config.keys.length >= 1 && config.keys.length <= 8
    && new Set(config.keys.map(key => key?.field)).size === config.keys.length
    && config.keys.every(key => object(key) && Object.keys(key).length === 3
      && Object.keys(key).every(property => ['field', 'direction', 'nulls'].includes(property))
      && statefulName(key.field) && sortDirections.includes(key.direction) && sortNullOrders.includes(key.nulls))
    && validBufferBudgets(config)
}

/** DEDUP keeps the first row per exact key; LAST is a separate capability and stays unavailable. */
export function validDedupConfig(config) {
  return !!object(config) && Object.keys(config).every(key => ['keys', 'keep', ...bufferBudgetKeys].includes(key))
    && uniqueStatefulNames(config.keys, 1, 8) && config.keep === 'FIRST' && validBufferBudgets(config)
}

/** GROUP_BY allows 0 grouping fields (global aggregate) and 1..16 uniquely named aggregates. */
export function validGroupByConfig(config) {
  if (!object(config) || !Object.keys(config).every(key => ['groupBy', 'aggregates', 'maxGroups', 'maxStateBytes'].includes(key))) return false
  if (!uniqueStatefulNames(config.groupBy, 0, 8)) return false
  if (!Array.isArray(config.aggregates) || config.aggregates.length < 1 || config.aggregates.length > 16) return false
  if ('maxGroups' in config && !statefulBudget(config.maxGroups, 1, 100000)) return false
  if ('maxStateBytes' in config && !statefulBudget(config.maxStateBytes, 1024, 67108864)) return false
  const names = new Set(config.groupBy)
  return config.aggregates.every(aggregate => {
    if (!object(aggregate) || !Object.keys(aggregate).every(key => ['name', 'function', 'field'].includes(key))) return false
    if (!aggregateFunctions.includes(aggregate.function) || !statefulName(aggregate.name) || names.has(aggregate.name)) return false
    names.add(aggregate.name)
    const hasField = 'field' in aggregate
    if (Object.keys(aggregate).length !== (hasField ? 3 : 2)) return false
    if (hasField) return statefulName(aggregate.field)
    // COUNT may omit its field (= COUNT(*)); SUM/MIN/MAX must name one.
    return aggregate.function === 'COUNT'
  })
}

function validChainConfig(kind, config) {
  if (!object(config)) return false
  if (kind === 'SORT') return validSortConfig(config)
  if (kind === 'DEDUP') return validDedupConfig(config)
  if (kind === 'GROUP_BY') return validGroupByConfig(config)
  if (kind === 'STRING') return validFileDagConfig(kind, config)
  if (kind === 'NUMBER') return validNumberConfig(config)
  if (kind === 'TEXT') return validTextConfig(config)
  if (kind === 'DATE') return validDateConfig(config)
  if (p5TransformKinds.includes(kind)) return validFileDagConfig(kind, config)
  if (explicitSourceKinds.includes(kind)) return canEditExplicitSource(kind, config)
  if (kind === 'JDBC_SOURCE') {
    if (Object.keys(config).some(key => !configKeys.source.includes(key))) return false
    if (!validJdbcBinding(config)) return false
    if (config.dataSourceId != null && !Number.isSafeInteger(config.dataSourceId)) return false
    if (!validJdbcSourceOptionals(config)) return false
    return ['schema', 'table', 'whereCondition'].every(key => config[key] == null || typeof config[key] === 'string')
  }
  if (kind === 'JDBC_SINK') {
    if (Object.keys(config).some(key => !configKeys.sink.includes(key)) || tableCreationError(config)) return false
    if (!validJdbcBinding(config)) return false
    if (config.dataSourceId != null && !Number.isSafeInteger(config.dataSourceId)) return false
    if (['schema', 'table', 'writeMode'].some(key => config[key] != null && typeof config[key] !== 'string')) return false
    if (['batchSize', 'maxRows', 'timeoutSeconds', 'maxValueBytes'].some(key => config[key] != null && !Number.isSafeInteger(config[key]))) return false
    return config.writeMode == null || writeModes.includes(config.writeMode)
  }
  if (kind === 'FILE_SINK') {
    return Object.keys(config).every(key => fileSinkKeys.includes(key)) && !!fileOutputFormat(config.format)
      && (!('maxRows' in config) || Number.isSafeInteger(config.maxRows) && config.maxRows >= 1 && config.maxRows <= 100000)
      && (!('timeoutSeconds' in config) || Number.isSafeInteger(config.timeoutSeconds) && config.timeoutSeconds >= 1 && config.timeoutSeconds <= 600)
      && (!('maxValueBytes' in config) || Number.isSafeInteger(config.maxValueBytes) && config.maxValueBytes >= 1024 && config.maxValueBytes <= 1048576)
      && (!('maxBytes' in config) || Number.isSafeInteger(config.maxBytes) && config.maxBytes >= 8388608 && config.maxBytes <= 67108864)
  }
  if (kind === 'MAP') return Object.keys(config).every(key => key === 'mappings') && Array.isArray(config.mappings) && config.mappings.every(mapping => object(mapping)
    && Object.keys(mapping).every(key => ['source', 'target'].includes(key))
    && (mapping.source == null || typeof mapping.source === 'string')
    && (mapping.target == null || typeof mapping.target === 'string'))
  if (kind === 'FILTER' || kind === 'ASSERT') return Object.keys(config).every(key => key === 'predicate' || kind === 'ASSERT' && key === 'quality')
    && (config.predicate === undefined || validPredicate(config.predicate))
    && (!('quality' in config) || kind === 'ASSERT' && validQualityPolicy(config.quality))
  if (kind === 'TYPE_CAST') return Object.keys(config).every(key => key === 'fields') && Array.isArray(config.fields) && config.fields.every(field => {
    if (!object(field) || Object.keys(field).some(key => !commonFieldKeys.includes(key) && !fieldConstraintKeys(field.type).includes(key))) return false
    if ('name' in field && typeof field.name !== 'string') return false
    if ('type' in field && !fieldTypes.includes(field.type)) return false
    if ('nullable' in field && typeof field.nullable !== 'boolean') return false
    return fieldConstraintKeys(field.type).every(key => !(key in field) || Number.isSafeInteger(field[key]))
  })
  if (kind === 'NULL_POLICY') return Object.keys(config).every(key => key === 'fields') && Array.isArray(config.fields) && config.fields.every(field => object(field)
    && Object.keys(field).every(key => ['name', 'action', 'value'].includes(key))
    && (field.name == null || typeof field.name === 'string')
    && (field.action == null || field.action === 'FAIL' || field.action === 'DEFAULT')
    && (field.action !== 'FAIL' || !('value' in field))
    && (field.action !== 'DEFAULT' || scalar(field.value)))
  return false
}

function canEditChainDefinition(definition) {
  if (!object(definition) || definition.protocolVersion !== 2 || !Array.isArray(definition.nodes) || !Array.isArray(definition.edges)) return false
  if (Object.keys(definition).some(key => !['protocolVersion', 'nodes', 'edges', 'parameters'].includes(key))) return false
  const nodes = new Map()
  let source = null
  let sink = null
  for (const node of definition.nodes) {
    if (!object(node) || Object.keys(node).some(key => !['id', 'kind', 'config'].includes(key))
      || !validChainId(node.id) || nodes.has(node.id) || !chainNodeKinds.includes(node.kind)
      || !validChainConfig(node.kind, node.config)) return false
    if (known.source.includes(node.kind)) { if (source) return false; source = node.id }
    if (chainSinkKinds.includes(node.kind)) { if (sink) return false; sink = node.id }
    nodes.set(node.id, node)
  }
  const incoming = new Map([...nodes.keys()].map(id => [id, 0]))
  const outgoing = new Map([...nodes.keys()].map(id => [id, 0]))
  const seenEdges = new Set()
  for (const edge of definition.edges) {
    if (!object(edge) || Object.keys(edge).some(key => !['id', 'source', 'sourcePort', 'target', 'targetPort'].includes(key))
      || !validChainId(edge.id) || seenEdges.has(edge.id) || !validChainId(edge.source) || !validChainId(edge.target)
      || edge.source === edge.target || edge.sourcePort !== 'out' || edge.targetPort !== 'in'
      || !nodes.has(edge.source) || !nodes.has(edge.target) || outgoing.get(edge.source) || incoming.get(edge.target)) return false
    seenEdges.add(edge.id)
    outgoing.set(edge.source, 1)
    incoming.set(edge.target, 1)
  }
  const rejectNodes = definition.nodes.filter(node => node.config?.quality?.action === 'REJECT')
  if (rejectNodes.length && (rejectNodes.length !== 1 || definition.nodes.length !== 3
    || rejectNodes[0].kind !== 'ASSERT' || !rejectNodes[0].config.predicate || nodes.get(source)?.kind !== 'FILE_SOURCE'
    || !rejectSinkAllowed(nodes.get(sink)?.kind, nodes.get(sink)?.config))) return false
  const hasRestrictedTransform = definition.nodes.some(node => [...valueTransformKinds, 'ASSERT', ...statefulChainStepKinds].includes(node.kind))
  if (hasRestrictedTransform && (!source || !sink)) return false
  // Stateful operators are a JDBC-sink capability; a FILE_SINK graph containing them is not editable.
  if (sink && definition.nodes.some(node => statefulChainStepKinds.includes(node.kind)) && nodes.get(sink).kind !== 'JDBC_SINK') return false
  if (!source || !sink) {
    if (definition.edges.length || !definition.nodes.length) return false
    return definition.nodes.every(node => ![...known.source, ...chainSinkKinds].includes(node.kind))
  }
  if (definition.nodes.length < 3 || definition.nodes.length > 18
    || definition.edges.length !== definition.nodes.length - 1
    || incoming.get(source) || outgoing.get(sink)) return false
  const visited = new Set()
  let current = source
  while (current) {
    if (visited.has(current)) return false
    visited.add(current)
    if (current === sink) break
    current = definition.edges.find(edge => edge.source === current)?.target
  }
  return current === sink && visited.size === definition.nodes.length
}

// §1.3: any of these kinds routes the definition to the file DAG contract instead of a linear chain.
// LOOKUP/JOIN are the v3/v4 additions and SUBFLOW is the v5 addition; a graph with any of them
// may omit UNION_ALL entirely.
export const dagSourceKinds = Object.freeze(['FILE_SOURCE', 'JDBC_SOURCE', 'HTTP_SOURCE'])
export const isAnyDagSource = kind => dagSourceKinds.includes(kind)
export const outboundSinkKinds = Object.freeze(['KAFKA_SINK', 'RABBITMQ_SINK', 'ROCKETMQ_SINK', 'HTTP_SINK', 'ELASTICSEARCH_SINK', 'REDIS_SINK', 'OBJECT_STORAGE_SINK'])
export const routeMatchModes = Object.freeze(['FIRST_MATCH', 'ALL_MATCH'])
export const isAnyDagSink = kind => kind === 'JDBC_SINK' || kind === 'FILE_SINK' || outboundSinkKinds.includes(kind)
export const fileDagOperationalKinds = Object.freeze(['UNION_ALL', 'LOOKUP', 'JOIN', 'SUBFLOW', 'ROUTE'])
export const lookupMissingActions = Object.freeze(['FAIL', 'NULL'])
export const joinTypes = Object.freeze(['INNER', 'LEFT'])
export const fileDagExtendedTransforms = Object.freeze(['NUMBER', 'TEXT', 'DATE', 'ASSERT', 'SORT', 'DEDUP', 'GROUP_BY'])
export const fileDagNodeKinds = Object.freeze([...dagSourceKinds, ...chainStepKinds, 'STRING', ...p5TransformKinds, ...fileDagOperationalKinds, 'JDBC_SINK', 'FILE_SINK', ...outboundSinkKinds])

export function isFileDagDefinition(definition) {
  if (definition?.protocolVersion !== 2 || !Array.isArray(definition.nodes)) return false
  if (definition.nodes.some(node => fileDagOperationalKinds.includes(node?.kind) || outboundSinkKinds.includes(node?.kind))) return true
  if (definition.nodes.filter(node => isAnyDagSource(node?.kind)).length >= 2) return true
  if (definition.nodes.filter(node => isAnyDagSink(node?.kind)).length >= 2) return true
  if (Array.isArray(definition.edges)) {
    const outCounts = new Map()
    for (const edge of definition.edges) {
      if (!edge?.source) continue
      const next = (outCounts.get(edge.source) || 0) + 1
      if (next >= 2) return true
      outCounts.set(edge.source, next)
    }
  }
  return false
}

function safeDagNumbers(value) {
  if (isEtlExactNumber(value)) return false
  if (typeof value === 'number') return Number.isFinite(value) && (!Number.isInteger(value) || Number.isSafeInteger(value))
  if (Array.isArray(value)) return value.every(safeDagNumbers)
  return !object(value) || Object.values(value).every(safeDagNumbers)
}

function decimalKey(token) {
  const [mantissa, exponent = '0'] = token.toLowerCase().split('e')
  const [whole, fraction = ''] = mantissa.replace(/^-/, '').split('.')
  let digits = (whole + fraction).replace(/^0+/, '')
  if (!digits) return '0'
  const zeros = digits.match(/0+$/)?.[0].length || 0
  digits = digits.slice(0, digits.length - zeros)
  return `${mantissa.startsWith('-') ? '-' : ''}${digits}e${BigInt(exponent) - BigInt(fraction.length) + BigInt(zeros)}`
}

export function parseFileDagJson(text) {
  const value = JSON.parse(text)
  for (const match of text.matchAll(/"(?:\\.|[^"\\])*"|(-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?)/g)) {
    if (match[1] === undefined) continue
    const number = Number(match[1])
    if (!safeDagNumbers(number) || decimalKey(match[1]) !== decimalKey(String(number))) throw new TypeError('INEXACT_DAG_NUMBER')
  }
  return value
}

/**
 * Field references follow `EtlGraphContract.identifier`: 1..128 characters, not blank in the Java
 * sense, and free of ISO control characters and UTF-16 surrogates. Field-name validity against the
 * two input schemas stays a server-side (preflight/publish) concern.
 */
function dagIdentifier(value) {
  if (typeof value !== 'string' || value.length > 128) return false
  const codes = value.split('').map(character => character.charCodeAt(0))
  // Not blank in the Java sense (String.trim() drops codes <= U+0020) and free of ISO controls/surrogates.
  return codes.some(code => code > 32)
    && codes.every(code => code >= 32 && (code < 127 || code > 159) && (code < 55296 || code > 57343))
}

/** A strict row list: exactly the two named keys and both values are identifiers. */
function dagPairRows(value, minimum, maximum, left, right) {
  return Array.isArray(value) && value.length >= minimum && value.length <= maximum
    && value.every(item => object(item) && Object.keys(item).length === 2
      && Object.keys(item).every(key => key === left || key === right)
      && dagIdentifier(item[left]) && dagIdentifier(item[right]))
}

const uniqueDagNames = (rows, name) => new Set(rows.map(row => row[name])).size === rows.length

/** §12 #1: `key` is only an explicit copy of `match[].main`, so it must repeat it in order. */
function dagKeyMatchesMatch(key, match) {
  return Array.isArray(key) && key.length === match.length && key.every((name, index) => name === match[index].main)
}

/**
 * LOOKUP (§3.1): strict whitelist, 1..4 unique match keys, 1..16 unique projections, FAIL/NULL and the
 * optional `key`/`maxRows`/`maxBufferBytes` decorations. Duplicate lookups are a runtime concern only.
 */
export function validLookupConfig(config) {
  if (!object(config) || Object.keys(config).some(key => !['key', 'match', 'project', 'onMissing', 'maxRows', 'maxBufferBytes'].includes(key))) return false
  if (!dagPairRows(config.match, 1, 4, 'main', 'lookup')
    || !uniqueDagNames(config.match, 'main') || !uniqueDagNames(config.match, 'lookup')) return false
  if ('key' in config && !dagKeyMatchesMatch(config.key, config.match)) return false
  if (!dagPairRows(config.project, 1, 16, 'lookup', 'as')
    || !uniqueDagNames(config.project, 'lookup') || !uniqueDagNames(config.project, 'as')) return false
  if (!lookupMissingActions.includes(config.onMissing)) return false
  if ('maxRows' in config && !statefulBudget(config.maxRows, 1, 100000)) return false
  if ('maxBufferBytes' in config && !statefulBudget(config.maxBufferBytes, 1024, 67108864)) return false
  return true
}

/**
 * JOIN (§4.1): strict whitelist, INNER/LEFT, 1..4 unique keys, optional 1..16 projections (an absent
 * `project` means every right-side field under its own name) and three optional budgets.
 */
export function validJoinConfig(config) {
  if (!object(config) || Object.keys(config).some(key => !['type', 'keys', 'project', 'maxOutputRows', 'maxBufferBytes', 'maxFanoutPerKey'].includes(key))) return false
  if (!joinTypes.includes(config.type)) return false
  if (!dagPairRows(config.keys, 1, 4, 'left', 'right')
    || !uniqueDagNames(config.keys, 'left') || !uniqueDagNames(config.keys, 'right')) return false
  if ('project' in config && (!dagPairRows(config.project, 1, 16, 'right', 'as')
    || !uniqueDagNames(config.project, 'right') || !uniqueDagNames(config.project, 'as'))) return false
  if ('maxOutputRows' in config && !statefulBudget(config.maxOutputRows, 1, 100000)) return false
  if ('maxBufferBytes' in config && !statefulBudget(config.maxBufferBytes, 1024, 67108864)) return false
  if ('maxFanoutPerKey' in config && !statefulBudget(config.maxFanoutPerKey, 1, 1000)) return false
  return true
}

/**
 * SUBFLOW (§2.2): a fixed, already-published `flowId` + `versionNo` plus the two ordered rename maps.
 * The key set is a strict whitelist, `versionNo` must be a positive safe integer and both maps keep
 * 1..256 uniquely named identifier rows, so the draft rejects an empty list exactly like LOOKUP/JOIN.
 */
export function validSubflowConfig(config) {
  if (!object(config) || Object.keys(config).length !== 4
    || Object.keys(config).some(key => !['flowId', 'versionNo', 'inputMap', 'outputMap'].includes(key))) return false
  if (typeof config.flowId !== 'string' || !/^[A-Za-z0-9][A-Za-z0-9_-]{0,35}$/.test(config.flowId)) return false
  if (!Number.isSafeInteger(config.versionNo) || config.versionNo < 1) return false
  if (!dagPairRows(config.inputMap, 1, 256, 'outer', 'inner')
    || !uniqueDagNames(config.inputMap, 'outer') || !uniqueDagNames(config.inputMap, 'inner')) return false
  if (!dagPairRows(config.outputMap, 1, 256, 'inner', 'outer')
    || !uniqueDagNames(config.outputMap, 'inner') || !uniqueDagNames(config.outputMap, 'outer')) return false
  return true
}

/**
 * Minimal structural draft for the v3/v4 operators (§9). The backend rejects `key`-less or blank names,
 * so the placeholders are already identifier-legal; the user replaces them with real upstream fields
 * before preflight, exactly as a draft `emptyChainStep` is completed in the designer.
 */
export function validRouteConfig(config) {
  if (!object(config) || Object.keys(config).some(key => !['matchMode', 'defaultPort', 'cases'].includes(key))) return false
  if (!routeMatchModes.includes(config.matchMode)) return false
  if (config.defaultPort !== undefined && config.defaultPort !== 'default') return false
  if (!Array.isArray(config.cases) || config.cases.length < 1 || config.cases.length > 8) return false
  const ports = new Set()
  return config.cases.every(item => object(item)
    && typeof item.port === 'string' && /^case_[0-7]$/.test(item.port) && !ports.has(item.port) && (ports.add(item.port), true)
    && (item.label === undefined || typeof item.label === 'string')
    && object(item.predicate) && validPredicate(item.predicate))
}

export const httpSinkModes = Object.freeze(['JSON_ARRAY', 'NDJSON', 'SINGLE_RECORD'])

function validBridgeUrl(value, historical) {
  if (typeof value !== 'string' || !value.trim() || value.length > 512) return false
  // Existing drafts with native broker addresses must open so users can replace them.
  if (historical && !value.includes('://')) return true
  if (!/^https?:\/\/[^/]/.test(value) || /[\s?#\\]/.test(value)) return false
  try {
    const url = new URL(value)
    const authority = value.split('/')[2]
    return !authority.includes('@') && !authority.endsWith(':') && url.port !== '0' && !url.hostname.includes('_')
  } catch {
    return false
  }
}

export const outboundBudgetLimits = Object.freeze({ batchSize: 500, timeoutSeconds: 300 })

export function validOutboundSinkConfig(kind, config, historical = false) {
  if (!object(config)) return false
  // Older v7 versions can be reopened at their original limits. Publishing and replay use the worker limits.
  if ('batchSize' in config && !statefulBudget(config.batchSize, 1, historical ? 1000 : outboundBudgetLimits.batchSize)) return false
  if ('timeoutSeconds' in config && !statefulBudget(config.timeoutSeconds, 1, historical ? 600 : outboundBudgetLimits.timeoutSeconds)) return false
  if ('maxRows' in config && !statefulBudget(config.maxRows, 1, 100000)) return false
  if ('maxValueBytes' in config && !statefulBudget(config.maxValueBytes, 1024, 1048576)) return false
  if (kind === 'KAFKA_SINK') {
    return validBridgeUrl(config.bootstrapServers, historical)
      && typeof config.topic === 'string' && config.topic.trim().length > 0
  }
  if (kind === 'RABBITMQ_SINK') {
    const hasExchange = typeof config.exchange === 'string' && config.exchange.trim().length > 0
    const hasRouting = (typeof config.routingKey === 'string' && config.routingKey.trim().length > 0)
      || (typeof config.routingKeyField === 'string' && config.routingKeyField.trim().length > 0)
    return validBridgeUrl(config.host, historical) && (hasExchange || hasRouting)
  }
  if (kind === 'ROCKETMQ_SINK') {
    return validBridgeUrl(config.namesrvAddr, historical)
      && (!('producerGroup' in config) || (typeof config.producerGroup === 'string' && config.producerGroup.trim().length > 0))
      && typeof config.topic === 'string' && config.topic.trim().length > 0
  }
  if (kind === 'HTTP_SINK') {
    return typeof config.url === 'string' && /^https?:\/\/.+/.test(config.url.trim())
      && (!('retryCount' in config) || statefulBudget(config.retryCount, 0, 5))
      && (!('batchMode' in config) || httpSinkModes.includes(config.batchMode))
  }
  if (kind === 'ELASTICSEARCH_SINK') {
    return typeof config.endpointUrl === 'string' && /^https?:\/\/.+/.test(config.endpointUrl.trim())
      && typeof config.indexName === 'string' && config.indexName.trim().length > 0
  }
  if (kind === 'REDIS_SINK') {
    return typeof config.host === 'string' && config.host.trim().length > 0
      && typeof config.keyField === 'string' && config.keyField.trim().length > 0
  }
  if (kind === 'OBJECT_STORAGE_SINK') {
    return typeof config.uri === 'string' && /^https?:\/\/.+/.test(config.uri.trim())
  }
  return false
}

export function emptyFileDagConfig(kind) {
  if (kind === 'JDBC_SINK') return jdbcBindingConfig(emptyDraft().sink, configKeys.sink)
  if (kind === 'JDBC_SOURCE') {
    return { dataSourceId: null, schema: '', table: '', whereCondition: '' }
  }
  if (kind === 'HTTP_SOURCE') {
    return {
      url: 'https://api.example.com/v1/events',
      format: 'JSON_ARRAY',
      maxBytes: 67108864,
      maxPages: 1,
      fields: [
        { name: 'id', type: 'INT64', nullable: false },
        { name: 'tier', type: 'STRING', nullable: true, maxLength: 64 }
      ]
    }
  }
  if (kind === 'FILE_SINK') {
    return { format: 'XLSX', maxRows: 100000, timeoutSeconds: 60, maxValueBytes: 65536, maxBytes: 67108864 }
  }
  if (kind === 'ROUTE') {
    return {
      matchMode: 'FIRST_MATCH',
      defaultPort: 'default',
      cases: [
        { port: 'case_0', label: 'VIP', predicate: { op: 'EQ', field: 'tier', value: 'VIP' } }
      ]
    }
  }
  if (kind === 'KAFKA_SINK') {
    return { bootstrapServers: 'https://kafka-rest.example.com', topic: 'etl.events', keyField: '', acks: 'all', batchSize: 100, timeoutSeconds: 30, format: 'JSON' }
  }
  if (kind === 'RABBITMQ_SINK') {
    return { host: 'https://rabbitmq.example.com:15671', virtualHost: '/', exchange: 'etl.exchange', routingKey: 'etl.route', timeoutSeconds: 30 }
  }
  if (kind === 'ROCKETMQ_SINK') {
    return { namesrvAddr: 'https://rocketmq-bridge.example.com', producerGroup: 'etl-producer', topic: 'etl_events', tag: '', timeoutSeconds: 30 }
  }
  if (kind === 'HTTP_SINK') {
    return { url: 'https://hooks.example.com/ingest', method: 'POST', batchMode: 'JSON_ARRAY', batchSize: 50, timeoutSeconds: 30, retryCount: 2, headers: {} }
  }
  if (kind === 'ELASTICSEARCH_SINK') {
    return { endpointUrl: 'https://es.example.com:9200', indexName: 'dataforge_idx', idField: 'id', batchSize: 100, timeoutSeconds: 15, headers: {} }
  }
  if (kind === 'REDIS_SINK') {
    return { host: 'redis.example.com', port: 6379, keyPrefix: '', keyField: 'id', ttlSeconds: 0, batchSize: 100, timeoutSeconds: 15 }
  }
  if (kind === 'OBJECT_STORAGE_SINK') {
    return { uri: 'https://storage.example.com/exports/batch-{batch}.ndjson', batchSize: 500, timeoutSeconds: 30, headers: {} }
  }
  if (kind === 'MASK') {
    return { rules: [{ field: 'phone', strategy: 'PHONE' }] }
  }
  if (kind === 'EXPRESSION') {
    return { rules: [{ targetField: 'total_amount', type: 'DECIMAL', expression: 'COALESCE(amount, 0) * 1.1' }] }
  }
  if (kind === 'JSON_EXTRACT') {
    return { sourceField: 'payload', onError: 'NULL', extractions: [{ path: '$.user.name', targetField: 'user_name', type: 'STRING' }] }
  }
  if (kind === 'UNNEST') {
    return { sourceField: 'tags', targetField: 'tag', delimiter: ',', keepEmpty: false, maxExpandPerRow: 1000 }
  }
  if (kind === 'SUBFLOW') {
    // §8: `flowId` stays empty so a draft can be created first; preflight/publish reject it until a
    // published flow id is entered, exactly like a blank-name LOOKUP draft.
    return {
      flowId: '',
      versionNo: 1,
      inputMap: [{ outer: 'input_1', inner: 'inner_1' }],
      outputMap: [{ inner: 'output_1', outer: 'output_1' }]
    }
  }
  if (kind === 'LOOKUP') {
    return {
      match: [{ main: 'main_key_1', lookup: 'lookup_key_1' }],
      project: [{ lookup: 'lookup_value_1', as: 'lookup_value_1' }],
      onMissing: 'FAIL', maxRows: 10000, maxBufferBytes: 8388608
    }
  }
  if (kind === 'JOIN') {
    // No `project` yet: the contract default (every right-side field under its own name) is legal.
    return { type: 'INNER', keys: [{ left: 'left_key_1', right: 'right_key_1' }], maxOutputRows: 10000, maxBufferBytes: 8388608, maxFanoutPerKey: 100 }
  }
  return null
}

export function validFileDagConfig(kind, config, allowExtended = false) {
  // Do not introduce linear-only options through new v7 node edits. Historical
  // drafts must still open and round-trip until repaired; publication is stricter.
  if (allowExtended && object(config)) {
    if (kind === 'JDBC_SOURCE' && ['watermarkMode', 'watermarkColumns', 'deleteFlagColumn'].some(key => key in config)) return false
    if (kind === 'JDBC_SINK' && 'writeMode' in config && config.writeMode !== 'INSERT') return false
  }
  return validDagDraftConfig(kind, config, allowExtended)
}

function validDagDraftConfig(kind, config, allowExtended, historical = false) {
  // A raw JSON edit must not persist a QUERY that can only be reopened in a linear chain.
  if (kind === 'JDBC_SOURCE' && object(config) && (config.sourceMode === 'QUERY' || 'querySql' in config)) return false
  // A v7 DAG may contain ASSERT, but REJECT is reserved for the dedicated three-node chains.
  if (kind === 'ASSERT' && config?.quality?.action === 'REJECT') return false
  if (!safeDagNumbers(config)) return false
  if (kind === 'HTTP_SOURCE' && allowExtended) return validDagHttpSource(config, historical)
  if (kind === 'UNION_ALL') return object(config) && Object.keys(config).length === 0
  if (kind === 'LOOKUP') return validLookupConfig(config)
  if (kind === 'JOIN') return validJoinConfig(config)
  if (kind === 'SUBFLOW') return validSubflowConfig(config)
  if (kind === 'ROUTE') return validRouteConfig(config)
  if (outboundSinkKinds.includes(kind)) return validOutboundSinkConfig(kind, config, historical)
  if (kind === 'MASK') {
    return object(config) && Array.isArray(config.rules) && config.rules.length >= 1 && config.rules.length <= 64
      && config.rules.every(r => object(r) && typeof r.field === 'string' && r.field.trim().length > 0 && maskStrategies.includes(r.strategy))
  }
  if (kind === 'EXPRESSION') {
    return object(config) && Array.isArray(config.rules) && config.rules.length >= 1 && config.rules.length <= 32
      && config.rules.every(r => object(r) && typeof r.targetField === 'string' && r.targetField.trim().length > 0 && typeof r.expression === 'string' && r.expression.trim().length > 0 && typeof r.type === 'string' && r.type.trim().length > 0)
  }
  if (kind === 'JSON_EXTRACT') {
    return object(config) && typeof config.sourceField === 'string' && config.sourceField.trim().length > 0
      && Array.isArray(config.extractions) && config.extractions.length >= 1 && config.extractions.length <= 64
      && config.extractions.every(e => object(e) && typeof e.path === 'string' && e.path.startsWith('$.') && typeof e.targetField === 'string' && e.targetField.trim().length > 0)
  }
  if (kind === 'UNNEST') {
    return object(config) && typeof config.sourceField === 'string' && config.sourceField.trim().length > 0
      && typeof config.targetField === 'string' && config.targetField.trim().length > 0
  }
  if (kind === 'STRING') return object(config) && Object.keys(config).length === 1 && Array.isArray(config.fields)
    && config.fields.length >= 1 && config.fields.length <= 256
    && new Set(config.fields.map(field => field?.name)).size === config.fields.length
    && config.fields.every(field => object(field) && Object.keys(field).length === 2
      && Object.keys(field).every(key => ['name', 'action'].includes(key))
      && typeof field.name === 'string' && field.name.length >= 1 && field.name.length <= 128
      && field.name.split('').some(character => character.charCodeAt(0) > 32)
      && field.name.split('').every(character => {
        const code = character.charCodeAt(0)
        return code >= 32 && (code < 127 || code > 159) && (code < 55296 || code > 57343)
      })
      && stringActions.includes(field.action))
  return (fileDagNodeKinds.includes(kind) || (allowExtended && fileDagExtendedTransforms.includes(kind))) && validChainConfig(kind, config)
}

/** LOOKUP/JOIN take one edge per named side; every other kind keeps the single `in` port. */
function dagSidePorts(kind) {
  if (kind === 'LOOKUP') return ['main', 'lookup']
  if (kind === 'JOIN') return ['left', 'right']
  return null
}

function validDagTargetPort(kind, port) {
  if (kind === 'UNION_ALL') return /^in[0-7]$/.test(port)
  const sides = dagSidePorts(kind)
  return sides ? sides.includes(port) : port === 'in'
}

/**
 * EXP-11D: every v6 sink writes to one database and to a distinct table. A definition carries the
 * local binding selector (or the deployment reference), so the duplicate identity is the
 * (binding, schema, table) triple the compiler will later resolve into a tableIdentity.
 */
function validMultiSinkDistinctTables(sinks) {
  const targets = new Set()
  for (const { config } of sinks) {
    const binding = jdbcBindingKey(config)
    // Two unconfigured branches are not two writes to the same table. Publishing still
    // requires a resolved physical target for each branch, including deployment refs.
    if (!binding || !config.table?.trim()) continue
    const target = JSON.stringify([binding, config.schema ?? '', config.table])
    if (targets.has(target)) return false
    targets.add(target)
  }
  return true
}

function validMultiSinkTargets(sinks) {
  const databases = new Set(sinks.map(node => jdbcBindingKey(node.config)))
  if (databases.size !== 1 || [...databases][0] === null) return false
  const targets = new Set(sinks.map(node => JSON.stringify([
    jdbcBindingKey(node.config), node.config?.schema ?? '', node.config?.table ?? ''])))
  return targets.size === sinks.length
}

function jdbcBindingKey(config) {
  if (!object(config)) return null
  if (typeof config.dataSourceId === 'number' && Number.isSafeInteger(config.dataSourceId) && config.dataSourceId >= 1) return `id:${config.dataSourceId}`
  if (typeof config.dataSourceRef === 'string' && config.dataSourceRef.length) return `ref:${config.dataSourceRef}`
  return null
}

export function isWorkflowV7Dag(definition) {
  return Array.isArray(definition?.nodes) && definition.nodes.some(node => node?.kind === 'ROUTE'
    || outboundSinkKinds.includes(node?.kind)
    || node?.kind === 'JDBC_SOURCE'
    || node?.kind === 'HTTP_SOURCE'
    || node?.kind === 'FILE_SINK')
}

export function fileDagOrder(definition) {
  if (!isFileDagDefinition(definition) || !object(definition) || !Array.isArray(definition.edges)
    || Object.keys(definition).some(key => !['protocolVersion', 'nodes', 'edges', 'parameters'].includes(key))) return null
  const hasRouteOutbound = isWorkflowV7Dag(definition)
  const minNodes = hasRouteOutbound ? 2 : 4
  const minEdges = hasRouteOutbound ? 1 : 3
  if (definition.nodes.length < minNodes || definition.nodes.length > 32 || definition.edges.length < minEdges || definition.edges.length > 64) return null
  const nodes = new Map()
  for (const node of definition.nodes) {
    if (!object(node) || Object.keys(node).some(key => !['id', 'kind', 'config'].includes(key))
      || !validChainId(node.id) || nodes.has(node.id) || !validDagDraftConfig(node.kind, node.config, hasRouteOutbound, true)) return null
    nodes.set(node.id, node)
  }
  const sources = [...nodes.values()].filter(node => isAnyDagSource(node.kind))
  const sinks = [...nodes.values()].filter(node => isAnyDagSink(node.kind))
  const maxSinks = hasRouteOutbound ? 8 : 4
  if (!sources.length || sources.length > 8 || sinks.length < 1 || sinks.length > maxSinks) return null
  // §1.3: UNION_ALL is only mandatory while the graph has no LOOKUP, JOIN, SUBFLOW or ROUTE/outbound.
  const jdbcSinks = sinks.filter(node => node.kind === 'JDBC_SINK')
  const multiSink = sinks.length >= 2
  const kinds = new Set([...nodes.values()].map(node => node.kind))
  if (hasRouteOutbound) {
    // R5/P3 v7 allows full sources, FILE_SINK, ROUTE branching, fan-out, and 1..8 sinks (including cross-DB JDBC_SINK),
    // but backend EtlDagContract forbids SUBFLOW in v7 graphs.
    if (kinds.has('SUBFLOW')) return null
    if (jdbcSinks.length >= 2 && !validMultiSinkDistinctTables(jdbcSinks)) return null
  } else if (multiSink) {
    // EXP-11D: a v6 graph has no merge requirement, forbids SUBFLOW, shares one database and
    // writes to distinct tables.
    if (kinds.has('SUBFLOW') || !validMultiSinkTargets(jdbcSinks)) return null
  } else if (!kinds.has('LOOKUP') && !kinds.has('JOIN') && !kinds.has('SUBFLOW') && !kinds.has('UNION_ALL')) return null
  const incoming = new Map([...nodes.keys()].map(id => [id, []]))
  const outgoing = new Map([...nodes.keys()].map(id => [id, []]))
  const edgeIds = new Set()
  const paths = new Set()
  for (const edge of definition.edges) {
    if (!object(edge) || Object.keys(edge).some(key => !['id', 'source', 'sourcePort', 'target', 'targetPort'].includes(key))
      || !validChainId(edge.id) || edgeIds.has(edge.id) || !nodes.has(edge.source) || !nodes.has(edge.target)
      || edge.source === edge.target) return null
    const srcNode = nodes.get(edge.source)
    if (srcNode.kind === 'ROUTE') {
      const validPorts = new Set((srcNode.config?.cases || []).map(c => c.port))
      if (typeof srcNode.config?.defaultPort === 'string' && srcNode.config.defaultPort.length) {
        validPorts.add(srcNode.config.defaultPort)
      }
      if (!validPorts.has(edge.sourcePort)) return null
    } else if (edge.sourcePort !== 'out') return null
    if (!validDagTargetPort(nodes.get(edge.target).kind, edge.targetPort)) return null
    // A single v7 output may feed multiple *different* named ports of the same merge.
    const path = JSON.stringify([edge.source, edge.sourcePort, edge.target, hasRouteOutbound ? edge.targetPort : null])
    if (paths.has(path)) return null
    paths.add(path)
    edgeIds.add(edge.id)
    incoming.get(edge.target).push(edge)
    outgoing.get(edge.source).push(edge)
  }
  for (const node of nodes.values()) {
    const inputs = incoming.get(node.id)
    const sides = dagSidePorts(node.kind)
    if (isAnyDagSource(node.kind)) {
      if (inputs.length !== 0) return null
    } else if (sides) {
      // Exactly one incoming edge per named side, so both sides are always present.
      if (inputs.length !== sides.length || sides.some(side => inputs.filter(edge => edge.targetPort === side).length !== 1)) return null
      // Only legacy plans load state directly from a dedicated file. In v7 both
      // sides are dependencies, checked by the same topological pass below.
      if (!hasRouteOutbound) {
        const state = inputs.find(edge => edge.targetPort === sides[1])
        if (nodes.get(state.source).kind !== 'FILE_SOURCE' || outgoing.get(state.source).length !== 1) return null
      }
    } else if (node.kind === 'UNION_ALL') {
      if (inputs.length < 2 || inputs.length > 8) return null
      if (inputs.map(edge => edge.targetPort).sort().some((port, index) => port !== `in${index}`)) return null
    } else if (inputs.length !== 1) return null
    if (isAnyDagSink(node.kind) ? outgoing.get(node.id).length !== 0 : outgoing.get(node.id).length === 0) return null
  }
  const remaining = new Map([...incoming].map(([id, entries]) => [id, entries.length]))
  const ready = [...nodes.keys()].filter(id => remaining.get(id) === 0).sort()
  const order = []
  while (ready.length) {
    const id = ready.shift()
    order.push(id)
    for (const edge of outgoing.get(id)) {
      remaining.set(edge.target, remaining.get(edge.target) - 1)
      if (remaining.get(edge.target) === 0) { ready.push(edge.target); ready.sort() }
    }
  }
  return order.length === nodes.size ? order : null
}

export function createFileDagDefinition(source, sink) {
  return {
    protocolVersion: 2,
    nodes: [
      { id: 'read_a', kind: 'FILE_SOURCE', config: cloneJson(source) },
      { id: 'read_b', kind: 'FILE_SOURCE', config: { ...cloneJson(source), assetId: '' } },
      { id: 'merge', kind: 'UNION_ALL', config: {} },
      { id: 'sink', kind: 'JDBC_SINK', config: object(sink) ? jdbcBindingConfig(sink, configKeys.sink) : cloneJson(sink) }
    ],
    edges: [
      { id: 'read_a_to_merge', source: 'read_a', sourcePort: 'out', target: 'merge', targetPort: 'in0' },
      { id: 'read_b_to_merge', source: 'read_b', sourcePort: 'out', target: 'merge', targetPort: 'in1' },
      { id: 'merge_to_sink', source: 'merge', sourcePort: 'out', target: 'sink', targetPort: 'in' }
    ]
  }
}

// Canonical linear serialization preserves user IDs, edge order, active bindings and parameters.
// Check editor-only fields before serializing: the linear writer intentionally omits unknown keys.
function workflowDagConversion(draft) {
  const unsupported = { error: 'dfDagLogic.unsupported' }
  if (draft?.dag?.enabled || !known.source.includes(draft?.sourceKind) || !chainSinkKinds.includes(draft.sinkKind)) return unsupported
  const jdbcSource = draft.sourceKind === 'JDBC_SOURCE'
  const jdbcSink = draft.sinkKind === 'JDBC_SINK'
  const source = jdbcSource ? draft.source : draft.sourceKind === 'FILE_SOURCE' ? draft.fileSource : draft.httpSource
  const sink = jdbcSink ? draft.sink : draft.fileSink
  if (!object(source) || !object(sink)) return unsupported
  if (jdbcSource && (source.sourceMode === 'QUERY' || source.querySql)) return { error: 'dfDagLogic.query' }
  if (jdbcSource && (source.watermarkMode || source.watermarkColumns?.length || source.deleteFlagColumn)) {
    return { error: 'dfDagLogic.incremental' }
  }
  if (jdbcSink && sink.writeMode != null && sink.writeMode !== 'INSERT') return { error: 'dfDagLogic.writeMode' }
  if (draft.chain?.enabled) {
    if (!Array.isArray(draft.chain.steps)) return unsupported
    if (draft.chain.steps.some(step => step?.config?.quality?.action === 'REJECT')) return { error: 'dfDagLogic.reject' }
    if (draft.chain.steps.some(step => !object(step) || Object.keys(step).some(key => !['id', 'kind', 'config'].includes(key)))) return unsupported
  }
  const sourceKeys = jdbcSource ? [...configKeys.source, 'bindingMode'] : explicitSourceKeys[draft.sourceKind]
  const sinkKeys = jdbcSink ? [...configKeys.sink, 'bindingMode'] : fileSinkKeys
  if (Object.keys(source).some(key => !sourceKeys.includes(key)) || Object.keys(sink).some(key => !sinkKeys.includes(key))
    || (jdbcSource && !validJdbcSourceOptionals(source)) || (draft.parameters != null && runParameterSchemaError(draft))) return unsupported

  let definition
  try {
    definition = draftPayload(draft).definition
  } catch (error) {
    if (error instanceof TypeError) return unsupported
    throw error
  }
  definition.protocolVersion = 2
  const { nodes, edges } = definition
  const originalSink = nodes.find(node => chainSinkKinds.includes(node.kind))
  const originalInput = edges.find(edge => edge.target === originalSink?.id)
  if (!originalInput) return unsupported
  const nextId = (items, base) => {
    while (items.some(item => item.id === base)) base += '_'
    return base
  }
  // Keep the original output directly connected. A pending second branch has no
  // guessed predicate, no real destination and cannot pass publish validation.
  let from = originalInput.source
  const branch = (base, kind, config) => {
    const id = nextId(nodes, base)
    nodes.push({ id, kind, config })
    edges.push({ id: nextId(edges, 'branch_2'), source: from, sourcePort: 'out', target: id, targetPort: 'in' })
    from = id
  }
  if (draft.sourceKind === 'FILE_SOURCE' && jdbcSink) {
    // Another JDBC sink would select v6. A file branch selects v7; its empty
    // mapping prevents an accidental export until the user configures it.
    branch('map_2', 'MAP', { mappings: [] })
    branch('sink_2', 'FILE_SINK', emptyFileDagConfig('FILE_SINK'))
  } else {
    branch('sink_2', 'JDBC_SINK', emptyFileDagConfig('JDBC_SINK'))
  }
  return fileDagOrder(definition) ? { definition } : unsupported
}

export function workflowDagConversionError(draft) {
  return workflowDagConversion(draft).error || null
}

export function createWorkflowDagDefinition(draft) {
  const result = workflowDagConversion(draft)
  if (result.error) throw new TypeError(result.error)
  return result.definition
}

export function canEditDefinition(definition) {
  if (!Array.isArray(definition?.nodes)) return false
  const hasQuerySource = definition.nodes.some(node => node?.kind === 'JDBC_SOURCE' && object(node.config)
    && (node.config.sourceMode === 'QUERY' || 'querySql' in node.config))
  if (hasQuerySource && (definition.protocolVersion !== 2 || isFileDagDefinition(definition))) return false
  if (isFileDagDefinition(definition)) return fileDagOrder(definition) !== null
  if (definition?.protocolVersion === 2) {
    if (!canEditChainDefinition(definition)) return false
    const sources = definition.nodes.filter(node => node.kind === 'JDBC_SOURCE')
    if (!sources.some(node => node.config?.sourceMode === 'QUERY' || 'querySql' in (node.config || {}))) return true
    const source = sources[0]
    const sink = definition.nodes.find(node => node.kind === 'JDBC_SINK' || node.kind === 'FILE_SINK')
    const transforms = definition.nodes.filter(node => node !== source && node !== sink)
    return sources.length === 1 && !!sink && sink.kind === 'JDBC_SINK' && sink.config?.writeMode !== 'UPSERT'
      && sink.config?.writeMode !== 'DELETE_MARKED' && transforms.length >= 1 && transforms.length <= 16
      && transforms.every(node => ['MAP', 'FILTER', 'TYPE_CAST', 'NULL_POLICY', 'STRING', 'NUMBER', 'TEXT', 'DATE', 'MASK', 'EXPRESSION', 'JSON_EXTRACT', 'UNNEST'].includes(node.kind))
      && sameJdbcBinding(source.config, sink.config)
      && Array.isArray(definition.parameters)
      && !runParameterSchemaError(definition)
  }
  return canEditLegacyDefinition(definition)
}

function sameJdbcBinding(source, sink) {
  if (source?.dataSourceId != null || sink?.dataSourceId != null) return source?.dataSourceId != null && source.dataSourceId === sink?.dataSourceId
  return typeof source?.dataSourceRef === 'string' && !!source.dataSourceRef.trim()
    && source.dataSourceRef === sink?.dataSourceRef
}

function orderedChainNodes(definition) {
  const byId = new Map((definition.nodes || []).map(node => [node.id, node]))
  const next = new Map((definition.edges || []).map(edge => [edge.source, edge.target]))
  const source = [...byId.values()].find(node => known.source.includes(node.kind))
  const sink = [...byId.values()].find(node => chainSinkKinds.includes(node.kind))
  if (!source || !sink) return [...byId.values()]
  const ordered = []
  let current = source.id
  const seen = new Set()
  while (current && !seen.has(current)) {
    seen.add(current)
    ordered.push(byId.get(current))
    if (current === sink.id) break
    current = next.get(current)
  }
  return ordered.filter(Boolean)
}

function readChainDraft(flow, draft) {
  draft.name = flow?.name || ''
  draft.description = flow?.description || ''
  draft.chain = { enabled: true, steps: [] }
  const ordered = orderedChainNodes(flow.definition)
  for (const node of ordered) {
    if (known.source.includes(node.kind)) {
      draft.sourceKind = node.kind
      const config = node.kind === 'HTTP_SOURCE' ? draft.httpSource : node.kind === 'FILE_SOURCE' ? draft.fileSource : draft.source
      Object.assign(config, cloneJson(node.config || {}))
      if (node.kind === 'JDBC_SOURCE') {
        config.bindingMode = bindingModeOf(node.config)
        if (config.sourceMode !== 'QUERY') {
          delete config.sourceMode
          delete config.querySql
        } else {
          for (const key of ['schema', 'table', 'whereCondition', 'watermarkMode', 'watermarkColumns', 'deleteFlagColumn']) delete config[key]
        }
      }
    } else if (chainSinkKinds.includes(node.kind)) {
      draft.sinkKind = node.kind
      const config = node.kind === 'FILE_SINK' ? draft.fileSink : draft.sink
      Object.assign(config, cloneJson(node.config || {}))
      if (node.kind === 'JDBC_SINK') config.bindingMode = bindingModeOf(node.config)
    } else {
      const config = cloneJson(node.config || {})
      if (['FILTER', 'ASSERT'].includes(node.kind) && !config.predicate) config.predicate = emptyChainStep(node.kind).config.predicate
      draft.chain.steps.push({ id: node.id, kind: node.kind, config })
    }
  }
  const ids = new Set(draft.chain.steps.map(step => step.id))
  let sourceId = 'source'
  let sinkId = 'sink'
  while (ids.has(sourceId)) sourceId += '_'
  while (ids.has(sinkId)) sinkId += '_'
  if (ordered[0].id !== sourceId || ordered.at(-1).id !== sinkId
    || ordered.slice(0, -1).some((node, index) => flow.definition.edges.find(edge => edge.source === node.id)?.id !== `edge_${index + 1}`)) {
    draft.chainDefinition = cloneJson(flow.definition)
  }
  return draft
}

export function chainFieldsAfter(step, input) {
  if (step.kind === 'MAP') {
    return (step.config?.mappings || [])
      .filter(mapping => mapping.source && mapping.target)
      .map(mapping => {
        const field = input.find(item => item.name === mapping.source)
        return field ? { ...cloneJson(field), name: mapping.target } : null
      }).filter(Boolean)
  }
  if (step.kind === 'TYPE_CAST') {
    const replacements = new Map((step.config?.fields || []).filter(field => field.name).map(field => [field.name, field]))
    return input.map(field => replacements.has(field.name) ? cloneJson(replacements.get(field.name)) : cloneJson(field))
  }
  if (step.kind === 'NULL_POLICY') {
    const selected = new Set((step.config?.fields || []).filter(field => field.name && ['FAIL', 'DEFAULT'].includes(field.action)).map(field => field.name))
    return input.map(field => selected.has(field.name) ? { ...cloneJson(field), nullable: false } : cloneJson(field))
  }
  if (step.kind === 'SORT' || step.kind === 'DEDUP') return input.map(cloneJson)
  if (step.kind === 'GROUP_BY') return groupByFields(step.config, input)
  return input.map(cloneJson)
}

/** Output schema order is the contract: grouped fields first, then aggregates in declared order. */
function groupByFields(config, input) {
  const grouped = (config?.groupBy || [])
    .map(name => input.find(field => field.name === name))
    .filter(Boolean)
    .map(cloneJson)
  // Drafts may still reference unknown fields; only resolvable aggregates produce a column.
  const aggregates = (config?.aggregates || []).flatMap(aggregate => {
    if (!statefulName(aggregate?.name)) return []
    if (aggregate.function === 'COUNT') return [{ name: aggregate.name, type: 'INT64', nullable: false }]
    const source = input.find(field => field.name === aggregate.field)
    if (!source) return []
    // SUM keeps INT64 or widens DECIMAL(p,s) to DECIMAL(38,s); scale is carried, precision is not.
    if (aggregate.function === 'SUM') return [source.type === 'DECIMAL'
      ? { name: aggregate.name, type: 'DECIMAL', precision: 38, scale: source.scale, nullable: true }
      : { name: aggregate.name, type: 'INT64', nullable: true }]
    // MIN/MAX keep the source type and constraints under the aggregate name.
    return [{ ...cloneJson(source), name: aggregate.name, nullable: true }]
  })
  return [...grouped, ...aggregates]
}

/** Keys and aggregate inputs must resolve against the evolving schema before serialization. */
function statefulInputsBound(step, fields) {
  const unique = name => fields.filter(field => field.name === name).length === 1
  const field = name => fields.find(item => item.name === name)
  if (step.kind === 'SORT') return step.config.keys.every(key => unique(key.field) && field(key.field).type !== 'BINARY')
  if (step.kind === 'DEDUP') return step.config.keys.every(unique)
  if (!step.config.groupBy.every(unique)) return false
  return step.config.aggregates.every(aggregate => {
    if (!aggregate.field) return true
    if (!unique(aggregate.field)) return false
    const type = field(aggregate.field).type
    if (aggregate.function === 'SUM') return ['INT64', 'DECIMAL'].includes(type)
    // COUNT(field) accepts any type; MIN/MAX exclude BINARY.
    return aggregate.function === 'COUNT' || type !== 'BINARY'
  })
}

function chainNodeConfig(step, allowedKinds) {
  if (!allowedKinds.includes(step?.kind) || !object(step?.config)) throw new TypeError('Unsupported chain step')
  const config = cloneJson(step.config)
  if (valueTransformKinds.includes(step.kind) || p5TransformKinds.includes(step.kind)) {
    if (!validChainConfig(step.kind, config)) throw new TypeError(`Unsupported chain ${step.kind.toLowerCase()} rule`)
    return config
  }
  if (step.kind === 'MAP') {
    if (!validChainConfig(step.kind, config)) throw new TypeError('Unsupported chain mapping')
    return { mappings: cloneJson(config.mappings || []) }
  }
  if (step.kind === 'FILTER' || step.kind === 'ASSERT') {
    if (!validChainConfig(step.kind, config) || !config.predicate) throw new TypeError('Unsupported chain filter')
    return config
  }
  if (step.kind === 'TYPE_CAST') {
    if (!validChainConfig(step.kind, config)) throw new TypeError('Unsupported chain cast')
    return { fields: cloneJson(config.fields || []) }
  }
  if (statefulChainStepKinds.includes(step.kind)) {
    if (!validChainConfig(step.kind, config)) throw new TypeError(`Unsupported chain ${step.kind.toLowerCase()} config`)
    // Optional budgets stay absent when absent; the server applies its own default.
    const budgets = keys => Object.fromEntries(keys.filter(key => key in config).map(key => [key, config[key]]))
    if (step.kind === 'SORT') return { keys: cloneJson(config.keys), ...budgets(bufferBudgetKeys) }
    if (step.kind === 'DEDUP') return { keys: cloneJson(config.keys), keep: 'FIRST', ...budgets(bufferBudgetKeys) }
    return { groupBy: cloneJson(config.groupBy), aggregates: cloneJson(config.aggregates), ...budgets(['maxGroups', 'maxStateBytes']) }
  }
  if (!validChainConfig(step.kind, config)) throw new TypeError('Unsupported null policy')
  return { fields: cloneJson(config.fields || []) }
}

function chainPayload(draft) {
  if (!known.source.includes(draft.sourceKind) || !object(draft.chain) || !Array.isArray(draft.chain.steps) || !draft.chain.steps.length || draft.chain.steps.length > 16) throw new TypeError('Unsupported chain source')
  const sinkKind = draft.sinkKind || 'JDBC_SINK'
  if (!chainSinkKinds.includes(sinkKind)) throw new TypeError('Unsupported chain sink')
  const config = draft.sourceKind === 'HTTP_SOURCE' ? draft.httpSource : draft.sourceKind === 'FILE_SOURCE' ? draft.fileSource : draft.source
  if (!object(config)) throw new TypeError('Unsupported chain source config')
  const sourceConfig = draft.sourceKind === 'JDBC_SOURCE'
    ? jdbcBindingConfig(config, configKeys.source)
    : Object.fromEntries(explicitSourceKeys[draft.sourceKind].filter(key => key in config).map(key => [key, config[key]]))
  if (!validChainConfig(draft.sourceKind, sourceConfig)) throw new TypeError('Unsupported chain source config')
  if (sourceConfig.sourceMode === 'QUERY') {
    for (const key of ['schema', 'table', 'whereCondition']) {
      if (sourceConfig[key] === '') delete sourceConfig[key]
    }
  } else if (sourceConfig.sourceMode === 'TABLE') {
    delete sourceConfig.sourceMode
    delete sourceConfig.querySql
  }
  const sinkDraft = sinkKind === 'FILE_SINK' ? draft.fileSink : draft.sink
  if (!object(sinkDraft)) throw new TypeError('Unsupported chain sink config')
  const sinkConfig = sinkKind === 'FILE_SINK'
    ? Object.fromEntries(fileSinkKeys.filter(key => key in sinkDraft).map(key => [key, sinkDraft[key]]))
    : jdbcBindingConfig(sinkDraft, configKeys.sink)
  if (!validChainConfig(sinkKind, sinkConfig)) throw new TypeError('Unsupported chain sink config')
  const ids = new Set()
  const allowedKinds = availableChainStepKinds(draft.sourceKind, sinkKind)
  const steps = draft.chain.steps.map((step, index) => {
    const id = validChainId(step?.id) ? step.id : `step_${index + 1}`
    if (ids.has(id)) throw new TypeError('Duplicate chain node')
    ids.add(id)
    return { id, kind: step.kind, config: chainNodeConfig(step, allowedKinds) }
  })
  // JDBC fields come from live metadata in the page and are recompiled by the server.
  // They must never be serialized as client-supplied source schema.
  if (sourceConfig.sourceMode === 'QUERY' && (sinkKind !== 'JDBC_SINK'
    || !['INSERT', undefined].includes(sinkConfig.writeMode) || !sameJdbcBinding(sourceConfig, sinkConfig)
    || steps.some(step => !['MAP', 'FILTER', 'TYPE_CAST', 'NULL_POLICY', 'STRING', 'NUMBER', 'TEXT', 'DATE', 'MASK', 'EXPRESSION', 'JSON_EXTRACT', 'UNNEST'].includes(step.kind)))) {
    throw new TypeError('Unsupported query source topology')
  }
  if (draft.sourceKind !== 'JDBC_SOURCE' && steps.some(step => valueTransformKinds.includes(step.kind) || statefulChainStepKinds.includes(step.kind))) {
    let fields = cloneJson(sourceConfig.fields || [])
    for (const step of steps) {
      if (valueTransformKinds.includes(step.kind) && !step.config.fields.every(rule => {
        const matches = fields.filter(field => field.name === rule.name)
        if (matches.length !== 1) return false
        if (step.kind === 'DATE') return dateFieldUnits(matches[0].type).includes(rule.unit)
        return (step.kind === 'NUMBER' ? ['INT64', 'DECIMAL'] : ['STRING']).includes(matches[0].type)
      })) throw new TypeError(`Unsupported chain ${step.kind.toLowerCase()} input`)
      // Stateful operators bind their keys/aggregate fields to the evolving input schema.
      if (statefulChainStepKinds.includes(step.kind) && !statefulInputsBound(step, fields)) {
        throw new TypeError(`Unsupported chain ${step.kind.toLowerCase()} input`)
      }
      fields = chainFieldsAfter(step, fields)
    }
  }
  const previous = draft.chainDefinition
  let sourceId = previous?.nodes.find(node => known.source.includes(node.kind))?.id || 'source'
  let sinkId = previous?.nodes.find(node => chainSinkKinds.includes(node.kind))?.id || 'sink'
  while (ids.has(sourceId)) sourceId += '_'
  ids.add(sourceId)
  while (ids.has(sinkId)) sinkId += '_'
  const nodes = [{ id: sourceId, kind: draft.sourceKind, config: cloneJson(sourceConfig) }, ...steps, { id: sinkId, kind: sinkKind, config: cloneJson(sinkConfig) }]
  const usedEdgeIds = new Set(previous?.edges.map(edge => edge.id) || [])
  const chainEdges = nodes.slice(0, -1).map((node, index) => {
    const existing = previous?.edges.find(edge => edge.source === node.id && edge.target === nodes[index + 1].id)
    if (existing) return cloneJson(existing)
    let id = `edge_${index + 1}`
    while (usedEdgeIds.has(id)) id += '_'
    usedEdgeIds.add(id)
    return { id, source: node.id, sourcePort: 'out', target: nodes[index + 1].id, targetPort: 'in' }
  })
  if (previous) {
    nodes.sort((left, right) => previous.nodes.findIndex(node => node.id === left.id) - previous.nodes.findIndex(node => node.id === right.id))
    chainEdges.sort((left, right) => previous.edges.findIndex(edge => edge.id === left.id) - previous.edges.findIndex(edge => edge.id === right.id))
  }
  if (new Set(chainEdges.map(edge => edge.id)).size !== chainEdges.length) throw new TypeError('Duplicate chain edge')
  const payload = { name: draft.name, description: draft.description, definition: { protocolVersion: 2, nodes, edges: chainEdges } }
  // The parameter schema is carried verbatim; it is never re-derived from node configs.
  if (Array.isArray(draft.parameters)) payload.definition.parameters = cloneJson(draft.parameters)
  else if (sourceConfig.sourceMode === 'QUERY') throw new TypeError('Query source requires declared parameters')
  if (!canEditChainDefinition(payload.definition)) throw new TypeError('Unsupported chain definition')
  return cloneJson(payload)
}

export function importWorkbenchQuery(envelope) {
  if (!object(envelope) || !Array.isArray(envelope.nodes) || envelope.nodes.length !== 1
    || Object.keys(envelope).some(key => !['schemaVersion', 'name', 'nodes', 'edges', 'parameters'].includes(key))
    || (envelope.schemaVersion !== undefined && envelope.schemaVersion !== 'file-dag-v7')
    || (envelope.edges !== undefined && (!Array.isArray(envelope.edges) || envelope.edges.length !== 0))) throw new TypeError('Unsupported Workbench query envelope')
  const node = envelope.nodes[0]
  if (!object(node) || node.kind !== 'JDBC_SOURCE' || Object.keys(node).some(key => !['id', 'kind', 'label', 'config'].includes(key))
    || !object(node.config) || Object.keys(node.config).some(key => !['datasourceId', 'datasourceName', 'dbType', 'schemaName', 'sourceMode', 'querySql'].includes(key))
    || node.config.sourceMode !== 'QUERY' || typeof node.config.querySql !== 'string' || !node.config.querySql.trim()
    || node.config.querySql.length > 16384) throw new TypeError('Unsupported Workbench query envelope')
  // Legacy envelopes can carry a session-only catalog or schema that QUERY cannot replay.
  if ((node.config.schemaName != null && node.config.schemaName !== '')
    || (node.config.dbType != null && !/^(MYSQL|POSTGRESQL)$/i.test(node.config.dbType))) {
    throw new TypeError('Unsupported Workbench query scope')
  }
  const id = node.config.datasourceId == null || node.config.datasourceId === '' ? null : Number(node.config.datasourceId)
  if (id != null && (!Number.isSafeInteger(id) || id < 1)) throw new TypeError('Unsupported Workbench query binding')
  if (id == null && typeof node.config.dataSourceRef !== 'string') throw new TypeError('Unsupported Workbench query binding')
  if ('parameters' in envelope && (!Array.isArray(envelope.parameters) || runParameterSchemaError({ parameters: envelope.parameters }))) {
    throw new TypeError('Unsupported Workbench query parameters')
  }
  const draft = emptyDraft()
  draft.name = typeof envelope.name === 'string' ? envelope.name : ''
  draft.source = { ...draft.source, ...(id != null ? { dataSourceId: id, bindingMode: 'ID' } : { dataSourceId: null, dataSourceRef: node.config.dataSourceRef, bindingMode: 'REF' }),
    sourceMode: 'QUERY', querySql: node.config.querySql, schema: '', table: '', whereCondition: '', watermarkMode: '', watermarkColumns: [], deleteFlagColumn: '' }
  draft.chain = { enabled: true, steps: [emptyChainStep('MAP')] }
  draft.chain.steps[0].config.mappings = []
  draft.sink = { ...draft.sink, dataSourceId: id, bindingMode: id == null ? 'REF' : 'ID', dataSourceRef: id == null ? node.config.dataSourceRef : '' }
  draft.parameters = Array.isArray(envelope.parameters) ? cloneJson(envelope.parameters) : []
  return draft
}

export function readDraft(flow) {
  if (flow?.definition !== undefined && !canEditDefinition(flow.definition)) throw new TypeError('Unsupported flow definition')
  const draft = emptyDraft()
  if (Array.isArray(flow?.definition?.parameters)) draft.parameters = cloneJson(flow.definition.parameters)
  if (isFileDagDefinition(flow?.definition)) {
    draft.name = flow.name || ''
    draft.description = flow.description || ''
    const primarySource = flow.definition.nodes.find(node => isAnyDagSource(node?.kind))
    draft.sourceKind = primarySource?.kind || 'FILE_SOURCE'
    draft.dag = { enabled: true, definition: cloneJson(flow.definition) }
    return draft
  }
  if (flow?.definition?.protocolVersion === 2) {
    const chainDraft = readChainDraft(flow, draft)
    chainDraft.chain = { enabled: true, steps: chainDraft.chain.steps }
    return chainDraft
  }
  draft.name = flow?.name || ''
  draft.description = flow?.description || ''
  if (flow?.definition?.nodes?.length === 3 && flow.definition.edges?.length === 2
    && (flow.definition.nodes.some((node, index) => node.id !== ['source', 'mapping', 'sink'][index])
      || flow.definition.edges.some((edge, index) => edge.id !== edges[index].id))) draft.legacyDefinition = cloneJson(flow.definition)
  for (const node of flow?.definition?.nodes || []) {
    if (known.source.includes(node.kind)) {
      draft.sourceKind = node.kind
      const config = node.kind === 'HTTP_SOURCE' ? draft.httpSource : node.kind === 'FILE_SOURCE' ? draft.fileSource : draft.source
      Object.assign(config, cloneJson(node.config || {}))
      if (node.kind === 'JDBC_SOURCE') {
        config.bindingMode = bindingModeOf(node.config)
        if (config.sourceMode !== 'QUERY') {
          delete config.sourceMode
          delete config.querySql
        } else {
          for (const key of ['schema', 'table', 'whereCondition', 'watermarkMode', 'watermarkColumns', 'deleteFlagColumn']) delete config[key]
        }
      }
    }
    if (node.kind === 'JDBC_SINK') {
      Object.assign(draft.sink, cloneJson(node.config || {}))
      draft.sink.bindingMode = bindingModeOf(node.config)
    }
    if (node.kind === 'MAP') draft.mappings = cloneJson(node.config?.mappings || [])
  }
  return draft
}

export function draftPayload(draft) {
  if (draft?.dag?.enabled) {
    if (!fileDagOrder(draft.dag.definition)) throw new TypeError('Unsupported file DAG definition')
    const definition = cloneJson(draft.dag.definition)
    // A JDBC node still carries exactly one binding key after a DAG child edit.
    for (const node of definition.nodes || []) {
      if (!['JDBC_SOURCE', 'JDBC_SINK'].includes(node?.kind) || !object(node.config)) continue
      if (bindingModeOf(node.config) === 'REF') delete node.config.dataSourceId
      else delete node.config.dataSourceRef
    }
    // One source of truth: the draft-level schema wins when the editor has one.
    if (Array.isArray(draft.parameters)) definition.parameters = cloneJson(draft.parameters)
    return cloneJson({ name: draft.name, description: draft.description, definition })
  }
  if (draft?.chain?.enabled) return chainPayload(draft)
  if (draft?.sourceKind === 'JDBC_SOURCE' && (draft.source?.sourceMode === 'QUERY' || (typeof draft.source?.querySql === 'string' && draft.source.querySql !== ''))) {
    throw new TypeError('Query source requires a protocol-2 linear chain')
  }
  if (draft?.sinkKind === 'FILE_SINK') throw new TypeError('File output requires the protocol-2 file chain')
  const sourceKind = draft.sourceKind === undefined ? 'JDBC_SOURCE' : draft.sourceKind
  if (!known.source.includes(sourceKind)) throw new TypeError('Unsupported source kind')
  let sourceConfig = draft.source
  if (explicitSourceKinds.includes(sourceKind)) {
    const config = sourceKind === 'HTTP_SOURCE' ? draft.httpSource : draft.fileSource
    const diagnostic = sourceKind === 'HTTP_SOURCE' ? 'Unsupported HTTP source config' : 'Unsupported file source config'
    if (!object(config)) throw new TypeError(diagnostic)
    sourceConfig = Object.fromEntries(explicitSourceKeys[sourceKind].filter(key => key in config).map(key => [key, config[key]]))
    if (!canEditExplicitSource(sourceKind, sourceConfig)) throw new TypeError(diagnostic)
  } else if (object(draft.source)) sourceConfig = jdbcBindingConfig(draft.source, configKeys.source)
  const definition = draft.legacyDefinition ? cloneJson(draft.legacyDefinition) : {
    protocolVersion: 1,
    nodes: [{ id: 'source', kind: sourceKind }, { id: 'mapping', kind: 'MAP' }, { id: 'sink', kind: 'JDBC_SINK' }],
    edges
  }
  for (const node of definition.nodes) {
    if (known.source.includes(node.kind)) { node.kind = sourceKind; node.config = sourceConfig }
    else if (node.kind === 'MAP') node.config = { mappings: draft.mappings }
    else if (node.kind === 'JDBC_SINK') node.config = object(draft.sink) ? jdbcBindingConfig(draft.sink, configKeys.sink) : draft.sink
  }
  if (!canEditLegacyDefinition(definition)) throw new TypeError('Unsupported legacy definition')
  if (Array.isArray(draft.parameters)) definition.parameters = cloneJson(draft.parameters)
  return cloneJson({
    name: draft.name, description: draft.description,
    definition
  })
}

export function immutableBody(value) {
  const freeze = object => {
    if (object && typeof object === 'object') {
      Object.values(object).forEach(freeze)
      Object.freeze(object)
    }
    return object
  }
  return freeze(cloneJson(value))
}

export function idempotencyKey() {
  const bytes = new Uint8Array(16)
  globalThis.crypto.getRandomValues(bytes)
  return `etl-${Array.from(bytes, byte => byte.toString(16).padStart(2, '0')).join('')}`
}

export function errorStatus(error) {
  const status = error?.response?.status ?? error?.payload?.code ?? error?.code
  return Number.isInteger(Number(status)) ? Number(status) : null
}

export function uncertainFailure(error) {
  const status = errorStatus(error)
  return status === null || status === 408 || status >= 500
}

/** Keep the server's semantic diagnostic (ETL_* or translated text), including field errors. */
export function errorText(error, fallback) {
  const payload = error?.response?.data || error?.payload
  const message = payload?.message || error?.message || fallback
  const fields = payload?.errors || error?.fieldErrors
  return fields ? `${message}\n${JSON.stringify(fields)}` : message
}

// ---------------------------------------------------------------- run parameters

/** Mirrors the server's declaration rules; anything not listed here is rejected. */
export const runParameterTypes = Object.freeze(['STRING', 'INT64', 'DECIMAL', 'BOOLEAN'])
export const runParameterSensitiveNames = Object.freeze([
  'password', 'passwd', 'pwd', 'secret', 'clientsecret', 'credentials', 'credential', 'username',
  'token', 'accesstoken', 'refreshtoken', 'apikey', 'accesskey', 'secretkey', 'privatekey',
  'url', 'jdbcurl', 'connectionurl', 'connectionstring'
])
const runParameterNamePattern = /^[A-Za-z_][A-Za-z0-9_]{0,63}$/
const int64Pattern = /^-?(?:0|[1-9][0-9]*)$/
const decimalPattern = /^-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?$/
const int64Minimum = -9223372036854775808n
const int64Maximum = 9223372036854775807n
const maxDecimalPrecision = 38
const maxStringLength = 4096

export function runParameterSensitive(name) {
  return typeof name === 'string' && runParameterSensitiveNames.includes(name.replace(/[_-]/g, '').toLowerCase())
}

/** A version needs the run dialog when its frozen definition declares any parameter. */
export function requiresRunParameters(definition) {
  return Array.isArray(definition?.parameters) && definition.parameters.length > 0
}

function declarationField(type) {
  const allowed = new Set(['name', 'type', 'required', 'default', 'nullable'])
  if (type === 'STRING') allowed.add('maxLength')
  if (type === 'INT64' || type === 'DECIMAL') { allowed.add('min'); allowed.add('max') }
  if (type === 'DECIMAL') { allowed.add('precision'); allowed.add('scale') }
  return allowed
}

function exactInt64(text) {
  if (typeof text !== 'string' || text.length > 20 || !int64Pattern.test(text)) return null
  try { return BigInt(text) } catch { return null }
}

function exactDecimal(text) {
  if (typeof text !== 'string' || !text.length || text.length > 40 || !decimalPattern.test(text)) return null
  const [whole, fraction = ''] = text.replace(/^-/, '').split('.')
  const digits = (whole + fraction).replace(/^0+/, '')
  return { negative: text.startsWith('-'), digits: digits || '0', scale: fraction.length,
    precision: (digits || '0').length }
}

/** Compare two exact decimal descriptors without ever materialising a double. */
function compareDecimal(left, right) {
  const scale = Math.max(left.scale, right.scale)
  const pad = (value, target) => value.digits + '0'.repeat(target - value.scale)
  const a = BigInt((left.negative ? '-' : '') + pad(left, scale))
  const b = BigInt((right.negative ? '-' : '') + pad(right, scale))
  return a === b ? 0 : a < b ? -1 : 1
}

function declarationNumber(parameter, field, minimum, maximum) {
  const value = parameter?.[field]
  if (!Number.isInteger(value) || value < minimum || value > maximum) return null
  return value
}

/**
 * Validates one frozen parameter schema. Returns the first declaration defect, or null.
 * Kept separate from value resolution so an unschedulable definition is visible on its own.
 */
export function runParameterSchemaError(definition) {
  const declared = definition?.parameters
  if (declared === undefined) return null
  if (!Array.isArray(declared) || declared.length > 64) return 'ETL_PARAMETER_SCHEMA'
  const names = new Set()
  for (const parameter of declared) {
    if (!object(parameter) || typeof parameter.type !== 'string' || !runParameterTypes.includes(parameter.type)) {
      return 'ETL_PARAMETER_SCHEMA'
    }
    const allowed = declarationField(parameter.type)
    if (Object.keys(parameter).some(key => !allowed.has(key))) return 'ETL_PARAMETER_SCHEMA'
    if (typeof parameter.name !== 'string' || !runParameterNamePattern.test(parameter.name)) return 'ETL_PARAMETER_SCHEMA'
    if (names.has(parameter.name)) return 'ETL_PARAMETER_DUPLICATE'
    names.add(parameter.name)
    if (runParameterSensitive(parameter.name)) return 'ETL_PARAMETER_SENSITIVE'
    if (parameter.required !== undefined && typeof parameter.required !== 'boolean') return 'ETL_PARAMETER_SCHEMA'
    if (parameter.nullable !== undefined && typeof parameter.nullable !== 'boolean') return 'ETL_PARAMETER_SCHEMA'
    if (parameter.type === 'DECIMAL') {
      const precision = declarationNumber(parameter, 'precision', 1, maxDecimalPrecision)
      const scale = declarationNumber(parameter, 'scale', 0, precision === null ? 0 : precision)
      if (precision === null || scale === null) return 'ETL_PARAMETER_SCHEMA'
    }
    if (parameter.type === 'STRING' && parameter.maxLength !== undefined
      && declarationNumber(parameter, 'maxLength', 1, maxStringLength) === null) return 'ETL_PARAMETER_SCHEMA'
  }
  return null
}

/**
 * Resolves override values against the frozen schema with the server's precedence:
 * explicit override, then declared default, then absent for a non-required parameter.
 * INT64 and DECIMAL are validated and returned as strings so an exact value never passes
 * through a JavaScript number.
 */
export function validateRunParameters(schema, overrides) {
  const definition = Array.isArray(schema) ? { parameters: schema } : schema
  const declarationError = runParameterSchemaError(definition)
  if (declarationError) return { ok: false, errors: [{ name: '', code: declarationError }], values: {} }
  const declared = Array.isArray(definition?.parameters) ? definition.parameters : []
  if (overrides !== undefined && overrides !== null && !object(overrides)) {
    return { ok: false, errors: [{ name: '', code: 'ETL_PARAMETER_SCHEMA' }], values: {} }
  }
  const supplied = overrides || {}
  const errors = []
  const values = {}
  const known = new Set(declared.map(parameter => parameter.name))
  for (const name of Object.keys(supplied)) {
    if (!known.has(name)) errors.push({ name, code: 'ETL_PARAMETER_UNKNOWN' })
  }
  for (const parameter of declared) {
    const name = parameter.name
    const nullable = parameter.nullable === true
    let value
    if (Object.prototype.hasOwnProperty.call(supplied, name)) value = supplied[name]
    else if (Object.prototype.hasOwnProperty.call(parameter, 'default')) value = parameter.default
    else if (parameter.required === true) { errors.push({ name, code: 'ETL_PARAMETER_REQUIRED' }); continue }
    else continue
    if (value === null || value === undefined) {
      if (!nullable) { errors.push({ name, code: 'ETL_PARAMETER_TYPE' }); continue }
      values[name] = null
      continue
    }
    if (parameter.type === 'BOOLEAN') {
      if (typeof value !== 'boolean') { errors.push({ name, code: 'ETL_PARAMETER_TYPE' }); continue }
      values[name] = value
      continue
    }
    if (typeof value !== 'string') { errors.push({ name, code: 'ETL_PARAMETER_TYPE' }); continue }
    if (parameter.type === 'STRING') {
      const maximum = parameter.maxLength === undefined ? maxStringLength : parameter.maxLength
      if (value.length > maximum) { errors.push({ name, code: 'ETL_PARAMETER_RANGE' }); continue }
      // Control characters would corrupt downstream SQL/JSON; that is a type defect, not a range one.
      if ([...value].some(character => character.charCodeAt(0) < 32 || character.charCodeAt(0) === 127)) {
        errors.push({ name, code: 'ETL_PARAMETER_TYPE' }); continue
      }
      values[name] = value
      continue
    }
    if (parameter.type === 'INT64') {
      const exact = exactInt64(value)
      if (exact === null) { errors.push({ name, code: 'ETL_PARAMETER_TYPE' }); continue }
      if (exact < int64Minimum || exact > int64Maximum) { errors.push({ name, code: 'ETL_PARAMETER_RANGE' }); continue }
      if (parameter.min !== undefined && exact < BigInt(parameter.min)) { errors.push({ name, code: 'ETL_PARAMETER_RANGE' }); continue }
      if (parameter.max !== undefined && exact > BigInt(parameter.max)) { errors.push({ name, code: 'ETL_PARAMETER_RANGE' }); continue }
      values[name] = value
      continue
    }
    const exact = exactDecimal(value)
    if (exact === null) { errors.push({ name, code: 'ETL_PARAMETER_TYPE' }); continue }
    const precision = parameter.precision === undefined ? maxDecimalPrecision : parameter.precision
    const scale = parameter.scale === undefined ? Math.max(exact.scale, 0) : parameter.scale
    if (exact.scale > scale || exact.precision - exact.scale > precision - scale) {
      errors.push({ name, code: 'ETL_PARAMETER_RANGE' }); continue
    }
    if (parameter.min !== undefined) {
      const floor = exactDecimal(parameter.min)
      if (floor === null || compareDecimal(exact, floor) < 0) { errors.push({ name, code: 'ETL_PARAMETER_RANGE' }); continue }
    }
    if (parameter.max !== undefined) {
      const ceiling = exactDecimal(parameter.max)
      if (ceiling === null || compareDecimal(exact, ceiling) > 0) { errors.push({ name, code: 'ETL_PARAMETER_RANGE' }); continue }
    }
    values[name] = value
  }
  return errors.length ? { ok: false, errors, values: {} } : { ok: true, errors: [], values }
}

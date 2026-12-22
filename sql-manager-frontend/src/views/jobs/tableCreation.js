// Absence (not a third persisted mode) is the legacy contract. Metadata here is
// only for editor feedback; the server plans against the authorized projection.
const validName = (value, dialect) => typeof value === 'string' && /^[\p{L}_][\p{L}\p{Nd}_]*$/u.test(value)
  && [...value].length <= 64 && (dialect !== 'POSTGRESQL' || new TextEncoder().encode(value).length <= 63)
const uniqueNames = (names, dialect) => names.every(name => validName(name, dialect))
  && new Set(names.map(name => name.toLowerCase())).size === names.length

export function tableCreationError(config, dialect) {
  // Vue tracks `in` on a reactive config, including the first opt-in.
  if (!config || !('tableCreation' in config)) return ''
  const policy = config.tableCreation
  if (!policy || !['BEFORE_PUBLISH', 'ON_RUN'].includes(policy.mode) || Object.keys(policy).length !== 2
    || !Array.isArray(policy.primaryKeys) || !policy.primaryKeys.length || policy.primaryKeys.length > 16
    || !uniqueNames(policy.primaryKeys, dialect)) return 'dfTableCreation.keysInvalid'
  if (typeof config.schema !== 'string' || !config.schema.trim() || !validName(config.table, dialect)
    || (!(Number.isSafeInteger(config.dataSourceId) && config.dataSourceId > 0)
      && !(typeof config.dataSourceRef === 'string' && config.dataSourceRef.trim()))) return 'dfTableCreation.targetInvalid'
  return ''
}

export function setTableCreation(config, policy) {
  if (policy === null) delete config.tableCreation
  else config.tableCreation = policy
}

/** An inconsistent or partial response must never unlock a write. */
export function matchesTablePlan(result, nodeId, config, created = false) {
  const policy = config?.tableCreation
  if (!policy || !result || result.nodeId !== nodeId || result.mode !== policy.mode
    || !['MYSQL', 'POSTGRESQL'].includes(result.dialect) || tableCreationError(config, result.dialect)
    || result.namespace !== config.schema || result.table !== config.table
    || result.created !== created || typeof result.exists !== 'boolean' || (created && !result.exists)
    || typeof result.planHash !== 'string' || !/^[a-f0-9]{64}$/.test(result.planHash)
    || typeof result.ddl !== 'string' || (!result.exists && !result.ddl.trim())
    || !Array.isArray(result.primaryKeys) || result.primaryKeys.length !== policy.primaryKeys.length
    || !Array.isArray(result.columns) || !result.columns.length
    || !result.columns.every(col => col && typeof col.type === 'string' && col.type.trim() && typeof col.nullable === 'boolean')
    || !uniqueNames(result.columns.map(col => col.name), result.dialect)) return false
  return policy.primaryKeys.every((name, i) => name === result.primaryKeys[i]
    && result.columns.some(column => column.name === name && !column.nullable))
}

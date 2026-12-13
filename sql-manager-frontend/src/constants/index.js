/**
 * 全局业务常量与字典。
 *
 * 所有展示文字均通过调用方传入的 t() 解析，数值和枚举值保持与后端协议一致。
 */

const DB_TYPES = ['MYSQL', 'ORACLE', 'POSTGRESQL', 'HIGHGO', 'DAMENG', 'SQLSERVER', 'KINGBASE', 'OPENGAUSS', 'ANTDB', 'POLARDB_PG', 'OCEANBASE', 'TIDB', 'GBASE8A', 'GBASE8S', 'OSCAR', 'GREENPLUM', 'DORIS', 'STARROCKS', 'HOLOGRES', 'CLICKHOUSE', 'TRINO', 'HIVE', 'CASSANDRA', 'TDENGINE', 'MONGODB', 'ELASTICSEARCH', 'HBASE', 'NEO4J', 'INFLUXDB']
const DB_TYPE_MESSAGE_KEYS = {
  MYSQL: 'database.mysql',
  ORACLE: 'database.oracle',
  POSTGRESQL: 'database.postgresql',
  HIGHGO: 'database.highgo',
  DAMENG: 'database.dameng',
  SQLSERVER: 'database.sqlserver',
  KINGBASE: 'database.kingbase',
  OPENGAUSS: 'database.opengauss',
  ANTDB: 'database.antdb',
  POLARDB_PG: 'database.polardbPg',
  OCEANBASE: 'database.oceanbase',
  TIDB: 'database.tidb',
  GBASE8A: 'database.gbase8a',
  GBASE8S: 'database.gbase8s',
  OSCAR: 'database.oscar',
  GREENPLUM: 'database.greenplum',
  DORIS: 'database.doris',
  STARROCKS: 'database.starrocks',
  HOLOGRES: 'database.hologres',
  CLICKHOUSE: 'database.clickhouse',
  TRINO: 'database.trino',
  HIVE: 'database.hive',
  CASSANDRA: 'database.cassandra',
  TDENGINE: 'database.tdengine',
  MONGODB: 'database.mongodb',
  ELASTICSEARCH: 'database.elasticsearch',
  HBASE: 'database.hbase',
  NEO4J: 'database.neo4j',
  INFLUXDB: 'database.influxdb'
}

export function getDbTypeOptions(t) {
  return DB_TYPES.map(value => ({ label: dbTypeLabel(value, t), value }))
}

const DB_TYPE_GROUPS = [
  { key: 'database.groups.common', types: ['MYSQL', 'POSTGRESQL', 'ORACLE', 'SQLSERVER'] },
  { key: 'database.groups.domestic', types: ['KINGBASE', 'OPENGAUSS', 'DAMENG', 'HIGHGO', 'OCEANBASE', 'TIDB', 'POLARDB_PG', 'ANTDB', 'GBASE8A', 'OSCAR'] },
  { key: 'database.groups.warehouse', types: ['GREENPLUM', 'DORIS', 'STARROCKS', 'HOLOGRES', 'CLICKHOUSE', 'TRINO', 'HIVE'] },
  { key: 'database.groups.nosql', types: ['MONGODB', 'ELASTICSEARCH', 'NEO4J', 'HBASE', 'CASSANDRA', 'TDENGINE', 'INFLUXDB'] }
]

export function getGroupedDbTypeOptions(t) {
  return DB_TYPE_GROUPS.map(group => ({
    label: typeof t === 'function' ? t(group.key) : group.key,
    options: group.types.map(value => ({ label: dbTypeLabel(value, t), value }))
  }))
}

export function dbTypeLabel(value, t) {
  const key = DB_TYPE_MESSAGE_KEYS[value]
  return key && typeof t === 'function' ? t(key) : value
}

/** 数据库类型 -> 默认端口映射（新增数据源时自动填充） */
export const DB_DEFAULT_PORTS = {
  MYSQL: 3306,
  ORACLE: 1521,
  POSTGRESQL: 5432,
  HIGHGO: 5866,
  DAMENG: 5236,
  SQLSERVER: 1433,
  KINGBASE: 54321,
  OPENGAUSS: 8000,
  ANTDB: 5432,
  POLARDB_PG: 5432,
  OCEANBASE: 2881,
  TIDB: 4000,
  GBASE8A: 5258,
  GBASE8S: 9088,
  OSCAR: 2003,
  GREENPLUM: 5432,
  DORIS: 9030,
  STARROCKS: 9030,
  HOLOGRES: 80,
  CLICKHOUSE: 8123,
  TRINO: 8080,
  HIVE: 10000,
  CASSANDRA: 9042,
  TDENGINE: 6041,
  MONGODB: 27017,
  ELASTICSEARCH: 9200,
  HBASE: 8080,
  NEO4J: 7687,
  INFLUXDB: 8086
}

/**
 * 数据库能力级别（DBX-07）。
 *
 * 级别口径见 docs/DBX-06-DRIVER-MATRIX.md：L1 = 连接 + 元数据 + 目标 DDL 已在真实实例上执行；
 * L2 = 数据迁移 + 独立读回；L3 = 断点续传/增量等完整迁移能力。
 *
 * `VERIFIED` 表示已有真实实例证据；`RESEARCHED` 表示仅登记与代码路径，界面上必须与已验证区分，
 * 不能显示成“已支持”。
 */
export const DB_CAPABILITY = {
  MYSQL: { level: 'L3', status: 'VERIFIED' },
  POSTGRESQL: { level: 'L3', status: 'VERIFIED' },
  HIGHGO: { level: 'L1', status: 'RESEARCHED' },
  DAMENG: { level: 'L1', status: 'RESEARCHED' },
  ORACLE: { level: 'L1', status: 'RESEARCHED' },
  SQLSERVER: { level: 'L1', status: 'RESEARCHED' },
  KINGBASE: { level: 'L1', status: 'VERIFIED' },
  OPENGAUSS: { level: 'L1', status: 'VERIFIED' },
  POLARDB_PG: { level: 'L1', status: 'VERIFIED' },
  TIDB: { level: 'L1', status: 'VERIFIED' },
  ANTDB: { level: 'L1', status: 'RESEARCHED' },
  OCEANBASE: { level: 'L1', status: 'VERIFIED' },
  GBASE8A: { level: 'L1', status: 'RESEARCHED' },
  GBASE8S: { level: 'L1', status: 'RESEARCHED' },
  OSCAR: { level: 'L1', status: 'RESEARCHED' },
  GREENPLUM: { level: 'L1', status: 'VERIFIED' },
  DORIS: { level: 'L1', status: 'VERIFIED' },
  STARROCKS: { level: 'L1', status: 'VERIFIED' },
  CLICKHOUSE: { level: 'L1', status: 'VERIFIED' },
  TRINO: { level: 'L1', status: 'VERIFIED' },
  HIVE: { level: 'L1', status: 'VERIFIED' },
  CASSANDRA: { level: 'L1', status: 'VERIFIED' },
  TDENGINE: { level: 'L1', status: 'VERIFIED' },
  MONGODB: { level: 'L2', status: 'VERIFIED' },
  ELASTICSEARCH: { level: 'L2', status: 'VERIFIED' },
  HBASE: { level: 'L1', status: 'VERIFIED' },
  NEO4J: { level: 'L2', status: 'VERIFIED' },
  INFLUXDB: { level: 'L1', status: 'VERIFIED' },
  HOLOGRES: { level: 'L1', status: 'RESEARCHED' }
}

export function dbCapability(value) {
  return DB_CAPABILITY[value] || { level: 'L1', status: 'RESEARCHED' }
}

/** 任务状态（与后端状态字典一致） */
export const TASK_STATUS = {
  PENDING: 1,
  RUNNING: 2,
  COMPLETED: 3,
  FAILED: 4,
  PAUSED: 5,
  CANCELLED: 6,
  QUEUED: 7,
  CANCELLING: 8
}

const TASK_STATUS_KEYS = {
  [TASK_STATUS.PENDING]: 'task.status.pending',
  [TASK_STATUS.RUNNING]: 'task.status.running',
  [TASK_STATUS.COMPLETED]: 'task.status.completed',
  [TASK_STATUS.FAILED]: 'task.status.failed',
  [TASK_STATUS.PAUSED]: 'task.status.paused',
  [TASK_STATUS.CANCELLED]: 'task.status.cancelled',
  [TASK_STATUS.QUEUED]: 'task.status.queued',
  [TASK_STATUS.CANCELLING]: 'task.status.cancelling'
}

export function taskStatusKey(status) {
  return TASK_STATUS_KEYS[status] || 'task.status.unknown'
}

export function taskStatusLabel(status, t) {
  const key = taskStatusKey(status)
  return typeof t === 'function' ? t(key) : key
}

/** 任务状态 -> Element Plus el-tag 颜色类型 */
export function taskStatusTagType(status) {
  const map = {
    [TASK_STATUS.PENDING]: 'info',
    [TASK_STATUS.RUNNING]: 'primary',
    [TASK_STATUS.COMPLETED]: 'success',
    [TASK_STATUS.FAILED]: 'danger',
    [TASK_STATUS.PAUSED]: 'warning',
    [TASK_STATUS.CANCELLED]: 'info',
    [TASK_STATUS.QUEUED]: 'info',
    [TASK_STATUS.CANCELLING]: 'warning'
  }
  return map[status] || 'info'
}

const MIGRATE_MODES = [
  { value: 1, key: 'migration.mode.structure' },
  { value: 2, key: 'migration.mode.data' },
  { value: 3, key: 'migration.mode.all' }
]

export function getMigrateModeOptions(t) {
  return MIGRATE_MODES.map(({ value, key }) => ({ value, label: t(key) }))
}

export function migrateModeLabel(mode, t) {
  const item = MIGRATE_MODES.find(candidate => candidate.value === mode)
  return item ? (typeof t === 'function' ? t(item.key) : item.key) : '-'
}

const CREATE_TABLE_STRATEGIES = [
  { value: 1, key: 'migration.strategy.auto' },
  { value: 2, key: 'migration.strategy.overwrite' },
  { value: 3, key: 'migration.strategy.skip' },
  { value: 4, key: 'migration.strategy.ifNotExists' }
]

export function getCreateTableStrategyOptions(t) {
  return CREATE_TABLE_STRATEGIES.map(({ value, key }) => ({ value, label: t(key) }))
}

export function createTableStrategyLabel(strategy, t) {
  const item = CREATE_TABLE_STRATEGIES.find(candidate => candidate.value === strategy)
    || CREATE_TABLE_STRATEGIES[0]
  return typeof t === 'function' ? t(item.key) : item.key
}

const CONFLICT_STRATEGIES = [
  { value: 1, key: 'migration.conflict.skip' },
  { value: 2, key: 'migration.conflict.overwrite' },
  { value: 3, key: 'migration.conflict.error' }
]

export function getConflictStrategyOptions(t) {
  return CONFLICT_STRATEGIES.map(({ value, key }) => ({ value, label: t(key) }))
}

/**
 * 迁移失败原因分类保留稳定键。原始驱动错误仅用于匹配，展示文本由当前语言解析。
 */
export function classifyMigrationError(lastError) {
  const text = String(lastError || '')
  const has = (...keywords) => keywords.some(keyword => text.includes(keyword))

  if (text.includes('40006') || text.includes('40007') || has('断点', '不兼容', '续传位点')) {
    return {
      categoryKey: 'task.diagnosis.checkpoint.category',
      adviceKey: 'task.diagnosis.checkpoint.advice'
    }
  }
  if (has('连接', '超时', 'timed out', 'timedout', 'timeout', 'Timeout',
    'Communications link', 'connection refused', 'Connection refused',
    '拒绝连接', 'ORA-12170', 'ORA-12541', 'ORA-03113', 'ORA-03114', 'socket', '未知主机')) {
    return {
      categoryKey: 'task.diagnosis.connection.category',
      adviceKey: 'task.diagnosis.connection.advice'
    }
  }
  if (has('类型', '转换', '无效的', '无效 UTF8', '字符集', 'ORA-01861', 'ORA-01722',
    'ORA-01401', 'ORA-12899', '数值溢出', 'BLOB', 'CLOB', 'precision', '超出范围', 'beyond')) {
    return {
      categoryKey: 'task.diagnosis.data.category',
      adviceKey: 'task.diagnosis.data.advice'
    }
  }
  if (has('已存在', '不存在', 'not exists', 'does not exist', 'ORA-00942', 'ORA-01031',
    'duplicate', '重复表', 'DDL', 'syntax', '语法', '权限不足', 'constraint', '约束', '唯一键')) {
    return {
      categoryKey: 'task.diagnosis.ddl.category',
      adviceKey: 'task.diagnosis.ddl.advice'
    }
  }
  return { categoryKey: '', adviceKey: '' }
}

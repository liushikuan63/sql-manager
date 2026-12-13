import { DB_DEFAULT_PORTS } from '@/constants'

const SCHEME_TO_DB_TYPE = {
  mysql: 'MYSQL',
  mariadb: 'MYSQL',
  postgresql: 'POSTGRESQL',
  postgres: 'POSTGRESQL',
  highgo: 'HIGHGO',
  dm: 'DAMENG',
  kingbase8: 'KINGBASE',
  kingbase: 'KINGBASE',
  opengauss: 'OPENGAUSS',
  antdb: 'ANTDB',
  polardb: 'POLARDB_PG',
  oceanbase: 'OCEANBASE',
  gbase: 'GBASE8A',
  oscar: 'OSCAR',
  clickhouse: 'CLICKHOUSE',
  trino: 'TRINO',
  hive2: 'HIVE',
  hive: 'HIVE',
  taos: 'TDENGINE',
  'taos-rs': 'TDENGINE',
  mongodb: 'MONGODB',
  'mongodb+srv': 'MONGODB',
  bolt: 'NEO4J',
  neo4j: 'NEO4J'
}

/**
 * 解析常见 JDBC URL 或数据库连接串，提取 dbType、host、port、dbName。
 * 无法识别时返回 null，不抛异常。
 */
export function parseConnectionUrl(raw) {
  if (typeof raw !== 'string') return null
  const input = raw.trim()
  if (!input) return null

  // 1) Oracle thin: jdbc:oracle:thin:@//host:port/service 或 jdbc:oracle:thin:@host:port:sid
  const oracleMatch = input.match(/^jdbc:oracle:thin:@(?:\/\/)?([^:/?#]+)(?::(\d+))?(?:[/:]([^?;#\s]+))?/i)
  if (oracleMatch) {
    return {
      dbType: 'ORACLE',
      host: oracleMatch[1],
      port: oracleMatch[2] ? Number(oracleMatch[2]) : DB_DEFAULT_PORTS.ORACLE,
      dbName: oracleMatch[3] || ''
    }
  }

  // 2) SQL Server: jdbc:sqlserver://host:port;databaseName=db
  const sqlServerMatch = input.match(/^jdbc:sqlserver:\/\/([^:;/?#\s]+)(?::(\d+))?(.*)$/i)
  if (sqlServerMatch) {
    const rest = sqlServerMatch[3] || ''
    const dbMatch = rest.match(/(?:databaseName|database)=([^;\s]+)/i)
    return {
      dbType: 'SQLSERVER',
      host: sqlServerMatch[1],
      port: sqlServerMatch[2] ? Number(sqlServerMatch[2]) : DB_DEFAULT_PORTS.SQLSERVER,
      dbName: dbMatch ? dbMatch[1] : ''
    }
  }

  // 3) 通用标准形态: [jdbc:]<scheme>://[user:pass@]host[:port][/dbName][?params]
  const genericMatch = input.match(/^(?:jdbc:)?([a-z0-9_+-]+):\/\/(?:[^@/\s]+@)?([^:/?#\s]+)(?::(\d+))?(?:\/([^?;#\s]*))?/i)
  if (!genericMatch) return null

  const scheme = genericMatch[1].toLowerCase()
  const dbType = SCHEME_TO_DB_TYPE[scheme]
  if (!dbType) return null

  return {
    dbType,
    host: genericMatch[2],
    port: genericMatch[3] ? Number(genericMatch[3]) : (DB_DEFAULT_PORTS[dbType] || 3306),
    dbName: genericMatch[4] || ''
  }
}

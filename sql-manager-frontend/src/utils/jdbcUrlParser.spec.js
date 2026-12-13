import { describe, expect, it } from 'vitest'
import { parseConnectionUrl } from './jdbcUrlParser'

describe('parseConnectionUrl', () => {
  it('parses MySQL and PostgreSQL JDBC URLs', () => {
    expect(parseConnectionUrl('jdbc:mysql://10.0.0.8:3307/orders_db?useSSL=false')).toEqual({
      dbType: 'MYSQL',
      host: '10.0.0.8',
      port: 3307,
      dbName: 'orders_db'
    })
    expect(parseConnectionUrl('jdbc:postgresql://pg.internal/analytics')).toEqual({
      dbType: 'POSTGRESQL',
      host: 'pg.internal',
      port: 5432,
      dbName: 'analytics'
    })
  })

  it('parses Oracle thin and SQL Server JDBC URLs', () => {
    expect(parseConnectionUrl('jdbc:oracle:thin:@//192.168.1.20:1521/ORCLPDB1')).toEqual({
      dbType: 'ORACLE',
      host: '192.168.1.20',
      port: 1521,
      dbName: 'ORCLPDB1'
    })
    expect(parseConnectionUrl('jdbc:sqlserver://mssql.local:1433;databaseName=erp_prod;encrypt=false')).toEqual({
      dbType: 'SQLSERVER',
      host: 'mssql.local',
      port: 1433,
      dbName: 'erp_prod'
    })
  })

  it('parses domestic and NoSQL URLs and rejects invalid input', () => {
    expect(parseConnectionUrl('jdbc:kingbase8://kb.local:54321/testdb')).toEqual({
      dbType: 'KINGBASE',
      host: 'kb.local',
      port: 54321,
      dbName: 'testdb'
    })
    expect(parseConnectionUrl('mongodb://user:pass@mongo.local:27017/events')).toEqual({
      dbType: 'MONGODB',
      host: 'mongo.local',
      port: 27017,
      dbName: 'events'
    })
    expect(parseConnectionUrl('not-a-url')).toBeNull()
    expect(parseConnectionUrl('')).toBeNull()
  })
})

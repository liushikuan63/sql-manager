package com.sqlmanager.common.dialect;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Central database product registry (DBX-06).
 *
 * <p>Adding a same-family product should be one entry here plus the driver on the runtime
 * classpath; adding a cross-family product must declare its own family explicitly. The registry
 * separates "known product" from "accepted data source type": planned DBX products are visible for
 * documentation/tests but remain rejected by the data-source validator until a real-instance
 * verification level is reached.
 */
public final class DatabaseProductRegistry {

    private static final Map<String, DatabaseProduct> PRODUCTS;

    static {
        Map<String, DatabaseProduct> map = new LinkedHashMap<>();
        add(map, new DatabaseProduct("MYSQL", DatabaseDialectFamily.MYSQL,
                "com.mysql.cj.jdbc.Driver", "mysql", 3306, true, true,
                DatabaseProduct.Verification.L3));
        add(map, new DatabaseProduct("POSTGRESQL", DatabaseDialectFamily.POSTGRESQL,
                "org.postgresql.Driver", "postgresql", 5432, true, true,
                DatabaseProduct.Verification.L3));
        add(map, new DatabaseProduct("ORACLE", DatabaseDialectFamily.ORACLE,
                "oracle.jdbc.OracleDriver", "oracle", 1521, false, true,
                DatabaseProduct.Verification.L1));
        add(map, new DatabaseProduct("HIGHGO", DatabaseDialectFamily.POSTGRESQL,
                "com.highgo.jdbc.Driver", "highgo", 5866, true, true,
                DatabaseProduct.Verification.L1));
        add(map, new DatabaseProduct("DAMENG", DatabaseDialectFamily.ORACLE,
                "dm.jdbc.driver.DmDriver", "dm", 5236, true, true,
                DatabaseProduct.Verification.L1));
        add(map, new DatabaseProduct("SQLSERVER", DatabaseDialectFamily.SQLSERVER,
                "com.microsoft.sqlserver.jdbc.SQLServerDriver", "sqlserver", 1433, true, true,
                DatabaseProduct.Verification.L1));

        // DBX-01 PostgreSQL family: KINGBASE / OPENGAUSS / POLARDB_PG reached real-instance L1;
        // ANTDB stays RESEARCHED until a real instance is verified.
        add(map, new DatabaseProduct("KINGBASE", DatabaseDialectFamily.POSTGRESQL,
                "com.kingbase8.Driver", "kingbase8", 54321, true, true,
                DatabaseProduct.Verification.L1));
        add(map, new DatabaseProduct("OPENGAUSS", DatabaseDialectFamily.POSTGRESQL,
                "org.postgresql.Driver", "postgresql", 8000, true, true,
                DatabaseProduct.Verification.L1));
        add(map, new DatabaseProduct("ANTDB", DatabaseDialectFamily.POSTGRESQL,
                "org.postgresql.Driver", "postgresql", 5432, true, true,
                DatabaseProduct.Verification.RESEARCHED));
        add(map, new DatabaseProduct("POLARDB_PG", DatabaseDialectFamily.POSTGRESQL,
                "org.postgresql.Driver", "postgresql", 5432, true, true,
                DatabaseProduct.Verification.L1));

        // DBX-02 MySQL / Oracle family: OCEANBASE / TIDB reached real-instance L1;
        // GBASE8A / GBASE8S / OSCAR stay RESEARCHED. Their vendor drivers are not bundled:
        // an administrator imports the vendor JAR from the driver management page.
        add(map, new DatabaseProduct("OCEANBASE", DatabaseDialectFamily.MYSQL,
                "com.oceanbase.jdbc.Driver", "oceanbase", 2881, true, true,
                DatabaseProduct.Verification.L1));
        add(map, new DatabaseProduct("TIDB", DatabaseDialectFamily.MYSQL,
                "com.mysql.cj.jdbc.Driver", "mysql", 4000, true, true,
                DatabaseProduct.Verification.L1));
        add(map, new DatabaseProduct("GBASE8A", DatabaseDialectFamily.MYSQL,
                "com.gbase.jdbc.Driver", "gbase", 5258, true, true,
                DatabaseProduct.Verification.RESEARCHED));
        add(map, new DatabaseProduct("GBASE8S", DatabaseDialectFamily.ANSI,
                "com.gbasedbt.jdbc.Driver", "gbasedbt-sqli", 9088, false, true,
                DatabaseProduct.Verification.RESEARCHED));
        add(map, new DatabaseProduct("OSCAR", DatabaseDialectFamily.ORACLE,
                "com.oscar.Driver", "oscar", 2003, false, true,
                DatabaseProduct.Verification.RESEARCHED));

        // DBX-03 analysis / warehouse candidates: catalogued, not enabled before real-instance tests.
        // CLICKHOUSE reached L1 on 23.8.16.16: real connection, metadata via system.columns,
        // MergeTree DDL, row copy and read-back. No transaction and no unique constraint, so a
        // sorting key is not a primary key and index migration is not offered.
        add(map, new DatabaseProduct("CLICKHOUSE", DatabaseDialectFamily.ANSI,
                "com.clickhouse.jdbc.ClickHouseDriver", "clickhouse", 8123, true, true,
                DatabaseProduct.Verification.L1));
        // DORIS reached L1 on 2.1.8 (FE+BE): real connection, metadata via COLUMNS.COLUMN_KEY
        // (UNI marks the unique-key model), OLAP DDL with UNIQUE KEY, row copy and read-back.
        add(map, new DatabaseProduct("DORIS", DatabaseDialectFamily.MYSQL,
                "com.mysql.cj.jdbc.Driver", "mysql", 9030, true, true,
                DatabaseProduct.Verification.L1));
        // STARROCKS reached L1 on 3.2.16: real connection, metadata via COLUMNS.COLUMN_KEY,
        // OLAP DDL with trailing PRIMARY KEY, row copy and read-back. Secondary indexes and
        // multi-statement transactions are not supported by the product.
        add(map, new DatabaseProduct("STARROCKS", DatabaseDialectFamily.MYSQL,
                "com.mysql.cj.jdbc.Driver", "mysql", 9030, true, true,
                DatabaseProduct.Verification.L1));
        add(map, new DatabaseProduct("GREENPLUM", DatabaseDialectFamily.POSTGRESQL,
                "org.postgresql.Driver", "postgresql", 5432, true, true,
                DatabaseProduct.Verification.L1));
        add(map, new DatabaseProduct("TRINO", DatabaseDialectFamily.ANSI,
                "io.trino.jdbc.TrinoDriver", "trino", 8080, false, true,
                DatabaseProduct.Verification.L1));

        // DBX-04 cloud warehouse / lakehouse candidates.
        // HIVE reached L1 on Apache Hive 4.0.0 (HiveServer2): real connection, JDBC metadata
        // (getColumns/getPrimaryKeys), DDL with STORED AS ORC, informational PRIMARY KEY
        // (DISABLE NOVALIDATE, not enforced) and row insert/read-back. No secondary indexes,
        // no multi-statement transaction.
        add(map, new DatabaseProduct("HIVE", DatabaseDialectFamily.ANSI,
                "org.apache.hive.jdbc.HiveDriver", "hive2", 10000, true, true,
                DatabaseProduct.Verification.L1));
        add(map, new DatabaseProduct("SPARK", DatabaseDialectFamily.ANSI,
                "org.apache.hive.jdbc.HiveDriver", "hive2", 10000, true, false,
                DatabaseProduct.Verification.RESEARCHED));
        add(map, new DatabaseProduct("MAXCOMPUTE", DatabaseDialectFamily.ANSI,
                "com.aliyun.odps.jdbc.OdpsDriver", "odps", 0, false, false,
                DatabaseProduct.Verification.RESEARCHED));
        add(map, new DatabaseProduct("HOLOGRES", DatabaseDialectFamily.POSTGRESQL,
                "org.postgresql.Driver", "postgresql", 80, true, true,
                DatabaseProduct.Verification.RESEARCHED));
        add(map, new DatabaseProduct("SNOWFLAKE", DatabaseDialectFamily.ANSI,
                "net.snowflake.client.jdbc.SnowflakeDriver", "snowflake", 443, false, false,
                DatabaseProduct.Verification.RESEARCHED));
        add(map, new DatabaseProduct("BIGQUERY", DatabaseDialectFamily.ANSI,
                "com.simba.googlebigquery.jdbc.Driver", "bigquery", 443, false, false,
                DatabaseProduct.Verification.RESEARCHED));
        add(map, new DatabaseProduct("REDSHIFT", DatabaseDialectFamily.POSTGRESQL,
                "com.amazon.redshift.jdbc.Driver", "redshift", 5439, true, false,
                DatabaseProduct.Verification.RESEARCHED));
        add(map, new DatabaseProduct("DATABRICKS", DatabaseDialectFamily.ANSI,
                "com.databricks.client.jdbc.Driver", "databricks", 443, false, false,
                DatabaseProduct.Verification.RESEARCHED));

        // DBX-05 non-relational / time-series / graph / stream.
        // 2026-12-13 §4.4 限制解除：MONGODB / ELASTICSEARCH / HBASE / NEO4J / INFLUXDB 不再只是目录登记，
        // 改由 NonRelationalConnector 独立契约实现（不走 JDBC / DatabaseMetaData），
        // 键空间/指纹/抽样口径由各连接器 describeCapabilities() 显式声明。
        add(map, new DatabaseProduct("MONGODB", DatabaseDialectFamily.ANSI,
                "org.mongodb.client.MongoClients", "mongodb", 27017, true, true,
                DatabaseProduct.Verification.L2));
        add(map, new DatabaseProduct("ELASTICSEARCH", DatabaseDialectFamily.ANSI,
                "rest:http", "http", 9200, true, true,
                DatabaseProduct.Verification.L2));
        // CASSANDRA reached L1 on 4.1.12 via cassandra-jdbc-wrapper 4.14.0: real connection,
        // system_schema metadata, CQL DDL with compound primary key and row upsert/read-back.
        // No JOIN, no cross-partition transaction, no secondary index migration.
        add(map, new DatabaseProduct("CASSANDRA", DatabaseDialectFamily.ANSI,
                "com.ing.data.cassandra.jdbc.CassandraDriver", "cassandra", 9042, true, true,
                DatabaseProduct.Verification.L1));
        add(map, new DatabaseProduct("HBASE", DatabaseDialectFamily.ANSI,
                "rest:http", "http", 8080, true, true,
                DatabaseProduct.Verification.L1));
        add(map, new DatabaseProduct("NEO4J", DatabaseDialectFamily.ANSI,
                "org.neo4j.driver.GraphDatabase", "bolt", 7687, true, true,
                DatabaseProduct.Verification.L2));
        add(map, new DatabaseProduct("INFLUXDB", DatabaseDialectFamily.ANSI,
                "rest:http", "http", 8086, true, true,
                DatabaseProduct.Verification.L1));
        // TDENGINE reached L1 on 3.3.0.0 via taos-jdbcdriver 3.4.0 (REST): real connection,
        // information_schema metadata, timestamp-first DDL and row upsert/read-back. No DECIMAL,
        // no NOT NULL, no COMMENT, no transaction.
        add(map, new DatabaseProduct("TDENGINE", DatabaseDialectFamily.ANSI,
                "com.taosdata.jdbc.rs.RestfulDriver", "TAOS-RS", 6041, true, true,
                DatabaseProduct.Verification.L1));

        PRODUCTS = Collections.unmodifiableMap(map);
    }

    private DatabaseProductRegistry() {
    }

    private static void add(Map<String, DatabaseProduct> map, DatabaseProduct product) {
        map.put(product.getCode(), product);
    }

    public static DatabaseProduct find(String dbType) {
        if (dbType == null) return null;
        return PRODUCTS.get(dbType.trim().toUpperCase(Locale.ROOT));
    }

    public static DatabaseProduct require(String dbType) {
        DatabaseProduct product = find(dbType);
        if (product == null) throw new IllegalArgumentException("不支持的数据库类型: " + dbType);
        return product;
    }

    public static DatabaseDialectFamily familyOf(String dbType) {
        DatabaseProduct product = find(dbType);
        return product == null ? DatabaseDialectFamily.ANSI : product.getFamily();
    }

    public static List<DatabaseProduct> all() {
        return new ArrayList<>(PRODUCTS.values());
    }

    /** Codes accepted by data-source input; planned products stay out until verified. */
    public static List<String> acceptedCodes() {
        List<String> codes = new ArrayList<>();
        for (DatabaseProduct product : PRODUCTS.values()) {
            if (product.acceptsDataSource()) codes.add(product.getCode());
        }
        return codes;
    }

    public static boolean acceptsDataSource(String dbType) {
        DatabaseProduct product = find(dbType);
        return product != null && product.acceptsDataSource();
    }
}

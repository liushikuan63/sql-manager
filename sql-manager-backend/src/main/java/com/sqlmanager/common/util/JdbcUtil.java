package com.sqlmanager.common.util;

import com.sqlmanager.common.driver.ImportedJdbcDriver;
import com.sqlmanager.entity.DataSource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

/**
 * JDBC 连接工具类
 * 根据 DataSource 实体构建 JDBC URL 并获取连接
 *
 * 企业级超时控制（参考《阿里巴巴 Java 开发手册》数据库规约：数据库操作必须设置超时）：
 * 1. 登录超时：DriverManager.setLoginTimeout 兜底限制为 {@value #DEFAULT_LOGIN_TIMEOUT_SECONDS} 秒，
 *    防止源/目标库网络不可达时 worker 线程长时间挂起占满迁移线程池
 * 2. 连接超时：按驱动在 URL 中附加 connectTimeout/loginTimeout 参数，尽早失败而非无限重连
 * 3. 读写超时：socketTimeout 防止连接建立后因网络闪断导致的无限阻塞
 */
public class JdbcUtil {

    /** 默认登录超时（秒），可用系统属性 migration.connect-timeout-seconds 覆盖 */
    public static final int DEFAULT_LOGIN_TIMEOUT_SECONDS =
            Integer.getInteger("migration.connect-timeout-seconds", 10);

    /** 默认读写超时（毫秒）：读 10 分钟（大表游标批次），写 10 分钟 */
    public static final int DEFAULT_SOCKET_TIMEOUT_MS = 600_000;

    /**
     * 根据数据源配置获取 JDBC 连接（已设置登录超时与驱动级连接/读写超时）
     *
     * @param ds 数据源配置实体
     * @return 已建立并可用的 JDBC 连接
     * @throws Exception 驱动加载失败、连接超时或认证失败
     */
    public static Connection getConnection(DataSource ds, String password) throws Exception {
        return getConnection(ds, password, null);
    }

    /**
     * 使用当前数据源获取连接；{@code importedDriver} 非空时优先使用管理员导入的隔离驱动。
     */
    public static Connection getConnection(DataSource ds, String password,
                                           ImportedJdbcDriver importedDriver) throws Exception {
        String url = importedDriver != null
                ? importedDriver.buildUrl(ds.getHost(), ds.getPort(), ds.getDbName())
                : buildJdbcUrl(ds.getDbType(), ds.getHost(), ds.getPort(), ds.getDbName());
        // 登录超时是 JVM 全局设置，每次取连接前刷新；多线程并发下相同取值，幂等无害
        DriverManager.setLoginTimeout(DEFAULT_LOGIN_TIMEOUT_SECONDS);

        // 通过 Properties 传递驱动级超时参数：Oracle 薄驱动不支持在 URL 中附加属性，
        // 必须走 Properties 通道（oracle.net.CONNECT_TIMEOUT 单位：毫秒）
        java.util.Properties props = new java.util.Properties();
        props.setProperty("user", ds.getUsername());
        props.setProperty("password", password != null ? password : "");

        // DBX-04：Hive 驱动不在应用类路径上（standalone 包自带 461 个 spring-core 类、38 个
        // slf4j 类、119 个 Jackson 类和 1776 个 Jetty 类，放进应用类路径会覆盖 Spring Boot
        // 自己的版本，实测导致 175 个后端测试报 NoSuchFieldError: logger）。
        // 必须在 Class.forName 之前分流，否则会先 ClassNotFoundException。
        if ("HIVE".equalsIgnoreCase(ds.getDbType()) || "SPARK".equalsIgnoreCase(ds.getDbType())) {
            return HiveDriverClassLoader.connect(url, props);
        }
        if (importedDriver != null) {
            return importedDriver.connect(url, props);
        }

        String driverClass = getDriverClass(ds.getDbType());
        try {
            Class.forName(driverClass);
        } catch (ClassNotFoundException e) {
            throw new SQLException("未找到数据库驱动 " + driverClass
                    + "，请先在「系统配置 - 驱动管理」导入 " + ds.getDbType() + " 的 JDBC 驱动 JAR", e);
        }
        if ("ORACLE".equalsIgnoreCase(ds.getDbType())) {
            props.setProperty("oracle.net.CONNECT_TIMEOUT", String.valueOf(DEFAULT_LOGIN_TIMEOUT_SECONDS * 1000));
        }
        return DriverManager.getConnection(url, props);
    }

    /**
     * 构建 JDBC URL（含驱动级连接/读写超时参数，参数为各驱动标准参数，均为向后兼容的附加项）
     *
     * @param dbType 数据库类型（MYSQL/ORACLE/POSTGRESQL/HIGHGO/SQLSERVER/DAMENG）
     * @param host   主机地址
     * @param port   端口
     * @param dbName 数据库名/SID
     * @return 完整的 JDBC URL
     */
    public static String buildJdbcUrl(String dbType, String host, int port, String dbName) {
        switch (dbType.toUpperCase()) {
            case "MYSQL":
                // connectTimeout/socketTimeout 单位毫秒；读写超时 10 分钟兼容大表批次
                // 强制关闭 TLS 会阻断 MySQL 8 默认认证的完整握手。
                return String.format("jdbc:mysql://%s:%d/%s?useUnicode=true&characterEncoding=utf8"
                        + "&connectionTimeZone=SERVER&preserveInstants=true&rewriteBatchedStatements=true&connectTimeout=%d&socketTimeout=%d",
                        host, port, dbName, DEFAULT_LOGIN_TIMEOUT_SECONDS * 1000, DEFAULT_SOCKET_TIMEOUT_MS);
            case "ORACLE":
                // 连接超时经 Properties 的 oracle.net.CONNECT_TIMEOUT 传递（见 getConnection）
                return String.format("jdbc:oracle:thin:@%s:%d:%s", host, port, dbName);
            case "POSTGRESQL":
            case "HIGHGO":
                // PG 系参数单位为秒；socketTimeout=600s，connectTimeout=10s；
                // reWriteBatchedInserts=true：将 addBatch/executeBatch 合并为多行 VALUES 语句，
                // 否则 PG JDBC 驱动默认把批量拆成逐条 INSERT 往返，批量写入性能损失数倍
                // （v3.6 吞吐调优：与 MySQL rewriteBatchedStatements 等价的关键加速项）
                return String.format("jdbc:%s://%s:%d/%s?connectTimeout=%d&socketTimeout=%d&reWriteBatchedInserts=true",
                        dbType.toLowerCase(), host, port, dbName,
                        DEFAULT_LOGIN_TIMEOUT_SECONDS, DEFAULT_SOCKET_TIMEOUT_MS / 1000);
            case "SQLSERVER":
                // loginTimeout 单位秒；queryTimeout 默认无穷大，由语句级 setQueryTimeout 控制
                return String.format("jdbc:sqlserver://%s:%d;databaseName=%s;loginTimeout=%d",
                        host, port, dbName, DEFAULT_LOGIN_TIMEOUT_SECONDS);
            case "DAMENG":
                // 达梦 connectTimeout 单位毫秒
                return String.format("jdbc:dm://%s:%d/%s?connectTimeout=%d",
                        host, port, dbName, DEFAULT_LOGIN_TIMEOUT_SECONDS * 1000);
            case "KINGBASE":
                // KingbaseES V8 in Oracle-compatibility mode rejects the driver's startup probes
                // (select ... from pg_type / pg_settings). Once those fail, every parameterized
                // statement on the connection fails with "cache lookup failed for type <oid>".
                // preferQueryMode=simple keeps parameter substitution client-side and avoids the
                // server-side prepared path entirely; verified against V008R003C002B0320.
                return String.format("jdbc:kingbase8://%s:%d/%s?connectTimeout=%d&preferQueryMode=simple",
                        host, port, dbName, DEFAULT_LOGIN_TIMEOUT_SECONDS);
            case "OPENGAUSS":
                return String.format("jdbc:postgresql://%s:%d/%s?connectTimeout=%d&socketTimeout=%d&reWriteBatchedInserts=true",
                        host, port, dbName, DEFAULT_LOGIN_TIMEOUT_SECONDS, DEFAULT_SOCKET_TIMEOUT_MS / 1000);
            case "ANTDB":
            case "POLARDB_PG":
            case "GREENPLUM":
            case "HOLOGRES":
                return String.format("jdbc:postgresql://%s:%d/%s?connectTimeout=%d&socketTimeout=%d&reWriteBatchedInserts=true",
                        host, port, dbName, DEFAULT_LOGIN_TIMEOUT_SECONDS, DEFAULT_SOCKET_TIMEOUT_MS / 1000);
            case "OCEANBASE":
                return String.format("jdbc:oceanbase://%s:%d/%s?connectTimeout=%d",
                        host, port, dbName, DEFAULT_LOGIN_TIMEOUT_SECONDS * 1000);
            case "TIDB": case "DORIS": case "STARROCKS":
                return String.format("jdbc:mysql://%s:%d/%s?useUnicode=true&characterEncoding=utf8&rewriteBatchedStatements=true&connectTimeout=%d&socketTimeout=%d",
                        host, port, dbName, DEFAULT_LOGIN_TIMEOUT_SECONDS * 1000, DEFAULT_SOCKET_TIMEOUT_MS);
            case "GBASE8A":
                return String.format("jdbc:gbase://%s:%d/%s?connectTimeout=%d",
                        host, port, dbName, DEFAULT_LOGIN_TIMEOUT_SECONDS * 1000);
            case "GBASE8S":
                // GBase 8s 的厂商驱动（com.gbasedbt.jdbc.Driver）只接受 gbasedbt-sqli 子协议：
                // 实测 acceptsURL("jdbc:gbase8s://...") 抛“无效的子协议”。部分部署还要求
                // 追加 ":GBASEDBTSERVER=<name>"，驱动管理页的 URL 模板可用于补齐。
                return String.format("jdbc:gbasedbt-sqli://%s:%d/%s", host, port, dbName);
            case "OSCAR":
                return String.format("jdbc:oscar://%s:%d/%s?connectTimeout=%d",
                        host, port, dbName, DEFAULT_LOGIN_TIMEOUT_SECONDS * 1000);
            case "CLICKHOUSE":
                // ClickHouse speaks HTTP on 8123. socket_timeout is in milliseconds; the driver
                // otherwise waits indefinitely on a half-open connection.
                return String.format("jdbc:clickhouse://%s:%d/%s?socket_timeout=%d&connect_timeout=%d",
                        host, port, dbName, DEFAULT_SOCKET_TIMEOUT_MS, DEFAULT_LOGIN_TIMEOUT_SECONDS * 1000);
            case "TRINO":
                // Trino addresses objects as catalog.schema.table, so dbName carries "catalog/schema".
                // It is a federated query engine, not a storage: read-only source, no target DDL.
                return String.format("jdbc:trino://%s:%d/%s", host, port, dbName);
            case "HIVE":
                // HiveServer2 (binary Thrift) on 10000; dbName is the Hive database/schema.
                // There is no multi-statement transaction, so no session-level retry semantics.
                return String.format("jdbc:hive2://%s:%d/%s", host, port, dbName);
            case "SPARK":
                // Spark Thrift Server 3.5.3 不返回 resultSet default fetch size，hive-jdbc 4.0.0
                // 会拒绝建连（IllegalStateException: Server returned a null default fetch size）。
                // 按官方建议在 URL 上显式指定；否则连接必失败。
                return String.format("jdbc:hive2://%s:%d/%s;hive.server2.thrift.resultset.default.fetch.size=1000",
                        host, port, dbName);
            case "CASSANDRA":
                // cassandra-jdbc-wrapper on top of the DataStax driver (CQL over the native
                // protocol). localdatacenter is required or the driver refuses to build a
                // session. dbName is the keyspace.
                return String.format("jdbc:cassandra://%s:%d/%s?localdatacenter=datacenter1",
                        host, port, dbName);
            case "TDENGINE":
                // REST/WebSocket endpoint (6041); dbName is the database. The driver connects to
                // the instance root and the database is selected with USE, so it is appended only
                // when present.
                //
                // No timezone parameter is emitted: measured on taos-jdbcdriver 3.4.0 against
                // TDengine 3.3.0.0, both the `timezone` URL query and the `timezone` connection
                // property are ignored by the REST driver (UTC / Asia/Shanghai /
                // America/New_York all produced identical values). Timestamp fidelity depends on
                // the JVM default zone matching the server zone, so callers must not rely on the
                // URL to shift instants.
                if (dbName == null || dbName.trim().isEmpty()) {
                    return String.format("jdbc:TAOS-RS://%s:%d/", host, port);
                }
                return String.format("jdbc:TAOS-RS://%s:%d/%s", host, port, dbName);
            default:
                throw new IllegalArgumentException("不支持的数据库类型: " + dbType);
        }
    }

    /**
     * 获取驱动类名
     */
    public static String getDriverClass(String dbType) {
        switch (dbType.toUpperCase()) {
            case "MYSQL": return "com.mysql.cj.jdbc.Driver";
            case "ORACLE": return "oracle.jdbc.OracleDriver";
            case "POSTGRESQL":
                return "org.postgresql.Driver";
            case "HIGHGO":
                return "com.highgo.jdbc.Driver";
            case "SQLSERVER": return "com.microsoft.sqlserver.jdbc.SQLServerDriver";
            case "DAMENG": return "dm.jdbc.driver.DmDriver";
            case "KINGBASE": return "com.kingbase8.Driver";
            case "OPENGAUSS": return "org.postgresql.Driver";
            case "ANTDB":
            case "POLARDB_PG":
            case "GREENPLUM":
            case "HOLOGRES": return "org.postgresql.Driver";
            case "OCEANBASE": return "com.oceanbase.jdbc.Driver";
            case "TIDB": case "DORIS": case "STARROCKS": return "com.mysql.cj.jdbc.Driver";
            case "GBASE8A": return "com.gbase.jdbc.Driver";
            case "GBASE8S": return "com.gbasedbt.jdbc.Driver";
            case "OSCAR": return "com.oscar.Driver";
            case "CLICKHOUSE": return "com.clickhouse.jdbc.ClickHouseDriver";
            case "TRINO": return "io.trino.jdbc.TrinoDriver";
            case "HIVE": case "SPARK": return "org.apache.hive.jdbc.HiveDriver";
            case "CASSANDRA": return "com.ing.data.cassandra.jdbc.CassandraDriver";
            case "TDENGINE": return "com.taosdata.jdbc.rs.RestfulDriver";
            default:
                throw new IllegalArgumentException("不支持的数据库类型: " + dbType);
        }
    }
}

package com.sqlmanager.common.util;

import com.sqlmanager.entity.DataSource;

import java.sql.Connection;
import java.sql.DriverManager;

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
        String url = buildJdbcUrl(ds.getDbType(), ds.getHost(), ds.getPort(), ds.getDbName());
        Class.forName(getDriverClass(ds.getDbType()));
        // 登录超时是 JVM 全局设置，每次取连接前刷新；多线程并发下相同取值，幂等无害
        DriverManager.setLoginTimeout(DEFAULT_LOGIN_TIMEOUT_SECONDS);

        // 通过 Properties 传递驱动级超时参数：Oracle 薄驱动不支持在 URL 中附加属性，
        // 必须走 Properties 通道（oracle.net.CONNECT_TIMEOUT 单位：毫秒）
        java.util.Properties props = new java.util.Properties();
        props.setProperty("user", ds.getUsername());
        props.setProperty("password", password != null ? password : "");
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
            default:
                throw new IllegalArgumentException("不支持的数据库类型: " + dbType);
        }
    }
}

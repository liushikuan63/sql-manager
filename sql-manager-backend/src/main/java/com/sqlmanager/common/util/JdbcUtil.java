package com.sqlmanager.common.util;

import com.sqlmanager.entity.DataSource;

import java.sql.Connection;
import java.sql.DriverManager;

/**
 * JDBC 连接工具类
 * 根据 DataSource 实体构建 JDBC URL 并获取连接
 */
public class JdbcUtil {

    /**
     * 根据数据源配置获取 JDBC 连接
     */
    public static Connection getConnection(DataSource ds) throws Exception {
        String url = buildJdbcUrl(ds.getDbType(), ds.getHost(), ds.getPort(), ds.getDbName());
        Class.forName(getDriverClass(ds.getDbType()));
        return DriverManager.getConnection(url, ds.getUsername(), ds.getPassword());
    }

    /**
     * 构建 JDBC URL
     */
    public static String buildJdbcUrl(String dbType, String host, int port, String dbName) {
        switch (dbType.toUpperCase()) {
            case "MYSQL":
                return String.format("jdbc:mysql://%s:%d/%s?useUnicode=true&characterEncoding=utf8&useSSL=false&serverTimezone=Asia/Shanghai", host, port, dbName);
            case "ORACLE":
                return String.format("jdbc:oracle:thin:@%s:%d:%s", host, port, dbName);
            case "POSTGRESQL":
                return String.format("jdbc:postgresql://%s:%d/%s", host, port, dbName);
            case "HIGHGO":
                return String.format("jdbc:highgo://%s:%d/%s", host, port, dbName);
            case "SQLSERVER":
                return String.format("jdbc:sqlserver://%s:%d;databaseName=%s", host, port, dbName);
            case "DAMENG":
                return String.format("jdbc:dm://%s:%d/%s", host, port, dbName);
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

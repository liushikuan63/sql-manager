package com.sqlmanager.engine.metadata;

import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * SQL Server 通用 JDBC 元数据采集器。
 *
 * <p>SQL Server 的 catalog 是数据库名，显式传给 JDBC 元数据 API，避免跨数据库连接时
 * 将同名 schema 的对象混入结果。SQL Server 专有属性（FILEGROUP、INCLUDE 列、筛选索引
 * 谓词、列存储及压缩选项）不在标准 JDBC 元数据的可移植保证内。</p>
 */
@Component
public class SQLServerMetadataExtractor extends GenericJdbcMetadataExtractor {

    @Override
    public String getDbType() {
        return "SQLSERVER";
    }

    @Override
    protected String resolveCatalog(Connection conn, String schema) throws SQLException {
        return conn.getCatalog();
    }
}

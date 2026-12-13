package com.sqlmanager.engine.metadata;

import org.springframework.stereotype.Component;

/**
 * GBase 8a 元数据采集器（DBX-02）。
 *
 * <p>GBase 8a 是 MySQL 协议的列存 MPP 产品，但 {@code information_schema} 的裁剪范围与
 * MySQL 是否一致没有实测证据。这里只使用 JDBC 标准元数据接口；确认实例后若
 * {@code information_schema} 与 MySQL 一致，再切换为复用 {@code MySQLMetadataExtractor}。</p>
 */
@Component
public class GBase8aMetadataExtractor extends GenericJdbcMetadataExtractor {

    @Override
    public String getDbType() {
        return "GBASE8A";
    }
}

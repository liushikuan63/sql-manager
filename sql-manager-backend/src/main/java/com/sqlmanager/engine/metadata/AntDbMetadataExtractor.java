package com.sqlmanager.engine.metadata;

import org.springframework.stereotype.Component;

/**
 * AntDB 元数据采集器（DBX-01）。
 *
 * <p>AntDB 兼容 PostgreSQL 协议，但本次没有可用的真实实例，也没有公开的系统视图清单。
 * 因此这里只使用 JDBC 标准元数据接口，不猜 {@code pg_catalog} 的具体列；等拿到厂商实例后，
 * 若确认系统视图与 PostgreSQL 一致，再改为复用 {@code PostgreSQLMetadataExtractor} 以获取
 * 更完整的注释/索引信息。</p>
 */
@Component
public class AntDbMetadataExtractor extends GenericJdbcMetadataExtractor {

    @Override
    public String getDbType() {
        return "ANTDB";
    }
}

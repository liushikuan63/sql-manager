package com.sqlmanager.engine.metadata;

import org.springframework.stereotype.Component;

/**
 * PostgreSQL 通用 JDBC 元数据采集器。
 *
 * <p>保留标准 JDBC 能稳定返回的表、列、主键和普通/唯一索引；PostgreSQL 特有的分区、
 * 表空间、表达式索引、部分索引谓词和枚举定义不在此适配器的重建保证内。</p>
 */
@Component
public class PostgreSQLMetadataExtractor extends GenericJdbcMetadataExtractor {

    @Override
    public String getDbType() {
        return "POSTGRESQL";
    }
}

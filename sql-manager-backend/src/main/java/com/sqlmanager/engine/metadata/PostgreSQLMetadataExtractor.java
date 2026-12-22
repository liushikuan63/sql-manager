package com.sqlmanager.engine.metadata;

import org.springframework.stereotype.Component;

import java.sql.Types;

/**
 * PostgreSQL 通用 JDBC 元数据采集器。
 *
 * <p>保留标准 JDBC 能稳定返回的表、列、主键和普通/唯一索引；PostgreSQL 特有的分区、
 * 表空间、表达式索引、部分索引谓词和枚举定义不在此适配器的重建保证内。</p>
 */
@Component
public class PostgreSQLMetadataExtractor extends GenericJdbcMetadataExtractor {

    // pgjdbc 用 DECIMAL_DIGITS 返回 0–6（未声明为 6）；带时区类型也可能使用普通 JDBC 时间码。
    @Override
    protected boolean hasTemporalScale(int jdbcType) {
        return jdbcType == Types.TIME || jdbcType == Types.TIME_WITH_TIMEZONE
                || jdbcType == Types.TIMESTAMP || jdbcType == Types.TIMESTAMP_WITH_TIMEZONE;
    }

    @Override
    public String getDbType() {
        return "POSTGRESQL";
    }
}

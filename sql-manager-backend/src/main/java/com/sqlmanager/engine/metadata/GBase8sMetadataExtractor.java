package com.sqlmanager.engine.metadata;

import org.springframework.stereotype.Component;

/**
 * GBase 8s 元数据采集器（DBX-02）。
 *
 * <p>GBase 8s 属于 Informix 系，方言与 MySQL/Oracle/PG 都不同：系统目录是
 * {@code systables}/{@code syscolumns}，而 JDBC 驱动只保证标准 {@code DatabaseMetaData}
 * 接口。这里只使用标准接口（{@code getTables}/{@code getColumns}/{@code getPrimaryKeys}/
 * {@code getIndexInfo}），不猜厂商私有目录；驱动由管理员导入，类名可能是
 * {@code com.gbasedbt.jdbc.Driver} 或其他厂商变体，因此不在此处硬编码。</p>
 *
 * <p>限制（与 {@link GenericJdbcMetadataExtractor} 一致）：分区、表达式索引、检查约束、
 * 外键与数据库特有类型属性不在保证范围内。目标 DDL 生成未开启，8s 目前只作为可浏览/
 * 可校验的源库。</p>
 */
@Component
public class GBase8sMetadataExtractor extends GenericJdbcMetadataExtractor {

    @Override
    public String getDbType() {
        return "GBASE8S";
    }
}

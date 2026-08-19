package com.sqlmanager.engine.metadata;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.IndexMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;

import java.sql.Connection;
import java.util.List;

/**
 * 元数据采集器接口（SPI 适配器模式）
 * 
 * 设计决策：
 * 参考金仓 KDT "查询器-映射器-生成器" 三层架构，
 * 每种数据库提供一个 MetadataExtractor 实现，负责：
 * 1. 通过 JDBC DatabaseMetaData 或数据库特有系统视图采集表结构
 * 2. 将采集结果填充为统一的 TableMeta/ColumnMeta/IndexMeta 模型
 * 3. 处理各数据库特有的元数据组织方式（如 Oracle 的 USER_TAB_COLUMNS、
 *    MySQL 的 INFORMATION_SCHEMA、PostgreSQL 的 pg_catalog）
 * 
 * 扩展方式：
 * 新增数据库支持时，只需实现此接口并在 MetadataExtractorFactory 中注册，
 * 无需修改核心引擎逻辑（开闭原则）。
 * 
 * 版本兼容约定（各实现必须遵守）：
 * 1. 禁止因当前测试环境使用老版本而删除新版本才有的列/视图，
 *    不得以“当前库报列不存在”为由直接移除增强查询
 * 2. 基础查询仅使用各版本通用的系统视图与列；仅特定版本存在的列/视图
 *    需通过 DatabaseMetaData 版本探测或 try-catch 运行时探测，存在则使用，
 *    不存在则降级为兼容方案，并在 SQL 注释中标明该列适用的最低版本
 * 3. 因版本差异降级或跳过功能时，必须输出 WARN 级别日志说明原因
 * 4. 确保在数据库主流版本区间（如 Oracle 11g/12c/19c、PostgreSQL 10~16、
 *    MySQL 5.7/8.0）上均可正常工作
 */
public interface MetadataExtractor {

    /**
     * 获取当前采集器支持的数据库类型
     * @return 数据库类型标识，如 "MYSQL"、"ORACLE"、"POSTGRESQL" 等
     */
    String getDbType();

    /**
     * 采集指定 schema 下的所有用户表列表
     * 
     * @param conn    JDBC 连接（由调用方管理生命周期）
     * @param schema  schema 名称（MySQL 对应 database，Oracle 对应 username/schema）
     * @return 表元数据列表（仅包含基本信息：表名、注释、预估行数）
     */
    List<TableMeta> extractTables(Connection conn, String schema);

    /**
     * 采集指定表的列定义信息
     * 
     * @param conn      JDBC 连接
     * @param schema    schema 名称
     * @param tableName 表名
     * @return 列元数据列表（按 ordinalPosition 排序）
     */
    List<ColumnMeta> extractColumns(Connection conn, String schema, String tableName);

    /**
     * 采集指定表的索引信息（不含主键索引）
     * 
     * @param conn      JDBC 连接
     * @param schema    schema 名称
     * @param tableName 表名
     * @return 索引元数据列表
     */
    List<IndexMeta> extractIndexes(Connection conn, String schema, String tableName);

    /**
     * 采集指定表的完整元数据（表 + 列 + 主键 + 索引）
     * 默认实现：依次调用 extractTables、extractColumns、extractIndexes 并组装
     * 
     * @param conn      JDBC 连接
     * @param schema    schema 名称
     * @param tableName 表名
     * @return 完整的表元数据
     */
    default TableMeta extractFullTable(Connection conn, String schema, String tableName) {
        List<ColumnMeta> columns = extractColumns(conn, schema, tableName);
        List<IndexMeta> indexes = extractIndexes(conn, schema, tableName);

        // 从列信息中提取主键列
        List<String> pkColumns = new java.util.ArrayList<>();
        for (ColumnMeta col : columns) {
            if (col.isPrimaryKey()) {
                pkColumns.add(col.getColumnName());
            }
        }

        TableMeta.PrimaryKeyMeta pk = null;
        if (!pkColumns.isEmpty()) {
            pk = TableMeta.PrimaryKeyMeta.builder()
                    .constraintName("PK_" + tableName)
                    .columnNames(pkColumns)
                    .build();
        }

        return TableMeta.builder()
                .schemaName(schema)
                .tableName(tableName)
                .columns(columns)
                .primaryKey(pk)
                .indexes(indexes)
                .build();
    }
}

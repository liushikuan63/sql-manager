package com.sqlmanager.engine.nonrelational;

import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.entity.DataSource;

import java.util.List;
import java.util.Map;

/**
 * DBX-05 非关系型连接器契约（2026-12-13 §4.4 限制解除）。
 *
 * <p>research.md §4.4 原先只允许 L0/L1，原因是非关系型产品不能沿用
 * "行数 + 单列主键集合 + 前 N 行抽样" 的关系型校验口径。本接口为该批产品
 * 定义独立契约：每种产品提供自己的键空间（key space）、指纹（fingerprint）
 * 与抽样（sampling）口径，并由 {@link #describeCapabilities()} 显式声明，
 * 而不是套用关系型模板。</p>
 *
 * <p>实现必须使用真实官方驱动/协议；不允许用 JDBC 兜底把非关系型伪装成关系型。</p>
 */
public interface NonRelationalConnector {

    /** 产品代码（与 DatabaseProductRegistry 一致）。 */
    String getDbType();

    /** 连接测试。返回至少包含 product/version 的键值对。 */
    Map<String, String> testConnection(DataSource dataSource, String secret);

    /**
     * 列出命名空间。
     * MongoDB=数据库；Elasticsearch=索引（扁平，返回单元素）；Neo4j=数据库；
     * InfluxDB=bucket；HBase=namespace。
     */
    List<String> listSchemas(DataSource dataSource, String secret);

    /** 列出表/集合/索引/label。每项至少包含 name 与 type。 */
    List<Map<String, Object>> listTables(DataSource dataSource, String secret, String schema);

    /** 列出字段。每项至少包含 name、type、primaryKey、nullable。 */
    List<Map<String, Object>> listColumns(DataSource dataSource, String secret, String schema, String table);

    /** 生成目标端 DDL（产品原生语法）。 */
    String generateDdl(TableMeta table);

    /** 按产品原生协议复制数据到目标表，返回复制条数。 */
    int copyData(DataSource dataSource, String secret, String schema, String sourceTable, String targetTable);

    /** 键空间 / 指纹 / 抽样口径声明，替代关系型的行数+主键集合口径。 */
    Map<String, String> describeCapabilities();

    /** 该产品支持的验证级别（L0/L1/L2），仅用于文档与能力标签。 */
    String getSupportedLevel();
}

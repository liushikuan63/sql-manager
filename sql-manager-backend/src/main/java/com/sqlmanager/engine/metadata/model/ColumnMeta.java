package com.sqlmanager.engine.metadata.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 统一列元数据模型（中间表示层 IR - Intermediate Representation）
 * 
 * 设计决策：参考跨库迁移最佳实践，将所有数据库的列信息抽象为统一模型，
 * 解耦"源端采集"与"目标端生成"，使得 N 种数据库互转只需 N 个适配器，
 * 而非 N*(N-1) 个两两转换器（开闭原则）。
 * 
 * 字段设计参考：
 * - JDBC DatabaseMetaData.getColumns() 返回的标准字段
 * - 腾讯云 DTS 列映射模型
 * - 金仓 KDT Bridge 中间类型
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ColumnMeta {

    /** 列名 */
    private String columnName;

    /**
     * 源数据库原始类型名称（如 VARCHAR2、NUMBER、DATETIME2）
     * 保留原始名称用于精确匹配类型映射规则
     */
    private String originalTypeName;

    /**
     * JDBC 类型码（java.sql.Types 常量）
     * 用于兜底匹配：当规则表中无精确匹配时，按 JDBC 类型码做模糊匹配
     */
    private Integer jdbcType;

    /**
     * 统一的中间类型分类
     * 参考金仓 KDT Bridge 的 16 大类划分：
     * CHAR / VARCHAR / INTEGER / LONG / DECIMAL / CLOB / BLOB / DATE / TIME / TIMESTAMP / BOOLEAN / BINARY / UUID / JSON / ARRAY / OTHER
     */
    private String bridgeType;

    /** 精度/总位数（如 NUMBER(10,2) 中的 10） */
    private Integer precision;

    /** 小数位数（如 NUMBER(10,2) 中的 2） */
    private Integer scale;

    /** 字符最大长度（如 VARCHAR(255) 中的 255） */
    private Integer charMaxLength;

    /** 是否可为空 */
    private boolean nullable;

    /** 默认值表达式（原始 SQL 表达式） */
    private String defaultValue;

    /** 列注释 */
    private String comment;

    /** 是否为主键列 */
    private boolean primaryKey;

    /** 是否自增 */
    private boolean autoIncrement;

    /** 字符集名称（如 utf8mb4） */
    private String charset;

    /** 排序规则（如 utf8mb4_general_ci） */
    private String collation;

    /**
     * 枚举值列表（仅对 ENUM/SET 类型有效）
     * 如 MySQL 的 ENUM('active','inactive') → ["active", "inactive"]
     */
    private List<String> enumValues;

    /** 列在表中的序号（从 1 开始） */
    private Integer ordinalPosition;
}

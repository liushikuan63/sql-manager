package com.sqlmanager.engine.metadata.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 统一表元数据模型（中间表示层 IR）
 * 
 * 包含一张表的完整结构信息：列定义、主键、索引、约束等。
 * 迁移流程中，MetadataExtractor 将源库表结构填充到此模型，
 * 再由 DDLGenerator 根据目标库方言生成对应的 DDL 语句。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TableMeta {

    /** 表所在的 schema 名称 */
    private String schemaName;

    /** 表名 */
    private String tableName;

    /** 表注释 */
    private String comment;

    /** 列定义列表（按 ordinalPosition 排序） */
    private List<ColumnMeta> columns;

    /** 主键约束信息 */
    private PrimaryKeyMeta primaryKey;

    /** 索引列表（不含主键索引） */
    private List<IndexMeta> indexes;

    /**
     * 表级约束列表（UNIQUE / CHECK / FOREIGN KEY）
     * 第一期仅处理 UNIQUE 约束，CHECK 和 FK 后续扩展
     */
    private List<ConstraintMeta> constraints;

    /** 预估行数（用于判断是否大表，决定分批策略） */
    private Long estimatedRowCount;

    /**
     * 获取主键列名列表
     */
    public List<String> getPrimaryKeyColumnNames() {
        if (primaryKey == null || primaryKey.getColumnNames() == null) {
            return java.util.Collections.emptyList();
        }
        return primaryKey.getColumnNames();
    }

    /**
     * 判断是否有复合主键
     */
    public boolean hasCompositePrimaryKey() {
        return primaryKey != null && primaryKey.getColumnNames() != null
                && primaryKey.getColumnNames().size() > 1;
    }

    /**
     * 主键约束元数据
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class PrimaryKeyMeta {
        /** 约束名称 */
        private String constraintName;
        /** 主键列名列表（有序，支持复合主键） */
        private List<String> columnNames;
    }

    /**
     * 表级约束元数据
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ConstraintMeta {
        /** 约束名称 */
        private String constraintName;
        /** 约束类型：UNIQUE / CHECK / FOREIGN_KEY */
        private String constraintType;
        /** 约束涉及的列名列表 */
        private List<String> columnNames;
        /** CHECK 约束的表达式 */
        private String checkExpression;
        /** 外键引用的表名 */
        private String referencedTable;
        /** 外键引用的列名 */
        private List<String> referencedColumns;
    }
}

package com.sqlmanager.engine.metadata.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 统一索引元数据模型
 * 
 * 抽象各数据库索引定义的差异：
 * - MySQL: INDEX / UNIQUE / FULLTEXT / SPATIAL
 * - Oracle: NORMAL / BITMAP / FUNCTION-BASED
 * - PostgreSQL: btree / hash / gist / gin
 * - SQL Server: CLUSTERED / NONCLUSTERED / COLUMNSTORE
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class IndexMeta {

    /** 索引名称 */
    private String indexName;

    /** 索引类型：NORMAL / UNIQUE / FULLTEXT / BITMAP 等 */
    private String indexType;

    /** 索引包含的列名列表（有序，支持复合索引） */
    private List<String> columnNames;

    /** 各列的排序方式：ASC / DESC */
    private List<String> sortOrders;

    /** 是否唯一索引 */
    private boolean unique;

    /** 索引注释 */
    private String comment;
}

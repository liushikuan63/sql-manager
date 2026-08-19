package com.sqlmanager.engine.migration;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.sql.Connection;
import java.util.List;

/**
 * 迁移上下文（单次迁移任务的完整运行环境）
 * 
 * 设计决策：
 * 参考 SeaTunnel 的 TaskContext 设计，将一次迁移任务所需的所有信息
 * 封装在一个不可变上下文中，避免方法间传递大量参数。
 * 
 * 包含：
 * - 源/目标数据库连接
 * - 源/目标表元数据
 * - 迁移配置（批大小、过滤条件等）
 * - 运行时状态（进度、速率、错误计数）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class MigrationContext {

    // ===== 任务标识 =====
    /** 任务 ID */
    private Long taskId;
    /** 项目 ID */
    private Long projectId;

    // ===== 数据源连接 =====
    /** 源数据库 JDBC 连接 */
    private Connection sourceConnection;
    /** 目标数据库 JDBC 连接 */
    private Connection targetConnection;

    // ===== 数据库类型 =====
    /** 源数据库类型 */
    private String srcDbType;
    /** 目标数据库类型 */
    private String destDbType;

    // ===== 表映射 =====
    /** 源 schema */
    private String srcSchema;
    /** 源表名 */
    private String srcTable;
    /** 目标 schema */
    private String destSchema;
    /** 目标表名 */
    private String destTable;

    // ===== 元数据 =====
    /** 源表完整元数据（列定义、主键、索引等） */
    private TableMeta sourceTableMeta;
    /** 目标表元数据（类型已映射转换后的） */
    private TableMeta targetTableMeta;
    /** 源表主键列名列表（用于断点续传的游标定位） */
    private List<String> primaryKeyColumns;
    /** 转换后的列映射关系（源列 → 目标列，按顺序对应） */
    private List<ColumnMapping> columnMappings;

    // ===== 迁移配置 =====
    /** 每批拉取行数 */
    private int batchSize;
    /** 批次间隔毫秒数（0=不间隔，避免对源/目标库造成过大压力） */
    private int batchIntervalMs;
    /** WHERE 过滤条件（可选） */
    private String whereCondition;
    /** DDL 冲突策略（旧字段，仅建表策略=1自动建表时参考）：1=跳过 2=覆盖 3=报错 */
    private int conflictStrategy;
    /** 建表策略：1=自动建表 2=覆盖建表(DROP+CREATE) 3=跳过建表 4=仅当不存在时建表 */
    private int createTableStrategy;
    /** 迁移模式：1=仅结构 2=仅数据 3=结构+数据 */
    private int migrateMode;

    // ===== 运行时状态（volatile 保证线程可见性） =====
    /** 源表总行数 */
    private volatile long totalRows;
    /** 已迁移行数（断点位点） */
    private volatile long migratedRows;
    /** 错误行数 */
    private volatile long errorRows;
    /** 迁移开始时间戳 */
    private volatile long startTime;
    /** 是否被取消 */
    private volatile boolean cancelled;
    /** 当前批次编号（用于前端展示） */
    private volatile int currentBatchNumber;
    /** 最后一批写入行数（用于前端展示速率） */
    private volatile long lastBatchRows;
    /** 最后一批耗时毫秒（用于前端展示速率） */
    private volatile long lastBatchMs;

    /**
     * 列映射关系
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ColumnMapping {
        /** 源列名 */
        private String srcColumnName;
        /** 源列 JDBC 类型码 */
        private int srcJdbcType;
        /** 源列原始类型名 */
        private String srcTypeName;
        /** 目标列名 */
        private String destColumnName;
        /** 目标列类型（映射后的） */
        private String destTypeName;
        /** 目标列 JDBC 类型码 */
        private int destJdbcType;
        /** 列在表中的序号 */
        private int ordinalPosition;
    }

    /**
     * 计算迁移进度百分比
     */
    public double getProgressPercent() {
        if (totalRows <= 0) return 0.0;
        return Math.min(100.0, (double) migratedRows / totalRows * 100);
    }

    /**
     * 计算迁移速率（行/秒）
     */
    public double getSpeed() {
        long elapsed = System.currentTimeMillis() - startTime;
        if (elapsed <= 0) return 0.0;
        return (double) migratedRows / elapsed * 1000;
    }

    /**
     * 估算剩余时间（毫秒）
     */
    public long getEstimatedRemainingMs() {
        double speed = getSpeed();
        if (speed <= 0) return -1;
        long remaining = totalRows - migratedRows;
        return (long) (remaining / speed * 1000);
    }
}

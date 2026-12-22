package com.sqlmanager.engine.validation;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

/**
 * 数据校验执行器接口
 *
 * 设计参考：AWS DMS 数据校验 + 金仓三层校验机制
 *
 * 三种校验策略：
 * 1. 行数比对（RowCount）：最基础，SELECT COUNT(*) 源/目标比对
 * 2. 主键集合（PrimaryKeyHash）：分片核对主键集合；摘要不覆盖非主键字段
 * 3. 前 N 条字段抽样（Sampling）：按源主键排序选取前 N 行，逐字段比对
 */
public interface ValidationExecutor {

    /**
     * 获取校验类型标识
     * @return 1=行数比对, 2=主键集合, 3=按主键排序的前 N 行字段抽样
     */
    int getCheckType();

    /**
     * 执行校验
     *
     * @param context 校验上下文（包含源/目标连接、表名等信息）
     * @return 校验结果
     */
    ValidationResult validate(ValidationContext context);

    /**
     * 校验上下文
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    class ValidationContext {
        private Long taskId;
        private java.sql.Connection sourceConnection;
        private java.sql.Connection targetConnection;
        private String srcDbType;
        private String destDbType;
        private String srcSchema;
        private String srcTable;
        private String destSchema;
        private String destTable;
        /** 主键列名列表 */
        private List<String> primaryKeyColumns;
        /** 抽样使用目标元数据的原始单键名；未指定时沿用源键名。 */
        private String destPrimaryKeyColumn;
        /** 抽样数量（仅抽样校验使用） */
        private int sampleSize;
        /** 分片大小（仅主键哈希校验使用） */
        private int shardSize;
        /** Server-validated SOURCE predicate copied from the persisted migration task. */
        private String sourcePredicate;
        @Builder.Default
        private List<Map<String, Object>> details = new java.util.ArrayList<>();
        private boolean detailsTruncated;
    }

    /**
     * 校验结果
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    class ValidationResult {
        /** 校验类型 */
        private int checkType;
        /** 源端记录数；result=3 时未知，调用方不得使用 primitive 默认值。 */
        private long srcCount;
        /** 目标端记录数；result=3 时未知。 */
        private long destCount;
        /** 差异行数；result=3 时未判定。 */
        private long diffCount;
        /** 差异明细（JSON 格式） */
        private String diffDetail;
        /** 校验结论：1=一致, 2=不一致, 3=执行失败（数据一致性未判定）。 */
        private int result;
        /** 校验耗时（毫秒） */
        private long durationMs;
        private List<Map<String, Object>> details;
        private boolean detailsTruncated;
        private Long sampledRows;
        private String errorKey;
    }
}

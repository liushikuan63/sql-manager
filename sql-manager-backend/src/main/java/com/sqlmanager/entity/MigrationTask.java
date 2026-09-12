package com.sqlmanager.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import java.time.LocalDateTime;

/**
 * 迁移任务实体
 * 对应表 t_migration_task，记录单张表的迁移配置与执行状态
 */
@Data
@TableName("t_migration_task")
public class MigrationTask {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long projectId;

    private String srcSchema;
    private String srcTable;
    private String destSchema;
    private String destTable;

    /** 迁移模式: 1=仅结构,2=仅数据,3=结构+数据 */
    private Integer migrateMode;

    private String whereCondition;

    /** v3.19：按时间范围迁移——源表时间列名（如 CREATE_TIME/create_time），空=整表迁移 */
    private String timeField;
    /** v3.19：时间范围起始（含），字面值内联并转义单引号 */
    private String timeStart;
    /** v3.19：时间范围结束（含），字面值内联并转义单引号 */
    private String timeEnd;

    /** v3.25：写入目标时忽略重复主键（PG/HighGo 用 ON CONFLICT DO NOTHING，跳过重复行保留首条）。
     *  用于源表在迁移窗口内存在重复主键、目标主键约束导致批次写入失败的场景；默认 false */
    private Boolean ignoreDup;

    /** 每批拉取行数（默认 10000） */
    private Integer batchSize;

    /** 批次间隔毫秒数（默认 0，避免对源/目标库造成过大压力） */
    private Integer batchIntervalMs;

    /** 任务状态: 1=待执行,2=运行中,3=已完成,4=失败,5=已暂停,6=已取消,7=排队中,8=取消中(等待worker关闭连接) */
    private Integer status;

    private Long totalRows;
    private Long migratedRows;

    /** 断点续传: 最后一行主键值（序列化为字符串） */
    private String lastPkValue;

    /** 最近断点更新时间 */
    private LocalDateTime checkpointTime;

    /** 执行代次：每次排队认领自增。旧 worker 用它识别自己是否已被新一代执行取代，
     *  避免暂停→继续后同一任务被两个 worker 并发迁移。 */
    private Long executionGeneration;

    /** Stable failure category for localized clients; null for legacy records or non-failed tasks. */
    private String failureCode;

    /** Optional structured failure arguments kept separate from the raw diagnostic. */
    private String failureArgs;

    /** Raw JDBC or historical diagnostic. This field is never used as an i18n key. */
    private String lastError;

    private LocalDateTime startTime;
    private LocalDateTime endTime;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;

    @TableLogic
    private Integer deleted;
}

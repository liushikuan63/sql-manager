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

    /** 每批拉取行数（默认 10000） */
    private Integer batchSize;

    /** 批次间隔毫秒数（默认 0，避免对源/目标库造成过大压力） */
    private Integer batchIntervalMs;

    /** 任务状态: 1=待执行,2=运行中,3=已完成,4=失败,5=已暂停,6=已取消,7=排队中(已提交线程池但尚未开始执行) */
    private Integer status;

    private Long totalRows;
    private Long migratedRows;

    /** 断点续传: 最后一行主键值（序列化为字符串） */
    private String lastPkValue;

    /** 最近断点更新时间 */
    private LocalDateTime checkpointTime;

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

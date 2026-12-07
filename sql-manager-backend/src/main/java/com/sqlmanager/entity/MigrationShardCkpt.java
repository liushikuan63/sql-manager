package com.sqlmanager.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 迁移分片断点实体（v3.19 单大表表内分片并行读）。
 * <p>
 * 对应表 t_migration_shard_ckpt：每个 (taskId, shardNo) 记录一个分片的独立断点，
 * 使并行分片能各自续传（单 last_pk_value 无法表达多分片进度）。
 * 分片数 = tableShardParallel；仅在源表有数字单列主键且足够大时启用分片并行。
 */
@Data
@TableName("t_migration_shard_ckpt")
public class MigrationShardCkpt {

    private Long taskId;

    private Integer shardNo;

    /** 分片下界（首个游标列值） */
    private String loKey;

    /** 分片上界 */
    private String hiKey;

    /** 本分片最后已迁移主键 */
    private String lastPkValue;

    /** 本分片已迁移行数 */
    private Long migratedRows;

    /** 0=待执行，1=进行中，2=已完成，3=目标提交中（重启后必须人工核对） */
    private Integer status;

    private LocalDateTime updateTime;
}

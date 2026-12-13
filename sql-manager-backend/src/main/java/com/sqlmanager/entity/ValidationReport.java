package com.sqlmanager.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import java.time.LocalDateTime;

/**
 * 数据校验报告实体
 */
@Data
@TableName("t_validation_report")
public class ValidationReport {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long taskId;

    /** 校验方式: 1=行数比对,2=主键集合,3=按主键排序的前 N 行字段抽样 */
    private Integer checkType;

    /** 执行失败时计数均为 null，不能将未读取的计数表示为实际的 0。 */
    private Long srcCount;
    private Long destCount;
    private Long diffCount;

    /** 历史差异 JSON 或 version=1 的持久校验 job envelope（scope/status/coverage/details）。 */
    private String diffDetail;

    /** 校验结论: 0=尚未完成,1=一致,2=不一致,3=执行失败/取消/中断（数据一致性未判定） */
    private Integer result;

    /** 校验耗时(毫秒) */
    private Long durationMs;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
}

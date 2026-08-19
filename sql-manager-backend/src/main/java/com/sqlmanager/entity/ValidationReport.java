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

    /** 校验方式: 1=行数比对,2=主键哈希,3=抽样字段 */
    private Integer checkType;

    private Long srcCount;
    private Long destCount;
    private Long diffCount;

    /** 差异明细JSON */
    private String diffDetail;

    /** 校验结论: 1=一致,2=不一致 */
    private Integer result;

    /** 校验耗时(毫秒) */
    private Long durationMs;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
}

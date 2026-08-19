package com.sqlmanager.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import java.time.LocalDateTime;

/**
 * 类型映射规则实体
 */
@Data
@TableName("t_type_mapping")
public class TypeMapping {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 源库类型 */
    private String srcDbType;

    /** 目标库类型 */
    private String destDbType;

    /** 源类型表达式，如 VARCHAR2(n) */
    private String srcType;

    /** 目标类型 */
    private String destType;

    /** 匹配优先级: 100=兜底,200=精确,300=语义 */
    private Integer priority;

    /** 是否系统内置: 1=内置不可删,0=用户自定义 */
    private Integer isSystem;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}

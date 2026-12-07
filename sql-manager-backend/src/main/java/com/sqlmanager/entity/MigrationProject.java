package com.sqlmanager.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import java.time.LocalDateTime;

/**
 * 迁移项目实体
 */
@Data
@TableName("t_migration_project")
public class MigrationProject {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String name;

    /** 源数据源ID */
    private Long srcSourceId;

    /** 目标数据源ID */
    private Long destSourceId;

    /** 源 Schema（多个用逗号分隔） */
    private String srcSchema;

    /** 目标 Schema（多个用逗号分隔） */
    private String destSchema;

    /** 状态: 1=待执行,2=运行中,3=已完成,4=失败,5=已暂停,6=已取消 */
    private Integer status;

    /** DDL冲突策略(旧字段，仅在 createTableStrategy=1自动建表 且目标表已存在时生效): 1=跳过,2=覆盖,3=报错 */
    private Integer conflictStrategy;

    /** 建表策略: 1=自动建表(默认，不存在则创建、已存在按conflictStrategy处理) 2=覆盖建表(先DROP再CREATE) 3=跳过建表 4=仅当不存在时建表；NULL 时等同 1（向后兼容） */
    private Integer createTableStrategy;

    private String description;

    private Long createBy;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;

    @TableLogic
    private Integer deleted;
}

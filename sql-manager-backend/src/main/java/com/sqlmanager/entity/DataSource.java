package com.sqlmanager.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import java.time.LocalDateTime;

/**
 * 数据源实体
 */
@Data
@TableName("t_data_source")
public class DataSource {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String name;

    /** 数据库类型: MYSQL/ORACLE/POSTGRESQL/HIGHGO/DAMENG/SQLSERVER */
    private String dbType;

    private String host;

    private Integer port;

    /** 数据库名/SID */
    private String dbName;

    private String username;

    /** AES 加密存储 */
    private String password;

    private String charset;

    private Long createBy;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;

    @TableLogic
    private Integer deleted;
}

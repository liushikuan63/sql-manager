package com.sqlmanager.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * Project membership row (EXP-15A).
 *
 * <p>Logical deletion is handled explicitly instead of {@code @TableLogic}: the unique pair
 * {@code (project_id,user_id)} is permanent, so a removed member is reactivated by reusing the same
 * row rather than stacking historical duplicates.
 */
@Data
@TableName("t_project_member")
public class ProjectMember {

    public static final String OWNER = "OWNER";
    public static final String EDITOR = "EDITOR";
    public static final String VIEWER = "VIEWER";

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long projectId;

    private Long userId;

    /** OWNER / EDITOR / VIEWER; enforced by CHECK on PostgreSQL and H2. */
    private String role;

    /** Monotonic per-row revision used for optimistic concurrency. */
    private Long revision;

    private Long createBy;

    private Long updateBy;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;

    private Integer deleted;
}

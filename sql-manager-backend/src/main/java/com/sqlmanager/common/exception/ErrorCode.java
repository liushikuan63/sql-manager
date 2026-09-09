package com.sqlmanager.common.exception;

import lombok.AllArgsConstructor;
import lombok.Getter;

/**
 * 统一错误码枚举
 * 格式：模块前缀 + 4位数字
 * 1xxxx: 通用错误
 * 2xxxx: 数据源模块
 * 3xxxx: 迁移项目/任务模块
 * 4xxxx: 引擎模块
 */
@Getter
@AllArgsConstructor
public enum ErrorCode {

    // ===== 通用错误 1xxxx =====
    SUCCESS(0, "result.success", "操作成功"),
    PARAM_ERROR(10001, "error.param", "参数错误"),
    UNAUTHORIZED(10002, "error.unauthorized", "未登录或登录已过期"),
    FORBIDDEN(10003, "error.forbidden", "无操作权限"),
    DATA_NOT_FOUND(10004, "error.notFound", "数据不存在"),
    DATA_DUPLICATE(10005, "error.duplicate", "数据已存在"),
    INTERNAL_ERROR(10999, "error.internal", "系统内部错误"),

    // ===== 数据源模块 2xxxx =====
    SOURCE_CONNECT_FAIL(20001, "error.source.connect", "数据源连接失败"),
    SOURCE_NOT_FOUND(20002, "error.source.notFound", "数据源不存在"),
    SOURCE_IN_USE(20003, "error.source.inUse", "数据源正在被项目使用，无法删除"),

    // ===== 迁移项目/任务模块 3xxxx =====
    PROJECT_NOT_FOUND(30001, "error.project.notFound", "迁移项目不存在"),
    TASK_STATUS_INVALID(30002, "error.task.statusInvalid", "任务状态不允许此操作"),
    TASK_NOT_FOUND(30003, "error.task.notFound", "迁移任务不存在"),
    TASK_RUNNING(30004, "error.task.running", "有任务正在运行，请先停止"),
    CONCURRENCY_LIMIT(30005, "error.task.concurrency", "已达最大并发任务数限制"),
    TASK_STATE_CONFLICT(30006, "error.task.stateConflict", "任务状态已被并发修改，请刷新后重试"),

    // ===== 引擎模块 4xxxx =====
    TYPE_MAPPING_NOT_FOUND(40001, "error.typeMapping.notFound", "未找到匹配的类型映射规则"),
    DDL_GENERATE_FAIL(40002, "error.ddl.generate", "DDL 生成失败"),
    METADATA_EXTRACT_FAIL(40003, "error.metadata.extract", "元数据采集失败"),
    MIGRATION_EXECUTE_FAIL(40004, "error.migration.execute", "迁移执行失败"),
    VALIDATION_EXECUTE_FAIL(40005, "error.validation.execute", "数据校验执行失败"),
    CHECKPOINT_INVALID(40006, "error.checkpoint.invalid", "断点数据异常，无法安全续传"),
    MIGRATION_DATA_INCOMPLETE(40007, "error.migration.incomplete", "迁移数据不完整，拒绝标记为已完成");

    private final int code;
    /** Stable client contract; localized text is resolved per request. */
    private final String messageKey;
    /** Legacy default used only when the i18n service is unavailable. */
    private final String message;
}

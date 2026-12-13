package com.sqlmanager.common.exception;

import com.sqlmanager.common.i18n.I18nMessageService;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.common.security.ProjectAccessException;
import com.sqlmanager.service.validation.ValidationRepairException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.BindException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import javax.validation.ConstraintViolationException;

/**
 * 全局异常处理器：统一捕获异常并返回 Result&lt;T&gt; 格式响应
 *
 * 设计规范（参考《阿里巴巴 Java 开发手册》异常处理规约 + Spring Boot 生产级规范）：
 * 1. 按异常类型分优先级处理，Spring 自动选择最具体的处理器（子类先于父类）
 * 2. 参数类异常统一返回 PARAM_ERROR(10001)，不区分具体类型，便于前端统一提示
 * 3. 兜底处理不向客户端泄露内部异常细节（堆栈/路径），仅返回通用错误文案，
 *    完整堆栈只写入服务端日志（安全性：防止 SQL/路径信息被探测）
 * 4. 业务异常由 BusinessException 携带错误码，直接透传
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    @Autowired(required = false)
    private I18nMessageService messages;

    @ExceptionHandler(ValidationRepairException.class)
    public Result<?> handleValidationRepair(ValidationRepairException error) {
        return Result.localizedFail(error.getStatus(),
                text(error.getMessageKey(), "修复记录需要核对，暂不能执行此操作"), error.getMessageKey());
    }

    /** EXP-15A: project ACL denials keep a same-shape 404/403/409 and a stable message key. */
    @ExceptionHandler(ProjectAccessException.class)
    public Result<?> handleProjectAccess(ProjectAccessException error) {
        return Result.localizedFail(error.getStatus(),
                text(error.getMessageKey(), error.getMessage()), error.getMessageKey());
    }

    /** EXP-15B: secret API failures keep a stable status and message key. */
    @ExceptionHandler(com.sqlmanager.common.security.SecretException.class)
    public Result<?> handleSecret(com.sqlmanager.common.security.SecretException error) {
        return Result.localizedFail(error.getStatus(),
                text(error.getMessageKey(), error.getMessage()), error.getMessageKey());
    }

    /** EXP-15C: asset API failures carry a stable status and error code. */
    @ExceptionHandler(com.sqlmanager.common.security.EtlAssetException.class)
    public Result<?> handleEtlAsset(com.sqlmanager.common.security.EtlAssetException error) {
        return Result.localizedFail(error.getStatus(), error.getMessage(), error.getErrorCode());
    }

    /** EXP-15B: an unavailable audit chain must surface as 503, never as an unrecorded success. */
    @ExceptionHandler(com.sqlmanager.service.audit.AuditUnavailableException.class)
    public Result<?> handleAuditUnavailable(com.sqlmanager.service.audit.AuditUnavailableException error) {
        log.error("审计链不可用", error);
        return Result.localizedFail(503, text("audit.unavailable", "审计服务不可用，操作已取消"),
                "audit.unavailable");
    }

    /** A non-verifying stored audit chain fails closed; it is never silently rebuilt. */
    @ExceptionHandler(com.sqlmanager.service.audit.AuditIntegrityException.class)
    public Result<?> handleAuditIntegrity(com.sqlmanager.service.audit.AuditIntegrityException error) {
        log.error("审计链校验失败", error);
        return Result.localizedFail(503, text("audit.corrupt", "审计链校验失败，服务已拒绝该操作"),
                "audit.corrupt");
    }

    /** 业务异常：直接透传错误码与文案 */
    @ExceptionHandler(BusinessException.class)
    public Result<?> handleBusinessException(BusinessException e) {
        log.warn("业务异常: code={}, message={}", e.getCode(), e.getMessage());
        if (e.getErrorCode() != null) {
            return localized(e.getErrorCode());
        }
        return Result.fail(e.getCode(), e.getMessage());
    }

    /** @RequestBody + @Valid 校验失败（JSON 请求体） */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public Result<?> handleValidationException(MethodArgumentNotValidException e) {
        String message = e.getBindingResult().getFieldErrors().stream()
                .map(fe -> fe.getField() + ": " + fe.getDefaultMessage())
                .reduce((a, b) -> a + "; " + b)
                .orElse(text("validation.failed", "参数校验失败"));
        return Result.localizedFail(ErrorCode.PARAM_ERROR.getCode(), message, "validation.failed");
    }

    /** 表单绑定异常（form-data 请求） */
    @ExceptionHandler(BindException.class)
    public Result<?> handleBindException(BindException e) {
        String message = e.getFieldErrors().stream()
                .map(fe -> fe.getField() + ": " + fe.getDefaultMessage())
                .reduce((a, b) -> a + "; " + b)
                .orElse(text("validation.bindingFailed", "参数绑定失败"));
        return Result.localizedFail(ErrorCode.PARAM_ERROR.getCode(), message, "validation.bindingFailed");
    }

    /** Bean 约束校验失败（@Validated 方法参数场景，如 Controller 方法级校验） */
    @ExceptionHandler(ConstraintViolationException.class)
    public Result<?> handleConstraintViolation(ConstraintViolationException e) {
        String message = e.getConstraintViolations().stream()
                .map(v -> v.getPropertyPath() + ": " + v.getMessage())
                .reduce((a, b) -> a + "; " + b)
                .orElse(text("validation.failed", "参数校验失败"));
        return Result.localizedFail(ErrorCode.PARAM_ERROR.getCode(), message, "validation.failed");
    }

    /** 请求体不可读（JSON 格式错误、字段类型不匹配等） */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public Result<?> handleNotReadable(HttpMessageNotReadableException e) {
        log.warn("请求体解析失败: {}", e.getMessage());
        return Result.localizedFail(ErrorCode.PARAM_ERROR.getCode(),
                text("request.body.invalid", "请求体格式错误或字段类型不匹配"), "request.body.invalid");
    }

    /** 缺少必需的请求参数 */
    @ExceptionHandler(MissingServletRequestParameterException.class)
    public Result<?> handleMissingParam(MissingServletRequestParameterException e) {
        log.warn("缺少必需请求参数: {}", e.getParameterName());
        return Result.localizedFail(ErrorCode.PARAM_ERROR.getCode(),
                text("request.parameter.missing", "缺少必需参数：" + e.getParameterName(), e.getParameterName()),
                "request.parameter.missing");
    }

    /** 路径参数类型转换失败（如 /tasks/abc/progress） */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public Result<?> handleTypeMismatch(MethodArgumentTypeMismatchException e) {
        log.warn("参数类型不匹配: {}={}", e.getName(), e.getValue());
        return Result.localizedFail(ErrorCode.PARAM_ERROR.getCode(),
                text("request.parameter.typeMismatch", "参数类型不匹配：" + e.getName(), e.getName()),
                "request.parameter.typeMismatch");
    }

    /** Explicit client-side value errors raised by controller validation helpers. */
    @ExceptionHandler(IllegalArgumentException.class)
    public Result<?> handleIllegalArgument(IllegalArgumentException e) {
        log.warn("请求参数非法: {}", e.getMessage());
        return Result.fail(ErrorCode.PARAM_ERROR.getCode(), e.getMessage());
    }

    /** 请求方法不支持（GET 调 POST 接口等） */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public Result<?> handleMethodNotSupported(HttpRequestMethodNotSupportedException e) {
        log.warn("请求方法不支持: {} {}", e.getMethod(), e.getMessage());
        return Result.localizedFail(ErrorCode.PARAM_ERROR.getCode(),
                text("request.method.unsupported", "请求方法不支持：" + e.getMethod(), e.getMethod()),
                "request.method.unsupported");
    }

    /** 空指针异常：日志记录完整堆栈，响应不泄露细节 */
    @ExceptionHandler(NullPointerException.class)
    public Result<?> handleNullPointer(NullPointerException e) {
        log.error("系统内部错误(NPE)", e);
        return localized(ErrorCode.INTERNAL_ERROR);
    }

    /** 兜底：未知异常，日志记录完整堆栈，响应统一为通用文案（不泄露内部细节） */
    @ExceptionHandler(Exception.class)
    public Result<?> handleException(Exception e) {
        log.error("系统内部错误", e);
        return localized(ErrorCode.INTERNAL_ERROR);
    }

    private Result<?> localized(ErrorCode errorCode) {
        return Result.localizedFail(errorCode.getCode(),
                text(errorCode.getMessageKey(), errorCode.getMessage()), errorCode.getMessageKey());
    }

    private String text(String key, String fallback, Object... args) {
        return messages == null ? fallback : messages.get(key, fallback, args);
    }
}

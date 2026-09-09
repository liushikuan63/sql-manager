package com.sqlmanager.common.result;

import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 统一响应体
 * 所有 API 接口返回此格式：{ code, message, data }
 */
@Data
@NoArgsConstructor
public class Result<T> {

    private int code;
    private String message;
    private T data;
    /** Stable translation key. Existing clients can continue to use message. */
    private String messageKey;
    /** Optional positional arguments for a stable translation key. */
    private Object[] messageArgs;

    public Result(int code, String message, T data) {
        this(code, message, data, null);
    }

    public Result(int code, String message, T data, String messageKey) {
        this(code, message, data, messageKey, null);
    }

    public Result(int code, String message, T data, String messageKey, Object[] messageArgs) {
        this.code = code;
        this.message = message;
        this.data = data;
        this.messageKey = messageKey;
        this.messageArgs = messageArgs;
    }

    public static <T> Result<T> success(T data) {
        return new Result<>(0, "操作成功", data, "result.success");
    }

    public static <T> Result<T> success() {
        return new Result<>(0, "操作成功", null, "result.success");
    }

    /**
     * 操作成功并返回消息（无业务数据）
     */
    public static Result<String> successMsg(String message) {
        return new Result<>(0, message, null);
    }

    public static <T> Result<T> fail(String message) {
        return new Result<>(500, message, null);
    }

    public static <T> Result<T> fail(int code, String message) {
        return new Result<>(code, message, null);
    }

    public static <T> Result<T> localizedSuccess(T data, String message, String messageKey) {
        return new Result<>(0, message, data, messageKey);
    }

    public static <T> Result<T> localizedFail(int code, String message, String messageKey) {
        return new Result<>(code, message, null, messageKey);
    }

    public static <T> Result<T> localizedFail(int code, String message, String messageKey, Object... messageArgs) {
        return new Result<>(code, message, null, messageKey, messageArgs);
    }
}

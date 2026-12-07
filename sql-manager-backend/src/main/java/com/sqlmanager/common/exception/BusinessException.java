package com.sqlmanager.common.exception;

import lombok.Getter;

/**
 * 业务异常（可预期的业务逻辑错误）
 * 与系统异常（RuntimeException 等）区分，全局异常处理器会捕获并返回友好提示
 */
@Getter
public class BusinessException extends RuntimeException {

    private final int code;
    private final ErrorCode errorCode;

    public BusinessException(String message) {
        super(message);
        this.code = 500;
        this.errorCode = null;
    }

    public BusinessException(int code, String message) {
        super(message);
        this.code = code;
        this.errorCode = null;
    }

    public BusinessException(ErrorCode errorCode) {
        super(errorCode.getMessage());
        this.code = errorCode.getCode();
        this.errorCode = errorCode;
    }
}

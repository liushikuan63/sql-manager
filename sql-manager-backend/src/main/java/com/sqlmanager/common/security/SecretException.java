package com.sqlmanager.common.security;

/** Stable status/message pair for secret API failures (EXP-15B v8). */
public class SecretException extends RuntimeException {

    private final int status;
    private final String messageKey;

    public SecretException(int status, String messageKey, String message) {
        super(message);
        this.status = status;
        this.messageKey = messageKey;
    }

    public int getStatus() {
        return status;
    }

    public String getMessageKey() {
        return messageKey;
    }

    public static SecretException notFound() {
        return new SecretException(404, "secret.notFound", "密钥不存在或无权访问");
    }

    public static SecretException forbidden() {
        return new SecretException(403, "secret.forbidden", "当前用户无权执行该密钥操作");
    }

    public static SecretException conflict(String key, String message) {
        return new SecretException(409, key, message);
    }

    public static SecretException invalid(String key, String message) {
        return new SecretException(400, key, message);
    }

    public static SecretException unavailable(String message) {
        return new SecretException(503, "secret.auditUnavailable", message);
    }
}

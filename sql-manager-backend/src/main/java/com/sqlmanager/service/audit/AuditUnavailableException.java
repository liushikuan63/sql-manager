package com.sqlmanager.service.audit;

/**
 * Audit storage is unavailable or the chain could not be locked/appended. Callers must surface a
 * 503 and must not perform the business mutation without a durable audit record (EXP-15B).
 */
public class AuditUnavailableException extends RuntimeException {

    public AuditUnavailableException(String message) {
        super(message);
    }

    public AuditUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}

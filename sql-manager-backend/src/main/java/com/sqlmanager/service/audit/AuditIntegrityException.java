package com.sqlmanager.service.audit;

/**
 * Stored audit history does not verify: a gap, a broken link, a forged hash or a head that
 * disagrees with the last event. Readiness must fail closed; the chain is never silently rebuilt.
 */
public class AuditIntegrityException extends RuntimeException {

    public AuditIntegrityException(String message) {
        super(message);
    }
}

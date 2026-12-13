package com.sqlmanager.service.validation;

/** Stable, non-sensitive repair refusal shared by admission endpoints. */
public class ValidationRepairException extends RuntimeException {
    private final int status;
    private final String messageKey;

    public ValidationRepairException(int status, String reason) {
        super("Validation repair requires review (" + reason + ")");
        this.status = status;
        this.messageKey = "validation.repairFlow." + reason;
    }

    public int getStatus() { return status; }
    public String getMessageKey() { return messageKey; }
}

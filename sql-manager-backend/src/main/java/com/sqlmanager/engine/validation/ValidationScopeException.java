package com.sqlmanager.engine.validation;

/** A supported comparison cannot be established; never interpret this as a data mismatch. */
public class ValidationScopeException extends RuntimeException {
    private final String messageKey;

    public ValidationScopeException(String messageKey) {
        super(messageKey);
        this.messageKey = messageKey;
    }

    public String getMessageKey() { return messageKey; }
}

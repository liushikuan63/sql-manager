package com.sqlmanager.service.etl;

/** Safe control-plane error. Never wrap JDBC exceptions, connection details or submitted JSON. */
public final class EtlFlowException extends RuntimeException {
    private final String code;
    private final int status;

    public EtlFlowException(String code, int status) {
        super(code, null, false, false);
        this.code = code;
        this.status = status;
    }

    public String getCode() { return code; }
    public int getStatus() { return status; }
}

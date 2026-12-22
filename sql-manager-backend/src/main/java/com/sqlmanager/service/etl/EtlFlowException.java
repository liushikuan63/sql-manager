package com.sqlmanager.service.etl;

/** Safe control-plane error. Never wrap JDBC exceptions, connection details or submitted JSON. */
public final class EtlFlowException extends RuntimeException {
    private final String code;
    private final int status;
    private final boolean replayClaimBlocked;

    public EtlFlowException(String code, int status) {
        this(code, status, false);
    }

    private EtlFlowException(String code, int status, boolean replayClaimBlocked) {
        super(code, null, false, false);
        this.code = code;
        this.status = status;
        this.replayClaimBlocked = replayClaimBlocked;
    }

    /** Only for conflicts with another receipt, after checking the caller's key under the parent lock. */
    public static EtlFlowException replayBlockedByAnotherClaim(boolean unknown) {
        return unknown ? new EtlFlowException("ETL_REPLAY_OUTCOME_UNKNOWN", 503, true)
                : new EtlFlowException("ETL_REPLAY_IN_PROGRESS", 409, true);
    }

    /** Only after the parent lock proves the key never claimed a receipt. */
    public static EtlFlowException replayBlockedByReservation(boolean legacy) {
        return new EtlFlowException(legacy ? "ETL_LEGACY_TARGET_UNRESOLVED" : "ETL_TARGET_BUSY", 409, true);
    }

    public boolean isReplayClaimBlocked() { return replayClaimBlocked; }

    public String getCode() { return code; }
    public int getStatus() { return status; }
}

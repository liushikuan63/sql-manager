package com.sqlmanager.etl.connector.jdbc;

import java.util.Set;

/**
 * A bounded DAG operator (LOOKUP / JOIN) rejected its input while reading, i.e. strictly before
 * the commit boundary. Carries only a safe machine code: no row, field or configuration text.
 */
public final class DagOperatorFailure extends Exception {
    private static final Set<FailureCode> CODES = Set.of(
            FailureCode.LOOKUP_DUPLICATE_KEY, FailureCode.LOOKUP_LIMIT_EXCEEDED,
            FailureCode.JOIN_LIMIT_EXCEEDED, FailureCode.JOIN_CARDINALITY_EXCEEDED);

    private final FailureCode code;

    public DagOperatorFailure(FailureCode code) {
        super(code == null ? "DAG_OPERATOR_FAILURE" : code.name());
        if (code == null || !CODES.contains(code)) throw new IllegalArgumentException("INVALID_DAG_OPERATOR_CODE");
        this.code = code;
    }

    public FailureCode code() { return code; }
}

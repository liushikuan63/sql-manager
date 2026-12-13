package com.sqlmanager.etl.graph;

import java.util.Objects;

/** Topology rejection. Consumers should branch on code(), never parse the message. */
public final class GraphValidationException extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;
    private final GraphErrorCode code;

    public GraphValidationException(GraphErrorCode code, String message) {
        super(message);
        this.code = Objects.requireNonNull(code, "code");
    }

    public GraphErrorCode code() {
        return code;
    }
}

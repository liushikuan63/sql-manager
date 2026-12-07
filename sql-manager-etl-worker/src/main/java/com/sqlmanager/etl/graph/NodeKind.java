package com.sqlmanager.etl.graph;

import java.util.List;

/**
 * Planned topology vocabulary only, not a registry of implemented operators.
 * Callers must supply their actual available kinds to GraphValidator.validate.
 * Port names are fixed, lower-case and case-sensitive.
 */
public enum NodeKind {
    JDBC_SOURCE(List.of(), List.of("out")),
    FILE_SOURCE(List.of(), List.of("out")),
    HTTP_SOURCE(List.of(), List.of("out")),
    SELECT,
    MAP,
    FILTER,
    TYPE_CAST,
    NULL_POLICY,
    STRING,
    NUMBER,
    DATE,
    ROUTE(List.of("in"), List.of("matched", "unmatched")),
    UNION,
    LOOKUP(List.of("main", "lookup"), List.of("out")),
    JOIN(List.of("left", "right"), List.of("out")),
    AGGREGATE,
    JDBC_SINK(List.of("in"), List.of()),
    FILE_SINK(List.of("in"), List.of());

    private final List<String> inputPorts;
    private final List<String> outputPorts;

    NodeKind() {
        this(List.of("in"), List.of("out"));
    }

    NodeKind(List<String> inputPorts, List<String> outputPorts) {
        this.inputPorts = List.copyOf(inputPorts);
        this.outputPorts = List.copyOf(outputPorts);
    }

    public List<String> inputPorts() {
        return inputPorts;
    }

    public List<String> outputPorts() {
        return outputPorts;
    }

    public boolean isSource() {
        return inputPorts.isEmpty();
    }

    public boolean isSink() {
        return outputPorts.isEmpty();
    }
}

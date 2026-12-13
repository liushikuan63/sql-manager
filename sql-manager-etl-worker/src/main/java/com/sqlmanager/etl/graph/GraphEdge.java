package com.sqlmanager.etl.graph;

/** Immutable directed connection between explicitly named ports. Validation is explicit. */
public record GraphEdge(String id, String sourceNode, String sourcePort, String targetNode, String targetPort) {
}

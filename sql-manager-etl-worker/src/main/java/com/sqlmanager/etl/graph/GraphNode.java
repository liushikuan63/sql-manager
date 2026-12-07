package com.sqlmanager.etl.graph;

/** Immutable topology identity only; contains no connection settings, credentials or executable configuration. */
public record GraphNode(String id, NodeKind kind) {
}

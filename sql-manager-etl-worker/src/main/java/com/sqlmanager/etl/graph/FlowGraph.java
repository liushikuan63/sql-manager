package com.sqlmanager.etl.graph;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Immutable topology snapshot. Construction is not topology, configuration or publication validation.
 * Invalid elements are retained for GraphValidator to diagnose with stable error codes.
 */
public record FlowGraph(List<GraphNode> nodes, List<GraphEdge> edges) {
    public FlowGraph {
        if (nodes == null || edges == null) {
            throw new GraphValidationException(GraphErrorCode.INVALID_GRAPH, "Nodes and edges are required");
        }
        nodes = Collections.unmodifiableList(new ArrayList<>(nodes));
        edges = Collections.unmodifiableList(new ArrayList<>(edges));
    }
}

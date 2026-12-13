package com.sqlmanager.etl.graph;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeMap;

import static com.sqlmanager.etl.graph.GraphErrorCode.*;

/**
 * Stateless topology validator, not a configuration, execution or security/publication gate.
 * Each call must declare the caller's actually available kinds. IDs are exact and case-sensitive,
 * nonblank and at most 128 UTF-16 code units. Node IDs and edge IDs have separate namespaces.
 * Returns an immutable topological order, choosing the lexicographically smallest ready ID.
 * Self-loops/cycles are checked before input/output cardinalities. Within each validation phase,
 * semantic node/edge checks use ID order for deterministic diagnostics.
 */
public final class GraphValidator {
    public static final int MAX_NODES = 128;
    public static final int MAX_EDGES = 512;
    public static final int MAX_ID_LENGTH = 128;

    public List<GraphNode> validate(FlowGraph graph, Set<NodeKind> availableKinds) {
        if (graph == null) throw failure(INVALID_GRAPH, "Graph is required");
        if (availableKinds == null) throw failure(INVALID_CAPABILITIES, "Explicit available kinds are required");
        Set<NodeKind> capabilities = EnumSet.noneOf(NodeKind.class);
        for (NodeKind kind : availableKinds) {
            if (kind == null) throw failure(INVALID_CAPABILITIES, "Available kinds must not contain null");
            capabilities.add(kind);
        }
        if (graph.nodes().size() > MAX_NODES) throw failure(NODE_LIMIT_EXCEEDED, "At most 128 nodes are allowed");
        if (graph.edges().size() > MAX_EDGES) throw failure(EDGE_LIMIT_EXCEEDED, "At most 512 edges are allowed");

        Map<String, GraphNode> nodes = new TreeMap<>();
        for (GraphNode node : graph.nodes()) {
            if (node == null || node.kind() == null) throw failure(INVALID_NODE, "Node and kind are required");
            validateId(node.id());
            if (nodes.putIfAbsent(node.id(), node) != null) throw failure(DUPLICATE_NODE_ID, "Duplicate node ID: " + node.id());
        }
        for (GraphNode node : nodes.values()) {
            if (!capabilities.contains(node.kind())) throw failure(UNSUPPORTED_NODE, "Unavailable node kind at: " + node.id());
        }
        List<String> sources = nodes.values().stream().filter(node -> node.kind().isSource()).map(GraphNode::id).toList();
        List<String> sinks = nodes.values().stream().filter(node -> node.kind().isSink()).map(GraphNode::id).toList();
        if (sources.isEmpty()) throw failure(MISSING_SOURCE, "Graph requires at least one source");
        if (sinks.isEmpty()) throw failure(MISSING_SINK, "Graph requires at least one sink");

        Map<String, GraphEdge> edges = new TreeMap<>();
        for (GraphEdge edge : graph.edges()) {
            if (edge == null) throw failure(INVALID_EDGE, "Edge must not be null");
            validateId(edge.id());
            if (edges.putIfAbsent(edge.id(), edge) != null) throw failure(DUPLICATE_EDGE_ID, "Duplicate edge ID: " + edge.id());
        }
        Map<String, List<String>> successors = new HashMap<>();
        Map<String, List<String>> predecessors = new HashMap<>();
        Map<String, Integer> indegree = new HashMap<>();
        Map<Port, Integer> inputCounts = new HashMap<>();
        Map<Port, Integer> outputCounts = new HashMap<>();
        for (String id : nodes.keySet()) {
            successors.put(id, new ArrayList<>());
            predecessors.put(id, new ArrayList<>());
            indegree.put(id, 0);
        }
        Set<Connection> connections = new HashSet<>();
        for (GraphEdge edge : edges.values()) {
            GraphNode source = edge.sourceNode() == null ? null : nodes.get(edge.sourceNode());
            GraphNode target = edge.targetNode() == null ? null : nodes.get(edge.targetNode());
            if (source == null || target == null) throw failure(UNKNOWN_NODE, "Unknown endpoint at edge: " + edge.id());
            if (source.id().equals(target.id())) throw failure(SELF_LOOP, "Self-loop at edge: " + edge.id());
            if (edge.sourcePort() == null || edge.targetPort() == null
                    || !source.kind().outputPorts().contains(edge.sourcePort())
                    || !target.kind().inputPorts().contains(edge.targetPort())) {
                throw failure(UNKNOWN_PORT, "Unknown or wrong-direction port at edge: " + edge.id());
            }
            Connection connection = new Connection(source.id(), edge.sourcePort(), target.id(), edge.targetPort());
            if (!connections.add(connection)) throw failure(DUPLICATE_EDGE, "Duplicate connection at edge: " + edge.id());
            inputCounts.merge(new Port(target.id(), edge.targetPort()), 1, Integer::sum);
            outputCounts.merge(new Port(source.id(), edge.sourcePort()), 1, Integer::sum);
            successors.get(source.id()).add(target.id());
            predecessors.get(target.id()).add(source.id());
            indegree.merge(target.id(), 1, Integer::sum);
        }

        List<GraphNode> order = topologicalOrder(nodes, successors, indegree);
        for (GraphNode node : nodes.values()) {
            for (String port : node.kind().inputPorts()) {
                int count = inputCounts.getOrDefault(new Port(node.id(), port), 0);
                boolean valid = node.kind() == NodeKind.UNION ? count >= 2 : count == 1;
                if (!valid) throw failure(INVALID_INPUT_COUNT, "Invalid input count at node/port: " + node.id() + "/" + port);
            }
            // Every declared output is required, including both ROUTE branches. Fan-out is allowed.
            for (String port : node.kind().outputPorts()) {
                if (outputCounts.getOrDefault(new Port(node.id(), port), 0) == 0) {
                    throw failure(MISSING_OUTPUT, "Unconnected output at node/port: " + node.id() + "/" + port);
                }
            }
        }
        Set<String> fromSource = reachable(sources, successors);
        Set<String> toSink = reachable(sinks, predecessors);
        for (String id : nodes.keySet()) {
            if (!fromSource.contains(id)) throw failure(UNREACHABLE_NODE, "Node is not reachable from any source: " + id);
            if (!toSink.contains(id)) throw failure(NO_PATH_TO_SINK, "Node cannot reach any sink: " + id);
        }
        return List.copyOf(order);
    }

    private static void validateId(String id) {
        if (id == null || id.isBlank() || id.length() > MAX_ID_LENGTH) {
            throw failure(INVALID_ID, "IDs must be nonblank and at most 128 UTF-16 code units");
        }
    }

    private static List<GraphNode> topologicalOrder(Map<String, GraphNode> nodes,
                                                   Map<String, List<String>> successors,
                                                   Map<String, Integer> indegree) {
        Map<String, Integer> remaining = new HashMap<>(indegree);
        PriorityQueue<String> ready = new PriorityQueue<>();
        for (String id : nodes.keySet()) {
            if (remaining.get(id) == 0) ready.add(id);
        }
        List<GraphNode> order = new ArrayList<>(nodes.size());
        while (!ready.isEmpty()) {
            String id = ready.remove();
            order.add(nodes.get(id));
            for (String target : successors.get(id)) {
                if (remaining.merge(target, -1, Integer::sum) == 0) ready.add(target);
            }
        }
        if (order.size() != nodes.size()) throw failure(CYCLE, "Graph contains a directed cycle");
        return order;
    }

    private static Set<String> reachable(List<String> starts, Map<String, List<String>> adjacency) {
        Set<String> visited = new HashSet<>(starts);
        ArrayDeque<String> queue = new ArrayDeque<>(starts);
        while (!queue.isEmpty()) {
            for (String next : adjacency.get(queue.removeFirst())) {
                if (visited.add(next)) queue.addLast(next);
            }
        }
        return visited;
    }

    private static GraphValidationException failure(GraphErrorCode code, String message) {
        return new GraphValidationException(code, message);
    }

    private record Port(String node, String port) {
    }

    private record Connection(String source, String sourcePort, String target, String targetPort) {
    }
}

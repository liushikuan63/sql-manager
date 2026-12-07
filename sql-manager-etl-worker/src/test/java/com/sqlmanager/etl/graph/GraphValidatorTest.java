package com.sqlmanager.etl.graph;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.stream.Stream;

import static com.sqlmanager.etl.graph.GraphErrorCode.*;
import static com.sqlmanager.etl.graph.NodeKind.*;
import static org.junit.jupiter.api.Assertions.*;

class GraphValidatorTest {
    private final GraphValidator validator = new GraphValidator();
    // Explicit test capability fixture, not a production default or an executability claim.
    private static final Set<NodeKind> TEST_CAPABILITIES = EnumSet.allOf(NodeKind.class);

    private static GraphNode n(String id, NodeKind kind) {
        return new GraphNode(id, kind);
    }

    private static GraphEdge e(String id, String source, String sourcePort, String target, String targetPort) {
        return new GraphEdge(id, source, sourcePort, target, targetPort);
    }

    private static GraphEdge e(String id, String source, String target) {
        return e(id, source, "out", target, "in");
    }

    private static FlowGraph linear(NodeKind middle) {
        return new FlowGraph(List.of(n("sink", FILE_SINK), n("source", FILE_SOURCE), n("middle", middle)),
                List.of(e("b", "middle", "sink"), e("a", "source", "middle")));
    }

    private void error(GraphErrorCode expected, FlowGraph graph) {
        GraphValidationException failure = assertThrows(GraphValidationException.class,
                () -> validator.validate(graph, TEST_CAPABILITIES));
        assertEquals(expected, failure.code(), failure.getMessage());
        assertNotNull(failure.getMessage());
    }

    @Test
    void declaresAllPlannedKindsWithoutDeclaringTheirImplementationAvailable() {
        assertEquals(Set.of(JDBC_SOURCE, FILE_SOURCE, HTTP_SOURCE, SELECT, MAP, FILTER, TYPE_CAST,
                NULL_POLICY, STRING, NUMBER, DATE, ROUTE, UNION, LOOKUP, JOIN, AGGREGATE,
                JDBC_SINK, FILE_SINK), EnumSet.allOf(NodeKind.class));
        GraphValidationException failure = assertThrows(GraphValidationException.class,
                () -> validator.validate(linear(MAP), Set.of(FILE_SOURCE, FILE_SINK)));
        assertEquals(UNSUPPORTED_NODE, failure.code());
        failure = assertThrows(GraphValidationException.class,
                () -> validator.validate(linear(MAP), Set.of()));
        assertEquals(UNSUPPORTED_NODE, failure.code());
    }

    @ParameterizedTest
    @EnumSource(value = NodeKind.class, names = {"SELECT", "MAP", "FILTER", "TYPE_CAST", "NULL_POLICY",
            "STRING", "NUMBER", "DATE", "AGGREGATE"})
    void acceptsLinearChainForEachUnaryKind(NodeKind middle) {
        List<GraphNode> sorted = validator.validate(linear(middle), Set.of(FILE_SOURCE, middle, FILE_SINK));
        assertEquals(List.of("source", "middle", "sink"), sorted.stream().map(GraphNode::id).toList());
        assertThrows(UnsupportedOperationException.class, sorted::clear);
    }

    @ParameterizedTest
    @EnumSource(value = NodeKind.class, names = {"JDBC_SOURCE", "FILE_SOURCE", "HTTP_SOURCE"})
    void acceptsEachDeclaredSourceWithExplicitCapability(NodeKind source) {
        FlowGraph graph = new FlowGraph(List.of(n("s", source), n("t", JDBC_SINK)), List.of(e("e", "s", "t")));
        assertEquals(2, validator.validate(graph, Set.of(source, JDBC_SINK)).size());
    }

    @Test
    void routeRequiresAndAcceptsBothConnectedBranches() {
        List<GraphNode> nodes = List.of(n("s", FILE_SOURCE), n("r", ROUTE), n("a", FILE_SINK), n("b", FILE_SINK));
        GraphEdge start = e("e1", "s", "r");
        GraphEdge matched = e("e2", "r", "matched", "a", "in");
        GraphEdge unmatched = e("e3", "r", "unmatched", "b", "in");
        assertEquals(4, validator.validate(new FlowGraph(nodes, List.of(start, matched, unmatched)), TEST_CAPABILITIES).size());
        // Remove the now-unused sink so each negative fixture has only the missing route branch defect.
        error(MISSING_OUTPUT, new FlowGraph(List.of(n("s", FILE_SOURCE), n("r", ROUTE), n("a", FILE_SINK)),
                List.of(start, matched)));
        error(MISSING_OUTPUT, new FlowGraph(List.of(n("s", FILE_SOURCE), n("r", ROUTE), n("b", FILE_SINK)),
                List.of(start, unmatched)));
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 3})
    void unionAcceptsMultipleUpstreamsOnIn(int count) {
        List<GraphNode> nodes = new ArrayList<>(List.of(n("u", UNION), n("t", FILE_SINK)));
        List<GraphEdge> edges = new ArrayList<>(List.of(e("end", "u", "t")));
        for (int i = 0; i < count; i++) {
            nodes.add(n("s" + i, FILE_SOURCE));
            edges.add(e("e" + i, "s" + i, "u"));
        }
        assertEquals(count + 2, validator.validate(new FlowGraph(nodes, edges), TEST_CAPABILITIES).size());
    }

    @Test
    void unionRejectsOneAndZeroInputs() {
        error(INVALID_INPUT_COUNT, linear(UNION));
        error(INVALID_INPUT_COUNT, new FlowGraph(List.of(n("a-union", UNION), n("s", FILE_SOURCE),
                n("t", FILE_SINK), n("t2", FILE_SINK)), List.of(e("e1", "s", "t"), e("e2", "a-union", "t2"))));
    }

    static Stream<Arguments> binaryPorts() {
        return Stream.of(Arguments.of(JOIN, "left", "right"), Arguments.of(LOOKUP, "main", "lookup"));
    }

    @ParameterizedTest
    @MethodSource("binaryPorts")
    void joinAndLookupRequireExactlyOneInputOnBothSides(NodeKind kind, String first, String second) {
        List<GraphNode> nodes = List.of(n("s1", FILE_SOURCE), n("s2", FILE_SOURCE), n("a-op", kind), n("t", FILE_SINK));
        GraphEdge left = e("e1", "s1", "out", "a-op", first);
        GraphEdge right = e("e2", "s2", "out", "a-op", second);
        GraphEdge end = e("e3", "a-op", "t");
        assertEquals(4, validator.validate(new FlowGraph(nodes, List.of(left, right, end)), TEST_CAPABILITIES).size());
        error(INVALID_INPUT_COUNT, new FlowGraph(nodes, List.of(left, end)));
        error(INVALID_INPUT_COUNT, new FlowGraph(nodes, List.of(right, end)));
        error(INVALID_INPUT_COUNT, new FlowGraph(nodes, List.of(left, right, end,
                e("e4", "s2", "out", "a-op", first))));
        error(INVALID_INPUT_COUNT, new FlowGraph(nodes, List.of(left, right, end,
                e("e4", "s1", "out", "a-op", second))));
    }

    @ParameterizedTest
    @EnumSource(value = NodeKind.class, names = {"SELECT", "MAP", "FILTER", "TYPE_CAST", "NULL_POLICY",
            "STRING", "NUMBER", "DATE", "AGGREGATE", "ROUTE", "JDBC_SINK", "FILE_SINK"})
    void singleInputPortCannotHaveTwoUpstreams(NodeKind kind) {
        error(INVALID_INPUT_COUNT, new FlowGraph(List.of(n("s1", FILE_SOURCE), n("s2", FILE_SOURCE),
                n("a-target", kind), n("t", FILE_SINK)), List.of(e("e1", "s1", "a-target"), e("e2", "s2", "a-target"))));
    }

    @Test
    void acceptsFanOutAndIndependentMultipleSourceSinkPaths() {
        FlowGraph fanOut = new FlowGraph(List.of(n("s", FILE_SOURCE), n("m", MAP), n("t1", FILE_SINK), n("t2", JDBC_SINK)),
                List.of(e("e1", "s", "m"), e("e2", "m", "t1"), e("e3", "m", "t2")));
        assertEquals(4, validator.validate(fanOut, TEST_CAPABILITIES).size());
        FlowGraph independent = new FlowGraph(List.of(n("a2", HTTP_SOURCE), n("b2", FILE_SINK),
                n("a1", JDBC_SOURCE), n("b1", JDBC_SINK)), List.of(e("e2", "a2", "b2"), e("e1", "a1", "b1")));
        assertEquals(List.of("a1", "a2", "b1", "b2"),
                validator.validate(independent, TEST_CAPABILITIES).stream().map(GraphNode::id).toList());
    }

    @Test
    void sortingIsDeterministicAcrossInputOrdersAndRepeatedValidation() {
        List<GraphNode> nodes = new ArrayList<>(List.of(n("s2", FILE_SOURCE), n("s1", FILE_SOURCE),
                n("u", UNION), n("a", FILE_SINK), n("b", FILE_SINK)));
        List<GraphEdge> edges = new ArrayList<>(List.of(e("e1", "s1", "u"), e("e2", "s2", "u"),
                e("e3", "u", "a"), e("e4", "u", "b")));
        for (int seed = 0; seed < 30; seed++) {
            Collections.shuffle(nodes, new Random(seed));
            Collections.shuffle(edges, new Random(seed + 31));
            assertEquals(List.of("s1", "s2", "u", "a", "b"), validator.validate(new FlowGraph(nodes, edges), TEST_CAPABILITIES)
                    .stream().map(GraphNode::id).toList());
        }
    }

    @Test
    void rejectsCyclesEvenInDisconnectedComponentsAndRejectsSelfLoops() {
        List<GraphNode> nodes = List.of(n("s", FILE_SOURCE), n("t", FILE_SINK), n("a", MAP), n("b", SELECT));
        error(CYCLE, new FlowGraph(nodes, List.of(e("e1", "s", "t"), e("e2", "a", "b"), e("e3", "b", "a"))));
        error(SELF_LOOP, new FlowGraph(nodes, List.of(e("e1", "s", "t"), e("e2", "a", "a"))));
    }

    @Test
    void rejectsIsolatedDanglingAndDeadEndNodesInsteadOfSilentlyDroppingThem() {
        List<GraphNode> nodes = List.of(n("s", FILE_SOURCE), n("t", FILE_SINK), n("isolated", SELECT));
        error(INVALID_INPUT_COUNT, new FlowGraph(nodes, List.of(e("e1", "s", "t"))));
        error(MISSING_OUTPUT, new FlowGraph(List.of(n("s", FILE_SOURCE), n("a-dead", MAP), n("t", FILE_SINK)),
                List.of(e("e1", "s", "t"), e("e2", "s", "a-dead"))));
        error(MISSING_OUTPUT, new FlowGraph(List.of(n("s", FILE_SOURCE), n("t", FILE_SINK), n("x", HTTP_SOURCE)),
                List.of(e("e1", "s", "t"))));
        error(INVALID_INPUT_COUNT, new FlowGraph(List.of(n("s", FILE_SOURCE), n("t", FILE_SINK), n("x", JDBC_SINK)),
                List.of(e("e1", "s", "t"))));
    }

    @Test
    void rejectsMissingSourceOrSink() {
        error(MISSING_SOURCE, new FlowGraph(List.of(n("t", FILE_SINK)), List.of()));
        error(MISSING_SINK, new FlowGraph(List.of(n("s", FILE_SOURCE)), List.of()));
        error(MISSING_SOURCE, new FlowGraph(List.of(), List.of()));
    }

    @Test
    void rejectsDuplicateNodeIdsEdgeIdsAndConnections() {
        error(DUPLICATE_NODE_ID, new FlowGraph(List.of(n("x", FILE_SOURCE), n("x", FILE_SINK)), List.of()));
        List<GraphNode> nodes = List.of(n("s", FILE_SOURCE), n("t", FILE_SINK));
        error(DUPLICATE_EDGE_ID, new FlowGraph(nodes, List.of(e("e", "s", "t"), e("e", "s", "t"))));
        error(DUPLICATE_EDGE, new FlowGraph(nodes, List.of(e("e1", "s", "t"), e("e2", "s", "t"))));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\t", "\n"})
    void rejectsInvalidNodeAndEdgeIds(String id) {
        error(INVALID_ID, new FlowGraph(List.of(n(id, FILE_SOURCE), n("t", FILE_SINK)), List.of()));
        error(INVALID_ID, new FlowGraph(List.of(n("s", FILE_SOURCE), n("t", FILE_SINK)), List.of(e(id, "s", "t"))));
    }

    @Test
    void rejectsOverlongIdsAndAcceptsTheDocumentedBoundary() {
        String max = "x".repeat(128);
        assertEquals(128, GraphValidator.MAX_ID_LENGTH);
        assertEquals(2, validator.validate(new FlowGraph(List.of(n(max, FILE_SOURCE), n("t", FILE_SINK)),
                List.of(e(max, max, "t"))), TEST_CAPABILITIES).size());
        error(INVALID_ID, new FlowGraph(List.of(n(max + "x", FILE_SOURCE)), List.of()));
        error(INVALID_ID, new FlowGraph(List.of(n("s", FILE_SOURCE), n("t", FILE_SINK)), List.of(e(max + "x", "s", "t"))));
    }

    @Test
    void rejectsUnknownEndpoints() {
        List<GraphNode> nodes = List.of(n("s", FILE_SOURCE), n("t", FILE_SINK));
        error(UNKNOWN_NODE, new FlowGraph(nodes, List.of(e("e", "missing", "t"))));
        error(UNKNOWN_NODE, new FlowGraph(nodes, List.of(e("e", "s", "missing"))));
        error(UNKNOWN_NODE, new FlowGraph(nodes, List.of(e("e", null, "t"))));
    }

    static Stream<Arguments> invalidPorts() {
        return Stream.of(Arguments.of("OUT", "in"), Arguments.of("out", "IN"),
                Arguments.of("in", "in"), Arguments.of("out", "out"),
                Arguments.of("", "in"), Arguments.of("out", ""),
                Arguments.of(null, "in"), Arguments.of("out", null));
    }

    @ParameterizedTest
    @MethodSource("invalidPorts")
    void sourceAndSinkPortsAreExactAndCaseSensitive(String output, String input) {
        error(UNKNOWN_PORT, new FlowGraph(List.of(n("s", FILE_SOURCE), n("t", FILE_SINK)),
                List.of(e("e", "s", output, "t", input))));
    }

    @Test
    void rejectsWrongUnaryRouteUnionJoinAndLookupPorts() {
        for (NodeKind kind : List.of(SELECT, ROUTE, UNION, JOIN, LOOKUP)) {
            String invalidInput = kind == SELECT || kind == ROUTE || kind == UNION ? "IN" : "in";
            error(UNKNOWN_PORT, new FlowGraph(List.of(n("s", FILE_SOURCE), n("m", kind), n("t", FILE_SINK)),
                    List.of(e("e1", "s", "out", "m", invalidInput))));
        }
        error(UNKNOWN_PORT, new FlowGraph(List.of(n("s", FILE_SOURCE), n("r", ROUTE), n("t", FILE_SINK)),
                List.of(e("e1", "s", "r"), e("e2", "r", "out", "t", "in"))));
    }

    @Test
    void rejectsNullStructureWithStableCodes() {
        error(INVALID_GRAPH, null);
        assertEquals(INVALID_GRAPH, assertThrows(GraphValidationException.class,
                () -> new FlowGraph(null, List.of())).code());
        assertEquals(INVALID_GRAPH, assertThrows(GraphValidationException.class,
                () -> new FlowGraph(List.of(), null)).code());
        error(INVALID_NODE, new FlowGraph(Arrays.asList((GraphNode) null), List.of()));
        error(INVALID_NODE, new FlowGraph(List.of(n("s", null)), List.of()));
        error(INVALID_EDGE, new FlowGraph(List.of(n("s", FILE_SOURCE), n("t", FILE_SINK)), Arrays.asList((GraphEdge) null)));
        assertEquals(INVALID_CAPABILITIES, assertThrows(GraphValidationException.class,
                () -> validator.validate(linear(MAP), null)).code());
        assertEquals(INVALID_CAPABILITIES, assertThrows(GraphValidationException.class,
                () -> validator.validate(linear(MAP), Collections.singleton(null))).code());
    }

    @Test
    void graphSnapshotsCallerListsAndCannotBeModifiedThroughAccessors() {
        List<GraphNode> nodes = new ArrayList<>(List.of(n("s", FILE_SOURCE), n("t", FILE_SINK)));
        List<GraphEdge> edges = new ArrayList<>(List.of(e("e", "s", "t")));
        FlowGraph graph = new FlowGraph(nodes, edges);
        nodes.clear();
        edges.clear();
        assertEquals(2, validator.validate(graph, TEST_CAPABILITIES).size());
        assertThrows(UnsupportedOperationException.class, () -> graph.nodes().clear());
        assertThrows(UnsupportedOperationException.class, () -> graph.edges().clear());
    }

    @Test
    void enforcesNodeQuotaAndAcceptsExactly128Nodes() {
        List<GraphNode> nodes = new ArrayList<>();
        List<GraphEdge> edges = new ArrayList<>();
        for (int i = 0; i < 128; i++) {
            nodes.add(n("n" + i, i == 0 ? FILE_SOURCE : i == 127 ? FILE_SINK : MAP));
            if (i > 0) edges.add(e("e" + i, "n" + (i - 1), "n" + i));
        }
        assertEquals(128, GraphValidator.MAX_NODES);
        assertEquals(128, validator.validate(new FlowGraph(nodes, edges), TEST_CAPABILITIES).size());
        nodes.add(n("extra", MAP));
        error(NODE_LIMIT_EXCEEDED, new FlowGraph(nodes, edges));
    }

    @Test
    void enforcesEdgeQuotaAndAcceptsExactly512ValidConnections() {
        List<GraphNode> nodes = new ArrayList<>();
        List<GraphEdge> edges = new ArrayList<>();
        for (int s = 0; s < 31; s++) nodes.add(n("s" + s, FILE_SOURCE));
        for (int u = 0; u < 16; u++) {
            nodes.add(n("u" + u, UNION));
            nodes.add(n("t" + u, FILE_SINK));
            edges.add(e("end" + u, "u" + u, "t" + u));
            for (int s = 0; s < 31; s++) edges.add(e("e" + s + "-" + u, "s" + s, "u" + u));
        }
        assertEquals(512, GraphValidator.MAX_EDGES);
        assertEquals(512, edges.size());
        assertEquals(63, validator.validate(new FlowGraph(nodes, edges), TEST_CAPABILITIES).size());
        edges.add(e("extra", "s0", "u0"));
        error(EDGE_LIMIT_EXCEEDED, new FlowGraph(nodes, edges));
    }
}

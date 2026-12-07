package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.TypedRecord;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.security.KeyPair;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static com.sqlmanager.etl.runtime.RuntimeTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/** Real plain/sealed START admission; does not open a source, sink, or publish files. */
class QualityCapabilityTest {
    private static KeyPair handshake;
    private static ObjectNode hello;

    @BeforeAll
    static void handshake() throws Exception {
        handshake = WorkerStart.newHandshakeKeyPair();
        hello = WorkerStart.hello(handshake.getPublic());
    }

    @TestFactory
    Stream<DynamicTest> explicitQualityContractsAcceptWarnAndDropAcrossEveryEndpoint() {
        List<DynamicTest> tests = new ArrayList<>();
        for (Endpoint endpoint : endpoints()) {
            for (String action : List.of("WARN", "DROP")) {
                tests.add(DynamicTest.dynamicTest(endpoint + " " + action, () -> {
                    ObjectNode legacy = endpoint.frame();
                    accept(legacy, endpoint);
                    ObjectNode selected = quality(legacy.deepCopy(), action);
                    accept(selected, endpoint);
                    assertNotEquals(legacy.get("snapshotHash"), selected.get("snapshotHash"));
                    if (selected.has("output")) assertNotEquals(legacy.at("/output/artifactId"), selected.at("/output/artifactId"));
                }));
            }
        }
        return tests.stream();
    }

    @TestFactory
    Stream<DynamicTest> parsedQualityGraphsExecuteActionsAndCheckThresholdOnlyAtEof() {
        List<DynamicTest> tests = new ArrayList<>();
        for (Endpoint endpoint : endpoints()) {
            for (String action : List.of("WARN", "DROP")) {
                tests.add(DynamicTest.dynamicTest(endpoint + " executes " + action, () -> {
                    ObjectNode frame = quality(endpoint.frame(), action);
                    both(frame, c -> {
                        object(c, "/quality").remove("maxFailures");
                        object(c, "/quality").remove("maxFailureRatioBps");
                    });
                    rebind(frame);
                    accept(frame, endpoint);
                    NodeMetrics metrics = executeGraph(frame, endpoint, false);
                    NodeMetrics.Snapshot guard = metrics.snapshots().stream()
                            .filter(node -> node.nodeId().equals("advanced_assert")).findFirst().orElseThrow();
                    assertEquals(2, guard.input());
                    assertEquals("WARN".equals(action) ? 2 : 1, guard.output());
                    assertEquals("DROP".equals(action) ? 1 : 0, guard.dropped());
                    assertEquals(0, guard.rejected());
                    both(frame, c -> object(c, "/quality").put("maxFailures", 0));
                    rebind(frame);
                    accept(frame, endpoint);
                    executeGraph(frame, endpoint, true);
                }));
            }
        }
        return tests.stream();
    }

    private static NodeMetrics executeGraph(ObjectNode frame, Endpoint endpoint, boolean threshold) throws Exception {
        ChainSnapshotSupport.Graph graph = ChainSnapshotSupport.graph(frame.get("snapshot"), endpoint.source,
                frame.at("/snapshot/capabilityVersion").asText(), endpoint.format == null ? "JDBC_SINK" : "FILE_SINK");
        ArrayNode fields = (ArrayNode) frame.at("/snapshot/plan/steps/0/inputFields");
        TransformChain chain = ChainSnapshotSupport.transform(graph, frame.at("/snapshot/plan"), fields);
        NodeMetrics metrics = new NodeMetrics();
        boolean[] eof = {false};
        RecordSource raw = new RecordSource() {
            public void read(RowConsumer consumer) throws Exception {
                for (long id : new long[]{1, 2}) consumer.accept(new TypedRecord(
                        RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(fields)),
                        List.of(id, new BigDecimal("-3.50000000"))));
                eof[0] = true;
            }
            public void close() { }
        };
        ExecutionHooks hooks = new ExecutionHooks() {
            public void checkMayWrite() { }
            public CommitDecision beforeCommit() { throw new AssertionError("No transaction in this graph fixture"); }
            public void afterCommit() { throw new AssertionError(); }
            public void afterRollback() { throw new AssertionError(); }
            public void outcomeUnknown() { throw new AssertionError(); }
        };
        try (ChainRecordSource source = new ChainRecordSource(raw, chain, hooks, System.nanoTime(), 5, metrics)) {
            if (threshold) {
                IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> source.read(row -> { }));
                assertEquals("QUALITY_THRESHOLD_EXCEEDED", failure.getMessage());
            } else source.read(row -> { });
        }
        assertTrue(eof[0], "Quality limits must not reject a partial input prefix");
        return metrics;
    }

    @TestFactory
    Stream<DynamicTest> retryAndQualityHaveOneExactOrderAndPreserveZeroRetry() {
        List<DynamicTest> tests = new ArrayList<>();
        for (Endpoint endpoint : endpoints()) {
            if (!endpoint.source.equals("HTTP_SOURCE")) continue;
            for (int retries : List.of(0, 3)) {
                tests.add(DynamicTest.dynamicTest(endpoint + " retry " + retries, () -> {
                    ObjectNode frame = quality(HttpRetrySnapshotPlanTest.retry(endpoint.frame(), retries), "DROP");
                    accept(frame, endpoint);
                    String capability = frame.at("/snapshot/capabilityVersion").asText();
                    assertTrue(capability.endsWith("-retry-v1-quality-v1"));
                    object(frame, "/snapshot").put("capabilityVersion", capability.replace("-retry-v1-quality-v1", "-quality-v1-retry-v1"));
                    reject(frame);
                }));
            }
        }
        return tests.stream();
    }

    @TestFactory
    Stream<DynamicTest> oldFutureAndMismatchedContractsFailAfterFreshOuterBindings() {
        List<Consumer<ObjectNode>> changes = List.of(
                f -> object(f, "/snapshot").put("capabilityVersion", f.at("/snapshot/capabilityVersion").asText().replace("-quality-v1", "")),
                f -> object(f, "/snapshot").put("capabilityVersion", f.at("/snapshot/capabilityVersion").asText().replace("-quality-v1", "-quality-v2")),
                f -> both(f, c -> c.remove("quality")),
                f -> config(f, false).remove("quality"),
                f -> config(f, true).remove("quality"),
                f -> both(f, c -> c.putNull("quality")),
                f -> both(f, c -> object(c, "/quality").put("action", "REJECT")),
                f -> both(f, c -> object(c, "/quality").put("maxFailures", "0")),
                f -> both(f, c -> object(c, "/quality").put("maxFailureRatioBps", 0.5)),
                f -> both(f, c -> object(c, "/quality").put("extra", true)),
                f -> object(config(f, true), "/quality").put("maxFailures", 1));
        List<DynamicTest> tests = new ArrayList<>();
        for (Endpoint endpoint : endpoints()) {
            for (int index = 0; index < changes.size(); index++) {
                Consumer<ObjectNode> change = changes.get(index);
                tests.add(DynamicTest.dynamicTest(endpoint + " malformed " + index, () -> {
                    ObjectNode frame = quality(endpoint.frame(), "DROP");
                    change.accept(frame);
                    reject(frame);
                }));
            }
            if (endpoint.source.equals("HTTP_SOURCE")) {
                tests.add(DynamicTest.dynamicTest(endpoint + " requires retry even with quality", () -> {
                    ObjectNode frame = quality(endpoint.frame(), "WARN");
                    object(frame, "/snapshot").put("capabilityVersion", frame.at("/snapshot/capabilityVersion").asText()
                            .replace("-quality-v1", "-retry-v1-quality-v1"));
                    reject(frame);
                }));
            }
        }
        return tests.stream();
    }

    @TestFactory
    Stream<DynamicTest> qualityChangesRequireFreshCredentialSeals() {
        return endpoints().stream().map(endpoint -> DynamicTest.dynamicTest(endpoint + " stale seal", () -> {
            ObjectNode frame = quality(endpoint.frame(), "WARN");
            ObjectNode sealed = sealForWorker(frame, hello);
            both(frame, c -> object(c, "/quality").put("action", "DROP"));
            rebind(frame);
            accept(frame, endpoint);
            sealed.set("snapshot", frame.get("snapshot").deepCopy());
            sealed.set("snapshotHash", frame.get("snapshotHash").deepCopy());
            if (frame.has("output")) sealed.set("output", frame.get("output").deepCopy());
            assertThrows(IOException.class, () -> WorkerStart.parseSealed(WorkerJson.parse(line(sealed)), handshake.getPrivate()));
        }));
    }

    private static ObjectNode quality(ObjectNode frame, String action) {
        object(frame, "/snapshot").put("capabilityVersion", frame.at("/snapshot/capabilityVersion").asText() + "-quality-v1");
        both(frame, c -> c.putObject("quality").put("action", action).put("maxFailures", 0).put("maxFailureRatioBps", 0));
        return rebind(frame);
    }

    private static ObjectNode config(ObjectNode frame, boolean plan) {
        JsonNode values = frame.at(plan ? "/snapshot/plan/steps" : "/snapshot/definition/nodes");
        for (JsonNode value : values) {
            if ("advanced_assert".equals(value.path(plan ? "nodeId" : "id").asText())) return (ObjectNode) value.get("config");
        }
        throw new AssertionError("Missing ASSERT fixture");
    }

    private static void both(ObjectNode frame, Consumer<ObjectNode> change) {
        change.accept(config(frame, false));
        change.accept(config(frame, true));
    }

    private static ObjectNode rebind(ObjectNode frame) {
        return frame.has("output") ? HttpFileOutputTestSupport.rebind(frame) : rehash(frame);
    }

    private static void reject(ObjectNode frame) throws Exception {
        rebind(frame);
        assertThrows(IOException.class, () -> WorkerStart.parse(WorkerJson.parse(line(frame))));
        ObjectNode sealed = sealForWorker(frame, hello);
        assertThrows(IOException.class, () -> WorkerStart.parseSealed(WorkerJson.parse(line(sealed)), handshake.getPrivate()));
    }

    private static void accept(ObjectNode frame, Endpoint endpoint) throws Exception {
        assertEquals(WorkerJson.snapshotHash(frame.get("snapshot")), frame.path("snapshotHash").asText());
        dispatch(WorkerStart.parse(WorkerJson.parse(line(frame))), endpoint);
        ObjectNode sealed = sealForWorker(frame, hello);
        dispatch(WorkerStart.parseSealed(WorkerJson.parse(line(sealed)), handshake.getPrivate()), endpoint);
    }

    private static void dispatch(WorkerStart parsed, Endpoint endpoint) {
        assertNull(parsed.plan);
        assertNull(parsed.fileDagPlan);
        assertEquals(endpoint.format == null && endpoint.source.equals("FILE_SOURCE"), parsed.filePlan != null);
        assertEquals(endpoint.format == null && endpoint.source.equals("HTTP_SOURCE"), parsed.httpPlan != null);
        assertEquals(endpoint.format == null && endpoint.source.equals("JDBC_SOURCE"), parsed.jdbcChainPlan != null);
        assertEquals(endpoint.format != null && !endpoint.source.equals("JDBC_SOURCE"), parsed.fileOutputPlan != null);
        assertEquals(endpoint.format != null && endpoint.source.equals("JDBC_SOURCE"), parsed.jdbcFileOutputPlan != null);
    }

    private static ObjectNode object(JsonNode node, String pointer) { return (ObjectNode) node.at(pointer); }

    private static List<Endpoint> endpoints() {
        List<Endpoint> result = new ArrayList<>();
        for (String source : List.of("FILE_SOURCE", "HTTP_SOURCE", "JDBC_SOURCE")) {
            result.add(new Endpoint(source, null));
            for (String format : List.of("CSV", "JSON_ARRAY", "NDJSON")) result.add(new Endpoint(source, format));
        }
        return result;
    }

    private record Endpoint(String source, String format) {
        ObjectNode frame() { return AdvancedCapabilityStartTest.frameForQualityContract(source, format); }
    }
}

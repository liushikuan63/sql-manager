package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.security.KeyPair;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static com.sqlmanager.etl.runtime.RuntimeTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/** Frozen-contract and plain/sealed START coverage for all thirteen HTTP capabilities. */
class HttpRetrySnapshotPlanTest {
    private static KeyPair handshake;
    private static ObjectNode hello;

    @BeforeAll
    static void handshake() throws Exception {
        handshake = WorkerStart.newHandshakeKeyPair();
        hello = WorkerStart.hello(handshake.getPublic());
    }

    @TestFactory
    Stream<DynamicTest> allCapabilitiesAcceptExplicitZeroAndBoundedRetriesWithFreshSeals() {
        List<DynamicTest> tests = new ArrayList<>();
        for (String capability : capabilities()) {
            for (int retries : List.of(0, 1, 3)) {
                tests.add(DynamicTest.dynamicTest(capability + " explicit " + retries, () -> {
                    ObjectNode legacy = frame(capability);
                    assertAccepted(legacy);
                    ObjectNode selected = retry(legacy.deepCopy(), retries);
                    assertAccepted(selected);
                    assertNotEquals(legacy.get("snapshotHash"), selected.get("snapshotHash"));
                    if (selected.has("output")) assertNotEquals(legacy.at("/output/artifactId"), selected.at("/output/artifactId"));
                }));
            }
        }
        return tests.stream();
    }

    @TestFactory
    Stream<DynamicTest> oldCapabilitiesRejectRetryOnEitherOrBothSides() {
        List<DynamicTest> tests = new ArrayList<>();
        for (String capability : capabilities()) {
            for (int side : List.of(0, 1, 2)) {
                tests.add(DynamicTest.dynamicTest(capability + " old rejects side " + side, () -> {
                    ObjectNode selected = retry(frame(capability), 0);
                    object(selected, "/snapshot").put("capabilityVersion", capability);
                    if (side == 0) sourceConfig(selected).remove("retry");
                    if (side == 1) object(selected, "/snapshot/plan/source").remove("retry");
                    reject(selected);
                }));
            }
        }
        return tests.stream();
    }

    @TestFactory
    Stream<DynamicTest> newCapabilitiesRequireStrictAndEqualRetryObjectsOnBothSides() {
        List<Consumer<ObjectNode>> mutations = List.of(
                frame -> {
                    sourceConfig(frame).remove("retry");
                    object(frame, "/snapshot/plan/source").remove("retry");
                },
                frame -> object(frame, "/snapshot/plan/source").remove("retry"),
                frame -> sourceConfig(frame).remove("retry"),
                frame -> sourceConfig(frame).putNull("retry"),
                frame -> sourceConfig(frame).putArray("retry"),
                frame -> object(frame, "/snapshot/plan/source/retry").put("maxRetries", 0),
                frame -> bothRetry(frame, retry -> retry.remove("policyId")),
                frame -> bothRetry(frame, retry -> retry.remove("maxRetries")),
                frame -> bothRetry(frame, retry -> retry.put("extra", true)),
                frame -> bothRetry(frame, retry -> retry.put("policyId", "http-public-v1")),
                frame -> bothRetry(frame, retry -> retry.put("policyId", "http-status-retry-v2")),
                frame -> bothRetry(frame, retry -> retry.putNull("maxRetries")),
                frame -> bothRetry(frame, retry -> retry.put("maxRetries", true)),
                frame -> bothRetry(frame, retry -> retry.put("maxRetries", "1")),
                frame -> bothRetry(frame, retry -> retry.put("maxRetries", 1.0)),
                frame -> bothRetry(frame, retry -> retry.put("maxRetries", -1)),
                frame -> bothRetry(frame, retry -> retry.put("maxRetries", 4)),
                frame -> bothRetry(frame, retry -> retry.put("maxRetries", Long.MAX_VALUE)),
                frame -> bothRetry(frame, retry -> retry.put("maxRetries", new java.math.BigInteger("18446744073709551616"))),
                frame -> object(frame, "/snapshot/plan/source").put("extra", 1),
                frame -> sourceConfig(frame).put("extra", 1));
        List<DynamicTest> tests = new ArrayList<>();
        for (String capability : capabilities()) {
            for (int index = 0; index < mutations.size(); index++) {
                Consumer<ObjectNode> mutation = mutations.get(index);
                tests.add(DynamicTest.dynamicTest(capability + " rejects malformed retry " + index, () -> {
                    ObjectNode selected = retry(frame(capability), 1);
                    assertAccepted(selected);
                    mutation.accept(selected);
                    reject(selected);
                }));
            }
        }
        return tests.stream();
    }

    @TestFactory
    Stream<DynamicTest> retryDoesNotRelaxTransformTierOutputFormatOrKnownCapabilityNames() {
        List<DynamicTest> tests = new ArrayList<>();
        for (String capability : capabilities()) {
            tests.add(DynamicTest.dynamicTest(capability + " rejects unknown retry version", () -> {
                ObjectNode selected = retry(frame(capability), 1);
                object(selected, "/snapshot").put("capabilityVersion", capability + "-retry-v2");
                reject(selected);
            }));
            if (capability.equals("http-jdbc-v1")) continue;
            tests.add(DynamicTest.dynamicTest(capability + " rejects crossed topology", () -> {
                ObjectNode selected = retry(frame(capability), 1);
                String crossed = capability.startsWith("http-chain")
                        ? capability.equals("http-chain-v1") ? "http-chain-v2" : "http-chain-v1"
                        : capability.equals("http-file-output-v1") ? "http-file-output-v2" : "http-file-output-v1";
                object(selected, "/snapshot").put("capabilityVersion", crossed + "-retry-v1");
                reject(selected);
            }));
        }
        return tests.stream();
    }

    @TestFactory
    Stream<DynamicTest> retryChangesInvalidatePreviouslySealedCredentials() {
        return capabilities().stream().map(capability -> DynamicTest.dynamicTest(capability + " stale seal", () -> {
            ObjectNode selected = retry(frame(capability), 1);
            ObjectNode sealed = sealForWorker(selected, hello);
            bothRetry(selected, retry -> retry.put("maxRetries", 2));
            rebind(selected);
            assertAccepted(selected);
            sealed.set("snapshot", selected.get("snapshot").deepCopy());
            sealed.set("snapshotHash", selected.get("snapshotHash").deepCopy());
            if (selected.has("output")) sealed.set("output", selected.get("output").deepCopy());
            assertThrows(IOException.class, () -> WorkerStart.parseSealed(WorkerJson.parse(line(sealed)), handshake.getPrivate()));
        }));
    }

    static List<String> capabilities() {
        List<String> result = new ArrayList<>(List.of("http-jdbc-v1", "http-chain-v1", "http-chain-v2", "http-chain-v3"));
        for (int index = 1; index <= 9; index++) result.add("http-file-output-v" + index);
        return result;
    }

    static ObjectNode retry(ObjectNode frame, int retries) {
        String capability = frame.at("/snapshot/capabilityVersion").asText();
        object(frame, "/snapshot").put("capabilityVersion", capability + "-retry-v1");
        ObjectNode retry = WorkerJson.JSON.createObjectNode().put("policyId", "http-status-retry-v1").put("maxRetries", retries);
        sourceConfig(frame).set("retry", retry.deepCopy());
        object(frame, "/snapshot/plan/source").set("retry", retry.deepCopy());
        return rebind(frame);
    }

    static ObjectNode frame(String capability) {
        ObjectNode frame;
        if (capability.equals("http-jdbc-v1")) {
            frame = FileRuntimeTestSupport.fileFrame(start(), System.getProperty("java.io.tmpdir"), "[]", "JSON_ARRAY", FileRuntimeTestSupport.defaultFields());
        } else if (capability.startsWith("http-chain")) {
            frame = FileRuntimeTestSupport.fileChainFrame(start(), System.getProperty("java.io.tmpdir"), "[]", "JSON_ARRAY", FileRuntimeTestSupport.defaultFields());
        } else {
            int version = Integer.parseInt(capability.substring("http-file-output-v".length()));
            frame = HttpFileOutputTestSupport.startFrame(version >= 7 ? "NDJSON" : version % 2 == 0 ? "JSON_ARRAY" : "CSV");
        }
        ArrayNode fields = FileRuntimeTestSupport.defaultFields();
        ObjectNode sourceNode = node(frame, "read");
        ObjectNode config = sourceNode.put("kind", "HTTP_SOURCE").putObject("config")
                .put("url", HttpFileOutputTestSupport.URL).put("format", "JSON_ARRAY").put("maxBytes", 4096).put("maxPages", 2);
        config.set("fields", fields.deepCopy());
        ArrayNode origins = WorkerJson.JSON.createArrayNode().add(HttpFileOutputTestSupport.ORIGIN);
        String policyHash = WorkerJson.snapshotHash(origins);
        object(frame, "/snapshot/plan").putObject("source").put("nodeId", "read")
                .put("url", HttpFileOutputTestSupport.URL).put("origin", HttpFileOutputTestSupport.ORIGIN)
                .put("policyId", "http-public-v1").put("policyHash", policyHash).put("format", "JSON_ARRAY")
                .put("maxBytes", 4096).put("maxPages", 2).set("fields", fields.deepCopy());
        frame.remove("file");
        frame.putObject("http").put("policyId", "http-public-v1").put("policyHash", policyHash).set("allowedOrigins", origins);
        object(frame, "/snapshot").put("capabilityVersion", capability);
        int tier = capability.equals("http-chain-v2") ? 1 : capability.equals("http-chain-v3") ? 2 : 0;
        if (capability.startsWith("http-file-output")) {
            int version = Integer.parseInt(capability.substring("http-file-output-v".length()));
            tier = List.of(3, 4, 8).contains(version) ? 1 : List.of(5, 6, 9).contains(version) ? 2 : 0;
        }
        if (tier > 0) {
            ObjectNode operator = WorkerJson.JSON.createObjectNode();
            if (tier == 1) operator.putArray("fields").addObject().put("name", "total").put("action", "ABS").put("roundingMode", "UNNECESSARY");
            else operator.putObject("predicate").put("op", "GE").put("field", "row_id").put("value", 1);
            String kind = tier == 1 ? "NUMBER" : "ASSERT";
            ((ArrayNode) frame.at("/snapshot/definition/nodes")).addObject().put("id", "retry_tier").put("kind", kind).set("config", operator.deepCopy());
            ObjectNode step = ((ArrayNode) frame.at("/snapshot/plan/steps")).addObject().put("nodeId", "retry_tier").put("kind", kind);
            step.set("config", operator.deepCopy());
            step.set("inputFields", frame.at("/snapshot/plan/outputFields").deepCopy());
            step.set("outputFields", frame.at("/snapshot/plan/outputFields").deepCopy());
            List<String> ids = new ArrayList<>(List.of("read"));
            frame.at("/snapshot/plan/steps").forEach(item -> ids.add(item.path("nodeId").asText()));
            ids.add("write");
            ArrayNode edges = (ArrayNode) frame.at("/snapshot/definition/edges");
            edges.removeAll();
            for (int index = 1; index < ids.size(); index++) {
                edges.addObject().put("id", "retry_edge_" + index).put("source", ids.get(index - 1)).put("sourcePort", "out")
                        .put("target", ids.get(index)).put("targetPort", "in");
            }
        }
        return rebind(frame);
    }

    private static void bothRetry(ObjectNode frame, Consumer<ObjectNode> change) {
        change.accept((ObjectNode) sourceConfig(frame).get("retry"));
        change.accept(object(frame, "/snapshot/plan/source/retry"));
    }

    private static ObjectNode sourceConfig(ObjectNode frame) { return (ObjectNode) node(frame, "read").get("config"); }
    private static ObjectNode object(ObjectNode frame, String path) { return (ObjectNode) frame.at(path); }

    private static ObjectNode node(ObjectNode frame, String id) {
        for (JsonNode node : frame.at("/snapshot/definition/nodes")) if (id.equals(node.path("id").asText())) return (ObjectNode) node;
        throw new AssertionError("Missing fixture node " + id);
    }

    private static ObjectNode rebind(ObjectNode frame) {
        return frame.has("output") ? HttpFileOutputTestSupport.rebind(frame) : rehash(frame);
    }

    private static void assertAccepted(ObjectNode frame) throws Exception {
        WorkerStart parsed = WorkerStart.parse(WorkerJson.parse(line(frame)));
        assertEquals(frame.has("output"), parsed.fileOutputPlan != null);
        assertEquals(!frame.has("output"), parsed.httpPlan != null);
        assertNotNull(parsed.httpPolicy);
        ObjectNode sealed = sealForWorker(frame, hello);
        WorkerStart restored = WorkerStart.parseSealed(WorkerJson.parse(line(sealed)), handshake.getPrivate());
        assertEquals(parsed.snapshotHash, restored.snapshotHash);
        assertEquals(parsed.connections.keySet(), restored.connections.keySet());
    }

    private static void reject(ObjectNode frame) throws Exception {
        rebind(frame);
        assertEquals(WorkerJson.snapshotHash(frame.get("snapshot")), frame.path("snapshotHash").asText());
        assertThrows(IOException.class, () -> WorkerStart.parse(WorkerJson.parse(line(frame))));
        ObjectNode sealed = sealForWorker(frame, hello);
        assertThrows(IOException.class, () -> WorkerStart.parseSealed(WorkerJson.parse(line(sealed)), handshake.getPrivate()));
    }
}

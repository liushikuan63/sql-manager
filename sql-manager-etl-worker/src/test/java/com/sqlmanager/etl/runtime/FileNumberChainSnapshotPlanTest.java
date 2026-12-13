package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.security.KeyPair;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static com.sqlmanager.etl.runtime.FileRuntimeTestSupport.*;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

class FileNumberChainSnapshotPlanTest {
    @Test void v3RequiresNumberAndPermitsStringMixedWithNumberOnlyOnFileToJdbcLinearChains() throws Exception {
        ObjectNode numberOnly = fileChain(false, true, "file-chain-v3");
        WorkerStart parsed = WorkerStart.parse(numberOnly);
        assertNotNull(parsed.filePlan);
        assertEquals(List.of("row_id", "total"), parsed.filePlan.records.sourceSchema().fields().stream().map(f -> f.name()).toList());
        assertEquals(1, numberOnly.path("protocolVersion").asInt());
        assertEquals(2, numberOnly.at("/snapshot/protocolVersion").asInt());
        assertEquals(2, numberOnly.at("/snapshot/definition/protocolVersion").asInt());
        assertEquals(Set.of(2L), parsed.connections.keySet());
        assertEquals(parsed.connections.keySet(), parsed.filePlan.connectionHashes.keySet());
        assertEquals(numberOnly.at("/file/root").asText(), parsed.fileRoot);
        assertNull(parsed.plan); assertNull(parsed.httpPlan); assertNull(parsed.jdbcChainPlan);
        assertNull(parsed.fileOutputPlan); assertNull(parsed.fileDagPlan);
        assertNull(parsed.httpPolicy); assertNull(parsed.fileDagRoots);
        assertNull(parsed.fileOutputRoot); assertNull(parsed.fileOutputArtifactId);
        assertWellTypedInjectedNumber(numberOnly);

        ObjectNode mixed = fileChain(true, true, "file-chain-v3");
        assertNotNull(WorkerStart.parse(mixed).filePlan);
        KeyPair keys = WorkerStart.newHandshakeKeyPair();
        ObjectNode hello = WorkerStart.hello(keys.getPublic());
        assertEquals(1, hello.path("protocolVersion").asInt());
        assertNotNull(WorkerStart.parseSealed(sealForWorker(numberOnly, hello), keys.getPrivate()).filePlan);
        assertNotNull(WorkerStart.parseSealed(sealForWorker(mixed, hello), keys.getPrivate()).filePlan);

        assertNotNull(WorkerStart.parse(fileChain(true, false, "file-chain-v2")).filePlan);
        assertNotNull(WorkerStart.parse(fileChain(false, false, "file-chain-v1")).filePlan);
        assertInvalid(fileChain(false, false, "file-chain-v2"));
        assertInvalid(fileChain(false, true, "file-chain-v2"));
        assertInvalid(fileChain(true, true, "file-chain-v2"));
        assertInvalid(fileChain(true, false, "file-chain-v3")); // v3 requires NUMBER even when STRING is valid
        assertInvalid(fileChain(false, false, "file-chain-v3"));
        ObjectNode stringOnly = fileChain(true, false, "file-chain-v3");
        assertThrows(IOException.class, () -> WorkerStart.parseSealed(
                sealForWorker(stringOnly, WorkerStart.hello(keys.getPublic())), keys.getPrivate()));
        assertInvalid(fileChain(true, false, "file-chain-v1"));
        assertInvalid(fileChain(false, true, "file-chain-v1"));
        assertInvalid(fileChain(true, true, "file-chain-v1"));
    }

    @Test void validSynchronizedNumberChangesRequireANewSealAndKeepIdentityBinding() throws Exception {
        ObjectNode frame = fileChain(false, true, "file-chain-v3");
        KeyPair keys = WorkerStart.newHandshakeKeyPair();
        ObjectNode hello = WorkerStart.hello(keys.getPublic());
        ObjectNode sealed = sealForWorker(frame, hello);
        assertNotNull(WorkerStart.parseSealed(sealed, keys.getPrivate()).filePlan);
        for (String field : List.of("runId", "generation", "nonce")) {
            ObjectNode altered = sealed.deepCopy();
            switch (field) {
                case "runId" -> altered.put(field, "12345678-1234-4123-8123-123456789abc");
                case "generation" -> altered.put(field, frame.path(field).asLong() + 1);
                default -> altered.put(field, WorkerJson.hash("changed-number-nonce"));
            }
            assertNotEquals(sealed.get(field), altered.get(field));
            assertThrows(IOException.class, () -> WorkerStart.parseSealed(altered, keys.getPrivate()), field);
        }
        ObjectNode changed = frame.deepCopy();
        obj(findNode((ArrayNode) changed.at("/snapshot/definition/nodes"), "numeric"), "/config/fields/0")
                .put("roundingMode", "HALF_UP");
        obj(changed, "/snapshot/plan/steps/1/config/fields/0").put("roundingMode", "HALF_UP");
        rehash(changed);
        assertNotEquals(frame.get("snapshotHash"), changed.get("snapshotHash"));
        assertDoesNotThrow(() -> FileSnapshotPlan.parse(changed.get("snapshot")));
        assertNotNull(WorkerStart.parse(changed).filePlan);
        assertWellTypedInjectedNumber(changed);
        ObjectNode staleSeal = sealed.deepCopy();
        staleSeal.set("snapshot", changed.get("snapshot").deepCopy());
        rehash(staleSeal);
        assertEquals(changed.get("snapshotHash"), staleSeal.get("snapshotHash"));
        assertThrows(IOException.class, () -> WorkerStart.parseSealed(staleSeal, keys.getPrivate()));
        assertNotNull(WorkerStart.parseSealed(sealForWorker(changed, hello), keys.getPrivate()).filePlan);
    }

    @Test void numberStartRejectsInconsistentBootstrapConnectionsAndFileBindings() {
        List<Consumer<ObjectNode>> changes = List.of(
                f -> ((ArrayNode) f.get("connections")).removeAll(),
                f -> obj(f, "/connections/0").put("id", 1),
                f -> ((ArrayNode) f.get("connections")).add(f.at("/connections/0").deepCopy()),
                f -> f.putObject("http"), f -> f.putArray("files"), f -> f.putObject("output"),
                f -> f.remove("file"), f -> obj(f, "/file").put("storageIdentity", WorkerJson.hash("other-file")),
                f -> obj(f, "/file").put("sha256", WorkerJson.hash("different-content")),
                f -> f.put("protocolVersion", 2));
        for (Consumer<ObjectNode> change : changes) {
            ObjectNode frame = fileChain(false, true, "file-chain-v3");
            ObjectNode before = frame.deepCopy();
            change.accept(frame);
            assertNotEquals(before, frame);
            assertDoesNotThrow(() -> FileSnapshotPlan.parse(frame.get("snapshot")));
            assertThrows(IOException.class, () -> WorkerStart.parse(frame));
        }
    }

    @Test void validNativeJdbcHttpAndFileSinkGraphsRejectWellTypedNumberAfterRebinding() throws Exception {
        List<Endpoint> endpoints = List.of(
                new Endpoint("JDBC to JDBC", "JDBC_SOURCE", "JDBC_SINK", this::jdbcFrame),
                new Endpoint("HTTP to JDBC", "HTTP_SOURCE", "JDBC_SINK", this::httpFrame),
                new Endpoint("FILE to CSV", "FILE_SOURCE", "FILE_SINK", FileOutputTestSupport::startFrame),
                new Endpoint("FILE to JSON", "FILE_SOURCE", "FILE_SINK", FileOutputTestSupport::jsonStartFrame),
                new Endpoint("HTTP to CSV", "HTTP_SOURCE", "FILE_SINK", () -> HttpFileOutputTestSupport.startFrame("CSV")),
                new Endpoint("HTTP to JSON", "HTTP_SOURCE", "FILE_SINK", () -> HttpFileOutputTestSupport.startFrame("JSON_ARRAY")));
        for (Endpoint endpoint : endpoints) {
            ObjectNode baseline = endpoint.frame().get();
            WorkerStart parsedBaseline = assertDoesNotThrow(() -> WorkerStart.parse(baseline.deepCopy()), endpoint.label() + " baseline");
            assertEndpointDispatch(parsedBaseline, endpoint.sourceKind(), endpoint.sinkKind());
            String capability = baseline.at("/snapshot/capabilityVersion").asText();
            assertDoesNotThrow(() -> ChainSnapshotSupport.graph(baseline.at("/snapshot"),
                    endpoint.sourceKind(), capability, endpoint.sinkKind()), endpoint.label() + " baseline graph");
            ObjectNode injected = insertNumber(baseline.deepCopy());
            assertWellTypedInjectedNumber(injected);
            assertThrows(IOException.class, () -> ChainSnapshotSupport.graph(injected.at("/snapshot"),
                    endpoint.sourceKind(), capability, endpoint.sinkKind()), endpoint.label() + " native graph gate");
            assertThrows(IOException.class, () -> WorkerStart.parse(injected), endpoint.label() + " native capability");
            ObjectNode forged = injected.deepCopy();
            obj(forged, "/snapshot").put("capabilityVersion", "file-chain-v3");
            rebind(forged);
            assertThrows(IOException.class, () -> ChainSnapshotSupport.graph(forged.at("/snapshot"),
                    endpoint.sourceKind(), "file-chain-v3", endpoint.sinkKind()), endpoint.label() + " forged graph gate");
            assertThrows(IOException.class, () -> WorkerStart.parse(forged), endpoint.label() + " forged START");
        }
    }

    @Test void nativeValidFileDagCannotGainNumberEvenAfterAllHashesAreRebound() throws Exception {
        ObjectNode baseline = FileDagTestSupport.frame(start(), "/synthetic/number/a", "[]", "/synthetic/number/b", "[]");
        WorkerStart parsed = assertDoesNotThrow(() -> WorkerStart.parse(baseline.deepCopy()));
        assertNotNull(parsed.fileDagPlan); assertNull(parsed.filePlan);
        ObjectNode forged = baseline.deepCopy();
        ObjectNode snapshot = obj(forged, "/snapshot");
        ObjectNode numberConfig = numberConfig();
        ArrayNode steps = (ArrayNode) snapshot.at("/plan/steps");
        ArrayNode numericFields = (ArrayNode) steps.get(1).get("outputFields");
        snapshot.with("definition").withArray("nodes").addObject().put("id", "numeric").put("kind", "NUMBER")
                .set("config", numberConfig.deepCopy());
        steps.add(step("numeric", "NUMBER", numberConfig, numericFields, numericFields));
        ArrayNode edges = (ArrayNode) snapshot.at("/definition/edges");
        ((ObjectNode) edges.get(3)).put("target", "numeric");
        edges.addObject().put("id", "number-to-write").put("source", "numeric")
                .put("sourcePort", "out").put("target", "write").put("targetPort", "in");
        rebind(forged);
        assertWellTypedInjectedNumber(forged);
        assertThrows(IOException.class, () -> FileDagSnapshotPlan.parse(snapshot));
        assertThrows(IOException.class, () -> WorkerStart.parse(forged));
        snapshot.put("capabilityVersion", "file-chain-v3");
        rebind(forged);
        assertThrows(IOException.class, () -> FileSnapshotPlan.parse(snapshot));
        assertThrows(IOException.class, () -> WorkerStart.parse(forged));
    }

    @TestFactory Stream<DynamicTest> fileChainRehashCannotMoveNumberAcrossTheCapabilityBoundary() {
        List<Consumer<ObjectNode>> changes = List.of(
                frame -> obj(frame, "/snapshot").put("capabilityVersion", "file-chain-v1"),
                frame -> obj(frame, "/snapshot").put("capabilityVersion", "file-chain-v2"),
                frame -> obj(frame, "/snapshot/plan/steps/1/config/fields/0").put("action", "ADD"),
                frame -> {
                    obj(findNode((ArrayNode) frame.at("/snapshot/definition/nodes"), "numeric"), "/config/fields/0").put("action", "ADD");
                    obj(frame, "/snapshot/plan/steps/1/config/fields/0").put("action", "ADD");
                },
                frame -> obj(frame, "/snapshot/plan/steps/1/config/fields/0").put("roundingMode", "HALF_UP"),
                frame -> obj(frame, "/snapshot/plan/steps/1/outputFields/1").put("scale", 7),
                frame -> obj(frame, "/snapshot/plan/steps/1/inputFields/1").put("precision", 31),
                frame -> obj(frame, "/snapshot/plan/steps/1/outputFields/1").put("nullable", true),
                frame -> obj(frame, "/snapshot/plan/steps/1/outputFields/1").put("name", "renamed"),
                frame -> obj(frame, "/snapshot/plan/steps/1").put("nodeId", "filter"),
                frame -> {
                    ArrayNode steps = (ArrayNode) frame.at("/snapshot/plan/steps");
                    JsonNode numeric = steps.remove(1); steps.add(numeric);
                },
                frame -> obj(frame, "/snapshot/plan/outputFields/1").put("scale", 7),
                frame -> obj(frame, "/snapshot/plan/mappings/1").put("source", "amount"),
                frame -> obj(frame, "/snapshot/plan/mappings/1").put("target", "row_id"),
                frame -> obj(frame, "/snapshot/plan/source/fields/1").put("precision", 31),
                frame -> obj(frame, "/snapshot/connections/0").put("credentialRef", "datasource:1"),
                frame -> ((ArrayNode) frame.at("/snapshot/targetKeys")).set(0,
                        WorkerJson.JSON.getNodeFactory().textNode(WorkerJson.hash("other-target"))),
                frame -> obj(frame, "/snapshot/definition/edges/1").put("target", "write"));
        return Stream.iterate(0, n -> n + 1).limit(changes.size()).map(index -> DynamicTest.dynamicTest("NUMBER rebound drift " + index, () -> {
            ObjectNode frame = fileChain(false, true, "file-chain-v3");
            assertDoesNotThrow(() -> WorkerStart.parse(frame.deepCopy()));
            JsonNode original = frame.get("snapshot").deepCopy();
            String originalHash = frame.path("snapshotHash").asText();
            changes.get(index).accept(frame);
            assertNotEquals(original, frame.get("snapshot"), "mutation must change actual snapshot content");
            rehash(frame);
            assertNotEquals(originalHash, frame.path("snapshotHash").asText());
            assertEquals(WorkerJson.snapshotHash(frame.get("snapshot")), frame.path("snapshotHash").asText());
            assertThrows(IOException.class, () -> FileSnapshotPlan.parse(frame.get("snapshot")));
            assertThrows(IOException.class, () -> WorkerStart.parse(frame));
        }));
    }

    private ObjectNode jdbcFrame() {
        ObjectNode original = start();
        ObjectNode source = obj(original, "/snapshot/plan/source").deepCopy();
        ((ArrayNode) source.get("columns")).remove(2);
        JsonNode config = original.at("/snapshot/definition/nodes/0/config").deepCopy();
        JsonNode references = original.at("/snapshot/connections").deepCopy();
        JsonNode credentials = original.get("connections").deepCopy();
        ObjectNode frame = fileChainFrame(start(), "/synthetic/owned/assets", "[]", "JSON_ARRAY", defaultFields());
        obj(frame, "/snapshot").put("capabilityVersion", "jdbc-chain-v1").set("connections", references);
        obj(frame, "/snapshot/plan").set("source", source);
        sourceNode(frame).put("kind", "JDBC_SOURCE").set("config", config);
        frame.remove("file"); frame.set("connections", credentials);
        return rehash(frame);
    }

    private ObjectNode httpFrame() {
        ObjectNode frame = fileChainFrame(start(), "/synthetic/owned/assets", "[]", "JSON_ARRAY", defaultFields());
        obj(frame, "/snapshot").put("capabilityVersion", "http-chain-v1");
        ObjectNode config = sourceNode(frame).put("kind", "HTTP_SOURCE").putObject("config")
                .put("url", "https://api.example.test/rows").put("format", "JSON_ARRAY").put("maxBytes", 4096);
        config.set("fields", defaultFields());
        ArrayNode origins = WorkerJson.JSON.createArrayNode().add("https://api.example.test/");
        String hash = WorkerJson.snapshotHash(origins);
        ObjectNode source = obj(frame, "/snapshot/plan").putObject("source").put("nodeId", "read")
                .put("url", "https://api.example.test/rows").put("origin", "https://api.example.test/")
                .put("policyId", "http-public-v1").put("policyHash", hash).put("format", "JSON_ARRAY").put("maxBytes", 4096);
        source.set("fields", defaultFields());
        frame.remove("file");
        frame.putObject("http").put("policyId", "http-public-v1").put("policyHash", hash).set("allowedOrigins", origins);
        return rehash(frame);
    }

    private static ObjectNode fileChain(boolean withString, boolean withNumber, String capability) {
        ArrayNode fields = defaultFields();
        if (withString) fields.addObject().put("name", "label").put("type", "STRING").put("nullable", true).put("maxLength", 32);
        ObjectNode frame = fileChainFrame(start(), "/synthetic/owned/assets", "[]", "JSON_ARRAY", fields);
        ObjectNode snapshot = obj(frame, "/snapshot").put("capabilityVersion", capability);
        ArrayNode nodes = (ArrayNode) snapshot.at("/definition/nodes");
        ArrayNode steps = (ArrayNode) snapshot.at("/plan/steps");
        ArrayNode output = (ArrayNode) steps.get(0).get("outputFields");
        ArrayNode ordered = WorkerJson.JSON.createArrayNode();
        if (withString) {
            ObjectNode stringConfig = WorkerJson.JSON.createObjectNode();
            stringConfig.putArray("fields").addObject().put("name", "label").put("action", "TRIM");
            nodes.addObject().put("id", "clean").put("kind", "STRING").set("config", stringConfig.deepCopy());
            ordered.add(step("clean", "STRING", stringConfig, fields, fields));
        }
        ordered.add(steps.get(0).deepCopy());
        if (withNumber) {
            ObjectNode numberConfig = numberConfig();
            nodes.addObject().put("id", "numeric").put("kind", "NUMBER").set("config", numberConfig.deepCopy());
            ordered.add(step("numeric", "NUMBER", numberConfig, output, output));
        }
        ordered.add(steps.get(1).deepCopy());
        steps.removeAll(); steps.addAll(ordered);
        ArrayNode edges = (ArrayNode) snapshot.at("/definition/edges");
        edges.removeAll();
        List<String> ids = new ArrayList<>(); ids.add("read");
        if (withString) ids.add("clean");
        ids.add("project"); if (withNumber) ids.add("numeric"); ids.add("filter"); ids.add("write");
        for (int i = 1; i < ids.size(); i++) edges.addObject().put("id", "number-e" + i).put("source", ids.get(i - 1))
                .put("sourcePort", "out").put("target", ids.get(i)).put("targetPort", "in");
        return rehash(frame);
    }

    private static ObjectNode insertNumber(ObjectNode frame) {
        ObjectNode snapshot = obj(frame, "/snapshot");
        ArrayNode nodes = (ArrayNode) snapshot.at("/definition/nodes");
        ArrayNode steps = (ArrayNode) snapshot.at("/plan/steps");
        ArrayNode fields = (ArrayNode) steps.get(0).get("outputFields");
        ObjectNode numberConfig = numberConfig();
        nodes.addObject().put("id", "numeric").put("kind", "NUMBER").set("config", numberConfig.deepCopy());
        steps.insert(1, step("numeric", "NUMBER", numberConfig, fields, fields));
        ArrayNode edges = (ArrayNode) snapshot.at("/definition/edges");
        edges.removeAll();
        String[] ids = {"read", "project", "numeric", "filter", "write"};
        for (int i = 1; i < ids.length; i++) edges.addObject().put("id", "injected-e" + i).put("source", ids[i - 1])
                .put("sourcePort", "out").put("target", ids[i]).put("targetPort", "in");
        return rebind(frame);
    }

    private static void assertWellTypedInjectedNumber(ObjectNode frame) throws Exception {
        ArrayNode steps = (ArrayNode) frame.at("/snapshot/plan/steps");
        ArrayNode linearSteps = WorkerJson.JSON.createArrayNode();
        for (JsonNode candidate : steps) {
            if (!"UNION_ALL".equals(candidate.path("kind").asText())) linearSteps.add(candidate.deepCopy());
        }
        ArrayNode source = (ArrayNode) linearSteps.get(0).get("inputFields");
        TransformChain chain = assertDoesNotThrow(() -> TransformChain.compile(source, linearSteps, 65_536));
        var schema = RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(source));
        var input = new com.sqlmanager.etl.core.TypedRecord(schema, List.of(2L, new BigDecimal("-3.50")));
        var output = chain.apply(input);
        assertEquals(new BigDecimal("3.50000000"), output.get("total"));
        assertEquals(new BigDecimal("-3.50"), input.get("amount"));
        assertEquals(WorkerJson.snapshotHash(frame.get("snapshot")), frame.path("snapshotHash").asText());
    }

    private static void assertEndpointDispatch(WorkerStart parsed, String sourceKind, String sinkKind) {
        boolean fileSink = "FILE_SINK".equals(sinkKind);
        assertEquals(!fileSink && "JDBC_SOURCE".equals(sourceKind), parsed.jdbcChainPlan != null);
        assertEquals(!fileSink && "HTTP_SOURCE".equals(sourceKind), parsed.httpPlan != null);
        assertEquals(fileSink, parsed.fileOutputPlan != null);
        assertNull(parsed.plan); assertNull(parsed.filePlan); assertNull(parsed.fileDagPlan);
    }

    private static ObjectNode numberConfig() {
        ObjectNode config = WorkerJson.JSON.createObjectNode();
        config.putArray("fields").addObject().put("name", "total").put("action", "ABS").put("roundingMode", "UNNECESSARY");
        return config;
    }

    private static ObjectNode step(String id, String kind, ObjectNode config, ArrayNode input, ArrayNode output) {
        ObjectNode step = WorkerJson.JSON.createObjectNode().put("nodeId", id).put("kind", kind);
        step.set("config", config.deepCopy()); step.set("inputFields", input.deepCopy()); step.set("outputFields", output.deepCopy());
        return step;
    }

    private static ObjectNode findNode(ArrayNode nodes, String id) {
        for (JsonNode node : nodes) if (id.equals(node.path("id").asText())) return (ObjectNode) node;
        throw new AssertionError("Expected node missing");
    }

    private static ObjectNode sourceNode(ObjectNode frame) { return findNode((ArrayNode) frame.at("/snapshot/definition/nodes"), "read"); }
    private static ObjectNode obj(JsonNode node, String path) { return (ObjectNode) node.at(path); }

    private static ObjectNode rebind(ObjectNode frame) {
        rehash(frame);
        if (frame.has("output")) obj(frame, "/output").put("artifactId", WorkerJson.hash("file-artifact-v1\n"
                + frame.path("runId").asText() + "\n" + frame.path("generation").asLong() + "\n"
                + frame.path("snapshotHash").asText() + "\nwrite"));
        return frame;
    }

    private static void assertInvalid(ObjectNode frame) {
        assertThrows(IOException.class, () -> WorkerStart.parse(frame));
    }

    private record Endpoint(String label, String sourceKind, String sinkKind, FrameFactory frame) { }
    @FunctionalInterface private interface FrameFactory { ObjectNode get(); }
}

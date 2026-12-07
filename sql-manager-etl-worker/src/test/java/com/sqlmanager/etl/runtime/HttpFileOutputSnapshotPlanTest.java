package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.file.FileOutputFormat;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.security.KeyPair;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static com.sqlmanager.etl.runtime.HttpFileOutputTestSupport.*;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.sealForWorker;
import static org.junit.jupiter.api.Assertions.*;

class HttpFileOutputSnapshotPlanTest {
    private static final List<String> FORMATS = List.of("CSV", "JSON_ARRAY", "NDJSON");
    private static final List<String> CAPABILITIES = List.of(
            "file-output-v1", "file-output-v2", "file-output-v7",
            "http-file-output-v1", "http-file-output-v2", "http-file-output-v7");

    @Test void allFormatsKeepOneOutputRootLockAndDistinctArtifactIdentities() throws Exception {
        var targets = FileOutputTestSupport.startFrame().at("/snapshot/targetKeys");
        var artifacts = new java.util.HashSet<String>();
        for (boolean http : List.of(false, true)) {
            for (String format : FORMATS) {
                ObjectNode frame = fixture(http, format);
                WorkerStart parsed = WorkerStart.parse(frame);
                assertNotNull(parsed.fileOutputPlan);
                assertEquals(http, parsed.fileOutputPlan.isHttpSource());
                assertEquals(FileOutputFormat.valueOf(format), parsed.fileOutputPlan.outputFormat);
                assertEquals(targets, frame.at("/snapshot/targetKeys"));
                assertEquals(1, targets.size());
                assertEquals(WorkerJson.hash("file-output-root-v1\n" + parsed.fileOutputPlan.outputStorageIdentity),
                        targets.get(0).asText());
                assertTrue(parsed.connections.isEmpty());
                assertEquals(0, frame.at("/snapshot/connections").size());
                assertNull(parsed.plan); assertNull(parsed.httpPlan); assertNull(parsed.filePlan);
                assertNull(parsed.jdbcChainPlan); assertNull(parsed.fileDagPlan);
                assertEquals(http, parsed.httpPolicy != null);
                assertEquals(http, parsed.fileRoot == null);
                assertTrue(artifacts.add(parsed.fileOutputArtifactId));
                if (http) {
                    assertNull(parsed.fileOutputPlan.assetId);
                    assertNull(parsed.fileOutputPlan.sourceStorageIdentity);
                    assertNull(parsed.fileOutputPlan.sha256);
                }
            }
        }
    }

    @TestFactory Stream<DynamicTest> crossCapabilitySourceAndFormatAreRejectedWithValidOuterIdentity() {
        List<DynamicTest> tests = new ArrayList<>();
        for (boolean http : List.of(false, true)) {
            for (String format : FORMATS) {
                String correct = fixture(http, format).at("/snapshot/capabilityVersion").asText();
                for (String capability : CAPABILITIES) {
                    if (correct.equals(capability)) continue;
                    tests.add(DynamicTest.dynamicTest(correct + " rejects " + capability, () -> {
                        ObjectNode frame = fixture(http, format);
                        object(frame, "/snapshot").put("capabilityVersion", capability);
                        rebind(frame);
                        assertThrows(IOException.class, () -> FileOutputSnapshotPlan.parse(frame.get("snapshot")));
                        assertThrows(IOException.class, () -> WorkerStart.parse(frame));
                    }));
                }
            }
        }
        return tests.stream();
    }

    @TestFactory Stream<DynamicTest> frozenHttpAndDerivedOutputDriftCannotHideBehindRecomputedHashes() {
        List<Consumer<ObjectNode>> changes = List.of(
                f -> sourceNode(f).put("kind", "JDBC_SOURCE"),
                f -> object(f, "/snapshot").put("protocolVersion", 1),
                f -> object(f, "/snapshot/definition").put("protocolVersion", 1),
                f -> sourceNode(f).with("config").put("url", "https://api.example.test/different"),
                f -> object(f, "/snapshot/plan/source").put("url", "https://API.EXAMPLE.TEST:443/rows"),
                f -> object(f, "/snapshot/plan/source").put("origin", "https://other.example.test/"),
                f -> object(f, "/snapshot/plan/source").put("policyId", "http-public-v2"),
                f -> object(f, "/snapshot/plan/source").put("policyHash", "A".repeat(64)),
                f -> object(f, "/snapshot/plan/source").put("maxBytes", 4095),
                f -> object(f, "/snapshot/plan/source").put("maxPages", 1),
                f -> object(f, "/snapshot/plan/source").put("maxPages", 101),
                f -> object(f, "/snapshot/plan/source").put("format", "NDJSON"),
                f -> object(f, "/snapshot/plan/source/fields/0").put("nullable", true),
                f -> object(f, "/snapshot/plan/source").put("assetId", "80000000-0000-8000-8000-000000000001"),
                f -> object(f, "/snapshot/plan/source").put("connectionId", 1),
                f -> sourceNode(f).with("config").put("authorization", "not-allowed"),
                f -> object(f, "/snapshot/plan/steps/0/config/mappings/0").put("source", "amount"),
                f -> object(f, "/snapshot/plan/steps/0/inputFields/0").put("nullable", true),
                f -> object(f, "/snapshot/plan/outputFields/0").put("nullable", true),
                f -> object(f, "/snapshot/plan/mappings/0").put("source", "id"),
                f -> object(f, "/snapshot/plan/budgets").put("maxRows", 1),
                f -> object(f, "/snapshot/plan/sink").put("format", "AVRO"),
                f -> sinkNode(f).with("config").put("filename", "chosen.json"),
                f -> object(f, "/snapshot/plan/sink").put("path", "chosen.json"),
                f -> ((ArrayNode) f.at("/snapshot/connections")).addObject().put("id", 1),
                f -> ((ArrayNode) f.at("/snapshot/targetKeys")).add("a".repeat(64)),
                f -> ((ArrayNode) f.at("/snapshot/targetKeys")).set(0,
                        com.fasterxml.jackson.databind.node.TextNode.valueOf(WorkerJson.hash(
                                "http-file-output-root-v1\n" + f.at("/snapshot/plan/sink/storageIdentity").asText()))),
                f -> object(f, "/snapshot/definition/edges/0").put("target", "read"));
        List<DynamicTest> tests = new ArrayList<>();
        for (String format : FORMATS) {
            for (int i = 0; i < changes.size(); i++) {
                Consumer<ObjectNode> change = changes.get(i);
                tests.add(DynamicTest.dynamicTest(format + " frozen drift " + i, () -> {
                    ObjectNode frame = startFrame(format);
                    change.accept(frame);
                    rebind(frame);
                    assertThrows(IOException.class, () -> FileOutputSnapshotPlan.parse(frame.get("snapshot")));
                    assertThrows(IOException.class, () -> WorkerStart.parse(frame));
                }));
            }
        }
        return tests.stream();
    }

    @Test void omittedPagingDefaultsToOneButExplicitMismatchIsRejected() throws Exception {
        ObjectNode frame = startFrame("CSV");
        sourceNode(frame).with("config").remove("maxPages");
        object(frame, "/snapshot/plan/source").remove("maxPages");
        assertNotNull(WorkerStart.parse(rebind(frame)).httpPolicy);
        object(frame, "/snapshot/plan/source").put("maxPages", 2);
        assertThrows(IOException.class, () -> WorkerStart.parse(rebind(frame)));
    }

    @Test void definitionUrlMayCanonicalizeButFrozenUrlMustAlreadyBeCanonical() throws Exception {
        ObjectNode frame = startFrame("JSON_ARRAY");
        sourceNode(frame).with("config").put("url", "HTTPS://API.EXAMPLE.TEST:443/rows");
        assertNotNull(WorkerStart.parse(rebind(frame)).fileOutputPlan);
        object(frame, "/snapshot/plan/source").put("url", "HTTPS://API.EXAMPLE.TEST:443/rows");
        assertThrows(IOException.class, () -> WorkerStart.parse(rebind(frame)));
    }

    @TestFactory Stream<DynamicTest> plainAndSealedStartRequireExactHttpOutputBootstrap() throws Exception {
        KeyPair keys = WorkerStart.newHandshakeKeyPair();
        List<Consumer<ObjectNode>> changes = List.of(
                f -> f.remove("http"),
                f -> f.putNull("http"),
                f -> f.put("http", "wrong-type"),
                f -> f.remove("output"),
                f -> f.putNull("output"),
                f -> f.put("output", "wrong-type"),
                f -> f.set("file", FileOutputTestSupport.startFrame().get("file")),
                f -> ((ArrayNode) f.get("connections")).addObject().put("id", 1),
                f -> object(f, "/http").put("policyHash", "a".repeat(64)),
                f -> object(f, "/http").put("policyId", "other"),
                f -> object(f, "/http").put("extra", true),
                f -> ((ArrayNode) f.at("/http/allowedOrigins")).add(ORIGIN),
                f -> ((ArrayNode) f.at("/http/allowedOrigins")).set(0,
                        com.fasterxml.jackson.databind.node.TextNode.valueOf("https://other.example.test/")),
                f -> ((ArrayNode) f.at("/http/allowedOrigins")).add("http://127.0.0.1/"),
                f -> object(f, "/output").put("artifactId", "a".repeat(64)),
                f -> object(f, "/output").put("storageIdentity", "a".repeat(64)),
                f -> object(f, "/output").put("filename", "chosen.csv"));
        List<DynamicTest> tests = new ArrayList<>();
        for (String format : FORMATS) {
            for (int i = 0; i < changes.size(); i++) {
                Consumer<ObjectNode> change = changes.get(i);
                tests.add(DynamicTest.dynamicTest(format + " bootstrap " + i, () -> {
                    ObjectNode frame = startFrame(format);
                    change.accept(frame);
                    assertThrows(IOException.class, () -> WorkerStart.parse(frame));
                    ObjectNode sealed = sealForWorker(frame, WorkerStart.hello(keys.getPublic()));
                    assertThrows(IOException.class, () -> WorkerStart.parseSealed(sealed, keys.getPrivate()));
                }));
            }
        }
        return tests.stream();
    }

    @Test void sealedStartSupportsAllFormatsAndStillBindsGeneration() throws Exception {
        KeyPair keys = WorkerStart.newHandshakeKeyPair();
        for (String format : FORMATS) {
            ObjectNode frame = startFrame(format);
            ObjectNode sealed = sealForWorker(frame, WorkerStart.hello(keys.getPublic()));
            assertFalse(sealed.has("connections"));
            assertFalse(sealed.has("file"));
            WorkerStart parsed = WorkerStart.parseSealed(sealed, keys.getPrivate());
            assertTrue(parsed.fileOutputPlan.isHttpSource());
            assertTrue(parsed.connections.isEmpty());
            assertEquals(frame.path("snapshotHash").asText(), parsed.snapshotHash);
            sealed.put("generation", frame.path("generation").asLong() + 1);
            assertThrows(IOException.class, () -> WorkerStart.parseSealed(sealed, keys.getPrivate()));
        }
    }

    @Test void sourceConstructionRequiresTheCorrectRootPolicyPairWithoutOpeningTransport() throws Exception {
        WorkerStart http = WorkerStart.parse(startFrame("CSV"));
        WorkerStart file = WorkerStart.parse(FileOutputTestSupport.startFrame());
        FileOutputSnapshotPlan.Metrics metrics = new FileOutputSnapshotPlan.Metrics();
        ExecutionHooks hooks = new ExecutionHooks() {
            public void checkMayWrite() { fail("No transport may open during construction"); }
            public CommitDecision beforeCommit() { throw new AssertionError("No commit"); }
            public void afterCommit() { fail("No commit"); }
            public void afterRollback() { fail("No rollback"); }
            public void outcomeUnknown() { fail("No transaction"); }
        };
        assertThrows(IllegalArgumentException.class,
                () -> http.fileOutputPlan.source(file.fileRoot, http.httpPolicy, hooks, System.nanoTime(), metrics));
        assertThrows(IllegalArgumentException.class,
                () -> http.fileOutputPlan.source(null, null, hooks, System.nanoTime(), metrics));
        assertThrows(IllegalArgumentException.class,
                () -> file.fileOutputPlan.source(file.fileRoot, http.httpPolicy, hooks, System.nanoTime(), metrics));
        assertThrows(IllegalArgumentException.class,
                () -> file.fileOutputPlan.source(null, null, hooks, System.nanoTime(), metrics));
        assertDoesNotThrow(() -> http.fileOutputPlan.source(null, http.httpPolicy, hooks, System.nanoTime(), metrics).close());
    }

    private static ObjectNode fixture(boolean http, String format) {
        return http ? startFrame(format) : FileOutputTestSupport.output(FileOutputTestSupport.startFrame(), format);
    }
}

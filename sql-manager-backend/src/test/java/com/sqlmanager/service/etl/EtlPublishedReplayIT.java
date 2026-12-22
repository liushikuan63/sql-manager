package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.config.TestExecutionGate;
import com.sqlmanager.mapper.DataSourceMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Explicit cross-build gate: publish on the baseline, run PublishedReplayIT, then readWire on either backend. */
class EtlPublishedReplayIT extends EtlResultSummaryFixture {
    private static final String CSV = "id\r\n-1\r\n2\r\n";

    private static Path directory(String name) {
        String configured = System.getProperty(name);
        assertNotNull(configured, "Specify a dedicated absolute directory: -D" + name);
        Path path = Paths.get(configured);
        assertTrue(path.isAbsolute());
        return path.normalize();
    }

    @Test void publish() throws Exception {
        // A candidate must never replace the original snapshots and accidentally test itself.
        Path fixtures = Files.createDirectory(directory("etl.replay.fixtures"));
        publish(fixtures, "legacy", false);
        publish(fixtures, "reject", true);
    }

    private void publish(Path fixtures, String label, boolean reject) throws Exception {
        String input = fixtures.resolve("input").toString(), output = fixtures.resolve(label + "-output").toString();
        Map<String, Object> asset = new LinkedHashMap<>();
        asset.put("assetId", EtlFileOutputTestSupport.ASSET);
        asset.put("sizeBytes", (long) CSV.getBytes(UTF_8).length);
        asset.put("sha256", EtlJdbcCompiler.hash(CSV));
        asset.put("storageIdentity", EtlJdbcCompiler.hash(input));
        EtlFileStore files = mock(EtlFileStore.class);
        EtlArtifactStore artifacts = mock(EtlArtifactStore.class);
        when(files.inspect(EtlFileOutputTestSupport.ASSET)).thenReturn(asset);
        when(artifacts.storageIdentity()).thenReturn(EtlJdbcCompiler.hash(output));
        DataSourceMapper mapper = mock(DataSourceMapper.class);
        JdbcConnectionFactory connections = mock(JdbcConnectionFactory.class);
        EtlJdbcCompiler compiler = new EtlJdbcCompiler(mapper, connections, TestExecutionGate.ready(),
                files, new EtlHttpPolicy(""), artifacts);
        ObjectNode draft = reject ? EtlRejectSnapshotContractTest.definition()
                : (ObjectNode) EtlFileOutputTestSupport.snapshot().get("definition");
        if (reject) {
            ((ObjectNode) draft.at("/nodes/1/config/predicate")).put("op", "GE").put("value", 0);
            ((ObjectNode) draft.at("/nodes/1/config/quality")).put("maxFailures", 1);
        }
        String flow = (String) store.create(7L, UUID.randomUUID().toString(), label, "", draft).get("id");
        String version = (String) store.publish(7L, flow, 1L, "publish", compiler::compile).get("id");
        String run = (String) store.createRun(7L, flow, version, "run", () -> { }).get("id");
        store.transitionRun(run, 1L, "QUEUED", "STARTING", EtlFlowStore.OutcomeEvidence.NONE);
        long generation = ((Number) store.getRun(run).get("executionGeneration")).longValue();
        String hash = hash(run);
        JsonNode snapshot = (JsonNode) newStore().getVersion(flow, version).get("snapshot");
        assertEquals(reject ? "file-output-v9-quality-reject-v1" : "file-output-v1",
                snapshot.path("capabilityVersion").asText());
        assertEquals(hash, EtlJdbcCompiler.hash(EtlGraphContract.canonical(snapshot).toString()));
        assertTrue(snapshot.path("connections").isArray() && snapshot.get("connections").isEmpty());
        verifyNoInteractions(mapper, connections);

        // Only file handles and a test nonce. No JDBC connection, endpoint, credential or private key.
        ObjectNode start = json.createObjectNode().put("protocolVersion", 1).put("type", "START")
                .put("runId", run).put("generation", generation).put("snapshotHash", hash).put("nonce", repeat('a', 64));
        start.set("snapshot", snapshot);
        start.putArray("connections");
        start.set("file", json.<ObjectNode>valueToTree(asset).put("root", input));
        ObjectNode main = start.putObject("output").put("root", output).put("storageIdentity", EtlJdbcCompiler.hash(output))
                .put("artifactId", EtlFileOutputContract.artifactId(run, generation, hash, "sink"));
        ObjectNode bundle = json.createObjectNode().put("csv", CSV);
        bundle.set("start", start);
        if (reject) {
            ObjectNode identity = store.rejectPlan(run, generation, hash).identity();
            bundle.set("identity", identity);
            start.put("diagnosticsVersion", 1).put("rejectArtifactVersion", 1);
            start.set("rejectOutput", main.deepCopy().set("artifactId", identity.get("artifactId")));
        }
        Files.write(fixtures.resolve(label + ".json"), json.writeValueAsBytes(bundle), CREATE_NEW);
    }

    @Test void readWire() throws Exception {
        readWire("legacy", false);
        readWire("reject", true);
    }

    private void readWire(String label, boolean reject) throws Exception {
        JsonNode start = json.readTree(Files.readAllBytes(directory("etl.replay.fixtures").resolve(label + ".json"))).get("start");
        Path wire = directory("etl.replay.wire").resolve(label + ".ndjson");
        long rejectSequence = 0;
        try (InputStream input = Files.newInputStream(wire)) {
            EtlWorkerProtocol.Handshake hello = EtlWorkerProtocol.readHandshake(input, reject, reject);
            EtlWorkerProtocol protocol = protocol(start, reject);
            if (reject) {
                protocol.enableDiagnostics(start.get("snapshot"));
                protocol.enableRejectArtifact(hello, start);
            }
            List<String> controls = new ArrayList<>();
            ObjectNode last = null;
            for (ObjectNode frame; (frame = protocol.read(input)) != null; ) {
                String type = frame.get("type").asText();
                if (!"MAY_WRITE".equals(type)) controls.add(type);
                if ("REJECT_PUBLISH".equals(type)) rejectSequence = frame.get("seq").longValue();
                if ("AFTER_COMMIT".equals(type)) assertEquals(start.at("/output/artifactId"), frame.at("/artifact/artifactId"));
                last = frame;
            }
            assertEquals(reject ? Arrays.asList("REJECT_PUBLISH", "REJECT_PUBLISHED", "BEFORE_COMMIT", "AFTER_COMMIT", "RESULT")
                    : Arrays.asList("BEFORE_COMMIT", "AFTER_COMMIT", "RESULT"), controls);
            assertNotNull(last);
            assertEquals("SUCCEEDED", last.get("status").asText());
            assertEquals(reject ? 16 : 14, last.size());
            assertEquals(reject, last.has("diagnostics"));
            assertEquals(reject, last.has("rejectArtifact"));
            if (reject) assertEquals(start.at("/rejectOutput/artifactId"), last.at("/rejectArtifact/artifact/artifactId"));
        }
        if (reject) {
            // A legacy session without the separate role must never accept its publish request.
            try (InputStream input = Files.newInputStream(wire)) {
                EtlWorkerProtocol.readHandshake(input, true, true);
                EtlWorkerProtocol old = protocol(start, true);
                old.enableDiagnostics(start.get("snapshot"));
                assertTrue(rejectSequence > 1);
                for (long seq = 1; seq < rejectSequence; seq++) {
                    assertEquals("MAY_WRITE", old.read(input).get("type").asText());
                }
                assertThrows(IOException.class, () -> old.read(input));
            }
        }
    }

    private EtlWorkerProtocol protocol(JsonNode start, boolean reject) {
        return new EtlWorkerProtocol(start.get("runId").textValue(), start.get("generation").longValue(),
                start.get("snapshotHash").textValue(), start.get("nonce").textValue(),
                reject ? EtlArtifactFormat.NDJSON : EtlArtifactFormat.CSV);
    }
}

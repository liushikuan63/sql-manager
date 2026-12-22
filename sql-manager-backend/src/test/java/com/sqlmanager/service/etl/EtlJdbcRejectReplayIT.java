package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** Explicit Linux IT: both inputs are real published runs, not seeded reject files or receipts. */
class EtlJdbcRejectReplayIT extends EtlJdbcRejectRuntime {
    // Reject artifact line 2 is source line 3. A wrong index still inserts the right ID but the wrong marker.
    private static final String INPUT = "{\"id\":1,\"标记\":100}\n"
            + "{\"id\":-1,\"标记\":200}\n{\"id\":-2,\"标记\":300}\n";
    private static final String KEY = "correct-line-two";

    @Test void publishesAndReplaysOnlySelectedPhysicalRejectLine() throws Exception {
        String asset = launch(INPUT);
        String fileRun = publishAndRun(graph(asset, null), "file-output-v9-quality-reject-v1", 1);
        String fileReject = confirmedReject(fileRun);
        assertTrue(targetRows().isEmpty());
        assertEquals(4, filesUnder(output).size(), "File sink must publish both roles and their sidecars");
        String run = publishAndRun(graph(asset, table), "file-jdbc-quality-reject-v1", 2);
        String artifact = confirmedReject(run);
        assertNotEquals(fileRun, run);
        assertNotEquals(fileReject, artifact);
        assertNotSame(children.get(0), children.get(1));
        Map<String, String> before = targetRows();
        assertEquals(Collections.singleton("1:100"), before.keySet());
        assertEquals(6, filesUnder(output).size(), "JDBC sink must add only the reject data and sidecar");
        assertRunFacts(run);
        assertReport(run, reconcile().reconcileRun(run));
        assertReport(run, reconcile().getReport(run));

        Path blob = input.resolve(asset + ".blob");
        assertArrayEquals(INPUT.getBytes(StandardCharsets.UTF_8), Files.readAllBytes(blob));
        Files.move(blob, root.resolve("unavailable-source"));
        assertTrue(Files.notExists(blob));
        Map<String, String> originalFiles = filesUnder(root);
        assertTrue(filesUnder(patches).isEmpty());
        assertPage(fileRun, fileReject, false, 0);
        assertPage(run, artifact, true, 0);
        assertPage(run, artifact, true, 1);
        assertTrue(receipts().listReceipts(run).isEmpty());

        EtlFlowException unsupported = expectError(422, "ETL_REPLAY_UNSUPPORTED",
                () -> replay(fileRun, fileReject, 2, 2));
        assertTrue(receipts().listReceipts(fileRun).isEmpty());
        assertEquals(originalFiles, filesUnder(root));
        expectError(409, "ETL_REJECT_ARTIFACT_UNAVAILABLE", () -> replay(run, fileReject, 2, 2));
        assertTrue(receipts().listReceipts(run).isEmpty());
        assertEquals(before, targetRows());
        assertEquals(originalFiles, filesUnder(root));

        JsonNode first = replay(run, artifact, 2, 2);
        String receipt = assertReceipt(run, first, false);
        Map<String, String> after = targetRows();
        assertEquals(new HashSet<>(Arrays.asList("1:100", "2:300")), after.keySet());
        assertEquals(before.get("1:100"), after.get("1:100"), "Original committed row was rewritten");
        assertEquals(originalFiles, filesUnder(root));

        // A new service and receipt store must recover the same result from SQL, not a process cache.
        JsonNode duplicate = replay(run, artifact, 2, 2);
        assertEquals(receipt, assertReceipt(run, duplicate, true));
        Map<String, String> repeated = targetRows();
        assertEquals(after, repeated, "Second submission changed PostgreSQL tuple identity");
        expectError(409, "ETL_IDEMPOTENCY_CONFLICT", () -> replay(run, artifact, 2, 5));
        expectError(400, "ETL_INVALID_ARGUMENT", () -> replay(run, artifact, 3, 5));
        assertEquals(after, targetRows());
        assertEquals(2, children.size(), "Replay must not submit another run");
        assertFalse(store.hasTargetLocks());
        assertTrue(Files.notExists(blob));
        assertRunFacts(run);
        assertReport(run, reconcile().getReport(run));
        assertEquals(artifact, confirmedReject(run));
        assertEquals(fileReject, confirmedReject(fileRun));
        assertEquals(originalFiles, filesUnder(root));
        int remaining = filesUnder(patches).size();
        assertEquals(0, remaining);
        int count = jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_replay_receipt", Integer.class);
        assertEquals(1, count);
        System.out.println("DF28_JDBC_REJECT_EVIDENCE postgres=16 worker=21 children=" + children.size()
                + " rejected=2 before=" + before.size() + " after=" + after.size() + " duplicate=" + repeated.size()
                + " sourceReads=" + first.get("sourceReadCount") + " receipts=" + count
                + " unsupported=" + unsupported.getStatus() + " patchFiles=" + remaining
                + " run=" + run + " artifact=" + artifact + " receipt=" + receipt + " table=" + table);
    }

    private String confirmedReject(String run) throws IOException {
        Map<String, Object> detail = newStore().getRunDetails(run);
        long generation = ((Number) detail.get("executionGeneration")).longValue();
        String hash = (String) detail.get("snapshotHash");
        assertEquals("SUCCEEDED", detail.get("status"));
        JsonNode summary = (JsonNode) detail.get("resultSummary");
        assertEquals("COMMITTED", summary.path("targetState").asText());
        assertEquals(3, summary.path("readRows").asLong(-1));
        assertEquals(1, summary.path("batchedRows").asLong(-1));
        JsonNode diagnostics = (JsonNode) detail.get("nodeDiagnostics");
        JsonNode guard = null;
        for (JsonNode node : diagnostics.path("nodes")) {
            if ("guard".equals(node.path("nodeId").asText())) guard = node;
        }
        assertNotNull(guard);
        assertEquals(3, guard.path("input").asLong(-1));
        assertEquals(1, guard.path("output").asLong(-1));
        assertEquals(2, guard.path("rejected").asLong(-1));
        JsonNode observation = newStore().getRejectArtifactObservation(run, generation, hash);
        assertNotNull(observation, "Missing durable reject observation");
        assertEquals("CONFIRMED", observation.path("status").asText());
        JsonNode descriptor = observation.path("artifact");
        assertEquals(run, descriptor.path("runId").asText());
        assertEquals(generation, descriptor.path("generation").asLong(-1));
        assertEquals(hash, descriptor.path("snapshotHash").asText());
        assertEquals("REJECT", descriptor.path("role").asText());
        assertEquals("NDJSON_ENVELOPE_V1", descriptor.path("format").asText());
        assertEquals(2, descriptor.path("rowCount").asLong(-1));
        String artifact = descriptor.path("artifactId").asText();
        assertTrue(artifact.matches("[0-9a-f]{64}"));
        assertTrue(Files.isRegularFile(output.resolve(artifact + ".reject-confirmed")));
        byte[] raw = Files.readAllBytes(output.resolve(artifact + ".ndjson"));
        String text = new String(raw, StandardCharsets.UTF_8);
        assertEquals(raw.length, descriptor.path("sizeBytes").asLong(-1));
        assertEquals(EtlJdbcCompiler.hash(text), descriptor.path("sha256").asText());
        String[] lines = text.split("\n", -1);
        assertEquals(3, lines.length);
        assertEquals("", lines[2]);
        for (int index = 0; index < 2; index++) {
            JsonNode line = json.readTree(lines[index]);
            assertEquals("guard", line.path("nodeId").asText());
            assertEquals(-1 - index, line.at("/record/id").asLong());
            assertEquals(200 + index * 100, line.at("/record/标记").asLong());
        }
        return artifact;
    }

    private void assertRunFacts(String run) {
        Map<String, Object> facts = newStore().getRunFacts(run);
        assertEquals(run, facts.get("id"));
        assertEquals(newStore().getRun(run).get("executionGeneration"), facts.get("executionGeneration"));
        assertEquals(3L, facts.get("readRows"));
        assertEquals(1L, facts.get("writtenRows"));
        assertEquals(2L, facts.get("rejectedRows"));
    }

    private void assertReport(String run, Map<String, Object> report) {
        assertNotNull(report);
        assertEquals(run, report.get("runId"));
        assertEquals(3L, report.get("sourceCount"));
        assertEquals(1L, report.get("targetCount"));
        assertEquals(2L, report.get("rejectCount"));
        assertEquals(0L, report.get("counterGap"));
        assertEquals("COUNTER_ONLY", report.get("status"));
        assertEquals(Boolean.FALSE, report.get("matched"));
        assertTrue(report.containsKey("exactDiffCount"));
        assertNull(report.get("exactDiffCount"));
        JsonNode detail = json.valueToTree(report.get("detail"));
        assertTrue(detail.path("metricsPresent").asBoolean());
        assertTrue(detail.path("counterApplicable").asBoolean());
        assertEquals("COUNTER_BASED", detail.path("mode").asText());
    }

    private void assertPage(String run, String artifact, boolean supported, int after) {
        JsonNode page = json.valueToTree(ecosystem().listRejects(run, 1, after, artifact, ACTOR, "ADMIN"));
        assertEquals(artifact, page.path("artifactId").asText());
        assertEquals(2, page.path("total").asLong(-1));
        assertTrue(page.path("replaySupported").isBoolean());
        assertEquals(supported, page.get("replaySupported").booleanValue());
        assertEquals(1, page.path("records").size());
        assertEquals(after + 1, page.at("/records/0/lineNumber").asInt(-1));
        assertEquals(-1 - after, page.at("/records/0/payload/record/id").asLong());
        assertEquals(200 + 100 * after, page.at("/records/0/payload/record/标记").asLong());
        assertTrue(page.path("hasMore").isBoolean());
        assertEquals(after == 0, page.get("hasMore").booleanValue());
        if (after == 0) assertEquals(1, page.path("nextAfterLine").asInt(-1));
    }

    private JsonNode replay(String run, String artifact, int line, long id) {
        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("lineNumber", line);
        patch.put("fields", Collections.singletonMap("id", id));
        return json.valueToTree(ecosystem().replayRejects(run, Collections.emptyMap(),
                Collections.singletonList(patch), ACTOR, "ADMIN", KEY, artifact));
    }

    private String assertReceipt(String run, JsonNode result, boolean repeated) throws IOException {
        assertEquals("SUCCEEDED", result.path("status").asText());
        assertEquals(1, result.path("writtenToTarget").asLong(-1));
        assertEquals(0, result.path("sourceReadCount").asLong(-1));
        assertTrue(result.path("idempotentReplay").isBoolean());
        assertEquals(repeated, result.get("idempotentReplay").booleanValue());
        String receipt = result.path("replayReceiptId").asText();
        assertFalse(receipt.isEmpty());
        List<Map<String, Object>> rows = receipts().listReceipts(run);
        assertEquals(1, rows.size());
        Map<String, Object> persisted = rows.get(0);
        assertEquals(receipt, persisted.get("replayId"));
        assertEquals(run, persisted.get("parentRunId"));
        assertEquals(ACTOR, persisted.get("actorId"));
        assertEquals("SUCCEEDED", persisted.get("state"));
        JsonNode saved = json.readTree(jdbc.queryForObject("SELECT response_json FROM t_etl_replay_receipt "
                + "WHERE parent_run_id=? AND replay_id=? AND idempotency_key_hash=?", String.class,
                run, receipt, EtlJdbcCompiler.hash(KEY)));
        assertEquals(1, saved.at("/receipt/writtenToTarget").asLong(-1));
        assertEquals(0, saved.at("/receipt/sourceReadCount").asLong(-1));
        return receipt;
    }

    private static EtlFlowException expectError(int status, String code, Executable action) {
        EtlFlowException error = assertThrows(EtlFlowException.class, action);
        assertEquals(status, error.getStatus());
        assertEquals(code, error.getCode());
        return error;
    }

    private static Map<String, String> filesUnder(Path directory) throws IOException {
        Map<String, String> result = new TreeMap<>();
        try (Stream<Path> paths = Files.walk(directory)) {
            for (Path path : paths.collect(Collectors.toList())) {
                assertFalse(Files.isSymbolicLink(path));
                if (Files.isDirectory(path)) continue;
                assertTrue(Files.isRegularFile(path));
                result.put(directory.relativize(path).toString(),
                        java.util.Base64.getEncoder().encodeToString(Files.readAllBytes(path)));
            }
        }
        return result;
    }

    private ObjectNode graph(String asset, String table) {
        ObjectNode graph = json.createObjectNode().put("protocolVersion", 2);
        ArrayNode nodes = graph.putArray("nodes");
        ArrayNode fields = nodes.addObject().put("id", "read").put("kind", "FILE_SOURCE").putObject("config")
                .put("assetId", asset).put("format", "NDJSON").putArray("fields");
        for (String field : new String[]{"id", "标记"}) {
            fields.addObject().put("name", field).put("type", "INT64").put("nullable", false);
        }
        ObjectNode guard = nodes.addObject().put("id", "guard").put("kind", "ASSERT").putObject("config");
        guard.putObject("predicate").put("op", "GE").put("field", "id").put("value", 1);
        guard.putObject("quality").put("action", "REJECT");
        ObjectNode sink = nodes.addObject().put("id", "write").put("kind", table == null ? "FILE_SINK" : "JDBC_SINK")
                .putObject("config");
        if (table == null) {
            sink.put("format", "NDJSON").put("maxRows", 10).put("maxBytes", 8388608)
                    .put("maxValueBytes", 4096).put("timeoutSeconds", 20);
        } else {
            sink.put("dataSourceId", dataSourceId).put("schema", "public").put("table", table).put("writeMode", "INSERT");
        }
        ArrayNode edges = graph.putArray("edges");
        edges.addObject().put("id", "a").put("source", "read").put("sourcePort", "out").put("target", "guard").put("targetPort", "in");
        edges.addObject().put("id", "b").put("source", "guard").put("sourcePort", "out").put("target", "write").put("targetPort", "in");
        return graph;
    }
}

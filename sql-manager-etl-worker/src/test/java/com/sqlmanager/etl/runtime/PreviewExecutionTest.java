package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.function.Consumer;
import java.util.concurrent.atomic.AtomicInteger;

import static com.sqlmanager.etl.runtime.RuntimeTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

class PreviewExecutionTest {

    @Test
    void handshakeOffersPreviewVersionOnlyWhenRequestedAndRejectsTamperedAad() throws Exception {
        ObjectNode frame = jdbcPreviewStart("read", 200, 20);
        ByteArrayOutputStream out1 = new ByteArrayOutputStream(), err1 = new ByteArrayOutputStream();
        int unofferedExit = EtlWorkerMain.run(new ParentPipe(frame, out1, req -> "ACKNOWLEDGED"),
                out1, EtlWorkerMainTestPrint(err1), creds -> { throw new AssertionError("MUST_NOT_OPEN"); }, true, false, false);
        assertEquals(1, unofferedExit);
        assertFalse(wireFrames(out1).getFirst().has("previewVersions"));
        assertTrue(frames(out1).isEmpty());

        ByteArrayOutputStream out2 = new ByteArrayOutputStream(), err2 = new ByteArrayOutputStream();
        int tamperedExit = EtlWorkerMain.run(new ParentPipe(frame, out2, req -> "ACKNOWLEDGED",
                sealed -> ((ObjectNode) sealed.at("/snapshot/plan")).put("targetNodeId", "map")),
                out2, EtlWorkerMainTestPrint(err2), creds -> { throw new AssertionError("MUST_NOT_OPEN"); }, true, false, true);
        assertEquals(1, tamperedExit);
        assertEquals(1, wireFrames(out2).getFirst().at("/previewVersions/0").asInt());
        assertTrue(frames(out2).isEmpty());
    }

    @Test
    void jdbcPreviewExecutesPrefixPreservesExactNumbersNeverOpensSinkAndClosesSource() throws Exception {
        ObjectNode frame = p2JdbcChainPreviewStart("filter_step", 200, 1);
        WorkerStart parsed = WorkerStart.parse(frame, true, false, true);
        assertNotNull(parsed.previewPlan);
        assertEquals(1, parsed.connections.size());

        PreviewSnapshotPlan plan = parsed.previewPlan;
        NodeMetrics metrics = plan.createMetrics();
        AtomicInteger closes = new AtomicInteger();
        com.sqlmanager.etl.core.RecordSchema srcSchema = RecordSnapshotSupport.schema(
                RecordSnapshotSupport.fields((ArrayNode) frame.at("/snapshot/plan/steps/0/inputFields")));
        List<com.sqlmanager.etl.core.TypedRecord> inputRows = List.of(
                new com.sqlmanager.etl.core.TypedRecord(srcSchema, java.util.Arrays.asList(1L, new BigDecimal("10.5000"), "skip")),
                new com.sqlmanager.etl.core.TypedRecord(srcSchema, java.util.Arrays.asList(2L, new BigDecimal("12.3400"), "keep")),
                new com.sqlmanager.etl.core.TypedRecord(srcSchema, java.util.Arrays.asList(9223372036854775807L, new BigDecimal("99.0000"), null)));

        com.sqlmanager.etl.connector.jdbc.RecordSource syntheticSource = new com.sqlmanager.etl.connector.jdbc.RecordSource() {
            @Override public void read(RowConsumer consumer) throws Exception {
                for (var r : inputRows) consumer.accept(r);
            }
            @Override public void close() { closes.incrementAndGet(); }
        };

        PreviewExecutor.PreviewOutcome outcome = new PreviewExecutor().execute(
                plan, syntheticSource, new NoopHooks(), System.nanoTime(), metrics);
        assertEquals(1, closes.get());
        assertEquals("SUCCEEDED", outcome.status());
        assertEquals(2L, outcome.readRows()); // row 1 filtered out, row 2 sampled, row 3 triggers SAMPLE_ROW_LIMIT before delivery
        assertEquals(1, outcome.sampleRows());
        assertTrue(outcome.truncated());
        assertEquals("SAMPLE_ROW_LIMIT", outcome.truncationReason().name());
        String rawJson = outcome.rows().toString();
        assertTrue(rawJson.contains("12.3400"), "Trailing zero scale must be preserved: " + rawJson);

        // Increase maxSampleRows to 10 -> all 3 rows read, 2 matched, natural EOF -> truncated == false!
        ObjectNode fullFrame = p2JdbcChainPreviewStart("filter_step", 200, 10);
        PreviewSnapshotPlan fullPlan = WorkerStart.parse(fullFrame, true, false, true).previewPlan;
        NodeMetrics fullMetrics = fullPlan.createMetrics();
        PreviewExecutor.PreviewOutcome fullOutcome = new PreviewExecutor().execute(
                fullPlan, new com.sqlmanager.etl.connector.jdbc.RecordSource() {
                    @Override public void read(RowConsumer consumer) throws Exception {
                        for (var r : inputRows) consumer.accept(r);
                    }
                    @Override public void close() { closes.incrementAndGet(); }
                }, new NoopHooks(), System.nanoTime(), fullMetrics);
        assertEquals(2, closes.get());
        assertEquals("SUCCEEDED", fullOutcome.status());
        assertEquals(3L, fullOutcome.readRows());
        assertEquals(2, fullOutcome.sampleRows());
        assertFalse(fullOutcome.truncated());
        assertEquals("NONE", fullOutcome.truncationReason().name());
        String fullRaw = fullOutcome.rows().toString();
        assertTrue(fullRaw.contains("9223372036854775807"), "Exact Long.MAX_VALUE must be preserved: " + fullRaw);
        assertTrue(fullRaw.contains("99.0000"), "Exact scale 4 zero must be preserved: " + fullRaw);
        assertTrue(fullRaw.contains("\"note\":null"));

        // Low-selectivity filter hitting READ_ROW_LIMIT (maxReadRows = 1 -> row 1 filtered out -> 0 samples, READ_ROW_LIMIT)
        ObjectNode readCapFrame = p2JdbcChainPreviewStart("filter_step", 1, 10);
        PreviewSnapshotPlan readCapPlan = WorkerStart.parse(readCapFrame, true, false, true).previewPlan;
        PreviewExecutor.PreviewOutcome readCapOutcome = new PreviewExecutor().execute(
                readCapPlan, new com.sqlmanager.etl.connector.jdbc.RecordSource() {
                    @Override public void read(RowConsumer consumer) throws Exception {
                        for (var r : inputRows) consumer.accept(r);
                    }
                    @Override public void close() { closes.incrementAndGet(); }
                }, new NoopHooks(), System.nanoTime(), readCapPlan.createMetrics());
        assertEquals("SUCCEEDED", readCapOutcome.status());
        assertEquals(1L, readCapOutcome.readRows());
        assertEquals(0, readCapOutcome.sampleRows());
        assertTrue(readCapOutcome.truncated());
        assertEquals("READ_ROW_LIMIT", readCapOutcome.truncationReason().name());
    }

    @Test
    void httpPreviewParsesSnapshotAndPropagatesHttpPageLimitCleanly() throws Exception {
        String baseUrl = "https://api.example.test";
        ObjectNode frame = httpPreviewStart(baseUrl + "/items", 5, 1, 200, 20);
        WorkerStart parsed = WorkerStart.parse(frame, true, false, true);
        assertNotNull(parsed.previewPlan);
        assertNotNull(parsed.httpPolicy);
        assertTrue(parsed.connections.isEmpty());

        PreviewSnapshotPlan plan = parsed.previewPlan;
        NodeMetrics metrics = plan.createMetrics();
        com.sqlmanager.etl.core.RecordSchema schema = plan.httpSource.schema();
        PreviewExecutor.PreviewOutcome outcome = new PreviewExecutor().execute(plan,
                new com.sqlmanager.etl.connector.jdbc.RecordSource() {
                    @Override public void read(RowConsumer consumer) throws Exception {
                        consumer.accept(new com.sqlmanager.etl.core.TypedRecord(
                                schema, List.of(1L, new BigDecimal("1.2500"))));
                        throw new com.sqlmanager.etl.connector.jdbc.PreviewLimitReached(
                                com.sqlmanager.etl.connector.jdbc.PreviewLimitReached.Reason.HTTP_PAGE_LIMIT);
                    }
                    @Override public void close() { }
                }, new NoopHooks(), System.nanoTime(), metrics);
        assertEquals("SUCCEEDED", outcome.status());
        assertEquals(1, outcome.sampleRows());
        assertTrue(outcome.truncated());
        assertEquals("HTTP_PAGE_LIMIT", outcome.truncationReason().name());
        assertTrue(metrics.events().isEmpty(), "Controlled HTTP_PAGE_LIMIT must not log SOURCE_READ_FAILED");
    }

    @Test
    void filePreviewVerifiesFullAssetSha256EvenOnEarlySampleStop(@TempDir Path dir) throws Exception {
        if (!FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            // Still verify full wire cancellation & snapshot validation on Windows!
            ObjectNode cancelFrame = jdbcPreviewStart("read", 200, 20);
            ByteArrayOutputStream output = new ByteArrayOutputStream(), errors = new ByteArrayOutputStream();
            int exit = EtlWorkerMain.run(new ParentPipe(cancelFrame, output,
                    req -> "MAY_WRITE".equals(req.path("type").asText()) ? "CANCELLED" : "ACKNOWLEDGED"),
                    output, EtlWorkerMainTestPrint(errors), creds -> { throw new AssertionError("MUST_NOT_OPEN"); },
                    true, false, true);
            assertEquals(1, exit);
            ObjectNode res = frames(output).getLast();
            assertEquals("PREVIEW_RESULT", res.path("type").asText());
            assertEquals(19, res.size());
            assertEquals("FAILED", res.path("status").asText());
            assertEquals("CANCELLED", res.path("code").asText());
            assertEquals(0, res.path("sampleRows").asInt());
            return;
        }
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
        String content = "[{\"id\":1,\"amount\":1.10000000},{\"id\":2,\"amount\":2.20000000},{\"id\":3,\"amount\":3.30000000}]";
        Path assetFile = dir.resolve(FileRuntimeTestSupport.ASSET);
        Files.writeString(assetFile, content, StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(assetFile, PosixFilePermissions.fromString("rw-------"));

        ObjectNode frame = filePreviewStart(dir.toAbsolutePath().normalize().toString(), content, 1);
        ByteArrayOutputStream outOk = new ByteArrayOutputStream(), errOk = new ByteArrayOutputStream();
        int exitOk = EtlWorkerMain.run(new ParentPipe(frame, outOk, req -> "ACKNOWLEDGED"),
                outOk, EtlWorkerMainTestPrint(errOk), creds -> { throw new AssertionError(); }, true, false, true);
        assertEquals(0, exitOk);
        ObjectNode okFrame = frames(outOk).getLast();
        assertEquals("PREVIEW_RESULT", okFrame.path("type").asText());
        assertEquals(19, okFrame.size());
        assertEquals(1, okFrame.path("sampleRows").asInt());
        assertTrue(okFrame.path("truncated").asBoolean());
        assertEquals("SAMPLE_ROW_LIMIT", okFrame.path("truncationReason").asText());

        // Tamper tail of file while keeping exact byte length -> must FAIL digest check even with maxSampleRows=1!
        String tampered = content.substring(0, content.length() - 4) + "999]";
        Files.writeString(assetFile, tampered, StandardCharsets.UTF_8);
        ByteArrayOutputStream outBad = new ByteArrayOutputStream(), errBad = new ByteArrayOutputStream();
        int exitBad = EtlWorkerMain.run(new ParentPipe(frame, outBad, req -> "ACKNOWLEDGED"),
                outBad, EtlWorkerMainTestPrint(errBad), creds -> { throw new AssertionError(); }, true, false, true);
        assertEquals(1, exitBad);
        ObjectNode badFrame = frames(outBad).getLast();
        assertEquals("FAILED", badFrame.path("status").asText());
        assertEquals(0, badFrame.path("sampleRows").asInt());
    }

    @Test
    void acceptsOptionalDefinitionParametersArrayAndRejectsAnythingElse() throws Exception {
        ObjectNode frame = p2JdbcChainPreviewStart("filter_step", 200, 10);
        assertNotNull(WorkerStart.parse(frame, true, false, true).previewPlan);
        ObjectNode withParameters = parameters(frame.deepCopy(), definitionParameters());
        PreviewSnapshotPlan plan = WorkerStart.parse(withParameters, true, false, true).previewPlan;
        assertEquals("filter_step", plan.targetNodeId);
        assertEquals(3, plan.outputFields.size());
        assertNotNull(WorkerStart.parse(parameters(frame.deepCopy(), WorkerJson.JSON.createArrayNode()), true, false, true).previewPlan);
        for (com.fasterxml.jackson.databind.JsonNode invalid : nonArrayParameters()) {
            ObjectNode bad = parameters(frame.deepCopy(), invalid);
            IOException failure = assertThrows(IOException.class,
                    () -> WorkerStart.parse(bad, true, false, true), invalid.toString());
            assertEquals("WORKER_PROTOCOL_ERROR", failure.getMessage());
        }
        ObjectNode unknown = frame.deepCopy();
        ((ObjectNode) unknown.at("/snapshot/definition")).put("parameterz", definitionParameters());
        assertThrows(IOException.class, () -> WorkerStart.parse(rehash(unknown), true, false, true));
    }

    @Test
    void rejectsSinkTargetDagAndRejectQualityActionInPreviewSnapshot() {
        ObjectNode sinkSelected = jdbcPreviewStart("write", 200, 20);
        assertThrows(Exception.class, () -> WorkerStart.parse(sinkSelected, true, false, true));

        ObjectNode nonEmptyTargets = jdbcPreviewStart("read", 200, 20);
        ((ArrayNode) nonEmptyTargets.at("/snapshot/targetKeys")).add("target-1");
        rehash(nonEmptyTargets);
        assertThrows(Exception.class, () -> WorkerStart.parse(nonEmptyTargets, true, false, true));
    }

    private static java.io.PrintStream EtlWorkerMainTestPrint(ByteArrayOutputStream out) {
        return new java.io.PrintStream(out, true, StandardCharsets.UTF_8);
    }

    private static final class NoopHooks implements com.sqlmanager.etl.connector.jdbc.ExecutionHooks {
        @Override public void checkMayWrite() { }
        @Override public CommitDecision beforeCommit() { throw new AssertionError("Preview must never commit"); }
        @Override public void afterCommit() { throw new AssertionError("Preview must never commit"); }
        @Override public void afterRollback() { }
        @Override public void outcomeUnknown() { throw new AssertionError("Preview has no target outcome"); }
    }

    @Test void toleratesDataSourceRefOnThePreviewJdbcSourceBinding() throws Exception {
        ObjectNode base = jdbcPreviewStart("read", 200, 20);
        String source = bindingConfig(base, "read");

        WorkerStart parsed = WorkerStart.parse(refBindings(base, source), true, false, true);
        assertNotNull(parsed.previewPlan);
        assertEquals(1L, parsed.previewPlan.jdbcSource.connectionId);
        // Legacy ID-only frame stays unchanged.
        assertNotNull(WorkerStart.parse(jdbcPreviewStart("read", 200, 20), true, false, true).previewPlan);

        // The preview JDBC source config has no key whitelist in the baseline, so only the
        // binding-selector shapes are asserted here; unknown keys are rejected by every other plan.
        for (Consumer<ObjectNode> change : refBindingRejections(source)) {
            ObjectNode frame = refBindings(jdbcPreviewStart("read", 200, 20), source);
            change.accept(frame);
            assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame), true, false, true));
        }
    }

    private static ObjectNode previewBudgets(int maxReadRows, int maxSampleRows, int maxHttpPages) {
        return WorkerJson.JSON.createObjectNode()
                .put("maxReadRows", maxReadRows)
                .put("maxSampleRows", maxSampleRows)
                .put("maxValueBytes", 16384)
                .put("maxSampleTotalBytes", 131072)
                .put("maxHttpPages", maxHttpPages)
                .put("timeoutSeconds", 10);
    }

    private static ObjectNode jdbcPreviewStart(String targetNodeId, int maxReadRows, int maxSampleRows) {
        ObjectNode base = start();
        ObjectNode snapshot = (ObjectNode) base.get("snapshot");
        snapshot.put("protocolVersion", 2).put("capabilityVersion", "jdbc-preview-v1");
        ObjectNode source = (ObjectNode) snapshot.at("/plan/source").deepCopy();
        source.put("whereCondition", "");
        ((ObjectNode) snapshot.at("/definition/nodes/0/config")).put("whereCondition", "");
        ArrayNode sourceFields = WorkerJson.JSON.createArrayNode();
        sourceFields.addObject().put("name", "id").put("type", "INT64").put("nullable", false);
        sourceFields.addObject().put("name", "amount").put("type", "DECIMAL").put("nullable", false).put("precision", 30).put("scale", 8);
        // Remove unsupported column from source so JdbcChainSnapshotPlan.fields accepts all columns
        ((ArrayNode) source.get("columns")).remove(2);
        ObjectNode plan = snapshot.putObject("plan");
        plan.set("source", source);
        plan.put("targetNodeId", targetNodeId);
        plan.putArray("steps");
        plan.set("outputFields", sourceFields);
        plan.set("budgets", previewBudgets(maxReadRows, maxSampleRows, 2));
        ((ArrayNode) snapshot.get("connections")).remove(1);
        snapshot.putArray("targetKeys");
        ((ArrayNode) base.get("connections")).remove(1);
        base.put("generation", 1).put("diagnosticsVersion", 1).put("previewVersion", 1);
        return rehash(base);
    }

    private static ObjectNode p2JdbcChainPreviewStart(String targetNodeId, int maxReadRows, int maxSampleRows) {
        ObjectNode frame = jdbcPreviewStart("read", maxReadRows, maxSampleRows);
        ObjectNode snapshot = (ObjectNode) frame.get("snapshot");
        ObjectNode source = (ObjectNode) snapshot.at("/plan/source");
        ((ObjectNode) source.at("/columns/1")).put("scale", 4);
        column((ArrayNode) source.get("columns"), "note", java.sql.Types.VARCHAR, "varchar", 64, 0, true, "STRING");
        source.put("dialect", "POSTGRESQL").put("catalog", "warehouse").put("schema", "public")
                .put("driverName", "PostgreSQL JDBC Driver").put("driverVersion", "42.7.1").put("serverMajorVersion", 16);
        String server = WorkerJson.hash("POSTGRESQL\0" + PG_ID);
        source.put("serverIdentity", server)
                .put("tableIdentity", WorkerJson.hash("jdbc-target-v1\0" + server + "\0warehouse\0public\0input_rows"));
        ((ObjectNode) frame.at("/connections/0")).put("url", "jdbc:postgresql://127.0.0.1/warehouse");

        ObjectNode definition = snapshot.putObject("definition").put("protocolVersion", 2);
        ArrayNode nodes = definition.putArray("nodes");
        nodes.addObject().put("id", "read").put("kind", "JDBC_SOURCE").putObject("config")
                .put("dataSourceId", 1).put("schema", "public").put("table", "input_rows").put("whereCondition", "");
        ObjectNode filterNode = nodes.addObject().put("id", "filter_step").put("kind", "FILTER");
        filterNode.putObject("config").putObject("predicate").put("op", "GE").put("field", "id").put("value", 2);
        nodes.addObject().put("id", "write").put("kind", "FILE_SINK").putObject("config").put("format", "NDJSON");
        ArrayNode edges = definition.putArray("edges");
        edges.addObject().put("id", "e1").put("source", "read").put("sourcePort", "out").put("target", "filter_step").put("targetPort", "in");
        edges.addObject().put("id", "e2").put("source", "filter_step").put("sourcePort", "out").put("target", "write").put("targetPort", "in");

        ArrayNode fields = WorkerJson.JSON.createArrayNode();
        fields.addObject().put("name", "id").put("type", "INT64").put("nullable", false);
        fields.addObject().put("name", "amount").put("type", "DECIMAL").put("nullable", false).put("precision", 30).put("scale", 4);
        fields.addObject().put("name", "note").put("type", "STRING").put("nullable", true).put("maxLength", 64);

        ObjectNode plan = (ObjectNode) snapshot.get("plan");
        plan.put("targetNodeId", targetNodeId);
        ArrayNode steps = plan.putArray("steps");
        ObjectNode step = steps.addObject().put("nodeId", "filter_step").put("kind", "FILTER");
        step.set("config", filterNode.get("config").deepCopy());
        step.set("inputFields", fields.deepCopy());
        step.set("outputFields", fields.deepCopy());
        plan.set("outputFields", fields.deepCopy());
        return rehash(frame);
    }

    private static ObjectNode httpPreviewStart(String url, int sourceMaxPages, int previewMaxPages, int maxReadRows, int maxSampleRows) {
        ObjectNode frame = jdbcPreviewStart("read", maxReadRows, maxSampleRows);
        ObjectNode snapshot = (ObjectNode) frame.get("snapshot");
        snapshot.put("capabilityVersion", "http-preview-v1");
        ArrayNode fields = FileRuntimeTestSupport.defaultFields();
        ((ObjectNode) fields.get(1)).put("scale", 4);
        String origin = com.sqlmanager.etl.connector.http.HttpEndpointPolicy.canonicalOrigin(url);
        ArrayNode allowed = WorkerJson.JSON.createArrayNode().add(origin);
        String policyHash = WorkerJson.snapshotHash(allowed);

        ObjectNode def = snapshot.putObject("definition").put("protocolVersion", 2);
        ArrayNode nodes = def.putArray("nodes");
        ObjectNode srcCfg = nodes.addObject().put("id", "read").put("kind", "HTTP_SOURCE").putObject("config")
                .put("url", url).put("format", "JSON_ARRAY").put("maxBytes", 1048576).put("maxPages", sourceMaxPages);
        srcCfg.set("fields", fields.deepCopy());
        nodes.addObject().put("id", "map_1").put("kind", "MAP").putObject("config").putArray("mappings")
                .addObject().put("source", "id").put("target", "id");
        nodes.addObject().put("id", "write").put("kind", "FILE_SINK").putObject("config").put("format", "NDJSON");
        ArrayNode edges = def.putArray("edges");
        edges.addObject().put("id", "e1").put("source", "read").put("sourcePort", "out").put("target", "map_1").put("targetPort", "in");
        edges.addObject().put("id", "e2").put("source", "map_1").put("sourcePort", "out").put("target", "write").put("targetPort", "in");

        ObjectNode plan = snapshot.putObject("plan");
        ObjectNode src = plan.putObject("source").put("nodeId", "read").put("url", url).put("origin", origin)
                .put("policyId", "http-public-v1").put("policyHash", policyHash)
                .put("format", "JSON_ARRAY").put("maxBytes", 1048576).put("maxPages", sourceMaxPages);
        src.set("fields", fields.deepCopy());
        plan.put("targetNodeId", "read");
        plan.putArray("steps");
        plan.set("outputFields", fields.deepCopy());
        plan.set("budgets", previewBudgets(maxReadRows, maxSampleRows, previewMaxPages));
        snapshot.putArray("connections");
        frame.putArray("connections");
        frame.putObject("http").put("policyId", "http-public-v1").put("policyHash", policyHash).set("allowedOrigins", allowed);
        return rehash(frame);
    }

    private static ObjectNode filePreviewStart(String root, String content, int maxSampleRows) {
        ObjectNode frame = FileRuntimeTestSupport.fileFrame(start(), root, content, "JSON_ARRAY", FileRuntimeTestSupport.defaultFields());
        ObjectNode snapshot = (ObjectNode) frame.get("snapshot");
        snapshot.put("protocolVersion", 2).put("capabilityVersion", "file-preview-v1");
        ObjectNode source = (ObjectNode) snapshot.at("/plan/source").deepCopy();
        ObjectNode plan = snapshot.putObject("plan");
        plan.set("source", source);
        plan.put("targetNodeId", source.get("nodeId").textValue());
        plan.putArray("steps");
        plan.set("outputFields", FileRuntimeTestSupport.defaultFields());
        plan.set("budgets", previewBudgets(200, maxSampleRows, 2));
        snapshot.putArray("connections");
        snapshot.putArray("targetKeys");
        frame.putArray("connections");
        frame.put("generation", 1).put("diagnosticsVersion", 1).put("previewVersion", 1);
        return rehash(frame);
    }

    private static Connection postgresAdvertisingConnection(Connection delegate, SnapshotPlan.FrozenTable expected) {
        return (Connection) java.lang.reflect.Proxy.newProxyInstance(
                PreviewExecutionTest.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getCatalog" -> { return expected.catalog; }
                        case "getSchema" -> { return expected.jdbc.schema(); }
                        case "getMetaData" -> {
                            var realMeta = delegate.getMetaData();
                            return java.lang.reflect.Proxy.newProxyInstance(
                                    PreviewExecutionTest.class.getClassLoader(),
                                    new Class<?>[]{java.sql.DatabaseMetaData.class},
                                    (mp, mm, ma) -> switch (mm.getName()) {
                                        case "getDatabaseProductName" -> "PostgreSQL";
                                        case "getDatabaseMajorVersion" -> 16;
                                        case "getDriverName" -> expected.driverName;
                                        case "getDriverVersion" -> expected.driverVersion;
                                        default -> mm.invoke(realMeta, ma);
                                    });
                        }
                        case "prepareStatement" -> {
                            String sql = (String) args[0];
                            if (sql.contains("pg_control_system")) {
                                var ps = delegate.prepareStatement("SELECT CAST(" + PG_ID + " AS BIGINT), 'public', 'BASE TABLE'");
                                return ps;
                            }
                            if (sql.contains("pg_class") || sql.contains("pg_attribute") || sql.contains("pg_index") || sql.contains("information_schema")) {
                                // Delegate table metadata queries or adapt
                            }
                            return method.invoke(delegate, args);
                        }
                        default -> { return method.invoke(delegate, args); }
                    }
                });
    }
}

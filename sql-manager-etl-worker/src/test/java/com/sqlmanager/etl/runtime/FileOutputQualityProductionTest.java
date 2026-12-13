package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.QualityJdbcSourceTestSupport;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.TypedRecord;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.file.Path;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** Calls the actual parsed plan.source wrappers; never substitutes a separately built transform chain. */
class FileOutputQualityProductionTest {
    @TempDir Path temporary;

    static Stream<Arguments> endpoints() {
        List<Arguments> cases = new ArrayList<>();
        for (String source : List.of("FILE", "JDBC"))
            for (String format : List.of("CSV", "JSON_ARRAY", "NDJSON"))
                for (String action : List.of("WARN", "DROP")) cases.add(Arguments.of(source, format, action));
        return cases.stream();
    }

    @ParameterizedTest @MethodSource("endpoints")
    void realSourceWrappersApplyQualityAndAcceptExactEofBoundary(String kind, String format, String action) throws Exception {
        try (Fixture f = new Fixture(kind, format, action, 1, 2500, -1, 0, 2, 3)) {
            List<TypedRecord> rows = new ArrayList<>();
            try (RecordSource source = f.source()) { source.read(rows::add); }
            assertEquals("WARN".equals(action) ? List.of(-1L, 0L, 2L, 3L) : List.of(0L, 2L, 3L),
                    rows.stream().map(row -> row.get("row_id")).toList());
            f.assertMetrics(4, action.equals("WARN") ? 4 : 3, action.equals("DROP") ? 1 : 0);
        }
    }

    @ParameterizedTest @MethodSource("endpoints")
    void realSourceWrappersRejectThresholdOnlyAfterCompleteInput(String kind, String format, String action) throws Exception {
        try (Fixture f = new Fixture(kind, format, action, 1, 2499, -1, 0, 2, 3)) {
            List<TypedRecord> rows = new ArrayList<>();
            try (RecordSource source = f.source()) {
                IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> source.read(rows::add));
                assertEquals("QUALITY_THRESHOLD_EXCEEDED", failure.getMessage());
            }
            assertEquals(action.equals("WARN") ? 4 : 3, rows.size(), "A prefix must not decide the final ratio");
            f.assertMetrics(4, action.equals("WARN") ? 4 : 3, action.equals("DROP") ? 1 : 0);
        }
    }

    @ParameterizedTest @MethodSource("endpoints")
    void emptyInputWithZeroLimitsAndActualZeroValueBothPass(String kind, String format, String action) throws Exception {
        try (Fixture f = new Fixture(kind, format, action, 0, 0)) {
            try (RecordSource source = f.source()) { source.read(row -> fail("Empty input produced a row")); }
            f.assertMetrics(0, 0, 0);
        }
        try (Fixture f = new Fixture(kind, format, action, 0, 0, 0)) {
            List<TypedRecord> rows = new ArrayList<>();
            try (RecordSource source = f.source()) { source.read(rows::add); }
            assertEquals(List.of(0L), rows.stream().map(row -> row.get("row_id")).toList());
            f.assertMetrics(1, 1, 0);
        }
    }

    private final class Fixture implements AutoCloseable {
        final ObjectNode frame;
        final WorkerStart start;
        final QualityJdbcSourceTestSupport jdbc;
        final NodeMetrics nodes = new NodeMetrics();
        final FileOutputSnapshotPlan.Metrics metrics = new FileOutputSnapshotPlan.Metrics(nodes);
        final ExecutionHooks hooks = new ExecutionHooks() {
            public void checkMayWrite() { }
            public CommitDecision beforeCommit() { throw new AssertionError("Source-only fixture must not request commit"); }
            public void afterCommit() { throw new AssertionError(); }
            public void afterRollback() { throw new AssertionError(); }
            public void outcomeUnknown() { throw new AssertionError(); }
        };

        Fixture(String kind, String format, String action, long count, int ratio, long... ids) throws Exception {
            if (kind.equals("FILE")) {
                jdbc = null;
                Path root = FileRuntimeTestSupport.posixRoot(temporary);
                ArrayNode body = WorkerJson.JSON.createArrayNode();
                for (long id : ids) body.addObject().put("id", id).put("amount", new java.math.BigDecimal("1.25000000"));
                FileRuntimeTestSupport.writeAsset(root, body.toString());
                frame = FileOutputTestSupport.output(FileOutputTestSupport.startFrame(root.toString(),
                        temporary.resolve("output").toAbsolutePath().toString(), body.toString()), format);
            } else {
                jdbc = new QualityJdbcSourceTestSupport(ids);
                frame = JdbcFileOutputTestSupport.startFrame(format);
                ObjectNode source = RuntimeTestSupport.frozen(false, "read", 1, jdbc.catalog(), "PUBLIC", "input_rows", RuntimeTestSupport.PG_ID);
                RuntimeTestSupport.column(source.withArray("columns"), "id", Types.BIGINT, "BIGINT", 64, 0, false, "INT64");
                RuntimeTestSupport.column(source.withArray("columns"), "amount", Types.NUMERIC, "NUMERIC", 30, 8, false, "DECIMAL");
                source.withArray("primaryKeys").add("id");
                source.put("whereCondition", "");
                object(frame, "/snapshot/plan").set("source", source);
                for (JsonNode node : frame.at("/snapshot/definition/nodes")) {
                    if (node.path("id").asText().equals("read")) ((ObjectNode) node).putObject("config")
                            .put("dataSourceId", 1).put("schema", "PUBLIC").put("table", "input_rows").put("whereCondition", "");
                }
                object(frame, "/connections/0").put("url", "jdbc:postgresql://127.0.0.1/" + jdbc.catalog());
            }
            ArrayNode steps = (ArrayNode) frame.at("/snapshot/plan/steps");
            ObjectNode map = null;
            for (JsonNode step : steps) if (step.path("kind").asText().equals("MAP")) map = (ObjectNode) step.deepCopy();
            assertNotNull(map);
            ObjectNode config = WorkerJson.JSON.createObjectNode();
            config.putObject("predicate").put("op", "GE").put("field", "id").put("value", 0);
            config.putObject("quality").put("action", action).put("maxFailures", count).put("maxFailureRatioBps", ratio);
            ObjectNode guard = WorkerJson.JSON.createObjectNode().put("nodeId", "guard").put("kind", "ASSERT");
            guard.set("config", config.deepCopy());
            guard.set("inputFields", map.get("inputFields").deepCopy());
            guard.set("outputFields", map.get("inputFields").deepCopy());
            steps.removeAll(); steps.add(guard); steps.add(map);
            ArrayNode definitions = (ArrayNode) frame.at("/snapshot/definition/nodes");
            for (int i = definitions.size()-1; i >= 0; i--) if (definitions.get(i).path("kind").asText().equals("FILTER")) definitions.remove(i);
            definitions.addObject().put("id", "guard").put("kind", "ASSERT").set("config", config);
            ArrayNode edges = object(frame, "/snapshot/definition").putArray("edges");
            List<String> chain = List.of("read", "guard", map.path("nodeId").asText(), "write");
            for (int i = 1; i < chain.size(); i++) edges.addObject().put("id", "q"+i)
                    .put("source", chain.get(i-1)).put("sourcePort", "out").put("target", chain.get(i)).put("targetPort", "in");
            object(frame, "/snapshot").put("capabilityVersion", kind.toLowerCase() + "-"
                    + (kind.equals("JDBC") ? "file-output-" : "output-")
                    + (format.equals("CSV") ? "v5" : format.equals("JSON_ARRAY") ? "v6" : "v9") + "-quality-v1");
            HttpFileOutputTestSupport.rebind(frame);
            start = WorkerStart.parse(frame);
        }

        RecordSource source() {
            return jdbc == null ? start.fileOutputPlan.source(start.fileRoot, hooks, System.nanoTime(), metrics)
                    : start.jdbcFileOutputPlan.source(jdbc.connection(), hooks, System.nanoTime(), metrics);
        }

        void assertMetrics(long input, long output, long dropped) {
            assertEquals(input, metrics.readRows);
            assertEquals(output, metrics.outputRows);
            NodeMetrics.Snapshot guard = nodes.snapshots().stream().filter(n -> n.nodeId().equals("guard")).findFirst().orElseThrow();
            assertEquals(input, guard.input());
            assertEquals(output, guard.output());
            assertEquals(dropped, guard.dropped());
            assertEquals(0, guard.rejected());
            assertNull(guard.firstError());
        }

        public void close() throws Exception { if (jdbc != null) jdbc.close(); }
    }

    private static ObjectNode object(JsonNode node, String pointer) { return (ObjectNode) node.at(pointer); }
}

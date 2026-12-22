package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.connector.jdbc.JdbcBudgets;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.TypedRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.sql.SQLTimeoutException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static com.sqlmanager.etl.runtime.FileDagLookupJoinTestSupport.*;
import static com.sqlmanager.etl.runtime.FileDagTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class FileDagMergeTest {
    private static final ArrayNode MAIN = fields(intField("id", false));
    private static final ArrayNode RAW = fields(intField("uid", false), stringField("value", true, 32));
    private static final ArrayNode SIDE = fields(intField("id", false), stringField("label", true, 32));
    private static final ArrayNode OUTPUT = fields(intField("id", false), stringField("result", true, 32));

    @ParameterizedTest
    @ValueSource(strings = {"JOIN", "LOOKUP"})
    void mappedSortedAndDeduplicatedRightCompletesBeforeProbe(String kind) throws Exception {
        for (String side : List.of("z_side", "a_side")) {
            FileDagProgram program = parse(cleaned(kind, side));
            Rows main = new Rows(row(MAIN, 7L), row(MAIN, 3L), row(MAIN, 9L));
            Rows right = new Rows(row(RAW, 3L, "c"), row(RAW, 7L, "b"), row(RAW, 7L, "a"));
            List<TypedRecord> actual = read(program, Map.of("main", main, side, right), JdbcBudgets.defaults());
            assertEquals(List.of(row(OUTPUT, 7L, "a"), row(OUTPUT, 3L, "c"), row(OUTPUT, 9L, null)), actual);
            assertEquals(1, main.reads);
            assertEquals(1, right.reads);
            assertEquals(List.of(row(OUTPUT, 3L, null)), read(program,
                    Map.of("main", new Rows(row(MAIN, 3L)), side, new Rows()), JdbcBudgets.defaults()));
            assertEquals(List.of(), read(program,
                    Map.of("main", new Rows(), side, new Rows(row(RAW, 3L, "x"))), JdbcBudgets.defaults()));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"JOIN", "LOOKUP"})
    void sharedSourceFeedsBothPortsOnceAndOnlyV7AllowsIt(String kind) throws Exception {
        ObjectNode merge = merge("combine", kind, SIDE, SIDE, "label", "result");
        ObjectNode graph = snapshot(List.of(src("raw", SIDE)), List.of(merge), edges(
                link("raw", "combine", probe(kind)), link("raw", "combine", build(kind))));
        Rows rows = new Rows(row(SIDE, 3L, "abc"));
        var out = read(parse(graph), Map.of("raw", rows), budgets(1, 1024));
        assertEquals(1, rows.reads);
        assertEquals(1, out.size());
        assertEquals("abc", out.getFirst().get("result"));
        ObjectNode duplicate = graph.deepCopy();
        object(duplicate, "/definition/edges/0").put("targetPort", build(kind));
        assertThrows(IOException.class, () -> parse(duplicate));
        ObjectNode self = graph.deepCopy();
        object(self, "/definition/edges/1").put("source", "combine");
        assertThrows(IOException.class, () -> parse(self));
        secondSink(graph, "combine");
        asV6(graph);
        assertThrows(IOException.class, () -> parse(graph));
    }

    private static ObjectNode routeJoin() {
        ObjectNode cfg = config().put("matchMode", "FIRST_MATCH").put("defaultPort", "default");
        cfg.putArray("cases").addObject().put("port", "case_0")
                .putObject("predicate").put("op", "EQ").put("field", "label").put("value", "probe");
        ArrayNode out = SIDE.deepCopy().add(stringField("result", true, 32));
        ObjectNode join = step("joiner", "JOIN", joinConfig("INNER", "id", "id", "label", "result", null, null, null),
                SIDE, "rightFields", SIDE, out);
        ObjectNode graph = snapshot(List.of(src("raw", SIDE)), List.of(unary("route", "ROUTE", cfg, SIDE, SIDE), join),
                edges(link("raw", "route", "in"), link("route", "joiner", "left"), link("route", "joiner", "right")));
        object(graph, "/definition/edges/1").put("sourcePort", "case_0");
        object(graph, "/definition/edges/2").put("sourcePort", "default");
        return graph;
    }

    @Test void conditionalBranchesRejoinAfterLateBuildRowsWithInnerMultiplicity() throws Exception {
        ObjectNode graph = routeJoin();
        ArrayNode out = (ArrayNode) graph.at("/plan/steps/1/outputFields");
        Rows rows = new Rows(row(SIDE, 1L, "probe"), row(SIDE, 2L, "probe"), row(SIDE, 1L, "first"), row(SIDE, 1L, "last"));
        assertEquals(List.of(row(out, 1L, "probe", "first"), row(out, 1L, "probe", "last")),
                read(parse(graph), Map.of("raw", rows), JdbcBudgets.defaults()));
        assertEquals(1, rows.reads);
    }

    @Test void routeAcceptsOnlyThePublishedFirstMatchDefault() throws Exception {
        ObjectNode graph = routeJoin();
        ObjectNode config = object(node(graph.get("definition"), "route"), "/config");
        ObjectNode frozen = object(graph, "/plan/steps/0/config");
        config.remove("matchMode");
        Rows rows = new Rows(row(SIDE, 1L, "probe"), row(SIDE, 1L, "match"));
        assertEquals(1, read(parse(graph), Map.of("raw", rows), JdbcBudgets.defaults()).size());
        assertFalse(config.has("matchMode"));
        frozen.put("matchMode", "ALL_MATCH");
        assertThrows(IOException.class, () -> parse(graph));
        frozen.remove("matchMode");
        assertThrows(IOException.class, () -> parse(graph));
        frozen.put("matchMode", "FIRST_MATCH");
        config.putNull("matchMode");
        assertThrows(IOException.class, () -> parse(graph));
        config.put("matchMode", "ALL_MATCH");
        assertThrows(IOException.class, () -> parse(graph));
        config.remove("matchMode");
        frozen.put("extra", true);
        assertThrows(IOException.class, () -> parse(graph));
    }

    @Test void unionBeforeJoinBeforeLookupAndFinalSortUseDependencyOrder() throws Exception {
        ObjectNode union = unary("z_union", "UNION_ALL", config(), SIDE, SIDE);
        ObjectNode join = merge("q_join", "JOIN", MAIN, SIDE, "label", "intermediate");
        ArrayNode joined = (ArrayNode) join.get("outputFields");
        ObjectNode dedup = unary("p_one", "DEDUP", dedup(), joined, joined);
        ObjectNode lookup = merge("b_enrich", "LOOKUP", MAIN, joined, "intermediate", "result");
        ObjectNode sort = unary("a_sort", "SORT", ascending("result"), OUTPUT, OUTPUT);
        ObjectNode graph = snapshot(List.of(src("left", MAIN), src("right", SIDE)),
                List.of(union, join, dedup, lookup, sort), edges(
                link("left", "q_join", "left"), link("left", "b_enrich", "main"),
                link("right", "z_union", "in0"), link("right", "z_union", "in1"),
                link("z_union", "q_join", "right"), link("q_join", "p_one", "in"),
                link("p_one", "b_enrich", "lookup"), link("b_enrich", "a_sort", "in")));
        Rows left = new Rows(row(MAIN, 1L), row(MAIN, 2L));
        Rows right = new Rows(row(SIDE, 1L, "b"), row(SIDE, 2L, "a"));
        NodeMetrics metrics = new NodeMetrics();
        List<TypedRecord> delivered = new ArrayList<>();
        try (var records = new FileDagRecordSource(parse(graph), Map.of("left", left, "right", right),
                JdbcBudgets.defaults(), new Hooks(), System.nanoTime(), metrics)) {
            records.read(delivered::add);
        }
        assertEquals(List.of(row(OUTPUT, 2L, "a"), row(OUTPUT, 1L, "b")), delivered);
        assertEquals(1, left.reads);
        assertEquals(1, right.reads);
        assertEquals(4L, count(metrics, "z_union").output());
        assertEquals(2L, count(metrics, "q_join").input());
        assertEquals(4L, count(metrics, "q_join").output());
        assertEquals(2L, count(metrics, "b_enrich").input());
    }

    @ParameterizedTest
    @ValueSource(strings = {"JOIN", "LOOKUP"})
    void separateSinkToursCannotOverwriteAnActiveBuild(String kind) throws Exception {
        ObjectNode graph = direct(kind);
        secondSink(graph, "joiner");
        FileDagSnapshotPlan plan = FileDagSnapshotPlan.parse(graph);
        FileDagProgram first = plan.sink("write").program;
        FileDagProgram second = plan.sink("other").program;
        Rows firstMain = new Rows(row(MAIN, 1L));
        firstMain.before = () -> {
            var inner = Map.of("main", new Rows(row(MAIN, 1L)), "z_side", new Rows(row(SIDE, 1L, "inner")));
            assertEquals(List.of(row(OUTPUT, 1L, "inner")), read(second, inner, JdbcBudgets.defaults()));
        };
        var outer = Map.of("main", firstMain, "z_side", new Rows(row(SIDE, 1L, "outer")));
        assertEquals(List.of(row(OUTPUT, 1L, "outer")), read(first, outer, JdbcBudgets.defaults()));
        asV6(graph);
        assertNotNull(parse(graph));
        ObjectNode old = mapped(kind);
        secondSink(old, "joiner");
        asV6(old);
        assertThrows(IOException.class, () -> parse(old));
    }

    @Test void publishedV7SinkDefaultsMatchSparseDraftWithoutMutatingIt() throws Exception {
        ObjectNode graph = mapped("JOIN");
        secondSink(graph, "joiner");
        for (int i = 0; i < 2; i++) {
            ObjectNode sink = object(graph, "/plan/sinks/" + i);
            ObjectNode budget = object(sink, "/budgets").put("batchSize", 2).put("writeMode", "INSERT")
                    .put("maxRows", 10_000).put("timeoutSeconds", 300).put("maxValueBytes", 65_536);
            node(graph.get("definition"), sink.get("nodeId").asText()).set("config", budget.deepCopy());
        }
        assertEquals(2, FileDagSnapshotPlan.parse(graph).sinks.size());
        // The compiler freezes the validated budgets but preserves the sparse user definition.
        for (String id : List.of("other", "write")) {
            object(node(graph.get("definition"), id), "/config")
                    .remove(List.of("writeMode", "maxRows", "timeoutSeconds", "maxValueBytes"));
        }
        ObjectNode wire = WorkerJson.parse(WorkerJson.JSON.writeValueAsBytes(graph));
        ObjectNode original = wire.deepCopy();
        FileDagSnapshotPlan parsed = FileDagSnapshotPlan.parse(wire);
        assertEquals(2, parsed.sinks.size());
        for (var sink : parsed.sinks.values()) {
            assertEquals(2, sink.records.budgets().batchSize());
            assertEquals(10_000, sink.records.budgets().maxRows());
            assertEquals(300, sink.records.budgets().timeoutSeconds());
            assertEquals(65_536, sink.records.budgets().maxValueBytes());
        }
        assertEquals(original, wire);
    }

    @Test void sinkDefaultsPreserveExplicitValuesAndExactBindings() throws Exception {
        ObjectNode graph = direct("JOIN");
        ObjectNode draft = object(node(graph.get("definition"), "write"), "/config");
        ObjectNode budget = object(graph, "/plan/sinks/0/budgets");
        budget.put("batchSize", 200).put("maxRows", 10_000).put("timeoutSeconds", 300)
                .put("maxValueBytes", 65_536).put("writeMode", "INSERT");
        List<String> defaults = List.of("batchSize", "writeMode", "maxRows", "timeoutSeconds", "maxValueBytes");
        draft.remove(defaults);
        assertEquals(200, FileDagSnapshotPlan.parse(graph).sink("write").records.budgets().batchSize());
        for (String key : defaults) {
            draft.putNull(key);
            assertThrows(IOException.class, () -> parse(graph), key);
            draft.remove(key);
            var value = budget.remove(key);
            assertThrows(IOException.class, () -> parse(graph), key);
            budget.set(key, value);
        }
        draft.put("maxRows", 12);
        assertThrows(IOException.class, () -> parse(graph));
        budget.put("maxRows", 12);
        assertEquals(12, FileDagSnapshotPlan.parse(graph).sink("write").records.budgets().maxRows());
        ObjectNode invalid = budget.deepCopy().put("writeMode", "UPSERT");
        for (ObjectNode bad : List.of(invalid, budget.deepCopy().put("batchSize", 1),
                budget.deepCopy().put("extra", true), budget.deepCopy().put("table", "replaced"),
                budget.deepCopy().put("dataSourceId", 99), budget.deepCopy().put("dataSourceRef", "other"))) {
            ObjectNode copy = graph.deepCopy();
            object(copy, "/plan/sinks/0").set("budgets", bad);
            assertThrows(IOException.class, () -> parse(copy));
        }
        budget.remove("dataSourceId");
        budget.put("dataSourceRef", "report");
        assertThrows(IOException.class, () -> parse(graph));
        draft.remove("dataSourceId");
        draft.put("dataSourceRef", "report");
        assertNotNull(parse(graph));
        budget.put("dataSourceRef", "another");
        assertThrows(IOException.class, () -> parse(graph));
    }

    @Test void sparseSinkConfigStaysInvalidOnV6() throws Exception {
        ObjectNode graph = direct("JOIN");
        secondSink(graph, "joiner");
        asV6(graph);
        assertNotNull(parse(graph));
        object(node(graph.get("definition"), "write"), "/config").remove("writeMode");
        assertThrows(IOException.class, () -> parse(graph));
    }

    @Test void duplicateJdbcTargetsAreRejectedByPhysicalIdentityOnlyOnV7() throws Exception {
        ObjectNode graph = direct("JOIN");
        secondSink(graph, "joiner");
        assertNotNull(parse(graph));
        ObjectNode write = object(graph, "/plan/sinks/1");
        ObjectNode other = write.deepCopy().put("nodeId", "other");
        ((ArrayNode) graph.at("/plan/sinks")).set(0, other);
        graph.withArray("targetKeys").set(0, other.get("tableIdentity"));
        node(graph.get("definition"), "other").set("config", other.get("budgets").deepCopy());
        assertThrows(IOException.class, () -> parse(graph));
        asV6(graph);
        assertNotNull(parse(graph));
    }

    @Test void disjointToursCheckSourceAgainstEveryTargetButAllowSameNameInAnotherDatabase() throws Exception {
        ObjectNode graph = direct("JOIN");
        secondSink(graph, "joiner");
        ObjectNode def = object(graph, "/definition");
        object(def, "/edges/3").put("source", "read_db");
        ObjectNode write = object(graph, "/plan/sinks/1");
        ObjectNode read = RuntimeTestSupport.frozen(false, "read_db", 1, "archive", "public",
                write.get("table").asText(), "archive-server").put("kind", "JDBC_SOURCE").put("whereCondition", "id >= 1");
        read.set("columns", write.get("columns").deepCopy());
        read.set("primaryKeys", write.get("primaryKeys").deepCopy());
        ((ArrayNode) graph.at("/plan/sources")).insert(1, read);
        graph.withArray("connections").insert(0, config().put("id", 1).put("credentialRef", "datasource:1")
                .put("configurationHash", read.get("configurationHash").asText()));
        ObjectNode readConfig = def.withArray("nodes").addObject().put("id", "read_db").put("kind", "JDBC_SOURCE")
                .putObject("config").put("dataSourceId", 1).put("schema", read.get("schema").asText())
                .put("table", read.get("table").asText()).put("whereCondition", "id >= 1");
        FileDagSnapshotPlan plan = FileDagSnapshotPlan.parse(graph);
        assertNotNull(plan.sink("other").dagSources.get("read_db").jdbcPredicate);
        assertFalse(plan.sink("write").dagSources.containsKey("read_db"));
        ObjectNode invalid = graph.deepCopy();
        object(invalid, "/plan/sources/1").put("whereCondition", "missing >= 1");
        assertThrows(IOException.class, () -> parse(invalid));
        // Another connection can still refer to the same physical table.
        for (String name : List.of("catalog", "schema", "serverIdentity", "tableIdentity")) read.set(name, write.get(name));
        readConfig.put("schema", read.get("schema").asText());
        assertThrows(IOException.class, () -> parse(graph));
    }

    @Test void deferredProbeBytesAndObjectCountAreBounded() throws Exception {
        FileDagProgram program = parse(cleaned("JOIN", "z_side"));
        TypedRecord one = row(MAIN, 1L);
        assertEquals(2, read(program, Map.of("main", new Rows(one, one), "z_side", new Rows()), budgets(3, 16)).size());
        var bytes = assertThrows(RecordSource.LimitExceeded.class, () -> read(program,
                Map.of("main", new Rows(one, one, one), "z_side", new Rows()), budgets(3, 16)));
        assertEquals(FailureCode.BATCH_LIMIT_EXCEEDED, bytes.code());
        var many = new Rows(Collections.nCopies(65_537, one));
        var items = assertThrows(RecordSource.LimitExceeded.class, () -> read(program,
                Map.of("main", many, "z_side", new Rows()), budgets(100_000, JdbcBudgets.DEFAULT_BATCH_BYTES)));
        assertEquals(FailureCode.BATCH_LIMIT_EXCEEDED, items.code());
        assertEquals(1, many.closes);
        assertEquals(3, read(parse(direct("JOIN")), Map.of("main", new Rows(one, one, one), "z_side", new Rows()),
                budgets(3, 8)).size(), "exclusive source must still stream");
    }

    @Test void twoWaitingMergesShareOneRowBudget() throws Exception {
        ObjectNode join = merge("first", "JOIN", SIDE, SIDE, "label", "result");
        ObjectNode lookup = merge("second", "LOOKUP", SIDE, SIDE, "label", "result");
        ArrayNode out = (ArrayNode) join.get("outputFields");
        ObjectNode graph = snapshot(List.of(src("raw", SIDE)), List.of(join, lookup, unary("union", "UNION_ALL", config(), out, out)),
                edges(link("raw", "first", "left"), link("raw", "first", "right"),
                        link("raw", "second", "main"), link("raw", "second", "lookup"),
                        link("first", "union", "in0"), link("second", "union", "in1")));
        FileDagProgram program = parse(graph);
        TypedRecord one = row(SIDE, 1L, "x");
        assertEquals(2, read(program, Map.of("raw", new Rows(one)), budgets(2, 1024)).size());
        Rows over = new Rows(one);
        over.after = () -> fail("must fail on the second waiting probe, not on the union output");
        var limit = assertThrows(RecordSource.LimitExceeded.class,
                () -> read(program, Map.of("raw", over), budgets(1, 1024)));
        assertEquals(FailureCode.ROW_LIMIT_EXCEEDED, limit.code());
        assertEquals(1, over.closes);
    }

    @Test void cancellationBeforeProbeAndTimeoutCloseAllInputsWithoutDelivery() throws Exception {
        FileDagProgram program = parse(cleaned("LOOKUP", "z_side"));
        Rows main = new Rows(row(MAIN, 1L));
        Rows right = new Rows(row(RAW, 1L, "x"));
        Hooks hooks = new Hooks();
        right.after = () -> hooks.cancel = true;
        try (var records = new FileDagRecordSource(program, Map.of("main", main, "z_side", right),
                JdbcBudgets.defaults(), hooks, System.nanoTime())) {
            var failure = assertThrows(ExecutionHooks.Halt.class, () -> records.read(r -> fail("cancelled delivery")));
            assertEquals(FailureCode.CANCELLED, failure.code());
        }
        assertEquals(1, main.closes);
        assertEquals(1, right.closes);
        Rows fresh = new Rows(row(MAIN, 1L));
        Rows empty = new Rows();
        var timed = new FileDagRecordSource(program, Map.of("main", fresh, "z_side", empty), budgets(3, 1024),
                new Hooks(), System.nanoTime() - 11_000_000_000L);
        assertThrows(SQLTimeoutException.class, () -> timed.read(r -> fail("late delivery")));
        assertThrows(IOException.class, timed::close);
        assertEquals(1, fresh.closes);
        assertEquals(1, empty.closes);
        assertEquals(List.of(row(OUTPUT, 1L, null)), read(program,
                Map.of("main", new Rows(row(MAIN, 1L)), "z_side", new Rows()), JdbcBudgets.defaults()));
    }

    private static NodeMetrics.Snapshot count(NodeMetrics metrics, String id) {
        return metrics.snapshots().stream().filter(m -> id.equals(m.nodeId())).findFirst().orElseThrow();
    }

    private static ObjectNode direct(String kind) {
        return snapshot(List.of(src("main", MAIN), src("z_side", SIDE)),
                List.of(merge("joiner", kind, MAIN, SIDE, "label", "result")), edges(
                link("main", "joiner", probe(kind)), link("z_side", "joiner", build(kind))));
    }

    private static ObjectNode mapped(String kind) {
        ObjectNode map = config();
        map.putArray("mappings").addObject().put("source", "uid").put("target", "id");
        map.withArray("mappings").addObject().put("source", "value").put("target", "label");
        return snapshot(List.of(src("main", MAIN), src("z_side", RAW)),
                List.of(unary("z_map", "MAP", map, RAW, SIDE), merge("joiner", kind, MAIN, SIDE, "label", "result")),
                edges(link("main", "joiner", probe(kind)), link("z_side", "z_map", "in"),
                        link("z_map", "joiner", build(kind))));
    }

    private static ObjectNode cleaned(String kind, String side) {
        ObjectNode map = config();
        map.putArray("mappings").addObject().put("source", "uid").put("target", "id");
        map.withArray("mappings").addObject().put("source", "value").put("target", "label");
        List<Source> sources = new ArrayList<>(List.of(src("main", MAIN), src(side, RAW)));
        sources.sort(java.util.Comparator.comparing(Source::id));
        return snapshot(sources, List.of(unary("z_map", "MAP", map, RAW, SIDE),
                unary("y_sort", "SORT", ascending("label"), SIDE, SIDE), unary("x_one", "DEDUP", dedup(), SIDE, SIDE),
                merge("joiner", kind, MAIN, SIDE, "label", "result")), edges(
                link("main", "joiner", probe(kind)), link(side, "z_map", "in"), link("z_map", "y_sort", "in"),
                link("y_sort", "x_one", "in"), link("x_one", "joiner", build(kind))));
    }

    private static ObjectNode merge(String id, String kind, ArrayNode main, ArrayNode state, String field, String alias) {
        ObjectNode cfg = "JOIN".equals(kind) ? joinConfig("LEFT", "id", "id", field, alias, null, null, null)
                : lookupConfig("id", "id", field, alias, "NULL", null, null);
        return step(id, kind, cfg, main, build(kind) + "Fields", state, main.deepCopy().add(stringField(alias, true, 32)));
    }

    private static String probe(String kind) { return "JOIN".equals(kind) ? "left" : "main"; }
    private static String build(String kind) { return "JOIN".equals(kind) ? "right" : "lookup"; }
    private static ObjectNode config() { return WorkerJson.JSON.createObjectNode(); }
    private static Source src(String id, ArrayNode fields) { return new Source(id, "/fixture/" + id, fields); }
    private static ObjectNode dedup() {
        ObjectNode config = config().put("keep", "FIRST");
        config.putArray("keys").add("id");
        return config;
    }
    private static ObjectNode ascending(String field) {
        ObjectNode config = config();
        config.putArray("keys").addObject().put("field", field).put("direction", "ASC").put("nulls", "LAST");
        return config;
    }
    private static ObjectNode unary(String id, String kind, ObjectNode config, ArrayNode in, ArrayNode out) {
        ObjectNode step = config().put("nodeId", id).put("kind", kind);
        step.set("config", config);
        step.set("inputFields", in);
        step.set("outputFields", out);
        return step;
    }

    private static String[] link(String from, String to, String port) {
        return new String[]{from + "_" + to + "_" + port, from, to, port};
    }
    private static ObjectNode snapshot(List<Source> sources, List<ObjectNode> steps, List<String[]> links) {
        var operators = steps.stream().map(s -> operator(s.get("nodeId").asText(), s.get("kind").asText(),
                (ObjectNode) s.get("config"))).toList();
        links.add(link(steps.getLast().get("nodeId").asText(), "write", "in"));
        ObjectNode snapshot = object(frame("file-dag-v7", sources, operators, links, steps,
                (ArrayNode) steps.getLast().get("outputFields")), "/snapshot");
        ObjectNode plan = object(snapshot, "/plan");
        ObjectNode sink = (ObjectNode) plan.remove("sink");
        sink.put("kind", "JDBC_SINK");
        for (String key : List.of("outputFields", "mappings", "budgets")) sink.set(key, plan.remove(key));
        plan.putArray("sinks").add(sink);
        return snapshot;
    }
    private static void secondSink(ObjectNode graph, String from) {
        ObjectNode definition = object(graph, "/definition");
        ObjectNode other = node(definition, "write").deepCopy().put("id", "other");
        object(other, "/config").put("table", "other_table");
        definition.withArray("nodes").add(other);
        edge(definition.withArray("edges"), "extra", from, "other", "in");
        ObjectNode sink = object(graph, "/plan/sinks/0").deepCopy().put("nodeId", "other")
                .put("table", "other_table").put("tableIdentity", WorkerJson.hash("other"));
        object(sink, "/budgets").put("table", "other_table");
        ((ArrayNode) graph.at("/plan/sinks")).insert(0, sink);
        graph.withArray("targetKeys").insert(0, sink.get("tableIdentity"));
    }
    private static void asV6(ObjectNode graph) {
        graph.put("capabilityVersion", "file-dag-v6");
        graph.at("/plan/sinks").forEach(s -> ((ObjectNode) s).remove("kind"));
    }
    private static FileDagProgram parse(ObjectNode graph) throws IOException {
        return FileDagSnapshotPlan.parse(graph).sink("write").program;
    }
    private static JdbcBudgets budgets(long maxRows, long bytes) {
        return new JdbcBudgets(1, maxRows, 10, 1024, bytes, 1);
    }
    private static List<TypedRecord> read(FileDagProgram program, Map<String, Rows> inputs, JdbcBudgets budgets)
            throws Exception {
        List<TypedRecord> delivered = new ArrayList<>();
        try (var records = new FileDagRecordSource(program, Map.copyOf(inputs), budgets, new Hooks(), System.nanoTime())) {
            records.read(delivered::add);
        }
        return delivered;
    }
    @FunctionalInterface private interface Action { void run() throws Exception; }
    private static final class Rows implements RecordSource {
        int reads, closes;
        Action before = () -> {}, after = () -> {};
        final List<TypedRecord> rows;
        Rows(TypedRecord... rows) { this(List.of(rows)); }
        Rows(List<TypedRecord> rows) { this.rows = rows; }
        @Override public void read(RowConsumer consumer) throws Exception {
            reads++;
            before.run();
            for (TypedRecord row : rows) consumer.accept(row);
            after.run();
        }
        @Override public void close() { closes++; }
    }
    private static final class Hooks implements ExecutionHooks {
        boolean cancel;
        @Override public void checkMayWrite() throws Halt { if (cancel) throw new Halt(FailureCode.CANCELLED); }
        @Override public CommitDecision beforeCommit() { throw new AssertionError(); }
        @Override public void afterCommit() { throw new AssertionError(); }
        @Override public void afterRollback() { throw new AssertionError(); }
        @Override public void outcomeUnknown() { throw new AssertionError(); }
    }
}

package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * EXP-14B B2/B3/B4/B5: the persisted edge set, its identity checks and the read-only query shape.
 *
 * <p>The pure closure tests fix the up/down semantics and pagination without a database. The H2
 * tests then publish through the real store, so the edge rows and the frozen version are written by
 * the same transaction; a version that never recorded edges, a tampered hash and a plan that cannot
 * be resolved are all asserted as explicit states, never as an empty graph that reads as
 * "no lineage".</p>
 */
class EtlLineageStoreTest {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .setNodeFactory(JsonNodeFactory.withExactBigDecimals(true));
    private static final String TARGET = repeat('a');
    private static final String KEY = repeat('b');

    private JdbcTemplate jdbc;
    private EtlFlowStore store;

    @BeforeEach
    void setUp() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:etl-lineage-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(dataSource);
        jdbc = new JdbcTemplate(dataSource);
        store = new EtlFlowStore(jdbc, new DataSourceTransactionManager(dataSource), JSON);
    }

    // ------------------------------------------------------------------ B2 persistence

    @Test
    void publishWritesTheVersionEdgeSetInTheSameTransactionAsTheVersion() {
        String flow = createFlow();
        Map<String, Object> version = publish(flow);

        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT version_id,snapshot_hash,run_id,execution_generation,edge_kind,collection_state,policy_version"
                        + " FROM t_etl_lineage_edge WHERE version_id=? ORDER BY from_node,from_field,to_node,to_field",
                version.get("id"));
        assertEquals(4, rows.size());
        for (Map<String, Object> row : rows) {
            assertEquals(version.get("id"), row.get("version_id"));
            assertEquals(version.get("snapshotHash"), row.get("snapshot_hash"));
            assertNull(row.get("run_id"));
            assertNull(row.get("execution_generation"));
            assertEquals("STATIC_DERIVED", row.get("collection_state"));
            assertEquals(EtlLineage.POLICY_VERSION, row.get("policy_version"));
            assertFalse("NONE".equals(row.get("edge_kind")));
        }
        // Version-scoped: a thousand runs reuse the same rows instead of copying them.
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM t_etl_lineage_edge WHERE run_id IS NOT NULL", Integer.class));

        Map<String, Object> body = store.flowLineage(flow, null, EtlLineageStore.Query.parse("", "down", 1, 50));
        assertEquals("STATIC_DERIVED", body.get("state"));
        assertNull(body.get("reason"));
        assertEquals(EtlLineage.POLICY_VERSION, body.get("policyVersion"));
        assertEquals(4, body.get("edgeCount"));
        assertEquals(4, body.get("total"));
        assertEquals(4, ((List<?>) body.get("records")).size());
        assertEquals(version.get("snapshotHash"), body.get("snapshotHash"));
    }

    @Test
    void sameRevisionReplayAddsNoLineageRow() {
        String flow = createFlow();
        Map<String, Object> first = publish(flow);
        int before = count("t_etl_lineage_edge");

        Map<String, Object> replay = store.publish(7L, flow, 1L, "publish-v1", snapshot -> {
            throw new AssertionError("replay must not rebuild the snapshot");
        });

        assertEquals(first.get("id"), replay.get("id"));
        assertEquals(before, count("t_etl_lineage_edge"));
        assertEquals(4, before);
    }

    @Test
    void unresolvablePlanStoresOneMarkerAndReadsAsPlanUnresolvable() {
        String flow = createFlow();
        Map<String, Object> version = store.publish(7L, flow, 1L, "publish-v1",
                definition -> unresolvableSnapshot());

        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT edge_kind,collection_state,from_field,to_field FROM t_etl_lineage_edge WHERE version_id=?",
                version.get("id"));
        assertEquals(1, rows.size());
        assertEquals("NONE", rows.get(0).get("edge_kind"));
        assertEquals("UNAVAILABLE", rows.get(0).get("collection_state"));
        assertEquals("*", rows.get(0).get("from_field"));

        Map<String, Object> body = store.flowLineage(flow, null, EtlLineageStore.Query.parse("", "down", 1, 50));
        assertEquals("UNAVAILABLE", body.get("state"));
        assertEquals("PLAN_UNRESOLVABLE", body.get("reason"));
        assertEquals(0, body.get("edgeCount"));
        assertEquals(0, body.get("total"));
        assertTrue(((List<?>) body.get("records")).isEmpty());
    }

    @Test
    void versionWithoutRecordedEdgesIsNotRecordedAndNotAnEmptyGraph() {
        String flow = createFlow();
        // A version published before EXP-14B: a valid snapshot row and hash, but no edge rows.
        ObjectNode snapshot = snapshot();
        String encoded = snapshot.toString();
        String versionId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO t_etl_flow_version (id,flow_id,version_no,draft_revision,protocol_version,snapshot_json,snapshot_hash,create_by,create_time) VALUES(?,?,?,?,?,?,?,?,?)",
                versionId, flow, 1L, 1L, 1, encoded, EtlJdbcCompiler.hash(encoded), 7L,
                new java.sql.Timestamp(System.currentTimeMillis()));

        Map<String, Object> body = store.flowLineage(flow, versionId, EtlLineageStore.Query.parse("", "down", 1, 50));
        assertEquals("UNAVAILABLE", body.get("state"));
        assertEquals("NOT_RECORDED", body.get("reason"));
        assertEquals(0, body.get("edgeCount"));
        assertEquals(0, body.get("total"));
        assertNotNull(body.get("records"));
        assertTrue(((List<?>) body.get("records")).isEmpty());
    }

    @Test
    void tamperedEdgeHashIsRejectedAsUnavailableInsteadOfBeingFilteredAway() {
        String flow = createFlow();
        Map<String, Object> version = publish(flow);
        jdbc.update("UPDATE t_etl_lineage_edge SET snapshot_hash=? WHERE version_id=? AND edge_kind<>'NONE'",
                repeat('c'), version.get("id"));

        EtlFlowException failure = assertThrows(EtlFlowException.class,
                () -> store.flowLineage(flow, null, EtlLineageStore.Query.parse("", "down", 1, 50)));
        assertEquals("ETL_LINEAGE_UNAVAILABLE", failure.getCode());
        assertEquals(503, failure.getStatus());
    }

    // ------------------------------------------------------------------ B3/B4 run binding and closure

    @Test
    void runLineageBindsTheRunVersionAndNeverClaimsCommitEvidence() {
        String flow = createFlow();
        Map<String, Object> version = publish(flow);
        Map<String, Object> run = store.createRun(7L, flow, (String) version.get("id"), "run-v1", () -> { });

        Map<String, Object> body = store.runLineage((String) run.get("id"),
                EtlLineageStore.Query.parse("", "down", 1, 50));

        assertEquals(version.get("id"), body.get("versionId"));
        assertEquals(run.get("id"), body.get("runId"));
        assertEquals(run.get("executionGeneration"), body.get("executionGeneration"));
        assertEquals("QUEUED", body.get("runStatus"));
        assertEquals(Boolean.FALSE, body.get("committed"));
        assertEquals(4, body.get("total"));

        // A terminal failure is reported as its own status and still never as committed.
        jdbc.update("UPDATE t_etl_run SET status='FAILED' WHERE id=?", run.get("id"));
        Map<String, Object> failed = store.runLineage((String) run.get("id"),
                EtlLineageStore.Query.parse("", "down", 1, 50));
        assertEquals("FAILED", failed.get("runStatus"));
        assertEquals(Boolean.FALSE, failed.get("committed"));
    }

    @Test
    void lineageReadChangesNoRunRowAndNoRunState() {
        String flow = createFlow();
        Map<String, Object> version = publish(flow);
        Map<String, Object> run = store.createRun(7L, flow, (String) version.get("id"), "run-v1", () -> { });
        Map<String, Object> before = jdbc.queryForMap(
                "SELECT status,execution_generation,update_time FROM t_etl_run WHERE id=?", run.get("id"));
        int steps = count("t_etl_step_run");
        int edges = count("t_etl_lineage_edge");

        store.runLineage((String) run.get("id"), EtlLineageStore.Query.parse("amount", "up", 1, 1));
        store.flowLineage(flow, null, EtlLineageStore.Query.parse("id", "down", 1, 1));

        assertEquals(before, jdbc.queryForMap(
                "SELECT status,execution_generation,update_time FROM t_etl_run WHERE id=?", run.get("id")));
        assertEquals(steps, count("t_etl_step_run"));
        assertEquals(edges, count("t_etl_lineage_edge"));
    }

    @Test
    void closureAndPaginationAreExactOnPersistedEdges() {
        String flow = createFlow();
        publish(flow);

        Map<String, Object> down = store.flowLineage(flow, null,
                EtlLineageStore.Query.parse("amount", "down", 1, 50));
        // Downstream of source.amount: the MAP rename, then the identity sink edge.
        assertEquals(2, down.get("total"));
        assertEquals(2, ((List<?>) down.get("records")).size());

        Map<String, Object> up = store.flowLineage(flow, null,
                EtlLineageStore.Query.parse("total", "up", 1, 1));
        assertEquals(2, up.get("total"));
        assertEquals(1, ((List<?>) up.get("records")).size());
        assertEquals(Boolean.TRUE, up.get("truncated"));

        Map<String, Object> unknown = store.flowLineage(flow, null,
                EtlLineageStore.Query.parse("no_such_field", "down", 1, 50));
        assertEquals(0, unknown.get("total"));
        assertNotNull(unknown.get("records"));
        assertTrue(((List<?>) unknown.get("records")).isEmpty());
    }

    @Test
    void missingVersionAndInvalidQueriesAreSafeErrors() {
        String flow = createFlow();
        publish(flow);
        assertThrows(EtlFlowException.class, () -> store.flowLineage(flow, UUID.randomUUID().toString(),
                EtlLineageStore.Query.parse("", "down", 1, 50)));

        EtlFlowException direction = assertThrows(EtlFlowException.class,
                () -> EtlLineageStore.Query.parse("id", "sideways", 1, 50));
        assertEquals("ETL_LINEAGE_INVALID_QUERY", direction.getCode());
        assertEquals(400, direction.getStatus());

        EtlFlowException longField = assertThrows(EtlFlowException.class,
                () -> EtlLineageStore.Query.parse(longText(129), "down", 1, 50));
        assertEquals("ETL_LINEAGE_INVALID_QUERY", longField.getCode());

        EtlFlowException pagination = assertThrows(EtlFlowException.class,
                () -> EtlLineageStore.Query.parse("", "down", 0, 50));
        assertEquals("ETL_INVALID_PAGINATION", pagination.getCode());
    }

    // ------------------------------------------------------------------ pure closure

    @Test
    void downClosureFollowsEveryHopAndUpClosureWalksBack() {
        List<EtlLineage.Edge> edges = Arrays.asList(
                edge("source", "amount", "map", "amount", EtlLineage.PASSTHROUGH),
                edge("map", "amount", "map", "total", EtlLineage.MAP),
                edge("map", "total", "sink", "total", EtlLineage.PASSTHROUGH));

        List<EtlLineage.Edge> down = EtlLineageStore.closure(edges, "amount", "down");
        assertEquals(3, down.size());
        List<EtlLineage.Edge> up = EtlLineageStore.closure(edges, "total", "up");
        assertEquals(3, up.size());
        assertTrue(EtlLineageStore.closure(edges, "missing", "down").isEmpty());
    }

    @Test
    void pageKeepsTheExactUnpagedTotalAndEmptyRecordsAreAnArray() {
        List<EtlLineage.Edge> edges = Arrays.asList(
                edge("a", "f", "b", "f", EtlLineage.MAP),
                edge("b", "f", "c", "g", EtlLineage.MAP),
                edge("c", "g", "d", "h", EtlLineage.MAP));

        EtlLineageStore.Page second = EtlLineageStore.page(edges,
                EtlLineageStore.Query.parse("f", "down", 2, 1));
        assertEquals(3, second.total);
        assertEquals(1, second.records.size());
        assertTrue(second.truncated);

        EtlLineageStore.Page beyond = EtlLineageStore.page(edges,
                EtlLineageStore.Query.parse("", "down", 9, 50));
        assertEquals(3, beyond.total);
        assertTrue(beyond.records.isEmpty());

        EtlLineageStore.Query query = EtlLineageStore.Query.parse("", "down", 1, 2);
        EtlLineageStore.Page first = EtlLineageStore.page(edges, query);
        Map<String, Object> body = EtlLineageStore.response("flow", "version", 1, KEY,
                EtlLineage.STATIC_DERIVED, null, edges.size(), query, first);
        assertEquals(3, body.get("edgeCount"));
        assertEquals(3, body.get("total"));
        assertEquals(Boolean.TRUE, body.get("truncated"));
        assertNotNull(body.get("records"));
        assertEquals(2, ((List<?>) body.get("records")).size());
        assertNull(body.get("field"));
    }

    // ------------------------------------------------------------------ fixtures

    private static EtlLineage.Edge edge(String fromNode, String fromField, String toNode, String toField, String kind) {
        return new EtlLineage.Edge(fromNode, fromField, toNode, toField, kind);
    }

    private String createFlow() {
        return (String) store.create(7L, "create-" + UUID.randomUUID(), "Flow", "", definition()).get("id");
    }

    private Map<String, Object> publish(String flow) {
        return store.publish(7L, flow, 1L, "publish-v1", definition -> snapshot());
    }

    private static ObjectNode definition() {
        ObjectNode definition = JsonNodeFactory.instance.objectNode().put("protocolVersion", 1);
        ArrayNode nodes = definition.putArray("nodes");
        nodes.addObject().put("id", "source").put("kind", "JDBC_SOURCE")
                .putObject("config").put("dataSourceId", 1L).put("schema", "public").put("table", "orders");
        nodes.addObject().put("id", "map").put("kind", "MAP")
                .putObject("config").putArray("mappings")
                .addObject().put("source", "id").put("target", "id");
        nodes.addObject().put("id", "sink").put("kind", "JDBC_SINK")
                .putObject("config").put("dataSourceId", 2L).put("schema", "public").put("table", "orders_copy");
        ArrayNode edges = definition.putArray("edges");
        edges.addObject().put("id", "e0").put("source", "source").put("target", "map").put("targetPort", "in");
        edges.addObject().put("id", "e1").put("source", "map").put("target", "sink").put("targetPort", "in");
        return definition;
    }

    private static ObjectNode snapshot() {
        ArrayNode sourceFields = fields(field("id", "INT64"), decimal("amount", 10, 2));
        ObjectNode config = JsonNodeFactory.instance.objectNode();
        config.set("mappings", array(mapping("id", "id"), mapping("amount", "total")));
        ObjectNode step = JsonNodeFactory.instance.objectNode();
        step.put("nodeId", "map").put("kind", "MAP");
        step.set("config", config);
        step.set("inputFields", sourceFields.deepCopy());
        step.set("outputFields", fields(field("id", "INT64"), decimal("total", 10, 2)).deepCopy());

        ObjectNode plan = JsonNodeFactory.instance.objectNode();
        plan.set("source", table("source", sourceFields));
        plan.set("steps", array(step));
        plan.putObject("budgets");
        plan.set("sink", table("sink", fields(field("id", "INT64"), decimal("total", 10, 2))));
        plan.set("mappings", array(mapping("id", "id"), mapping("total", "total")));

        ObjectNode snapshot = JsonNodeFactory.instance.objectNode().put("protocolVersion", 1);
        snapshot.set("definition", definition());
        snapshot.set("plan", plan);
        snapshot.putArray("connections").addObject().put("id", 2L).put("configurationHash", KEY)
                .put("credentialRef", "datasource:2");
        snapshot.putArray("targetKeys").add(TARGET);
        return snapshot;
    }

    private static ObjectNode unresolvableSnapshot() {
        ObjectNode snapshot = snapshot();
        ObjectNode config = JsonNodeFactory.instance.objectNode();
        config.set("mappings", array(mapping("id", "id"), mapping("id", "unknown_target")));
        ((ObjectNode) snapshot.at("/plan/steps/0")).set("config", config);
        return snapshot;
    }

    private static ObjectNode table(String nodeId, ArrayNode columns) {
        ObjectNode table = JsonNodeFactory.instance.objectNode().put("nodeId", nodeId).put("dialect", "POSTGRESQL");
        table.set("columns", columns.deepCopy());
        return table;
    }

    private static ObjectNode field(String name, String type) {
        return JsonNodeFactory.instance.objectNode().put("name", name).put("type", type);
    }

    private static ObjectNode decimal(String name, int precision, int scale) {
        return JsonNodeFactory.instance.objectNode().put("name", name).put("type", "DECIMAL")
                .put("precision", precision).put("scale", scale);
    }

    private static ObjectNode mapping(String source, String target) {
        return JsonNodeFactory.instance.objectNode().put("source", source).put("target", target);
    }

    private static ArrayNode fields(JsonNode... items) {
        ArrayNode array = JsonNodeFactory.instance.arrayNode();
        for (JsonNode item : items) { array.add(item); }
        return array;
    }

    private static ArrayNode array(JsonNode... items) {
        return fields(items);
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    private static String repeat(char value) {
        char[] text = new char[64];
        Arrays.fill(text, value);
        return new String(text);
    }

    private static String longText(int length) {
        char[] text = new char[length];
        Arrays.fill(text, 'x');
        return new String(text);
    }
}

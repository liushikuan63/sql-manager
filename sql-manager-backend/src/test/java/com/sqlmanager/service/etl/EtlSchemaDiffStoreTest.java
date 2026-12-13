package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.config.RoleAuthorizationInterceptor;
import com.sqlmanager.controller.EtlFlowController;
import com.sqlmanager.mapper.DataSourceMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Arrays;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** EXP-14A A3/A4/A5: publication persistence, the 409 gate and the read-only endpoint. */
class EtlSchemaDiffStoreTest {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .setNodeFactory(JsonNodeFactory.withExactBigDecimals(true));
    private static final String TARGET = repeat('a');
    private static final String FLOW = "10000000-0000-0000-0000-000000000001";

    private JdbcTemplate jdbc;
    private EtlFlowStore store;

    @BeforeEach
    void setUp() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:etl-schema-diff-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(dataSource);
        jdbc = new JdbcTemplate(dataSource);
        store = new EtlFlowStore(jdbc, new DataSourceTransactionManager(dataSource), JSON);
    }

    // ------------------------------------------------------------------ A3 persistence

    @Test
    void publishWritesOneSnapshotAndOneDiffRowPerSchemaNode() throws Exception {
        String flow = create(definition(columns("id", "amount")));
        Map<String, Object> version = store.publish(7L, flow, 1L, "publish-v1",
                definition -> snapshot(definition, columns("id", "amount")));

        assertEquals(2, count("t_etl_schema_snapshot"));
        assertEquals(2, count("t_etl_schema_diff"));
        assertEquals(2, jdbc.queryForObject(
                "SELECT COUNT(*) FROM t_etl_schema_snapshot WHERE version_id=?", Integer.class, version.get("id")));
        // The first publication has no baseline, so every node is COMPATIBLE with zero changes.
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM t_etl_schema_diff WHERE candidate_version_id=? AND base_version_id IS NOT NULL",
                Integer.class, version.get("id")));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM t_etl_schema_diff WHERE candidate_version_id=? AND verdict<>'COMPATIBLE'",
                Integer.class, version.get("id")));
        assertEquals("schema-policy-v1", jdbc.queryForObject(
                "SELECT policy_version FROM t_etl_schema_diff WHERE candidate_version_id=? AND node_id='sink'",
                String.class, version.get("id")));

        Map<String, Object> summary = cast(version.get("schemaDiff"));
        assertEquals("schema-policy-v1", summary.get("policyVersion"));
        assertEquals("COMPATIBLE", summary.get("verdict"));
        assertEquals(0L, summary.get("changeCount"));

        // The snapshot rows are the frozen normalized schema, hashed with the recordSchemaHash rule.
        String fieldsJson = jdbc.queryForObject(
                "SELECT fields_json FROM t_etl_schema_snapshot WHERE version_id=? AND node_id='sink'",
                String.class, version.get("id"));
        String hash = jdbc.queryForObject(
                "SELECT schema_hash FROM t_etl_schema_snapshot WHERE version_id=? AND node_id='sink'",
                String.class, version.get("id"));
        assertEquals(EtlJdbcCompiler.hash(EtlGraphContract.canonical(JSON.readTree(fieldsJson)).toString()), hash);
        assertEquals("SINK", jdbc.queryForObject(
                "SELECT node_role FROM t_etl_schema_snapshot WHERE version_id=? AND node_id='sink'",
                String.class, version.get("id")));
        assertEquals("SOURCE", jdbc.queryForObject(
                "SELECT node_role FROM t_etl_schema_snapshot WHERE version_id=? AND node_id='source'",
                String.class, version.get("id")));
        assertEquals(2, jdbc.queryForObject(
                "SELECT field_count FROM t_etl_schema_snapshot WHERE version_id=? AND node_id='sink'",
                Integer.class, version.get("id")));
    }

    @Test
    void sameRevisionReplayAddsNoSnapshotOrDiffRow() throws Exception {
        String flow = create(definition(columns("id", "amount")));
        Map<String, Object> first = store.publish(7L, flow, 1L, "publish-v1",
                definition -> snapshot(definition, columns("id", "amount")));
        assertEquals(2, count("t_etl_schema_snapshot"));
        Map<String, Object> replay = store.publish(7L, flow, 1L, "publish-v1",
                definition -> { throw new AssertionError("replay must not rebuild the snapshot"); });
        assertEquals(first.get("id"), replay.get("id"));
        assertEquals(2, count("t_etl_schema_snapshot"));
        assertEquals(2, count("t_etl_schema_diff"));
        // A replay still reports the persisted verdict instead of an empty summary.
        assertEquals("COMPATIBLE", cast(replay.get("schemaDiff")).get("verdict"));
    }

    @Test
    void secondPublicationDiffsAgainstThePreviousVersionByVersionNo() throws Exception {
        String flow = create(definition(columns("id", "amount")));
        Map<String, Object> v1 = store.publish(7L, flow, 1L, "publish-v1",
                definition -> snapshot(definition, columns("id", "amount")));
        ObjectNode widened = definition(columns("id", "amount", "note"));
        store.updateDraft(7L, flow, 1L, "Flow", "", widened);
        Map<String, Object> v2 = store.publish(7L, flow, 2L, "publish-v2",
                definition -> snapshot(definition, columns("id", "amount", "note")));

        assertEquals(4, count("t_etl_schema_snapshot"));
        assertEquals(v1.get("id"), jdbc.queryForObject(
                "SELECT base_version_id FROM t_etl_schema_diff WHERE candidate_version_id=? AND node_id='sink'",
                String.class, v2.get("id")));
        // The appended field is the only change, and it is compatible.
        assertEquals("COMPATIBLE", jdbc.queryForObject(
                "SELECT verdict FROM t_etl_schema_diff WHERE candidate_version_id=? AND node_id='sink'",
                String.class, v2.get("id")));
        assertEquals(1, jdbc.queryForObject(
                "SELECT change_count FROM t_etl_schema_diff WHERE candidate_version_id=? AND node_id='sink'",
                Integer.class, v2.get("id")));
        String changes = jdbc.queryForObject(
                "SELECT changes_json FROM t_etl_schema_diff WHERE candidate_version_id=? AND node_id='sink'",
                String.class, v2.get("id"));
        assertTrue(changes.contains("FIELD_ADDED"), changes);
        assertEquals("COMPATIBLE", cast(v2.get("schemaDiff")).get("verdict"));
        assertEquals(1L, cast(v2.get("schemaDiff")).get("changeCount"));
    }

    // ------------------------------------------------------------------ A4 incompatibility gate

    @Test
    void incompatiblePublishWithoutAcknowledgementLeavesNoRowBehind() throws Exception {
        String flow = create(definition(columns("id", "amount")));
        store.publish(7L, flow, 1L, "publish-v1", definition -> snapshot(definition, columns("id", "amount")));
        ObjectNode narrowed = definition(columns("id"));
        store.updateDraft(7L, flow, 1L, "Flow", "", narrowed);

        int versions = count("t_etl_flow_version");
        int snapshots = count("t_etl_schema_snapshot");
        int diffs = count("t_etl_schema_diff");
        EtlFlowException failure = assertThrows(EtlFlowException.class,
                () -> store.publish(7L, flow, 2L, "publish-v2",
                        definition -> snapshot(definition, columns("id"))));
        assertEquals("ETL_SCHEMA_INCOMPATIBLE", failure.getCode());
        assertEquals(409, failure.getStatus());
        assertEquals(versions, count("t_etl_flow_version"));
        assertEquals(snapshots, count("t_etl_schema_snapshot"));
        assertEquals(diffs, count("t_etl_schema_diff"));
        // The rejected request must not be replayed as a success either.
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM t_etl_flow_version WHERE flow_id=? AND version_no=2", Integer.class, flow));

        Map<String, Object> published = store.publish(7L, flow, 2L, "publish-v2-ack", null, true,
                definition -> snapshot(definition, columns("id")));
        assertEquals("INCOMPATIBLE", cast(published.get("schemaDiff")).get("verdict"));
        assertEquals(2, count("t_etl_flow_version"));
        // Two schema-bearing nodes per version, so two versions hold four snapshot rows.
        assertEquals(4, count("t_etl_schema_snapshot"));
        assertEquals("INCOMPATIBLE", jdbc.queryForObject(
                "SELECT verdict FROM t_etl_schema_diff WHERE candidate_version_id=? AND node_id='sink'",
                String.class, published.get("id")));
        assertTrue(String.valueOf(jdbc.queryForObject(
                "SELECT changes_json FROM t_etl_schema_diff WHERE candidate_version_id=? AND node_id='sink'",
                String.class, published.get("id"))).contains("FIELD_REMOVED"));
    }

    @Test
    void acknowledgementIsPartOfTheIdempotentRequestIdentity() throws Exception {
        String flow = create(definition(columns("id", "amount")));
        store.publish(7L, flow, 1L, "publish-v1", definition -> snapshot(definition, columns("id", "amount")));
        store.updateDraft(7L, flow, 1L, "Flow", "", definition(columns("id")));
        // An unacknowledged attempt and an acknowledged retry are different requests, so the retry is
        // evaluated again rather than replayed as the earlier conflict.
        assertThrows(EtlFlowException.class, () -> store.publish(7L, flow, 2L, "same-key",
                definition -> snapshot(definition, columns("id"))));
        Map<String, Object> published = store.publish(7L, flow, 2L, "same-key", null, true,
                definition -> snapshot(definition, columns("id")));
        assertNotNull(published.get("id"));
        assertEquals(2, count("t_etl_flow_version"));
    }

    @Test
    void publishedSchemaSummaryOfAVersionWithoutRowsIsCompatible() throws Exception {
        String flow = create(definition(columns("id")));
        Map<String, Object> version = store.publish(7L, flow, 1L, "publish-v1",
                definition -> legacySnapshot(definition));
        // A legacy snapshot carries no plan, so no schema row is written and the summary stays safe.
        assertEquals(0, count("t_etl_schema_snapshot"));
        assertEquals(0, count("t_etl_schema_diff"));
        Map<String, Object> summary = store.schemaSummary((String) version.get("id"));
        assertEquals("schema-policy-v1", summary.get("policyVersion"));
        assertEquals("COMPATIBLE", summary.get("verdict"));
        assertEquals(0L, summary.get("changeCount"));
    }

    // ------------------------------------------------------------------ A5 read-only endpoint

    @Test
    void schemaDiffEndpointWithoutBaselineIsCompatibleAndWritesNothing() throws Exception {
        String flow = create(definition(columns("id", "amount")));
        EtlJdbcCompiler compiler = mock(EtlJdbcCompiler.class);
        when(compiler.compile(any(), any())).thenReturn(snapshot(definition(columns("id", "amount")),
                columns("id", "amount")));
        MockMvc http = http(compiler);
        int versions = count("t_etl_flow_version");

        http.perform(post("/etl/flows/" + flow + "/schema-diff").requestAttr("role", "VIEWER")
                        .requestAttr("userId", 7L).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedRevision\":1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.policyVersion").value("schema-policy-v1"))
                .andExpect(jsonPath("$.data.verdict").value("COMPATIBLE"))
                .andExpect(jsonPath("$.data.base").doesNotExist())
                .andExpect(jsonPath("$.data.candidate.draftRevision").value(1))
                .andExpect(jsonPath("$.data.changes").isEmpty())
                .andExpect(jsonPath("$.data.truncated").value(false))
                .andExpect(jsonPath("$.data.nodes").isArray());

        assertEquals(versions, count("t_etl_flow_version"));
        assertEquals(0, count("t_etl_schema_snapshot"));
        assertEquals(0, count("t_etl_schema_diff"));
    }

    @Test
    void schemaDiffEndpointReportsFieldRemovalAgainstTheLatestVersion() throws Exception {
        String flow = create(definition(columns("id", "amount")));
        Map<String, Object> v1 = store.publish(7L, flow, 1L, "publish-v1",
                definition -> snapshot(definition, columns("id", "amount")));
        ObjectNode narrowed = definition(columns("id"));
        store.updateDraft(7L, flow, 1L, "Flow", "", narrowed);
        EtlJdbcCompiler compiler = mock(EtlJdbcCompiler.class);
        when(compiler.compile(any(), any())).thenReturn(snapshot(narrowed, columns("id")));
        MockMvc http = http(compiler);
        int snapshots = count("t_etl_schema_snapshot");
        int diffs = count("t_etl_schema_diff");

        http.perform(post("/etl/flows/" + flow + "/schema-diff").requestAttr("role", "DBA")
                        .requestAttr("userId", 7L).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedRevision\":2,\"baseVersionId\":\"" + v1.get("id") + "\",\"limit\":10}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.verdict").value("INCOMPATIBLE"))
                .andExpect(jsonPath("$.data.base.versionId").value(v1.get("id")))
                .andExpect(jsonPath("$.data.base.versionNo").value(1))
                .andExpect(jsonPath("$.data.changes[0].nodeId").value("sink"))
                .andExpect(jsonPath("$.data.changes[0].nodeRole").value("SINK"))
                .andExpect(jsonPath("$.data.changes[0].code").value("FIELD_REMOVED"))
                .andExpect(jsonPath("$.data.changes[0].path").value("/1"))
                .andExpect(jsonPath("$.data.changes[0].before").exists())
                .andExpect(jsonPath("$.data.changes[0].after").value("\u2205"))
                .andExpect(jsonPath("$.data.changes[0].severity").value("INCOMPATIBLE"));
        // Read-only: the rows written by the earlier publication are all that exists afterwards.
        assertEquals(snapshots, count("t_etl_schema_snapshot"));
        assertEquals(diffs, count("t_etl_schema_diff"));
    }

    @Test
    void explicitMissingBaselineIs404AndUnknownLimitIs400() throws Exception {
        String flow = create(definition(columns("id")));
        EtlJdbcCompiler compiler = mock(EtlJdbcCompiler.class);
        when(compiler.compile(any(), any())).thenReturn(snapshot(definition(columns("id")), columns("id")));
        MockMvc http = http(compiler);

        http.perform(post("/etl/flows/" + flow + "/schema-diff").requestAttr("role", "VIEWER")
                        .requestAttr("userId", 7L).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedRevision\":1,\"baseVersionId\":\""
                                + UUID.randomUUID() + "\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.messageKey").value("etl.error.ETL_SCHEMA_BASELINE_MISSING"));
        http.perform(post("/etl/flows/" + flow + "/schema-diff").requestAttr("role", "VIEWER")
                        .requestAttr("userId", 7L).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedRevision\":1,\"limit\":501}"))
                .andExpect(status().isUnprocessableEntity());
        // The endpoint is read-only for every role that can already read the flow.
        http.perform(post("/etl/flows/" + flow + "/schema-diff").requestAttr("role", "VIEWER")
                        .requestAttr("userId", 7L).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedRevision\":1,\"unknown\":true}"))
                .andExpect(status().isUnprocessableEntity());
        assertEquals(0, count("t_etl_schema_snapshot"));
    }

    @Test
    void unresolvableCandidateSnapshotIs422NotSilentSuccess() throws Exception {
        String flow = create(definition(columns("id")));
        EtlJdbcCompiler compiler = mock(EtlJdbcCompiler.class);
        when(compiler.compile(any(), any())).thenReturn(JSON.createObjectNode().put("protocolVersion", 1)
                .set("definition", definition(columns("id"))));
        MockMvc http = http(compiler);
        http.perform(post("/etl/flows/" + flow + "/schema-diff").requestAttr("role", "DBA")
                        .requestAttr("userId", 7L).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedRevision\":1}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.messageKey").value("etl.error.ETL_SCHEMA_DIFF_UNSUPPORTED"));
    }

    // ------------------------------------------------------------------ fixtures

    private MockMvc http(EtlJdbcCompiler compiler) {
        RuntimeExecutionGate gate = mock(RuntimeExecutionGate.class);
        when(gate.isReady()).thenReturn(true);
        EtlEnvironmentProvider environments = mock(EtlEnvironmentProvider.class);
        when(environments.current()).thenReturn(new EtlEnvironment("dev", "Development"));
        return MockMvcBuilders.standaloneSetup(new EtlFlowController(store, compiler, gate, environments,
                mock(DataSourceMapper.class)))
                .addInterceptors(new RoleAuthorizationInterceptor()).build();
    }

    private String create(ObjectNode definition) {
        return (String) store.create(7L, "create-" + UUID.randomUUID(), "Flow", "", definition).get("id");
    }

    private static ObjectNode definition(ObjectNode... columns) {
        ObjectNode definition = JsonNodeFactory.instance.objectNode().put("protocolVersion", 1);
        ArrayNode nodes = definition.putArray("nodes");
        nodes.addObject().put("id", "source").put("kind", "JDBC_SOURCE")
                .putObject("config").put("dataSourceId", 1L).put("schema", "public").put("table", "orders");
        nodes.addObject().put("id", "sink").put("kind", "JDBC_SINK")
                .putObject("config").put("dataSourceId", 2L).put("schema", "public").put("table", "orders_copy");
        definition.putArray("edges");
        return definition;
    }

    private static ObjectNode columns(String... names) {
        ObjectNode holder = JsonNodeFactory.instance.objectNode();
        ArrayNode array = holder.putArray("columns");
        for (String name : names) {
            array.addObject().put("name", name).put("type", "INT64".equals(name) ? "INT64" : "STRING")
                    .put("nullable", false).put("precision", 64);
        }
        return holder;
    }

    /** A protocol-1 snapshot with frozen source/sink tables, the shape EXP-14A reads schemas from. */
    private static ObjectNode snapshot(JsonNode definition, ObjectNode columns) {
        ObjectNode snapshot = JsonNodeFactory.instance.objectNode().put("protocolVersion", 1);
        snapshot.set("definition", definition.deepCopy());
        ObjectNode plan = snapshot.putObject("plan");
        // The source keeps a stable schema so only the sink contributes changes to the version summary.
        plan.set("source", table("source", columns("id")));
        plan.set("sink", table("sink", columns));
        plan.putArray("mappings");
        plan.putObject("budgets");
        snapshot.putArray("connections").addObject().put("id", 2L).put("configurationHash", repeat('b'))
                .put("credentialRef", "datasource:2");
        snapshot.putArray("targetKeys").add(TARGET);
        return snapshot;
    }

    /** A snapshot without a plan: no schema row, and publication must still succeed. */
    private static ObjectNode legacySnapshot(JsonNode definition) {
        ObjectNode snapshot = JsonNodeFactory.instance.objectNode().put("protocolVersion", 1);
        snapshot.set("definition", definition.deepCopy());
        snapshot.putArray("connections");
        snapshot.putArray("targetKeys").add(TARGET);
        return snapshot;
    }

    private static ObjectNode table(String nodeId, ObjectNode columns) {
        ObjectNode table = JsonNodeFactory.instance.objectNode().put("nodeId", nodeId)
                .put("dialect", "POSTGRESQL").put("schema", "public").put("table", nodeId)
                .put("tableIdentity", TARGET);
        table.set("columns", columns.get("columns").deepCopy());
        table.putArray("primaryKeys").add("id");
        return table;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Object value) { return (Map<String, Object>) value; }

    private int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    private static String repeat(char value) {
        char[] text = new char[64];
        Arrays.fill(text, value);
        return new String(text);
    }
}

package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.security.DataSourceCredentialResolver;
import com.sqlmanager.common.security.DataSourcePasswordCipher;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.config.TestExecutionGate;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.mapper.DataSourceMapper;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static com.sqlmanager.service.etl.EtlFlowStore.OutcomeEvidence.COMMIT_CONFIRMED;
import static com.sqlmanager.service.etl.EtlFlowStore.OutcomeEvidence.NONE;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Explicit DF28 test: real JDBC compilation and comparison, isolated H2 run/report store.
 * No worker or repair execution. Only the container owner disposes of these fresh namespaces. */
class EtlReconcileNamespaceIT extends EtlResultSummaryFixture {
    @ParameterizedTest @ValueSource(strings = {"MYSQL", "POSTGRESQL"})
    void compiledPhysicalEndpointsBeatNonemptyLookalikes(String dialect) throws Exception {
        boolean mysql = "MYSQL".equals(dialect);
        String prefix = mysql ? "DF28_MYSQL_" : "DF28_PG_";
        assertTrue(required(prefix + "CONTAINER").matches("df28-[A-Za-z0-9_.-]+"));
        assertTrue("df28_it".equals(required(prefix + "DATABASE")));
        String port = required(prefix + "PORT");
        assertTrue(port.matches("[1-9][0-9]{4}") && Integer.parseInt(port) <= 65535);
        RuntimeExecutionGate gate = TestExecutionGate.ready();
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        DataSourcePasswordCipher cipher = new DataSourcePasswordCipher(Base64.getEncoder().encodeToString(key));
        DataSourceCredentialResolver credentials = new DataSourceCredentialResolver(cipher);
        JdbcConnectionFactory sessions = new JdbcConnectionFactory(credentials, gate, null);
        DataSource ds = new DataSource();
        ds.setId(1L);
        ds.setDbType(dialect);
        ds.setHost("127.0.0.1");
        ds.setPort(Integer.parseInt(port));
        ds.setDbName("df28_it");
        ds.setUsername(required(prefix + "USER"));
        ds.setPassword(cipher.encrypt(required(prefix + "PASSWORD")));
        ds.setCharset("UTF-8");
        ds.setDeleted(0);

        String suffix = UUID.randomUUID().toString().replace("-", "");
        String src = (mysql ? "df28src" : "Df28Src") + suffix;
        String dst = (mysql ? "df28dst" : "Df28Dst") + suffix;
        String from = mysql ? "incoming" : "Incoming";
        String to = mysql ? "outgoing" : "Outgoing";
        String decoySource = mysql ? "df28default" + suffix : src.toLowerCase(Locale.ROOT);
        String decoyTarget = mysql ? decoySource : dst.toLowerCase(Locale.ROOT);
        String a = qualified(dialect, src, from), b = qualified(dialect, dst, to);
        String x = qualified(dialect, decoySource, from.toLowerCase(Locale.ROOT));
        String y = qualified(dialect, decoyTarget, to.toLowerCase(Locale.ROOT));
        try (Connection c = sessions.getConnection(ds); Statement sql = c.createStatement()) {
            assertEquals(mysql ? "MySQL" : "PostgreSQL", c.getMetaData().getDatabaseProductName());
            assertEquals(mysql ? 8 : 16, c.getMetaData().getDatabaseMajorVersion());
            assertEquals("df28_it", c.getCatalog());
            assertTrue(c.getAutoCommit());
            for (String name : mysql ? Arrays.asList(src, dst, decoySource) : Arrays.asList(src, dst, decoySource, decoyTarget)) {
                sql.execute((mysql ? "CREATE DATABASE " : "CREATE SCHEMA ") + EtlJdbcCompiler.quoted(dialect, name));
            }
            for (String table : Arrays.asList(a, b, x, y)) {
                boolean control = table.equals(x) || table.equals(y);
                sql.execute("CREATE TABLE " + table + " (row_key BIGINT NOT NULL, marker BIGINT NOT NULL, PRIMARY KEY ("
                        + (control ? "marker" : "row_key") + "))" + (mysql ? " ENGINE=InnoDB" : ""));
                int value = control ? 10 : table.equals(a) ? 20 : 30;
                assertEquals(1, sql.executeUpdate("INSERT INTO " + table + " VALUES (1," + value + ")"));
            }
        }
        if (mysql) ds.setDbName(decoySource);
        // Reproduce the old unqualified / unquoted reads independently, with exactly one equal row per side.
        try (Connection c = sessions.getConnection(ds); Statement sql = c.createStatement()) {
            assertEquals(mysql ? decoySource : "df28_it", c.getCatalog());
            assertMarker(sql, mysql ? from : src + "." + from, 10);
            assertMarker(sql, mysql ? to : dst + "." + to, 10);
            assertMarker(sql, a, 20);
            assertMarker(sql, b, 30);
        }

        DataSourceMapper sources = mock(DataSourceMapper.class);
        when(sources.selectById(1L)).thenReturn(ds);
        EtlJdbcCompiler compiler = new EtlJdbcCompiler(sources, sessions, gate, null, null);
        compiler.setCredentialResolver(credentials);
        ObjectNode snapshot = compiler.compile(definition(src, from, dst, to));
        assertEquals("jdbc-batch-v1", snapshot.path("capabilityVersion").textValue());
        for (String side : Arrays.asList("source", "sink")) {
            JsonNode endpoint = snapshot.at("/plan/" + side);
            String namespace = "source".equals(side) ? src : dst;
            assertEquals(mysql ? namespace : "df28_it", endpoint.path("catalog").textValue());
            assertEquals(mysql ? "" : namespace, endpoint.path("schema").textValue());
            assertEquals("source".equals(side) ? from : to, endpoint.path("table").textValue());
        }
        jdbc.execute("CREATE TABLE IF NOT EXISTS t_etl_reconcile_report (run_id VARCHAR(64) PRIMARY KEY, "
                + "source_count BIGINT NOT NULL, target_count BIGINT NOT NULL, reject_count BIGINT NOT NULL, "
                + "diff_count BIGINT NOT NULL, status VARCHAR(32) NOT NULL, detail_json TEXT, created_at TIMESTAMP NOT NULL)");
        String id = completedRun(snapshot);
        EtlReconcileService service = new EtlReconcileService(jdbc, sources, sessions, newStore(), json);
        Map<String, Object> decoy = service.reconcileJdbcTables("control", 1L, decoySource, from.toLowerCase(Locale.ROOT),
                1L, decoyTarget, to.toLowerCase(Locale.ROOT), 0L, 10);
        assertEquals("MATCHED", decoy.get("status"));
        assertEquals(1L, decoy.get("sourceCount"));
        assertEquals(1L, decoy.get("targetCount"));
        Map<String, Object> run = service.reconcileRun(id);
        Map<String, Object> job = service.runStandaloneValidation(1L, src, from, 1L, dst, to, null, 10);
        String jobId = (String) job.get("jobId");
        for (Map<String, Object> result : Arrays.asList(run, service.getReport(id), job, service.getReport(jobId))) {
            assertEquals("MISMATCH", result.get("status"));
            assertEquals(false, result.get("matched"));
            assertEquals(false, result.get("checksumMatched"));
            assertEquals(1L, result.get("sourceCount"));
            assertEquals(1L, result.get("targetCount"));
            Map<?, ?> detail = (Map<?, ?>) result.get("detail");
            assertEquals(a, detail.get("sourceTable"));
            assertEquals(b, detail.get("targetTable"));
        }
        assertEquals(0L, run.get("rejectCount"));
        assertEquals("CHECKSUM_INDICATOR", run.get("diffCountKind"));
        assertEquals(1L, job.get("exactDiffCount"));
        assertEquals("row_key", ((Map<?, ?>) job.get("detail")).get("primaryKey"));
        Map<String, Object> repair = service.getRepairSql(jobId);
        assertEquals(1, repair.get("statementCount"));
        assertEquals(false, repair.get("autoApplied"));
        assertTrue(((String) repair.get("sql")).contains("UPDATE " + b + " SET"));
        try (Connection c = sessions.getConnection(ds); Statement sql = c.createStatement()) {
            assertMarker(sql, b, 30);
            assertMarker(sql, y, 10);
        }
        System.out.println("DF28_RECONCILE_NAMESPACE dialect=" + dialect + " control=MATCHED(1/1)"
                + " frozen=MISMATCH(1/1) standalone=1 autoApplied=false");
    }

    private static String required(String key) {
        String value = System.getenv(key);
        assertTrue(value != null && !value.trim().isEmpty(), "Missing isolated fixture: " + key);
        return value;
    }

    private static String qualified(String dialect, String namespace, String table) {
        return EtlJdbcCompiler.quoted(dialect, namespace) + "." + EtlJdbcCompiler.quoted(dialect, table);
    }

    private static void assertMarker(Statement sql, String table, int expected) throws Exception {
        try (ResultSet rows = sql.executeQuery("SELECT row_key, marker FROM " + table)) {
            assertTrue(rows.next());
            assertEquals(1L, rows.getLong(1));
            assertEquals(expected, rows.getLong(2));
            assertFalse(rows.next());
        }
    }

    private String completedRun(ObjectNode snapshot) {
        String flow = (String) store.create(7L, UUID.randomUUID().toString(), "Namespace", "", snapshot.get("definition")).get("id");
        String version = (String) store.publish(7L, flow, 1L, "publish", graph -> snapshot.deepCopy()).get("id");
        String run = (String) store.createRun(7L, flow, version, "run", () -> { }).get("id");
        store.transitionRun(run, 1L, "QUEUED", "STARTING", NONE);
        store.transitionRun(run, 2L, "STARTING", "RUNNING", NONE);
        store.transitionRun(run, 2L, "RUNNING", "COMMITTING", NONE);
        store.transitionRun(run, 2L, "COMMITTING", "SUCCEEDED", COMMIT_CONFIRMED);
        ObjectNode facts = json.createObjectNode().put("version", EtlNodeDiagnostics.VERSION).put("eventsTruncated", false);
        facts.putArray("events");
        ArrayNode nodes = facts.putArray("nodes");
        for (JsonNode node : snapshot.at("/definition/nodes")) {
            nodes.addObject().put("nodeId", node.path("id").asText()).put("kind", node.path("kind").asText())
                    .put("input", 1).put("output", 1).put("dropped", 0).put("rejected", 0).putNull("error");
        }
        store.recordResultObservation(run, 2L, hash(run), observation("SUCCEEDED", "NONE", "COMMITTED")
                .put("readRows", 1).put("batchedRows", 1), facts);
        assertEquals(0L, store.getRunFacts(run).get("rejectedRows"));
        return run;
    }

    private ObjectNode definition(String sourceSchema, String source, String targetSchema, String target) {
        ObjectNode graph = json.createObjectNode().put("protocolVersion", 1);
        ArrayNode nodes = graph.putArray("nodes");
        nodes.addObject().put("id", "read").put("kind", "JDBC_SOURCE").putObject("config")
                .put("dataSourceId", 1L).put("schema", sourceSchema).put("table", source);
        ArrayNode fields = nodes.addObject().put("id", "map").put("kind", "MAP").putObject("config").putArray("mappings");
        for (String field : Arrays.asList("row_key", "marker")) fields.addObject().put("source", field).put("target", field);
        nodes.addObject().put("id", "write").put("kind", "JDBC_SINK").putObject("config")
                .put("dataSourceId", 1L).put("schema", targetSchema).put("table", target).put("writeMode", "INSERT");
        ArrayNode edges = graph.putArray("edges");
        edges.addObject().put("id", "a").put("source", "read").put("sourcePort", "out").put("target", "map").put("targetPort", "in");
        edges.addObject().put("id", "b").put("source", "map").put("sourcePort", "out").put("target", "write").put("targetPort", "in");
        return graph;
    }
}

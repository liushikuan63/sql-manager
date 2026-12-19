package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.security.DataSourcePasswordCipher;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.config.TestExecutionGate;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.service.validation.ValidationRepairGuard;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Explicit -Dtest only: a fresh disposable loopback PG16 with pg_stat_statements and a packaged JDK21 worker. */
class R9QueryWorkerIT extends EtlResultSummaryFixture {
    private static final String QUERY = "WITH r9selected AS (SELECT id, label FROM r9src WHERE id > :low) "
            + "SELECT s.id, s.label FROM r9selected s JOIN r9lookup l ON s.id=l.id AND l.id > :low";
    private final AtomicInteger launches = new AtomicInteger();
    private volatile Process lastChild;
    private EtlRunService service;
    private EtlJdbcCompiler compiler;
    private Statement setup;

    @Test void sealedPublishAndRealWorker() throws Exception {
        assertTrue(required("R9_PG_FIXTURE_NAME").startsWith("r9q-"));
        int port = Integer.parseInt(required("R9_PG_PORT"));
        assertTrue(port > 1024 && port != 5432 && port != 3306);
        String url = "jdbc:postgresql://127.0.0.1:" + port + "/r9_fixture";
        String login = UUID.randomUUID().toString().replace("-", "");
        try (Connection db = DriverManager.getConnection(url, "postgres", required("R9_PG_FIXTURE"));
             Statement sql = db.createStatement()) {
            setup = sql;
            assertEquals(16, db.getMetaData().getDatabaseMajorVersion());
            assertEquals(0, number("SELECT count(*) FROM pg_tables WHERE schemaname='public'"));
            sql.execute("CREATE EXTENSION pg_stat_statements");
            sql.execute("CREATE ROLE r9client LOGIN PASSWORD '" + login + "'");
            sql.execute("GRANT EXECUTE ON FUNCTION pg_control_system() TO r9client");
            sql.execute("CREATE TABLE r9src(id BIGINT PRIMARY KEY, label VARCHAR(4096))");
            sql.execute("CREATE TABLE r9lookup(id BIGINT PRIMARY KEY)");
            sql.execute("CREATE TABLE r9private(id BIGINT PRIMARY KEY, label VARCHAR(4096))");
            sql.execute("CREATE TABLE r9out(id BIGINT PRIMARY KEY, label VARCHAR(4096))");
            sql.execute("INSERT INTO r9src VALUES(1,'below'),(2,'selected'),(3,'not joined'),(4,repeat('w',2048))");
            sql.execute("INSERT INTO r9lookup VALUES(1),(2)");
            sql.execute("GRANT SELECT ON r9src,r9lookup TO r9client");
            sql.execute("GRANT SELECT,INSERT ON r9out TO r9client");
            DataSource ref = new DataSource();
            ref.setId(1L); ref.setDbType("POSTGRESQL"); ref.setHost("127.0.0.1"); ref.setPort(port);
            ref.setDbName("r9_fixture"); ref.setUsername("r9client"); ref.setCharset("UTF-8"); ref.setDeleted(0);
            ref.setPassword(UUID.randomUUID().toString());
            DataSourceMapper mapper = mock(DataSourceMapper.class);
            when(mapper.selectById(1L)).thenReturn(ref);
            DataSourcePasswordCipher cipher = mock(DataSourcePasswordCipher.class);
            when(cipher.decrypt(ref.getPassword())).thenReturn(login);
            JdbcConnectionFactory factory = mock(JdbcConnectionFactory.class);
            when(factory.getConnection(ref)).thenAnswer(call -> DriverManager.getConnection(url, ref.getUsername(), login));
            RuntimeExecutionGate gate = TestExecutionGate.ready();
            EtlAdmissionGuard admission = new EtlAdmissionGuard(store, jdbc, gate, new ValidationRepairGuard(jdbc, gate));
            EtlFileStore files = new EtlFileStore("");
            compiler = new EtlJdbcCompiler(mapper, factory, gate, files, new EtlHttpPolicy(""));
            service = new EtlRunService(store, files, new EtlHttpPolicy(""), admission, mapper, cipher, gate, json,
                    required("R9_WORKER_JAVA"), required("R9_WORKER_JAR")) {
                @Override Process startWorker(String[] command, boolean reject) throws IOException {
                    Process child = super.startWorker(command, reject);
                    lastChild = child;
                    launches.incrementAndGet();
                    return child;
                }
            };
            try {
                service.recoverUnfinishedRuns();
                String[] ids = publish(graph(QUERY));
                assertEquals(0, calls(), "metadata preflight must not execute SELECT");
                assertThrows(EtlGraphContract.ContractException.class, () -> service.createRun(7L, ids[0], ids[1], "bad",
                        json.createObjectNode().put("low", "1 OR 1=1")));
                assertThrows(EtlGraphContract.ContractException.class, () -> service.createRun(7L, ids[0], ids[1], "missing"));
                assertEquals(0, launches.get());
                rejectedBeforeCommit(graph("SELECT id, label FROM r9private WHERE id > :low"));
                ObjectNode tooMany = graph("SELECT id, label FROM r9src WHERE id > :low");
                ((ObjectNode) tooMany.at("/nodes/2/config")).put("maxRows", 1).put("batchSize", 1);
                assertEquals("ROW_LIMIT_EXCEEDED", execute(publish(tooMany), false).path("code").asText());
                ObjectNode tooWide = graph("SELECT id, label FROM r9src WHERE id > :low");
                ((ObjectNode) tooWide.at("/nodes/2/config")).put("maxValueBytes", 1024).put("batchSize", 1);
                assertEquals("VALUE_LIMIT_EXCEEDED", execute(publish(tooWide), false).path("code").asText());
                assertEquals(0, outputRows());
                JsonNode committed = execute(ids, true);
                assertEquals(1, committed.path("readRows").asLong(-1));
                assertEquals(1, calls());
                assertEquals(1, outputRows());
                assertEquals(1, number("SELECT count(*) FROM r9out WHERE id=2 AND label='selected'"));
                System.out.println("R9_EVIDENCE postgres=16 calls=1 output=1 ack=COMMITTED realChildren=" + launches.get());
            } finally { service.close(); }
        }
    }

    private void rejectedBeforeCommit(ObjectNode graph) throws Exception {
        String[] ids;
        try { ids = publish(graph); }
        catch (EtlJdbcCompiler.CompilationException rejected) {
            assertEquals(0, outputRows()); return;
        }
        execute(ids, false);
        assertEquals(0, outputRows());
    }

    private String[] publish(ObjectNode graph) {
        String flow = (String) store.create(7L, UUID.randomUUID().toString(), "PG query", "", graph).get("id");
        Map<String, Object> version = store.publish(7L, flow, 1L, "publish", compiler::compile);
        String id = (String) version.get("id");
        JsonNode snapshot = (JsonNode) newStore().getVersion(flow, id).get("snapshot");
        assertEquals("jdbc-query-chain-v1", snapshot.path("capabilityVersion").asText());
        assertEquals(1, snapshot.path("connections").size());
        return new String[]{flow, id};
    }

    private JsonNode execute(String[] ids, boolean success) throws Exception {
        int expected = launches.get() + 1;
        String run = (String) service.createRun(7L, ids[0], ids[1], UUID.randomUUID().toString(),
                json.createObjectNode().put("low", "1")).get("id");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(35);
        String state;
        do {
            state = String.valueOf(newStore().getRun(run).get("status"));
            assertNotEquals("COMMIT_OUTCOME_UNKNOWN", state);
            if ("FAILED".equals(state) || "SUCCEEDED".equals(state)) break;
            Thread.sleep(25);
        } while (System.nanoTime() < deadline);
        assertEquals(expected, launches.get(), "child count, state=" + state);
        assertTrue(lastChild.waitFor(5, TimeUnit.SECONDS));
        JsonNode result = (JsonNode) newStore().getRunDetails(run).get("resultSummary");
        assertNotNull(result, "missing summary; state=" + state + ", exit=" + lastChild.exitValue());
        assertEquals(success ? "SUCCEEDED" : "FAILED", state, result.toString());
        assertEquals(success ? 0 : 1, lastChild.exitValue());
        assertEquals(success ? "COMMITTED" : "ROLLED_BACK", result.path("targetState").asText(), result.toString());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_target_lock WHERE run_id=?", Integer.class, run));
        if (!success) assertEquals(0, outputRows());
        return result;
    }

    private ObjectNode graph(String sql) {
        ObjectNode graph = json.createObjectNode().put("protocolVersion", 2);
        graph.putArray("parameters").addObject().put("name", "low").put("type", "INT64").put("required", true);
        ArrayNode nodes = graph.putArray("nodes");
        nodes.addObject().put("id", "source").put("kind", "JDBC_SOURCE").putObject("config")
                .put("dataSourceId", 1).put("sourceMode", "QUERY").put("querySql", sql);
        ArrayNode mappings = nodes.addObject().put("id", "map").put("kind", "MAP").putObject("config").putArray("mappings");
        for (String key : new String[]{"id", "label"}) mappings.addObject().put("source", key).put("target", key);
        nodes.addObject().put("id", "sink").put("kind", "JDBC_SINK").putObject("config")
                .put("dataSourceId", 1).put("schema", "public").put("table", "r9out");
        ArrayNode edges = graph.putArray("edges");
        edges.addObject().put("id", "a").put("source", "source").put("sourcePort", "out").put("target", "map").put("targetPort", "in");
        edges.addObject().put("id", "b").put("source", "map").put("sourcePort", "out").put("target", "sink").put("targetPort", "in");
        return graph;
    }

    private long outputRows() throws Exception { return number("SELECT COUNT(*) FROM r9out"); }
    private long calls() throws Exception {
        return number("SELECT coalesce(sum(calls),0) FROM pg_stat_statements WHERE query LIKE 'WITH r9selected AS %' "
                + "AND userid=(SELECT oid FROM pg_roles WHERE rolname='r9client')");
    }
    private long number(String sql) throws Exception {
        try (ResultSet rs = setup.executeQuery(sql)) { assertTrue(rs.next()); return rs.getLong(1); }
    }
    private static String required(String key) {
        String value = System.getenv(key);
        assertTrue(value != null && !value.isEmpty(), "missing isolated fixture: " + key); return value;
    }
}

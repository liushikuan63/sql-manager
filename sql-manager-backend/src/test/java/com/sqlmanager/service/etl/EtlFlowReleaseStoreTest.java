package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.service.etl.EtlFlowStore.ReleaseSource;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Real H2 transactions for the append-only release ledger (contract §7.1). */
class EtlFlowReleaseStoreTest {
    private static final String TARGET = repeat('a', 64);
    private static final String COMMIT = repeat('c', 40);

    private final ObjectMapper json = new ObjectMapper()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .setNodeFactory(JsonNodeFactory.withExactBigDecimals(true));
    private JdbcTemplate jdbc;
    private EtlFlowStore store;

    @BeforeEach
    void setUp() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:etl-release-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(ds);
        jdbc = new JdbcTemplate(ds);
        store = new EtlFlowStore(jdbc, new DataSourceTransactionManager(ds), json);
    }

    @Test
    void releaseCarriesCompleteIdentityAndListsNewestFirstWithCurrent() throws Exception {
        String flow = createFlow();
        Map<String, Object> v1 = publish(flow, 1L, "orders", "pub-1");
        Map<String, Object> snapshot1 = store.getVersion(flow, id(v1));
        String exportHash = repeat('d', 64);
        Map<String, Object> release1 = store.release(7L, flow, 1L, id(v1),
                ReleaseSource.git("refs/tags/flow-a-v1", COMMIT, exportHash), "rel-1");

        assertEquals(1L, number(release1, "releaseNo"));
        assertEquals(flow, release1.get("flowId"));
        assertEquals(id(v1), release1.get("versionId"));
        assertEquals(1L, number(release1, "versionNo"));
        assertEquals(snapshot1.get("snapshotHash"), release1.get("snapshotHash"));
        assertEquals(store.definitionHash((JsonNode) ((JsonNode) snapshot1.get("snapshot")).get("definition")),
                release1.get("definitionHash"));
        assertEquals(1L, number(release1, "protocolVersion"));
        assertEquals("GIT", release1.get("sourceKind"));
        assertEquals("refs/tags/flow-a-v1", release1.get("sourceRef"));
        assertEquals(COMMIT, release1.get("sourceCommit"));
        assertEquals(exportHash, release1.get("sourceExportHash"));
        assertEquals("RELEASE", release1.get("action"));
        assertNull(release1.get("previousReleaseId"));
        assertNull(release1.get("rollbackTargetReleaseId"));
        assertEquals(7L, number(release1, "createBy"));
        assertNotNull(release1.get("createTime"));

        store.updateDraft(7L, flow, 1L, "Flow", "", graph("orders_v2"));
        Map<String, Object> v2 = publish(flow, 2L, "orders_v2", "pub-2");
        Map<String, Object> release2 = store.release(7L, flow, 2L, id(v2),
                ReleaseSource.upload(repeat('e', 64)), "rel-2");

        Map<String, Object> page1 = store.listReleases(flow, 1, 1);
        assertEquals(2L, number(page1, "total"));
        List<Map<String, Object>> first = records(page1);
        assertEquals(1, first.size());
        assertEquals(2L, number(first.get(0), "releaseNo"));
        assertEquals(id(release2), page1.get("currentReleaseId"));
        assertEquals(id(release2), id(first.get(0)));

        Map<String, Object> page2 = store.listReleases(flow, 2, 1);
        List<Map<String, Object>> second = records(page2);
        assertEquals(1, second.size());
        assertEquals(1L, number(second.get(0), "releaseNo"));
        assertEquals(id(release1), id(second.get(0)));
    }

    @Test
    void releaseIdempotencyReplaysAndConflictsWithoutExtraRows() throws Exception {
        String flow = createFlow();
        Map<String, Object> v1 = publish(flow, 1L, "orders", "pub-1");
        ReleaseSource source = ReleaseSource.git("refs/tags/v1", COMMIT);
        Map<String, Object> first = store.release(7L, flow, 1L, id(v1), source, "release-key");
        int requests = count("t_etl_request");

        Map<String, Object> replay = store.release(7L, flow, 1L, id(v1),
                ReleaseSource.git("refs/tags/v1", COMMIT), "release-key");
        assertEquals(id(first), id(replay));
        assertEquals(1, count("t_etl_flow_release"));
        assertEquals(requests, count("t_etl_request"));

        assertCode("ETL_IDEMPOTENCY_CONFLICT", 409, () -> store.release(7L, flow, 1L, id(v1),
                ReleaseSource.git("refs/tags/other", COMMIT), "release-key"));
        assertCode("ETL_RELEASE_CONFLICT", 409, () -> store.release(7L, flow, 1L, id(v1),
                ReleaseSource.manual(), "another-key"));
        assertEquals(1, count("t_etl_flow_release"));
    }

    @Test
    void releaseValidatesVersionOwnershipAndSnapshotIntegrityWithZeroRows() throws Exception {
        String flowA = createFlow();
        Map<String, Object> versionA = publish(flowA, 1L, "orders", "pub-a");
        String flowB = createFlow();
        Map<String, Object> versionB = publish(flowB, 1L, "orders", "pub-b");

        assertCode("ETL_RELEASE_NOT_FOUND", 404, () -> store.release(7L, flowA, 1L, id(versionB),
                ReleaseSource.manual(), "cross-flow"));
        assertCode("ETL_RELEASE_NOT_FOUND", 404, () -> store.release(7L, flowA, 1L, UUID.randomUUID().toString(),
                ReleaseSource.manual(), "missing"));
        assertEquals(0, count("t_etl_flow_release"));

        String original = jdbc.queryForObject("SELECT snapshot_json FROM t_etl_flow_version WHERE id=?", String.class, id(versionA));
        assertTrue(original.contains("\"orders\""));
        jdbc.update("UPDATE t_etl_flow_version SET snapshot_json=? WHERE id=?",
                original.replace("\"orders\"", "\"orders_tampered\""), id(versionA));
        assertCode("ETL_SNAPSHOT_CORRUPT", 503, () -> store.release(7L, flowA, 1L, id(versionA),
                ReleaseSource.manual(), "tampered"));
        assertEquals(0, count("t_etl_flow_release"));
    }

    @Test
    void rollbackCopiesTargetIdentityAndPreservesVersionsAndRunsByteForByte() throws Exception {
        String flow = createFlow();
        Map<String, Object> v1 = publish(flow, 1L, "orders", "pub-1");
        Map<String, Object> release1 = store.release(7L, flow, 1L, id(v1), ReleaseSource.git("refs/tags/v1", COMMIT), "rel-1");
        store.updateDraft(7L, flow, 1L, "Flow", "", graph("orders_v2"));
        Map<String, Object> v2 = publish(flow, 2L, "orders_v2", "pub-2");
        Map<String, Object> release2 = store.release(7L, flow, 2L, id(v2), ReleaseSource.manual(), "rel-2");
        String runId = id(store.createRun(7L, flow, id(v1), "run-1", () -> { }));

        List<Map<String, Object>> versionsBefore = jdbc.queryForList("SELECT * FROM t_etl_flow_version ORDER BY id");
        List<Map<String, Object>> runsBefore = jdbc.queryForList("SELECT * FROM t_etl_run ORDER BY id");
        List<Map<String, Object>> releasesBefore = jdbc.queryForList("SELECT * FROM t_etl_flow_release ORDER BY release_no");

        Map<String, Object> rollback = store.rollbackRelease(7L, flow, id(release1), 2L, "rollback-1");
        assertEquals("ROLLBACK", rollback.get("action"));
        assertEquals(id(v1), rollback.get("versionId"));
        assertEquals(1L, number(rollback, "versionNo"));
        assertEquals(release1.get("snapshotHash"), rollback.get("snapshotHash"));
        assertEquals(release1.get("definitionHash"), rollback.get("definitionHash"));
        assertEquals(1L, number(rollback, "protocolVersion"));
        assertEquals("MANUAL", rollback.get("sourceKind"));
        assertNull(rollback.get("sourceRef"));
        assertNull(rollback.get("sourceCommit"));
        assertNull(rollback.get("sourceExportHash"));
        assertEquals(id(release2), rollback.get("previousReleaseId"));
        assertEquals(id(release1), rollback.get("rollbackTargetReleaseId"));
        assertEquals(3L, number(rollback, "releaseNo"));

        assertEquals(versionsBefore, jdbc.queryForList("SELECT * FROM t_etl_flow_version ORDER BY id"));
        assertEquals(runsBefore, jdbc.queryForList("SELECT * FROM t_etl_run ORDER BY id"));
        List<Map<String, Object>> releasesAfter = jdbc.queryForList("SELECT * FROM t_etl_flow_release ORDER BY release_no");
        assertEquals(3, releasesAfter.size());
        assertEquals(releasesBefore.get(0), releasesAfter.get(0));
        assertEquals(releasesBefore.get(1), releasesAfter.get(1));
        assertEquals(id(rollback), id(records(store.listReleases(flow, 1, 10)).get(0)));
        assertEquals(id(rollback), store.listReleases(flow, 1, 10).get("currentReleaseId"));
        assertEquals(runId, jdbc.queryForObject("SELECT id FROM t_etl_run", String.class));
    }

    @Test
    void rollbackIdempotencyAndTargetConflictsUseContractCodes() throws Exception {
        String flow = createFlow();
        Map<String, Object> v1 = publish(flow, 1L, "orders", "pub-1");
        Map<String, Object> release1 = store.release(7L, flow, 1L, id(v1), ReleaseSource.manual(), "rel-1");
        store.updateDraft(7L, flow, 1L, "Flow", "", graph("orders_v2"));
        Map<String, Object> v2 = publish(flow, 2L, "orders_v2", "pub-2");
        Map<String, Object> release2 = store.release(7L, flow, 2L, id(v2), ReleaseSource.manual(), "rel-2");

        assertCode("ETL_RELEASE_CONFLICT", 409, () -> store.rollbackRelease(7L, flow, id(release2), 2L, "current"));
        Map<String, Object> rollback = store.rollbackRelease(7L, flow, id(release1), 2L, "rollback-key");
        Map<String, Object> replay = store.rollbackRelease(7L, flow, id(release1), 2L, "rollback-key");
        assertEquals(id(rollback), id(replay));
        assertEquals(3, count("t_etl_flow_release"));

        assertCode("ETL_IDEMPOTENCY_CONFLICT", 409, () ->
                store.rollbackRelease(7L, flow, id(release2), 2L, "rollback-key"));
        assertCode("ETL_RELEASE_INVALID", 422, () ->
                store.rollbackRelease(7L, flow, id(rollback), 2L, "rollback-current"));
        assertCode("ETL_RELEASE_NOT_FOUND", 404, () ->
                store.rollbackRelease(7L, flow, UUID.randomUUID().toString(), 2L, "missing-release"));
        assertCode("ETL_RELEASE_INVALID", 422, () ->
                store.rollbackRelease(7L, flow, id(rollback), 2L, "rollback-to-rollback"));
        assertCode("ETL_ROLLBACK_CONFLICT", 409, () ->
                store.rollbackRelease(7L, flow, id(release1), 2L, "already-rolled-back"));
    }

    @Test
    void concurrentReleaseAndRollbackLeaveOneWinnerAndNoDuplicateSequence() throws Exception {
        String flow = createFlow();
        Map<String, Object> v1 = publish(flow, 1L, "orders", "pub-1");
        List<Object> releaseOutcomes = concurrentOutcomes(
                () -> store.release(7L, flow, 1L, id(v1), ReleaseSource.manual(), "concurrent-a"),
                () -> store.release(7L, flow, 1L, id(v1), ReleaseSource.manual(), "concurrent-b"));
        assertEquals(1, successes(releaseOutcomes));
        assertEquals(1, conflicts(releaseOutcomes, "ETL_RELEASE_CONFLICT", "ETL_IDEMPOTENCY_CONFLICT"));
        assertEquals(1, count("t_etl_flow_release"));

        Map<String, Object> release1 = cast(success(releaseOutcomes));
        store.updateDraft(7L, flow, 1L, "Flow", "", graph("orders_v2"));
        Map<String, Object> v2 = publish(flow, 2L, "orders_v2", "pub-2");
        Map<String, Object> release2 = store.release(7L, flow, 2L, id(v2), ReleaseSource.manual(), "rel-2");

        List<Object> rollbackOutcomes = concurrentOutcomes(
                () -> store.rollbackRelease(7L, flow, id(release1), 2L, "rollback-a"),
                () -> store.rollbackRelease(7L, flow, id(release1), 2L, "rollback-b"));
        assertEquals(1, successes(rollbackOutcomes));
        assertEquals(1, conflicts(rollbackOutcomes, "ETL_ROLLBACK_CONFLICT", "ETL_RELEASE_CONFLICT"));
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT release_no FROM t_etl_flow_release ORDER BY release_no");
        assertEquals(3, rows.size());
        Set<Long> sequence = new HashSet<>();
        for (Map<String, Object> row : rows) { assertTrue(sequence.add(((Number) row.get("release_no")).longValue())); }
        assertEquals(id(release2), jdbc.queryForObject(
                "SELECT id FROM t_etl_flow_release WHERE release_no=2", String.class));
    }

    @Test
    void rollbackWithNoCurrentReleaseIsNotFound() throws Exception {
        String flow = createFlow();
        String randomRelease = UUID.randomUUID().toString();
        assertCode("ETL_RELEASE_NOT_FOUND", 404, () ->
                store.rollbackRelease(7L, flow, randomRelease, 1L, "no-release"));
    }

    @Test
    void latestVersionUsesVersionNoNotCreateTimeAndHasEmptySemantics() throws Exception {
        String flow = createFlow();
        assertNull(store.latestVersion(flow));
        Map<String, Object> v1 = publish(flow, 1L, "orders", "pub-1");
        store.updateDraft(7L, flow, 1L, "Flow", "", graph("orders_v2"));
        Map<String, Object> v2 = publish(flow, 2L, "orders_v2", "pub-2");
        jdbc.update("UPDATE t_etl_flow_version SET create_time=DATEADD('DAY',-1,CURRENT_TIMESTAMP) WHERE id=?", id(v2));
        assertEquals(id(v2), id(store.latestVersion(flow)));
        assertEquals(2L, number(store.latestVersion(flow), "versionNo"));
        assertNotNull(store.latestVersion(flow).get("snapshot"));
        assertCode("ETL_NOT_FOUND", 404, () -> store.latestVersion(UUID.randomUUID().toString()));
        assertFalse(id(v1).equals(id(store.latestVersion(flow))));
    }

    @Test
    void releaseSourceValidationRejectsIllegalKindsAndFieldCombinations() throws Exception {
        assertCode("ETL_RELEASE_INVALID", 422, () -> ReleaseSource.parse(json.readTree("{\"kind\":\"GIT\",\"ref\":\"main\"}")));
        assertCode("ETL_RELEASE_INVALID", 422, () -> ReleaseSource.parse(json.readTree("{\"kind\":\"UPLOAD\"}")));
        assertCode("ETL_RELEASE_INVALID", 422, () -> ReleaseSource.parse(json.readTree("{\"kind\":\"MANUAL\",\"ref\":\"main\"}")));
        assertCode("ETL_RELEASE_INVALID", 422, () -> ReleaseSource.parse(json.readTree("{\"kind\":\"OTHER\"}")));
        assertCode("ETL_RELEASE_INVALID", 422, () -> ReleaseSource.parse(json.readTree("{\"kind\":\"GIT\",\"ref\":\"main\",\"commit\":\"abc\"}")));
        assertEquals("MANUAL", ReleaseSource.parse(json.createObjectNode()).kind);
    }

    // ---------------------------------------------------------------- fixtures

    private String createFlow() throws Exception {
        return id(store.create(7L, UUID.randomUUID().toString(), "Flow", "", graph("orders")));
    }

    private ObjectNode graph(String table) {
        ObjectNode graph = json.createObjectNode().put("protocolVersion", 1);
        ArrayNode nodes = graph.putArray("nodes");
        nodes.addObject().put("id", "source").put("kind", "JDBC_SOURCE").putObject("config");
        nodes.addObject().put("id", "map").put("kind", "MAP").putObject("config");
        nodes.addObject().put("id", "sink").put("kind", "JDBC_SINK").putObject("config")
                .put("schema", "public").put("table", table);
        graph.putArray("edges");
        return graph;
    }

    private ObjectNode snapshot(JsonNode definition) {
        ObjectNode snapshot = json.createObjectNode().put("protocolVersion", 1);
        snapshot.set("definition", definition.deepCopy());
        snapshot.putArray("connections");
        snapshot.putArray("targetKeys").add(TARGET);
        return snapshot;
    }

    private Map<String, Object> publish(String flow, long revision, String table, String key) {
        return store.publish(7L, flow, revision, key, definition -> snapshot(graph(table)));
    }

    private static int successes(List<Object> outcomes) {
        int count = 0;
        for (Object outcome : outcomes) { if (outcome instanceof Map) { count++; } }
        return count;
    }

    private static int conflicts(List<Object> outcomes, String... codes) {
        int count = 0;
        for (Object outcome : outcomes) {
            if (!(outcome instanceof EtlFlowException)) { continue; }
            EtlFlowException failure = (EtlFlowException) outcome;
            if (failure.getStatus() != 409) { continue; }
            for (String code : codes) { if (code.equals(failure.getCode())) { count++; break; } }
        }
        return count;
    }

    private static Map<String, Object> success(List<Object> outcomes) {
        for (Object outcome : outcomes) { if (outcome instanceof Map) { return cast(outcome); } }
        throw new AssertionError("no successful outcome");
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    @SafeVarargs
    private static List<Object> concurrentOutcomes(Callable<Object>... actions) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(actions.length);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Object>> futures = new ArrayList<>();
            for (Callable<Object> action : actions) {
                futures.add(executor.submit(() -> { assertTrue(start.await(10, TimeUnit.SECONDS)); return action.call(); }));
            }
            start.countDown();
            List<Object> results = new ArrayList<>();
            for (Future<Object> future : futures) {
                try { results.add(future.get(30, TimeUnit.SECONDS)); }
                catch (ExecutionException failure) { results.add(failure.getCause()); }
            }
            return results;
        } finally {
            executor.shutdownNow();
        }
    }

    private static long number(Map<String, Object> value, String key) { return ((Number) value.get(key)).longValue(); }
    private static String id(Map<String, Object> value) { return (String) value.get("id"); }
    @SuppressWarnings("unchecked") private static Map<String, Object> cast(Object value) { return (Map<String, Object>) value; }
    @SuppressWarnings("unchecked") private static List<Map<String, Object>> records(Map<String, Object> value) { return (List<Map<String, Object>>) value.get("records"); }
    private static String repeat(char c, int count) { char[] value = new char[count]; Arrays.fill(value, c); return new String(value); }
    private static void assertCode(String code, int status, org.junit.jupiter.api.function.Executable action) {
        EtlFlowException failure = assertThrows(EtlFlowException.class, action);
        assertEquals(code, failure.getCode()); assertEquals(status, failure.getStatus());
        assertEquals(code, failure.getMessage()); assertNull(failure.getCause());
    }
}

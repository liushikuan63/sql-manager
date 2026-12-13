package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import static com.sqlmanager.service.etl.EtlFlowStore.OutcomeEvidence.NO_WRITE_ATTEMPT_CONFIRMED;
import static com.sqlmanager.service.etl.EtlHttpFileOutputTestSupport.object;
import static org.junit.jupiter.api.Assertions.*;

/** Isolated management-store transactions only: no real run, HTTP request or native output. */
class EtlHttpFileOutputFlowStoreTest {
    private JdbcTemplate jdbc;
    private EtlFlowStore store;

    @BeforeEach
    void setUp() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:http-file-output-" + UUID.randomUUID()
                + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(dataSource);
        jdbc = new JdbcTemplate(dataSource);
        store = new EtlFlowStore(jdbc, new DataSourceTransactionManager(dataSource), new ObjectMapper());
    }

    @ParameterizedTest @ValueSource(strings = {"CSV", "JSON_ARRAY"})
    void onlyTheExactHttpUrlOwnersPersistAndFailedPublicationDoesNotConsumeTheKey(String format) {
        ObjectNode frozen = EtlHttpFileOutputTestSupport.snapshot("JSON_ARRAY", format);
        ObjectNode definition = object(frozen, "/definition").deepCopy();
        String flow = id(store.create(7L, "create", "HTTP " + format, "", definition));
        List<Consumer<ObjectNode>> mutations = Arrays.asList(
                // JsonNode equality is not sufficient to inherit the original owner's URL exception.
                s -> object(s, "/plan").set("copy", s.at("/plan/source").deepCopy()),
                s -> object(s, "/plan/source").put("URL", EtlHttpFileOutputTestSupport.CANONICAL_URL),
                s -> object(s, "/plan/source").put("nodeId", "sink"),
                s -> object(s, "/plan/source").put("url", "https://export.example/other"),
                s -> s.put("capabilityVersion", "CSV".equals(format) ? "file-output-v1" : "file-output-v2"),
                s -> object(s, "/definition/nodes/0").put("kind", "FILE_SOURCE"),
                s -> ((com.fasterxml.jackson.databind.node.ArrayNode) s.at("/definition/nodes"))
                        .add(s.at("/definition/nodes/0").deepCopy()));
        for (int i = 0; i < mutations.size(); i++) {
            ObjectNode unsafe = frozen.deepCopy();
            mutations.get(i).accept(unsafe);
            assertCode("ETL_UNSAFE_JSON", 400,
                    () -> store.publish(7L, flow, 1L, "publish", ignored -> unsafe));
            assertEquals(0, count("t_etl_flow_version"), "failed publication " + i);
            assertEquals(1, count("t_etl_request"), "failed request key " + i);
            assertEquals(1L, ((Number) store.getFlow(flow).get("revision")).longValue());
            assertJsonEquals(definition, (JsonNode) store.getFlow(flow).get("definition"));
        }

        Map<String, Object> version = store.publish(7L, flow, 1L, "publish", ignored -> frozen);
        Map<String, Object> loaded = store.getVersion(flow, id(version));
        assertJsonEquals(frozen, (JsonNode) loaded.get("snapshot"));
        assertEquals(EtlFileOutputTestSupport.hash(frozen), loaded.get("snapshotHash"));
        assertEquals(EtlHttpFileOutputTestSupport.CANONICAL_URL,
                ((JsonNode) loaded.get("snapshot")).at("/plan/source/url").asText());
        assertEquals(id(version), id(store.publish(7L, flow, 1L, "publish", ignored -> {
            fail("Persisted publication replay must not call the compiler");
            return null;
        })));
        assertEquals(1, count("t_etl_flow_version"));
        assertEquals(2, count("t_etl_request"));
    }

    @ParameterizedTest @ValueSource(ints = {0, 1, 2, 3})
    void allFourCapabilitiesContendForOneRootAndBlockedRequestsRemainRetryable(int holder) {
        List<ObjectNode> snapshots = Arrays.asList(
                EtlFileOutputTestSupport.snapshot(), EtlFileOutputTestSupport.jsonSnapshot(),
                EtlHttpFileOutputTestSupport.snapshot("CSV", "CSV"),
                EtlHttpFileOutputTestSupport.snapshot("NDJSON", "JSON_ARRAY"));
        List<String> flows = new ArrayList<>();
        List<String> versions = new ArrayList<>();
        for (int i = 0; i < snapshots.size(); i++) {
            ObjectNode frozen = snapshots.get(i);
            String flow = id(store.create(7L, "create-" + i, "Capability " + i, "", frozen.get("definition")));
            flows.add(flow);
            versions.add(id(store.publish(7L, flow, 1L, "publish", ignored -> frozen)));
        }
        String target = EtlJdbcCompiler.hash("file-output-root-v1\n" + EtlFileOutputTestSupport.repeat('d'));
        Map<String, Object> admitted = store.createRun(7L, flows.get(holder), versions.get(holder), "run", () -> { });
        String run = id(admitted);
        int requestCount = count("t_etl_request");
        assertEquals(1, count("t_etl_target_lock"));
        assertEquals(target, jdbc.queryForObject("SELECT target_key FROM t_etl_target_lock", String.class));
        assertEquals(run, jdbc.queryForObject("SELECT run_id FROM t_etl_target_lock", String.class));
        assertTrue(store.isTargetLocked(target));
        for (int i = 0; i < snapshots.size(); i++) {
            if (i == holder) continue;
            final int blocked = i;
            assertCode("ETL_TARGET_BUSY", 409, () -> store.createRun(
                    7L, flows.get(blocked), versions.get(blocked), "run", () -> { }));
            assertEquals(1, count("t_etl_run"));
            assertEquals(3, count("t_etl_step_run"));
            assertEquals(1, count("t_etl_target_lock"));
            assertEquals(requestCount, count("t_etl_request"));
        }
        assertEquals(run, id(store.createRun(7L, flows.get(holder), versions.get(holder), "run", () ->
                fail("Persisted run replay must not repeat admission"))));
        assertEquals(requestCount, count("t_etl_request"));

        // Only this freshly created, isolated QUEUED fixture is released; no worker ever ran.
        finishUnstarted(run);
        int runs = 1;
        for (int i = 0; i < snapshots.size(); i++) {
            if (i == holder) continue;
            String retry = id(store.createRun(7L, flows.get(i), versions.get(i), "run", () -> { }));
            runs++;
            assertEquals(runs, count("t_etl_run"));
            assertEquals(runs * 3, count("t_etl_step_run"));
            assertEquals(++requestCount, count("t_etl_request"));
            assertEquals(1, count("t_etl_target_lock"));
            assertEquals(target, jdbc.queryForObject("SELECT target_key FROM t_etl_target_lock", String.class));
            finishUnstarted(retry);
        }
    }

    private void finishUnstarted(String run) {
        assertEquals("QUEUED", store.getRun(run).get("status"));
        store.transitionRun(run, 1L, "QUEUED", "FAILED", NO_WRITE_ATTEMPT_CONFIRMED);
        assertEquals("FAILED", store.getRun(run).get("status"));
        assertEquals(0, count("t_etl_target_lock"));
    }

    private int count(String table) { return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class); }
    private static String id(Map<String, Object> value) { return (String) value.get("id"); }
    private static void assertJsonEquals(JsonNode expected, JsonNode actual) {
        assertEquals(EtlGraphContract.canonical(expected).toString(), EtlGraphContract.canonical(actual).toString());
    }
    private static void assertCode(String code, int status, Runnable action) {
        EtlFlowException failure = assertThrows(EtlFlowException.class, action::run);
        assertEquals(code, failure.getCode());
        assertEquals(status, failure.getStatus());
    }
}

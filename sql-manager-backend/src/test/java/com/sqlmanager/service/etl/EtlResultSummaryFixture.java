package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.function.Executable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.sqlmanager.service.etl.EtlFlowStore.OutcomeEvidence.*;
import static org.junit.jupiter.api.Assertions.*;

/** Real transactions; no workers, source connections, recovery or production fixtures. */
abstract class EtlResultSummaryFixture {
    final ObjectMapper json = new ObjectMapper();
    JdbcDataSource dataSource;
    JdbcTemplate jdbc;
    EtlFlowStore store;
    static final String TARGET = repeat('a', 64);
    static final String NONCE = "result-summary-test-session";

    @BeforeEach
    void initializeSummaryFixture() {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:result-summary-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(dataSource);
        jdbc = new JdbcTemplate(dataSource);
        store = newStore();
    }

    EtlFlowStore newStore() { return new EtlFlowStore(jdbc, new DataSourceTransactionManager(dataSource), json); }

    String runIn(String phase) throws Exception {
        ObjectNode definition = (ObjectNode) json.readTree("{\"protocolVersion\":1,\"nodes\":[{\"id\":\"source\",\"kind\":\"JDBC_SOURCE\",\"config\":{}},{\"id\":\"sink\",\"kind\":\"JDBC_SINK\",\"config\":{}}],\"edges\":[]}");
        String flow = (String) store.create(7L, UUID.randomUUID().toString(), "Summary test", "", definition).get("id");
        String version = (String) store.publish(7L, flow, 1L, "publish", graph -> {
            ObjectNode frozen = json.createObjectNode().put("protocolVersion", 1);
            frozen.set("definition", graph.deepCopy());
            frozen.putArray("connections");
            frozen.putArray("targetKeys").add(repeat('a', 32) + flow.replace("-", ""));
            return frozen;
        }).get("id");
        String run = (String) store.createRun(7L, flow, version, "run", () -> { }).get("id");
        if ("QUEUED".equals(phase)) { return run; }
        store.transitionRun(run, 1L, "QUEUED", "STARTING", NONE);
        if ("STARTING".equals(phase)) { return run; }
        if ("FAILED".equals(phase)) {
            store.transitionRun(run, 2L, "STARTING", "FAILED", NO_WRITE_ATTEMPT_CONFIRMED);
            return run;
        }
        if ("CANCEL_REQUESTED".equals(phase) || "CANCELLED".equals(phase)) {
            store.transitionRun(run, 2L, "STARTING", "CANCEL_REQUESTED", NONE);
            if ("CANCELLED".equals(phase)) {
                store.transitionRun(run, 2L, "CANCEL_REQUESTED", "CANCELLED", NO_WRITE_ATTEMPT_CONFIRMED);
            }
            return run;
        }
        store.transitionRun(run, 2L, "STARTING", "RUNNING", NONE);
        if ("RUNNING".equals(phase)) { return run; }
        if ("COMMIT_OUTCOME_UNKNOWN".equals(phase)) {
            store.transitionRun(run, 2L, "RUNNING", phase, NONE);
            return run;
        }
        store.transitionRun(run, 2L, "RUNNING", "COMMITTING", NONE);
        if ("SUCCEEDED".equals(phase)) {
            store.transitionRun(run, 2L, "COMMITTING", phase, COMMIT_CONFIRMED);
        } else { assertEquals("COMMITTING", phase); }
        return run;
    }

    String hash(String run) { return (String) store.getRun(run).get("snapshotHash"); }
    void record(String run, JsonNode summary) { store.recordResultSummary(run, 2L, hash(run), summary); }
    int summaryCount() { return jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run_result", Integer.class); }
    JsonNode summary(String run) { return (JsonNode) newStore().getRunDetails(run).get("resultSummary"); }

    ObjectNode observation(String state, String code, String target) {
        return json.createObjectNode().put("status", state).put("code", code).put("targetState", target)
                .put("readRows", 7L).put("batchedRows", 5L).put("valueBytes", 32L).put("elapsedMillis", 11L);
    }

    Map<String, List<Map<String, Object>>> controls() {
        Map<String, List<Map<String, Object>>> result = new LinkedHashMap<>();
        for (String table : Arrays.asList("t_etl_flow", "t_etl_flow_version", "t_etl_run", "t_etl_step_run", "t_etl_target_lock", "t_etl_request")) {
            result.put(table, jdbc.queryForList("SELECT * FROM " + table + " ORDER BY id"));
        }
        return result;
    }

    static String repeat(char c, int length) { char[] text = new char[length]; Arrays.fill(text, c); return new String(text); }
    static void assertCode(String code, int status, Executable action) {
        EtlFlowException failure = assertThrows(EtlFlowException.class, action);
        assertEquals(code, failure.getCode());
        assertEquals(status, failure.getStatus());
        assertEquals(code, failure.getMessage());
        assertNull(failure.getCause());
    }
}

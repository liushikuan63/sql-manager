package com.sqlmanager.service.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.service.ProjectAccessService;
import com.sqlmanager.service.etl.EtlFlowStore;
import com.sqlmanager.service.etl.EtlReconcileService;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.sql.Connection;
import java.util.Map;
import java.util.UUID;

import static com.sqlmanager.service.etl.EtlFlowStore.OutcomeEvidence.COMMIT_CONFIRMED;
import static com.sqlmanager.service.etl.EtlFlowStore.OutcomeEvidence.NONE;
import static org.junit.jupiter.api.Assertions.*;

/** H2 management schema only. No worker, destination connection, controller or provider. */
class AiContextStoreTest {
    @Test void liveProjectionUsesStoredResultWithoutReconciliationOrExecutionSideEffects() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:ai-ctx-" + UUID.randomUUID());
        try (Connection keepAlive = ds.getConnection()) {
            new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql"),
                    new ClassPathResource("sql/migration/v8-h2.sql"),
                    new ClassPathResource("sql/migration/v12-h2.sql")).execute(ds);
            JdbcTemplate jdbc = new JdbcTemplate(ds);
            ObjectMapper json = new ObjectMapper();
            EtlFlowStore store = new EtlFlowStore(jdbc, new DataSourceTransactionManager(ds), json);
            EtlReconcileService reports = new EtlReconcileService(jdbc, null, null, store, json);
            AiContextService service = new AiContextService(jdbc, new ProjectAccessService(jdbc), store, reports);
            JsonNode definition = json.readTree("{\"protocolVersion\":1,\"nodes\":[{\"id\":\"source\",\"kind\":\"JDBC_SOURCE\",\"config\":{}},"
                    + "{\"id\":\"sink\",\"kind\":\"JDBC_SINK\",\"config\":{}}],\"edges\":[]}");
            String flow = (String) store.create(7L, "create", "fixture-private", "", definition).get("id");
            String version = (String) store.publish(7L, flow, 1L, "publish", graph -> {
                ObjectNode frozen = json.createObjectNode().put("protocolVersion", 1);
                frozen.set("definition", graph.deepCopy());
                frozen.putArray("connections");
                frozen.putArray("targetKeys").add(flow.replace("-", "") + flow.replace("-", ""));
                return frozen;
            }).get("id");
            String run = (String) store.createRun(7L, flow, version, "run", () -> { }).get("id");
            ObjectNode input = json.createObjectNode().put("runId", run).put("generation", 1)
                    .put("page", "RunMonitor").put("task", "DIAGNOSE").put("locale", "zh-CN").put("includeContext", true);
            assertTrue(service.resolve(7L, "DBA", input).get("restricted").asBoolean());
            store.transitionRun(run, 1L, "QUEUED", "STARTING", NONE);
            assertEquals("AI_CONFLICT", assertThrows(IllegalArgumentException.class,
                    () -> service.resolve(7L, "DBA", input)).getMessage());
            store.transitionRun(run, 2L, "STARTING", "RUNNING", NONE);
            store.transitionRun(run, 2L, "RUNNING", "COMMITTING", NONE);
            store.transitionRun(run, 2L, "COMMITTING", "SUCCEEDED", COMMIT_CONFIRMED);
            input.put("generation", 2);
            assertTrue(service.resolve(7L, "DBA", input).get("restricted").asBoolean());
            String hash = (String) store.getRun(run).get("snapshotHash");
            store.recordResultSummary(run, 2L, hash, json.createObjectNode().put("status", "SUCCEEDED")
                    .put("targetState", "COMMITTED").put("code", "NONE").put("readRows", 7L).put("batchedRows", 5L)
                    .put("valueBytes", 32L).put("elapsedMillis", 11L));
            Map<String,Object> before = store.getRun(run);
            ObjectNode read = service.resolve(7L, "DBA", input);
            assertFalse(read.get("restricted").asBoolean());
            assertFalse(read.toString().contains("fixture-private"));
            JsonNode summary = json.readTree(read.get("context").asText());
            assertEquals(7, summary.get("readRows").asInt());
            assertEquals(5, summary.get("writtenRows").asInt());
            assertFalse(summary.has("rejectedRows"));
            assertNull(reports.getReport(run));
            reports.reconcileRun(run);
            Map<String,Object> saved = reports.getReport(run);
            assertNotNull(saved);
            read = service.resolve(7L, "DBA", input);
            assertEquals("INCOMPLETE", saved.get("status"));
            assertTrue(read.get("restricted").asBoolean());
            assertEquals("", read.get("context").asText());
            assertTrue(read.get("localAdvice").asText().length() > 0);
            boolean localCoverage = false;
            for (JsonNode fact : read.get("facts")) {
                if ("report.coverageMode".equals(fact.path("source").asText())) {
                    assertEquals("COUNTERS_ONLY", fact.get("value").asText());
                    localCoverage = true;
                }
            }
            assertTrue(localCoverage, "incomplete counters are local evidence, not provider context");
            assertEquals(before, store.getRun(run));
            assertEquals(saved, reports.getReport(run));
            assertFalse(keepAlive.isClosed());
        }
    }
}

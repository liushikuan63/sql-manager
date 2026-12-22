package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sqlmanager.config.TestExecutionGate;
import com.sqlmanager.controller.EtlRunController;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.mapper.DataSourceMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;

import static com.sqlmanager.service.etl.EtlFlowStore.OutcomeEvidence.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class EtlRunFactsTest extends EtlResultSummaryFixture {
    private EtlReconcileService service;

    @BeforeEach void reports() {
        jdbc.execute("CREATE TABLE IF NOT EXISTS t_etl_reconcile_report (run_id VARCHAR(64) PRIMARY KEY, "
                + "source_count BIGINT NOT NULL, target_count BIGINT NOT NULL, reject_count BIGINT NOT NULL, "
                + "diff_count BIGINT NOT NULL, status VARCHAR(32) NOT NULL, detail_json TEXT, created_at TIMESTAMP NOT NULL)");
        service = new EtlReconcileService(jdbc, null, null, newStore(), json);
    }

    @ParameterizedTest @ValueSource(strings = {"QUEUED", "STARTING", "RUNNING", "COMMITTING", "CANCEL_REQUESTED", "COMMIT_OUTCOME_UNKNOWN", "PARTIALLY_COMMITTED"})
    void reconciliationPostRejectsUnsettledRunsBeforeInspectingEndpoints(String phase) throws Exception {
        boolean partial = "PARTIALLY_COMMITTED".equals(phase);
        String run = runIn(partial ? "COMMITTING" : phase);
        if (partial) {
            // Seed just the persisted parent state; multi-sink settlement is covered by EtlFlowStoreTest.
            assertEquals(1, jdbc.update("UPDATE t_etl_run SET status=? WHERE id=? AND status='COMMITTING'", phase, run));
            assertEquals(phase, store.getRunFacts(run).get("status"));
        }
        EtlRunController controller = new EtlRunController(null, null, TestExecutionGate.ready(), null);
        EtlFlowStore observed = org.mockito.Mockito.spy(newStore());
        controller.setReconcileService(new EtlReconcileService(jdbc, null, null, observed, json));
        MockMvcBuilders.standaloneSetup(controller).build()
                .perform(post("/etl/runs/{id}/reconciliation", run).requestAttr("role", "DBA").requestAttr("userId", 7L))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.message").value("ETL_RECONCILE_CONFLICT"));
        org.mockito.Mockito.verify(observed, org.mockito.Mockito.never()).getVersion(
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString());
        assertNull(service.getReport(run));
    }

    @ParameterizedTest @ValueSource(strings = {"QUEUED", "RUNNING"})
    void reconciliationLateActiveReaderCannotReplaceTheWinningTerminalReport(String phase) throws Exception {
        String run = runIn(phase);
        EtlFlowStore late = new EtlFlowStore(jdbc, new DataSourceTransactionManager(dataSource), json) {
            @Override public Map<String, Object> getRunFacts(String id) {
                Map<String, Object> stale = super.getRunFacts(id);
                assertEquals(phase, stale.get("status"));
                if ("QUEUED".equals(phase)) {
                    store.transitionRun(id, 1L, "QUEUED", "STARTING", NONE);
                    store.transitionRun(id, 2L, "STARTING", "RUNNING", NONE);
                }
                store.transitionRun(id, 2L, "RUNNING", "COMMITTING", NONE);
                store.transitionRun(id, 2L, "COMMITTING", "SUCCEEDED", COMMIT_CONFIRMED);
                record(id, observation("SUCCEEDED", "NONE", "COMMITTED"));
                assertEquals(7L, service.reconcileRun(id).get("sourceCount"));
                return stale;
            }
        };
        EtlReconcileService delayed = new EtlReconcileService(jdbc, null, null, late, json);
        EtlFlowException conflict = null;
        try { delayed.reconcileRun(run); } catch (EtlFlowException ex) { conflict = ex; }
        assertEquals(7L, jdbc.queryForObject("SELECT source_count FROM t_etl_reconcile_report WHERE run_id=?", Long.class, run));
        assertEquals(2L, service.getReport(run).get("executionGeneration"));
        assertEquals(7L, service.getReport(run).get("sourceCount"));
        assertNotNull(conflict);
        assertEquals(409, conflict.getStatus());
        assertEquals("ETL_RECONCILE_CONFLICT", conflict.getCode());
    }

    @ParameterizedTest @ValueSource(strings = {"generation", "status", "hash"})
    void reconciliationRechecksTheParentOnlyAfterTheScan(String drift) throws Exception {
        String run = runIn("SUCCEEDED");
        record(run, observation("SUCCEEDED", "NONE", "COMMITTED"));
        assertEquals(7L, service.reconcileRun(run).get("sourceCount"));
        String prior = jdbc.queryForObject("SELECT detail_json FROM t_etl_reconcile_report WHERE run_id=?", String.class, run);
        ObjectMapper onPublish = new ObjectMapper() {
            @Override public String writeValueAsString(Object data) throws com.fasterxml.jackson.core.JsonProcessingException {
                String encoded = super.writeValueAsString(data);
                assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
                String hash = hash(run);
                assertEquals(1, jdbc.update("UPDATE t_etl_run SET execution_generation=?,status=?,snapshot_hash=? "
                                + "WHERE id=? AND execution_generation=2 AND status='SUCCEEDED' AND snapshot_hash=?",
                        "generation".equals(drift) ? 3 : 2, "status".equals(drift) ? "FAILED" : "SUCCEEDED",
                        "hash".equals(drift) ? EtlJdbcCompiler.hash("changed") : hash, run, hash));
                return encoded;
            }
        };
        EtlReconcileService delayed = new EtlReconcileService(jdbc, null, null, newStore(), onPublish);
        assertCode("ETL_RECONCILE_CONFLICT", 409, () -> delayed.reconcileRun(run));
        assertEquals(prior, jdbc.queryForObject("SELECT detail_json FROM t_etl_reconcile_report WHERE run_id=?", String.class, run));
        assertNull(service.getReport(run));
    }

    @Test void missingResultIsNotZeroEvenOnSuccess() throws Exception {
        String run = runIn("SUCCEEDED");
        Map<String, Object> immediate = service.reconcileRun(run);
        for (Map<String, Object> report : Arrays.asList(immediate, service.getReport(run))) {
            assertEquals("INCOMPLETE", report.get("status"));
            for (String key : Arrays.asList("sourceCount", "targetCount", "rejectCount", "diffCount")) {
                assertNull(report.get(key), key);
            }
            assertNull(((Map<?, ?>) report.get("detail")).get("readRows"));
        }
    }

    @ParameterizedTest @ValueSource(ints = {0, 2})
    void confirmedRejectCountSurvivesReload(int rejected) {
        ObjectNode snapshot = EtlRejectSnapshotContractTest.snapshot();
        String run = successfulRun(snapshot);
        String hash = hash(run);
        EtlRejectArtifactContract.Plan plan = EtlRejectSnapshotContract.derive(snapshot, run, 2L, hash);
        ObjectNode descriptor = plan.identity().put("rowCount", rejected).put("sizeBytes", rejected * 32)
                .put("sha256", EtlJdbcCompiler.hash(rejected == 0 ? "" : "fixture"));
        seedReject(run, plan, "CONFIRMED", descriptor);
        record(run, observation("SUCCEEDED", "NONE", "COMMITTED").put("readRows", 5 + rejected));
        Map<String, Object> immediate = service.reconcileRun(run);
        for (Map<String, Object> report : Arrays.asList(immediate, service.getReport(run))) {
            assertEquals(5L + rejected, report.get("sourceCount"));
            assertEquals(5L, report.get("targetCount"));
            assertEquals((long) rejected, report.get("rejectCount"));
            assertEquals(0L, report.get("counterGap"));
            assertEquals("COUNTER_ONLY", report.get("status"));
            assertEquals(false, report.get("matched"));
            assertNull(report.get("exactDiffCount"));
        }
    }

    @Test void timeoutIsNotACommitAndOnlyUnambiguousScheduleIsProjected() throws Exception {
        String run = runIn("FAILED");
        record(run, observation("FAILED", "TIMEOUT", "ROLLED_BACK"));
        String schedule = UUID.randomUUID().toString();
        String slot = "INSERT INTO t_etl_schedule_slot (id,schedule_id,slot_key,planned_at_utc,local_planned_at,"
                + "status,run_id,create_time,update_time) VALUES (?,?,?,CURRENT_TIMESTAMP,'now',?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)";
        jdbc.update(slot, UUID.randomUUID().toString(), schedule, "slot", "TRIGGERED", run);
        jdbc.update(slot, UUID.randomUUID().toString(), UUID.randomUUID().toString(), "skipped", "SKIPPED", run);
        Map<String, Object> facts = newStore().getRunFacts(run);
        assertTrue(facts.entrySet().containsAll(store.getRun(run).entrySet()));
        assertEquals(schedule, facts.get("scheduleId"));
        assertEquals("TIMEOUT", facts.get("errorCode"));
        assertEquals(7L, facts.get("readRows"));
        assertEquals(11L, facts.get("durationMs"));
        assertFalse(facts.containsKey("writtenRows"));
        assertFalse(facts.containsKey("rejectedRows"));
        assertFalse(facts.containsKey("slaThresholdMs"));
        assertThrows(UnsupportedOperationException.class, () -> facts.put("writtenRows", 5L));
        for (Map<String, Object> report : Arrays.asList(service.reconcileRun(run), service.getReport(run))) {
            assertEquals("INCOMPLETE", report.get("status"));
            assertEquals(7L, report.get("sourceCount"));
            assertNull(report.get("targetCount"));
            assertNull(report.get("counterGap"));
        }
        jdbc.update(slot, UUID.randomUUID().toString(), UUID.randomUUID().toString(), "conflict", "TRIGGERED", run);
        assertFalse(store.getRunFacts(run).containsKey("scheduleId"));
    }

    @Test void generationAndSnapshotFenceBothTheCountersAndTheDurableReport() {
        ObjectNode snapshot = EtlRejectSnapshotContractTest.snapshot();
        String run = successfulRun(snapshot);
        String hash = hash(run);
        EtlRejectArtifactContract.Plan plan = EtlRejectSnapshotContract.derive(snapshot, run, 2L, hash);
        seedReject(run, plan, "CONFIRMED", plan.identity().put("rowCount", 2).put("sizeBytes", 64)
                .put("sha256", EtlJdbcCompiler.hash("fixture")));
        record(run, observation("SUCCEEDED", "NONE", "COMMITTED"));
        assertEquals(2L, service.reconcileRun(run).get("executionGeneration"));
        assertEquals(2L, service.getReport(run).get("rejectCount"));
        assertEquals(2L, jdbc.queryForObject("SELECT execution_generation FROM t_etl_run WHERE id=?", Long.class, run));
        assertEquals(1, jdbc.update("UPDATE t_etl_run SET execution_generation=3 WHERE id=? AND execution_generation=2", run));
        assertNull(service.getReport(run));
        Map<String, Object> next = newStore().getRunFacts(run);
        for (String key : Arrays.asList("readRows", "writtenRows", "rejectedRows", "errorCode", "durationMs")) {
            assertFalse(next.containsKey(key), key);
        }
        assertEquals("INCOMPLETE", service.reconcileRun(run).get("status"));
        assertNull(service.getReport(run).get("sourceCount"));
        assertEquals(hash, jdbc.queryForObject("SELECT snapshot_hash FROM t_etl_run_result WHERE id=?", String.class, run));
        assertEquals(1, jdbc.update("UPDATE t_etl_run_result SET execution_generation=3, snapshot_hash=? WHERE id=? AND snapshot_hash=?",
                EtlJdbcCompiler.hash("other"), run, hash));
        assertFalse(store.getRunFacts(run).containsKey("readRows"));
    }

    @ParameterizedTest @ValueSource(strings = {"UNKNOWN", "NOT_PUBLISHED"})
    void unconfirmedArtifactDoesNotTurnIntoADiagnosticZero(String status) {
        ObjectNode snapshot = EtlRejectSnapshotContractTest.snapshot();
        String run = successfulRun(snapshot);
        EtlRejectArtifactContract.Plan plan = EtlRejectSnapshotContract.derive(snapshot, run, 2L, hash(run));
        seedReject(run, plan, status, null);
        store.recordResultObservation(run, 2L, hash(run), observation("SUCCEEDED", "NONE", "COMMITTED")
                .put("readRows", 5), diagnostics(snapshot, 5, 5));
        assertFalse(store.getRunFacts(run).containsKey("rejectedRows"));
        assertEquals("INCOMPLETE", service.reconcileRun(run).get("status"));
        assertNull(service.getReport(run).get("rejectCount"));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void queryUsesResultSetCountersNeverUnderlyingTablesOrConservationAfterFilter(boolean filter) {
        ObjectNode snapshot = querySnapshot(filter);
        String run = successfulRun(snapshot);
        int input = filter ? 7 : 0;
        int output = filter ? 5 : 0;
        store.recordResultObservation(run, 2L, hash(run), observation("SUCCEEDED", "NONE", "COMMITTED")
                .put("readRows", input).put("batchedRows", output), diagnostics(snapshot, input, output));
        DataSourceMapper mapper = mock(DataSourceMapper.class);
        JdbcConnectionFactory connections = mock(JdbcConnectionFactory.class);
        EtlReconcileService active = new EtlReconcileService(jdbc, mapper, connections, newStore(), json);
        for (Map<String, Object> report : Arrays.asList(active.reconcileRun(run), active.getReport(run))) {
            assertEquals(filter ? "INCOMPLETE" : "COUNTER_ONLY", report.get("status"));
            assertEquals((long) input, report.get("sourceCount"));
            assertEquals((long) output, report.get("targetCount"));
            assertEquals(0L, report.get("rejectCount"));
            assertEquals(filter ? null : Long.valueOf(0), report.get("counterGap"));
            assertEquals(!filter, ((Map<?, ?>) report.get("detail")).get("counterApplicable"));
            assertFalse((boolean) report.get("matched"));
        }
        verifyNoInteractions(mapper, connections);
    }

    @Test void partialTablesAndNonEquivalentWritesNeverImplyFullTableParity() {
        ObjectNode snapshot = json.createObjectNode();
        ObjectNode plan = snapshot.putObject("plan");
        ObjectNode source = plan.putObject("source");
        plan.putObject("sink");
        ObjectNode budget = plan.putObject("budgets").put("writeMode", "INSERT");
        ObjectNode step = plan.putArray("steps").addObject().put("kind", "NULL_POLICY");
        assertTrue(EtlRunFacts.countersApplicable(snapshot));
        assertTrue(EtlRunFacts.completeTableInput(snapshot));
        source.put("whereCondition", "id > 0");
        assertFalse(EtlRunFacts.completeTableInput(snapshot));
        source.put("whereCondition", "").put("watermarkMode", "APPEND_ONLY");
        assertFalse(EtlRunFacts.completeTableInput(snapshot));
        assertTrue(EtlRunFacts.countersApplicable(snapshot));
        for (String write : Arrays.asList("UPSERT", "DELETE_MARKED")) {
            budget.put("writeMode", write);
            assertFalse(EtlRunFacts.countersApplicable(snapshot), write);
        }
        budget.put("writeMode", "INSERT");
        for (String kind : Arrays.asList("FILTER", "UNNEST", "DEDUP", "GROUP_BY", "JOIN", "NEW_OPERATOR")) {
            step.put("kind", kind);
            assertFalse(EtlRunFacts.countersApplicable(snapshot), kind);
        }
        step.put("kind", "ASSERT").putObject("config").putObject("quality").put("action", "DROP");
        assertFalse(EtlRunFacts.countersApplicable(snapshot));
    }

    @Test void checksumFlagDoesNotMeasureTwentyChangedRowsAndSampleIsNotFull() throws Exception {
        try (Connection src = dataSource.getConnection(); Connection dst = dataSource.getConnection();
             Statement sql = src.createStatement()) {
            sql.execute("CREATE TABLE fact_src(id INT PRIMARY KEY, amount INT)");
            sql.execute("CREATE TABLE fact_dst(id INT PRIMARY KEY, amount INT)");
            sql.execute("INSERT INTO fact_src SELECT X,X FROM SYSTEM_RANGE(1,100)");
            sql.execute("INSERT INTO fact_dst SELECT X,CASE WHEN X<=20 THEN -X ELSE X END FROM SYSTEM_RANGE(1,100)");
            assertEquals(20, jdbc.queryForObject("SELECT COUNT(*) FROM fact_src s JOIN fact_dst d ON s.id=d.id "
                    + "WHERE s.amount<>d.amount", Integer.class));
            Map<String, Object> checksum = service.reconcileConnections("check", src, "fact_src", dst, "fact_dst", 0L, 100);
            for (Map<String, Object> report : Arrays.asList(checksum, service.getReport("check"))) {
                assertEquals("MISMATCH", report.get("status"));
                assertEquals(100L, report.get("sourceCount"));
                assertEquals(100L, report.get("targetCount"));
                assertEquals(0L, report.get("rowCountDelta"));
                assertEquals(false, report.get("checksumMatched"));
                assertEquals("CHECKSUM_INDICATOR", report.get("diffCountKind"));
                assertNull(report.get("exactDiffCount"));
            }
            for (int limit : new int[]{10, 100}) {
                Map<String, Object> rows = service.runStandaloneOnConnections(src, null, "fact_src", "fact_src",
                        dst, null, "fact_dst", "fact_dst", "id", limit);
                for (Map<String, Object> report : Arrays.asList(rows, service.getReport((String) rows.get("jobId")))) {
                    assertEquals(limit == 100 ? Long.valueOf(20) : null, report.get("exactDiffCount"));
                    assertEquals(limit == 100 ? null : Long.valueOf(10), report.get("sampleDiffCount"));
                    assertEquals(0L, report.get("rowCountDelta"));
                }
            }
            Map<String, Object> bounded = service.reconcileConnections("bounded", src, "fact_src", dst, "fact_dst", 0L, 10);
            assertEquals("INCOMPLETE", bounded.get("status"));
            assertNull(bounded.get("checksumMatched"));
            assertNull(bounded.get("diffCount"));
            sql.execute("INSERT INTO fact_dst VALUES(101,101),(102,102)");
            Map<String, Object> different = service.reconcileConnections("counts", src, "fact_src", dst, "fact_dst", 0L, 100);
            assertEquals(2L, different.get("rowCountDelta"));
            assertNull(different.get("checksumMatched"));
            assertNull(different.get("exactDiffCount"));
        }
    }

    @Test void oldZeroFallbackAndChecksumMarkerAreNotMeasurements() {
        String insert = "INSERT INTO t_etl_reconcile_report VALUES (?,?,?,?,?,?,?,CURRENT_TIMESTAMP)";
        jdbc.update(insert, "legacy", 0, 0, 0, 0, "INCOMPLETE",
                "{\"mode\":\"COUNTER_BASED\",\"metricsPresent\":false,\"readRows\":0,\"writtenRows\":0,\"rejectCount\":0}");
        Map<String, Object> legacy = service.getReport("legacy");
        for (String key : Arrays.asList("sourceCount", "targetCount", "rejectCount", "diffCount")) assertNull(legacy.get(key));
        assertNull(((Map<?, ?>) legacy.get("detail")).get("readRows"));
        jdbc.update(insert, "old-check", 100, 100, 0, 1, "MISMATCH",
                "{\"mode\":\"JDBC_TABLE_CHECKSUM\",\"scanComplete\":true,\"coverageMode\":\"FULL\",\"checksumMatched\":false}");
        Map<String, Object> old = service.getReport("old-check");
        assertEquals("CHECKSUM_INDICATOR", old.get("diffCountKind"));
        assertEquals(false, old.get("checksumMatched"));
        assertNull(old.get("exactDiffCount"));
        assertNull(old.get("rejectCount"));
    }

    private ObjectNode diagnostics(ObjectNode snapshot, int input, int output) {
        ObjectNode facts = json.createObjectNode().put("version", EtlNodeDiagnostics.VERSION).put("eventsTruncated", false);
        facts.putArray("events");
        ArrayNode nodes = facts.putArray("nodes");
        for (JsonNode node : snapshot.at("/definition/nodes")) {
            String kind = node.path("kind").asText();
            int read = kind.endsWith("_SINK") ? output : input;
            int dropped = "FILTER".equals(kind) ? input - output : 0;
            nodes.addObject().put("nodeId", node.path("id").asText()).put("kind", kind)
                    .put("input", read).put("output", read - dropped).put("dropped", dropped).put("rejected", 0).putNull("error");
        }
        return facts;
    }

    /** A fully validated v2 query plan. Only the frozen metadata is synthetic, not the store. */
    private ObjectNode querySnapshot(boolean filter) {
        ObjectNode snapshot = EtlFileOutputTestSupport.snapshot().put("capabilityVersion", "jdbc-query-chain-v1");
        ObjectNode graph = (ObjectNode) snapshot.get("definition");
        String sql = "SELECT id FROM orders WHERE id > 0";
        ((ObjectNode) graph.at("/nodes/0")).put("kind", "JDBC_SOURCE").putObject("config")
                .put("sourceMode", "QUERY").put("querySql", sql).put("dataSourceId", 1);
        if (filter) ((ObjectNode) graph.at("/nodes/1")).put("kind", "FILTER").putObject("config")
                .putObject("predicate").put("op", "GE").put("field", "id").put("value", 3);
        ((ObjectNode) graph.at("/nodes/2")).put("kind", "JDBC_SINK").putObject("config")
                .put("dataSourceId", 1).put("schema", "public").put("table", "result");
        ObjectNode plan = (ObjectNode) snapshot.get("plan");
        JsonNode budgets = EtlChainContract.validate(graph).at("/nodes/2/config");
        plan.set("budgets", budgets);
        ObjectNode source = plan.putObject("source").put("nodeId", "file").put("connectionId", 1)
                .put("sourceMode", "QUERY").put("querySql", sql).put("dialect", "POSTGRESQL")
                .put("catalog", "test").put("schema", "public").put("serverMajorVersion", 16)
                .put("configurationHash", TARGET).put("serverIdentity", TARGET).put("driverName", "test").put("driverVersion", "1")
                .put("queryHash", EtlJdbcCompiler.hash(QuerySqlContract.validate(sql).normalizedSql))
                .put("parameterSchemaHash", EtlJdbcCompiler.hash("[]"));
        source.putArray("parameterSchema");
        source.putArray("parameterOrder");
        source.set("queryBudget", EtlJdbcCompiler.queryBudget(budgets));
        source.putArray("columns").addObject().put("name", "id").put("type", "INT64").put("typeName", "int8")
                .put("sqlType", java.sql.Types.BIGINT).put("precision", 19).put("scale", 0).put("nullable", false)
                .put("autoIncrement", false).put("generated", false).put("defaultPresent", false).put("unsigned", false);
        source.put("outputSchemaHash", EtlJdbcCompiler.hash(EtlGraphContract.canonical(source.get("columns")).toString()));
        plan.putObject("sink").put("nodeId", "sink").put("connectionId", 1).put("configurationHash", TARGET)
                .put("dialect", "POSTGRESQL").put("schema", "public").put("table", "result").put("tableIdentity", TARGET);
        ObjectNode derived = EtlChainPlanner.compile(graph, source);
        plan.set("steps", derived.get("steps"));
        plan.set("outputFields", derived.get("outputFields"));
        plan.set("mappings", EtlChainPlanner.identityMappings(derived.get("outputFields")));
        snapshot.putArray("connections").addObject().put("id", 1).put("configurationHash", TARGET).put("credentialRef", "datasource:1");
        snapshot.putArray("targetKeys").add(TARGET);
        EtlChainPlanner.validateSnapshot(snapshot);
        return snapshot;
    }

    private String successfulRun(ObjectNode snapshot) {
        String flow = (String) store.create(7L, UUID.randomUUID().toString(), "Facts", "", snapshot.get("definition")).get("id");
        String version = (String) store.publish(7L, flow, 1L, "publish", graph -> snapshot.deepCopy()).get("id");
        String run = (String) store.createRun(7L, flow, version, "run", () -> { }).get("id");
        store.transitionRun(run, 1L, "QUEUED", "STARTING", NONE);
        store.transitionRun(run, 2L, "STARTING", "RUNNING", NONE);
        store.transitionRun(run, 2L, "RUNNING", "COMMITTING", NONE);
        store.transitionRun(run, 2L, "COMMITTING", "SUCCEEDED", COMMIT_CONFIRMED);
        return run;
    }

    private void seedReject(String run, EtlRejectArtifactContract.Plan plan, String status, ObjectNode descriptor) {
        ObjectNode observed = EtlRejectArtifactContractTest.value(status, descriptor);
        jdbc.update("INSERT INTO t_etl_run_reject (id,execution_generation,snapshot_hash,plan_hash,observation_json,create_time) "
                        + "VALUES(?,?,?,?,?,CURRENT_TIMESTAMP)", run, 2L, hash(run), plan.storageBindingHash(), observed.toString());
    }
}

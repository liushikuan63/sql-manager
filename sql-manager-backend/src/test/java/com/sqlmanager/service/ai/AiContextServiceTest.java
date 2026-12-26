package com.sqlmanager.service.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.service.ProjectAccessService;
import com.sqlmanager.service.etl.EtlFlowStore;
import com.sqlmanager.service.etl.EtlReconcileService;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Real in-memory membership, ownership and delivery queries; no endpoint or model credentials. */
class AiContextServiceTest {
    private static final String FLOW = UUID.randomUUID().toString();
    private static final String RUN = UUID.randomUUID().toString();
    private static final String GLOBAL = UUID.randomUUID().toString();
    private static final String HASH = String.join("", java.util.Collections.nCopies(64, "a"));
    private static final String PRIVATE = "SYNTHETIC_PRIVATE";
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    private final EtlFlowStore runs = mock(EtlFlowStore.class);
    private final EtlReconcileService reports = mock(EtlReconcileService.class);
    private final Map<String, Object> facts = new HashMap<>();
    private final Map<String, Object> details = new HashMap<>();
    private AiContextService service;
    private JdbcTemplate jdbc;
    private Connection connection;

    @BeforeEach void setUp() throws SQLException {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID());
        connection = ds.getConnection();
        jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE t_migration_project (id BIGINT PRIMARY KEY,deleted INT)");
        jdbc.execute("CREATE TABLE t_project_member (id BIGINT,project_id BIGINT,user_id BIGINT,role VARCHAR,revision BIGINT,deleted INT)");
        jdbc.execute("CREATE TABLE t_etl_flow (id VARCHAR PRIMARY KEY,revision BIGINT)");
        jdbc.execute("CREATE TABLE t_etl_flow_project (flow_id VARCHAR,project_id BIGINT,revision BIGINT)");
        jdbc.execute("CREATE TABLE t_etl_run (id VARCHAR PRIMARY KEY,flow_id VARCHAR,execution_generation BIGINT,snapshot_hash VARCHAR,status VARCHAR)");
        jdbc.execute("CREATE TABLE etl_alert_delivery_log (id VARCHAR,run_id VARCHAR,status VARCHAR,error_message VARCHAR)");
        jdbc.execute("CREATE TABLE t_etl_target_lock (run_id VARCHAR,execution_generation BIGINT,target_key VARCHAR)");
        jdbc.execute("CREATE TABLE t_etl_run_evidence (run_id VARCHAR,execution_generation BIGINT,snapshot_hash VARCHAR,"
                + "target_key VARCHAR,phase VARCHAR,adapter VARCHAR,verdict_class VARCHAR)");
        jdbc.update("INSERT INTO t_migration_project VALUES (401,0),(402,0),(403,1)");
        jdbc.update("INSERT INTO t_project_member VALUES (1,401,51,'EDITOR',2,0),(2,401,52,'VIEWER',1,0),(3,402,54,'OWNER',1,0)");
        jdbc.update("INSERT INTO t_etl_flow VALUES (?,9),(?,3)", FLOW, GLOBAL);
        jdbc.update("INSERT INTO t_etl_flow_project VALUES (?,401,2)", FLOW);
        jdbc.update("INSERT INTO t_etl_run VALUES (?,?,7,?,'SUCCEEDED')", RUN, FLOW, HASH);
        service = new AiContextService(jdbc, new ProjectAccessService(jdbc), runs, reports);
        facts.put("id", RUN); facts.put("flowId", FLOW); facts.put("executionGeneration", 7L);
        facts.put("snapshotHash", HASH); facts.put("status", "SUCCEEDED"); facts.put("versionNo", 3L);
        facts.put("readRows", 100L); facts.put("writtenRows", 98L); facts.put("rejectedRows", 2L);
        facts.put("errorCode", "NONE"); facts.put("durationMs", 1000L); facts.put("parameters", PRIVATE);
        details.putAll(facts);
        details.put("resultSummary", JSON.objectNode().put("targetState", "COMMITTED").put("batchedRows", 987654));
        details.put("diagnostics", PRIVATE); details.put("logs", PRIVATE);
        when(runs.getRunFacts(RUN)).thenReturn(facts);
        when(runs.getRunDetails(RUN)).thenReturn(details);
    }

    @AfterEach void close() throws SQLException { connection.close(); }

    private ObjectNode page(String page, String task) {
        return JSON.objectNode().put("page", page).put("task", task).put("locale", "en-US")
                .put("question", PRIVATE).put("includeContext", true);
    }

    private ObjectNode run() { return page("RunMonitor", "DIAGNOSE").put("runId", RUN).put("generation", 7L); }
    private ObjectNode flow() { return page("FlowDesigner", "WORKFLOW").put("flowId", FLOW).put("revision", 9); }
    private ObjectNode resolve(ObjectNode in) { return service.resolve(51L, "DBA", in); }
    private void denied(long user, String role, ObjectNode in, String error) {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> service.resolve(user, role, in));
        assertEquals(error, ex.getMessage()); assertNull(ex.getCause());
    }
    private void status(String status, String target) {
        facts.put("status", status); details.put("status", status);
        details.put("resultSummary", JSON.objectNode().put("targetState", target));
        assertEquals(1, jdbc.update("UPDATE t_etl_run SET status=? WHERE id=?", status, RUN));
    }
    private String value(ObjectNode result, String source) {
        for (JsonNode fact : result.path("facts")) {
            if (source.equals(fact.path("source").asText())) return fact.get("value").textValue();
        }
        return null;
    }

    @Test void pageAndRoleMatrixWithoutObjectData() {
        String[] shared = {"Dashboard", "ProjectList", "ProjectDetail", "FlowList", "FlowDesigner", "RunMonitor",
                "ScheduleList", "ValidationStandalone", "ValidationReport", "TypeMapping", "SqlWorkbench",
                "SchemaGovernance", "AlertCenter", "SystemConfig", "AssetList"};
        String[] operators = {"DataSource", "ProjectWizard", "FlowCreate"};
        String[] admins = {"Observability", "JdbcDriverManagement", "UserManagement", "SecretList", "AuditLog"};
        assertEquals(23, shared.length + operators.length + admins.length);
        for (String role : Arrays.asList("ADMIN", "DBA", "VIEWER")) {
            for (String route : shared) {
                ObjectNode result = service.resolve(51L, role, page(route, "HELP"));
                assertEquals("", result.get("context").asText());
                assertTrue(result.get("warnings").size() > 0, route);
                assertFalse(result.has("projectId"));
            }
            for (String route : operators) {
                if (role.equals("VIEWER")) denied(51L, role, page(route, "HELP"), "AI_FORBIDDEN");
                else assertNotNull(service.resolve(51L, role, page(route, "HELP")));
            }
            for (String route : admins) {
                if (role.equals("ADMIN")) assertNotNull(service.resolve(51L, role, page(route, "HELP")));
                else denied(51L, role, page(route, "HELP"), "AI_FORBIDDEN");
            }
        }
        for (String route : Arrays.asList("Login", "IdentityRecovery", "NotFound", "Unknown")) {
            denied(51L, "ADMIN", page(route, "HELP"), "AI_INVALID_REQUEST");
        }
        denied(0, "ADMIN", page("Dashboard", "HELP"), "AI_FORBIDDEN");
        denied(51, "admin", page("Dashboard", "HELP"), "AI_FORBIDDEN");
        verifyNoInteractions(runs, reports);
    }

    @Test void tasksArePageBoundAndReadOnlySqlAcceptsViewerButNotRawDialect() {
        for (String route : Arrays.asList("RunMonitor", "FlowDesigner", "AlertCenter", "ScheduleList", "Observability")) {
            assertNotNull(service.resolve(51L, "ADMIN", page(route, "DIAGNOSE")));
        }
        for (String route : Arrays.asList("TypeMapping", "SchemaGovernance")) assertNotNull(resolve(page(route, "SCHEMA")));
        assertNotNull(resolve(page("FlowCreate", "WORKFLOW")));
        denied(51, "VIEWER", flow(), "AI_FORBIDDEN");
        denied(51, "DBA", page("FlowDesigner", "SQL"), "AI_INVALID_REQUEST");
        denied(51, "ADMIN", page("Dashboard", "DIAGNOSE"), "AI_INVALID_REQUEST");
        denied(51, "ADMIN", page("SqlWorkbench", "EXECUTE"), "AI_INVALID_REQUEST");
        ObjectNode sql = page("SqlWorkbench", "SQL").put("dialect", "mysql").put("projectId", 401L);
        assertTrue(service.resolve(52L, "VIEWER", sql).path("context").asText().contains("MYSQL"));
        assertEquals("", resolve(sql.put("includeContext", false)).path("context").asText());
        denied(51, "DBA", sql.put("dialect", PRIVATE), "AI_INVALID_REQUEST");
        verifyNoInteractions(runs, reports);
    }

    @Test void invalidTypesOrForeignReferencesNeverReadRun() {
        for (ObjectNode in : Arrays.asList(run().put("generation", 0), run().put("generation", 7.1),
                run().put("runId", PRIVATE), run().put("projectId", "401"), run().putNull("flowId"),
                run().put("locale", PRIVATE), run().put("includeContext", "true"), run().put("page", "SqlWorkbench").put("task", "HELP"),
                page("Dashboard", "HELP").put("generation", 1), page("FlowDesigner", "HELP").put("revision", 2),
                page("FlowDesigner", "HELP").put("flowId", FLOW), page("RunMonitor", "HELP").put("runId", RUN))) {
            denied(51, "DBA", in, "AI_INVALID_REQUEST");
        }
        verifyNoInteractions(runs, reports);
    }

    @Test void mismatchedOrUnauthorizedScopeRejectedEvenWithConsentOffAndForGlobalAdmin() {
        denied(51, "ADMIN", run().put("projectId", 402), "AI_FORBIDDEN");
        denied(51, "DBA", run().put("flowId", GLOBAL), "AI_FORBIDDEN");
        denied(54, "DBA", run().put("includeContext", false), "AI_FORBIDDEN");
        denied(51, "VIEWER", run(), "AI_FORBIDDEN");
        denied(51, "ADMIN", run().put("runId", UUID.randomUUID().toString()), "AI_FORBIDDEN");
        denied(51, "ADMIN", page("ProjectDetail", "HELP").put("projectId", 403), "AI_FORBIDDEN");
        denied(51, "DBA", flow().put("flowId", GLOBAL).put("revision", 3).put("projectId", 401), "AI_FORBIDDEN");
        denied(51, "VIEWER", flow().put("flowId", GLOBAL).put("task", "HELP").put("revision", 3), "AI_FORBIDDEN");
        verifyNoInteractions(runs, reports);
    }

    @Test void rechecksMembershipAndDraftRevisionOnEveryCall() {
        assertEquals(401, resolve(flow()).path("projectId").intValue());
        assertEquals("9", value(resolve(flow()), "flow.revision"));
        assertFalse(resolve(flow().put("flowId", GLOBAL).put("revision", 3)).has("projectId"));
        assertEquals(401, service.resolve(52, "VIEWER", flow().put("task", "HELP")).path("projectId").intValue());
        denied(52, "DBA", flow(), "AI_FORBIDDEN");
        denied(51, "DBA", flow().put("revision", 8), "AI_CONFLICT");
        denied(51, "DBA", run().put("generation", 6), "AI_CONFLICT");
        denied(51, "DBA", run().put("flowId", FLOW).put("revision", 8), "AI_CONFLICT");
        assertEquals(1, jdbc.update("UPDATE t_project_member SET deleted=1 WHERE id=1"));
        denied(51, "DBA", flow(), "AI_FORBIDDEN");
        denied(51, "DBA", run(), "AI_FORBIDDEN");
        verifyNoInteractions(runs, reports);
    }

    @Test void rejectsIdentityDriftBetweenReadsAndScopeReassignment() {
        details.put("snapshotHash", PRIVATE);
        denied(51, "DBA", run(), "AI_CONFLICT");
        details.put("snapshotHash", HASH); details.put("executionGeneration", 8L);
        denied(51, "DBA", run(), "AI_CONFLICT");
        details.put("executionGeneration", 7L); facts.put("flowId", GLOBAL);
        denied(51, "DBA", run(), "AI_CONFLICT");
        facts.put("flowId", FLOW);
        when(runs.getRunDetails(RUN)).thenAnswer(call -> {
            jdbc.update("UPDATE t_etl_flow_project SET project_id=402,revision=3 WHERE flow_id=?", FLOW);
            return details;
        });
        denied(51, "DBA", run(), "AI_FORBIDDEN");
    }

    @Test void authorizedSummarySeparatesLocalFactsFromExplicitDisclosure() {
        ObjectNode approved = resolve(run());
        assertFalse(approved.get("restricted").booleanValue());
        assertEquals(401, approved.get("projectId").intValue());
        assertEquals("7", value(approved, "run.executionGeneration"));
        assertEquals("98", value(approved, "run.writtenRows"));
        assertEquals("2", value(approved, "run.rejectedRows"));
        assertTrue(approved.get("warnings").toString().contains("reject"));
        String summary = approved.get("context").asText();
        assertTrue(summary.contains("SUCCEEDED") && summary.contains("98"));
        for (String forbidden : Arrays.asList(RUN, FLOW, HASH, "401", "987654", PRIVATE)) assertFalse(summary.contains(forbidden));
        for (JsonNode f : approved.path("facts")) {
            assertTrue(f.get("source").isTextual() && f.get("label").isTextual() && f.get("value").isTextual());
            assertEquals(3, f.size());
        }
        ObjectNode local = resolve(run().put("includeContext", false));
        assertEquals("", local.get("context").asText());
        assertEquals(approved.get("facts"), local.get("facts"));
        assertFalse(local.toString().contains(PRIVATE));
        verify(reports, never()).reconcileRun(anyString());
    }

    @ParameterizedTest @CsvSource({"COMMIT_OUTCOME_UNKNOWN,UNKNOWN", "PARTIALLY_COMMITTED,PARTIALLY_COMMITTED",
            "COMMITTING,COMMITTED", "CANCEL_REQUESTED,UNKNOWN", "RUNNING,NOT_STARTED", "FAILED,UNKNOWN", "SUCCEEDED,ROLLED_BACK"})
    void uncertainOutcomesOverrideConflictingCounters(String state, String target) {
        status(state, target);
        ObjectNode result = resolve(run());
        assertTrue(result.get("restricted").asBoolean());
        assertTrue(result.get("warnings").toString().contains("Do not rerun"));
        assertNotEquals("98", value(result, "run.writtenRows"));
        assertEquals("", result.get("context").textValue());
    }

    @Test void targetReceiptsUseCommitOrderNotNamesOrBatchedAsCommitted() {
        status("PARTIALLY_COMMITTED", "PARTIALLY_COMMITTED");
        ArrayNode receipts = JSON.arrayNode();
        receipts.addObject().put("nodeId", PRIVATE).put("commitOrder", 1).put("status", "COMMITTED").put("targetState", "COMMITTED");
        receipts.addObject().put("nodeId", PRIVATE).put("commitOrder", 2).put("status", "UNKNOWN").put("targetState", "UNKNOWN").put("batchedRows", 123456);
        details.put("sinkReceipts", receipts);
        ObjectNode out = resolve(run().put("locale", "zh-CN"));
        assertTrue(out.get("restricted").asBoolean());
        assertTrue(out.get("warnings").toString().contains("重跑"));
        assertEquals("COMMITTED", value(out, "sink.1.targetState"));
        assertEquals("UNKNOWN", value(out, "sink.2.targetState"));
        assertFalse(out.toString().contains(PRIVATE)); assertFalse(out.toString().contains("123456"));
        status("SUCCEEDED", "COMMITTED");
        assertTrue(resolve(run()).get("restricted").asBoolean());
    }

    @ParameterizedTest @CsvSource({"TIMEOUT,timeout", "WORKER_EXITED,worker", "SCHEMA_DRIFT,schema", "ROW_LIMIT_EXCEEDED,limit",
            "WRITE_FAILED,write", "READ_FAILED,read", "INVALID_CONNECTION,connection", "INVALID_VALUE,value", "LEASE_LOST,lease"})
    void knownFailureCategoriesProvideSpecificLocalChecks(String code, String tip) {
        status("FAILED", "ROLLED_BACK");
        facts.put("errorCode", code); facts.remove("writtenRows");
        ObjectNode out = resolve(run());
        assertEquals(code, value(out, "run.errorCode"));
        assertTrue(out.path("warnings").toString().toLowerCase(java.util.Locale.ROOT).contains(tip));
        assertEquals("UNKNOWN", value(out, "run.writtenRows"));
    }

    @Test void unknownAndZeroAreNotInterchangeableAndRerunDoesNotReadParent() {
        facts.put("readRows", 0L); facts.put("writtenRows", 0L); facts.remove("rejectedRows");
        facts.put("rerunOfRunId", PRIVATE); facts.put("errorCode", PRIVATE);
        ObjectNode out = resolve(run());
        assertEquals("0", value(out, "run.readRows"));
        assertEquals("UNKNOWN", value(out, "run.rejectedRows"));
        assertEquals("UNKNOWN", value(out, "run.errorCode"));
        assertTrue(out.get("warnings").toString().contains("rerun"));
        assertFalse(out.toString().contains(PRIVATE));
        verify(runs, never()).getRunFacts(PRIVATE);
    }

    @Test void rc11SamplingAndUnstableEvidenceRemainLocal() {
        Map<String,Object> report = new HashMap<>();
        report.put("runId", RUN); report.put("snapshotHash", HASH); report.put("executionGeneration", 7L);
        report.put("status", "INCOMPLETE");
        Map<String,Object> detail = new HashMap<>(); report.put("detail", detail);
        when(reports.getReport(RUN)).thenReturn(report);
        for (String mode : Arrays.asList("BOUNDED_SAMPLE", "INCONSISTENT_SNAPSHOT", "COUNTERS_ONLY")) {
            report.put("status", "COUNTERS_ONLY".equals(mode) ? "INCOMPLETE" : "MISMATCH");
            detail.put("sampledRowsSource", 5L);
            detail.put("sampledRowsTarget", 5L);
            detail.put("coverageMode", mode);
            ObjectNode out = resolve(run());
            assertTrue(out.get("restricted").booleanValue(), mode);
            assertEquals("", out.get("context").asText());
        }
    }

    @Test void reportIsBoundToSnapshotAndCoverageNotRawDiffFlag() {
        Map<String,Object> report = new HashMap<>();
        report.put("runId", RUN); report.put("snapshotHash", HASH); report.put("executionGeneration", 7L);
        report.put("status", "INCOMPLETE"); report.put("diffCount", 1L); report.put("sampleDiffCount", 20L);
        report.put("diffCountKind", "SAMPLED_ROWS"); report.put("exactDiffCount", 300L);
        Map<String,Object> detail = new HashMap<>(); detail.put("coverageMode", "BOUNDED_SAMPLE");
        detail.put("diffs", PRIVATE); detail.put("repairSql", PRIVATE); report.put("detail", detail);
        when(reports.getReport(RUN)).thenReturn(report);
        ObjectNode out = resolve(run());
        assertEquals("20", value(out, "report.sampleDiffCount"));
        assertNull(value(out, "report.exactDiffCount"));
        assertTrue(out.get("warnings").toString().contains("sample"));
        assertFalse(out.toString().contains(PRIVATE));
        detail.put("coverageMode", "FULL"); detail.put("scanComplete", true);
        report.put("diffCountKind", "CHECKSUM_INDICATOR"); report.put("checksumMatched", false);
        out = resolve(run());
        assertNull(value(out, "report.exactDiffCount"));
        assertEquals("false", value(out, "report.checksumMatched"));
        assertTrue(out.get("warnings").toString().contains("checksum"));
        report.put("diffCountKind", "EXACT_ROWS");
        assertEquals("300", value(resolve(run()), "report.exactDiffCount"));
        report.put("snapshotHash", PRIVATE);
        assertNull(value(resolve(run()), "report.exactDiffCount"));
        report.remove("executionGeneration"); report.put("snapshotHash", HASH);
        assertNull(value(resolve(run()), "report.exactDiffCount"));
    }

    @Test void unresolvedCommitBindsLocalObservationsToTheOnlyLockedTargetWithoutReadingPayloads() {
        status("COMMIT_OUTCOME_UNKNOWN", "UNKNOWN");
        String target = HASH.replace('a', 'b');
        jdbc.update("INSERT INTO t_etl_target_lock VALUES (?,?,?),(?,?,?)", RUN, 7L, target, RUN, 6L, HASH);
        String insert = "INSERT INTO t_etl_run_evidence VALUES (?,?,?,?,?,'COUNT_PK_DIGEST',?)";
        jdbc.update(insert, RUN, 6L, HASH, HASH, "BASELINE", "OBSERVED");
        jdbc.update(insert, RUN, 7L, HASH, HASH, "RECHECK", "OBSERVED");
        jdbc.update(insert, RUN, 7L, target, target, "BASELINE", "OBSERVED");
        ObjectNode stale = resolve(run());
        assertEquals("UNKNOWN", value(stale, "evidence.baseline"));
        assertEquals("UNKNOWN", value(stale, "evidence.recheck"));
        jdbc.update(insert, RUN, 7L, HASH, target, "BASELINE", "INSUFFICIENT");
        jdbc.update(insert, RUN, 7L, HASH, target, "RECHECK", "OBSERVED");
        ObjectNode current = resolve(run());
        assertEquals("INSUFFICIENT", value(current, "evidence.baseline"));
        assertEquals("OBSERVED", value(current, "evidence.recheck"));
        assertTrue(current.get("warnings").toString().contains("freshness"));
        assertTrue(current.get("restricted").booleanValue());
        assertEquals("", current.get("context").asText());
        assertFalse(current.toString().contains(target));
        assertFalse(current.toString().contains(HASH));
        jdbc.update(insert, RUN, 7L, HASH, target, "RECHECK:00000001", "INSUFFICIENT");
        assertEquals("INSUFFICIENT", value(resolve(run()), "evidence.recheck"));
        jdbc.update("INSERT INTO t_etl_target_lock VALUES (?,?,?)", RUN, 7L, HASH);
        assertEquals("UNKNOWN", value(resolve(run()), "evidence.recheck"));
    }

    @Test void scheduledOriginIsLocalAndIsNotGuessedForManualOrUnlinkedRuns() {
        assertNull(value(resolve(run()), "run.scheduled"));
        facts.put("scheduleId", PRIVATE);
        ObjectNode out = resolve(run().put("page", "ScheduleList"));
        assertEquals("true", value(out, "run.scheduled"));
        assertFalse(out.toString().contains(PRIVATE));
        assertFalse(out.get("context").asText().contains("scheduled"));
    }

    @Test void channelFailuresAreSameGenerationOnlyAndNotVisibleToProjectOperators() {
        String id = "alt:" + UUID.randomUUID();
        jdbc.update("INSERT INTO etl_alert_delivery_log VALUES (?,?,?,?),(?,?,?,?),(?,?,?,?)",
                id + ":7:1", RUN, "FAILED", PRIVATE, id + ":7:2", RUN, "SENT", PRIVATE, id + ":17:1", RUN, "FAILED", PRIVATE);
        ObjectNode request = run().put("page", "AlertCenter");
        assertNull(value(resolve(request), "delivery.failedAttempts"));
        ObjectNode out = service.resolve(51, "ADMIN", request);
        assertEquals("1", value(out, "delivery.failedAttempts"));
        assertEquals("1", value(out, "delivery.sentAttempts"));
        assertTrue(out.get("warnings").toString().contains("delivery"));
        assertFalse(out.toString().contains(PRIVATE)); assertFalse(out.get("context").toString().contains("delivery"));
    }

    @Test void storeFaultCannotLeakMessageOrBecomeUnscopedAnswer() {
        when(runs.getRunFacts(RUN)).thenThrow(new IllegalStateException(PRIVATE));
        denied(51, "DBA", run(), "AI_UNAVAILABLE");
        verifyNoInteractions(reports);
    }
}

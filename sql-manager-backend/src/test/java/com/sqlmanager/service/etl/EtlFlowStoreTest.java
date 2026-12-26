package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.config.TestExecutionGate;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.sqlmanager.service.etl.EtlFlowStore.OutcomeEvidence.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EtlFlowStoreTest {
    private final ObjectMapper json = new ObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .setNodeFactory(JsonNodeFactory.withExactBigDecimals(true));
    private JdbcTemplate jdbc;
    private EtlFlowStore store;
    private static final String TARGET = repeat('a', 64);

    @BeforeEach
    void setUp() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:etl-store-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(ds);
        jdbc = new JdbcTemplate(ds);
        store = new EtlFlowStore(jdbc, new DataSourceTransactionManager(ds), json);
    }

    @Test
    void constructorDoesNotExecuteSql() {
        JdbcTemplate unused = mock(JdbcTemplate.class);
        new EtlFlowStore(unused, mock(org.springframework.transaction.PlatformTransactionManager.class), json);
        verifyNoInteractions(unused);
    }

    @Test
    void runInsertListenerRunsForEveryNewRun() throws Exception {
        String flow = create();
        String version = id(publish(flow));
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        store.setRunInsertListener((runId, flowId, versionId, snapshot) -> {
            assertTrue(runId != null && !runId.isEmpty());
            assertEquals(flow, flowId);
            assertEquals(version, versionId);
            calls.incrementAndGet();
        });
        store.createRun(7L, flow, version, "listener-run", () -> { });
        assertEquals(1, calls.get());
    }

    @Test
    void durableTargetQueriesRetainCommittingAndUnknownReservationsWithoutRecoverySideEffects() throws Exception {
        assertFalse(store.hasTargetLocks());
        assertFalse(store.isTargetLocked(TARGET));
        assertCode("ETL_INVALID_ARGUMENT", 400, () -> store.isTargetLocked("not-a-target"));
        String run = committingRun();
        EtlFlowStore restarted = new EtlFlowStore(jdbc, new DataSourceTransactionManager(jdbc.getDataSource()), json);
        assertEquals("COMMITTING", restarted.getRun(run).get("status"));
        assertTrue(restarted.hasTargetLocks());
        assertTrue(restarted.isTargetLocked(repeat('A', 64)));
        assertFalse(restarted.isTargetLocked(repeat('b', 64)));
        restarted.transitionRun(run, 2L, "COMMITTING", "COMMIT_OUTCOME_UNKNOWN", NONE);
        assertTrue(restarted.hasTargetLocks());
        assertTrue(restarted.isTargetLocked(TARGET));
        assertEquals(1, count("t_etl_target_lock"));
        restarted.transitionRun(run, 2L, "COMMIT_OUTCOME_UNKNOWN", "SUCCEEDED", COMMIT_CONFIRMED);
        assertFalse(restarted.hasTargetLocks());
        assertFalse(restarted.isTargetLocked(TARGET));
    }

    @Test
    void targetQueryStorageFailureNeverLooksUnlocked() {
        jdbc.execute("DROP TABLE t_etl_target_lock");
        assertCode("ETL_STORE_UNAVAILABLE", 503, () -> store.hasTargetLocks());
        assertCode("ETL_STORE_UNAVAILABLE", 503, () -> store.isTargetLocked(TARGET));
    }

    @Test
    void draftRoundTripPreservesNullAndExactDecimalAndUsesCamelCase() throws Exception {
        ObjectNode graph = graph();
        ((ObjectNode) graph.path("nodes").get(1).path("config")).put("amount", new BigDecimal("12345678901234567890.12345678901234567890"));
        ((ObjectNode) graph.path("nodes").get(1).path("config")).putNull("optional");
        Map<String, Object> created = store.create(7L, "create-1", "  Flow  ", null, graph);
        Map<String, Object> read = store.getFlow(id(created));
        assertEquals("Flow", read.get("name"));
        assertTrue(read.containsKey("createTime"));
        assertFalse(read.containsKey("create_time"));
        JsonNode value = (JsonNode) read.get("definition");
        assertTrue(value.path("nodes").get(1).path("config").path("optional").isNull());
        assertEquals(new BigDecimal("12345678901234567890.12345678901234567890"),
                value.path("nodes").get(1).path("config").path("amount").decimalValue());
        graph.removeAll();
        assertEquals(3, ((JsonNode) store.getFlow(id(created)).get("definition")).path("nodes").size());
    }

    @Test
    void createIsAtomicIdempotentAndNormalizesBeforeDigesting() throws Exception {
        List<Object> result = concurrent(() -> store.create(7L, "same-create", " Flow ", null, graph()),
                () -> store.create(7L, "same-create", "Flow", "", graph()));
        assertEquals(id(cast(result.get(0))), id(cast(result.get(1))));
        assertEquals(1, count("t_etl_flow"));
        assertEquals(1, count("t_etl_request"));
        assertCode("ETL_IDEMPOTENCY_CONFLICT", 409,
                () -> store.create(7L, "same-create", "Different", null, graph()));
        store.create(8L, "same-create", "Other actor", null, graph());
        assertEquals(2, count("t_etl_flow"));
    }

    @Test
    void concurrentDraftCasHasExactlyOneWinner() throws Exception {
        String flow = create();
        Callable<Object> update = () -> {
            try { return store.updateDraft(7L, flow, 1L, "Changed", "description", graph()); }
            catch (EtlFlowException failure) { return failure.getCode(); }
        };
        List<Object> results = concurrent(update, update);
        assertEquals(1, results.stream().filter(Map.class::isInstance).count());
        assertEquals(1, results.stream().filter("ETL_REVISION_CONFLICT"::equals).count());
        assertEquals(2L, number(store.getFlow(flow), "revision"));
        assertCode("ETL_REVISION_CONFLICT", 409, () -> store.getDraftForValidation(flow, 1L));
        assertEquals(2L, number(store.getDraftForValidation(flow, 2L), "revision"));
    }

    @Test
    void stablePaginationIsBoundedAndIncludesDeterministicIdTieBreak() throws Exception {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 5; i++) { ids.add(id(store.create(7L, "page-" + i, "Page", "", graph()))); }
        jdbc.update("UPDATE t_etl_flow SET create_time=TIMESTAMP '2026-01-01 00:00:00'");
        ids.sort(java.util.Collections.reverseOrder());
        List<Map<String, Object>> first = records(store.listFlows(1, 2));
        List<Map<String, Object>> second = records(store.listFlows(2, 2));
        assertEquals(Arrays.asList(ids.get(0), ids.get(1)), Arrays.asList(id(first.get(0)), id(first.get(1))));
        assertEquals(ids.get(2), id(second.get(0)));
        assertEquals(5L, number(store.listFlows(1, 2), "total"));
        assertCode("ETL_INVALID_PAGE", 400, () -> store.listFlows(0, 20));
        assertCode("ETL_INVALID_PAGE", 400, () -> store.listFlows(1, 101));
    }

    @Test
    void sameKeyPublishCallsFactoryOnlyOnceAndReplaysFrozenResultAfterDraftChanges() throws Exception {
        String flow = create();
        AtomicInteger calls = new AtomicInteger();
        Callable<Object> publish = () -> store.publish(7L, flow, 1L, "publish-key", definition -> {
            calls.incrementAndGet(); return snapshot(graph(), TARGET);
        });
        List<Object> results = concurrent(publish, publish);
        String version = id(cast(results.get(0)));
        assertEquals(version, id(cast(results.get(1))));
        assertEquals(1, calls.get());
        assertEquals(1, count("t_etl_flow_version"));
        assertCode("ETL_IDEMPOTENCY_CONFLICT", 409,
                () -> store.publish(7L, flow, 2L, "publish-key", definition -> { fail("replay factory"); return null; }));
        store.updateDraft(7L, flow, 1L, "new draft", "", json.readTree("{\"protocolVersion\":1,\"nodes\":[],\"edges\":[]}"));
        assertEquals(version, id(store.publish(7L, flow, 1L, "publish-key", definition -> { fail("replay factory"); return null; })));
        assertEquals(3, ((JsonNode) store.getVersion(flow, version).get("snapshot")).path("definition").path("nodes").size());
    }

    @Test
    void distinctPublishKeysForSameRevisionNeverRebuildFrozenSnapshot() throws Exception {
        String flow = create();
        Map<String, Object> first = publish(flow);
        Map<String, Object> second = store.publish(9L, flow, 1L, "other-key", definition -> { fail("existing revision factory"); return null; });
        assertEquals(id(first), id(second));
        assertEquals(1, count("t_etl_flow_version"));
        assertEquals(1L, number(store.listVersions(flow, 1, 20), "total"));
    }

    @Test
    void publicationRejectsUnboundOrCredentialBearingSnapshotsAndRollsBackRequest() throws Exception {
        String flow = create();
        ObjectNode forged = snapshot(graph(), TARGET);
        forged.with("definition").put("extra", true);
        assertCode("ETL_INVALID_SNAPSHOT", 422, () -> store.publish(7L, flow, 1L, "forged", definition -> forged));
        ObjectNode sensitive = snapshot(graph(), TARGET);
        sensitive.withArray("connections").addObject().put("password", "must-not-persist");
        assertCode("ETL_UNSAFE_JSON", 400, () -> store.publish(7L, flow, 1L, "sensitive", definition -> sensitive));
        assertEquals(0, count("t_etl_flow_version"));
        assertEquals(1, count("t_etl_request")); // only successful create
        assertFalse(jdbc.queryForObject("SELECT definition_json FROM t_etl_flow WHERE id=?", String.class, flow).contains("must-not-persist"));
    }

    @Test
    void httpSourcesSurviveDurableCreatePublishReplayAndLeaseReadback() throws Exception {
        ObjectNode definition = httpGraph("https://etl.example.com/data.csv?page=1");
        Map<String, Object> created = store.create(7L, "http-create", "HTTP flow", "", definition);
        String flow = id(created);
        assertJsonEquals(definition, store.getFlow(flow).get("definition"));
        assertEquals(flow, id(store.create(7L, "http-create", "HTTP flow", "", definition.deepCopy())));
        assertCode("ETL_IDEMPOTENCY_CONFLICT", 409, () -> store.create(7L, "http-create", "HTTP flow", "", httpGraph("https://etl.example.com/data.csv?page=2")));
        ObjectNode frozen = httpSnapshot(definition);
        String version = id(store.publish(7L, flow, 1L, "http-publish", ignored -> frozen));
        assertJsonEquals(frozen, store.getVersion(flow, version).get("snapshot"));
        assertEquals(version, id(store.publish(7L, flow, 1L, "http-publish", ignored -> {
            fail("publication replay must not rebuild the snapshot"); return null;
        })));
        ObjectNode changed = httpGraph("https://etl.example.com/changed.csv");
        store.updateDraft(7L, flow, 1L, "Changed HTTP flow", "", changed);
        assertJsonEquals(changed, store.getDraftForValidation(flow, 2L).get("definition"));
        assertJsonEquals(frozen, store.getVersion(flow, version).get("snapshot"));
        String run = id(store.createRun(7L, flow, version, "http-run", () -> {}));
        store.transitionRun(run, 1L, "QUEUED", "STARTING", NONE);
        store.transitionRun(run, 2L, "STARTING", "RUNNING", NONE);
        store.checkExecutionLease(run, 2L, (String) store.getRun(run).get("snapshotHash"));
        store.transitionRun(run, 2L, "RUNNING", "COMMIT_OUTCOME_UNKNOWN", NONE);
        assertEquals(1, count("t_etl_target_lock"));
        assertTrue(store.isTargetLocked(TARGET));
        assertEquals(3, count("t_etl_request"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void fileDagSnapshotsSurvivePublishReadbackAndRunCreation(boolean stringStage) {
        ObjectNode frozen = dagSnapshot(stringStage);
        JsonNode definition = frozen.get("definition");
        String flow = id(store.create(7L, "dag-create", "File DAG", "", definition));
        String version = id(store.publish(7L, flow, 1L, "dag-publish", ignored -> frozen));
        assertJsonEquals(frozen, store.getVersion(flow, version).get("snapshot"));
        assertEquals(stringStage ? "file-dag-v2" : "file-dag-v1", frozen.path("capabilityVersion").asText());
        assertEquals(version, id(store.publish(7L, flow, 1L, "dag-publish", ignored -> {
            fail("publication replay must not rebuild the snapshot"); return null;
        })));
        String run = id(store.createRun(7L, flow, version, "dag-run", () -> {}));
        assertEquals("QUEUED", store.getRun(run).get("status"));
        assertEquals(definition.path("nodes").size(), count("t_etl_step_run"));
        assertEquals(1, count("t_etl_target_lock"));
        store.transitionRun(run, 1L, "QUEUED", "STARTING", NONE);
        store.transitionRun(run, 2L, "STARTING", "RUNNING", NONE);
        store.checkExecutionLease(run, 2L, (String) store.getRun(run).get("snapshotHash"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void dagDispatchStillRejectsTamperedPlansAndCapabilities(boolean stringStage) {
        ObjectNode frozen = dagSnapshot(stringStage);
        String flow = id(store.create(7L, "dag-create", "File DAG", "", frozen.get("definition")));
        ObjectNode changedPlan = frozen.deepCopy();
        ((ObjectNode) changedPlan.at("/plan/steps/0")).put("kind", "FILTER");
        ObjectNode wrongCapability = frozen.deepCopy().put("capabilityVersion", stringStage ? "file-dag-v1" : "file-dag-v2");
        ObjectNode unknownCapability = frozen.deepCopy().put("capabilityVersion", "file-dag-v999");
        for (ObjectNode invalid : Arrays.asList(changedPlan, wrongCapability, unknownCapability)) {
            assertCode("ETL_INVALID_SNAPSHOT", 422, () -> store.publish(7L, flow, 1L, "dag-publish", ignored -> invalid));
        }
        assertEquals(0, count("t_etl_flow_version"));
        assertEquals(1, count("t_etl_request"));
    }

    @Test
    void httpUrlExceptionCannotEscapeItsExactSourceConfig() {
        for (String key : Arrays.asList("URL", "Url", "u_r_l", "u-r-l", "jdbcUrl", "connection_url", "password", "access_token")) {
            ObjectNode definition = httpGraph("https://etl.example.com/data.csv");
            ((ObjectNode) definition.path("nodes").get(0).path("config")).put(key, "https://etl.example.com/not-authorized");
            assertCode("ETL_UNSAFE_JSON", 400, () -> store.create(7L, UUID.randomUUID().toString(), "Unsafe", "", definition));
        }
        for (String key : Arrays.asList("metadata", "nodes.0.config", "nodes/0/config", "../nodes/0/config", "definition")) {
            ObjectNode definition = httpGraph("https://etl.example.com/data.csv");
            definition.putObject(key).put("url", "https://etl.example.com/not-authorized");
            assertCode("ETL_UNSAFE_JSON", 400, () -> store.create(7L, UUID.randomUUID().toString(), "Unsafe", "", definition));
        }
        ObjectNode jdbcGraph = graph();
        ((ObjectNode) jdbcGraph.path("nodes").get(0).path("config")).put("url", "https://etl.example.com/data.csv");
        assertCode("ETL_UNSAFE_JSON", 400, () -> store.create(7L, "jdbc-url", "Unsafe", "", jdbcGraph));
        ObjectNode nested = httpGraph("https://etl.example.com/data.csv");
        ((ObjectNode) nested.path("nodes").get(0).path("config")).putObject("nested").put("url", "https://etl.example.com/data.csv");
        assertCode("ETL_UNSAFE_JSON", 400, () -> store.create(7L, "nested-url", "Unsafe", "", nested));
        assertEquals(0, count("t_etl_flow"));
        assertEquals(0, count("t_etl_request"));
    }

    @Test
    void httpDraftValidatesEmbeddedJsonAndOAuthEndpointBeforePersistence() {
        ObjectNode draft = httpGraph("https://etl.example.com/data");
        ObjectNode config = (ObjectNode) draft.at("/nodes/0/config");
        config.put("method", "POST").put("requestBody", "{\"filter\":{\"access_token\":null}}");
        assertCode("ETL_UNSAFE_JSON", 400, () -> store.create(7L, "bad-body", "Unsafe", "", draft));
        config.put("requestBody", "{\"limit\":0}").put("oauthTokenUrl", "http://127.0.0.1/token");
        assertCode("ETL_UNSAFE_JSON", 400, () -> store.create(7L, "bad-auth", "Unsafe", "", draft));
        assertEquals(0, count("t_etl_request"));
        assertEquals(0, count("t_etl_flow"));

        config.put("oauthTokenUrl", "https://etl.example.com/oauth");
        store.create(7L, "safe-body", "Safe", "", draft);
        assertEquals(1, count("t_etl_flow"));
    }

    @Test
    void httpUrlValuesStillRejectCredentialsPrivateAddressesAndNonStrings() {
        for (String url : Arrays.asList("https://user:must-not-persist@etl.example.com/data", "http://127.0.0.1/data",
                "jdbc:postgresql://etl.example.com/db", "https://etl.example.com/data?token=must-not-persist",
                "https://etl.example.com/data?api_key=must-not-persist", "https://etl.example.com/data?%2574oken=must-not-persist")) {
            ObjectNode definition = httpGraph("https://etl.example.com/data.csv");
            ((ObjectNode) definition.path("nodes").get(0).path("config")).put("url", url);
            assertCode("ETL_UNSAFE_JSON", 400, () -> store.create(7L, UUID.randomUUID().toString(), "Unsafe", "", definition));
        }
        for (JsonNode value : Arrays.asList(json.nullNode(), json.createObjectNode(), json.createArrayNode(), json.getNodeFactory().numberNode(17))) {
            ObjectNode definition = httpGraph("https://etl.example.com/data.csv");
            ((ObjectNode) definition.path("nodes").get(0).path("config")).set("url", value);
            assertCode("ETL_UNSAFE_JSON", 400, () -> store.create(7L, UUID.randomUUID().toString(), "Unsafe", "", definition));
        }
        assertEquals(0, count("t_etl_flow"));
        assertEquals(0, count("t_etl_request"));
    }

    @Test
    void httpSnapshotUrlRequiresCapabilityMatchingNodeAndMatchingAddress() {
        ObjectNode definition = httpGraph("https://etl.example.com/data.csv");
        String flow = id(store.create(7L, "source-flow", "HTTP flow", "", definition));
        ObjectNode unsafeDraft = definition.deepCopy();
        ((ObjectNode) unsafeDraft.path("nodes").get(0).path("config")).put("token", "must-not-persist");
        assertCode("ETL_UNSAFE_JSON", 400, () -> store.updateDraft(7L, flow, 1L, "Changed", "", unsafeDraft));
        ObjectNode capability = httpSnapshot(definition).put("capabilityVersion", "jdbc-batch-v1");
        ObjectNode node = httpSnapshot(definition);
        ((ObjectNode) node.path("plan").path("source")).put("nodeId", "sink");
        ObjectNode url = httpSnapshot(definition);
        ((ObjectNode) url.path("plan").path("source")).put("url", "https://etl.example.com/other.csv");
        ObjectNode forgedKind = httpSnapshot(definition);
        ((ObjectNode) forgedKind.path("definition").path("nodes").get(0)).put("kind", "JDBC_SOURCE");
        ObjectNode nested = httpSnapshot(definition);
        ((ObjectNode) nested.path("plan")).putObject("source/url").put("url", "https://etl.example.com/data.csv");
        ObjectNode credentials = httpSnapshot(definition);
        ((ObjectNode) credentials.path("plan").path("source")).put("url", "https://etl.example.com/data.csv?token=must-not-persist");
        ObjectNode variant = httpSnapshot(definition);
        ((ObjectNode) variant.path("plan").path("source")).put("URL", "https://etl.example.com/data.csv");
        for (ObjectNode frozen : Arrays.asList(capability, node, url, forgedKind, nested, credentials, variant)) {
            assertCode("ETL_UNSAFE_JSON", 400, () -> store.publish(7L, flow, 1L, UUID.randomUUID().toString(), ignored -> frozen));
        }
        assertEquals(0, count("t_etl_flow_version"));
        assertEquals(1, count("t_etl_request"));
        assertEquals(1L, number(store.getFlow(flow), "revision"));
        assertJsonEquals(definition, store.getFlow(flow).get("definition"));
    }

    @Test
    void failedFactoryDoesNotConsumeRequestKeyOrRevision() throws Exception {
        String flow = create();
        assertCode("ETL_INVALID_SNAPSHOT", 422, () -> store.publish(7L, flow, 1L, "retry", definition -> { throw new IllegalArgumentException("private-url"); }));
        Map<String, Object> version = store.publish(7L, flow, 1L, "retry", definition -> snapshot(graph(), TARGET));
        assertEquals(1L, number(version, "versionNo"));
    }

    @Test
    void concurrentSameKeyRunCreatesOneRunAllStepsOneLockAndFrozenResponse() throws Exception {
        String flow = create();
        String version = id(publish(flow));
        AtomicInteger admissions = new AtomicInteger();
        Callable<Object> trigger = () -> store.createRun(7L, flow, version, "trigger-key", () -> {
            admissions.incrementAndGet();
            assertEquals(0, count("t_etl_run"));
            assertEquals(0, count("t_etl_step_run"));
            assertEquals(0, count("t_etl_target_lock"));
        });
        List<Object> results = concurrent(trigger, trigger);
        assertEquals(1, admissions.get());
        String run = id(cast(results.get(0)));
        assertEquals(run, id(cast(results.get(1))));
        assertEquals(1, count("t_etl_run"));
        assertEquals(3, count("t_etl_step_run"));
        assertEquals(1, count("t_etl_target_lock"));
        assertEquals("QUEUED", store.getRun(run).get("status"));
        assertEquals(store.getVersion(flow, version).get("snapshotHash"), store.getRun(run).get("snapshotHash"));
        store.transitionRun(run, 1L, "QUEUED", "STARTING", NONE);
        assertEquals("QUEUED", store.createRun(7L, flow, version, "trigger-key", () -> fail("admission on replay")).get("status"));
        assertEquals(1, admissions.get());
        assertEquals(1L, number(store.listRuns(flow, 1, 10), "total"));
    }

    @Test
    void differentRunKeysCannotBypassTargetLockAndFailedAttemptRollsBackEverything() throws Exception {
        String flow = create();
        String version = id(publish(flow));
        store.createRun(7L, flow, version, "first", () -> {});
        int requests = count("t_etl_request");
        assertCode("ETL_TARGET_BUSY", 409, () -> store.createRun(7L, flow, version, "second", () -> {}));
        assertCode("ETL_TARGET_BUSY", 409, () -> store.createRun(8L, flow, version, "third", () -> {}));
        assertEquals(1, count("t_etl_run"));
        assertEquals(3, count("t_etl_step_run"));
        assertEquals(requests, count("t_etl_request"));
    }

    @Test
    void targetLocksAreGlobalAcrossFlowsAndEveryTargetIsAcquiredAtomically() throws Exception {
        String first = create();
        store.createRun(7L, first, id(publish(first)), "first", () -> {});
        String other = create();
        String version = id(store.publish(7L, other, 1L, "multi", definition -> snapshot(graph(), repeat('0', 64), TARGET)));
        assertCode("ETL_TARGET_BUSY", 409, () -> store.createRun(7L, other, version, "blocked", () -> {}));
        assertEquals(1, count("t_etl_target_lock"));
        assertEquals(1, count("t_etl_run"));
    }

    @Test
    void runKeyRejectsDifferentVersionBeforeCheckingTargetLocks() throws Exception {
        String flow = create();
        String v1 = id(publish(flow));
        store.createRun(7L, flow, v1, "run-key", () -> {});
        store.updateDraft(7L, flow, 1L, "v2", "", graph());
        String v2 = id(store.publish(7L, flow, 2L, "pub-v2", definition -> snapshot(graph(), TARGET)));
        assertCode("ETL_IDEMPOTENCY_CONFLICT", 409, () -> store.createRun(7L, flow, v2, "run-key", () -> {}));
        assertEquals(1, count("t_etl_run"));
    }

    @Test
    void illegalStateAndGenerationAreSideEffectFreeAndStepsFollowRunAtomically() throws Exception {
        String run = queuedRun();
        assertCode("ETL_ILLEGAL_TRANSITION", 409, () -> store.transitionRun(run, 1L, "QUEUED", "SUCCEEDED", COMMIT_CONFIRMED));
        assertCode("ETL_STATE_CONFLICT", 409, () -> store.transitionRun(run, 9L, "QUEUED", "STARTING", NONE));
        assertEquals("QUEUED", store.getRun(run).get("status"));
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_step_run WHERE status='QUEUED' AND execution_generation=1", Integer.class));
        Map<String, Object> claimed = store.transitionRun(run, 1L, "QUEUED", "STARTING", NONE);
        assertEquals(2L, number(claimed, "executionGeneration"));
        assertCode("ETL_STATE_CONFLICT", 409, () -> store.transitionRun(run, 1L, "STARTING", "RUNNING", NONE));
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_step_run WHERE status='STARTING' AND execution_generation=2", Integer.class));
        assertEquals(2L, jdbc.queryForObject("SELECT execution_generation FROM t_etl_target_lock", Long.class));
    }

    @Test
    void committingOnlyAllowsConfirmedSuccessOrUnknownAndUnknownKeepsLocksAcrossStoreRestart() throws Exception {
        String run = committingRun();
        assertCode("ETL_ILLEGAL_TRANSITION", 409, () -> store.transitionRun(run, 2L, "COMMITTING", "FAILED", PRE_COMMIT_ROLLBACK_CONFIRMED));
        assertCode("ETL_ILLEGAL_TRANSITION", 409, () -> store.transitionRun(run, 2L, "COMMITTING", "CANCELLED", PRE_COMMIT_ROLLBACK_CONFIRMED));
        store.transitionRun(run, 2L, "COMMITTING", "COMMIT_OUTCOME_UNKNOWN", NONE);
        store = new EtlFlowStore(jdbc, new DataSourceTransactionManager(jdbc.getDataSource()), json);
        assertEquals(1, count("t_etl_target_lock"));
        assertCode("ETL_ILLEGAL_TRANSITION", 409, () -> store.transitionRun(run, 2L, "COMMIT_OUTCOME_UNKNOWN", "FAILED", PRE_COMMIT_ROLLBACK_CONFIRMED));
        String flow = (String) store.getRun(run).get("flowId");
        String version = (String) store.getRun(run).get("versionId");
        assertCode("ETL_TARGET_BUSY", 409, () -> store.createRun(7L, flow, version, "cannot-bypass-unknown", () -> {}));
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_step_run WHERE status='COMMIT_OUTCOME_UNKNOWN'", Integer.class));
    }

    @Test
    void confirmedCommitAndConfirmedPreCommitRollbackReleaseLocks() throws Exception {
        String run = committingRun();
        assertCode("ETL_ILLEGAL_TRANSITION", 409, () -> store.transitionRun(run, 2L, "COMMITTING", "SUCCEEDED", NONE));
        store.transitionRun(run, 2L, "COMMITTING", "SUCCEEDED", COMMIT_CONFIRMED);
        assertEquals(0, count("t_etl_target_lock"));
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_step_run WHERE status='SUCCEEDED'", Integer.class));
        String flow = (String) store.getRun(run).get("flowId");
        String version = (String) store.getRun(run).get("versionId");
        String second = id(store.createRun(7L, flow, version, "after-success", () -> {}));
        store.transitionRun(second, 1L, "QUEUED", "CANCEL_REQUESTED", NONE);
        assertCode("ETL_ILLEGAL_TRANSITION", 409, () -> store.transitionRun(second, 1L, "CANCEL_REQUESTED", "CANCELLED", NONE));
        store.transitionRun(second, 1L, "CANCEL_REQUESTED", "CANCELLED", PRE_COMMIT_ROLLBACK_CONFIRMED);
        assertEquals(0, count("t_etl_target_lock"));
    }

    @Test
    void storageFailureRollsBackRunAndStepCasWithoutUnlocking() throws Exception {
        String run = queuedRun();
        jdbc.execute("ALTER TABLE t_etl_step_run ADD CONSTRAINT test_no_start CHECK(status <> 'STARTING')");
        assertCode("ETL_STORE_UNAVAILABLE", 503, () -> store.transitionRun(run, 1L, "QUEUED", "STARTING", NONE));
        assertEquals("QUEUED", store.getRun(run).get("status"));
        assertEquals(1L, number(store.getRun(run), "executionGeneration"));
        assertEquals(1L, jdbc.queryForObject("SELECT execution_generation FROM t_etl_target_lock", Long.class));
    }

    @Test
    void tamperedVersionHashOrInvalidProtocolNeverTriggersRun() throws Exception {
        String flow = create();
        String version = id(publish(flow));
        jdbc.update("UPDATE t_etl_flow_version SET snapshot_hash=? WHERE id=?", repeat('0', 64), version);
        assertCode("ETL_SNAPSHOT_CORRUPT", 503, () -> store.createRun(7L, flow, version, "bad-hash", () -> {}));
        assertEquals(0, count("t_etl_run"));
        assertEquals(0, count("t_etl_target_lock"));
    }

    @Test
    void idempotentReplayReturnsExactlyThePersistedResponseShape() throws Exception {
        String flow = create();
        Map<String, Object> published = publish(flow);
        assertEquals(published, store.publish(7L, flow, 1L, "publish", definition -> { fail("factory on replay"); return null; }));
        Map<String, Object> run = store.createRun(7L, flow, id(published), "shape", () -> {});
        assertEquals(run, store.createRun(7L, flow, id(published), "shape", () -> {}));
    }

    @Test
    void publishFactoryReceivesIsolatedLockedDefinitionWithoutAnotherManagementConnection() throws Exception {
        AtomicInteger opened = new AtomicInteger();
        javax.sql.DataSource underlying = jdbc.getDataSource();
        javax.sql.DataSource counted = new org.springframework.jdbc.datasource.AbstractDataSource() {
            @Override public java.sql.Connection getConnection() throws java.sql.SQLException {
                opened.incrementAndGet();
                return underlying.getConnection();
            }
            @Override public java.sql.Connection getConnection(String username, String password) throws java.sql.SQLException {
                opened.incrementAndGet();
                return underlying.getConnection(username, password);
            }
        };
        EtlFlowStore nested = new EtlFlowStore(new JdbcTemplate(counted), new DataSourceTransactionManager(counted), json);
        String flow = id(nested.create(7L, "nested-create", "Flow", "", graph()));
        int before = opened.get();
        nested.publish(7L, flow, 1L, "nested-publish", definition -> {
            ObjectNode frozen = snapshot(definition, TARGET);
            ((ObjectNode) definition).removeAll(); // Callback cannot mutate the locked draft used for binding.
            return frozen;
        });
        assertEquals(1, opened.get() - before, "factory should receive its definition without another management read");
        assertEquals(3, ((JsonNode) nested.getFlow(flow).get("definition")).path("nodes").size());
    }

    @Test
    void reorderedJsonAndEquivalentDecimalsShareCreateIdentityButChangedDefinitionDoesNot() throws Exception {
        ObjectNode first = graph();
        first.put("amount", new BigDecimal("1000.00"));
        ObjectNode reordered = json.createObjectNode().put("amount", new BigDecimal("1E+3"));
        reordered.set("edges", first.path("edges"));
        reordered.set("nodes", first.path("nodes"));
        reordered.set("protocolVersion", first.path("protocolVersion"));
        String created = id(store.create(7L, "normalized-json", "Flow", "", first));
        assertEquals("{\"amount\":1000.00,\"edges\":[],\"nodes\":[{\"config\":{},\"id\":\"source\",\"kind\":\"JDBC_SOURCE\"},"
                        + "{\"config\":{},\"id\":\"map\",\"kind\":\"MAP\"},{\"config\":{},\"id\":\"sink\",\"kind\":\"JDBC_SINK\"}],\"protocolVersion\":1}",
                jdbc.queryForObject("SELECT definition_json FROM t_etl_flow WHERE id=?", String.class, created));
        assertEquals("820df319b60068ee5e271605ddc8f0860ec939cf2082db3638887f8846641799", store.getFlow(created).get("definitionHash"));
        assertEquals(created, id(store.create(7L, "normalized-json", "Flow", "", reordered)));
        reordered.put("amount", new BigDecimal("1000.01"));
        assertCode("ETL_IDEMPOTENCY_CONFLICT", 409, () -> store.create(7L, "normalized-json", "Flow", "", reordered));
        assertEquals(1, count("t_etl_flow"));
    }

    @Test
    void distinctPublishKeysRaceAcrossStoreInstancesWithoutRebuildingTheRevision() throws Exception {
        String flow = create();
        AtomicInteger calls = new AtomicInteger();
        EtlFlowStore other = new EtlFlowStore(jdbc, new DataSourceTransactionManager(jdbc.getDataSource()), json);
        List<Object> results = concurrent(
                () -> store.publish(7L, flow, 1L, "key-a", definition -> { calls.incrementAndGet(); return snapshot(graph(), TARGET); }),
                () -> other.publish(8L, flow, 1L, "key-b", definition -> { calls.incrementAndGet(); return snapshot(graph(), TARGET); }));
        assertEquals(id(cast(results.get(0))), id(cast(results.get(1))));
        assertEquals(1, calls.get());
        assertEquals(1, count("t_etl_flow_version"));
    }

    @Test
    void concurrentDifferentRunKeysHaveOneDatabaseLockWinnerAcrossStoreInstances() throws Exception {
        String flow = create();
        String version = id(publish(flow));
        EtlFlowStore other = new EtlFlowStore(jdbc, new DataSourceTransactionManager(jdbc.getDataSource()), json);
        List<Object> results = concurrent(
                () -> { try { return store.createRun(7L, flow, version, "a", () -> {}); } catch (EtlFlowException e) { return e.getCode(); } },
                () -> { try { return other.createRun(8L, flow, version, "b", () -> {}); } catch (EtlFlowException e) { return e.getCode(); } });
        assertEquals(1, results.stream().filter(Map.class::isInstance).count());
        assertEquals(1, results.stream().filter("ETL_TARGET_BUSY"::equals).count());
        assertEquals(1, count("t_etl_run"));
        assertEquals(3, count("t_etl_step_run"));
        assertEquals(1, count("t_etl_target_lock"));
    }

    @Test
    void snapshotsRequireProtocolOneNonemptyHexTargetsAndUniqueNodeIds() throws Exception {
        String flow = create();
        ObjectNode wrongProtocol = snapshot(graph(), TARGET).put("protocolVersion", 2);
        ObjectNode emptyTargets = snapshot(graph(), TARGET);
        emptyTargets.withArray("targetKeys").removeAll();
        ObjectNode badTarget = snapshot(graph(), "not-a-target");
        ObjectNode duplicateNode = snapshot(graph(), TARGET);
        duplicateNode.with("definition").withArray("nodes").add(duplicateNode.path("definition").path("nodes").get(0).deepCopy());
        ObjectNode wrongDefinitionProtocol = snapshot(graph(), TARGET);
        wrongDefinitionProtocol.with("definition").put("protocolVersion", 2);
        for (ObjectNode invalid : Arrays.asList(wrongProtocol, emptyTargets, badTarget, duplicateNode, wrongDefinitionProtocol)) {
            assertCode("ETL_INVALID_SNAPSHOT", 422, () -> store.publish(7L, flow, 1L, UUID.randomUUID().toString(), definition -> invalid));
        }
        assertEquals(0, count("t_etl_flow_version"));
        assertEquals(1, count("t_etl_request"));
    }

    @Test
    void compilerMetadataAndCredentialReferencesAreAllowedButNotClearCredentials() throws Exception {
        String flow = create();
        ObjectNode frozen = snapshot(graph(), TARGET).put("capabilityVersion", "jdbc-batch-v1");
        frozen.withArray("connections").addObject().put("id", 17L).put("configurationHash", repeat('b', 64)).put("credentialRef", "datasource:17");
        frozen.putObject("plan").putObject("source").put("driverVersion", "fixture-driver");
        String version = id(store.publish(7L, flow, 1L, "compiled", definition -> frozen));
        assertEquals("jdbc-batch-v1", ((JsonNode) store.getVersion(flow, version).get("snapshot")).path("capabilityVersion").asText());
    }

    @Test
    void failuresRequireExplicitEvidenceAndConfirmedRollbackReleasesOnlyThatRunLocks() throws Exception {
        String run = queuedRun();
        assertCode("ETL_ILLEGAL_TRANSITION", 409, () -> store.transitionRun(run, 1L, "QUEUED", "FAILED", NONE));
        assertEquals(1, count("t_etl_target_lock"));
        store.transitionRun(run, 1L, "QUEUED", "FAILED", PRE_COMMIT_ROLLBACK_CONFIRMED);
        assertEquals(0, count("t_etl_target_lock"));
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_step_run WHERE status='FAILED'", Integer.class));
    }

    @Test
    void newRunRequiresANonNullAdmissionCallbackBeforeAnySql() {
        JdbcTemplate unused = mock(JdbcTemplate.class);
        EtlFlowStore unconnected = new EtlFlowStore(unused, mock(PlatformTransactionManager.class), json);
        assertCode("ETL_INVALID_ARGUMENT", 400, () -> unconnected.createRun(7L,
                UUID.randomUUID().toString(), UUID.randomUUID().toString(), "null-admission", null));
        verifyNoInteractions(unused);
    }

    @Test
    void newRunAdmissionPrecedesSnapshotReadAndRejectedAdmissionRollsBackTheRequest() throws Exception {
        String flow = create();
        Map<String, Object> published = publish(flow);
        String version = id(published);
        int requests = count("t_etl_request");
        jdbc.update("UPDATE t_etl_flow_version SET snapshot_hash=? WHERE id=?", repeat('0', 64), version);
        AtomicInteger admissions = new AtomicInteger();
        assertCode("ETL_ADMISSION_BLOCKED", 409, () -> store.createRun(7L, flow, version, "blocked-admission", () -> {
            admissions.incrementAndGet();
            throw new EtlFlowException("ETL_ADMISSION_BLOCKED", 409);
        }));
        assertEquals(1, admissions.get());
        assertEquals(requests, count("t_etl_request"));
        assertEquals(0, count("t_etl_run"));
        assertEquals(0, count("t_etl_step_run"));
        assertEquals(0, count("t_etl_target_lock"));
        jdbc.update("UPDATE t_etl_flow_version SET snapshot_hash=? WHERE id=?", published.get("snapshotHash"), version);
        store.createRun(7L, flow, version, "blocked-admission", admissions::incrementAndGet);
        assertEquals(2, admissions.get());
        assertEquals(requests + 1, count("t_etl_request"));
        assertEquals(1, count("t_etl_run"));
    }

    @Test
    void unexpectedAdmissionFailureIsSafeAndRollsBackAllChangesIncludingTheClaim() throws Exception {
        String flow = create();
        String version = id(publish(flow));
        int requests = count("t_etl_request");
        Map<String, Object> original = store.getFlow(flow);
        assertCode("ETL_RUN_ADMISSION_FAILED", 503, () -> store.createRun(7L, flow, version, "failed-admission", () -> {
            jdbc.update("UPDATE t_etl_flow SET name=? WHERE id=?", "must-rollback", flow);
            throw new IllegalStateException("private-worker-path-must-not-leak");
        }));
        assertEquals(original, store.getFlow(flow));
        assertEquals(requests, count("t_etl_request"));
        assertEquals(0, count("t_etl_run"));
        assertEquals(0, count("t_etl_step_run"));
        assertEquals(0, count("t_etl_target_lock"));
        store.createRun(7L, flow, version, "failed-admission", () -> {});
        assertEquals(requests + 1, count("t_etl_request"));
        assertEquals(1, count("t_etl_run"));
    }

    @Test
    void explicitNoWriteEvidenceReleasesOnlyConfirmedPreCommitPhases() throws Exception {
        for (String phase : Arrays.asList("QUEUED", "STARTING", "RUNNING", "CANCEL_REQUESTED")) {
            for (String terminal : Arrays.asList("FAILED", "CANCELLED")) {
                String run = queuedRun();
                long generation = ("STARTING".equals(phase) || "RUNNING".equals(phase)) ? 2L : 1L;
                if ("STARTING".equals(phase) || "RUNNING".equals(phase)) {
                    store.transitionRun(run, 1L, "QUEUED", "STARTING", NONE);
                }
                if ("RUNNING".equals(phase)) { store.transitionRun(run, 2L, "STARTING", "RUNNING", NONE); }
                if ("CANCEL_REQUESTED".equals(phase)) { store.transitionRun(run, 1L, "QUEUED", "CANCEL_REQUESTED", NONE); }
                Map<String, Object> finished = assertDoesNotThrow(() ->
                        store.transitionRun(run, generation, phase, terminal, NO_WRITE_ATTEMPT_CONFIRMED));
                assertEquals(terminal, finished.get("status"));
                assertEquals(generation, number(finished, "executionGeneration"));
                assertNotNull(finished.get("endTime"));
                assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_step_run WHERE run_id=? AND status=? AND execution_generation=?",
                        Integer.class, run, terminal, generation));
                assertFalse(store.hasTargetLocks());
            }
        }
    }

    @Test
    void noWriteEvidenceCannotReleaseCommittingOrUnknownAndInvalidAttemptsHaveNoSideEffects() throws Exception {
        String run = committingRun();
        for (String phase : Arrays.asList("COMMITTING", "COMMIT_OUTCOME_UNKNOWN")) {
            Map<String, Object> before = store.getRun(run);
            List<Map<String, Object>> locks = jdbc.queryForList("SELECT * FROM t_etl_target_lock ORDER BY id");
            for (String terminal : Arrays.asList("FAILED", "CANCELLED")) {
                assertCode("ETL_ILLEGAL_TRANSITION", 409,
                        () -> store.transitionRun(run, 2L, phase, terminal, NO_WRITE_ATTEMPT_CONFIRMED));
                assertEquals(before, store.getRun(run));
                assertEquals(locks, jdbc.queryForList("SELECT * FROM t_etl_target_lock ORDER BY id"));
            }
            if ("COMMITTING".equals(phase)) { store.transitionRun(run, 2L, phase, "COMMIT_OUTCOME_UNKNOWN", NONE); }
        }
        assertTrue(store.isTargetLocked(TARGET));
    }

    @Test
    void explicitNoWriteEvidenceDoesNotBypassTheGenerationFence() throws Exception {
        String run = queuedRun();
        Map<String, Object> before = store.getRun(run);
        assertCode("ETL_STATE_CONFLICT", 409,
                () -> store.transitionRun(run, 99L, "QUEUED", "FAILED", NO_WRITE_ATTEMPT_CONFIRMED));
        assertEquals(before, store.getRun(run));
        assertEquals(1L, jdbc.queryForObject("SELECT execution_generation FROM t_etl_target_lock", Long.class));
    }

    @Test
    void unfinishedRunsAreBoundedIdOrderedAndStrictlyReadOnlyWithoutRecoveringUnknown() throws Exception {
        List<String> phases = Arrays.asList("QUEUED", "STARTING", "RUNNING", "COMMITTING", "CANCEL_REQUESTED",
                "COMMIT_OUTCOME_UNKNOWN", "SUCCEEDED", "FAILED", "CANCELLED");
        List<String> expected = new ArrayList<>();
        for (int i = 0; i < phases.size(); i++) {
            String phase = phases.get(i);
            String run = runInPhase(phase, Character.forDigit(i, 16));
            if (i < 5) { expected.add(run); }
        }
        expected.sort(String::compareTo);
        List<List<Map<String, Object>>> before = durableRunRows();
        AtomicInteger readTransactions = new AtomicInteger();
        EtlFlowStore reader = readOnlyStore(readTransactions);
        List<Map<String, Object>> all = reader.listUnfinishedRuns(100);
        assertEquals(expected, all.stream().map(EtlFlowStoreTest::id).collect(java.util.stream.Collectors.toList()));
        for (Map<String, Object> record : all) { assertEquals(store.getRun(id(record)), record); }
        assertEquals(expected.subList(0, 2), reader.listUnfinishedRuns(2).stream()
                .map(EtlFlowStoreTest::id).collect(java.util.stream.Collectors.toList()));
        assertEquals(expected.get(0), id(reader.listUnfinishedRuns(1).get(0)));
        assertEquals(3, readTransactions.get());
        assertEquals(before, durableRunRows(), "listing must not transition, claim, retry or unlock any run");
        assertEquals(6, count("t_etl_target_lock")); // Five active phases plus UNKNOWN, never auto-unlocked.
    }

    @Test
    void unfinishedRunBoundsFailBeforeAnySqlAndEmptyStoreReturnsNoRuns() {
        JdbcTemplate unused = mock(JdbcTemplate.class);
        EtlFlowStore unconnected = new EtlFlowStore(unused, mock(PlatformTransactionManager.class), json);
        for (int invalid : new int[] { -1, 0, 101, Integer.MAX_VALUE }) {
            assertCode("ETL_INVALID_ARGUMENT", 400, () -> unconnected.listUnfinishedRuns(invalid));
        }
        verifyNoInteractions(unused);
        assertTrue(store.listUnfinishedRuns(100).isEmpty());
    }

    @Test
    void healthyExecutionLeaseReadsRunningAndCommittingInIndependentReadOnlyTransactions() throws Exception {
        String run = runInPhase("RUNNING", 'a');
        String hash = (String) store.getRun(run).get("snapshotHash");
        AtomicInteger reads = new AtomicInteger();
        EtlFlowStore reader = readOnlyStore(reads);
        List<List<Map<String, Object>>> before = durableRunRows();
        assertEquals(store.getRun(run), reader.checkExecutionLease(run, 2L, hash.toUpperCase(java.util.Locale.ROOT)));
        assertEquals(before, durableRunRows());
        store.transitionRun(run, 2L, "RUNNING", "COMMITTING", NONE);
        before = durableRunRows();
        assertEquals(store.getRun(run), reader.checkExecutionLease(run, 2L, hash));
        assertEquals(before, durableRunRows());
        assertEquals(2, reads.get());
    }

    @Test
    void executionLeaseRejectsStaleGenerationWrongHashAndInvalidIdentityWithoutAnyWrites() throws Exception {
        String run = runInPhase("RUNNING", 'a');
        String hash = (String) store.getRun(run).get("snapshotHash");
        assertLeaseFailureWithoutWrites("ETL_STATE_CONFLICT", 409, run, 1L, hash);
        assertLeaseFailureWithoutWrites("ETL_STATE_CONFLICT", 409, run, 2L, repeat('0', 64));
        assertLeaseFailureWithoutWrites("ETL_STATE_CONFLICT", 409, run, 0L, hash);
        assertLeaseFailureWithoutWrites("ETL_STATE_CONFLICT", 409, run, 2L, "not-a-hash");
        assertLeaseFailureWithoutWrites("ETL_STATE_CONFLICT", 409, "not-a-run", 2L, hash);
        assertLeaseFailureWithoutWrites("ETL_STATE_CONFLICT", 409, UUID.randomUUID().toString(), 2L, hash);
    }

    @Test
    void executionLeaseRejectsUnknownCancelledAndEveryNonExecutingPhaseWithoutRecovery() throws Exception {
        List<String> phases = Arrays.asList("QUEUED", "STARTING", "CANCEL_REQUESTED", "COMMIT_OUTCOME_UNKNOWN", "SUCCEEDED", "FAILED", "CANCELLED");
        for (int i = 0; i < phases.size(); i++) {
            String run = runInPhase(phases.get(i), Character.forDigit(i, 16));
            Map<String, Object> current = store.getRun(run);
            assertLeaseFailureWithoutWrites("ETL_STATE_CONFLICT", 409, run,
                    number(current, "executionGeneration"), (String) current.get("snapshotHash"));
        }
        assertEquals(4, count("t_etl_target_lock"));
    }

    @Test
    void executionLeaseRefusesMissingLocksInsteadOfRepairingOrUnlocking() throws Exception {
        String run = runInPhase("RUNNING", 'a');
        String hash = (String) store.getRun(run).get("snapshotHash");
        jdbc.update("DELETE FROM t_etl_target_lock WHERE run_id=?", run);
        assertLeaseFailureWithoutWrites("ETL_STATE_CONFLICT", 409, run, 2L, hash);
        assertEquals(0, count("t_etl_target_lock"));
    }

    @Test
    void anotherRunsTargetLockDoesNotCountAsThisRunsExecutionLease() throws Exception {
        String run = runInPhase("RUNNING", 'a');
        String other = runInPhase("RUNNING", 'b');
        String hash = (String) store.getRun(run).get("snapshotHash");
        jdbc.update("UPDATE t_etl_target_lock SET run_id=? WHERE run_id=?", other, run);
        assertTrue(store.isTargetLocked(TARGET), "a boolean target reservation is not proof of lease ownership");
        assertLeaseFailureWithoutWrites("ETL_STATE_CONFLICT", 409, run, 2L, hash);
        assertEquals(2, count("t_etl_target_lock"));
    }

    @Test
    void executionLeaseRequiresTheExactLockAndStepGenerationAndIdentitySets() throws Exception {
        String run = runInPhase("RUNNING", 'a');
        String hash = (String) store.getRun(run).get("snapshotHash");
        jdbc.update("UPDATE t_etl_target_lock SET execution_generation=3 WHERE run_id=?", run);
        assertLeaseFailureWithoutWrites("ETL_STATE_CONFLICT", 409, run, 2L, hash);
        jdbc.update("UPDATE t_etl_target_lock SET execution_generation=2 WHERE run_id=?", run);
        String extra = repeat('b', 64);
        jdbc.update("INSERT INTO t_etl_target_lock (id,target_key,run_id,execution_generation,create_time) VALUES(?,?,?,?,CURRENT_TIMESTAMP)", extra, extra, run, 2L);
        assertLeaseFailureWithoutWrites("ETL_STATE_CONFLICT", 409, run, 2L, hash);
        jdbc.update("DELETE FROM t_etl_target_lock WHERE id=?", extra);
        jdbc.update("UPDATE t_etl_step_run SET execution_generation=3 WHERE run_id=? AND node_id='source'", run);
        assertLeaseFailureWithoutWrites("ETL_STATE_CONFLICT", 409, run, 2L, hash);
        jdbc.update("UPDATE t_etl_step_run SET execution_generation=2 WHERE run_id=?", run);
        jdbc.update("UPDATE t_etl_step_run SET node_kind='WRONG_KIND' WHERE run_id=? AND node_id='source'", run);
        assertLeaseFailureWithoutWrites("ETL_STATE_CONFLICT", 409, run, 2L, hash);
        jdbc.update("DELETE FROM t_etl_step_run WHERE run_id=? AND node_id='source'", run);
        assertLeaseFailureWithoutWrites("ETL_SNAPSHOT_CORRUPT", 503, run, 2L, hash);
    }

    @Test
    void executionLeaseBindsTheRunToThePublishedSnapshotProtocolAndVersion() throws Exception {
        String run = runInPhase("RUNNING", 'a');
        Map<String, Object> current = store.getRun(run);
        String hash = (String) current.get("snapshotHash");
        String version = (String) current.get("versionId");
        jdbc.update("UPDATE t_etl_run SET protocol_version=2 WHERE id=?", run);
        assertLeaseFailureWithoutWrites("ETL_SNAPSHOT_CORRUPT", 503, run, 2L, hash);
        jdbc.update("UPDATE t_etl_run SET protocol_version=1,version_no=2 WHERE id=?", run);
        assertLeaseFailureWithoutWrites("ETL_SNAPSHOT_CORRUPT", 503, run, 2L, hash);
        jdbc.update("UPDATE t_etl_run SET version_no=1 WHERE id=?", run);
        jdbc.update("UPDATE t_etl_flow_version SET protocol_version=2 WHERE id=?", version);
        assertLeaseFailureWithoutWrites("ETL_SNAPSHOT_CORRUPT", 503, run, 2L, hash);
        jdbc.update("UPDATE t_etl_flow_version SET protocol_version=1,snapshot_hash=? WHERE id=?", repeat('0', 64), version);
        assertLeaseFailureWithoutWrites("ETL_SNAPSHOT_CORRUPT", 503, run, 2L, hash);
    }

    @Test
    void executionLeaseStorageFailureIsSafeAndDoesNotPermitOrChangeTheRun() throws Exception {
        String run = runInPhase("RUNNING", 'a');
        Map<String, Object> before = store.getRun(run);
        jdbc.execute("DROP TABLE t_etl_target_lock");
        assertCode("ETL_STORE_UNAVAILABLE", 503,
                () -> store.checkExecutionLease(run, 2L, (String) before.get("snapshotHash")));
        assertEquals(before, store.getRun(run));
    }

    @Test
    void boundsAndErrorsDoNotLeakInputOrSql() throws Exception {
        ObjectNode bad = graph();
        bad.put("jdbcUrl", "jdbc:private-test-only");
        assertCode("ETL_UNSAFE_JSON", 400, () -> store.create(7L, "bad", "valid", "", bad));
        assertCode("ETL_INVALID_ARGUMENT", 400, () -> store.create(0L, "actor", "name", "", graph()));
        assertCode("ETL_INVALID_ARGUMENT", 400, () -> store.create(7L, "", "name", "", graph()));
        ObjectNode tooLarge = graph();
        tooLarge.put("oversize", repeat('z', 1048577));
        assertCode("ETL_JSON_TOO_LARGE", 400, () -> store.create(7L, "huge", "name", "", tooLarge));
        assertCode("ETL_NOT_FOUND", 404, () -> store.getFlow(UUID.randomUUID().toString()));
        assertEquals(0, count("t_etl_flow"));
    }

    private EtlFlowStore readOnlyStore(AtomicInteger reads) {
        DataSourceTransactionManager actual = new DataSourceTransactionManager(jdbc.getDataSource());
        PlatformTransactionManager checked = new PlatformTransactionManager() {
            @Override public TransactionStatus getTransaction(TransactionDefinition definition) {
                assertTrue(definition.isReadOnly(), "supervision queries must request a read-only transaction");
                assertEquals(TransactionDefinition.PROPAGATION_REQUIRES_NEW, definition.getPropagationBehavior());
                reads.incrementAndGet();
                return actual.getTransaction(definition);
            }
            @Override public void commit(TransactionStatus status) { actual.commit(status); }
            @Override public void rollback(TransactionStatus status) { actual.rollback(status); }
        };
        return new EtlFlowStore(jdbc, checked, json);
    }
    private void assertLeaseFailureWithoutWrites(String code, int status, String run, long generation, String hash) {
        List<List<Map<String, Object>>> before = durableRunRows();
        assertCode(code, status, () -> store.checkExecutionLease(run, generation, hash));
        assertEquals(before, durableRunRows(), "lease rejection must not repair, advance or unlock anything");
    }
    private String runInPhase(String phase, char target) throws Exception {
        String flow = create();
        String version = id(store.publish(7L, flow, 1L, "publish", definition -> snapshot(graph(), repeat(target, 64))));
        String run = id(store.createRun(7L, flow, version, "trigger", () -> {}));
        if (Arrays.asList("STARTING", "RUNNING", "COMMITTING", "COMMIT_OUTCOME_UNKNOWN", "SUCCEEDED").contains(phase)) {
            store.transitionRun(run, 1L, "QUEUED", "STARTING", NONE);
        }
        if (Arrays.asList("RUNNING", "COMMITTING", "COMMIT_OUTCOME_UNKNOWN", "SUCCEEDED").contains(phase)) {
            store.transitionRun(run, 2L, "STARTING", "RUNNING", NONE);
        }
        if (Arrays.asList("COMMITTING", "COMMIT_OUTCOME_UNKNOWN", "SUCCEEDED").contains(phase)) {
            store.transitionRun(run, 2L, "RUNNING", "COMMITTING", NONE);
        }
        if ("COMMIT_OUTCOME_UNKNOWN".equals(phase)) { store.transitionRun(run, 2L, "COMMITTING", phase, NONE); }
        if ("SUCCEEDED".equals(phase)) { store.transitionRun(run, 2L, "COMMITTING", phase, COMMIT_CONFIRMED); }
        if ("CANCEL_REQUESTED".equals(phase)) { store.transitionRun(run, 1L, "QUEUED", phase, NONE); }
        if ("FAILED".equals(phase) || "CANCELLED".equals(phase)) {
            store.transitionRun(run, 1L, "QUEUED", phase, PRE_COMMIT_ROLLBACK_CONFIRMED);
        }
        assertEquals(phase, store.getRun(run).get("status"));
        return run;
    }
    private List<List<Map<String, Object>>> durableRunRows() {
        return Arrays.asList(jdbc.queryForList("SELECT * FROM t_etl_flow ORDER BY id"),
                jdbc.queryForList("SELECT * FROM t_etl_flow_version ORDER BY id"),
                jdbc.queryForList("SELECT * FROM t_etl_run ORDER BY id"),
                jdbc.queryForList("SELECT * FROM t_etl_step_run ORDER BY id"),
                jdbc.queryForList("SELECT * FROM t_etl_target_lock ORDER BY id"),
                jdbc.queryForList("SELECT * FROM t_etl_request ORDER BY id"));
    }
    @Test
    void confirmedRollbackSurvivesCancellationWinningImmediatelyBeforeItsCas() throws Exception {
        String run = runningRun();
        Map<String, Object> initial = store.getRun(run);
        String hash = (String) initial.get("snapshotHash");
        String nonce = repeat('b', 64);
        CountDownLatch beforeRollbackCas = new CountDownLatch(1);
        CountDownLatch releaseRollbackCas = new CountDownLatch(1);
        EtlFlowStore sessionStore = new EtlFlowStore(jdbc, new DataSourceTransactionManager(jdbc.getDataSource()), json) {
            @Override
            public Map<String, Object> transitionRun(String runId, long expectedGeneration, String expectedStatus,
                                                     String nextStatus, OutcomeEvidence evidence) {
                if ("RUNNING".equals(expectedStatus) && "FAILED".equals(nextStatus)) {
                    beforeRollbackCas.countDown();
                    awaitTestLatch(releaseRollbackCas);
                }
                return super.transitionRun(runId, expectedGeneration, expectedStatus, nextStatus, evidence);
            }
        };
        EtlRunSession session = new EtlRunSession(sessionStore, mock(EtlAdmissionGuard.class), TestExecutionGate.ready(),
                run, 2L, hash, nonce);
        ByteArrayOutputStream acknowledgements = new ByteArrayOutputStream();
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                session.exchange(workerInput(
                        workerFrame(run, 2L, hash, nonce, 1, "MAY_WRITE"),
                        workerFrame(run, 2L, hash, nonce, 2, "AFTER_ROLLBACK"),
                        workerFrame(run, 2L, hash, nonce, 3, "RESULT").put("status", "FAILED")
                                .put("code", "CANCELLED").put("targetState", "ROLLED_BACK")
                                .put("readRows", 2).put("batchedRows", 2).put("valueBytes", 80).put("elapsedMillis", 5)),
                        acknowledgements);
            } catch (Throwable failure) {
                workerFailure.set(failure);
                try { session.interrupted(); }
                catch (Throwable recoveryFailure) { failure.addSuppressed(recoveryFailure); }
            }
        }, "etl-after-rollback-race-test");

        worker.setDaemon(true);
        worker.start();
        try {
            assertTrue(beforeRollbackCas.await(5, TimeUnit.SECONDS), "session did not reach the pre-CAS barrier");
            Map<String, Object> cancelled = store.transitionRun(run, 2L, "RUNNING", "CANCEL_REQUESTED", NONE);
            assertEquals("CANCEL_REQUESTED", cancelled.get("status"));
            assertEquals(2L, number(cancelled, "executionGeneration"));
            assertEquals(1, count("t_etl_target_lock"));
            assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_step_run WHERE run_id=? AND status='CANCEL_REQUESTED' AND execution_generation=2",
                    Integer.class, run));
        } finally {
            releaseRollbackCas.countDown();
            joinTestWorker(worker);
        }

        assertFalse(worker.isAlive(), "session thread did not terminate");
        assertEquals("CANCELLED", store.getRun(run).get("status"), "confirmed AFTER_ROLLBACK must beat the racing cancel request");
        assertNull(workerFailure.get(), "confirmed rollback should be acknowledged, not downgraded to UNKNOWN");
        assertEquals(2L, number(store.getRun(run), "executionGeneration"));
        assertEquals(hash, store.getRun(run).get("snapshotHash"));
        assertEquals(hash, jdbc.queryForObject("SELECT snapshot_hash FROM t_etl_flow_version WHERE id=?", String.class, initial.get("versionId")));
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_step_run WHERE run_id=? AND status='CANCELLED' AND execution_generation=2",
                Integer.class, run));
        assertEquals(0, count("t_etl_target_lock"));
        String[] lines = new String(acknowledgements.toByteArray(), StandardCharsets.UTF_8).trim().split("\\r?\\n");
        assertEquals(3, lines.length, "MAY_WRITE, AFTER_ROLLBACK and RESULT should each receive an ACK");
        assertEquals("ACKNOWLEDGED", json.readTree(lines[1]).path("decision").asText());
    }

    @Test
    void cancellationWinningBeforeCommitIntentCasRemainsUnknownAndReserved() throws Exception {
        String run = runningRun();
        Map<String, Object> initial = store.getRun(run);
        String hash = (String) initial.get("snapshotHash");
        String nonce = repeat('b', 64);
        CountDownLatch beforeCommitCas = new CountDownLatch(1);
        CountDownLatch releaseCommitCas = new CountDownLatch(1);
        EtlFlowStore sessionStore = new EtlFlowStore(jdbc, new DataSourceTransactionManager(jdbc.getDataSource()), json) {
            @Override
            public Map<String, Object> transitionRun(String runId, long expectedGeneration, String expectedStatus,
                                                     String nextStatus, OutcomeEvidence evidence) {
                if ("RUNNING".equals(expectedStatus) && "COMMITTING".equals(nextStatus)) {
                    beforeCommitCas.countDown();
                    awaitTestLatch(releaseCommitCas);
                }
                return super.transitionRun(runId, expectedGeneration, expectedStatus, nextStatus, evidence);
            }
        };
        EtlRunSession session = new EtlRunSession(sessionStore, mock(EtlAdmissionGuard.class), TestExecutionGate.ready(),
                run, 2L, hash, nonce);
        ByteArrayOutputStream acknowledgements = new ByteArrayOutputStream();
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                session.exchange(workerInput(
                        workerFrame(run, 2L, hash, nonce, 1, "MAY_WRITE"),
                        workerFrame(run, 2L, hash, nonce, 2, "BEFORE_COMMIT")), acknowledgements);
            } catch (Throwable failure) {
                workerFailure.set(failure);
                try { session.interrupted(); }
                catch (Throwable recoveryFailure) { failure.addSuppressed(recoveryFailure); }
            }
        }, "etl-before-commit-race-test");

        worker.setDaemon(true);
        worker.start();
        try {
            assertTrue(beforeCommitCas.await(5, TimeUnit.SECONDS), "session did not reach the pre-CAS barrier");
            store.transitionRun(run, 2L, "RUNNING", "CANCEL_REQUESTED", NONE);
        } finally {
            releaseCommitCas.countDown();
            joinTestWorker(worker);
        }

        assertFalse(worker.isAlive(), "session thread did not terminate");
        assertEquals("ETL_STATE_CONFLICT", assertInstanceOf(EtlFlowException.class, workerFailure.get()).getCode());
        assertEquals("COMMIT_OUTCOME_UNKNOWN", store.getRun(run).get("status"));
        assertEquals(2L, number(store.getRun(run), "executionGeneration"));
        assertEquals(hash, store.getRun(run).get("snapshotHash"));
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_step_run WHERE run_id=? AND status='COMMIT_OUTCOME_UNKNOWN' AND execution_generation=2",
                Integer.class, run));
        assertEquals(1, count("t_etl_target_lock"));
        assertEquals(2L, jdbc.queryForObject("SELECT execution_generation FROM t_etl_target_lock WHERE run_id=?", Long.class, run));
        String[] lines = new String(acknowledgements.toByteArray(), StandardCharsets.UTF_8).trim().split("\\r?\\n");
        assertEquals(1, lines.length, "no BEFORE_COMMIT ACK may be sent after the cancel CAS wins");
    }

    private static ObjectNode workerFrame(String run, long generation, String hash, String nonce, int sequence, String type) {
        return new ObjectMapper().createObjectNode().put("protocolVersion", 1).put("type", type).put("runId", run)
                .put("generation", generation).put("snapshotHash", hash).put("nonce", nonce).put("seq", sequence);
    }

    private static ByteArrayInputStream workerInput(ObjectNode... frames) {
        StringBuilder text = new StringBuilder();
        for (ObjectNode frame : frames) text.append(frame).append((char) 10);
        return new ByteArrayInputStream(text.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static void joinTestWorker(Thread worker) throws InterruptedException {
        worker.join(5000);
        if (worker.isAlive()) {
            worker.interrupt();
            worker.join(5000);
        }
    }

    private static void awaitTestLatch(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) throw new AssertionError("timed out waiting for test barrier");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted waiting for test barrier", interrupted);
        }
    }

    private String runningRun() throws Exception {
        String run = queuedRun();
        store.transitionRun(run, 1L, "QUEUED", "STARTING", NONE);
        store.transitionRun(run, 2L, "STARTING", "RUNNING", NONE);
        return run;
    }

    @Test
    void searchTreatsWildcardsLiterallyAndSearchesDescriptionWithStablePagination() {
        store.create(7L, "search-a", "Orders 100%_!", "DAILY Import", graph());
        store.create(7L, "search-b", "Orders 100xyz", "Other", graph());
        assertEquals(1L, number(store.listFlows(1, 20, "%_!"), "total"));
        assertEquals(1L, number(store.listFlows(1, 20, "daily import"), "total"));
        assertEquals(2L, number(store.listFlows(1, 1, " orders "), "total"));
        assertEquals(0L, number(store.listFlows(1, 20, "' OR 1=1 --"), "total"));
    }

    @Test
    void cloneUsesSavedRevisionWithIndependentIdentityAndReplaysAfterSourceChanges() {
        ObjectNode definition = graph();
        ((ObjectNode) definition.path("nodes").get(1).path("config")).put("amount", new BigDecimal("12345678901234567890.12345678901234567890"));
        String original = id(store.create(7L, "original", "Original", "Description", definition));
        Map<String, Object> copy = store.cloneFlow(8L, original, 1L, "Copy", "copy-key");
        assertNotEquals(original, id(copy));
        assertEquals(1L, number(copy, "revision"));
        assertEquals(8L, number(copy, "createBy"));
        assertEquals("Description", copy.get("description"));
        assertJsonEquals(definition, copy.get("definition"));
        store.updateDraft(7L, original, 1L, "Edited", "", graph());
        assertEquals(id(copy), id(store.cloneFlow(8L, original, 1L, "Copy", "copy-key")));
        assertCode("ETL_REVISION_CONFLICT", 409, () -> store.cloneFlow(8L, original, 1L, "Stale", "other-copy"));
        assertCode("ETL_IDEMPOTENCY_CONFLICT", 409, () -> store.cloneFlow(8L, original, 2L, "Changed", "copy-key"));
        assertEquals(2, count("t_etl_flow"));
        assertEquals(0, count("t_etl_run"));
    }

    @Test
    void oldCursorCanBeRestoredForRepairButCannotRunOrBeRepublishedUnchanged() throws Exception {
        ObjectNode valid = EtlHttpSourceV2BindingTest.cursorSnapshot();
        String flow = id(store.create(7L, "cursor", "Cursor", "", valid.get("definition")));
        String version = id(store.publish(7L, flow, 1L, "publish", draft -> valid));
        ObjectNode legacy = installLegacyCursor(version, valid);
        assertJsonEquals(legacy, store.getVersion(flow, version).get("snapshot"));
        assertCode("ETL_SNAPSHOT_CORRUPT", 503, () -> store.createRun(7L, flow, version, "run", () -> { }));
        Map<String, Object> restored = store.restoreVersion(7L, flow, version, 1L, "restore");
        assertJsonEquals(legacy.get("definition"), restored.get("definition"));
        assertCode("ETL_INVALID_SNAPSHOT", 422, () -> store.publish(7L, flow, 2L, "invalid", draft -> legacy));
        store.updateDraft(7L, flow, 2L, "Cursor", "", valid.get("definition"));
        assertEquals(2L, number(store.publish(7L, flow, 3L, "fixed", draft -> valid), "versionNo"));
        assertJsonEquals(legacy, store.getVersion(flow, version).get("snapshot"));
        assertEquals(0, count("t_etl_run"));
    }

    @Test
    void historicalCursorLineageChecksTheOriginalVersionAndRunIdentity() throws Exception {
        ObjectNode valid = EtlHttpSourceV2BindingTest.cursorSnapshot();
        String flow = id(store.create(7L, "cursor", "Cursor", "", valid.get("definition")));
        String version = id(store.publish(7L, flow, 1L, "publish", draft -> valid));
        String run = id(store.createRun(7L, flow, version, "run", () -> { }));
        installLegacyCursor(version, valid);
        String hash = (String) store.getVersion(flow, version).get("snapshotHash");
        EtlLineageStore.Query query = EtlLineageStore.Query.parse("", "down", 1, 50);
        // A run still bound to the newer definition must not see another snapshot's lineage.
        assertCode("ETL_SNAPSHOT_CORRUPT", 503, () -> store.runLineage(run, query));
        assertEquals(1, jdbc.update("UPDATE t_etl_run SET snapshot_hash=? WHERE id=?", hash, run));
        assertAll(
                () -> assertEquals(hash, store.flowLineage(flow, version, query).get("snapshotHash")),
                () -> assertEquals(hash, store.flowLineage(flow, null, query).get("snapshotHash")),
                () -> assertEquals(hash, store.runLineage(run, query).get("snapshotHash")));
        assertEquals(false, store.runLineage(run, query).get("committed"));
    }

    private ObjectNode installLegacyCursor(String version, ObjectNode valid) throws Exception {
        ObjectNode legacy = valid.deepCopy();
        ((ObjectNode) legacy.at("/definition/nodes/0/config")).put("recordsPath", "$");
        ((ObjectNode) legacy.at("/plan/sources/0")).put("recordsPath", "$");
        String encoded = json.writeValueAsString(legacy);
        String hash = EtlJdbcCompiler.hash(encoded);
        assertEquals(1, jdbc.update("UPDATE t_etl_flow_version SET snapshot_json=?,snapshot_hash=? WHERE id=?",
                encoded, hash, version));
        assertTrue(jdbc.update("UPDATE t_etl_lineage_edge SET snapshot_hash=? WHERE version_id=?", hash, version) > 0);
        return legacy;
    }

    @Test
    void restoreCreatesNewRevisionAndKeepsVersionAndConcurrentEditsSafe() throws Exception {
        String original = create();
        Map<String, Object> published = publish(original);
        ObjectNode versionSnapshot = ((JsonNode) store.getVersion(original, id(published)).get("snapshot")).deepCopy();
        ObjectNode changed = graph();
        ((ObjectNode) changed.path("nodes").get(1).path("config")).put("changed", true);
        store.updateDraft(7L, original, 1L, "Edited name", "Edited description", changed);
        Map<String, Object> restored = store.restoreVersion(7L, original, id(published), 2L, "restore-key");
        assertEquals(3L, number(restored, "revision"));
        assertEquals("Edited name", restored.get("name"));
        assertEquals("Edited description", restored.get("description"));
        assertJsonEquals(versionSnapshot.get("definition"), restored.get("definition"));
        assertJsonEquals(versionSnapshot, store.getVersion(original, id(published)).get("snapshot"));
        store.updateDraft(7L, original, 3L, "Later", "", changed);
        assertEquals(3L, number(store.restoreVersion(7L, original, id(published), 2L, "restore-key"), "revision"));
        assertEquals(4L, number(store.getFlow(original), "revision"));
        assertCode("ETL_REVISION_CONFLICT", 409, () -> store.restoreVersion(7L, original, id(published), 2L, "stale-restore"));
        String another = create();
        assertCode("ETL_NOT_FOUND", 404, () -> store.restoreVersion(7L, another, id(published), 1L, "cross-flow"));
        assertEquals(1L, number(store.getFlow(another), "revision"));
    }

    @Test
    void concurrentCloneReplaysCreateExactlyOneFlow() throws Exception {
        String original = create();
        List<Object> copies = concurrent(() -> store.cloneFlow(7L, original, 1L, "Copy", "concurrent-copy"),
                () -> store.cloneFlow(7L, original, 1L, "Copy", "concurrent-copy"));
        assertEquals(id(cast(copies.get(0))), id(cast(copies.get(1))));
        assertEquals(2, count("t_etl_flow"));
    }

    @Test
    void globalRunPagesSpanFlowsAndActorsWithStableOrderingAndMetadataOnly() {
        String first = operationRun(7L, "Daily Orders", "QUEUED");
        String second = operationRun(8L, "Warehouse Load", "RUNNING");
        String third = operationRun(7L, "Customer Import", "FAILED");
        jdbc.update("UPDATE t_etl_run SET create_time=?", java.sql.Timestamp.valueOf("2026-12-01 12:00:00"));
        List<String> expected = new ArrayList<>(Arrays.asList(first, second, third));
        expected.sort(java.util.Comparator.reverseOrder());

        Map<String, Object> pageOne = store.listRuns(1, 2, "", "", "");
        Map<String, Object> pageTwo = store.listRuns(2, 2, "", "", "");
        assertEquals(3L, number(pageOne, "total"));
        assertEquals(3L, number(pageTwo, "total"));
        assertEquals(1L, number(pageOne, "page"));
        assertEquals(2L, number(pageOne, "pageSize"));
        List<Map<String, Object>> combined = new ArrayList<>(records(pageOne));
        combined.addAll(records(pageTwo));
        assertEquals(expected, combined.stream().map(EtlFlowStoreTest::id).collect(java.util.stream.Collectors.toList()));
        for (Map<String, Object> row : combined) {
            assertEquals(store.getFlow((String) row.get("flowId")).get("name"), row.get("flowName"));
            assertEquals(store.getRun(id(row)).get("createBy"), row.get("createBy"));
            for (String largeField : Arrays.asList("definition", "snapshot", "connections", "steps", "resultSummary", "artifacts")) {
                assertFalse(row.containsKey(largeField), largeField);
            }
        }
        assertEquals(3, count("t_etl_run"));
        assertTrue(records(store.listRuns(3, 2, "", "", "")).isEmpty());
    }

    @Test
    void globalRunFiltersShareTheSameCountAndPageConditions() {
        String selected = operationRun(7L, "Orders Daily", "FAILED");
        operationRun(8L, "Orders Hourly", "SUCCEEDED");
        operationRun(9L, "Warehouse", "FAILED");
        String flow = (String) store.getRun(selected).get("flowId");
        assertEquals(2L, number(store.listRuns(1, 1, "FAILED", "", ""), "total"));
        Map<String, Object> filtered = store.listRuns(1, 20, "FAILED", flow.toUpperCase(java.util.Locale.ROOT), " ORDERS ");
        assertEquals(1L, number(filtered, "total"));
        assertEquals(selected, id(records(filtered).get(0)));
        assertEquals(0L, number(store.listRuns(1, 20, "SUCCEEDED", flow, "Orders"), "total"));
        assertEquals(0L, number(store.listRuns(1, 20, "", UUID.randomUUID().toString(), ""), "total"));
        for (String state : Arrays.asList("QUEUED", "STARTING", "RUNNING", "COMMITTING", "CANCEL_REQUESTED",
                "SUCCEEDED", "FAILED", "CANCELLED", "COMMIT_OUTCOME_UNKNOWN")) {
            jdbc.update("UPDATE t_etl_run SET status=? WHERE id=?", state, selected);
            assertEquals(selected, id(records(store.listRuns(1, 20, state, flow, "")).get(0)));
        }
    }

    @Test
    void globalRunSearchIgnoresCaseAndEscapesEveryLikeMetacharacter() {
        String literal = operationRun(7L, "ORDERS 100%_!", "QUEUED");
        operationRun(8L, "Orders 100xyz", "QUEUED");
        assertEquals(literal, id(records(store.listRuns(1, 20, "", "", "100%_!")).get(0)));
        assertEquals(1L, number(store.listRuns(1, 20, "", "", "100%_!"), "total"));
        assertEquals(2L, number(store.listRuns(1, 1, "", "", " orders "), "total"));
        assertEquals(literal, id(records(store.listRuns(1, 20, "", "", literal.toUpperCase(java.util.Locale.ROOT))).get(0)));
        assertEquals(0L, number(store.listRuns(1, 20, "", "", "' OR 1=1 --"), "total"));
    }

    @Test
    void globalRunFiltersRejectInvalidParametersAndKeepExistingFlowPagination() {
        assertCode("ETL_INVALID_PAGE", 400, () -> store.listRuns(0, 20, "", "", ""));
        assertCode("ETL_INVALID_PAGE", 400, () -> store.listRuns(1000001, 20, "", "", ""));
        assertCode("ETL_INVALID_PAGE", 400, () -> store.listRuns(1, 0, "", "", ""));
        assertCode("ETL_INVALID_PAGE", 400, () -> store.listRuns(1, 101, "", "", ""));
        assertCode("ETL_INVALID_ARGUMENT", 400, () -> store.listRuns(1, 20, "UNKNOWN", "", ""));
        assertCode("ETL_INVALID_ARGUMENT", 400, () -> store.listRuns(1, 20, "running", "", ""));
        assertCode("ETL_INVALID_ARGUMENT", 400, () -> store.listRuns(1, 20, "", "invalid", ""));
        assertCode("ETL_INVALID_ARGUMENT", 400, () -> store.listRuns(1, 20, "", "", repeat('x', 121)));
        assertCode("ETL_INVALID_ARGUMENT", 400, () -> store.listRuns(1, 20, "", "", "a\u0000b"));
        assertEquals(0L, number(store.listRuns(1000000, 100, null, null, null), "total"));
        String run = operationRun(7L, "Compatibility", "QUEUED");
        String flow = (String) store.getRun(run).get("flowId");
        assertEquals(run, id(records(store.listRuns(flow, 1, 20)).get(0)));
    }

    @Test
    void globalRunCountAndRecordsRemainConsistentWhenAnotherActorInsertsBetweenReads() {
        String original = operationRun(7L, "Concurrent Orders", "QUEUED");
        ExecutorService writer = Executors.newSingleThreadExecutor();
        AtomicInteger intercepted = new AtomicInteger();
        JdbcTemplate concurrentReads = new JdbcTemplate(jdbc.getDataSource()) {
            @Override
            public <T> T queryForObject(String sql, Class<T> requiredType, Object... args) {
                T count = super.queryForObject(sql, requiredType, args);
                if (sql.startsWith("SELECT COUNT(*) FROM t_etl_run r") && intercepted.getAndIncrement() == 0) {
                    try {
                        writer.submit(() -> jdbc.update("INSERT INTO t_etl_run (id,flow_id,version_id,version_no,protocol_version,"
                                        + "snapshot_hash,status,execution_generation,create_by,create_time,update_time)"
                                        + " SELECT ?,flow_id,version_id,version_no,protocol_version,snapshot_hash,status,"
                                        + "execution_generation,?,create_time,update_time FROM t_etl_run WHERE id=?",
                                UUID.randomUUID().toString(), 8L, original)).get(5, TimeUnit.SECONDS);
                    } catch (Exception failure) {
                        throw new AssertionError("Concurrent writer did not finish", failure);
                    }
                }
                return count;
            }
        };
        EtlFlowStore listing = new EtlFlowStore(concurrentReads, new DataSourceTransactionManager(jdbc.getDataSource()), json);
        try {
            Map<String, Object> page = listing.listRuns(1, 20, "", "", "");
            assertEquals(1, intercepted.get());
            assertEquals(1L, number(page, "total"));
            assertEquals(1, records(page).size());
            assertEquals(original, id(records(page).get(0)));
            assertEquals(2L, number(store.listRuns(1, 20, "", "", ""), "total"));
        } finally {
            writer.shutdownNow();
        }
    }

    @Test
    void multiSinkRunCommitsSeriallyAndSettlesAsAPartialCommit() throws Exception {
        ObjectNode snapshot = multiSinkSnapshot();
        String flow = createMulti();
        String version = id(store.publish(7L, flow, 1L, "publish-multi", definition -> snapshot));
        // EXP-11D: publication records every sink, not just the first one.
        Map<String, EtlSchemaDiff.NodeSchema> schemas = EtlSchemaDiff.schemas(snapshot, true);
        assertEquals(3, schemas.size());
        assertEquals(EtlSchemaDiff.SOURCE, schemas.get("read_a").nodeRole);
        assertEquals(EtlSchemaDiff.SINK, schemas.get("write_a").nodeRole);
        assertEquals(EtlSchemaDiff.SINK, schemas.get("write_b").nodeRole);
        EtlLineage.Result lineage = EtlLineage.derive(snapshot);
        assertFalse(lineage.isUnavailable());
        assertTrue(lineage.edges.stream().anyMatch(edge -> "write_a".equals(edge.toNode)));
        assertTrue(lineage.edges.stream().anyMatch(edge -> "write_b".equals(edge.toNode)));        String run = id(store.createRun(7L, flow, version, "run-multi", () -> {}));
        String hash = (String) store.getRun(run).get("snapshotHash");
        assertEquals(2, count("t_etl_target_lock"));
        assertEquals(4, count("t_etl_step_run"));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_step_run WHERE node_kind='JDBC_SINK'", Integer.class));

        store.transitionRun(run, 1L, "QUEUED", "STARTING", NONE);
        store.transitionRun(run, 2L, "STARTING", "RUNNING", NONE);

        EtlAdmissionGuard admission = mock(EtlAdmissionGuard.class);
        EtlRunSession session = new EtlRunSession(store, admission, TestExecutionGate.ready(), run, 2L, hash,
                repeat('c', 64), snapshot, null);
        String executable = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
        Process child = new ProcessBuilder(
                java.nio.file.Paths.get(System.getProperty("java.home"), "bin", executable).toString(), "-version")
                .redirectErrorStream(true).start();
        try {
            session.bindProcess(child);
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            try {
                session.exchange(new ByteArrayInputStream(partialFrames(run, hash, snapshot).getBytes(StandardCharsets.UTF_8)), output);
            } catch (java.io.IOException rejected) {
                fail("frames rejected after " + output.size() + " acknowledged bytes: " + rejected.getMessage());
            }
            assertEquals(6, new String(output.toByteArray(), StandardCharsets.UTF_8).trim().split("\n").length);

            Map<String, Object> settled = store.getRun(run);
            assertEquals("PARTIALLY_COMMITTED", settled.get("status"));
            assertNotNull(settled.get("endTime"));
            assertEquals(2, count("t_etl_target_lock"), "A partial commit keeps both reservations until release");
            assertEquals(2, count("t_etl_run_sink_result"));
            JsonNode summary = (JsonNode) store.getRunDetails(run).get("resultSummary");
            assertEquals(7, summary.size());
            assertEquals("FAILED", summary.path("status").asText());
            assertEquals("WRITE_FAILED", summary.path("code").asText());
            assertEquals("PARTIALLY_COMMITTED", summary.path("targetState").asText());
            JsonNode receipts = json.valueToTree(store.getRunDetails(run).get("sinkReceipts"));
            assertEquals(2, receipts.size());
            assertEquals("COMMITTED", receipts.at("/0/status").asText());
            assertEquals(1L, receipts.at("/0/batchedRows").asLong(-1L));
            assertEquals("FAILED", receipts.at("/1/status").asText());
            assertEquals("ROLLED_BACK", receipts.at("/1/targetState").asText());
            assertEquals(0L, receipts.at("/1/batchedRows").asLong(-1L));
            assertFalse(store.getRunFacts(run).containsKey("writtenRows"));

            // PARTIALLY_COMMITTED is absorbing: no settlement and no rewrite is available.
            assertCode("ETL_ILLEGAL_TRANSITION", 409, () -> store.transitionRun(run, 2L, "PARTIALLY_COMMITTED", "SUCCEEDED", COMMIT_CONFIRMED));
            assertCode("ETL_ILLEGAL_TRANSITION", 409, () -> store.transitionRun(run, 2L, "PARTIALLY_COMMITTED", "FAILED", PRE_COMMIT_ROLLBACK_CONFIRMED));
            assertCode("ETL_ILLEGAL_TRANSITION", 409, () -> store.transitionRun(run, 2L, "PARTIALLY_COMMITTED", "COMMIT_OUTCOME_UNKNOWN", NONE));
            assertCode("ETL_PARTIAL_COMMIT_UNRESOLVED", 409, () -> store.recordMultiSinkResultObservation(run, 2L, hash,
                    json.createObjectNode().put("status", "FAILED").put("code", "WRITE_FAILED")
                            .put("targetState", "PARTIALLY_COMMITTED").put("readRows", 99).put("batchedRows", 1)
                            .put("valueBytes", 8).put("elapsedMillis", 9), null, null));
            store.recordMultiSinkResultObservation(run, 2L, hash, summary, null, sinkSection());

            assertTrue(child.waitFor(10L, TimeUnit.SECONDS));
            assertTrue(session.executionExited());
            EtlRunSession.ClosedExecution closed = session.closedExecution();
            assertNotNull(closed);
            assertFalse(closed.rejectRole());
            store.releaseUncommittedSinkLocks(closed);
            assertEquals(1, count("t_etl_target_lock"));
            assertTrue(store.isTargetLocked(TARGET));
            assertFalse(store.isTargetLocked(repeat('b', 64)));
            assertCode("ETL_STATE_CONFLICT", 409, () -> store.releaseUncommittedSinkLocks(closed));
            // The committed table stays reserved: reuse is a busy target, never a silent overwrite.
            assertCode("ETL_TARGET_BUSY", 409, () -> store.createRun(7L, flow, version, "run-again", () -> {}));
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                assertTrue(child.waitFor(5L, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    void multiSinkInterruptionAfterOneCommitStaysUnknownAndKeepsBothReservations() throws Exception {
        ObjectNode snapshot = multiSinkSnapshot();
        String flow = createMulti();
        String version = id(store.publish(7L, flow, 1L, "publish-unknown", definition -> snapshot));
        String run = id(store.createRun(7L, flow, version, "run-unknown", () -> {}));
        String hash = (String) store.getRun(run).get("snapshotHash");
        store.transitionRun(run, 1L, "QUEUED", "STARTING", NONE);
        store.transitionRun(run, 2L, "STARTING", "RUNNING", NONE);
        store.transitionRun(run, 2L, "RUNNING", "COMMITTING", NONE);
        // Out of order: order 1 belongs to the frozen first sink, not to the second one.
        assertCode("ETL_STATE_CONFLICT", 409, () -> store.recordSinkCommit(run, 2L, hash, "write_b", 1));
        store.recordSinkCommit(run, 2L, hash, "write_a", 1);
        EtlRunSession session = new EtlRunSession(store, mock(EtlAdmissionGuard.class), TestExecutionGate.ready(),
                run, 2L, hash, repeat('c', 64), snapshot, null);
        session.interrupted();
        assertEquals("COMMIT_OUTCOME_UNKNOWN", store.getRun(run).get("status"));
        assertEquals(2, count("t_etl_target_lock"), "An unknown outcome never releases a reservation");
        JsonNode receipts = json.valueToTree(store.getRunDetails(run).get("sinkReceipts"));
        assertEquals(2, receipts.size());
        assertEquals("write_a", receipts.at("/0/nodeId").asText());
        assertEquals("COMMITTED", receipts.at("/0/status").asText());
        assertEquals("COMMITTED", receipts.at("/0/targetState").asText());
        assertEquals("write_b", receipts.at("/1/nodeId").asText());
        assertEquals("UNKNOWN", receipts.at("/1/status").asText());
        assertEquals("UNKNOWN", receipts.at("/1/targetState").asText());
        for (JsonNode receipt : receipts) {
            assertFalse(receipt.hasNonNull("readRows"));
            assertFalse(receipt.hasNonNull("batchedRows"));
            assertFalse(receipt.has("targetKey"));
            assertFalse(receipt.has("sinkJson"));
        }
        assertEquals(0, count("t_etl_run_result"));
        assertEquals(1, count("t_etl_run_sink_result"));
        assertEquals(2, count("t_etl_target_lock"));
        // A missing commit prefix can never be described as a partial commit.
        assertCode("ETL_ILLEGAL_TRANSITION", 409, () -> store.transitionRun(run, 2L, "COMMIT_OUTCOME_UNKNOWN", "PARTIALLY_COMMITTED", NONE));
    }

    @Test
    void multiSinkDetailsDoNotMixCommitOnlyHeaderAndConcurrentResult() throws Exception {
        ObjectNode frozen = multiSinkSnapshot();
        String flow = createMulti();
        String version = id(store.publish(7L, flow, 1L, "publish-race", ignored -> frozen));
        String run = id(store.createRun(7L, flow, version, "run-race", () -> { }));
        String hash = (String) store.getRun(run).get("snapshotHash");
        store.transitionRun(run, 1, "QUEUED", "STARTING", NONE);
        store.transitionRun(run, 2, "STARTING", "RUNNING", NONE);
        store.transitionRun(run, 2, "RUNNING", "COMMITTING", NONE);
        store.recordSinkCommit(run, 2L, hash, "write_a", 1);
        store.recordSinkCommit(run, 2L, hash, "write_b", 2);
        store.transitionRun(run, 2, "COMMITTING", "SUCCEEDED", COMMIT_CONFIRMED);
        ObjectNode summary = json.createObjectNode().put("status", "SUCCEEDED").put("code", "NONE")
                .put("targetState", "COMMITTED").put("readRows", 2).put("batchedRows", 2)
                .put("valueBytes", 16).put("elapsedMillis", 9);
        ArrayNode section = sinkSection();
        section.set(1, ((ObjectNode) section.get(0)).deepCopy().put("nodeId", "write_b"));
        AtomicInteger intercepted = new AtomicInteger();
        JdbcTemplate delayed = new JdbcTemplate(jdbc.getDataSource()) {
            @Override public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
                if (sql.contains("sink_json FROM t_etl_run_sink_result ") && intercepted.getAndIncrement() == 0) {
                    // REQUIRES_NEW suspends the reader and commits the entire RESULT on a separate connection.
                    store.recordMultiSinkResultObservation(run, 2L, hash, summary, null, section);
                }
                return super.query(sql, mapper, args);
            }
        };
        EtlFlowStore reading = new EtlFlowStore(delayed, new DataSourceTransactionManager(jdbc.getDataSource()), json);
        JsonNode before = json.valueToTree(reading.getRunDetails(run));
        assertEquals(1, intercepted.get());
        assertFalse(before.hasNonNull("resultSummary"));
        JsonNode after = json.valueToTree(store.getRunDetails(run));
        assertEquals(2, after.at("/resultSummary/batchedRows").asInt(-1));
        for (int i = 0; i < 2; i++) {
            String path = "/sinkReceipts/" + i;
            assertEquals("COMMITTED", before.at(path + "/status").asText());
            assertFalse(before.at(path).hasNonNull("readRows"));
            assertFalse(before.at(path).hasNonNull("batchedRows"));
            assertEquals("COMMITTED", after.at(path + "/status").asText());
            assertEquals(1L, after.at(path + "/readRows").asLong(-1L));
            assertEquals(1L, after.at(path + "/batchedRows").asLong(-1L));
        }
        // A damaged frozen plan is not evidence that multiple endpoints made comparison inapplicable.
        assertEquals(hash, jdbc.queryForObject("SELECT snapshot_hash FROM t_etl_flow_version WHERE id=?", String.class, version));
        assertEquals(1, jdbc.update("UPDATE t_etl_flow_version SET snapshot_json=? WHERE id=? AND snapshot_hash=?",
                "{}", version, hash));
        assertCode("ETL_SNAPSHOT_CORRUPT", 503, () -> store.getRunDetails(run));
        assertCode("ETL_SNAPSHOT_CORRUPT", 503, () -> new EtlReconcileService(jdbc, null, null, store, json).reconcileRun(run));
        assertEquals("SUCCEEDED", store.getRun(run).get("status"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"targetKey", "generation", "hash", "nodeId", "order", "status", "code", "targetState",
            "read", "batched", "bytes", "elapsed", "raw", "duplicateField", "aggregate", "orphan"})
    void multiSinkReceiptsDiscardUntrustedFactsWithoutTouchingCoordination(String bad) throws Exception {
        ObjectNode frozen = multiSinkSnapshot();
        String flow = createMulti();
        String version = id(store.publish(7L, flow, 1L, "publish-corrupt", ignored -> frozen));
        String run = id(store.createRun(7L, flow, version, "run-corrupt", () -> { }));
        String hash = (String) store.getRun(run).get("snapshotHash");
        store.transitionRun(run, 1L, "QUEUED", "STARTING", NONE);
        store.transitionRun(run, 2L, "STARTING", "RUNNING", NONE);
        store.transitionRun(run, 2L, "RUNNING", "COMMITTING", NONE);
        store.recordSinkCommit(run, 2L, hash, "write_a", 1);
        store.recordSinkCommit(run, 2L, hash, "write_b", 2);
        store.transitionRun(run, 2L, "COMMITTING", "SUCCEEDED", COMMIT_CONFIRMED);
        ObjectNode summary = json.createObjectNode().put("status", "SUCCEEDED").put("code", "NONE")
                .put("targetState", "COMMITTED").put("readRows", 2).put("batchedRows", 2)
                .put("valueBytes", 16).put("elapsedMillis", 9);
        ArrayNode section = sinkSection();
        section.set(1, ((ObjectNode) section.get(0)).deepCopy().put("nodeId", "write_b"));
        store.recordMultiSinkResultObservation(run, 2L, hash, summary, null, section);
        assertEquals(2L, store.getRunFacts(run).get("writtenRows"));
        assertEquals(2, count("t_etl_run_sink_result"));
        assertEquals("write_b", jdbc.queryForObject("SELECT node_id FROM t_etl_run_sink_result WHERE run_id=? AND commit_order=2", String.class, run));
        String change;
        Object value;
        switch (bad) {
            case "targetKey": change = "target_key"; value = TARGET; break;
            case "generation": change = "execution_generation"; value = 1; break;
            case "hash": change = "snapshot_hash"; value = repeat('f', 64); break;
            case "nodeId": change = "node_id"; value = "intruder"; break;
            case "order": change = "commit_order"; value = 1; break;
            case "status": change = "status"; value = "FAILED"; break;
            case "code": change = "code"; value = "WRITE_FAILED"; break;
            case "targetState": change = "target_state"; value = "UNKNOWN"; break;
            case "read": change = "read_rows"; value = null; break;
            case "batched": change = "batched_rows"; value = -1; break;
            case "bytes": change = "value_bytes"; value = 9; break;
            case "elapsed": change = "elapsed_millis"; value = 99; break;
            case "raw": change = "sink_json"; value = "{not a receipt"; break;
            case "duplicateField": change = "sink_json"; value = "{\"readRows\":2," + section.get(1).toString().substring(1); break;
            case "aggregate":
                change = null;
                value = summary.put("readRows", 3).put("batchedRows", 3).toString();
                assertEquals(1, jdbc.update("UPDATE t_etl_run_result SET summary_json=? WHERE id=?", value, run));
                break;
            case "orphan":
                change = null;
                value = null;
                assertEquals(1, jdbc.update("DELETE FROM t_etl_run_result WHERE id=?", run));
                break;
            default: throw new AssertionError(bad);
        }
        if (change != null) assertEquals(1, jdbc.update("UPDATE t_etl_run_sink_result SET " + change
                + "=? WHERE run_id=? AND node_id='write_b'", value, run));
        JsonNode view = json.valueToTree(store.getRunDetails(run).get("sinkReceipts"));
        assertEquals(2, view.size());
        assertEquals("write_b", view.at("/1/nodeId").asText());
        assertEquals(2, view.at("/1/commitOrder").asInt());
        assertEquals("UNKNOWN", view.at("/1/status").asText());
        assertEquals("UNKNOWN", view.at("/1/targetState").asText());
        assertFalse(view.get(1).hasNonNull("readRows"));
        assertFalse(view.get(1).hasNonNull("batchedRows"));
        assertFalse(view.toString().contains("intruder"));
        assertFalse(store.getRunFacts(run).containsKey("writtenRows"));
        assertFalse(store.getRun(run).containsKey("sinkReceipts"));
        assertEquals("SUCCEEDED", store.getRun(run).get("status"));
        assertEquals(2, count("t_etl_run_sink_result"));
        assertEquals(0, count("t_etl_target_lock"));
    }

    private ObjectNode frame(String run, String hash, String type, long sequence, String sinkNodeId) {
        ObjectNode frame = json.createObjectNode().put("protocolVersion", 1).put("type", type).put("runId", run)
                .put("generation", 2L).put("snapshotHash", hash).put("nonce", repeat('c', 64)).put("seq", sequence);
        if (sinkNodeId != null) frame.put("sinkNodeId", sinkNodeId);
        return frame;
    }

    private String partialFrames(String run, String hash, JsonNode snapshot) {
        StringBuilder frames = new StringBuilder();
        for (String type : Arrays.asList("MAY_WRITE")) frames.append(frame(run, hash, type, 1L, null)).append('\n');
        frames.append(frame(run, hash, "BEFORE_COMMIT", 2L, "write_a")).append('\n');
        frames.append(frame(run, hash, "AFTER_COMMIT", 3L, "write_a")).append('\n');
        frames.append(frame(run, hash, "BEFORE_COMMIT", 4L, "write_b")).append('\n');
        frames.append(frame(run, hash, "AFTER_ROLLBACK", 5L, null)).append('\n');
        ObjectNode result = frame(run, hash, "RESULT", 6L, null).put("status", "FAILED").put("code", "WRITE_FAILED")
                .put("targetState", "PARTIALLY_COMMITTED").put("readRows", 2L).put("batchedRows", 1L)
                .put("valueBytes", 8L).put("elapsedMillis", 9L).put("cardinalityVersion", 2);
        result.set("sinks", sinkSection());
        frames.append(result).append('\n');
        return frames.toString();
    }

    private ArrayNode sinkSection() {
        ArrayNode sinks = json.createArrayNode();
        sinks.addObject().put("nodeId", "write_a").put("status", "SUCCEEDED").put("code", "NONE")
                .put("targetState", "COMMITTED").put("readRows", 1L).put("batchedRows", 1L)
                .put("valueBytes", 8L).put("elapsedMillis", 5L);
        sinks.addObject().put("nodeId", "write_b").put("status", "FAILED").put("code", "WRITE_FAILED")
                .put("targetState", "ROLLED_BACK").put("readRows", 1L).put("batchedRows", 0L)
                .put("valueBytes", 0L).put("elapsedMillis", 4L);
        return sinks;
    }

    private ObjectNode multiSinkDefinition() {
        ObjectNode definition = json.createObjectNode().put("protocolVersion", 2);
        ArrayNode nodes = definition.putArray("nodes");
        ObjectNode source = nodes.addObject().put("id", "read_a").put("kind", "FILE_SOURCE").putObject("config")
                .put("assetId", "00000000-0000-8000-8000-000000000001").put("format", "JSON_ARRAY");
        source.putArray("fields").addObject().put("name", "id").put("type", "INT64").put("nullable", false);
        ObjectNode project = nodes.addObject().put("id", "project").put("kind", "MAP").putObject("config");
        project.putArray("mappings").addObject().put("source", "id").put("target", "id");
        nodes.addObject().put("id", "write_a").put("kind", "JDBC_SINK").putObject("config")
                .put("dataSourceId", 2L).put("schema", "public").put("table", "out_a");
        nodes.addObject().put("id", "write_b").put("kind", "JDBC_SINK").putObject("config")
                .put("dataSourceId", 2L).put("schema", "public").put("table", "out_b");
        ArrayNode edges = definition.putArray("edges");
        edges.addObject().put("id", "a").put("source", "read_a").put("sourcePort", "out").put("target", "project").put("targetPort", "in");
        edges.addObject().put("id", "b").put("source", "project").put("sourcePort", "out").put("target", "write_a").put("targetPort", "in");
        edges.addObject().put("id", "c").put("source", "project").put("sourcePort", "out").put("target", "write_b").put("targetPort", "in");
        return EtlDagContract.validate(definition);
    }

    private String createMulti() throws Exception {
        return id(store.create(7L, UUID.randomUUID().toString(), "Multi", "", multiSinkDefinition()));
    }

    /** read_a -> project -> write_a (TARGET) and write_b (other table), the minimal v6 plan. */
    private ObjectNode multiSinkSnapshot() {
        ObjectNode frozenDefinition = multiSinkDefinition();
        ObjectNode compiled = EtlDagPlanner.compile(frozenDefinition);
        ObjectNode frozen = json.createObjectNode().put("protocolVersion", 2).put("capabilityVersion", "file-dag-v6");
        frozen.set("definition", frozenDefinition);
        ObjectNode plan = frozen.putObject("plan");
        ArrayNode frozenFields = json.createArrayNode();
        frozenFields.addObject().put("name", "id").put("type", "INT64").put("nullable", false);
        plan.putArray("sources").addObject().put("nodeId", "read_a")
                .put("assetId", "00000000-0000-8000-8000-000000000001").put("sizeBytes", 100L)
                .put("sha256", repeat('a', 64)).put("storageIdentity", repeat('b', 64)).put("format", "JSON_ARRAY")
                .set("fields", frozenFields);
        plan.set("steps", compiled.get("steps"));
        ArrayNode sinks = plan.putArray("sinks");
        char[] identities = {'a', 'b'};
        for (int index = 0; index < 2; index++) {
            String suffix = index == 0 ? "a" : "b";
            JsonNode output = compiled.get("sinks").get(index).get("outputFields");
            ObjectNode sink = sinks.addObject().put("nodeId", "write_" + suffix).put("connectionId", 2L)
                    .put("configurationHash", repeat('c', 64)).put("dialect", "POSTGRESQL").put("catalog", "warehouse")
                    .put("schema", "public").put("table", "out_" + suffix)
                    .put("tableIdentity", repeat(identities[index], 64)).put("serverIdentity", repeat('e', 64))
                    .put("driverName", "PostgreSQL JDBC Driver").put("driverVersion", "42.7.1")
                    .put("serverMajorVersion", 16);
            sink.putArray("primaryKeys").add("id");
            sink.putArray("columns").addObject().put("name", "id").put("type", "INT64").put("nullable", false)
                    .put("unsigned", false).put("generated", false).put("precision", 19).put("scale", 0);
            sink.set("outputFields", output.deepCopy());
            sink.set("mappings", EtlChainPlanner.identityMappings(output));
            sink.set("budgets", frozenDefinition.path("nodes").get(2 + index).get("config").deepCopy());
        }
        frozen.putArray("connections").addObject().put("id", 2L).put("configurationHash", repeat('c', 64))
                .put("credentialRef", "datasource:2");
        frozen.putArray("targetKeys").add(TARGET).add(repeat('b', 64));
        EtlDagPlanner.validateSnapshot(frozen);
        return frozen;
    }

    private String operationRun(long actorId, String name, String status) {        String flow = id(store.create(actorId, UUID.randomUUID().toString(), name, "", graph()));
        String target = UUID.randomUUID().toString().replace("-", "");
        String version = id(store.publish(actorId, flow, 1L, "publish", definition -> snapshot(definition, target + target)));
        String run = id(store.createRun(actorId, flow, version, "run", () -> {}));
        jdbc.update("UPDATE t_etl_run SET status=? WHERE id=?", status, run);
        return run;
    }

    private String create() throws Exception { return id(store.create(7L, UUID.randomUUID().toString(), "Flow", "", graph())); }
    private Map<String, Object> publish(String flow) { return store.publish(7L, flow, 1L, "publish", definition -> snapshot(graph(), TARGET)); }
    private String queuedRun() throws Exception { String flow = create(); return id(store.createRun(7L, flow, id(publish(flow)), "trigger", () -> {})); }
    private String committingRun() throws Exception {
        String run = queuedRun();
        store.transitionRun(run, 1L, "QUEUED", "STARTING", NONE);
        store.transitionRun(run, 2L, "STARTING", "RUNNING", NONE);
        store.transitionRun(run, 2L, "RUNNING", "COMMITTING", NONE);
        return run;
    }
    private ObjectNode graph() {
        try { return (ObjectNode) json.readTree("{\"protocolVersion\":1,\"nodes\":[{\"id\":\"source\",\"kind\":\"JDBC_SOURCE\",\"config\":{}},{\"id\":\"map\",\"kind\":\"MAP\",\"config\":{}},{\"id\":\"sink\",\"kind\":\"JDBC_SINK\",\"config\":{}}],\"edges\":[]}"); }
        catch (java.io.IOException failure) { throw new AssertionError(failure); }
    }
    private ObjectNode httpGraph(String url) {
        ObjectNode graph = graph();
        ObjectNode source = (ObjectNode) graph.path("nodes").get(0);
        source.put("kind", "HTTP_SOURCE");
        ObjectNode config = source.putObject("config").put("url", url).put("format", "CSV").put("maxBytes", 65536);
        config.putArray("fields").addObject().put("name", "id").put("type", "INT64").put("nullable", false);
        ((ObjectNode) graph.path("nodes").get(1).path("config")).putArray("mappings").addObject().put("source", "id").put("target", "id");
        ((ObjectNode) graph.path("nodes").get(2).path("config")).put("dataSourceId", 17L).put("schema", "public").put("table", "target");
        graph.withArray("edges").addObject().put("id", "e1").put("source", "source").put("sourcePort", "out").put("target", "map").put("targetPort", "in");
        graph.withArray("edges").addObject().put("id", "e2").put("source", "map").put("sourcePort", "out").put("target", "sink").put("targetPort", "in");
        return EtlGraphContract.validate(graph);
    }
    private ObjectNode httpSnapshot(JsonNode definition) {
        ObjectNode frozen = snapshot(definition, TARGET).put("capabilityVersion", "http-jdbc-v1");
        JsonNode config = definition.path("nodes").get(0).path("config");
        ObjectNode source = json.valueToTree(new EtlHttpPolicy("https://etl.example.com").freeze(config.path("url").textValue()));
        source.put("nodeId", "source").put("format", config.path("format").textValue()).put("maxBytes", config.path("maxBytes").longValue());
        source.set("fields", config.path("fields").deepCopy());
        frozen.putObject("plan").set("source", source);
        return frozen;
    }
    private ObjectNode dagSnapshot(boolean stringStage) {
        ObjectNode definition = json.createObjectNode().put("protocolVersion", 2);
        ArrayNode nodes = definition.putArray("nodes");
        ObjectNode config = json.createObjectNode().put("assetId", "00000000-0000-8000-8000-000000000001").put("format", "JSON_ARRAY");
        config.putArray("fields").addObject().put("name", "name").put("type", "STRING").put("nullable", false).put("maxLength", 50);
        nodes.addObject().put("id", "read_a").put("kind", "FILE_SOURCE").set("config", config.deepCopy());
        nodes.addObject().put("id", "read_b").put("kind", "FILE_SOURCE").set("config", config.deepCopy());
        nodes.addObject().put("id", "merge").put("kind", "UNION_ALL").putObject("config");
        nodes.addObject().put("id", "write").put("kind", "JDBC_SINK").putObject("config")
                .put("dataSourceId", 2L).put("schema", "public").put("table", "output_rows");
        ArrayNode edges = definition.putArray("edges");
        edges.addObject().put("id", "a").put("source", "read_a").put("sourcePort", "out").put("target", "merge").put("targetPort", "in0");
        edges.addObject().put("id", "b").put("source", "read_b").put("sourcePort", "out").put("target", "merge").put("targetPort", "in1");
        edges.addObject().put("id", "c").put("source", "merge").put("sourcePort", "out").put("target", stringStage ? "trim" : "write").put("targetPort", "in");
        if (stringStage) {
            nodes.addObject().put("id", "trim").put("kind", "STRING").putObject("config").putArray("fields")
                    .addObject().put("name", "name").put("action", "TRIM");
            edges.addObject().put("id", "d").put("source", "trim").put("sourcePort", "out").put("target", "write").put("targetPort", "in");
        }
        definition = EtlDagContract.validate(definition);
        ObjectNode compiled = EtlDagPlanner.compile(definition);
        ObjectNode frozen = json.createObjectNode().put("protocolVersion", 2).put("capabilityVersion", EtlDagPlanner.capability(definition));
        frozen.set("definition", definition);
        ObjectNode plan = frozen.putObject("plan");
        ArrayNode sources = plan.putArray("sources");
        for (String source : Arrays.asList("read_a", "read_b")) {
            sources.addObject().put("nodeId", source).put("assetId", config.path("assetId").asText())
                    .put("sizeBytes", 100L).put("sha256", repeat('a', 64)).put("storageIdentity", repeat('b', 64))
                    .put("format", "JSON_ARRAY").set("fields", config.get("fields").deepCopy());
        }
        ObjectNode sink = plan.putObject("sink").put("nodeId", "write").put("connectionId", 2L).put("configurationHash", repeat('c', 64))
                .put("dialect", "POSTGRESQL").put("catalog", "warehouse").put("schema", "public").put("table", "output_rows")
                .put("tableIdentity", TARGET).put("serverIdentity", repeat('e', 64)).put("driverName", "PostgreSQL JDBC Driver")
                .put("driverVersion", "42.7.1").put("serverMajorVersion", 16);
        sink.putArray("columns"); sink.putArray("primaryKeys");
        plan.set("steps", compiled.get("steps")); plan.set("outputFields", compiled.get("outputFields"));
        plan.set("mappings", EtlChainPlanner.identityMappings(compiled.get("outputFields")));
        for (JsonNode node : definition.get("nodes")) {
            if ("JDBC_SINK".equals(node.path("kind").asText())) plan.set("budgets", node.get("config").deepCopy());
        }
        frozen.putArray("connections").addObject().put("id", 2L).put("configurationHash", repeat('c', 64)).put("credentialRef", "datasource:2");
        frozen.putArray("targetKeys").add(TARGET);
        EtlDagPlanner.validateSnapshot(frozen);
        return frozen;
    }
    private ObjectNode snapshot(JsonNode graph, String... targets) {
        ObjectNode node = json.createObjectNode().put("protocolVersion", 1);
        node.set("definition", graph.deepCopy());
        node.putArray("connections");
        for (String target : targets) { node.withArray("targetKeys").add(target); }
        return node;
    }
    private void assertJsonEquals(JsonNode expected, Object actual) {
        assertTrue(actual instanceof JsonNode);
        try { assertEquals(json.readTree(expected.toString()), json.readTree(actual.toString())); }
        catch (java.io.IOException invalid) { throw new AssertionError(invalid); }
    }
    private int count(String table) { return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class); }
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
    @SafeVarargs private static List<Object> concurrent(Callable<Object>... actions) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(actions.length);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Object>> futures = new ArrayList<>();
            for (Callable<Object> action : actions) { futures.add(executor.submit(() -> { assertTrue(start.await(10, TimeUnit.SECONDS)); return action.call(); })); }
            start.countDown();
            List<Object> results = new ArrayList<>();
            for (Future<Object> future : futures) { results.add(future.get(20, TimeUnit.SECONDS)); }
            return results;
        } finally { executor.shutdownNow(); }
    }
}

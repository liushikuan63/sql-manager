package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.security.DataSourcePasswordCipher;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.config.TestExecutionGate;
import com.sqlmanager.mapper.DataSourceMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** EXP-13A A5/A6: only a SUCCEEDED run may advance the watermark. */
class EtlWatermarkAdvanceTest {
    private final ObjectMapper json = new ObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .setNodeFactory(JsonNodeFactory.withExactBigDecimals(true));
    private JdbcTemplate jdbc;
    private EtlFlowStore store;
    private EtlRunService service;
    private EtlWatermarkStore watermarks;

    @BeforeEach
    void setUp() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:etl-watermark-advance-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(ds);
        jdbc = new JdbcTemplate(ds);
        store = new EtlFlowStore(jdbc, new DataSourceTransactionManager(ds), json);
        watermarks = new EtlWatermarkStore(jdbc, new DataSourceTransactionManager(ds), json);
        Path java = Paths.get(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java");
        Path jar = Files.createTempFile("worker-", ".jar");
        EtlAdmissionGuard admission = mock(EtlAdmissionGuard.class);
        when(admission.admitRun(any())).thenAnswer(invocation -> ((Supplier<?>) invocation.getArgument(0)).get());
        RuntimeExecutionGate gate = TestExecutionGate.ready();
        service = new EtlRunService(store, mock(EtlFileStore.class), new EtlHttpPolicy(""), admission,
                mock(DataSourceMapper.class), mock(DataSourcePasswordCipher.class), gate, json,
                java.toString(), jar.toString());
        service.setWatermarkStore(watermarks);
    }

    @Test
    void succeededRunAdvancesAndUnknownRunNeverDoes() throws Exception {
        String succeeded = run("SUCCEEDED");
        service.advanceWatermark(succeeded, cursor(), snapshot());
        assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_watermark", Long.class));

        String unknown = run("COMMIT_OUTCOME_UNKNOWN");
        service.advanceWatermark(unknown, cursor(), snapshot());
        assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_watermark", Long.class),
                "an UNKNOWN outcome must never advance the watermark");
        assertEquals(succeeded, jdbc.queryForObject(
                "SELECT committed_run_id FROM t_etl_watermark", String.class));
    }

    @Test
    void failedRunNeverAdvances() throws Exception {
        String failed = run("FAILED");
        service.advanceWatermark(failed, cursor(), snapshot());
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_watermark", Long.class));
    }

    // ------------------------------------------------------------------------ fixtures

    private JsonNode cursor() throws Exception {
        return json.readTree("{\"cols\":[\"id\"],\"typeTags\":[\"INT64\"],\"values\":[10]}");
    }

    private JsonNode snapshot() throws Exception {
        return json.readTree("{\"plan\":{\"source\":{\"nodeId\":\"source\","
                + "\"watermarkMode\":\"APPEND_ONLY\",\"watermarkColumns\":[\"id\"]}}}");
    }

    private String run(String terminal) throws Exception {
        String flow = (String) store.create(7L, "flow-" + UUID.randomUUID(), "Watermark flow", "", graph()).get("id");
        String version = (String) store.publish(7L, flow, 1L, "publish-" + UUID.randomUUID(),
                definition -> snapshot(definition, target())).get("id");
        String run = (String) store.createRun(7L, flow, version, "run-" + UUID.randomUUID(), null, () -> {}).get("id");
        store.transitionRun(run, 1L, "QUEUED", "STARTING", EtlFlowStore.OutcomeEvidence.NONE);
        store.transitionRun(run, 2L, "STARTING", "RUNNING", EtlFlowStore.OutcomeEvidence.NONE);
        if ("FAILED".equals(terminal)) {
            store.transitionRun(run, 2L, "RUNNING", "FAILED",
                    EtlFlowStore.OutcomeEvidence.NO_WRITE_ATTEMPT_CONFIRMED);
            return run;
        }
        store.transitionRun(run, 2L, "RUNNING", "COMMITTING", EtlFlowStore.OutcomeEvidence.NONE);
        EtlFlowStore.OutcomeEvidence evidence = "SUCCEEDED".equals(terminal)
                ? EtlFlowStore.OutcomeEvidence.COMMIT_CONFIRMED
                : EtlFlowStore.OutcomeEvidence.NONE;
        store.transitionRun(run, 2L, "COMMITTING", terminal, evidence);
        return run;
    }

    private String target() {
        return String.format(java.util.Locale.ROOT, "%064d", System.nanoTime() % 1_000_000_000L);
    }

    private ObjectNode graph() throws Exception {
        return (ObjectNode) json.readTree("{\"protocolVersion\":1,\"nodes\":["
                + "{\"id\":\"source\",\"kind\":\"JDBC_SOURCE\",\"config\":{}},"
                + "{\"id\":\"map\",\"kind\":\"MAP\",\"config\":{}},"
                + "{\"id\":\"sink\",\"kind\":\"JDBC_SINK\",\"config\":{}}],\"edges\":[],"
                + "\"parameters\":[]}");
    }

    private ObjectNode snapshot(JsonNode definition, String target) {
        ObjectNode node = json.createObjectNode().put("protocolVersion", 1);
        node.set("definition", definition.deepCopy());
        node.putArray("connections");
        node.withArray("targetKeys").add(target);
        return node;
    }
}

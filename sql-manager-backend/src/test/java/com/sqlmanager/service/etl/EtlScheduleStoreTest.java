package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

class EtlScheduleStoreTest {
    private final ObjectMapper json = new ObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .setNodeFactory(JsonNodeFactory.withExactBigDecimals(true));
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-10T09:00:00Z"), ZoneOffset.UTC);
    private JdbcTemplate jdbc;
    private EtlScheduleStore store;

    @BeforeEach
    void setUp() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:etl-schedule-store-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(ds);
        jdbc = new JdbcTemplate(ds);
        store = new EtlScheduleStore(jdbc, new DataSourceTransactionManager(ds), json, clock);
    }

    @Test
    void createFreezesVersionAndParametersAndSurvivesLaterPublish() {
        String flow = flow("daily-window");
        String versionOne = version(flow, 1, 1, "{\"protocolVersion\":1,\"nodes\":[],\"parameters\":[{\"name\":\"window\",\"type\":\"STRING\",\"required\":true}]}");
        ObjectNode overrides = json.createObjectNode().put("window", "2026-12-01");
        Map<String, Object> created = store.create(7L, "  Daily window  ", flow, versionOne, "0 0 2 * * *",
                "Asia/Shanghai", overrides, null, 60, 10, null, true);

        assertEquals(flow, created.get("flowId"));
        assertEquals(versionOne, created.get("versionId"));
        assertEquals(1L, created.get("versionNo"));
        assertEquals("Daily window", created.get("name"));
        assertEquals("2026-12-01", ((com.fasterxml.jackson.databind.JsonNode) created.get("parameters")).path("window").asText());
        assertTrue(String.valueOf(created.get("parametersHash")).matches("[0-9a-f]{64}"));

        String versionTwo = version(flow, 2, 2, "{\"protocolVersion\":1,\"nodes\":[]}");
        assertNotEquals(versionOne, versionTwo);
        Map<String, Object> reread = store.get(String.valueOf(created.get("id")));
        assertEquals(versionOne, reread.get("versionId"));
        assertEquals(1L, reread.get("versionNo"));
        assertEquals(created.get("parametersHash"), reread.get("parametersHash"));
    }

    @Test
    void retryDeadlineRoundsUpOnlyWhenItExceedsColumnPrecision() {
        jdbc.execute("ALTER TABLE t_etl_schedule_slot ALTER COLUMN next_attempt_at TIMESTAMP(0)");
        String flow = flow("whole-second-deadlines");
        String version = version(flow, 1, 1, "{\"protocolVersion\":1,\"nodes\":[]}");
        String schedule = String.valueOf(store.create(7L, "second", flow, version, "0 0 * * * *",
                "UTC", null, "SKIP", 60, 10, "SKIP", true).get("id"));
        EtlScheduleStore.SlotRecord slot = store.insertSlotIfAbsent(schedule, schedule + ":2026-12-10T09:00:00Z",
                clock.instant(), "2026-12-10T09:00:00", "PENDING");
        String deadline = "SELECT next_attempt_at FROM t_etl_schedule_slot WHERE id=?";

        store.markRetry(slot.id, "ETL_TARGET_BUSY", clock.instant().plusMillis(1001));
        assertEquals(clock.instant().plusSeconds(2), jdbc.queryForObject(deadline, Timestamp.class, slot.id).toInstant());
        store.markRetry(slot.id, "ETL_TARGET_BUSY", clock.instant().plusSeconds(3));
        assertEquals(clock.instant().plusSeconds(3), jdbc.queryForObject(deadline, Timestamp.class, slot.id).toInstant());
    }

    @Test
    void duplicateSlotKeyIsSingleRowEvenUnderConcurrency() throws Exception {
        String flow = flow("slot-cas");
        String version = version(flow, 1, 1, "{\"protocolVersion\":1,\"nodes\":[]}");
        String schedule = String.valueOf(store.create(7L, "slot", flow, version, "0 0 * * * *",
                "UTC", null, "SKIP", 60, 10, "SKIP", true).get("id"));

        ExecutorService pool = Executors.newFixedThreadPool(8);
        List<Callable<String>> work = new ArrayList<>();
        for (int index = 0; index < 8; index++) {
            work.add(() -> {
                EtlScheduleStore.SlotRecord slot = store.insertSlotIfAbsent(schedule, schedule + ":2026-12-10T10:00:00Z",
                        Instant.parse("2026-12-10T10:00:00Z"), "2026-12-10T10:00:00", "PENDING");
                return slot == null ? "null" : slot.id;
            });
        }
        List<Future<String>> results = pool.invokeAll(work);
        pool.shutdown();
        String first = results.get(0).get();
        for (Future<String> result : results) { assertEquals(first, result.get()); }
        assertEquals(1, count("t_etl_schedule_slot"));
    }

    @Test
    void invalidParametersAndIdentityAreRejectedWithScheduleCode() {
        String flow = flow("invalid");
        String version = version(flow, 1, 1,
                "{\"protocolVersion\":1,\"nodes\":[],\"parameters\":[{\"name\":\"window\",\"type\":\"STRING\",\"required\":true}]}");
        ObjectNode unknown = json.createObjectNode().put("other", "x");
        assertCode("ETL_SCHEDULE_INVALID", () -> store.create(7L, "bad", flow, version, "0 0 2 * * *",
                "UTC", unknown, "SKIP", 60, 10, "SKIP", true));
        assertCode("ETL_SCHEDULE_INVALID", () -> store.create(0L, "bad", flow, version, "0 0 2 * * *",
                "UTC", null, "SKIP", 60, 10, "SKIP", true));
        assertCode("ETL_SCHEDULE_INVALID", () -> store.create(7L, "bad", flow, version, "not-a-cron",
                "UTC", null, "SKIP", 60, 10, "SKIP", true));
        assertCode("ETL_SCHEDULE_INVALID", () -> store.create(7L, "bad", flow, version, "0 0 2 * * *",
                "Not/AZone", null, "SKIP", 60, 10, "SKIP", true));
        assertEquals(0, count("t_etl_schedule"));
    }

    @Test
    void enableDisableIsIdempotentAndMissingIs404() {
        String flow = flow("toggle");
        String version = version(flow, 1, 1, "{\"protocolVersion\":1,\"nodes\":[]}");
        String id = String.valueOf(store.create(7L, "toggle", flow, version, "0 0 2 * * *",
                "UTC", null, "SKIP", 60, 10, "SKIP", true).get("id"));
        assertEquals(false, store.setEnabled(id, false).get("enabled"));
        assertEquals(false, store.setEnabled(id, false).get("enabled"));
        assertEquals(true, store.setEnabled(id, true).get("enabled"));
        assertCode("ETL_SCHEDULE_NOT_FOUND", () -> store.setEnabled("30000000-0000-0000-0000-000000000099", true));
    }

    private String flow(String name) {
        String id = UUID.randomUUID().toString();
        Timestamp now = Timestamp.from(clock.instant());
        jdbc.update("INSERT INTO t_etl_flow (id,name,description,revision,definition_json,definition_hash,"
                        + "create_by,update_by,create_time,update_time) VALUES(?,?,?,?,?,?,?,?,?,?)",
                id, name, "", 1L, "{\"protocolVersion\":1,\"nodes\":[]}", repeat('a'), 7L, 7L, now, now);
        return id;
    }

    private String version(String flow, long versionNo, long draftRevision, String definitionJson) {
        String id = UUID.randomUUID().toString();
        String snapshotJson = "{\"protocolVersion\":1,\"definition\":" + definitionJson + "}";
        jdbc.update("INSERT INTO t_etl_flow_version (id,flow_id,version_no,draft_revision,protocol_version,snapshot_json,"
                        + "snapshot_hash,create_by,create_time) VALUES(?,?,?,?,?,?,?,?,?)",
                id, flow, versionNo, draftRevision, 1, snapshotJson, repeat('b'), 7L, Timestamp.from(clock.instant()));
        return id;
    }

    private long count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
    }

    private static String repeat(char value) {
        char[] text = new char[64];
        java.util.Arrays.fill(text, value);
        return new String(text);
    }

    private static void assertCode(String code, org.junit.jupiter.api.function.Executable work) {
        EtlFlowException failure = assertThrows(EtlFlowException.class, work);
        assertEquals(code, failure.getCode());
    }
}

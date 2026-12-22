package com.sqlmanager.service.ai;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.service.audit.OperationEventService;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

class AiAdmissionTest {
    static final String PROVIDER = "{\"id\":\"lab\",\"label\":\"Lab\",\"kind\":\"OLLAMA\","
            + "\"endpoint\":\"http://example.invalid/api/chat\",\"models\":[\"demo:1\"],"
            + "\"structured\":true,\"local\":true,\"requiresKey\":false}";
    private JdbcTemplate jdbc;
    private OperationEventService events;
    private DataSourceTransactionManager tx;
    private AiUsageLedger ledger;

    @BeforeEach void init() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:ai-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql"),
                new ClassPathResource("sql/migration/v8-h2.sql")).execute(ds);
        jdbc = new JdbcTemplate(ds);
        jdbc.update("INSERT INTO t_operation_event_head (id,last_sequence,last_hash,revision,updated_at)"
                + " VALUES (1,0,?,0,CURRENT_TIMESTAMP)", OperationEventService.ZERO_HASH);
        tx = new DataSourceTransactionManager(ds);
        events = new OperationEventService(jdbc, tx);
        ledger = new AiUsageLedger(jdbc, events, tx);
    }

    @Test void catalogOmitsEndpointAndRejectsAmbiguity() {
        AiCatalog catalog = new AiCatalog("[" + PROVIDER + "]");
        AiCatalog.Provider provider = catalog.get("lab");
        assertFalse(provider.describe().has("endpoint"));
        assertTrue(provider.supports("demo:1"));
        assertFalse(provider.supports("demo"));
        assertNotEquals(provider.fingerprint, new AiCatalog("[" + PROVIDER.replace("example.", "other.") + "]").get("lab").fingerprint);
        for (String bad : new String[]{PROVIDER + "," + PROVIDER, PROVIDER.replace("false", "true"),
                PROVIDER.replace("/api/chat", "/api/chat?extra=x"), PROVIDER.replace("\"id\":", "\"id\":\"lab\",\"id\":"),
                PROVIDER.replace("OLLAMA", "UNKNOWN"), PROVIDER.replace("example.", "user@example.")}) {
            assertFalse(new AiCatalog("[" + bad + "]").available());
        }
    }

    @Test void unknownUsageNeverBecomesFreeOrEstimatedAfterRestart() {
        String id = UUID.randomUUID().toString();
        ledger.reserve(1, id, "lab", "HELP", 2);
        assertEquals(1, ledger.usage(1).path("unknown").asInt());
        ledger.finish(1, id, true, 100, AiCatalog.object().put("known",true).put("inputTokens",3).put("outputTokens",7));
        ledger.reserve(1, UUID.randomUUID().toString(), "lab", "TEST", 2);
        AiUsageLedger restored = new AiUsageLedger(jdbc, events, tx);
        ObjectNode usage = restored.usage(1);
        assertEquals(2, usage.path("requests").intValue());
        assertEquals(10, usage.path("tokens").longValue());
        assertEquals(1, usage.path("unknown").intValue());
        assertEquals(0, restored.usage(2).path("requests").intValue());
        assertEquals("AI_BUDGET", assertThrows(IllegalArgumentException.class,
                () -> restored.reserve(1, UUID.randomUUID().toString(), "lab", "HELP", 2)).getMessage());
        assertEquals(3, events.verify());
    }

    @Test void eleventhReservationInTheWindowIsRejectedWithoutAnAuditCharge() {
        for (int i = 0; i < 10; i++) ledger.reserve(9, UUID.randomUUID().toString(), "lab", "HELP", 20);
        assertEquals("AI_RATE_LIMIT", assertThrows(IllegalArgumentException.class,
                () -> new AiUsageLedger(jdbc, events, tx).reserve(9, UUID.randomUUID().toString(), "lab", "HELP", 20)).getMessage());
        assertEquals(10, events.verify());
    }

    @Test void rc11RollingWindowCrossesMidnightButDailyAllowanceResets() {
        java.time.Instant edge = java.time.Instant.parse("2026-11-01T00:00:00Z");
        for (int i = 1; i <= 10; i++) {
            String id = UUID.randomUUID().toString();
            jdbc.update("INSERT INTO t_operation_event(event_id,sequence_no,actor_id,action,target_type,target_id,"
                            + "detail_json,occurred_at,prev_hash,event_hash,algorithm_version) VALUES(?, ?, 9, 'AI_REQUEST', 'AI', ?, '{}', ?, ?, ?, 1)",
                    id, i, id, java.sql.Timestamp.from(edge.minusSeconds(5)), OperationEventService.ZERO_HASH,
                    AiCatalog.hash(id));
        }
        ObjectNode justAfter = org.springframework.test.util.ReflectionTestUtils.invokeMethod(ledger, "usage", 9L, edge.plusSeconds(5));
        assertEquals(0, justAfter.get("requests").intValue());
        assertEquals(0, justAfter.get("unknown").intValue());
        assertEquals(10, justAfter.get("recent").intValue());
        ObjectNode elapsed = org.springframework.test.util.ReflectionTestUtils.invokeMethod(ledger, "usage", 9L, edge.plusSeconds(55));
        assertEquals(0, elapsed.get("recent").intValue());
    }

    @Test void rc11ProviderRemovalDoesNotResetUsage() {
        AiModelStore store = org.mockito.Mockito.mock(AiModelStore.class);
        ObjectNode policy = AiCatalog.object().put("enabled", true).put("localOnly", true);
        policy.putArray("providerIds").add("retired");
        org.mockito.Mockito.when(store.policy()).thenReturn(policy);
        org.mockito.Mockito.when(store.profile(1L)).thenReturn(AiCatalog.object());
        org.mockito.Mockito.when(store.available()).thenReturn(true);
        ledger.reserve(1L, UUID.randomUUID().toString(), "retired", "TEST", 10);
        ObjectNode empty = new AiSettings(new AiCatalog("[]"), store, ledger).capabilities(1L);
        ObjectNode changed = new AiSettings(new AiCatalog("[" + PROVIDER + "]"), store, ledger).capabilities(1L);
        assertAll(() -> assertEquals(1, empty.at("/usage/requests").intValue()),
                () -> assertFalse(changed.get("available").asBoolean()),
                () -> assertEquals(0, changed.get("providers").size()));
        policy.putArray("providerIds").add("lab");
        assertTrue(new AiSettings(new AiCatalog("[" + PROVIDER + "]"), store, ledger).capabilities(1L).get("available").asBoolean());
    }

    @Test void concurrentCallsCannotBothReserveLastRequest() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Callable<Integer> contender = () -> {
                try {
                    ledger.reserve(9, UUID.randomUUID().toString(), "lab", "SQL", 1);
                    return 1;
                } catch (IllegalArgumentException ex) {
                    assertEquals("AI_BUDGET", ex.getMessage());
                    return 0;
                }
            };
            Future<Integer> a = executor.submit(contender), b = executor.submit(contender);
            assertEquals(1, a.get() + b.get());
            assertEquals(1, events.verify());
        } finally { executor.shutdownNow(); }
    }
}

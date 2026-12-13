package com.sqlmanager.service.audit;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Behavior of the single audit write path. The important properties are falsifiable: any tamper
 * must be detected, and concurrent appends must produce one contiguous chain rather than forks.
 */
class OperationEventServiceTest {

    private JdbcDataSource dataSource;
    private JdbcTemplate jdbc;
    private TransactionTemplate transaction;
    private OperationEventService service;

    @BeforeEach
    void setUp() {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:audit-" + java.util.UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(
                new ClassPathResource("sql/schema-h2.sql"),
                new ClassPathResource("sql/migration/v8-h2.sql")).execute(dataSource);
        jdbc = new JdbcTemplate(dataSource);
        jdbc.update("INSERT INTO t_operation_event_head (id,last_sequence,last_hash,revision,updated_at)"
                + " VALUES (1,0,?,0,CURRENT_TIMESTAMP)", OperationEventService.ZERO_HASH);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        service = new OperationEventService(jdbc, new DataSourceTransactionManager(dataSource));
    }

    @Test
    void appendIsContiguousAndVerifies() {
        for (int i = 1; i <= 3; i++) {
            final int index = i;
            transaction.executeWithoutResult(status -> service.append(7L, "TEST_ACTION", "FLOW",
                    "flow-" + index, detail("n", index)));
        }
        assertEquals(3, service.verify());
        List<Long> sequences = jdbc.queryForList(
                "SELECT sequence_no FROM t_operation_event ORDER BY sequence_no", Long.class);
        assertEquals(java.util.Arrays.asList(1L, 2L, 3L), sequences);
        assertEquals(3L, jdbc.queryForObject(
                "SELECT last_sequence FROM t_operation_event_head WHERE id=1", Long.class).longValue());
    }

    @Test
    void appendRequiresActiveTransaction() {
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> service.append(1L, "A", "T", "1", detail("x", 1)));
        assertTrue(failure.getMessage().contains("active business transaction"));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM t_operation_event", Integer.class).intValue());
    }

    @Test
    void deniedEventIsDurableWithoutCallerTransaction() {
        OperationEventService.Appended appended = service.appendDenied(9L, "TEST_DENIED", "PROJECT",
                "42", detail("reason", "forbidden"));
        assertEquals(1L, appended.sequence);
        assertEquals(1, service.verify());
        assertEquals("TEST_DENIED", jdbc.queryForObject(
                "SELECT action FROM t_operation_event WHERE sequence_no=1", String.class));
    }

    @Test
    void tamperedDetailIsDetected() {
        transaction.executeWithoutResult(status ->
                service.append(1L, "A", "T", "1", detail("k", "v")));
        jdbc.update("UPDATE t_operation_event SET detail_json='{\"k\":\"evil\"}' WHERE sequence_no=1");
        assertThrows(AuditIntegrityException.class, () -> service.verify());
    }

    @Test
    void headDisagreementIsDetected() {
        transaction.executeWithoutResult(status -> service.append(1L, "A", "T", "1", detail("k", "v")));
        jdbc.update("UPDATE t_operation_event_head SET last_hash=? WHERE id=1",
                "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff");
        assertThrows(AuditIntegrityException.class, () -> service.verify());
    }

    @Test
    void forbiddenCredentialDetailIsRejectedBeforeInsert() {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> transaction.executeWithoutResult(status ->
                        service.append(1L, "A", "T", "1", detail("secretValue", "boom"))));
        assertTrue(failure.getMessage().contains("credential"));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM t_operation_event", Integer.class).intValue());
    }

    @Test
    void canonicalJsonSortsKeysAndIsStable() {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("z", 2);
        value.put("a", "x");
        value.put("m", java.util.Arrays.asList(true, null, 1));
        assertEquals("{\"a\":\"x\",\"m\":[true,null,1],\"z\":2}",
                OperationEventService.canonicalJson(value));
        Map<String, Object> reversed = new LinkedHashMap<>();
        reversed.put("m", java.util.Arrays.asList(true, null, 1));
        reversed.put("a", "x");
        reversed.put("z", 2);
        assertEquals(OperationEventService.canonicalJson(value), OperationEventService.canonicalJson(reversed));
    }

    @Test
    void concurrentAppendsProduceOneChainWithoutForks() throws Exception {
        int threads = 4;
        int perThread = 10;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Callable<Integer>> tasks = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            final int threadIndex = t;
            tasks.add(() -> {
                for (int i = 0; i < perThread; i++) {
                    final int index = i;
                    transaction.executeWithoutResult(status -> service.append((long) threadIndex + 1,
                            "CONCURRENT", "T", threadIndex + "-" + index, detail("i", index)));
                }
                return perThread;
            });
        }
        List<Future<Integer>> futures = pool.invokeAll(tasks, 60, TimeUnit.SECONDS);
        int written = 0;
        for (Future<Integer> future : futures) written += future.get();
        pool.shutdownNow();
        assertEquals(threads * perThread, written);
        assertEquals(threads * perThread, service.verify());
        assertEquals((long) threads * perThread, jdbc.queryForObject(
                "SELECT last_sequence FROM t_operation_event_head WHERE id=1", Long.class).longValue());
    }

    private static Map<String, Object> detail(String key, Object value) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put(key, value);
        return detail;
    }
}

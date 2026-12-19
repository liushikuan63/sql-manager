package com.sqlmanager.service.ecosystem;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import static org.junit.jupiter.api.Assertions.*;

class EtlReplayReceiptStoreTest {
    private static void createRuns(JdbcTemplate jdbc, String... runIds) {
        jdbc.execute("CREATE TABLE t_etl_run (id VARCHAR(128) PRIMARY KEY, status VARCHAR(32) NOT NULL)");
        for (String runId : runIds) jdbc.update("INSERT INTO t_etl_run (id,status) VALUES (?, 'SUCCEEDED')", runId);
    }

    @Test
    void durableClaimReplaysExactHashRejectsChangedHashAndFencesUnknownAfterRestart() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:replay_receipt_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE t_etl_replay_receipt (id VARCHAR(64) PRIMARY KEY, parent_run_id VARCHAR(128) NOT NULL, actor_id BIGINT NOT NULL, idempotency_key_hash VARCHAR(64) NOT NULL, request_hash VARCHAR(64) NOT NULL, replay_id VARCHAR(128) NOT NULL, state VARCHAR(32) NOT NULL, response_json CLOB NOT NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL, CONSTRAINT uk_etl_replay_identity UNIQUE(actor_id,parent_run_id,idempotency_key_hash))");
        createRuns(jdbc, "run-parent", "run-parent-2");
        String key = "replay-key-1";
        String requestHash = new String(new char[64]).replace('\0', 'a');
        EtlReplayReceiptStore first = new EtlReplayReceiptStore(jdbc, new DataSourceTransactionManager(dataSource), new ObjectMapper());
        EtlReplayReceiptStore.Claim claim = first.claim(7L, "run-parent", key, requestHash, "owner-1");
        assertTrue(claim.newlyClaimed());
        assertEquals("APPLYING", claim.state());
        assertThrows(com.sqlmanager.service.etl.EtlFlowException.class,
                () -> first.claim(7L, "run-parent", key, new String(new char[64]).replace('\0', 'b'), "owner-2"));

        EtlReplayReceiptStore restarted = new EtlReplayReceiptStore(jdbc, new DataSourceTransactionManager(dataSource), new ObjectMapper());
        EtlReplayReceiptStore.Claim retry = restarted.claim(7L, "run-parent", key, requestHash, "owner-2");
        assertFalse(retry.newlyClaimed());
        assertEquals("APPLYING", retry.state());
        assertEquals(claim.replayId(), retry.replayId());
        assertEquals("SUCCEEDED", first.finish(7L, "run-parent", key, requestHash, "owner-1", "SUCCEEDED",
                java.util.Collections.singletonMap("writtenToTarget", 1)).state());
        EtlReplayReceiptStore.Claim stillSucceeded = restarted.claim(7L, "run-parent", key, requestHash, "owner-after-success");
        assertEquals("SUCCEEDED", stillSucceeded.state());
        assertEquals("SUCCEEDED", first.finish(7L, "run-parent", key, requestHash, "owner-1", "UNKNOWN", null).state());

        EtlReplayReceiptStore.Claim successful = first.claim(7L, "run-parent-2", key, requestHash, "owner-success");
        java.util.Map<String, Object> receipt = new java.util.LinkedHashMap<>();
        receipt.put("writtenToTarget", 1);
        assertEquals("SUCCEEDED", first.finish(7L, "run-parent-2", key, requestHash, "owner-success", "SUCCEEDED", receipt).state());
        EtlReplayReceiptStore.Claim success = restarted.claim(7L, "run-parent-2", key, requestHash, "owner-after-success");
        assertEquals("SUCCEEDED", restarted.finish(7L, "run-parent-2", key, requestHash, "owner-after-success", "UNKNOWN", null).state());
    }

    @Test
    void anUnknownReceiptFencesASecondIdempotencyKeyForTheSameParentRun() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:replay_parent_fence_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE t_etl_replay_receipt (id VARCHAR(64) PRIMARY KEY, parent_run_id VARCHAR(128) NOT NULL, actor_id BIGINT NOT NULL, idempotency_key_hash VARCHAR(64) NOT NULL, request_hash VARCHAR(64) NOT NULL, replay_id VARCHAR(128) NOT NULL, state VARCHAR(32) NOT NULL, response_json CLOB NOT NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL, CONSTRAINT uk_etl_replay_identity UNIQUE(actor_id,parent_run_id,idempotency_key_hash))");
        createRuns(jdbc, "run-fenced");
        EtlReplayReceiptStore store = new EtlReplayReceiptStore(jdbc, new DataSourceTransactionManager(dataSource), new ObjectMapper());
        String firstHash = new String(new char[64]).replace((char) 0, 'd');
        String nextHash = new String(new char[64]).replace((char) 0, 'e');
        EtlReplayReceiptStore.Claim first = store.claim(11L, "run-fenced", "key-first", firstHash, "owner-first");
        assertEquals("UNKNOWN", store.finish(11L, "run-fenced", "key-first", firstHash, "owner-first", "UNKNOWN", null).state());

        assertThrows(com.sqlmanager.service.etl.EtlFlowException.class,
                () -> store.claim(11L, "run-fenced", "key-second", nextHash, "owner-second"));
        assertThrows(com.sqlmanager.service.etl.EtlFlowException.class,
                () -> store.claim(12L, "run-fenced", "key-from-other-actor", nextHash, "owner-third"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_replay_receipt WHERE actor_id=11 AND parent_run_id='run-fenced'", Integer.class));
    }

    @Test
    void resolvedReceiptDoesNotFenceAnotherKeyOrDifferentParent() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:replay_resolved_fence_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE t_etl_replay_receipt (id VARCHAR(64) PRIMARY KEY, parent_run_id VARCHAR(128) NOT NULL, actor_id BIGINT NOT NULL, idempotency_key_hash VARCHAR(64) NOT NULL, request_hash VARCHAR(64) NOT NULL, replay_id VARCHAR(128) NOT NULL, state VARCHAR(32) NOT NULL, response_json CLOB NOT NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL, CONSTRAINT uk_etl_replay_identity UNIQUE(actor_id,parent_run_id,idempotency_key_hash))");
        createRuns(jdbc, "run-resolved", "run-other");
        EtlReplayReceiptStore store = new EtlReplayReceiptStore(jdbc, new DataSourceTransactionManager(dataSource), new ObjectMapper());
        String requestHash = new String(new char[64]).replace((char) 0, 'f');
        EtlReplayReceiptStore.Claim first = store.claim(21L, "run-resolved", "key-one", requestHash, "owner-one");
        assertEquals("SUCCEEDED", store.finish(21L, "run-resolved", "key-one", requestHash, "owner-one", "SUCCEEDED", java.util.Collections.emptyMap()).state());
        EtlReplayReceiptStore.Claim next = store.claim(21L, "run-resolved", "key-two", String.join("", java.util.Collections.nCopies(64, "e")), "owner-two");
        assertTrue(next.newlyClaimed());
        assertTrue(store.claim(21L, "run-other", "key-one", requestHash, "owner-three").newlyClaimed());
    }

    @Test
    void deterministicTargetFailureDoesNotBecomeUnknown() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:replay_deterministic_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE t_etl_replay_receipt (id VARCHAR(64) PRIMARY KEY, parent_run_id VARCHAR(128) NOT NULL, actor_id BIGINT NOT NULL, idempotency_key_hash VARCHAR(64) NOT NULL, request_hash VARCHAR(64) NOT NULL, replay_id VARCHAR(128) NOT NULL, state VARCHAR(32) NOT NULL, response_json CLOB NOT NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL, CONSTRAINT uk_etl_replay_identity UNIQUE(actor_id,parent_run_id,idempotency_key_hash))");
        createRuns(jdbc, "run-deterministic");
        EtlReplayReceiptStore store = new EtlReplayReceiptStore(jdbc, new DataSourceTransactionManager(dataSource), new ObjectMapper());
        String hash = new String(new char[64]).replace((char) 0, 'a');
        EtlReplayReceiptStore.Claim claim = store.claim(31L, "run-deterministic", "key", hash, "owner");
        assertEquals("FAILED_KNOWN", store.finish(31L, "run-deterministic", "key", hash, "owner", "FAILED_KNOWN", null).state());
        assertEquals("FAILED_KNOWN", store.claim(31L, "run-deterministic", "key", hash, "other").state());
    }
    @Test
    void unknownPersistedStateIsNormalizedAndCannotBeClaimedAsNew() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:replay_future_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE t_etl_replay_receipt (id VARCHAR(64) PRIMARY KEY, parent_run_id VARCHAR(128) NOT NULL, actor_id BIGINT NOT NULL, idempotency_key_hash VARCHAR(64) NOT NULL, request_hash VARCHAR(64) NOT NULL, replay_id VARCHAR(128) NOT NULL, state VARCHAR(32) NOT NULL, response_json CLOB NOT NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL, CONSTRAINT uk_etl_replay_identity UNIQUE(actor_id,parent_run_id,idempotency_key_hash))");
        createRuns(jdbc, "run-future");
        String requestHash = String.join("", java.util.Collections.nCopies(64, "c"));
        EtlReplayReceiptStore store = new EtlReplayReceiptStore(jdbc, new DataSourceTransactionManager(dataSource), new ObjectMapper());
        EtlReplayReceiptStore.Claim original = store.claim(9L, "run-future", "key-future", requestHash, "owner-original");
        String id = jdbc.queryForObject("SELECT id FROM t_etl_replay_receipt WHERE parent_run_id=?", String.class, "run-future");
        jdbc.update("UPDATE t_etl_replay_receipt SET state='FUTURE_STATE', response_json=? WHERE id=?",
                "{\"state\":\"FUTURE_STATE\",\"replayId\":\"" + original.replayId() + "\"}", id);
        EtlReplayReceiptStore.Claim retry = store.claim(9L, "run-future", "key-future", requestHash, "owner-retry");
        assertFalse(retry.newlyClaimed());
        assertEquals("UNKNOWN", retry.state());
        assertEquals("UNKNOWN", jdbc.queryForObject("SELECT state FROM t_etl_replay_receipt WHERE id=?", String.class, id));

        // Reset to an unrecognized state and verify a different key/actor is also fenced with 503
        jdbc.update("UPDATE t_etl_replay_receipt SET state='FUTURE_STATE' WHERE id=?", id);
        com.sqlmanager.service.etl.EtlFlowException crossKeyFence = assertThrows(
                com.sqlmanager.service.etl.EtlFlowException.class,
                () -> store.claim(10L, "run-future", "key-different", requestHash, "owner-other"));
        assertEquals(503, crossKeyFence.getStatus());
        assertEquals("ETL_REPLAY_OUTCOME_UNKNOWN", crossKeyFence.getCode());
    }

    @Test
    void concurrentClaimsWithSameParentRunSerializeAndAllowOnlySingleWinner() throws Exception {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:replay_concurrent_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE t_etl_replay_receipt (id VARCHAR(64) PRIMARY KEY, parent_run_id VARCHAR(128) NOT NULL, actor_id BIGINT NOT NULL, idempotency_key_hash VARCHAR(64) NOT NULL, request_hash VARCHAR(64) NOT NULL, replay_id VARCHAR(128) NOT NULL, state VARCHAR(32) NOT NULL, response_json CLOB NOT NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL, CONSTRAINT uk_etl_replay_identity UNIQUE(actor_id,parent_run_id,idempotency_key_hash))");
        createRuns(jdbc, "run-concurrent");
        EtlReplayReceiptStore store = new EtlReplayReceiptStore(jdbc, new DataSourceTransactionManager(dataSource), new ObjectMapper());
        String hash = String.join("", java.util.Collections.nCopies(64, "9"));

        int threads = 6;
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        java.util.concurrent.CountDownLatch ready = new java.util.concurrent.CountDownLatch(threads);
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        java.util.List<java.util.concurrent.Future<String>> futures = new java.util.ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    EtlReplayReceiptStore.Claim claim = store.claim(7L, "run-concurrent", "same-key", hash, "owner-" + idx);
                    return claim.newlyClaimed() ? "CLAIMED:" + claim.replayId() : "REUSED:" + claim.state() + ":" + claim.replayId();
                }));
            }
            assertTrue(ready.await(5, java.util.concurrent.TimeUnit.SECONDS));
            start.countDown();
            int newlyClaimed = 0;
            java.util.Set<String> replayIds = new java.util.HashSet<>();
            for (java.util.concurrent.Future<String> future : futures) {
                String result = future.get(10, java.util.concurrent.TimeUnit.SECONDS);
                if (result.startsWith("CLAIMED:")) {
                    newlyClaimed++;
                    replayIds.add(result.substring("CLAIMED:".length()));
                } else {
                    assertTrue(result.startsWith("REUSED:APPLYING:"), "Unexpected concurrent result: " + result);
                    replayIds.add(result.substring("REUSED:APPLYING:".length()));
                }
            }
            assertEquals(1, newlyClaimed, "Exactly one thread may claim APPLYING");
            assertEquals(1, replayIds.size(), "All threads must observe the same replayId");
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_replay_receipt WHERE parent_run_id='run-concurrent'", Integer.class));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void resolveReceiptTransitionsUnknownToFailedKnownAndUnblocksNextClaim() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:replay_resolve_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE t_etl_replay_receipt (id VARCHAR(64) PRIMARY KEY, parent_run_id VARCHAR(128) NOT NULL, actor_id BIGINT NOT NULL, idempotency_key_hash VARCHAR(64) NOT NULL, request_hash VARCHAR(64) NOT NULL, replay_id VARCHAR(128) NOT NULL, state VARCHAR(32) NOT NULL, response_json CLOB NOT NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL, CONSTRAINT uk_etl_replay_identity UNIQUE(actor_id,parent_run_id,idempotency_key_hash))");
        createRuns(jdbc, "run-resolve");
        EtlReplayReceiptStore store = new EtlReplayReceiptStore(jdbc, new DataSourceTransactionManager(dataSource), new ObjectMapper());
        String hash1 = String.join("", java.util.Collections.nCopies(64, "a"));
        String hash2 = String.join("", java.util.Collections.nCopies(64, "b"));
        EtlReplayReceiptStore.Claim first = store.claim(1L, "run-resolve", "key-1", hash1, "owner-1");
        store.finish(1L, "run-resolve", "key-1", hash1, "owner-1", "UNKNOWN", null);

        java.util.List<java.util.Map<String, Object>> receipts = store.listReceipts("run-resolve");
        assertEquals(1, receipts.size());
        assertEquals("UNKNOWN", receipts.get(0).get("state"));
        assertEquals(first.replayId(), receipts.get(0).get("replayId"));

        // Invalid state or empty reason rejected with 400
        com.sqlmanager.service.etl.EtlFlowException badState = assertThrows(
                com.sqlmanager.service.etl.EtlFlowException.class,
                () -> store.resolveReceipt("run-resolve", first.replayId(), "APPLYING", "bad", 99L));
        assertEquals(400, badState.getStatus());

        // Resolve UNKNOWN -> FAILED_KNOWN
        java.util.Map<String, Object> resolved = store.resolveReceipt(
                "run-resolve", first.replayId(), "FAILED_KNOWN", "Verified target table has no row", 99L);
        assertEquals("FAILED_KNOWN", resolved.get("state"));
        assertEquals("UNKNOWN", resolved.get("previousState"));

        // Terminal state cannot be re-resolved (409)
        com.sqlmanager.service.etl.EtlFlowException conflict = assertThrows(
                com.sqlmanager.service.etl.EtlFlowException.class,
                () -> store.resolveReceipt("run-resolve", first.replayId(), "SUCCEEDED", "retry", 99L));
        assertEquals(409, conflict.getStatus());

        // Subsequent claim on the same parentRunId is now unblocked
        EtlReplayReceiptStore.Claim next = store.claim(1L, "run-resolve", "key-2", hash2, "owner-2");
        assertTrue(next.newlyClaimed());
        assertEquals("APPLYING", next.state());

        // In-flight APPLYING receipt cannot be manually resolved (409) to prevent racing with active writer
        com.sqlmanager.service.etl.EtlFlowException applyingConflict = assertThrows(
                com.sqlmanager.service.etl.EtlFlowException.class,
                () -> store.resolveReceipt("run-resolve", next.replayId(), "FAILED_KNOWN", "cannot override applying", 99L));
        assertEquals(409, applyingConflict.getStatus());

        // Transition APPLYING -> UNKNOWN -> manual SUCCEEDED; idempotent replay returns complete receipt fields
        store.finish(1L, "run-resolve", "key-2", hash2, "owner-2", "UNKNOWN", null);
        java.util.Map<String, Object> resolvedSucceeded = store.resolveReceipt(
                "run-resolve", next.replayId(), "SUCCEEDED", "Verified target table has committed rows", 99L);
        assertEquals("SUCCEEDED", resolvedSucceeded.get("state"));
        EtlReplayReceiptStore.Claim idempotent = store.claim(1L, "run-resolve", "key-2", hash2, "owner-3");
        assertFalse(idempotent.newlyClaimed());
        assertEquals("SUCCEEDED", idempotent.state());
        assertEquals(next.replayId(), idempotent.receipt().get("replayReceiptId"));
        assertEquals("run-resolve", idempotent.receipt().get("parentRunId"));
        assertTrue(idempotent.receipt().get("manualResolution") instanceof java.util.Map);
    }
}

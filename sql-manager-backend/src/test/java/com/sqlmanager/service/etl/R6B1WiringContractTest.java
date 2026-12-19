package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.service.ecosystem.EcosystemService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.h2.jdbcx.JdbcDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.times;

class R6B1WiringContractTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void httpConfigAcceptsV2PaginationAndOAuth2AndRejectsInvalidMode() {
        ObjectNode cfg = JSON.createObjectNode();
        cfg.put("url", "https://api.example.com/v2/orders");
        cfg.put("format", "JSON_ARRAY");
        cfg.put("maxBytes", 1048576);
        cfg.put("maxPages", 10);
        cfg.put("method", "POST");
        cfg.put("requestBody", "{\"active\":true}");
        cfg.put("paginationMode", "CURSOR");
        cfg.put("cursorParam", "cursor");
        cfg.put("nextCursorPath", "$.next");
        cfg.put("recordsPath", "$.data");
        cfg.put("authType", "OAUTH2");
        cfg.put("oauthTokenUrl", "https://auth.example.com/oauth/token");
        ArrayNode fields = cfg.putArray("fields");
        fields.addObject().put("name", "id").put("type", "INT64").put("nullable", false);

        ArrayNode validated = EtlFileSchema.validateHttpConfig(cfg);
        assertEquals(1, validated.size());

        // Negative: invalid paginationMode rejected
        ObjectNode bad = cfg.deepCopy();
        bad.put("paginationMode", "INVALID_MODE");
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlFileSchema.validateHttpConfig(bad));
    }

    @Test
    void rejectReplayWritesOnlyPatchedRowsWithoutRescanningSource(@TempDir Path tempDir) throws Exception {
        Path rejectFile = tempDir.resolve("run-parent-1.ndjson");
        Files.write(rejectFile, "{\"id\":1,\"status\":\"BAD\",\"_rejectReason\":\"RULE_FAIL\"}\n"
                .getBytes(StandardCharsets.UTF_8));

        JdbcDataSource mgmtDs = new JdbcDataSource();
        mgmtDs.setURL("jdbc:h2:mem:r6_replay_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        JdbcTemplate mgmt = new JdbcTemplate(mgmtDs);
        mgmt.execute("CREATE TABLE t_etl_replay_receipt (id VARCHAR(64) PRIMARY KEY, parent_run_id VARCHAR(128) NOT NULL, actor_id BIGINT NOT NULL, idempotency_key_hash VARCHAR(64) NOT NULL, request_hash VARCHAR(64) NOT NULL, replay_id VARCHAR(128) NOT NULL, state VARCHAR(32) NOT NULL, response_json CLOB NOT NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL, CONSTRAINT uk_etl_replay_identity UNIQUE(actor_id,parent_run_id,idempotency_key_hash))");
        mgmt.execute("CREATE TABLE t_etl_run (id VARCHAR(128) PRIMARY KEY, status VARCHAR(32) NOT NULL)");
        mgmt.update("INSERT INTO t_etl_run (id,status) VALUES (?, 'SUCCEEDED')", "run-parent-1");
        EcosystemService service = new EcosystemService(tempDir.toString());
        service.setReplayReceiptStore(new com.sqlmanager.service.ecosystem.EtlReplayReceiptStore(mgmt,
                new DataSourceTransactionManager(mgmtDs), JSON));

        // Actorless legacy overload is rejected; no memory-only replay fallback remains.
        assertThrows(com.sqlmanager.service.etl.EtlFlowException.class,
                () -> service.replayRejects("run-parent-1", Collections.singletonMap("status", "OK")));

        com.sqlmanager.service.etl.EtlFlowStore flowStore = mock(com.sqlmanager.service.etl.EtlFlowStore.class);
        Map<String, Object> parentRun = new LinkedHashMap<>();
        parentRun.put("status", "SUCCEEDED");
        when(flowStore.getRun("run-parent-1")).thenReturn(parentRun);
        service.setEtlFlowStore(flowStore);
        // Target-only writer must acknowledge exactly the selected patched row count.
        java.util.List<Map<String, Object>> capturedRows = new java.util.ArrayList<>();
        service.setPatchedReplayTargetWriter((parentRunId, patchedRows) -> {
            capturedRows.addAll(patchedRows);
            return patchedRows.size();
        });

        Map<String, Object> real = service.replayRejects("run-parent-1", Collections.singletonMap("status", "OK"), 42L, "idem-1");
        Map<String, Object> replayed = service.replayRejects("run-parent-1", Collections.singletonMap("status", "OK"), 42L, "idem-1");
        assertEquals(Boolean.TRUE, replayed.get("idempotentReplay"));
        assertEquals(Boolean.FALSE, replayed.get("realRunTriggered"));
        assertNotNull(replayed.get("replayReceiptId"));
        assertFalse((Boolean) real.get("realRunTriggered"));
        assertNotNull(real.get("replayReceiptId"));
        assertEquals(0, real.get("sourceReadCount"));
        assertEquals(1, real.get("writtenToTarget"));
        assertEquals("SUCCEEDED", real.get("status"));
        assertEquals(1, capturedRows.size());
        assertEquals("OK", capturedRows.get(0).get("status"));

    }
}

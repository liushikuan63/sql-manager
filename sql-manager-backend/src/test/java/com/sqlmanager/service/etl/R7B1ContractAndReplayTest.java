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

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class R7B1ContractAndReplayTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void httpSourceContractAcceptsOauthTokenUrl() {
        ObjectNode sourceNode = MAPPER.createObjectNode();
        sourceNode.put("id", "src1");
        sourceNode.put("kind", "HTTP_SOURCE");
        ObjectNode config = sourceNode.putObject("config");
        config.put("url", "https://api.example.com/v1/items");
        config.put("format", "JSON_ARRAY");
        config.put("maxBytes", 1048576);
        config.put("maxPages", 5);
        config.put("secretRef", "secret:global:oauth-cred");
        config.put("authType", "OAUTH2");
        config.put("oauthTokenUrl", "https://auth.example.com/oauth/token");
        config.put("paginationMode", "CURSOR");
        config.put("cursorParam", "cursor");
        config.put("nextCursorPath", "meta.next");
        config.put("recordsPath", "data.items");
        ArrayNode fields = config.putArray("fields");
        ObjectNode f1 = fields.addObject();
        f1.put("name", "id");
        f1.put("type", "STRING");
        f1.put("nullable", false);
        f1.put("maxLength", 64);

        ObjectNode bound = MAPPER.createObjectNode();
        bound.put("nodeId", "src1");
        bound.put("kind", "HTTP_SOURCE");
        bound.put("url", "https://api.example.com/v1/items");
        bound.put("origin", "https://api.example.com/");
        bound.put("policyId", "http-public-v1");
        bound.put("policyHash", "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef");
        bound.put("format", "JSON_ARRAY");
        bound.put("maxBytes", 1048576);
        bound.put("maxPages", 5);
        bound.set("fields", fields.deepCopy());
        bound.put("secretRef", "secret:global:oauth-cred");
        bound.put("authType", "OAUTH2");
        bound.put("oauthTokenUrl", "https://auth.example.com/oauth/token");
        bound.put("paginationMode", "CURSOR");
        bound.put("cursorParam", "cursor");
        bound.put("nextCursorPath", "meta.next");
        bound.put("recordsPath", "data.items");

        EtlHttpSourceContract.validate(sourceNode, bound, EtlDagPlanner.ROUTE_OUTBOUND_CAPABILITY);
    }

    @Test
    void ecosystemServiceReadsDurableRejectStoreAndWritesPatchedReplay(@TempDir Path tempDir) {
        EcosystemService service = new EcosystemService(tempDir.toString());
        EtlRejectArtifactAccessService accessService = mock(EtlRejectArtifactAccessService.class);
        com.sqlmanager.service.etl.EtlFlowStore flowStore = mock(com.sqlmanager.service.etl.EtlFlowStore.class);
        Map<String, Object> parentRun = new java.util.LinkedHashMap<>();
        parentRun.put("status", "SUCCEEDED");
        parentRun.put("snapshotHash", "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef");
        when(flowStore.getRun("run-durable-1")).thenReturn(parentRun);
        service.setEtlFlowStore(flowStore);
        service.setPatchedReplayTargetWriter((parentId, patchedRows) -> patchedRows.size());
        ObjectNode obs = MAPPER.createObjectNode();
        obs.put("status", "CONFIRMED");
        obs.putObject("artifact").put("artifactId", "art-001").put("rowCount", 1);
        when(accessService.read("run-durable-1", 1L, "ADMIN")).thenReturn(obs);

        String ndjson = "{\"id\":1,\"amount\":\"bad\",\"_rejectReason\":\"TYPE_MISMATCH\"}\n";
        when(accessService.openPage(org.mockito.Mockito.eq("run-durable-1"), org.mockito.Mockito.eq("art-001"),
                org.mockito.Mockito.eq(1L), org.mockito.Mockito.eq("ADMIN"), org.mockito.Mockito.eq(0), org.mockito.Mockito.anyInt())).thenAnswer(inv ->
                new EtlRejectArtifactAccessService.Download(
                        (ObjectNode) obs.get("artifact"),
                        new ByteArrayInputStream(ndjson.getBytes(StandardCharsets.UTF_8))));
        service.setRejectArtifactAccessService(accessService);

        JdbcDataSource mgmtDs = new JdbcDataSource();
        mgmtDs.setURL("jdbc:h2:mem:r7_replay_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        JdbcTemplate mgmt = new JdbcTemplate(mgmtDs);
        mgmt.execute("CREATE TABLE t_etl_replay_receipt (id VARCHAR(64) PRIMARY KEY, parent_run_id VARCHAR(128) NOT NULL, actor_id BIGINT NOT NULL, idempotency_key_hash VARCHAR(64) NOT NULL, request_hash VARCHAR(64) NOT NULL, replay_id VARCHAR(128) NOT NULL, state VARCHAR(32) NOT NULL, response_json CLOB NOT NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL, CONSTRAINT uk_etl_replay_identity UNIQUE(actor_id,parent_run_id,idempotency_key_hash))");
        mgmt.execute("CREATE TABLE t_etl_run (id VARCHAR(128) PRIMARY KEY, status VARCHAR(32) NOT NULL)");
        mgmt.update("INSERT INTO t_etl_run (id,status) VALUES (?, 'SUCCEEDED')", "run-durable-1");
        service.setReplayReceiptStore(new com.sqlmanager.service.ecosystem.EtlReplayReceiptStore(
                mgmt, new DataSourceTransactionManager(mgmtDs), MAPPER));
        service.setPatchedReplayTargetWriter((parentId, patchedRows) -> patchedRows.size());

        Map<String, Object> listed = service.listRejects("run-durable-1", 10, 1L, "ADMIN");
        assertEquals("DURABLE_ARTIFACT_STORE", listed.get("source"));
        assertEquals(1, listed.get("totalReturned"));

        Map<String, Object> replay = service.replayRejects(
                "run-durable-1", Collections.<String, Object>singletonMap("amount", 100), null, 1L, "ADMIN", "idem-r7b1");
        assertEquals("PATCHED_REPLAY", replay.get("mode"));
        assertEquals(1, replay.get("replayed"));
        assertFalse(replay.containsKey("patchedArtifactPath"));
        assertFalse(replay.containsKey("samplePatched"));
        assertFalse(Files.exists(tempDir.resolve(replay.get("replayReceiptId") + ".patched.ndjson")));
        assertEquals("SUCCEEDED", replay.get("status"));
        assertEquals(Boolean.FALSE, replay.get("realRunTriggered"));
        assertNotNull(replay.get("replayReceiptId"));
    }
}

package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sqlmanager.common.security.SecretCipher;
import com.sqlmanager.common.security.SecretException;
import com.sqlmanager.service.ProjectAccessService;
import com.sqlmanager.service.SecretService;
import com.sqlmanager.service.audit.OperationEventService;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Run secret binding: exact version, legal scope, atomic insert, no plaintext. */
class EtlRunSecretBindingServiceTest {

    private JdbcTemplate jdbc;
    private SecretService secrets;
    private EtlRunSecretBindingService bindings;
    private final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void setUp() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:runbind-" + java.util.UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(
                new ClassPathResource("sql/schema-h2.sql"),
                new ClassPathResource("sql/migration/v8-h2.sql")).execute(dataSource);
        jdbc = new JdbcTemplate(dataSource);
        jdbc.update("INSERT INTO t_operation_event_head (id,last_sequence,last_hash,revision,updated_at)"
                + " VALUES (1,0,?,0,CURRENT_TIMESTAMP)", OperationEventService.ZERO_HASH);
        jdbc.update("INSERT INTO t_migration_project (id,name,src_source_id,dest_source_id,create_by)"
                + " VALUES (5,'p5',1,2,1)");
        DataSourceTransactionManager manager = new DataSourceTransactionManager(dataSource);
        Map<String, String> keyring = new LinkedHashMap<>();
        byte[] key = new byte[32];
        java.util.Arrays.fill(key, (byte) 3);
        keyring.put("k1", Base64.getEncoder().encodeToString(key));
        SecretCipher cipher = new SecretCipher(keyring, "k1");
        secrets = new SecretService(jdbc, cipher, new ProjectAccessService(jdbc),
                new OperationEventService(jdbc, manager), manager);
        bindings = new EtlRunSecretBindingService(jdbc, secrets);
        jdbc.update("INSERT INTO t_etl_flow (id,name,description,revision,definition_json,definition_hash,"
                        + "create_by,update_by,create_time,update_time) VALUES ('flow-1','f','d',1,'{}',?,1,1,"
                        + "CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)", zeros(64));
        jdbc.update("INSERT INTO t_etl_flow_project (flow_id,project_id,revision,created_by,created_at)"
                + " VALUES ('flow-1',5,1,1,CURRENT_TIMESTAMP)");
    }

    @Test
    void bindsExactVersionAndNeverWritesPlaintext() throws Exception {
        String secretId = (String) secrets.create("PROJECT", 5L, "run-secret", "super-secret",
                1L, "ADMIN", key("BIND0000000000001")).get("secretId");
        run("run-1");
        JsonNode snapshot = json.readTree("{\"nodes\":[{\"config\":\"secret://" + secretId
                + "@1\"},{\"config\":\"secret://" + secretId + "@1\"}]}");
        bindings.afterRunInserted("run-1", "flow-1", "version-1", snapshot);

        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run_secret_binding"
                + " WHERE run_id='run-1'", Integer.class).intValue());
        assertEquals(1L, jdbc.queryForObject("SELECT version_no FROM t_etl_run_secret_binding"
                + " WHERE run_id='run-1'", Long.class).longValue());
        assertEquals("k1", jdbc.queryForObject("SELECT key_id FROM t_etl_run_secret_binding"
                + " WHERE run_id='run-1'", String.class));
        String digest = jdbc.queryForObject("SELECT credential_digest FROM t_etl_run_secret_binding"
                + " WHERE run_id='run-1'", String.class);
        assertTrue(digest != null && digest.matches("[0-9a-f]{64}"));
        assertFalse(digest.contains("super-secret"));
    }

    @Test
    void globalSecretCannotBeUsedByProjectFlow() throws Exception {
        String secretId = (String) secrets.create("GLOBAL", null, "global-secret", "g",
                1L, "ADMIN", key("BIND0000000000002")).get("secretId");
        run("run-2");
        JsonNode snapshot = json.readTree("{\"x\":\"secret://" + secretId + "@1\"}");
        assertThrows(SecretException.class,
                () -> bindings.afterRunInserted("run-2", "flow-1", "v", snapshot));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run_secret_binding"
                + " WHERE run_id='run-2'", Integer.class).intValue());
    }

    @Test
    void snapshotWithoutSecretRefsIsNoOp() throws Exception {
        run("run-3");
        bindings.afterRunInserted("run-3", "flow-1", "v", json.readTree("{\"plain\":\"value\"}"));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run_secret_binding",
                Integer.class).intValue());
    }

    @Test
    void scannerFindsOnlyFullyQualifiedUris() throws Exception {
        String id = "11111111-2222-3333-4444-555555555555";
        JsonNode snapshot = json.readTree("{\"a\":\"secret://" + id + "@7\","
                + "\"b\":\"secret:" + id + "\",\"c\":\"secret://" + id + "\"}");
        Map<String, long[]> refs = EtlRunSecretBindingService.refs(snapshot);
        assertEquals(1, refs.size());
        assertEquals(7L, refs.get(id)[0]);
    }

    private void run(String runId) {
        jdbc.update("INSERT INTO t_etl_run (id,flow_id,version_id,version_no,protocol_version,snapshot_hash,"
                        + "status,execution_generation,create_by,create_time,update_time)"
                        + " VALUES (?,?,'version-1',1,1,?,'QUEUED',1,1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
                runId, "flow-1", zeros(64));
    }

    private static String zeros(int count) {
        StringBuilder value = new StringBuilder(count);
        for (int i = 0; i < count; i++) value.append('0');
        return value.toString();
    }

    private static String key(String value) {
        StringBuilder padded = new StringBuilder(value);
        while (padded.length() < 16) padded.append('x');
        return padded.toString();
    }
}

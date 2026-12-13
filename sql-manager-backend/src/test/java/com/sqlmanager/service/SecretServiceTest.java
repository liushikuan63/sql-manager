package com.sqlmanager.service;

import com.sqlmanager.common.security.SecretCipher;
import com.sqlmanager.common.security.SecretException;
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
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Secret head/version behaviour: immutable versions, pointer CAS, bounded DTOs, idempotency. */
class SecretServiceTest {

    private JdbcTemplate jdbc;
    private SecretService service;
    private SecretCipher cipher;

    @BeforeEach
    void setUp() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:secret-" + java.util.UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(
                new ClassPathResource("sql/schema-h2.sql"),
                new ClassPathResource("sql/migration/v8-h2.sql")).execute(dataSource);
        jdbc = new JdbcTemplate(dataSource);
        jdbc.update("INSERT INTO t_operation_event_head (id,last_sequence,last_hash,revision,updated_at)"
                + " VALUES (1,0,?,0,CURRENT_TIMESTAMP)", OperationEventService.ZERO_HASH);
        jdbc.update("INSERT INTO t_migration_project (id,name,src_source_id,dest_source_id,create_by)"
                + " VALUES (5,'p',1,2,1)");
        Map<String, String> keyring = new LinkedHashMap<>();
        keyring.put("k1", Base64.getEncoder().encodeToString(fill((byte) 1)));
        cipher = new SecretCipher(keyring, "k1");
        DataSourceTransactionManager manager = new DataSourceTransactionManager(dataSource);
        service = new SecretService(jdbc, cipher, new ProjectAccessService(jdbc),
                new OperationEventService(jdbc, manager), manager);
    }

    @Test
    void createStoresOnlyCiphertextAndResolvesExactVersion() {
        Map<String, Object> created = service.create("PROJECT", 5L, " db-credential ", "p@ss",
                1L, "ADMIN", key("CREATE0000000001"));
        String id = (String) created.get("secretId");
        assertEquals("db-credential", created.get("name"));
        assertEquals(1L, ((Number) created.get("activeVersionNo")).longValue());

        String stored = jdbc.queryForObject("SELECT cipher_text FROM t_secret_version WHERE secret_id=?",
                String.class, id);
        assertTrue(stored.startsWith("v2:k1:"));
        assertFalse(stored.contains("p@ss"));
        assertEquals("p@ss", service.resolveVersion(id, 1L).plaintext);

        Map<String, Object> detail = service.detail(id, 1L, "ADMIN");
        assertFalse(detail.containsKey("cipherText"));
        assertFalse(detail.containsKey("value"));
        assertFalse(detail.containsKey("digest"));
    }

    @Test
    void rotateAppendsNewVersionAndKeepsOldCiphertextByteIdentical() {
        Map<String, Object> created = service.create("GLOBAL", null, "token", "v1",
                1L, "ADMIN", key("ROTATE0000000001"));
        String id = (String) created.get("secretId");
        String first = jdbc.queryForObject("SELECT cipher_text FROM t_secret_version"
                + " WHERE secret_id=? AND version_no=1", String.class, id);

        Map<String, Object> rotated = service.rotate(id, "v2", 1L, 1L, "ADMIN", key("ROTATE0000000002"));
        assertEquals(2L, ((Number) rotated.get("activeVersionNo")).longValue());
        assertEquals(2L, ((Number) rotated.get("revision")).longValue());
        assertEquals(first, jdbc.queryForObject("SELECT cipher_text FROM t_secret_version"
                + " WHERE secret_id=? AND version_no=1", String.class, id));
        assertEquals("v1", service.resolveVersion(id, 1L).plaintext);
        assertEquals("v2", service.resolveVersion(id, 2L).plaintext);
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM t_secret_version WHERE secret_id=?",
                Integer.class, id).intValue());
    }

    @Test
    void staleRevisionIsRejectedWithoutWrites() {
        String id = (String) service.create("GLOBAL", null, "token", "v1",
                1L, "ADMIN", key("STALE00000000001")).get("secretId");
        assertThrows(SecretException.class,
                () -> service.rotate(id, "v2", 99L, 1L, "ADMIN", key("STALE00000000002")));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM t_secret_version WHERE secret_id=?",
                Integer.class, id).intValue());
    }

    @Test
    void disableBlocksResolutionAndRestoreReactivates() {
        String id = (String) service.create("GLOBAL", null, "token", "v1",
                1L, "ADMIN", key("LIFE000000000001")).get("secretId");
        service.changeLifecycle(id, SecretService.DISABLED, 1L, 1L, "ADMIN", key("LIFE000000000002"));
        assertThrows(SecretException.class, () -> service.resolveVersion(id, 1L));
        service.changeLifecycle(id, SecretService.ACTIVE, 2L, 1L, "ADMIN", key("LIFE000000000003"));
        assertEquals("v1", service.resolveVersion(id, 1L).plaintext);
    }

    @Test
    void deleteHidesRowButRetainsNameAndRestoreReusesIdentity() {
        String id = (String) service.create("GLOBAL", null, "token", "v1",
                1L, "ADMIN", key("DEL0000000000001")).get("secretId");
        service.changeLifecycle(id, SecretService.DELETED, 1L, 1L, "ADMIN", key("DEL0000000000002"));
        assertEquals(0, service.list("GLOBAL", null, 1L, "ADMIN").size());
        assertThrows(SecretException.class, () -> service.create("GLOBAL", null, "token", "v2",
                1L, "ADMIN", key("DEL0000000000003")));
        service.changeLifecycle(id, SecretService.ACTIVE, 2L, 1L, "ADMIN", key("DEL0000000000004"));
        assertEquals(id, service.list("GLOBAL", null, 1L, "ADMIN").get(0).get("secretId"));
    }

    @Test
    void idempotentReplayReturnsRecordedResultWithoutSecondVersion() {
        String id = (String) service.create("GLOBAL", null, "token", "v1",
                1L, "ADMIN", key("IDEM0000000000001")).get("secretId");
        Map<String, Object> first = service.rotate(id, "v2", 1L, 1L, "ADMIN", key("IDEM0000000000002"));
        Map<String, Object> replay = service.rotate(id, "v2", 1L, 1L, "ADMIN", key("IDEM0000000000002"));
        assertEquals(true, replay.get("replayed"));
        assertEquals(first.get("revision"), replay.get("revision"));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM t_secret_version WHERE secret_id=?",
                Integer.class, id).intValue());
    }

    @Test
    void sameKeyWithChangedBodyIsConflict() {
        String id = (String) service.create("GLOBAL", null, "token", "v1",
                1L, "ADMIN", key("CONF0000000000001")).get("secretId");
        service.rotate(id, "v2", 1L, 1L, "ADMIN", key("CONF0000000000002"));
        assertThrows(SecretException.class,
                () -> service.rotate(id, "different", 1L, 1L, "ADMIN", key("CONF0000000000002")));
    }

    @Test
    void nonAdminCannotCreateOrList() {
        assertThrows(SecretException.class, () -> service.create("GLOBAL", null, "token", "v1",
                1L, "DBA", key("AUTH0000000000001")));
        assertThrows(SecretException.class, () -> service.list("GLOBAL", null, 1L, "VIEWER"));
    }

    @Test
    void listNeverExposesCipherOrDigest() {
        service.create("GLOBAL", null, "token", "v1", 1L, "ADMIN", key("LIST0000000000001"));
        List<Map<String, Object>> rows = service.list("GLOBAL", null, 1L, "ADMIN");
        assertEquals(1, rows.size());
        for (String forbidden : java.util.Arrays.asList("cipherText", "value", "digest", "keyId")) {
            assertFalse(rows.get(0).containsKey(forbidden), forbidden);
        }
    }

    private static byte[] fill(byte value) {
        byte[] bytes = new byte[32];
        java.util.Arrays.fill(bytes, value);
        return bytes;
    }

    private static String key(String value) {
        return value.length() >= 16 ? value : value + "0000000000000000";
    }
}

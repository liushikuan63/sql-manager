package com.sqlmanager.service;

import com.sqlmanager.common.security.DataSourcePasswordCipher;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.entity.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.h2.jdbcx.JdbcDataSource;

import java.util.Collections;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/** Verifies pointer-selected read-only credential resolution against the real v7/v8 fixture schema. */
class DataSourceCredentialReadServiceTest {

    private static final String KEY = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=";
    private static final String GOLDEN = "v2:test-key:oKGio6SlpqeoqaqrgXcQSSClL88DFvSkaAikF28UfLSbqD2AXbzQXocNXg";

    @Test
    void resolvesExactlyThePointerSelectedVersion() {
        JdbcDataSource dataSource = database();
        installV8CompatTables(dataSource);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        source(jdbc, 42L);
        jdbc.update("UPDATE t_data_source SET password='legacy-column-v1' WHERE id=42");
        jdbc.update("INSERT INTO t_data_source_credential_version(datasource_id,version_no,key_id,cipher_text,"
                        + "credential_digest,digest_algorithm,created_by,created_at)"
                        + " VALUES(42,1,'legacy-v1',?,'digest','HMAC-SHA-256-v1',1,CURRENT_TIMESTAMP)", "legacy-column-v1");
        jdbc.update("INSERT INTO t_data_source_credential_version(datasource_id,version_no,key_id,cipher_text,"
                        + "credential_digest,digest_algorithm,created_by,created_at)"
                        + " VALUES(42,3,'test-key',?,'digest','HMAC-SHA-256-v1',1,CURRENT_TIMESTAMP)", GOLDEN);
        jdbc.update("UPDATE t_data_source SET current_credential_version_no=3 WHERE id=42");

        DataSourcePasswordCipher cipher = new DataSourcePasswordCipher(KEY,
                Collections.singletonMap("test-key", KEY), true, true);
        DataSourceCredentialReadService service = new DataSourceCredentialReadService(jdbc, cipher);

        assertEquals("golden-password", service.password(datasource(42L)));
    }

    @Test
    void pointerOneReadsTheSameLegacyCiphertextThroughLegacyCipher() {
        JdbcDataSource dataSource = database();
        installV8CompatTables(dataSource);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        DataSourcePasswordCipher cipher = new DataSourcePasswordCipher(KEY);
        String stored = cipher.encrypt("version-one-plaintext");
        jdbc.update("INSERT INTO t_data_source(id,name,db_type,host,port,db_name,username,password,create_by,charset,deleted,current_credential_version_no)"
                        + " VALUES(45,'source-45','MYSQL','localhost',3306,'db','user',?,1,'utf8mb4',0,1)", stored);
        jdbc.update("INSERT INTO t_data_source_credential_version(datasource_id,version_no,key_id,cipher_text,credential_digest,digest_algorithm,created_by,created_at)"
                + " VALUES(45,1,'legacy-v1',?,'digest','HMAC-SHA-256-v1',1,CURRENT_TIMESTAMP)", stored);
        DataSource source = datasource(45L);
        source.setPassword(stored);

        com.sqlmanager.common.security.DataSourceCredentialResolver resolver =
                new com.sqlmanager.common.security.DataSourceCredentialResolver(cipher);
        resolver.setVersionedCredentialReader(new DataSourceCredentialReadService(jdbc, cipher));
        assertEquals("version-one-plaintext", resolver.password(source));
    }

    @Test
    void pointerOneRejectsVersionRowThatDoesNotMatchLegacyCiphertext() {
        JdbcDataSource dataSource = database();
        installV8CompatTables(dataSource);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        source(jdbc, 46L);
        jdbc.update("UPDATE t_data_source SET current_credential_version_no=1 WHERE id=46");
        jdbc.update("INSERT INTO t_data_source_credential_version(datasource_id,version_no,key_id,cipher_text,credential_digest,digest_algorithm,created_by,created_at)"
                + " VALUES(46,1,'legacy-v1','different-v1:opaque','digest','HMAC-SHA-256-v1',1,CURRENT_TIMESTAMP)");
        DataSource source = datasource(46L);

        com.sqlmanager.common.security.DataSourceCredentialResolver resolver =
                new com.sqlmanager.common.security.DataSourceCredentialResolver(new DataSourcePasswordCipher(KEY));
        resolver.setVersionedCredentialReader(new DataSourceCredentialReadService(jdbc, new DataSourcePasswordCipher(KEY)));
        assertThrows(IllegalStateException.class, () -> resolver.password(source));
    }

    @Test
    void danglingPointerFailsClosedInsteadOfFallingBackToLegacyCipherOrPlaintext() {
        JdbcDataSource dataSource = database();
        installV8CompatTables(dataSource);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        source(jdbc, 43L);
        jdbc.update("UPDATE t_data_source SET current_credential_version_no=9,"
                + "password='must-not-be-used' WHERE id=43");

        DataSourcePasswordCipher cipher = new DataSourcePasswordCipher(KEY,
                Collections.singletonMap("test-key", KEY), true, true);
        DataSourceCredentialReadService service = new DataSourceCredentialReadService(jdbc, cipher);

        assertThrows(IllegalStateException.class, () -> service.password(datasource(43L)));
    }

    @Test
    void missingVersionPointerUsesTheExactLegacyV1OrPlaintextCompatibilityPath() {
        JdbcDataSource dataSource = database();
        installV8CompatTables(dataSource);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        source(jdbc, 44L);

        DataSourcePasswordCipher cipher = new DataSourcePasswordCipher(KEY);
        DataSourceCredentialReadService service = new DataSourceCredentialReadService(jdbc, cipher);

        DataSource legacyPlaintext = datasource(44L);
        legacyPlaintext.setPassword("legacy-source-password");
        assertEquals("legacy-source-password", service.password(legacyPlaintext));
        legacyPlaintext.setPassword(cipher.encrypt("legacy-v1-secret"));
        assertEquals("legacy-v1-secret", service.password(legacyPlaintext));
    }

    private static void source(JdbcTemplate jdbc, long id) {
        jdbc.update("INSERT INTO t_data_source(id,name,db_type,host,port,db_name,username,password,"
                        + "create_by,charset,deleted) VALUES(?,?,'MYSQL','localhost',3306,'db','user','legacy-copy',"
                        + "1,'utf8mb4',0)", id, "source-" + id);
    }

    @Test
    void plaintextDeadlineBlocksLegacyValuesAfterNinetyDaysButKeepsCiphertextReadable() {
        JdbcDataSource dataSource = database();
        installV8CompatTables(dataSource);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE t_security_migration_state(id INT PRIMARY KEY,status VARCHAR(32),"
                + "activated_at TIMESTAMP,plaintext_deadline TIMESTAMP,attempt_count INT,revision BIGINT,updated_at TIMESTAMP)");
        jdbc.update("INSERT INTO t_security_migration_state VALUES(1,'MARKER_ADVANCED',?,?,0,0,CURRENT_TIMESTAMP)",
                java.sql.Timestamp.from(java.time.Instant.now().minus(91, java.time.temporal.ChronoUnit.DAYS)),
                java.sql.Timestamp.from(java.time.Instant.now().minus(1, java.time.temporal.ChronoUnit.DAYS)));
        source(jdbc, 47L);
        DataSourcePasswordCipher cipher = new DataSourcePasswordCipher(KEY);
        DataSourceCredentialReadService service = new DataSourceCredentialReadService(jdbc, cipher);
        DataSource plaintext = datasource(47L);
        plaintext.setPassword("legacy-plain");
        assertThrows(IllegalStateException.class, () -> service.password(plaintext));

        DataSource encrypted = datasource(47L);
        encrypted.setPassword(cipher.encrypt("still-readable"));
        assertEquals("still-readable", service.password(encrypted));
    }

    @Test
    void acceptsMigratedSchemaUpToMaxCompatibleVersionAndRejectsFutureVersion() {
        JdbcDataSource dataSource = database();
        installV8CompatTables(dataSource);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        source(jdbc, 48L);
        DataSourcePasswordCipher cipher = new DataSourcePasswordCipher(KEY);
        DataSourceCredentialReadService service = new DataSourceCredentialReadService(jdbc, cipher);
        DataSource ds = datasource(48L);
        ds.setPassword(cipher.encrypt("v13-secret"));

        jdbc.update("UPDATE t_management_schema_version SET schema_version=? WHERE scope='management'",
                com.sqlmanager.config.ManagementSchemaManager.MAX_COMPATIBLE_SCHEMA_VERSION);
        assertEquals(false, service.isVersioned(48L));
        assertEquals("v13-secret", service.password(ds));

        jdbc.update("UPDATE t_management_schema_version SET schema_version=? WHERE scope='management'",
                com.sqlmanager.config.ManagementSchemaManager.MAX_COMPATIBLE_SCHEMA_VERSION + 1);
        assertThrows(IllegalStateException.class, () -> service.isVersioned(48L));
        assertThrows(IllegalStateException.class, () -> service.password(ds));
    }

    private static DataSource datasource(long id) {
        DataSource source = new DataSource();
        source.setId(id);
        source.setPassword("legacy-copy");
        return source;
    }

    private static void installV8CompatTables(JdbcDataSource dataSource) {
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(dataSource);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE t_management_schema_version(scope VARCHAR(64) PRIMARY KEY,"
                + "schema_version INT NOT NULL,minimum_runtime_version INT NOT NULL,validated_at TIMESTAMP NOT NULL)");
        jdbc.update("INSERT INTO t_management_schema_version VALUES('management',8,7,CURRENT_TIMESTAMP)");
        jdbc.execute("ALTER TABLE t_data_source ADD current_credential_version_no BIGINT NULL");
        jdbc.execute("CREATE TABLE t_data_source_credential_version ("
                + "datasource_id BIGINT NOT NULL,version_no BIGINT NOT NULL,key_id VARCHAR(32) NOT NULL,"
                + "cipher_text CLOB NOT NULL,credential_digest VARCHAR(64) NOT NULL,digest_algorithm VARCHAR(32) NOT NULL,"
                + "created_by BIGINT NOT NULL,created_at TIMESTAMP NOT NULL,"
                + "PRIMARY KEY(datasource_id,version_no),UNIQUE(datasource_id,version_no))");
    }

    private static JdbcDataSource database() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:s1-credential-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        return dataSource;
    }
}

package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.security.DataSourceCredentialResolver;
import com.sqlmanager.common.security.DataSourcePasswordCipher;
import com.sqlmanager.common.util.JdbcUtil;
import com.sqlmanager.config.TestExecutionGate;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.service.DataSourceCredentialReadService;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

/** Proves preview/run use the exact pointer credential rather than the stale legacy column. */
class EtlVersionedCredentialUseTest {
    private static final String KEY = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=";
    private static final String V2 = "v2:test-key:oKGio6SlpqeoqaqrgXcQSSClL88DFvSkaAikF28UfLSbqD2AXbzQXocNXg";
    private static final String EXPECTED = "golden-password";

    void previewVersionOneLegacyPointerUsesLegacyCipherSuccessfully() {
        JdbcDataSource database = database();
        JdbcTemplate jdbc = versionedSchema(database, 42L);
        DataSource source = source(42L, "legacy-row-version-1");
        DataSourceMapper sources = mock(DataSourceMapper.class);
        when(sources.selectById(42L)).thenReturn(source);
        DataSourcePasswordCipher cipher = cipher();
        EtlPreviewService preview = new EtlPreviewService(null, null, null, new EtlHttpPolicy(""),
                sources, cipher, TestExecutionGate.ready(), "", "", command -> new RecordingWorker());
        preview.setCredentialResolver(resolver(jdbc, database, cipher));
        jdbc.update("UPDATE t_data_source SET password=?,current_credential_version_no=1 WHERE id=42",
                source.getPassword());

        ObjectNode budgets = json().createObjectNode().put("maxReadRows", 200).put("maxSampleRows", 20)
                .put("maxValueBytes", 16384).put("maxSampleTotalBytes", 131072)
                .put("maxHttpPages", 2).put("timeoutSeconds", 10);
        EtlPreviewCompiler.CompiledPreview compiled = new EtlPreviewCompiler.CompiledPreview(
                snapshot(source), "jdbc-preview-v1", "JDBC", "node-1", budgets,
                json().createArrayNode(), Collections.emptyMap());
        ObjectNode start = ReflectionTestUtils.invokeMethod(preview, "buildStartFrame", "preview", compiled, "nonce");
        assertEquals("legacy-row-version-1", start.path("connections").get(0).path("password").asText());
    }

    @Test
    void previewRejectsLegacySnapshotAfterCredentialVersionRotation() {
        JdbcDataSource database = database();
        JdbcTemplate jdbc = versionedSchema(database, 42L);
        DataSource source = source(42L, "stale-wrong-legacy-v1");
        DataSourceMapper sources = mock(DataSourceMapper.class);
        when(sources.selectById(42L)).thenReturn(source);
        DataSourcePasswordCipher cipher = cipher();
        EtlPreviewService preview = new EtlPreviewService(null, null, null, new EtlHttpPolicy(""),
                sources, cipher, TestExecutionGate.ready(), "", "", command -> new RecordingWorker());
        preview.setCredentialResolver(resolver(jdbc, database, cipher));

        jdbc.update("UPDATE t_data_source SET password='legacy-row-version-1' WHERE id=42");
        jdbc.update("UPDATE t_data_source SET current_credential_version_no=3 WHERE id=42");
        ObjectNode snapshot = snapshot(source);
        ObjectNode budgets = json().createObjectNode().put("maxReadRows", 200).put("maxSampleRows", 20)
                .put("maxValueBytes", 16384).put("maxSampleTotalBytes", 131072)
                .put("maxHttpPages", 2).put("timeoutSeconds", 10);
        ArrayNode fields = json().createArrayNode();
        EtlPreviewCompiler.CompiledPreview compiled = new EtlPreviewCompiler.CompiledPreview(
                snapshot, "jdbc-preview-v1", "JDBC", "node-1", budgets, fields, Collections.emptyMap());
        org.junit.jupiter.api.Assertions.assertThrows(EtlFlowException.class, () -> ReflectionTestUtils.invokeMethod(
                preview, "buildStartFrame", "preview", compiled, "nonce"));
    }

    @Test
    void etlRunRejectsLegacySnapshotAfterCredentialVersionRotation() {
        JdbcDataSource database = database();
        JdbcTemplate jdbc = versionedSchema(database, 42L);
        DataSource source = source(42L, "stale-wrong-legacy-v1");
        DataSourceMapper sources = mock(DataSourceMapper.class);
        when(sources.selectById(42L)).thenReturn(source);
        DataSourcePasswordCipher cipher = cipher();
        EtlRunService runs = new EtlRunService(mock(EtlFlowStore.class), mock(EtlFileStore.class),
                new EtlHttpPolicy(""), mock(EtlAdmissionGuard.class), sources, cipher,
                TestExecutionGate.ready(), json(), "", "");
        runs.setDataSourceCredentialResolver(resolver(jdbc, database, cipher));
        Map<String, Object> run = new HashMap<>();
        run.put("id", "run-42"); run.put("flowId", "flow-1"); run.put("versionId", "version-1");
        run.put("snapshotHash", "snapshot-hash"); run.put("executionGeneration", 1L);

        jdbc.update("UPDATE t_data_source SET password='legacy-row-version-1' WHERE id=42");
        jdbc.update("UPDATE t_data_source SET current_credential_version_no=3 WHERE id=42");
        org.junit.jupiter.api.Assertions.assertThrows(EtlFlowException.class,
                () -> ReflectionTestUtils.invokeMethod(runs, "start", run, snapshot(source), "nonce"));
        verify(sources).selectById(42L);
        runs.close();
    }

    private static DataSourcePasswordCipher cipher() {
        return new DataSourcePasswordCipher(KEY, Collections.singletonMap("test-key", KEY), true, true);
    }

    private static DataSourceCredentialResolver resolver(JdbcTemplate jdbc, JdbcDataSource database,
                                                          DataSourcePasswordCipher cipher) {
        DataSourceCredentialResolver resolver = new DataSourceCredentialResolver(cipher);
        resolver.setVersionedCredentialReader(new DataSourceCredentialReadService(jdbc, cipher));
        return resolver;
    }

    private static ObjectNode snapshot(DataSource source) {
        ObjectNode snapshot = json().createObjectNode().put("protocolVersion", 1).put("capabilityVersion", "jdbc-batch-v1");
        snapshot.putObject("plan").putObject("budgets").put("timeoutSeconds", 30);
        ObjectNode reference = snapshot.putArray("connections").addObject().put("id", source.getId())
                .put("configurationHash", EtlJdbcCompiler.configurationHash(source))
                .put("credentialRef", "datasource:" + source.getId());
        return snapshot;
    }

    private static JdbcTemplate versionedSchema(JdbcDataSource database, long sourceId) {
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(database);
        JdbcTemplate jdbc = new JdbcTemplate(database);
        jdbc.execute("ALTER TABLE t_data_source ADD current_credential_version_no BIGINT NULL");
        jdbc.execute("CREATE TABLE t_data_source_credential_version (datasource_id BIGINT NOT NULL,version_no BIGINT NOT NULL,"
                + "key_id VARCHAR(32) NOT NULL,cipher_text CLOB NOT NULL,credential_digest VARCHAR(64) NOT NULL,"
                + "digest_algorithm VARCHAR(32) NOT NULL,created_by BIGINT NOT NULL,created_at TIMESTAMP NOT NULL,"
                + "PRIMARY KEY(datasource_id,version_no),UNIQUE(datasource_id,version_no))");
        jdbc.execute("CREATE TABLE t_management_schema_version(scope VARCHAR(64) PRIMARY KEY,schema_version INT NOT NULL,"
                + "minimum_runtime_version INT NOT NULL,validated_at TIMESTAMP NOT NULL)");
        jdbc.update("INSERT INTO t_management_schema_version VALUES('management',8,7,CURRENT_TIMESTAMP)");
        jdbc.update("INSERT INTO t_data_source(id,name,db_type,host,port,db_name,username,password,create_by,charset,deleted,current_credential_version_no)"
                        + " VALUES(?,?,'MYSQL','localhost',3306,'db','user','stale-wrong-legacy-v1',1,'utf8mb4',0,3)",
                sourceId, "source-" + sourceId);
        jdbc.update("INSERT INTO t_data_source_credential_version(datasource_id,version_no,key_id,cipher_text,credential_digest,"
                        + "digest_algorithm,created_by,created_at) VALUES(42,1,'legacy-v1',?,'digest','HMAC-SHA-256-v1',1,CURRENT_TIMESTAMP)",
                "legacy-row-version-1");
        jdbc.update("INSERT INTO t_data_source_credential_version(datasource_id,version_no,key_id,cipher_text,credential_digest,"
                        + "digest_algorithm,created_by,created_at) VALUES(42,3,'test-key',?,'digest','HMAC-SHA-256-v1',1,CURRENT_TIMESTAMP)", V2);
        return jdbc;
    }

    private static DataSource source(long id, String password) {
        DataSource source = new DataSource(); source.setId(id); source.setName("source-" + id); source.setDbType("MYSQL");
        source.setHost("localhost"); source.setPort(3306); source.setDbName("db"); source.setUsername("user");
        source.setPassword(password); source.setCharset("utf8mb4"); return source;
    }

    private static ObjectMapper json() { return new ObjectMapper(); }
    private static JdbcDataSource database() {
        JdbcDataSource database = new JdbcDataSource();
        database.setURL("jdbc:h2:mem:etl-versioned-credential-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        return database;
    }

    private static final class RecordingWorker extends Process {
        @Override public java.io.OutputStream getOutputStream() { return new java.io.ByteArrayOutputStream(); }
        @Override public java.io.InputStream getInputStream() { return new java.io.ByteArrayInputStream(new byte[0]); }
        @Override public java.io.InputStream getErrorStream() { return new java.io.ByteArrayInputStream(new byte[0]); }
        @Override public int waitFor() { return 0; }
        @Override public int exitValue() { return 0; }
        @Override public void destroy() { }
    }
}

package com.sqlmanager.config;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.sql.init.SqlDataSourceScriptDatabaseInitializer;
import org.springframework.boot.autoconfigure.sql.init.SqlInitializationProperties;
import org.springframework.boot.sql.init.DatabaseInitializationMode;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.sqlmanager.config.ManagementDatabasePlatform.H2;
import static com.sqlmanager.config.ManagementSchemaV8Backfill.ZERO_HASH;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ManagementAuditChainStartupTest {
    private final JdbcDataSource installer = new JdbcDataSource();
    private final JdbcDataSource reader = new JdbcDataSource();
    private final RuntimeExecutionGate gate = new RuntimeExecutionGate(60000);
    private final ManagementInstanceGuard guard = new ManagementInstanceGuard(gate, () -> lockSession(reader), 1000);
    private final JdbcTemplate jdbc = new JdbcTemplate(installer);
    private Connection keepAlive;

    @BeforeEach
    void prepareDatabase() throws SQLException {
        String url = "jdbc:h2:mem:startup-audit-" + UUID.randomUUID();
        installer.setURL(url);
        keepAlive = installer.getConnection();
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(installer);
        jdbc.execute("CREATE TABLE t_management_schema_version (scope VARCHAR(64) PRIMARY KEY,"
                + " schema_version INT NOT NULL, minimum_runtime_version INT NOT NULL, validated_at TIMESTAMP NOT NULL)");
        jdbc.update("INSERT INTO t_management_schema_version VALUES ('management',7,7,CURRENT_TIMESTAMP)");
        try (ManagementLockSession maintenance = lockSession(installer)) {
            assertTrue(maintenance.acquire());
            maintenance.initializeOwner("test", "startup audit", "isolated H2 fixture");
        }
        // Same runtime identity for both sessions: business data is read-only, owner CAS still works.
        jdbc.execute("CREATE USER audit_reader PASSWORD ''");
        jdbc.execute("GRANT SELECT ON SCHEMA PUBLIC TO audit_reader");
        jdbc.execute("GRANT SELECT, UPDATE ON sql_manager_guard.t_runtime_owner TO audit_reader");
        reader.setURL(url);
        reader.setUser("audit_reader");
    }

    private ManagementLockSession lockSession(JdbcDataSource ds) throws SQLException {
        return ManagementLockSession.open(H2, "SINGLE_PROCESS_SMOKE", ds.getURL(), ds.getUser(), null, 2000);
    }

    @AfterEach
    void close() throws SQLException {
        guard.close();
        if (keepAlive != null) keepAlive.close();
    }

    private void install(int version) {
        new ManagementSchemaV8Migrator(installer, H2).migrate(7);
        if (version >= 9) new ManagementSchemaV9Migrator(installer, H2).migrate(8);
        if (version >= 10) new ManagementSchemaV10Migrator(installer, H2).migrate(9);
        if (version >= 11) new ManagementSchemaV11Migrator(installer, H2).migrate(10);
        if (version >= 12) new ManagementSchemaV12Migrator(installer, H2).migrate(11);
        if (version >= 13) new ManagementSchemaV13Migrator(installer, H2).migrate(12);
        assertEquals(version, jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class));
        assertEquals(ZERO_HASH, jdbc.queryForObject(
                "SELECT last_hash FROM t_operation_event_head WHERE id=1 AND last_sequence=0", String.class));
    }

    private SqlDataSourceScriptDatabaseInitializer initializer(JdbcDataSource ds, boolean migrateV8) {
        SqlInitializationProperties properties = new SqlInitializationProperties();
        properties.setMode(DatabaseInitializationMode.NEVER);
        return new ManagementDatabaseConfiguration().managementDatabaseScriptInitializer(ds, properties, H2,
                guard, new ManagementSchemaManager(ds, gate, false, true), gate, "", "",
                migrateV8, false, false, false, false, false);
    }

    private void startReadOnly() {
        assertFalse(initializer(reader, false).initializeDatabase());
        gate.complete(RuntimeExecutionGate.Stage.SCHEMA_VALIDATED);
        gate.complete(RuntimeExecutionGate.Stage.TASK_RECOVERY_COMPLETE);
        gate.complete(RuntimeExecutionGate.Stage.VALIDATION_RECOVERY_COMPLETE);
        assertTrue(gate.isReady(), gate.getStateDescription());
    }

    private IllegalStateException refuseStartup(JdbcDataSource ds) {
        Map<String, Object> state = jdbc.queryForMap("SELECT * FROM t_security_migration_state WHERE id=1");
        List<Map<String, Object>> heads = jdbc.queryForList("SELECT * FROM t_operation_event_head ORDER BY id");
        IllegalStateException error = assertThrows(IllegalStateException.class, initializer(ds, false)::initializeDatabase);
        assertTrue(error.getMessage().contains("audit chain"), error.getMessage());
        assertEquals("CLOSED:MANAGEMENT_SQL_INITIALIZATION_FAILED", gate.getStateDescription());
        assertEquals(heads, jdbc.queryForList("SELECT * FROM t_operation_event_head ORDER BY id"));
        assertEquals(state, jdbc.queryForMap("SELECT * FROM t_security_migration_state WHERE id=1"));
        return error;
    }

    private void event(int sequence, String previous, String hash) {
        jdbc.update("INSERT INTO t_operation_event (event_id,sequence_no,action,target_type,target_id,detail_json,"
                        + "occurred_at,prev_hash,event_hash,algorithm_version) VALUES (?,?,'A','T','1','{}',CURRENT_TIMESTAMP,?,?,1)",
                "e" + sequence, sequence, previous, hash);
    }

    @Test
    void v7DoesNotRequireAuditTables() {
        startReadOnly();
    }

    @Test
    void explicitMigrationStillCreatesGenesisWithScriptsDisabled() {
        initializer(installer, true).initializeDatabase();
        assertEquals(ZERO_HASH, jdbc.queryForObject(
                "SELECT last_hash FROM t_operation_event_head WHERE id=1 AND last_sequence=0", String.class));
    }

    @Test
    void acceptsExistingGenesisWithSelectOnly() {
        install(8);
        startReadOnly();
    }

    private void grantAuditAppend() {
        jdbc.execute("GRANT INSERT ON t_operation_event TO audit_reader");
        jdbc.execute("GRANT UPDATE ON t_operation_event_head TO audit_reader");
    }

    @Test
    void runtimeWithAuditAppendPrivilegesStillRequiresAnExistingHead() {
        install(13);
        grantAuditAppend();
        assertEquals(1, jdbc.update("DELETE FROM t_operation_event_head WHERE id=1 AND last_sequence=0"));
        assertNull(refuseStartup(reader).getCause(), "must not attempt to create a replacement head");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void acceptsValidChainWithOrWithoutAuditAppend(boolean allowAppend) {
        install(13);
        if (allowAppend) grantAuditAppend();
        event(1, ZERO_HASH, "first");
        event(2, "first", "second");
        assertEquals(1, jdbc.update("UPDATE t_operation_event_head SET last_sequence=2,last_hash='second' WHERE id=1"));
        startReadOnly();
    }

    @ParameterizedTest
    @ValueSource(ints = {8, 9, 10, 11, 12, 13})
    void refusesMissingHeadEvenWhenEmptyAndAllowedToWrite(int version) {
        install(version);
        assertEquals(1, jdbc.update("DELETE FROM t_operation_event_head WHERE id=1 AND last_sequence=0"));
        refuseStartup(installer);
    }

    @Test
    void refusesOrphanedEventsWithoutTryingToMarkCorrupt() {
        install(8);
        event(1, ZERO_HASH, "first");
        assertEquals(1, jdbc.update("DELETE FROM t_operation_event_head WHERE id=1 AND last_sequence=0"));
        assertNull(refuseStartup(reader).getCause(), "must not fail due to a denied write");
    }

    @ParameterizedTest
    @CsvSource({"3,first,3,second", "2,wrong,2,second", "2,first,1,second", "2,first,2,wrong"})
    void refusesGapBadLinkOrDisagreeingHeadWithoutChangingState(int sequence, String previous, int head, String hash) {
        install(13);
        event(1, ZERO_HASH, "first");
        event(sequence, previous, "second");
        assertEquals(1, jdbc.update("UPDATE t_operation_event_head SET last_sequence=?,last_hash=? WHERE id=1", head, hash));
        refuseStartup(installer);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void refusesNonCanonicalHeadAloneOrAlongsideCanonicalHead(boolean includeCanonical) {
        install(8);
        // Model a database whose singleton constraint was not enforced.
        jdbc.execute("ALTER TABLE t_operation_event_head RENAME TO original_head");
        jdbc.execute("CREATE TABLE t_operation_event_head AS SELECT * FROM original_head WHERE id=2");
        if (includeCanonical) jdbc.update("INSERT INTO t_operation_event_head SELECT * FROM original_head");
        jdbc.update("INSERT INTO t_operation_event_head VALUES (2,0,?,0,CURRENT_TIMESTAMP)", ZERO_HASH);
        refuseStartup(installer);
    }

    @Test
    void databaseReadFailureClosesGate() {
        install(8);
        jdbc.execute("ALTER TABLE t_operation_event RENAME TO unavailable_events");
        assertTrue(refuseStartup(reader).getCause() instanceof SQLException);
    }
}

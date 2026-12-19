package com.sqlmanager.config;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import java.sql.Timestamp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ManagementSchemaV13MigratorTest {
    private JdbcDataSource database(int version) {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:v13_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE t_management_schema_version(scope VARCHAR(64) PRIMARY KEY,schema_version INT NOT NULL,minimum_runtime_version INT NOT NULL,validated_at TIMESTAMP NOT NULL)");
        jdbc.update("INSERT INTO t_management_schema_version VALUES('management',?,7,CURRENT_TIMESTAMP)", version);
        return dataSource;
    }

    private JdbcDataSource databaseWithLedger(int version, int minimumRuntimeVersion, Timestamp validatedAt) {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:v13_ledger_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE t_management_schema_version(scope VARCHAR(64) PRIMARY KEY,schema_version INT NOT NULL,minimum_runtime_version INT NOT NULL,validated_at TIMESTAMP)");
        jdbc.update("INSERT INTO t_management_schema_version VALUES('management',?,?,?)", version, minimumRuntimeVersion, validatedAt);
        return dataSource;
    }

    private JdbcDataSource databaseWithoutUniqueLedger(int version) {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:v13_duplicate_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE t_management_schema_version(scope VARCHAR(64),schema_version INT NOT NULL,minimum_runtime_version INT NOT NULL,validated_at TIMESTAMP NOT NULL)");
        jdbc.update("INSERT INTO t_management_schema_version VALUES('management',?,7,CURRENT_TIMESTAMP)", version);
        jdbc.update("INSERT INTO t_management_schema_version VALUES('management',?,7,CURRENT_TIMESTAMP)", version);
        return dataSource;
    }

    @Test
    void rejectsWrongMinimumRuntimeVersionBeforeCreatingV13Table() {
        JdbcDataSource dataSource = databaseWithLedger(12, 6, new Timestamp(System.currentTimeMillis()));
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        ManagementSchemaV13Migrator migrator = new ManagementSchemaV13Migrator(dataSource, ManagementDatabasePlatform.H2);
        assertThrows(IllegalStateException.class, () -> migrator.migrate(12));
        assertEquals(12, jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version WHERE scope='management'", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_name='T_ETL_REPLAY_RECEIPT'", Integer.class));
    }

    @Test
    void rejectsMissingLedgerValidationTimestampBeforeCreatingV13Table() {
        JdbcDataSource dataSource = databaseWithLedger(12, 7, null);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        ManagementSchemaV13Migrator migrator = new ManagementSchemaV13Migrator(dataSource, ManagementDatabasePlatform.H2);
        assertThrows(IllegalStateException.class, () -> migrator.migrate(12));
        assertEquals(12, jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version WHERE scope='management'", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_name='T_ETL_REPLAY_RECEIPT'", Integer.class));
    }

    @Test
    void refusesFutureLedgerVersion() {
        JdbcDataSource dataSource = database(14);
        ManagementSchemaV13Migrator migrator = new ManagementSchemaV13Migrator(dataSource, ManagementDatabasePlatform.H2);
        assertThrows(IllegalStateException.class, () -> migrator.migrate(14));
    }

    @Test
    void rejectsDuplicateManagementLedgerRowsBeforeDdlOrVersionChange() {
        JdbcDataSource dataSource = databaseWithoutUniqueLedger(12);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        ManagementSchemaV13Migrator migrator = new ManagementSchemaV13Migrator(dataSource, ManagementDatabasePlatform.H2);
        assertThrows(IllegalStateException.class, () -> migrator.migrate(12));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM t_management_schema_version WHERE scope='management' AND schema_version=12", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_name='T_ETL_REPLAY_RECEIPT'", Integer.class));
    }

    @Test
    void migratesV12ToV13AndIsIdempotentWithExistingReceipt() {
        JdbcDataSource dataSource = database(12);
        ManagementSchemaV13Migrator migrator = new ManagementSchemaV13Migrator(dataSource, ManagementDatabasePlatform.H2);
        migrator.migrate(12);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        assertEquals(13, jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version WHERE scope='management'", Integer.class));
        jdbc.update("INSERT INTO t_etl_replay_receipt (id,parent_run_id,actor_id,idempotency_key_hash,request_hash,replay_id,state,response_json,created_at,updated_at) VALUES('receipt','parent',7,'keyhash','requesthash','replay','SUCCEEDED','{}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        migrator.migrate(13);
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_replay_receipt WHERE id='receipt'", Integer.class));
        assertEquals(13, jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version WHERE scope='management'", Integer.class));
    }

    @Test
    void refusesStaleObservedVersionWithoutAdvancingLedgerOrCreatingReceiptTable() {
        JdbcDataSource dataSource = database(11);
        ManagementSchemaV13Migrator migrator = new ManagementSchemaV13Migrator(dataSource, ManagementDatabasePlatform.H2);
        assertThrows(IllegalStateException.class, () -> migrator.migrate(12));
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        assertEquals(11, jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version WHERE scope='management'", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_name='T_ETL_REPLAY_RECEIPT'", Integer.class));
    }

    @Test
    void doesNotBorrowMissingColumnFromLikePatternMatchingDecoyTable() throws Exception {
        JdbcDataSource dataSource = database(12);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE t_etl_replay_receipt ("
                + "id VARCHAR(64) NOT NULL PRIMARY KEY, parent_run_id VARCHAR(128) NOT NULL, actor_id BIGINT NOT NULL, "
                + "idempotency_key_hash VARCHAR(64) NOT NULL, request_hash VARCHAR(64) NOT NULL, replay_id VARCHAR(128) NOT NULL, "
                + "state VARCHAR(32) NOT NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL, "
                + "CONSTRAINT uk_etl_replay_identity UNIQUE(actor_id,parent_run_id,idempotency_key_hash))");
        jdbc.execute("CREATE TABLE txetl_replay_receipt (response_json TEXT NOT NULL)");
        java.util.Set<String> returnedTables = new java.util.HashSet<>();
        try (java.sql.Connection connection = dataSource.getConnection();
             java.sql.ResultSet columns = connection.getMetaData().getColumns(connection.getCatalog(), connection.getSchema(), "T_ETL_REPLAY_RECEIPT", null)) {
            while (columns.next()) returnedTables.add(columns.getString("TABLE_NAME"));
        }
        assertTrue(returnedTables.contains("T_ETL_REPLAY_RECEIPT"));
        assertTrue(returnedTables.contains("TXETL_REPLAY_RECEIPT"), "H2 JDBC metadata should exercise underscore as table-pattern wildcard");
        ManagementSchemaV13Migrator migrator = new ManagementSchemaV13Migrator(dataSource, ManagementDatabasePlatform.H2);
        assertThrows(IllegalStateException.class, () -> migrator.migrate(12));
        assertEquals(12, jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version WHERE scope='management'", Integer.class));
    }

    @Test
    void refusesShortTextColumnWhereLongTextPayloadIsRequired() {
        JdbcDataSource dataSource = database(12);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE t_etl_replay_receipt ("
                + "id VARCHAR(64) NOT NULL PRIMARY KEY, parent_run_id VARCHAR(128) NOT NULL, actor_id BIGINT NOT NULL, "
                + "idempotency_key_hash VARCHAR(64) NOT NULL, request_hash VARCHAR(64) NOT NULL, replay_id VARCHAR(128) NOT NULL, "
                + "state VARCHAR(32) NOT NULL, response_json VARCHAR(255) NOT NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL, "
                + "CONSTRAINT uk_etl_replay_identity UNIQUE(actor_id,parent_run_id,idempotency_key_hash))");
        ManagementSchemaV13Migrator migrator = new ManagementSchemaV13Migrator(dataSource, ManagementDatabasePlatform.H2);
        assertThrows(IllegalStateException.class, () -> migrator.migrate(12));
        assertEquals(12, jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version WHERE scope='management'", Integer.class));
    }

    @Test
    void refusesUndersizedIdentifierColumnsEvenWhenOtherStructureIsValid() {
        JdbcDataSource dataSource = database(12);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE t_etl_replay_receipt ("
                + "id VARCHAR(1) NOT NULL PRIMARY KEY, parent_run_id VARCHAR(128) NOT NULL, actor_id BIGINT NOT NULL, "
                + "idempotency_key_hash VARCHAR(64) NOT NULL, request_hash VARCHAR(64) NOT NULL, replay_id VARCHAR(128) NOT NULL, "
                + "state VARCHAR(32) NOT NULL, response_json TEXT NOT NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL, "
                + "CONSTRAINT uk_etl_replay_identity UNIQUE(actor_id,parent_run_id,idempotency_key_hash))");
        ManagementSchemaV13Migrator migrator = new ManagementSchemaV13Migrator(dataSource, ManagementDatabasePlatform.H2);
        assertThrows(IllegalStateException.class, () -> migrator.migrate(12));
        assertEquals(12, jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version WHERE scope='management'", Integer.class));
    }

    @Test
    void refusesTimeColumnsWhereTimestampContractIsRequired() {
        JdbcDataSource dataSource = database(12);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE t_etl_replay_receipt ("
                + "id VARCHAR(64) NOT NULL PRIMARY KEY, parent_run_id VARCHAR(128) NOT NULL, actor_id BIGINT NOT NULL, "
                + "idempotency_key_hash VARCHAR(64) NOT NULL, request_hash VARCHAR(64) NOT NULL, replay_id VARCHAR(128) NOT NULL, "
                + "state VARCHAR(32) NOT NULL, response_json TEXT NOT NULL, created_at TIME NOT NULL, updated_at TIMESTAMP NOT NULL, "
                + "CONSTRAINT uk_etl_replay_identity UNIQUE(actor_id,parent_run_id,idempotency_key_hash))");
        ManagementSchemaV13Migrator migrator = new ManagementSchemaV13Migrator(dataSource, ManagementDatabasePlatform.H2);
        assertThrows(IllegalStateException.class, () -> migrator.migrate(12));
        assertEquals(12, jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version WHERE scope='management'", Integer.class));
    }

    @Test
    void refusesTableWithWrongColumnNullabilityOrMissingCompositeUniqueKey() {
        JdbcDataSource dataSource = database(12);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE t_etl_replay_receipt ("
                + "id VARCHAR(64) PRIMARY KEY, parent_run_id VARCHAR(128), actor_id BIGINT NOT NULL, "
                + "idempotency_key_hash VARCHAR(64) NOT NULL, request_hash VARCHAR(64) NOT NULL, replay_id VARCHAR(128) NOT NULL, "
                + "state VARCHAR(32) NOT NULL, response_json TEXT NOT NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL)");
        ManagementSchemaV13Migrator migrator = new ManagementSchemaV13Migrator(dataSource, ManagementDatabasePlatform.H2);
        assertThrows(IllegalStateException.class, () -> migrator.migrate(12));
        assertEquals(12, jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version WHERE scope='management'", Integer.class));
    }

    @Test
    void refusesTableWithCorrectColumnNamesButWrongTypeNullableIdentityAndNoPrimaryKey() {
        JdbcDataSource dataSource = database(12);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE t_etl_replay_receipt ("
                + "id INT, parent_run_id VARCHAR(128) NOT NULL, actor_id BIGINT, idempotency_key_hash VARCHAR(64), "
                + "request_hash VARCHAR(64) NOT NULL, replay_id VARCHAR(128) NOT NULL, state VARCHAR(32) NOT NULL, "
                + "response_json INT, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL, "
                + "CONSTRAINT uk_etl_replay_identity UNIQUE(actor_id,parent_run_id,idempotency_key_hash))");
        ManagementSchemaV13Migrator migrator = new ManagementSchemaV13Migrator(dataSource, ManagementDatabasePlatform.H2);
        assertThrows(IllegalStateException.class, () -> migrator.migrate(12));
        assertEquals(12, jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version WHERE scope='management'", Integer.class));
    }

    @Test
    void refusesMalformedExistingReceiptTable() {
        JdbcDataSource dataSource = database(12);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE t_etl_replay_receipt(id VARCHAR(64) PRIMARY KEY)");
        ManagementSchemaV13Migrator migrator = new ManagementSchemaV13Migrator(dataSource, ManagementDatabasePlatform.H2);
        assertThrows(IllegalStateException.class, () -> migrator.migrate(12));
        assertEquals(12, jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version WHERE scope='management'", Integer.class));
    }

    @Test
    void refusesIncorrectColumnTypeEvenWhenColumnNamesAndUniqueKeyExist() {
        JdbcDataSource dataSource = database(12);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE t_etl_replay_receipt ("
                + "id VARCHAR(64) PRIMARY KEY, parent_run_id VARCHAR(128) NOT NULL, actor_id VARCHAR(128) NOT NULL, "
                + "idempotency_key_hash VARCHAR(64) NOT NULL, request_hash VARCHAR(64) NOT NULL, replay_id VARCHAR(128) NOT NULL, "
                + "state VARCHAR(32) NOT NULL, response_json TEXT NOT NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL, "
                + "CONSTRAINT uk_etl_replay_identity UNIQUE(actor_id,parent_run_id,idempotency_key_hash))");
        ManagementSchemaV13Migrator migrator = new ManagementSchemaV13Migrator(dataSource, ManagementDatabasePlatform.H2);
        assertThrows(IllegalStateException.class, () -> migrator.migrate(12));
        assertEquals(12, jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version WHERE scope='management'", Integer.class));
    }

    @Test
    void refusesTableWithMissingPrimaryKeyEvenWhenUniqueIdentityExists() {
        JdbcDataSource dataSource = database(12);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE t_etl_replay_receipt ("
                + "id VARCHAR(64) NOT NULL, parent_run_id VARCHAR(128) NOT NULL, actor_id BIGINT NOT NULL, "
                + "idempotency_key_hash VARCHAR(64) NOT NULL, request_hash VARCHAR(64) NOT NULL, replay_id VARCHAR(128) NOT NULL, "
                + "state VARCHAR(32) NOT NULL, response_json TEXT NOT NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL, "
                + "CONSTRAINT uk_etl_replay_identity UNIQUE(actor_id,parent_run_id,idempotency_key_hash))");
        ManagementSchemaV13Migrator migrator = new ManagementSchemaV13Migrator(dataSource, ManagementDatabasePlatform.H2);
        assertThrows(IllegalStateException.class, () -> migrator.migrate(12));
        assertEquals(12, jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version WHERE scope='management'", Integer.class));
    }

    @Test
    void rejectsStaleObservedVersionWhenLedgerHasAdvancedPastV12() {
        JdbcDataSource dataSource = database(13);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                new org.springframework.core.io.ClassPathResource("sql/migration/v13-h2.sql")).execute(dataSource);
        ManagementSchemaV13Migrator migrator = new ManagementSchemaV13Migrator(dataSource, ManagementDatabasePlatform.H2);
        assertThrows(IllegalStateException.class, () -> migrator.migrate(12));

        assertEquals(13, jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version WHERE scope='management'", Integer.class));
    }

    @Test
    void rejectsUnsupportedFutureLedgerVersionEvenWhenReceiptTableIsValid() {
        JdbcDataSource dataSource = database(14);
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                new org.springframework.core.io.ClassPathResource("sql/migration/v13-h2.sql")).execute(dataSource);
        ManagementSchemaV13Migrator migrator = new ManagementSchemaV13Migrator(dataSource, ManagementDatabasePlatform.H2);
        assertThrows(IllegalStateException.class, () -> migrator.migrate(14));
    }

    @Test
    void validatesTheReceiptSchemaEvenWhenLedgerAlreadyReportsV13() {
        JdbcDataSource dataSource = database(13);
        ManagementSchemaV13Migrator migrator = new ManagementSchemaV13Migrator(dataSource, ManagementDatabasePlatform.H2);
        assertThrows(IllegalStateException.class, () -> migrator.migrate(13));
    }

    @Test
    void mysqlLongTextAllowsUtf8mb4CharacterSizesAndRejectsMediumText() {
        java.util.Map<String, Integer> types = java.util.Collections.singletonMap("response_json", java.sql.Types.LONGVARCHAR);
        // utf8mb4 LONGTEXT reported by Connector/J 8.x (Integer.MAX_VALUE / 4) and full byte max
        ManagementSchemaV13Migrator.assertTextColumn(types, java.util.Collections.singletonMap("response_json", 536_870_911),
                "response_json", ManagementDatabasePlatform.MYSQL);
        ManagementSchemaV13Migrator.assertTextColumn(types, java.util.Collections.singletonMap("response_json", Integer.MAX_VALUE),
                "response_json", ManagementDatabasePlatform.MYSQL);
        // MEDIUMTEXT (16_777_215) and TEXT (65535) must still fail closed on MySQL
        assertThrows(IllegalStateException.class, () -> ManagementSchemaV13Migrator.assertTextColumn(
                types, java.util.Collections.singletonMap("response_json", 16_777_215),
                "response_json", ManagementDatabasePlatform.MYSQL));
        assertThrows(IllegalStateException.class, () -> ManagementSchemaV13Migrator.assertTextColumn(
                types, java.util.Collections.singletonMap("response_json", 65_535),
                "response_json", ManagementDatabasePlatform.MYSQL));
    }
}

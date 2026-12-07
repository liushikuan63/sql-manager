package com.sqlmanager.config;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DataInitializerTest {

    @Test
    void explicitSchemaMigrationFailureStopsStartup() throws Exception {
        DataInitializer initializer = new DataInitializer();
        DataSource dataSource = mock(DataSource.class);
        when(dataSource.getConnection()).thenThrow(new SQLException("management unavailable"));
        RuntimeExecutionGate gate = mock(RuntimeExecutionGate.class);
        ReflectionTestUtils.setField(initializer, "executionGate", gate);
        ReflectionTestUtils.setField(initializer, "schemaManager", new ManagementSchemaManager(dataSource, gate, true));

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> initializer.run());

        assertTrue(failure.getMessage().contains("Management schema validation"), failure.getMessage());
        org.mockito.Mockito.verify(gate).failClosed("MANAGEMENT_DATA_INITIALIZATION_FAILED");
    }

    @Test
    void shardCheckpointUpgradeIsIdempotent() throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:shard-upgrade;DB_CLOSE_DELAY=-1")) {
            DataInitializer.ensureShardCheckpointTable(connection);
            DataInitializer.ensureShardCheckpointTable(connection);

            try (java.sql.ResultSet tables = connection.getMetaData().getTables(
                    null, null, "T_MIGRATION_SHARD_CKPT", new String[]{"TABLE"})) {
                assertTrue(tables.next());
            }
        }
    }

    @Test
    void acceptsCredentialsThatFitBothBootstrapAndLoginBoundaries() {
        assertDoesNotThrow(() -> DataInitializer.validateBootstrapInput(
                "admin", "safe-bootstrap-password-2026", "System Administrator"));
    }

    @Test
    void rejectsAnEmptyOrOversizedBootstrapUsername() {
        assertThrows(IllegalStateException.class,
                () -> DataInitializer.validateBootstrapInput("  ", "safe-bootstrap-password-2026", null));
        assertThrows(IllegalStateException.class,
                () -> DataInitializer.validateBootstrapInput(repeat('a', 65), "safe-bootstrap-password-2026", null));
    }

    @Test
    void rejectsPasswordsOutsideTheSharedBcryptInputBoundary() {
        assertThrows(IllegalStateException.class,
                () -> DataInitializer.validateBootstrapInput("admin", "too-short", null));
        assertThrows(IllegalStateException.class,
                () -> DataInitializer.validateBootstrapInput("admin", repeat('\u4e2d', 25), null));
    }

    @Test
    void rejectsAnOversizedBootstrapDisplayName() {
        assertThrows(IllegalStateException.class,
                () -> DataInitializer.validateBootstrapInput("admin", "safe-bootstrap-password-2026", repeat('n', 65)));
    }

    @Test
    void removesOnlyFullyIdenticalBuiltInTypeMappingSeeds() throws Exception {
        try (Connection connection = typeMappingDataSource("type-mapping-cleanup").getConnection();
             Statement statement = connection.createStatement()) {
            createTypeMappingTable(statement);
            insertTypeMapping(statement, 1L, "ORACLE", "MYSQL", "NUMBER", "DECIMAL", 100, 1);
            insertTypeMapping(statement, 2L, "ORACLE", "MYSQL", "NUMBER", "DECIMAL", 100, 1);
            insertTypeMapping(statement, 3L, "ORACLE", "MYSQL", "NUMBER", "DECIMAL", 200, 1);
            insertTypeMapping(statement, 4L, "ORACLE", "MYSQL", "NUMBER", "DECIMAL", 100, 0);

            assertEquals(1, DataInitializer.removeDuplicateSystemTypeMappings(connection));
            assertEquals(3, count(statement, "SELECT COUNT(*) FROM t_type_mapping"));
            assertEquals(0, count(statement, "SELECT COUNT(*) FROM t_type_mapping WHERE id = 2"));
            assertEquals(1, count(statement, "SELECT COUNT(*) FROM t_type_mapping WHERE id = 3 AND priority = 200"));
            assertEquals(1, count(statement, "SELECT COUNT(*) FROM t_type_mapping WHERE id = 4 AND is_system = 0"));
        }
    }

    @Test
    void addsTheSeedIdentityRuleAfterRemovingExactSystemDuplicates() throws Exception {
        try (Connection connection = typeMappingDataSource("type-mapping-unique-rule").getConnection();
             Statement statement = connection.createStatement()) {
            createTypeMappingTable(statement);
            insertTypeMapping(statement, 1L, "ORACLE", "MYSQL", "NUMBER", "DECIMAL", 100, 1);
            insertTypeMapping(statement, 2L, "ORACLE", "MYSQL", "NUMBER", "DECIMAL", 100, 1);

            assertDoesNotThrow(() -> DataInitializer.ensureTypeMappingUniqueRule(connection));
            assertDoesNotThrow(() -> DataInitializer.ensureTypeMappingUniqueRule(connection));
            assertEquals(1, count(statement, "SELECT COUNT(*) FROM t_type_mapping"));
            assertDoesNotThrow(() -> insertTypeMapping(statement, 3L, "ORACLE", "MYSQL", "NUMBER", "DECIMAL", 100, 0));
            assertThrows(SQLException.class,
                    () -> insertTypeMapping(statement, 4L, "ORACLE", "MYSQL", "NUMBER", "DECIMAL", 100, 1));
        }
    }

    private JdbcDataSource typeMappingDataSource(String databaseName) {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + databaseName + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        return dataSource;
    }

    private void createTypeMappingTable(Statement statement) throws SQLException {
        statement.execute("CREATE TABLE t_type_mapping ("
                + "id BIGINT PRIMARY KEY, src_db_type VARCHAR(32) NOT NULL, dest_db_type VARCHAR(32) NOT NULL, "
                + "src_type VARCHAR(64) NOT NULL, dest_type VARCHAR(64) NOT NULL, "
                + "priority INT NOT NULL, is_system SMALLINT NOT NULL)");
    }

    private void insertTypeMapping(Statement statement, long id, String sourceDatabase, String destinationDatabase,
                                   String sourceType, String destinationType, int priority, int system)
            throws SQLException {
        statement.executeUpdate("INSERT INTO t_type_mapping "
                + "(id, src_db_type, dest_db_type, src_type, dest_type, priority, is_system) VALUES ("
                + id + ", '" + sourceDatabase + "', '" + destinationDatabase + "', '" + sourceType + "', '"
                + destinationType + "', " + priority + ", " + system + ")");
    }

    private int count(Statement statement, String query) throws SQLException {
        try (ResultSet result = statement.executeQuery(query)) {
            result.next();
            return result.getInt(1);
        }
    }

    private static String repeat(char value, int count) {
        StringBuilder builder = new StringBuilder(count);
        for (int index = 0; index < count; index++) {
            builder.append(value);
        }
        return builder.toString();
    }
}

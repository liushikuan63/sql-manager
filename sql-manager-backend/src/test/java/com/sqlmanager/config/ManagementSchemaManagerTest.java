package com.sqlmanager.config;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ManagementSchemaManagerTest {
    @Test
    void futureVersionRefusesBeforeAnyLegacyDdl() throws Exception {
        JdbcDataSource ds = database();
        script(ds);
        try (Connection connection = ds.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE t_management_schema_version (scope VARCHAR(64) PRIMARY KEY, schema_version INT NOT NULL, minimum_runtime_version INT NOT NULL, validated_at TIMESTAMP NOT NULL)");
            statement.execute("INSERT INTO t_management_schema_version VALUES ('management',99,99,CURRENT_TIMESTAMP)");
            statement.execute("ALTER TABLE t_migration_task DROP COLUMN execution_generation");
        }
        ManagementSchemaManager manager = manager(ds, true);
        assertThrows(IllegalStateException.class, manager::prepareSqlInitialization);
        try (Connection connection = ds.getConnection()) {
            assertFalse(ManagementSchemaManager.columnExists(connection, "t_migration_task", "execution_generation"));
        }
    }

    @Test
    void noImplicitLegacyUpgradeAndNoCrossSchemaColumnFalsePositive() throws Exception {
        JdbcDataSource ds = database();
        script(ds);
        try (Connection connection = ds.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE t_migration_task DROP COLUMN execution_generation");
            statement.execute("CREATE SCHEMA decoy");
            statement.execute("CREATE TABLE decoy.t_migration_task (execution_generation BIGINT)");
            assertFalse(ManagementSchemaManager.columnExists(connection, "t_migration_task", "execution_generation"));
        }
        assertThrows(IllegalStateException.class, manager(ds, false)::prepareSqlInitialization);
        try (Connection connection = ds.getConnection()) {
            assertFalse(ManagementSchemaManager.tableExists(connection, "t_management_schema_version"));
            assertFalse(ManagementSchemaManager.columnExists(connection, "t_migration_task", "execution_generation"));
        }
    }

    @Test
    void explicitUpgradePreservesAllDurableTaskAndAccountDataAndIsReentrant() throws Exception {
        JdbcDataSource ds = database();
        script(ds);
        try (Connection connection = ds.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("INSERT INTO t_sys_user(id,username,password,role,status,deleted) VALUES(11,'existing','unchanged-hash','ADMIN',1,0)");
            statement.execute("INSERT INTO t_migration_task(id,project_id,src_schema,src_table,dest_schema,dest_table,status,last_pk_value,migrated_rows,failure_code,execution_generation) VALUES(13,7,'s','a','d','b',4,'991',17,'task.commitPending',23)");
            statement.execute("INSERT INTO t_migration_shard_ckpt(task_id,shard_no,last_pk_value,migrated_rows,status) VALUES(13,0,'990',16,3)");
            statement.execute("ALTER TABLE t_migration_task DROP COLUMN time_end");
        }
        ManagementSchemaManager manager = manager(ds, true);
        manager.prepareSqlInitialization();
        manager.validateAndRecord();
        ManagementSchemaManager restarted = manager(ds, false);
        restarted.prepareSqlInitialization();
        restarted.validateAndRecord();
        try (Connection connection = ds.getConnection(); Statement statement = connection.createStatement()) {
            try (java.sql.ResultSet rows = statement.executeQuery("SELECT last_pk_value,migrated_rows,failure_code,execution_generation FROM t_migration_task WHERE id=13")) {
                assertTrue(rows.next()); assertEquals("991", rows.getString(1)); assertEquals(17L, rows.getLong(2));
                assertEquals("task.commitPending", rows.getString(3)); assertEquals(23L, rows.getLong(4));
            }
            try (java.sql.ResultSet rows = statement.executeQuery("SELECT password FROM t_sys_user WHERE id=11")) {
                assertTrue(rows.next()); assertEquals("unchanged-hash", rows.getString(1));
            }
            try (java.sql.ResultSet rows = statement.executeQuery("SELECT status FROM t_migration_shard_ckpt WHERE task_id=13")) {
                assertTrue(rows.next()); assertEquals(3, rows.getInt(1));
            }
        }
    }

    @Test
    void validationCannotBypassTheDefaultDisabledLegacyPreflight() throws Exception {
        JdbcDataSource ds = database();
        script(ds);
        assertThrows(IllegalStateException.class, manager(ds, false)::validateAndRecord);
        try (Connection connection = ds.getConnection()) {
            assertFalse(ManagementSchemaManager.tableExists(connection, "t_management_schema_version"));
        }
    }

    @Test
    void metadataFailureIsNotAMissingColumn() throws Exception {
        Connection connection = mock(Connection.class);
        when(connection.getMetaData()).thenThrow(new SQLException("metadata denied"));
        assertThrows(SQLException.class, () -> ManagementSchemaManager.columnExists(connection, "t_migration_task", "id"));
    }

    @Test
    void incompleteSchemaNeverAdvancesVersion() throws Exception {
        JdbcDataSource ds = database();
        ManagementSchemaManager manager = manager(ds, true);
        manager.prepareSqlInitialization();
        assertThrows(IllegalStateException.class, manager::validateAndRecord);
        try (Connection connection = ds.getConnection()) {
            assertFalse(ManagementSchemaManager.tableExists(connection, "t_management_schema_version"));
        }
    }

    private static JdbcDataSource database() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:guard-schema-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        return ds;
    }
    private static void script(JdbcDataSource ds) {
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(ds);
    }
    private static ManagementSchemaManager manager(JdbcDataSource ds, boolean upgrade) {
        return new ManagementSchemaManager(ds, mock(RuntimeExecutionGate.class), upgrade);
    }
}

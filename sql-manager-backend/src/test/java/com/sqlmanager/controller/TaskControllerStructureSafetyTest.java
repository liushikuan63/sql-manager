package com.sqlmanager.controller;

import com.sqlmanager.engine.ddl.DDLGenerator;
import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.engine.migration.CommitOutcomeUnknownException;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TaskControllerStructureSafetyTest {

    private final TaskController controller = com.sqlmanager.config.TestExecutionGate.wire(new TaskController());

    @Test
    void skipsGeneratedStructureValidationForDataOnlyAndExistingTargets() {
        assertFalse(TaskController.shouldGenerateTargetStructure(2, 2, 2, false));
        assertFalse(TaskController.shouldGenerateTargetStructure(3, 3, 1, true));
        assertFalse(TaskController.shouldGenerateTargetStructure(3, 4, 1, true));
        assertFalse(TaskController.shouldGenerateTargetStructure(3, 1, 1, true));

        assertTrue(TaskController.shouldGenerateTargetStructure(3, 4, 1, false));
        assertTrue(TaskController.shouldGenerateTargetStructure(3, 1, 2, true));
        assertTrue(TaskController.shouldGenerateTargetStructure(1, 2, 1, true));
    }

    @Test
    void onlyDestructiveStrategiesRequireRelationshipProtection() {
        assertTrue(TaskController.usesDestructiveReplacement(2, 1));
        assertTrue(TaskController.usesDestructiveReplacement(1, 2));

        assertFalse(TaskController.usesDestructiveReplacement(1, 1));
        assertFalse(TaskController.usesDestructiveReplacement(3, 2));
        assertFalse(TaskController.usesDestructiveReplacement(4, 2));
    }

    @Test
    void noneTimingRemainsStrictForStructureOnlyMigration() {
        assertFalse(TaskController.shouldCreateIndexesBeforeData(true, true, "NONE", 1));
        assertTrue(TaskController.shouldCreateIndexesBeforeData(true, true, "AFTER_DATA", 1));
        assertTrue(TaskController.shouldCreateIndexesBeforeData(true, true, "BEFORE_DATA", 3));
    }

    @Test
    void secondaryIndexPlanningMatchesTheRuntimeFeatureSwitch() {
        assertFalse(TaskController.shouldPlanSecondaryIndexes(false, "BEFORE_DATA"));
        assertFalse(TaskController.shouldPlanSecondaryIndexes(true, "NONE"));
        assertTrue(TaskController.shouldPlanSecondaryIndexes(true, "BEFORE_DATA"));
        assertTrue(TaskController.shouldPlanSecondaryIndexes(true, "AFTER_DATA"));
    }

    @Test
    void escapesJdbcMetadataPatternsAndRequiresAnExactResultRow() throws Exception {
        Connection connection = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        ResultSet rows = mock(ResultSet.class);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getSearchStringEscape()).thenReturn("\\");
        when(metadata.getTables(isNull(), eq("sales"), eq("order\\_\\%"), any(String[].class)))
                .thenReturn(rows);
        when(rows.next()).thenReturn(true, true, false);
        when(rows.getString("TABLE_NAME")).thenReturn("orderAA", "order_%");
        when(rows.getString("TABLE_SCHEM")).thenReturn("sales");

        assertTrue(controller.targetTableExists(connection, "sales", "order_%", "SQLSERVER"));
        assertEquals("a\\_b\\%c\\\\d",
                TaskController.escapeMetadataPattern("a_b%c\\d", "\\"));
    }

    @Test
    void rejectsLegacyUppercasePgTableInsteadOfTreatingItAsCurrentFoldedTarget() throws Exception {
        Connection connection = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        ResultSet rows = mock(ResultSet.class);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getSearchStringEscape()).thenReturn("\\");
        when(metadata.getTables(isNull(), eq("public"), eq("users"), any(String[].class)))
                .thenReturn(rows);
        when(rows.next()).thenReturn(true, false);
        when(rows.getString("TABLE_NAME")).thenReturn("USERS");

        assertFalse(controller.targetTableExists(connection, "PUBLIC", "USERS", "POSTGRESQL"));
    }

    @Test
    void followsDriverQuotedIdentifierCaseStorageRules() throws Exception {
        Connection connection = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        ResultSet rows = mock(ResultSet.class);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.storesLowerCaseQuotedIdentifiers()).thenReturn(true);
        when(metadata.getSearchStringEscape()).thenReturn("\\");
        when(metadata.getTables(eq("sales"), isNull(), eq("orders"), any(String[].class)))
                .thenReturn(rows);
        when(rows.next()).thenReturn(true, false);
        when(rows.getString("TABLE_NAME")).thenReturn("orders");
        when(rows.getString("TABLE_CAT")).thenReturn("sales");

        assertTrue(controller.targetTableExists(connection, "SALES", "ORDERS", "MYSQL"));
    }

    @Test
    void resolvesBlankPostgresSchemaFromTheConnection() throws Exception {
        Connection connection = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        ResultSet rows = mock(ResultSet.class);
        when(connection.getMetaData()).thenReturn(metadata);
        when(connection.getSchema()).thenReturn("public");
        when(metadata.getSearchStringEscape()).thenReturn("\\");
        when(metadata.getTables(isNull(), eq("public"), eq("orders"), any(String[].class)))
                .thenReturn(rows);
        when(rows.next()).thenReturn(true, false);
        when(rows.getString("TABLE_NAME")).thenReturn("orders");
        when(rows.getString("TABLE_SCHEM")).thenReturn("public");

        assertTrue(controller.targetTableExists(connection, "", "orders", "POSTGRESQL"));
        verify(connection).getSchema();
    }

    @Test
    void resolvesBlankMySqlSchemaFromTheCurrentCatalog() throws Exception {
        Connection connection = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        ResultSet rows = mock(ResultSet.class);
        when(connection.getMetaData()).thenReturn(metadata);
        when(connection.getCatalog()).thenReturn("inventory");
        when(metadata.getSearchStringEscape()).thenReturn("\\");
        when(metadata.getTables(eq("inventory"), isNull(), eq("orders"), any(String[].class)))
                .thenReturn(rows);
        when(rows.next()).thenReturn(true, false);
        when(rows.getString("TABLE_NAME")).thenReturn("orders");
        when(rows.getString("TABLE_CAT")).thenReturn("inventory");

        assertTrue(controller.targetTableExists(connection, null, "orders", "MYSQL"));
        verify(connection).getCatalog();
    }

    @Test
    void propagatesMetadataFailuresInsteadOfTreatingThemAsMissingTables() throws Exception {
        Connection connection = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getSearchStringEscape()).thenReturn("\\");
        when(metadata.getTables(isNull(), eq("sales"), eq("orders"), any(String[].class)))
                .thenThrow(new SQLException("metadata unavailable"));

        SQLException failure = assertThrows(SQLException.class,
                () -> controller.targetTableExists(connection, "sales", "orders", "SQLSERVER"));

        assertEquals("metadata unavailable", failure.getMessage());
    }

    @Test
    void closesCurrentReconnectedHandlesAsWellAsInitialHandles() throws Exception {
        Connection initialSource = mock(Connection.class);
        Connection initialTarget = mock(Connection.class);
        Connection currentSource = mock(Connection.class);
        Connection currentTarget = mock(Connection.class);
        when(initialTarget.isClosed()).thenReturn(false);
        when(currentTarget.isClosed()).thenReturn(false);
        com.sqlmanager.engine.migration.MigrationContext context =
                com.sqlmanager.engine.migration.MigrationContext.builder()
                        .sourceConnection(currentSource)
                        .targetConnection(currentTarget)
                        .build();

        controller.closeTaskConnections(initialSource, initialTarget, context, 42L);

        verify(currentTarget).rollback();
        verify(initialTarget).rollback();
        verify(currentTarget).close();
        verify(initialTarget).close();
        verify(currentSource).close();
        verify(initialSource).close();
    }

    @Test
    void rollsBackFailedOrdinaryIndexAndCommitsRemainingIndexes() throws Exception {
        Connection connection = mock(Connection.class);
        DDLGenerator generator = mock(DDLGenerator.class);
        Statement firstStatement = mock(Statement.class);
        Statement secondStatement = mock(Statement.class);
        Savepoint firstSavepoint = mock(Savepoint.class);
        Savepoint secondSavepoint = mock(Savepoint.class);
        TableMeta table = TableMeta.builder().tableName("events").build();
        String failedSql = "CREATE INDEX idx_bad ON events (payload)";
        String successfulSql = "CREATE INDEX idx_ok ON events (created_at)";

        when(generator.getDbType()).thenReturn("POSTGRESQL");
        when(generator.generateCreateIndexes(table)).thenReturn(Arrays.asList(failedSql, successfulSql));
        when(connection.getAutoCommit()).thenReturn(false);
        when(connection.setSavepoint()).thenReturn(firstSavepoint, secondSavepoint);
        when(connection.createStatement()).thenReturn(firstStatement, secondStatement);
        when(firstStatement.execute(failedSql)).thenThrow(new SQLException("invalid index"));
        when(secondStatement.execute(successfulSql)).thenReturn(true);

        controller.executeIndexDdl(connection, generator, table);

        verify(connection).rollback(firstSavepoint);
        verify(connection, never()).rollback(secondSavepoint);
        verify(connection).releaseSavepoint(firstSavepoint);
        verify(connection).releaseSavepoint(secondSavepoint);
        verify(connection).commit();
    }

    @Test
    void failsTaskWhenUniqueIndexCannotBeCreated() throws Exception {
        Connection connection = mock(Connection.class);
        DDLGenerator generator = mock(DDLGenerator.class);
        Statement statement = mock(Statement.class);
        Savepoint savepoint = mock(Savepoint.class);
        TableMeta table = TableMeta.builder().tableName("events").build();
        String sql = "CREATE UNIQUE INDEX ux_events_code ON events (code)";

        when(generator.getDbType()).thenReturn("SQLSERVER");
        when(generator.generateCreateIndexes(table)).thenReturn(Collections.singletonList(sql));
        when(connection.getAutoCommit()).thenReturn(false);
        when(connection.setSavepoint()).thenReturn(savepoint);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.execute(sql)).thenThrow(new SQLException("duplicate key"));

        SQLException failure = assertThrows(SQLException.class,
                () -> controller.executeIndexDdl(connection, generator, table));

        assertEquals("duplicate key", failure.getMessage());
        verify(connection).rollback(savepoint);
        verify(connection, never()).commit();
    }

    @Test
    void nonTransactionalMySqlIndexesDoNotIssueAnExtraCommit() throws Exception {
        Connection connection = mock(Connection.class);
        DDLGenerator generator = mock(DDLGenerator.class);
        Statement statement = mock(Statement.class);
        TableMeta table = TableMeta.builder().tableName("events").build();
        String sql = "CREATE INDEX idx_events_created_at ON events (created_at)";

        when(generator.getDbType()).thenReturn("MYSQL");
        when(generator.generateCreateIndexes(table)).thenReturn(Collections.singletonList(sql));
        when(connection.getAutoCommit()).thenReturn(false);
        when(connection.createStatement()).thenReturn(statement);

        controller.executeIndexDdl(connection, generator, table);

        verify(statement).execute(sql);
        verify(connection, never()).setSavepoint();
        verify(connection, never()).commit();
    }

    @Test
    void nonTransactionalIndexConnectionLossIsNotDowngradedToAWarning() throws Exception {
        Connection connection = mock(Connection.class);
        DDLGenerator generator = mock(DDLGenerator.class);
        Statement statement = mock(Statement.class);
        TableMeta table = TableMeta.builder().tableName("events").build();
        String sql = "CREATE INDEX idx_events_created_at ON events (created_at)";
        SQLException connectionLoss = new SQLException("Communications link failure", "08006");

        when(generator.getDbType()).thenReturn("MYSQL");
        when(generator.generateCreateIndexes(table)).thenReturn(Collections.singletonList(sql));
        when(connection.getAutoCommit()).thenReturn(false);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.execute(sql)).thenThrow(connectionLoss);

        CommitOutcomeUnknownException failure = assertThrows(CommitOutcomeUnknownException.class,
                () -> controller.executeIndexDdl(connection, generator, table));

        assertEquals(connectionLoss, failure.getCause());
        verify(connection, never()).commit();
        verify(connection, never()).rollback();
    }

    @Test
    void nonTransactionalStructureDdlConnectionLossIsOutcomeUnknown() throws Exception {
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        SQLException timeout = new java.sql.SQLTimeoutException("DDL timed out", "HYT00");
        when(connection.createStatement()).thenReturn(statement);
        when(statement.execute("CREATE TABLE events(id BIGINT)"))
                .thenThrow(timeout);

        CommitOutcomeUnknownException failure = assertThrows(CommitOutcomeUnknownException.class,
                () -> controller.executeDdlScript(connection, "CREATE TABLE events(id BIGINT)"));

        assertEquals(timeout, failure.getCause());
        verify(connection, never()).commit();
        verify(connection, never()).rollback();
    }

    @Test
    void emptyDdlDoesNotExecuteAStatement() throws Exception {
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        when(connection.createStatement()).thenReturn(statement);

        assertFalse(controller.executeDdlScript(connection, " ; ; "));

        verify(statement, never()).execute(any(String.class));
    }
}

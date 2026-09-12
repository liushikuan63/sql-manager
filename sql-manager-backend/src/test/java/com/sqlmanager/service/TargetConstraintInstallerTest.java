package com.sqlmanager.service;

import com.sqlmanager.entity.MigrationTask;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TargetConstraintInstallerTest {

    private static final short NO_ACTION = (short) DatabaseMetaData.importedKeyNoAction;
    private static final short CASCADE = (short) DatabaseMetaData.importedKeyCascade;
    private static final short RESTRICT = (short) DatabaseMetaData.importedKeyRestrict;
    private static final short SET_NULL = (short) DatabaseMetaData.importedKeySetNull;
    private static final short SET_DEFAULT = (short) DatabaseMetaData.importedKeySetDefault;
    private static final short NOT_DEFERRABLE = (short) DatabaseMetaData.importedKeyNotDeferrable;
    private static final short INITIALLY_DEFERRED =
            (short) DatabaseMetaData.importedKeyInitiallyDeferred;

    @Test
    void mySqlRendersBacktickedForeignKeyWithDeleteCascade() throws Exception {
        String sql = TargetConstraintInstaller.buildAddForeignKey("MYSQL", "child_parent_fk",
                "app", "child", Collections.singletonList("parent_id"),
                "app", "parent", Collections.singletonList("id"),
                NO_ACTION, CASCADE, NOT_DEFERRABLE);

        assertEquals("ALTER TABLE `app`.`child` ADD CONSTRAINT `child_parent_fk` "
                + "FOREIGN KEY (`parent_id`) REFERENCES `app`.`parent` (`id`) "
                + "ON UPDATE NO ACTION ON DELETE CASCADE", sql);
    }

    @Test
    void postgreSqlFoldsUppercaseIdentifiersAndKeepsDeferrability() throws Exception {
        String sql = TargetConstraintInstaller.buildAddForeignKey("POSTGRESQL", "child_parent_fk",
                "PUBLIC", "CHILD", Arrays.asList("PARENT_ID", "TENANT_ID"),
                "PUBLIC", "PARENT", Arrays.asList("ID", "TENANT_ID"),
                CASCADE, SET_NULL, INITIALLY_DEFERRED);

        assertEquals("ALTER TABLE \"public\".\"child\" ADD CONSTRAINT \"child_parent_fk\" "
                + "FOREIGN KEY (\"parent_id\", \"tenant_id\") "
                + "REFERENCES \"public\".\"parent\" (\"id\", \"tenant_id\") "
                + "ON UPDATE CASCADE ON DELETE SET NULL DEFERRABLE INITIALLY DEFERRED", sql);
    }

    @Test
    void sqlServerMapsRestrictToNoActionAndUsesBrackets() throws Exception {
        String sql = TargetConstraintInstaller.buildAddForeignKey("SQLSERVER", "child_parent_fk",
                "dbo", "child", Collections.singletonList("parent_id"),
                "dbo", "parent", Collections.singletonList("id"),
                RESTRICT, RESTRICT, NOT_DEFERRABLE);

        assertEquals("ALTER TABLE [dbo].[child] ADD CONSTRAINT [child_parent_fk] "
                + "FOREIGN KEY ([parent_id]) REFERENCES [dbo].[parent] ([id]) "
                + "ON UPDATE NO ACTION ON DELETE NO ACTION", sql);
    }

    @Test
    void oracleOmitsNoActionClausesAndKeepsDeleteCascade() throws Exception {
        String sql = TargetConstraintInstaller.buildAddForeignKey("ORACLE", "child_parent_fk",
                "APP", "CHILD", Collections.singletonList("PARENT_ID"),
                "APP", "PARENT", Collections.singletonList("ID"),
                NO_ACTION, CASCADE, NOT_DEFERRABLE);

        assertEquals("ALTER TABLE \"APP\".\"CHILD\" ADD CONSTRAINT \"child_parent_fk\" "
                + "FOREIGN KEY (\"PARENT_ID\") REFERENCES \"APP\".\"PARENT\" (\"ID\") "
                + "ON DELETE CASCADE", sql);
    }

    @Test
    void oracleRejectsOnUpdateCascadeBecauseSemanticsCannotBePreserved() {
        SQLException failure = assertThrows(SQLException.class, () ->
                TargetConstraintInstaller.buildAddForeignKey("ORACLE", "child_parent_fk",
                        "APP", "CHILD", Collections.singletonList("PARENT_ID"),
                        "APP", "PARENT", Collections.singletonList("ID"),
                        CASCADE, NO_ACTION, NOT_DEFERRABLE));

        assertTrue(failure.getMessage().contains("ON UPDATE CASCADE"), failure.getMessage());
    }

    @Test
    void mySqlRejectsSetDefaultBecauseInnoDbCannotPreserveIt() {
        SQLException failure = assertThrows(SQLException.class, () ->
                TargetConstraintInstaller.buildAddForeignKey("MYSQL", "child_parent_fk",
                        "app", "child", Collections.singletonList("parent_id"),
                        "app", "parent", Collections.singletonList("id"),
                        NO_ACTION, SET_DEFAULT, NOT_DEFERRABLE));

        assertTrue(failure.getMessage().contains("SET DEFAULT"), failure.getMessage());
    }

    @Test
    void mySqlRejectsDeferrableConstraint() {
        SQLException failure = assertThrows(SQLException.class, () ->
                TargetConstraintInstaller.buildAddForeignKey("MYSQL", "child_parent_fk",
                        "app", "child", Collections.singletonList("parent_id"),
                        "app", "parent", Collections.singletonList("id"),
                        NO_ACTION, NO_ACTION, INITIALLY_DEFERRED));

        assertTrue(failure.getMessage().contains("可延迟"), failure.getMessage());
    }

    @Test
    void damengRejectsDeferrableConstraintInsteadOfSilentlyRelaxingIt() {
        SQLException failure = assertThrows(SQLException.class, () ->
                TargetConstraintInstaller.buildAddForeignKey("DAMENG", "child_parent_fk",
                        "APP", "CHILD", Collections.singletonList("PARENT_ID"),
                        "APP", "PARENT", Collections.singletonList("ID"),
                        NO_ACTION, NO_ACTION, INITIALLY_DEFERRED));

        assertTrue(failure.getMessage().contains("DAMENG"), failure.getMessage());
    }

    @Test
    void rejectsMismatchedColumnCounts() {
        SQLException failure = assertThrows(SQLException.class, () ->
                TargetConstraintInstaller.buildAddForeignKey("MYSQL", "child_parent_fk",
                        "app", "child", Arrays.asList("parent_id", "tenant_id"),
                        "app", "parent", Collections.singletonList("id"),
                        NO_ACTION, NO_ACTION, NOT_DEFERRABLE));

        assertTrue(failure.getMessage().contains("数量不一致"), failure.getMessage());
    }

    @Test
    void skipsInstallationWhenDestinationAlreadyHasEquivalentConstraint() throws Exception {
        ProjectDependencyPlanner.ForeignKeyRelation relation = sourceRelation();
        MigrationTask parent = task(1L, "orders", "orders");
        MigrationTask child = task(2L, "order_items", "order_items");

        Connection destination = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(destination.getCatalog()).thenReturn("app");
        when(destination.getMetaData()).thenReturn(metadata);
        ResultSet existingRows = targetRows();
        when(metadata.getImportedKeys(eq("app"), eq("public"), eq("order_items")))
                .thenReturn(existingRows);

        TargetConstraintInstaller.InstallResult result = new TargetConstraintInstaller()
                .install(destination, "POSTGRESQL", Collections.singletonList(relation),
                        Arrays.asList(parent, child));

        assertEquals(0, result.getCreatedCount());
        assertEquals(1, result.getAlreadyPresent().size());
        verify(destination, never()).createStatement();
    }

    @Test
    void installsMissingForeignKeyWithGeneratedNameAndExecutesAlterTable() throws Exception {
        ProjectDependencyPlanner.ForeignKeyRelation relation = sourceRelation();
        MigrationTask parent = task(1L, "orders", "orders");
        MigrationTask child = task(2L, "order_items", "order_items");

        Connection destination = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        Statement statement = mock(Statement.class);
        when(destination.getCatalog()).thenReturn("app");
        when(destination.getMetaData()).thenReturn(metadata);
        when(destination.createStatement()).thenReturn(statement);
        ResultSet missingRows = emptyRows();
        when(metadata.getImportedKeys(eq("app"), eq("public"), eq("order_items")))
                .thenReturn(missingRows);

        TargetConstraintInstaller.InstallResult result = new TargetConstraintInstaller()
                .install(destination, "POSTGRESQL", Collections.singletonList(relation),
                        Arrays.asList(parent, child));

        assertEquals(1, result.getCreatedCount());
        String sql = result.getCreatedStatements().get(0);
        assertTrue(sql.startsWith("ALTER TABLE \"public\".\"order_items\" ADD CONSTRAINT "),
                sql);
        assertTrue(sql.contains("FOREIGN KEY (\"order_id\") "
                + "REFERENCES \"public\".\"orders\" (\"id\")"), sql);
        assertTrue(sql.contains("_fk_"), sql);
        verify(statement).execute(anyString());
    }

    private ProjectDependencyPlanner.ForeignKeyRelation sourceRelation() throws Exception {
        MigrationTask parent = task(1L, "orders", null);
        MigrationTask child = task(2L, "order_items", null);
        Connection connection = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(connection.getSchema()).thenReturn("public");
        when(connection.getCatalog()).thenReturn("app");
        when(connection.getMetaData()).thenReturn(metadata);
        ResultSet ordersImported = emptyRows();
        ResultSet itemsImported = sourceRows();
        ResultSet ordersExported = emptyRows();
        ResultSet itemsExported = emptyRows();
        when(metadata.getImportedKeys(eq("app"), eq("public"), eq("orders")))
                .thenReturn(ordersImported);
        when(metadata.getImportedKeys(eq("app"), eq("public"), eq("order_items")))
                .thenReturn(itemsImported);
        when(metadata.getExportedKeys(eq("app"), eq("public"), eq("orders")))
                .thenReturn(ordersExported);
        when(metadata.getExportedKeys(eq("app"), eq("public"), eq("order_items")))
                .thenReturn(itemsExported);

        ProjectDependencyPlanner.DependencyPlan plan = new ProjectDependencyPlanner()
                .inspect(connection, "POSTGRESQL", Arrays.asList(parent, child),
                        new HashSet<>(Arrays.asList(1L, 2L)));
        assertEquals(1, plan.getForeignKeyRelations().size());
        return plan.getForeignKeyRelations().get(0);
    }

    private MigrationTask task(Long id, String table, String destTable) {
        MigrationTask task = new MigrationTask();
        task.setId(id);
        task.setProjectId(10L);
        task.setSrcSchema("public");
        task.setSrcTable(table);
        if (destTable != null) {
            task.setDestSchema("public");
            task.setDestTable(destTable);
        }
        task.setStatus(1);
        task.setTotalRows(1L);
        return task;
    }

    private ResultSet emptyRows() throws Exception {
        ResultSet rows = mock(ResultSet.class);
        when(rows.next()).thenReturn(false);
        return rows;
    }

    /** Source side: order_items.order_id references orders.id. */
    private ResultSet sourceRows() throws Exception {
        ResultSet rows = mock(ResultSet.class);
        when(rows.next()).thenReturn(true, false);
        when(rows.getString("PKTABLE_NAME")).thenReturn("orders");
        when(rows.getString("PKTABLE_SCHEM")).thenReturn("public");
        when(rows.getString("PKTABLE_CAT")).thenReturn("app");
        when(rows.getString("FKTABLE_SCHEM")).thenReturn("public");
        when(rows.getString("FKTABLE_CAT")).thenReturn("app");
        when(rows.getString("FKTABLE_NAME")).thenReturn("order_items");
        when(rows.getString("FK_NAME")).thenReturn("fk_order_items_orders");
        when(rows.getString("FKCOLUMN_NAME")).thenReturn("order_id");
        when(rows.getString("PKCOLUMN_NAME")).thenReturn("id");
        when(rows.getShort("KEY_SEQ")).thenReturn((short) 1);
        when(rows.getShort("UPDATE_RULE")).thenReturn(NO_ACTION);
        when(rows.getShort("DELETE_RULE")).thenReturn(RESTRICT);
        when(rows.getShort("DEFERRABILITY")).thenReturn(NOT_DEFERRABLE);
        return rows;
    }

    /** Destination side: the same relationship already exists. */
    private ResultSet targetRows() throws Exception {
        ResultSet rows = mock(ResultSet.class);
        when(rows.next()).thenReturn(true, false);
        when(rows.getString("FK_NAME")).thenReturn("order_items_order_id_fkey");
        when(rows.getString("PKTABLE_SCHEM")).thenReturn("public");
        when(rows.getString("PKTABLE_NAME")).thenReturn("orders");
        when(rows.getString("FKTABLE_SCHEM")).thenReturn("public");
        when(rows.getString("FKTABLE_NAME")).thenReturn("order_items");
        when(rows.getString("FKCOLUMN_NAME")).thenReturn("order_id");
        when(rows.getString("PKCOLUMN_NAME")).thenReturn("id");
        when(rows.getShort("KEY_SEQ")).thenReturn((short) 1);
        when(rows.getShort("UPDATE_RULE")).thenReturn(NO_ACTION);
        when(rows.getShort("DELETE_RULE")).thenReturn(RESTRICT);
        when(rows.getShort("DEFERRABILITY")).thenReturn(NOT_DEFERRABLE);
        return rows;
    }
}

package com.sqlmanager.service;

import com.sqlmanager.entity.MigrationTask;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ProjectDependencyPlannerEdgeCaseTest {

    private final ProjectDependencyPlanner planner = new ProjectDependencyPlanner();

    @Test
    void nullImportedKeysResultFailsClosedWithMetadataError() throws Exception {
        MigrationTask child = task(2L, "public", "order_items", 1);
        Connection connection = sourceConnection("public");
        DatabaseMetaData metadata = connection.getMetaData();
        when(metadata.getImportedKeys(eq("app"), eq("public"), eq("order_items")))
                .thenReturn(null);

        assertThrows(SQLException.class, () -> planner.inspect(connection, "POSTGRESQL",
                Collections.singletonList(child), ids(2L)));
    }

    @Test
    void sameNamedParentUsesTheNamespaceReportedByTheForeignKey() throws Exception {
        MigrationTask salesCustomer = task(1L, "sales", "customer", 1);
        MigrationTask archiveCustomer = task(2L, "archive", "customer", 1);
        MigrationTask child = task(3L, "sales", "orders", 1);
        Connection connection = sourceConnection("sales");
        DatabaseMetaData metadata = connection.getMetaData();
        ResultSet archiveCustomerKey = importedKeyRows("archive", "customer", 1);
        when(metadata.getImportedKeys(eq("app"), eq("sales"), eq("orders")))
                .thenReturn(archiveCustomerKey);

        ProjectDependencyPlanner.DependencyPlan plan = planner.inspect(connection, "POSTGRESQL",
                Arrays.asList(salesCustomer, archiveCustomer, child), ids(3L));

        assertEquals(Collections.singleton(2L), plan.getPrerequisites(3L));
        assertEquals(Collections.singleton(2L), plan.getBlockedUnselectedParentTaskIds());
        assertTrue(plan.getExternalParentTables().isEmpty());
    }

    @Test
    void compositeForeignKeyRowsProduceOneDependencyAndOnePhysicalRelation() throws Exception {
        MigrationTask parent = task(1L, "public", "orders", 1);
        MigrationTask child = task(2L, "public", "order_items", 1);
        Connection connection = sourceConnection("public");
        DatabaseMetaData metadata = connection.getMetaData();
        ResultSet parentKeys = emptyRows();
        ResultSet compositeKeyRows = importedKeyRows("public", "orders", 2);
        when(metadata.getImportedKeys(eq("app"), eq("public"), eq("orders")))
                .thenReturn(parentKeys);
        when(metadata.getImportedKeys(eq("app"), eq("public"), eq("order_items")))
                .thenReturn(compositeKeyRows);

        ProjectDependencyPlanner.DependencyPlan plan = planner.inspect(connection, "POSTGRESQL",
                Arrays.asList(parent, child), ids(1L, 2L));

        assertEquals(Collections.singleton(1L), plan.getPrerequisites(2L));
        assertEquals(1, plan.getPhysicalRelationCount());
        assertEquals(Arrays.asList(1L, 2L), Arrays.asList(
                plan.getOrderedTasks().get(0).getId(), plan.getOrderedTasks().get(1).getId()));
    }

    @Test
    void importedKeyMetadataFailurePropagatesToTheCaller() throws Exception {
        MigrationTask child = task(2L, "public", "order_items", 1);
        Connection connection = sourceConnection("public");
        DatabaseMetaData metadata = connection.getMetaData();
        SQLException metadataFailure = new SQLException("imported-key metadata unavailable");
        when(metadata.getImportedKeys(eq("app"), eq("public"), eq("order_items")))
                .thenThrow(metadataFailure);

        SQLException thrown = assertThrows(SQLException.class,
                () -> planner.inspect(connection, "POSTGRESQL",
                        Collections.singletonList(child), ids(2L)));

        assertEquals(metadataFailure, thrown);
    }

    @Test
    void quotedCaseSensitiveTablesAreNotConflated() throws Exception {
        MigrationTask quotedParent = task(1L, "public", "Foo", 1);
        MigrationTask lowerParent = task(2L, "public", "foo", 1);
        MigrationTask child = task(3L, "public", "child", 1);
        Connection connection = sourceConnection("public");
        DatabaseMetaData metadata = connection.getMetaData();
        ResultSet quotedParentKey = importedKeyRows("public", "Foo", 1);
        when(metadata.getImportedKeys(eq("app"), eq("public"), eq("child")))
                .thenReturn(quotedParentKey);

        ProjectDependencyPlanner.DependencyPlan plan = planner.inspect(connection, "POSTGRESQL",
                Arrays.asList(quotedParent, lowerParent, child), ids(3L));

        assertEquals(Collections.singleton(1L), plan.getPrerequisites(3L));
        assertTrue(plan.getExternalParentTables().isEmpty());
    }

    @Test
    void partialOrStructureOnlyParentIsReportedUnsafe() throws Exception {
        MigrationTask structureOnly = task(1L, "public", "orders", 3);
        structureOnly.setMigrateMode(1);
        MigrationTask filtered = task(2L, "public", "customers", 3);
        filtered.setWhereCondition("active = 1");
        MigrationTask child = task(3L, "public", "order_items", 1);
        Connection connection = sourceConnection("public");
        DatabaseMetaData metadata = connection.getMetaData();
        ResultSet rows = mock(ResultSet.class);
        when(rows.next()).thenReturn(true, true, false);
        when(rows.getString("PKTABLE_NAME")).thenReturn("orders", "customers");
        when(rows.getString("PKTABLE_SCHEM")).thenReturn("public");
        when(rows.getString("PKTABLE_CAT")).thenReturn("public");
        when(rows.getString("FK_NAME")).thenReturn("fk_orders", "fk_customers");
        when(rows.getString("FKCOLUMN_NAME")).thenReturn("order_id", "customer_id");
        when(rows.getString("PKCOLUMN_NAME")).thenReturn("id");
        when(rows.getShort("KEY_SEQ")).thenReturn((short) 1);
        when(metadata.getImportedKeys(eq("app"), eq("public"), eq("order_items")))
                .thenReturn(rows);

        ProjectDependencyPlanner.DependencyPlan plan = planner.inspect(connection, "POSTGRESQL",
                Arrays.asList(structureOnly, filtered, child), ids(3L));

        assertEquals(new HashSet<>(Arrays.asList(1L, 2L)), plan.getPartialParentTaskIds());
    }

    @Test
    void timeFieldWithoutBoundsStillCoversTheFullParentTable() throws Exception {
        MigrationTask parent = task(1L, "public", "orders", 3);
        parent.setTimeField("created_at");
        MigrationTask child = task(2L, "public", "order_items", 1);
        Connection connection = sourceConnection("public");
        DatabaseMetaData metadata = connection.getMetaData();
        ResultSet parentRows = importedKeyRows("public", "orders", 1);
        when(metadata.getImportedKeys(eq("app"), eq("public"), eq("order_items")))
                .thenReturn(parentRows);

        ProjectDependencyPlanner.DependencyPlan plan = planner.inspect(connection, "POSTGRESQL",
                Arrays.asList(parent, child), ids(2L));

        assertTrue(plan.getPartialParentTaskIds().isEmpty());
    }

    @Test
    void eitherTimeBoundaryMakesTheParentPartial() throws Exception {
        MigrationTask startBounded = task(1L, "public", "orders", 3);
        startBounded.setTimeField("created_at");
        startBounded.setTimeStart("2024-01-01 00:00:00");
        MigrationTask endBounded = task(2L, "public", "customers", 3);
        endBounded.setTimeField("created_at");
        endBounded.setTimeEnd("2024-12-31 23:59:59");
        MigrationTask child = task(3L, "public", "order_items", 1);
        Connection connection = sourceConnection("public");
        DatabaseMetaData metadata = connection.getMetaData();
        ResultSet rows = mock(ResultSet.class);
        when(rows.next()).thenReturn(true, true, false);
        when(rows.getString("PKTABLE_NAME")).thenReturn("orders", "customers");
        when(rows.getString("PKTABLE_SCHEM")).thenReturn("public");
        when(rows.getString("PKTABLE_CAT")).thenReturn("public");
        when(rows.getString("FK_NAME")).thenReturn("fk_orders", "fk_customers");
        when(rows.getString("FKCOLUMN_NAME")).thenReturn("order_id", "customer_id");
        when(rows.getString("PKCOLUMN_NAME")).thenReturn("id");
        when(rows.getShort("KEY_SEQ")).thenReturn((short) 1);
        when(metadata.getImportedKeys(eq("app"), eq("public"), eq("order_items")))
                .thenReturn(rows);

        ProjectDependencyPlanner.DependencyPlan plan = planner.inspect(connection, "POSTGRESQL",
                Arrays.asList(startBounded, endBounded, child), ids(3L));

        assertEquals(new HashSet<>(Arrays.asList(1L, 2L)), plan.getPartialParentTaskIds());
    }

    @Test
    void structureOnlyChildDoesNotRequireADataDependencyBarrier() throws Exception {
        MigrationTask parent = task(1L, "public", "orders", 1);
        parent.setMigrateMode(1);
        MigrationTask child = task(2L, "public", "order_items", 1);
        child.setMigrateMode(1);
        Connection connection = sourceConnection("public");

        ProjectDependencyPlanner.DependencyPlan plan = planner.inspect(connection, "POSTGRESQL",
                Arrays.asList(parent, child), ids(1L, 2L));

        assertEquals(Arrays.asList(1L, 2L), Arrays.asList(
                plan.getOrderedTasks().get(0).getId(), plan.getOrderedTasks().get(1).getId()));
        assertTrue(plan.getPrerequisites(2L).isEmpty());
        assertTrue(plan.getPartialParentTaskIds().isEmpty());
    }

    @Test
    void structureOnlyChildIsMarkedWhenItHasImportedKeys() throws Exception {
        MigrationTask parent = task(11L, "public", "orders", 1);
        parent.setMigrateMode(1);
        MigrationTask child = task(12L, "public", "order_items", 1);
        child.setMigrateMode(1);
        Connection connection = sourceConnection("public");
        DatabaseMetaData metadata = connection.getMetaData();
        ResultSet imported = importedKeyRows("public", "orders", 1);
        when(metadata.getImportedKeys(eq("app"), eq("public"), eq("order_items")))
                .thenReturn(imported);

        ProjectDependencyPlanner.DependencyPlan plan = planner.inspect(connection, "POSTGRESQL",
                Arrays.asList(parent, child), ids(11L, 12L));

        assertEquals(Collections.singleton(12L), plan.getStructureRelatedTaskIds());
        assertTrue(plan.getPrerequisites(12L).isEmpty());
        assertTrue(plan.getForeignKeyRelations().isEmpty());
        assertEquals(1, plan.getPhysicalRelationCount());
    }

    @Test
    void selectedStructureParentIsMarkedWhenExportedKeysReferenceIt() throws Exception {
        MigrationTask parent = task(21L, "public", "orders", 1);
        parent.setMigrateMode(1);
        MigrationTask child = task(22L, "public", "order_items", 1);
        Connection connection = sourceConnection("public");
        DatabaseMetaData metadata = connection.getMetaData();
        ResultSet exported = mock(ResultSet.class);
        when(exported.next()).thenReturn(true, false);
        when(exported.getString("PKTABLE_NAME")).thenReturn("orders");
        when(exported.getString("PKTABLE_SCHEM")).thenReturn("public");
        when(exported.getString("FKTABLE_NAME")).thenReturn("order_items");
        when(exported.getString("FKTABLE_SCHEM")).thenReturn("public");
        when(exported.getString("FK_NAME")).thenReturn("fk_items_orders");
        when(metadata.getExportedKeys(eq("app"), eq("public"), eq("orders")))
                .thenReturn(exported);

        ProjectDependencyPlanner.DependencyPlan plan = planner.inspect(connection, "POSTGRESQL",
                Arrays.asList(parent, child), ids(21L));

        assertEquals(Collections.singleton(21L), plan.getStructureRelatedTaskIds());
        assertEquals(1, plan.getPhysicalRelationCount());
        assertTrue(plan.getForeignKeyRelations().isEmpty());
    }

    @Test
    void compositeForeignKeyRelationPreservesKeySequenceOrder() throws Exception {
        MigrationTask parent = task(31L, "public", "orders", 1);
        parent.setMigrateMode(2);
        MigrationTask child = task(32L, "public", "order_items", 1);
        child.setMigrateMode(2);
        Connection connection = sourceConnection("public");
        DatabaseMetaData metadata = connection.getMetaData();
        ResultSet rows = mock(ResultSet.class);
        when(rows.next()).thenReturn(true, true, false);
        when(rows.getString("PKTABLE_NAME")).thenReturn("orders");
        when(rows.getString("PKTABLE_SCHEM")).thenReturn("public");
        when(rows.getString("FK_NAME")).thenReturn("fk_items_orders");
        when(rows.getString("FKCOLUMN_NAME")).thenReturn("tenant_id", "order_id");
        when(rows.getString("PKCOLUMN_NAME")).thenReturn("tenant_id", "id");
        when(rows.getShort("KEY_SEQ")).thenReturn((short) 2, (short) 1);
        when(rows.getShort("UPDATE_RULE")).thenReturn((short) DatabaseMetaData.importedKeyCascade);
        when(rows.getShort("DELETE_RULE")).thenReturn((short) DatabaseMetaData.importedKeyRestrict);
        when(rows.getShort("DEFERRABILITY"))
                .thenReturn((short) DatabaseMetaData.importedKeyInitiallyDeferred);
        when(metadata.getImportedKeys(eq("app"), eq("public"), eq("order_items")))
                .thenReturn(rows);

        ProjectDependencyPlanner.DependencyPlan plan = planner.inspect(connection, "POSTGRESQL",
                Arrays.asList(parent, child), ids(31L, 32L));

        assertEquals(1, plan.getForeignKeyRelations().size());
        ProjectDependencyPlanner.ForeignKeyRelation relation =
                plan.getForeignKeyRelations().get(0);
        assertEquals("fk_items_orders", relation.getForeignKeyName());
        assertEquals(32L, relation.getChildTaskId());
        assertEquals(31L, relation.getParentTaskId());
        assertEquals("public", relation.getChildSchema());
        assertEquals("order_items", relation.getChildTable());
        assertEquals("public", relation.getParentSchema());
        assertEquals("orders", relation.getParentTable());
        assertEquals(Arrays.asList("order_id", "tenant_id"), relation.getChildColumns());
        assertEquals(Arrays.asList("id", "tenant_id"), relation.getParentColumns());
        assertEquals(DatabaseMetaData.importedKeyCascade, relation.getUpdateRule());
        assertEquals(DatabaseMetaData.importedKeyRestrict, relation.getDeleteRule());
        assertEquals(DatabaseMetaData.importedKeyInitiallyDeferred, relation.getDeferrability());
    }

    @Test
    void inconsistentCompositeForeignKeyRulesFailClosed() throws Exception {
        MigrationTask parent = task(35L, "public", "orders", 1);
        MigrationTask child = task(36L, "public", "order_items", 1);
        child.setMigrateMode(2);
        Connection connection = sourceConnection("public");
        DatabaseMetaData metadata = connection.getMetaData();
        ResultSet rows = mock(ResultSet.class);
        when(rows.next()).thenReturn(true, true, false);
        when(rows.getString("PKTABLE_NAME")).thenReturn("orders");
        when(rows.getString("PKTABLE_SCHEM")).thenReturn("public");
        when(rows.getString("FK_NAME")).thenReturn("fk_items_orders");
        when(rows.getString("FKCOLUMN_NAME")).thenReturn("order_id", "tenant_id");
        when(rows.getString("PKCOLUMN_NAME")).thenReturn("id", "tenant_id");
        when(rows.getShort("KEY_SEQ")).thenReturn((short) 1, (short) 2);
        when(rows.getShort("UPDATE_RULE")).thenReturn(
                (short) DatabaseMetaData.importedKeyCascade,
                (short) DatabaseMetaData.importedKeyRestrict);
        when(rows.getShort("DELETE_RULE")).thenReturn((short) DatabaseMetaData.importedKeyRestrict);
        when(rows.getShort("DEFERRABILITY")).thenReturn((short) DatabaseMetaData.importedKeyNotDeferrable);
        when(metadata.getImportedKeys(eq("app"), eq("public"), eq("order_items")))
                .thenReturn(rows);

        SQLException failure = assertThrows(SQLException.class,
                () -> planner.inspect(connection, "POSTGRESQL",
                        Arrays.asList(parent, child), ids(35L, 36L)));

        assertTrue(failure.getMessage().contains("UPDATE_RULE"), failure.getMessage());
        assertTrue(failure.getMessage().contains("不一致"), failure.getMessage());
    }

    @Test
    void duplicateParentTasksFailClosedInsteadOfCreatingAmbiguousDependencies() throws Exception {
        MigrationTask firstParent = task(41L, "public", "orders", 1);
        MigrationTask secondParent = task(42L, "public", "orders", 1);
        MigrationTask child = task(43L, "public", "order_items", 1);
        child.setMigrateMode(2);
        Connection connection = sourceConnection("public");
        DatabaseMetaData metadata = connection.getMetaData();
        ResultSet imported = importedKeyRows("public", "orders", 1);
        when(metadata.getImportedKeys(eq("app"), eq("public"), eq("order_items")))
                .thenReturn(imported);

        SQLException failure = assertThrows(SQLException.class,
                () -> planner.inspect(connection, "POSTGRESQL",
                        Arrays.asList(firstParent, secondParent, child), ids(43L)));

        assertTrue(failure.getMessage().contains("public.orders"), failure.getMessage());
        assertTrue(failure.getMessage().contains("41"), failure.getMessage());
        assertTrue(failure.getMessage().contains("42"), failure.getMessage());
        assertTrue(failure.getMessage().contains("无法唯一确定"), failure.getMessage());
    }

    @Test
    void unnamedForeignKeyFailsClosedBeforeColumnsCanBeMisgrouped() throws Exception {
        MigrationTask parent = task(51L, "public", "orders", 1);
        MigrationTask child = task(52L, "public", "order_items", 1);
        child.setMigrateMode(2);
        Connection connection = sourceConnection("public");
        DatabaseMetaData metadata = connection.getMetaData();
        ResultSet rows = mock(ResultSet.class);
        when(rows.next()).thenReturn(true, false);
        when(rows.getString("PKTABLE_NAME")).thenReturn("orders");
        when(rows.getString("PKTABLE_SCHEM")).thenReturn("public");
        when(rows.getString("FK_NAME")).thenReturn(null);
        when(metadata.getImportedKeys(eq("app"), eq("public"), eq("order_items")))
                .thenReturn(rows);

        SQLException failure = assertThrows(SQLException.class,
                () -> planner.inspect(connection, "POSTGRESQL",
                        Arrays.asList(parent, child), ids(51L, 52L)));

        assertTrue(failure.getMessage().contains("FK_NAME"), failure.getMessage());
        assertTrue(failure.getMessage().contains("无法安全聚合"), failure.getMessage());
    }

    private Connection sourceConnection(String schema) throws Exception {
        Connection connection = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(connection.getSchema()).thenReturn(schema);
        when(connection.getCatalog()).thenReturn("app");
        when(connection.getMetaData()).thenReturn(metadata);
        ResultSet noImportedKeys = emptyRows();
        ResultSet noExportedKeys = emptyRows();
        when(metadata.getImportedKeys(any(), any(), any())).thenReturn(noImportedKeys);
        when(metadata.getExportedKeys(any(), any(), any())).thenReturn(noExportedKeys);
        return connection;
    }

    private ResultSet emptyRows() throws Exception {
        ResultSet rows = mock(ResultSet.class);
        when(rows.next()).thenReturn(false);
        return rows;
    }

    private ResultSet importedKeyRows(String parentSchema, String parentTable, int rowCount) throws Exception {
        ResultSet rows = mock(ResultSet.class);
        Boolean[] nextValues = new Boolean[rowCount + 1];
        Arrays.fill(nextValues, Boolean.TRUE);
        nextValues[rowCount] = Boolean.FALSE;
        when(rows.next()).thenReturn(nextValues[0], Arrays.copyOfRange(nextValues, 1, nextValues.length));
        when(rows.getString("PKTABLE_NAME")).thenReturn(parentTable);
        when(rows.getString("PKTABLE_SCHEM")).thenReturn(parentSchema);
        when(rows.getString("PKTABLE_CAT")).thenReturn(parentSchema);
        when(rows.getString("FK_NAME")).thenReturn("fk_test");
        when(rows.getString("FKCOLUMN_NAME")).thenReturn("parent_id");
        when(rows.getString("PKCOLUMN_NAME")).thenReturn("id");
        Short[] keySequences = new Short[rowCount];
        for (int index = 0; index < rowCount; index++) {
            keySequences[index] = (short) (index + 1);
        }
        when(rows.getShort("KEY_SEQ")).thenReturn(
                keySequences[0], Arrays.copyOfRange(keySequences, 1, keySequences.length));
        return rows;
    }

    private MigrationTask task(Long id, String schema, String table, int status) {
        MigrationTask task = new MigrationTask();
        task.setId(id);
        task.setProjectId(10L);
        task.setSrcSchema(schema);
        task.setSrcTable(table);
        task.setTotalRows(1L);
        task.setStatus(status);
        return task;
    }

    private HashSet<Long> ids(Long... values) {
        return new HashSet<>(Arrays.asList(values));
    }
}

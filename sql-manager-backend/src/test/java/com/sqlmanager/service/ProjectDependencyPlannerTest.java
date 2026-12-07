package com.sqlmanager.service;

import com.sqlmanager.entity.MigrationTask;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ProjectDependencyPlannerTest {

    private final ProjectDependencyPlanner planner = new ProjectDependencyPlanner();

    @Test
    void ordersParentsBeforeChildrenAndUsesRowCountForIndependentTables() throws Exception {
        MigrationTask parent = task(1L, "public", "orders", 1000L, 1);
        MigrationTask child = task(2L, "public", "order_items", 10L, 1);
        MigrationTask independent = task(3L, "public", "audit", 5L, 1);
        Connection connection = sourceConnection("public");
        DatabaseMetaData metadata = connection.getMetaData();
        ResultSet parentRows = emptyRows();
        ResultSet independentRows = emptyRows();
        ResultSet childRows = importedKeyRows("public", "orders");
        when(metadata.getImportedKeys(eq("app"), eq("public"), eq("orders")))
                .thenReturn(parentRows);
        when(metadata.getImportedKeys(eq("app"), eq("public"), eq("audit")))
                .thenReturn(independentRows);
        when(metadata.getImportedKeys(eq("app"), eq("public"), eq("order_items")))
                .thenReturn(childRows);

        ProjectDependencyPlanner.DependencyPlan plan = planner.inspect(connection, "POSTGRESQL",
                Arrays.asList(parent, child, independent), ids(1L, 2L, 3L));

        assertEquals(Arrays.asList(3L, 1L, 2L), taskIds(plan.getOrderedTasks()));
        assertEquals(Collections.singleton(1L), plan.getPrerequisites(2L));
        assertEquals(1, plan.getPhysicalRelationCount());
        assertTrue(plan.getCyclicComponents().isEmpty());
    }

    @Test
    void defersStructureCyclesAndSelfReferencesInsteadOfRejectingThem() throws Exception {
        MigrationTask account = task(1L, "public", "account", 1L, 1);
        MigrationTask profile = task(2L, "public", "profile", 1L, 1);
        MigrationTask category = task(3L, "public", "category", 1L, 1);
        Connection connection = sourceConnection("public");
        DatabaseMetaData metadata = connection.getMetaData();
        ResultSet accountRows = importedKeyRows("public", "profile");
        ResultSet profileRows = importedKeyRows("public", "account");
        ResultSet categoryRows = importedKeyRows("public", "category");
        when(metadata.getImportedKeys(eq("app"), eq("public"), eq("account")))
                .thenReturn(accountRows);
        when(metadata.getImportedKeys(eq("app"), eq("public"), eq("profile")))
                .thenReturn(profileRows);
        when(metadata.getImportedKeys(eq("app"), eq("public"), eq("category")))
                .thenReturn(categoryRows);

        ProjectDependencyPlanner.DependencyPlan plan = planner.inspect(connection, "POSTGRESQL",
                Arrays.asList(account, profile, category), ids(1L, 2L, 3L));

        // 结构迁移下环内成员都自建目标结构，外键延迟到组结束统一补建，
        // 因此不再作为阻塞循环，而是作为可延迟分量参与排序。
        assertTrue(plan.getCyclicComponents().isEmpty());
        assertEquals(2, plan.getDeferredCyclicComponents().size());
        assertEquals(Arrays.asList(1L, 2L),
                taskIds(plan.getDeferredCyclicComponents().get(0)));
        assertEquals(Collections.singletonList(3L),
                taskIds(plan.getDeferredCyclicComponents().get(1)));
        assertEquals(3, plan.getOrderedTasks().size());
        // 环内前置边必须被移除，否则完成屏障会自锁
        assertTrue(plan.getPrerequisites(1L).isEmpty());
        assertTrue(plan.getPrerequisites(2L).isEmpty());
        assertTrue(plan.getPrerequisites(3L).isEmpty());
    }

    @Test
    void rejectsCycleWhenAnyMemberMigratesDataWithoutStructure() throws Exception {
        MigrationTask account = task(1L, "public", "account", 1L, 1);
        account.setMigrateMode(2);
        MigrationTask profile = task(2L, "public", "profile", 1L, 1);
        Connection connection = sourceConnection("public");
        DatabaseMetaData metadata = connection.getMetaData();
        ResultSet accountRows = importedKeyRows("public", "profile");
        ResultSet profileRows = importedKeyRows("public", "account");
        when(metadata.getImportedKeys(eq("app"), eq("public"), eq("account")))
                .thenReturn(accountRows);
        when(metadata.getImportedKeys(eq("app"), eq("public"), eq("profile")))
                .thenReturn(profileRows);

        ProjectDependencyPlanner.DependencyPlan plan = planner.inspect(connection, "POSTGRESQL",
                Arrays.asList(account, profile), ids(1L, 2L));

        // 纯数据成员沿用既有目标外键、无法延迟，环必须继续失败关闭
        assertEquals(1, plan.getCyclicComponents().size());
        assertTrue(plan.getDeferredCyclicComponents().isEmpty());
        assertTrue(plan.getOrderedTasks().isEmpty());
        assertEquals(Arrays.asList(1L, 2L), taskIds(plan.getCyclicComponents().get(0)));
    }

    @Test
    void blocksAChildWhenItsProjectParentWasNotSelectedOrCompleted() throws Exception {
        MigrationTask parent = task(1L, "sales", "orders", 1L, 1);
        MigrationTask child = task(2L, "sales", "order_items", 1L, 1);
        Connection connection = sourceConnection("sales");
        DatabaseMetaData metadata = connection.getMetaData();
        ResultSet firstRows = importedKeyRows("sales", "orders");
        when(metadata.getImportedKeys(eq("app"), eq("sales"), eq("order_items")))
                .thenReturn(firstRows);

        ProjectDependencyPlanner.DependencyPlan blocked = planner.inspect(connection, "SQLSERVER",
                Arrays.asList(parent, child), ids(2L));
        assertEquals(Collections.singleton(1L), blocked.getBlockedUnselectedParentTaskIds());

        parent.setStatus(3);
        ResultSet secondRows = importedKeyRows("sales", "orders");
        when(metadata.getImportedKeys(eq("app"), eq("sales"), eq("order_items")))
                .thenReturn(secondRows);
        ProjectDependencyPlanner.DependencyPlan allowed = planner.inspect(connection, "SQLSERVER",
                Arrays.asList(parent, child), ids(2L));
        assertTrue(allowed.getBlockedUnselectedParentTaskIds().isEmpty());
    }

    @Test
    void usesMysqlCatalogAndRecordsParentsOutsideTheProject() throws Exception {
        MigrationTask child = task(2L, "", "orders", 1L, 1);
        Connection connection = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(connection.getCatalog()).thenReturn("shop");
        when(connection.getMetaData()).thenReturn(metadata);
        ResultSet noExportedKeys = emptyRows();
        when(metadata.getExportedKeys(eq("shop"), isNull(), eq("orders")))
                .thenReturn(noExportedKeys);
        ResultSet importedRows = importedKeyRows("shop", "tenants");
        when(metadata.getImportedKeys(eq("shop"), isNull(), eq("orders")))
                .thenReturn(importedRows);

        ProjectDependencyPlanner.DependencyPlan plan = planner.inspect(connection, "MYSQL",
                Collections.singletonList(child), ids(2L));

        assertEquals(Collections.singleton("shop.tenants"), plan.getExternalParentTables());
        assertFalse(plan.hasInternalDependencies());
        assertEquals(Collections.singletonList(2L), taskIds(plan.getOrderedTasks()));
    }

    @Test
    void invalidMigrationModeCannotBypassDependencyPlanning() throws Exception {
        MigrationTask task = task(9L, "public", "order_items", 1L, 1);
        task.setMigrateMode(4);

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> planner.inspect(sourceConnection("public"), "POSTGRESQL",
                        Collections.singletonList(task), ids(9L)));

        assertTrue(failure.getMessage().contains("任务 9"), failure.getMessage());
        assertTrue(failure.getMessage().contains("迁移模式必须为 1"), failure.getMessage());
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

    private ResultSet importedKeyRows(String parentNamespace, String parentTable) throws Exception {
        ResultSet rows = mock(ResultSet.class);
        when(rows.next()).thenReturn(true, false);
        when(rows.getString("PKTABLE_NAME")).thenReturn(parentTable);
        when(rows.getString("PKTABLE_SCHEM")).thenReturn(parentNamespace);
        when(rows.getString("PKTABLE_CAT")).thenReturn(parentNamespace);
        when(rows.getString("FK_NAME")).thenReturn("fk_test");
        when(rows.getString("FKCOLUMN_NAME")).thenReturn("parent_id");
        when(rows.getString("PKCOLUMN_NAME")).thenReturn("id");
        when(rows.getShort("KEY_SEQ")).thenReturn((short) 1);
        return rows;
    }

    private MigrationTask task(Long id, String schema, String table, Long rows, int status) {
        MigrationTask task = new MigrationTask();
        task.setId(id);
        task.setProjectId(10L);
        task.setSrcSchema(schema);
        task.setSrcTable(table);
        task.setTotalRows(rows);
        task.setStatus(status);
        return task;
    }

    private HashSet<Long> ids(Long... values) {
        return new HashSet<>(Arrays.asList(values));
    }

    private List<Long> taskIds(List<MigrationTask> tasks) {
        java.util.ArrayList<Long> result = new java.util.ArrayList<>();
        for (MigrationTask task : tasks) {
            result.add(task.getId());
        }
        return result;
    }
}

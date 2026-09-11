package com.sqlmanager.service;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TargetForeignKeyInspectorTest {

    private final TargetForeignKeyInspector inspector = new TargetForeignKeyInspector();

    @Test
    void findsBothImportedAndExportedMysqlRelationsInExplicitCatalog() throws Exception {
        Connection connection = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(connection.getMetaData()).thenReturn(metadata);
        ResultSet imported = relation("fk_items_order", "shop", "orders", "shop", "items");
        ResultSet exported = relation("fk_audit_item", "shop", "items", "audit", "item_audit");
        when(metadata.getImportedKeys(eq("shop"), isNull(), eq("items"))).thenReturn(imported);
        when(metadata.getExportedKeys(eq("shop"), isNull(), eq("items"))).thenReturn(exported);

        Set<String> relations = inspector.findTableRelations(
                connection, "MYSQL", "shop", "items");

        assertEquals(2, relations.size());
        assertTrue(relations.stream().anyMatch(value -> value.contains("fk_items_order")));
        assertTrue(relations.stream().anyMatch(value -> value.contains("fk_audit_item")));
    }

    @Test
    void postgresChecksFoldedAndLegacyUppercaseTableVariants() throws Exception {
        Connection connection = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(connection.getCatalog()).thenReturn("app");
        when(connection.getMetaData()).thenReturn(metadata);
        // ResultSet 桩必须提前创建：在 thenReturn(...) 内部调用 mock() 会触发
        // Mockito UnfinishedStubbing，导致该用例在断言前失败
        ResultSet foldedImported = empty();
        ResultSet foldedExported = empty();
        ResultSet legacyImported = empty();
        ResultSet legacyExported = relation("legacy_fk", "public", "ORDERS", "public", "CHILD");
        when(metadata.getImportedKeys(eq("app"), eq("public"), eq("orders")))
                .thenReturn(foldedImported);
        when(metadata.getExportedKeys(eq("app"), eq("public"), eq("orders")))
                .thenReturn(foldedExported);
        when(metadata.getImportedKeys(eq("app"), eq("public"), eq("ORDERS")))
                .thenReturn(legacyImported);
        when(metadata.getExportedKeys(eq("app"), eq("public"), eq("ORDERS")))
                .thenReturn(legacyExported);

        Set<String> relations = inspector.findTableRelations(
                connection, "POSTGRESQL", "PUBLIC", "ORDERS");

        assertEquals(1, relations.size());
        assertTrue(relations.iterator().next().contains("legacy_fk"));
    }

    @Test
    void nullMetadataResultFailsClosed() throws Exception {
        Connection connection = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(connection.getCatalog()).thenReturn("app");
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getImportedKeys(eq("app"), eq("public"), eq("orders")))
                .thenReturn(null);

        SQLException failure = assertThrows(SQLException.class,
                () -> inspector.findTableRelations(connection, "POSTGRESQL", "public", "orders"));

        assertTrue(failure.getMessage().contains("未返回"));
    }

    private ResultSet empty() throws Exception {
        ResultSet rows = mock(ResultSet.class);
        when(rows.next()).thenReturn(false);
        return rows;
    }

    private ResultSet relation(String name, String parentSchema, String parentTable,
                               String childSchema, String childTable) throws Exception {
        ResultSet rows = mock(ResultSet.class);
        when(rows.next()).thenReturn(true, false);
        when(rows.getString("FK_NAME")).thenReturn(name);
        when(rows.getString("PKTABLE_SCHEM")).thenReturn(parentSchema);
        when(rows.getString("PKTABLE_NAME")).thenReturn(parentTable);
        when(rows.getString("FKTABLE_SCHEM")).thenReturn(childSchema);
        when(rows.getString("FKTABLE_NAME")).thenReturn(childTable);
        return rows;
    }
}

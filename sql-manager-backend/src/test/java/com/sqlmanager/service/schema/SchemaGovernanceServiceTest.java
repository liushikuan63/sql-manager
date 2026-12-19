package com.sqlmanager.service.schema;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SchemaGovernanceServiceTest {

    @Test
    void computesTableAndColumnDiffAndIncrementalDdl() {
        TableMeta srcUsers = TableMeta.builder()
                .tableName("users")
                .columns(Arrays.asList(
                        ColumnMeta.builder().columnName("id").originalTypeName("BIGINT").nullable(false).primaryKey(true).build(),
                        ColumnMeta.builder().columnName("email").originalTypeName("VARCHAR").charMaxLength(255).nullable(false).build(),
                        ColumnMeta.builder().columnName("phone").originalTypeName("VARCHAR").charMaxLength(32).nullable(true).build()
                ))
                .build();
        TableMeta srcOrders = TableMeta.builder()
                .tableName("orders")
                .columns(Collections.singletonList(
                        ColumnMeta.builder().columnName("id").originalTypeName("BIGINT").nullable(false).primaryKey(true).build()
                ))
                .build();

        TableMeta dstUsers = TableMeta.builder()
                .tableName("users")
                .columns(Arrays.asList(
                        ColumnMeta.builder().columnName("id").originalTypeName("BIGINT").nullable(false).primaryKey(true).build(),
                        ColumnMeta.builder().columnName("email").originalTypeName("VARCHAR").charMaxLength(128).nullable(true).build(),
                        ColumnMeta.builder().columnName("legacy_col").originalTypeName("INT").nullable(true).build()
                ))
                .build();
        TableMeta dstArchive = TableMeta.builder()
                .tableName("old_archive")
                .columns(Collections.emptyList())
                .build();

        SchemaGovernanceService service = new SchemaGovernanceService(null, null, null, null);
        Map<String, Object> diff = service.computeSchemaDiff(
                Arrays.asList(srcUsers, srcOrders),
                Arrays.asList(dstUsers, dstArchive),
                "POSTGRESQL",
                null);

        assertEquals(1, diff.get("addedTableCount"));
        assertEquals(1, diff.get("droppedTableCount"));
        assertEquals(1, diff.get("modifiedTableCount"));
        String combined = String.valueOf(diff.get("combinedDdl"));
        assertTrue(combined.contains("CREATE TABLE \"orders\""));
        assertTrue(combined.contains("ADD COLUMN \"phone\" VARCHAR(32)"));
        assertTrue(combined.contains("ALTER COLUMN \"email\" TYPE VARCHAR(255)"));
        assertTrue(combined.contains("-- REVIEW BEFORE EXECUTE: DROP TABLE \"old_archive\""));
    }

    @Test
    void rendersMarkdownDictionaryAndBuildsErGraph() {
        TableMeta users = TableMeta.builder()
                .tableName("users")
                .comment("User accounts")
                .columns(Collections.singletonList(
                        ColumnMeta.builder().columnName("id").originalTypeName("BIGINT").nullable(false).primaryKey(true).comment("PK").build()
                ))
                .build();
        TableMeta orders = TableMeta.builder()
                .tableName("orders")
                .columns(Arrays.asList(
                        ColumnMeta.builder().columnName("id").originalTypeName("BIGINT").nullable(false).primaryKey(true).build(),
                        ColumnMeta.builder().columnName("user_id").originalTypeName("BIGINT").nullable(false).build()
                ))
                .build();

        String md = SchemaGovernanceService.renderMarkdownDictionary("prod-pg", "public", Arrays.asList(users, orders));
        assertTrue(md.contains("# Data Dictionary: prod-pg (`public`)"));
        assertTrue(md.contains("## users"));
        assertTrue(md.contains("| `id` | BIGINT | NO | PK |"));

        Map<String, Object> er = SchemaGovernanceService.buildErGraph(
                Arrays.asList(users, orders),
                Collections.singletonList(new SchemaGovernanceService.ForeignKeyEdge(
                        "fk_orders_user", "orders", "user_id", "users", "id")));
        assertEquals(2, er.get("tableCount"));
        assertEquals(1, er.get("relationCount"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> edges = (List<Map<String, Object>>) er.get("edges");
        assertEquals("orders", edges.get(0).get("source"));
        assertEquals("users", edges.get(0).get("target"));
    }
}

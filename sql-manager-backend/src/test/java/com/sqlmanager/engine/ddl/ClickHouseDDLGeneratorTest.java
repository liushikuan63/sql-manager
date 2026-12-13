package com.sqlmanager.engine.ddl;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DBX-03: ClickHouse type names are case-sensitive, nullability is part of the type, and
 * MergeTree requires ENGINE + ORDER BY. Each clause was executed against ClickHouse 23.8.
 */
class ClickHouseDDLGeneratorTest {

    private final ClickHouseDDLGenerator generator = new ClickHouseDDLGenerator();

    @Test
    void declaredTypeKeepsClickHouseCasingAndNullableWrapper() {
        TableMeta table = TableMeta.builder()
                .schemaName("dbx")
                .tableName("t_ch")
                .columns(Arrays.asList(
                        column("id", "Int32", false, ""),
                        column("name", "String", true, ""),
                        column("amount", "Decimal(12, 2)", true, "")))
                .primaryKey(TableMeta.PrimaryKeyMeta.builder()
                        .constraintName("ORDER_BY")
                        .columnNames(Collections.singletonList("id"))
                        .build())
                .build();

        String ddl = generator.generateCreateTable(table);

        assertTrue(ddl.contains("`id` Int32"), ddl);
        assertTrue(ddl.contains("`name` Nullable(String)"), ddl);
        assertTrue(ddl.contains("`amount` Nullable(Decimal(12, 2))"), ddl);
        assertTrue(ddl.contains("ENGINE = MergeTree"), ddl);
        assertTrue(ddl.contains("ORDER BY (`id`)"), ddl);
        // Upper-cased ClickHouse types fail with "Unknown data type family".
        assertFalse(ddl.contains("INT32"), ddl);
        assertFalse(ddl.contains("STRING"), ddl);
    }

    @Test
    void nullabilityComesFromTheColumnFlagNotFromTheDeclaredType() {
        TableMeta table = TableMeta.builder()
                .schemaName("dbx")
                .tableName("t_flags")
                .columns(Arrays.asList(
                        column("a", "Int32", true, ""),
                        column("b", "Int32", false, "")))
                .build();

        String ddl = generator.generateCreateTable(table);

        assertTrue(ddl.contains("`a` Nullable(Int32)"), ddl);
        assertTrue(ddl.contains("`b` Int32"), ddl);
        assertFalse(ddl.contains("`b` Nullable"), ddl);
    }

    @Test
    void tableWithoutKeyUsesExplicitTupleInsteadOfPromotingAColumn() {
        TableMeta table = TableMeta.builder()
                .schemaName("dbx")
                .tableName("t_nokey")
                .columns(Collections.singletonList(column("a", "Int32", false, "")))
                .build();

        String ddl = generator.generateCreateTable(table);

        assertTrue(ddl.contains("ORDER BY (tuple())"), ddl);
        assertFalse(ddl.contains("ORDER BY (`a`)"), ddl);
    }

    @Test
    void tableCommentIsEmittedAndEscaped() {
        TableMeta table = TableMeta.builder()
                .schemaName("dbx")
                .tableName("t_comment")
                .comment("it's a probe")
                .columns(Collections.singletonList(column("a", "Int32", false, "")))
                .build();

        String ddl = generator.generateCreateTable(table);

        assertTrue(ddl.contains("COMMENT 'it\\'s a probe'"), ddl);
    }

    @Test
    void dataSkippingIndexesAreNotGeneratedAsStandaloneStatements() {
        TableMeta table = TableMeta.builder()
                .schemaName("dbx")
                .tableName("t_ix")
                .columns(Collections.singletonList(column("a", "Int32", false, "")))
                .indexes(Collections.singletonList(com.sqlmanager.engine.metadata.model.IndexMeta.builder()
                        .indexName("idx_a")
                        .columnNames(Collections.singletonList("a"))
                        .unique(false)
                        .build()))
                .build();

        assertTrue(generator.generateCreateIndexes(table).isEmpty());
    }

    @Test
    void handleConflictReusesTheSameBodyForSkipAndOverwrite() {
        TableMeta table = TableMeta.builder()
                .schemaName("dbx")
                .tableName("t_conflict")
                .columns(Collections.singletonList(column("a", "Int32", false, "")))
                .build();

        assertTrue(generator.handleConflict(table, 1).startsWith("CREATE TABLE IF NOT EXISTS"));
        assertTrue(generator.handleConflict(table, 2).startsWith("DROP TABLE IF EXISTS"));
        assertEquals(generator.generateCreateTable(table), generator.handleConflict(table, 3));
    }

    private ColumnMeta column(String name, String type, boolean nullable, String comment) {
        return ColumnMeta.builder()
                .columnName(name)
                .originalTypeName(type)
                .nullable(nullable)
                .comment(comment)
                .build();
    }
}

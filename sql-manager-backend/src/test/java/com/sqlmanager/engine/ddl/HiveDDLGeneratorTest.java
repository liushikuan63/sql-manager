package com.sqlmanager.engine.ddl;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.IndexMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DBX-04: Hive has no MySQL/PG table clauses and requires a storage format. Every clause asserted
 * here was executed against Apache Hive 4.0.0 over HiveServer2 (see docs/DBX-06-DRIVER-MATRIX.md).
 */
class HiveDDLGeneratorTest {

    private final HiveDDLGenerator generator = new HiveDDLGenerator();

    @Test
    void createTableDeclaresOrcStorageBecauseHiveHasNoDefaultEngine() {
        TableMeta table = TableMeta.builder()
                .schemaName("default")
                .tableName("t_hive")
                .comment("hive tbl comment")
                .columns(Arrays.asList(
                        column("id", "INT", false, "pk col"),
                        column("name", "STRING", true, "name col"),
                        column("amount", "DECIMAL(12,2)", true, ""),
                        column("created_at", "TIMESTAMP", true, "")))
                .build();

        String ddl = generator.generateCreateTable(table);

        assertTrue(ddl.contains("STORED AS ORC"), ddl);
        assertTrue(ddl.contains("COMMENT 'hive tbl comment'"), ddl);
        assertTrue(ddl.contains("`id` INT NOT NULL COMMENT 'pk col'"), ddl);
        // Hive rejects all of these at parse time.
        assertFalse(ddl.contains("ENGINE="), ddl);
        assertFalse(ddl.contains("COLLATE"), ddl);
        assertFalse(ddl.contains("DEFAULT CHARSET"), ddl);
        assertFalse(ddl.contains("AUTO_INCREMENT"), ddl);
    }

    @Test
    void informationalPrimaryKeyIsEmittedWithDisableNovalidateBecauseHiveDoesNotEnforceIt() {
        TableMeta table = TableMeta.builder()
                .schemaName("default")
                .tableName("dbx_rt")
                .columns(Arrays.asList(
                        column("id", "INT", false, "pk col"),
                        column("name", "STRING", true, "")))
                .primaryKey(TableMeta.PrimaryKeyMeta.builder()
                        .constraintName("dbx_rt_pk")
                        .columnNames(Collections.singletonList("id"))
                        .build())
                .build();

        String ddl = generator.generateCreateTable(table);

        assertTrue(ddl.contains("CONSTRAINT `dbx_rt_pk` PRIMARY KEY (`id`) DISABLE NOVALIDATE"), ddl);
        // A bare "PRIMARY KEY" inside the column list is not Hive grammar.
        assertFalse(ddl.contains("`id` INT NOT NULL PRIMARY KEY"), ddl);
    }

    @Test
    void primaryKeyConstraintNameIsSynthesisedWhenTheSourceHasNone() {
        TableMeta table = TableMeta.builder()
                .schemaName("default")
                .tableName("t_nopkname")
                .columns(Collections.singletonList(column("id", "INT", false, "")))
                .primaryKey(TableMeta.PrimaryKeyMeta.builder()
                        .columnNames(Collections.singletonList("id"))
                        .build())
                .build();

        String ddl = generator.generateCreateTable(table);

        assertTrue(ddl.contains("CONSTRAINT `pk_t_nopkname` PRIMARY KEY (`id`)"), ddl);
    }

    @Test
    void typesHiveRejectsAreMappedInsteadOfBeingSentToTheServer() {
        TableMeta table = TableMeta.builder()
                .schemaName("default")
                .tableName("t_types")
                .columns(Arrays.asList(
                        column("a", "TEXT", true, ""),
                        column("b", "BLOB", true, ""),
                        column("c", "DATETIME", true, ""),
                        column("d", "JSON", true, ""),
                        column("e", "VARCHAR2(64)", true, ""),
                        column("f", "INT(11)", true, "")))
                .build();

        String ddl = generator.generateCreateTable(table);

        assertTrue(ddl.contains("`a` STRING"), ddl);
        assertTrue(ddl.contains("`b` BINARY"), ddl);
        assertTrue(ddl.contains("`c` TIMESTAMP"), ddl);
        assertTrue(ddl.contains("`d` STRING"), ddl);
        assertTrue(ddl.contains("`f` INT"), ddl);
        // Verified rejections on 4.0.0.
        assertFalse(ddl.contains("TEXT"), ddl);
        assertFalse(ddl.contains("BLOB"), ddl);
        assertFalse(ddl.contains("DATETIME"), ddl);
        assertFalse(ddl.contains("INT(11)"), ddl);
    }

    @Test
    void varcharKeepsItsDeclaredLengthButUnboundedStringDoesNotGainOne() {
        TableMeta table = TableMeta.builder()
                .schemaName("default")
                .tableName("t_len")
                .columns(Arrays.asList(
                        column("code", "VARCHAR(64)", true, ""),
                        column("body", "STRING", true, "")))
                .build();

        String ddl = generator.generateCreateTable(table);

        assertTrue(ddl.contains("`code` VARCHAR(64)"), ddl);
        assertTrue(ddl.contains("`body` STRING"), ddl);
        assertFalse(ddl.contains("STRING(2147483647)"), ddl);
    }

    @Test
    void secondaryIndexesAreNotGeneratedBecauseHive3RemovedThem() {
        TableMeta table = TableMeta.builder()
                .schemaName("default")
                .tableName("t_ix")
                .columns(Collections.singletonList(column("id", "INT", false, "")))
                .indexes(Collections.singletonList(IndexMeta.builder()
                        .indexName("idx_t_ix_name")
                        .columnNames(Collections.singletonList("name"))
                        .unique(false)
                        .build()))
                .build();

        assertTrue(generator.generateCreateIndexes(table).isEmpty());
    }

    @Test
    void conflictStrategiesReuseTheSameBody() {
        TableMeta table = TableMeta.builder()
                .schemaName("default")
                .tableName("t_conflict")
                .columns(Collections.singletonList(column("id", "INT", false, "")))
                .build();

        assertTrue(generator.handleConflict(table, 1).startsWith("CREATE TABLE IF NOT EXISTS"));
        assertTrue(generator.handleConflict(table, 2).startsWith("DROP TABLE IF EXISTS"));
        assertEquals(generator.generateCreateTable(table), generator.handleConflict(table, 3));
    }

    @Test
    void identifierQuotingUsesBackticksAndDoublesEmbeddedOnesLikeHive() {
        assertEquals("`order`", generator.quoteIdentifier("order"));
        assertEquals("`a``b`", generator.quoteIdentifier("a`b"));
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

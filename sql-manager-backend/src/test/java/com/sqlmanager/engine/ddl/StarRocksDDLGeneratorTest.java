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
 * DBX-03: StarRocks rejects the MySQL table syntax even though it speaks the MySQL protocol.
 * Every assertion here is a clause that a real StarRocks 3.2.16 instance accepted or rejected.
 */
class StarRocksDDLGeneratorTest {

    private final StarRocksDDLGenerator generator = new StarRocksDDLGenerator();

    @Test
    void primaryKeyBecomesTrailingClauseInsteadOfInlineConstraint() {
        TableMeta table = TableMeta.builder()
                .schemaName("dbx")
                .tableName("t_ok1")
                .comment("tbl comment")
                .columns(Arrays.asList(
                        column("id", "INT(11)", false, "pk"),
                        column("name", "VARCHAR(64)", true, "")))
                .primaryKey(TableMeta.PrimaryKeyMeta.builder()
                        .constraintName("PRIMARY")
                        .columnNames(Collections.singletonList("id"))
                        .build())
                .build();

        String ddl = generator.generateCreateTable(table);

        assertTrue(ddl.contains("ENGINE=OLAP"), ddl);
        assertTrue(ddl.contains("PRIMARY KEY(`id`)"), ddl);
        assertTrue(ddl.contains("DISTRIBUTED BY HASH(`id`) BUCKETS 1"), ddl);
        assertTrue(ddl.contains("PROPERTIES (\"replication_num\" = \"1\")"), ddl);
        assertTrue(ddl.contains("COMMENT 'tbl comment'"), ddl);
        // Rejected by StarRocks: ENGINE=InnoDB, table-level COLLATE/CHARSET, inline PK.
        assertFalse(ddl.contains("InnoDB"), ddl);
        assertFalse(ddl.contains("COLLATE"), ddl);
        assertFalse(ddl.contains("DEFAULT CHARSET"), ddl);
        assertFalse(ddl.contains(", PRIMARY KEY ("), ddl);
    }

    @Test
    void integerDisplayWidthIsDroppedAndNullabilityIsExplicit() {
        TableMeta table = TableMeta.builder()
                .schemaName("dbx")
                .tableName("t_iw")
                .columns(Arrays.asList(
                        column("id", "INT(11)", false, ""),
                        column("amount", "DECIMAL(12,2)", true, "")))
                .primaryKey(TableMeta.PrimaryKeyMeta.builder()
                        .constraintName("PRIMARY")
                        .columnNames(Collections.singletonList("id"))
                        .build())
                .build();

        String ddl = generator.generateCreateTable(table);

        assertTrue(ddl.contains("`id` INT NOT NULL"), ddl);
        assertTrue(ddl.contains("`amount` DECIMAL(12,2) NULL"), ddl);
        assertFalse(ddl.contains("INT(11)"), ddl);
    }

    @Test
    void keyColumnsAreMovedToTheFrontBecauseStarRocksRequiresKeyOrder() {
        TableMeta table = TableMeta.builder()
                .schemaName("dbx")
                .tableName("t_reorder")
                .columns(Arrays.asList(
                        column("name", "VARCHAR(64)", true, ""),
                        column("id", "INT", false, "")))
                .primaryKey(TableMeta.PrimaryKeyMeta.builder()
                        .constraintName("PRIMARY")
                        .columnNames(Collections.singletonList("id"))
                        .build())
                .build();

        String ddl = generator.generateCreateTable(table);

        assertTrue(ddl.indexOf("`id`") < ddl.indexOf("`name`"), ddl);
        assertTrue(ddl.contains("PRIMARY KEY(`id`)"), ddl);
    }

    @Test
    void tableWithoutPrimaryKeyFallsBackToDuplicateKeyAndSaysSo() {
        TableMeta table = TableMeta.builder()
                .schemaName("dbx")
                .tableName("t_nokey")
                .columns(Arrays.asList(
                        column("id", "INT", false, ""),
                        column("name", "VARCHAR(64)", true, "")))
                .build();

        String ddl = generator.generateCreateTable(table);

        // No uniqueness is implied: the fallback is the duplicate-key storage model.
        assertTrue(ddl.contains("DUPLICATE KEY(`id`)"), ddl);
        assertFalse(ddl.contains("PRIMARY KEY"), ddl);
    }

    @Test
    void secondaryIndexesAreNotGeneratedBecauseStarRocksDoesNotExposeThem() {
        TableMeta table = TableMeta.builder()
                .schemaName("dbx")
                .tableName("t_ix")
                .columns(Collections.singletonList(column("id", "INT", false, "")))
                .indexes(Collections.singletonList(com.sqlmanager.engine.metadata.model.IndexMeta.builder()
                        .indexName("idx_t_ix_name")
                        .columnNames(Collections.singletonList("name"))
                        .unique(false)
                        .build()))
                .build();

        assertTrue(generator.generateCreateIndexes(table).isEmpty());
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

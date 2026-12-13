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
 * DBX-03: Doris shares StarRocks' OLAP syntax but uses UNIQUE KEY instead of PRIMARY KEY for the
 * upsert model. Each clause below was executed against Doris 2.1.8.
 */
class DorisDDLGeneratorTest {

    private final DorisDDLGenerator generator = new DorisDDLGenerator();

    @Test
    void sourcePrimaryKeyBecomesUniqueKeyBecauseDorisHasNoPrimaryKeyModel() {
        TableMeta table = TableMeta.builder()
                .schemaName("dbx")
                .tableName("t_u2")
                .comment("uniq tbl")
                .columns(Arrays.asList(
                        column("id", "INT(11)", false, "pk"),
                        column("name", "VARCHAR(64)", true, "")))
                .primaryKey(TableMeta.PrimaryKeyMeta.builder()
                        .constraintName("UNIQUE KEY")
                        .columnNames(Collections.singletonList("id"))
                        .build())
                .build();

        String ddl = generator.generateCreateTable(table);

        assertTrue(ddl.contains("ENGINE=OLAP"), ddl);
        assertTrue(ddl.contains("UNIQUE KEY(`id`)"), ddl);
        assertTrue(ddl.contains("COMMENT 'uniq tbl'"), ddl);
        assertTrue(ddl.contains("DISTRIBUTED BY HASH(`id`) BUCKETS 1"), ddl);
        assertTrue(ddl.contains("PROPERTIES (\"replication_num\" = \"1\")"), ddl);
        // Doris rejects these outright.
        assertFalse(ddl.contains("PRIMARY KEY"), ddl);
        assertFalse(ddl.contains("InnoDB"), ddl);
        assertFalse(ddl.contains("COLLATE"), ddl);
        assertFalse(ddl.contains("INT(11)"), ddl);
    }

    @Test
    void tableWithoutKeyStaysOnDuplicateKeySoNoUniquenessIsImplied() {
        TableMeta table = TableMeta.builder()
                .schemaName("dbx")
                .tableName("t_nokey")
                .columns(Arrays.asList(
                        column("id", "INT", false, ""),
                        column("name", "VARCHAR(64)", true, "")))
                .build();

        String ddl = generator.generateCreateTable(table);

        assertTrue(ddl.contains("DUPLICATE KEY(`id`)"), ddl);
        assertFalse(ddl.contains("UNIQUE KEY"), ddl);
    }

    @Test
    void keyColumnsMustLeadTheSchemaBecauseDorisRejectsOtherOrders() {
        TableMeta table = TableMeta.builder()
                .schemaName("dbx")
                .tableName("t_order")
                .columns(Arrays.asList(
                        column("name", "VARCHAR(64)", true, ""),
                        column("id", "INT", false, "")))
                .primaryKey(TableMeta.PrimaryKeyMeta.builder()
                        .constraintName("UNIQUE KEY")
                        .columnNames(Collections.singletonList("id"))
                        .build())
                .build();

        String ddl = generator.generateCreateTable(table);

        assertTrue(ddl.indexOf("`id`") < ddl.indexOf("`name`"), ddl);
    }

    @Test
    void replicationNumIsPinnedToOneBecauseDorisDefaultsToThree() {
        TableMeta table = TableMeta.builder()
                .schemaName("dbx")
                .tableName("t_rep")
                .columns(Collections.singletonList(column("id", "INT", false, "")))
                .build();

        String ddl = generator.generateCreateTable(table);

        assertTrue(ddl.contains("\"replication_num\" = \"1\""), ddl);
        assertFalse(ddl.contains("\"3\""), ddl);
    }

    @Test
    void secondaryIndexesAreNotGenerated() {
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

    @Test
    void conflictStrategiesReuseTheSameBody() {
        TableMeta table = TableMeta.builder()
                .schemaName("dbx")
                .tableName("t_conflict")
                .columns(Collections.singletonList(column("id", "INT", false, "")))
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

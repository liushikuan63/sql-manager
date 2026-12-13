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
 * DBX-05: TDengine requires the leading column to be TIMESTAMP and rejects DECIMAL, NOT NULL and
 * COMMENT. Each rule was reproduced on TDengine 3.3.0.0 with taos-jdbcdriver 3.4.0.
 */
class TDengineDDLGeneratorTest {

    private final TDengineDDLGenerator generator = new TDengineDDLGenerator();

    @Test
    void timestampColumnIsMovedToTheFrontBecauseTdengineRequiresIt() {
        TableMeta table = TableMeta.builder()
                .schemaName("dbx")
                .tableName("dbx_rel2")
                .columns(Arrays.asList(
                        column("id", "INT"),
                        column("name", "VARCHAR(64)"),
                        column("ts", "TIMESTAMP")))
                .build();

        String cql = generator.generateCreateTable(table);

        assertTrue(cql.indexOf("`ts` TIMESTAMP") < cql.indexOf("`id` INT"), cql);
        // The declared length travels inside the type expression and must be preserved.
        assertEquals("CREATE TABLE `dbx`.`dbx_rel2` (`ts` TIMESTAMP, `id` INT, `name` VARCHAR(64))", cql);
    }

    @Test
    void syntheticTimestampIsAddedWhenTheSourceHasNoTimeColumn() {
        TableMeta table = TableMeta.builder()
                .schemaName("dbx")
                .tableName("dbx_nopk")
                .columns(Arrays.asList(
                        column("id", "INT"),
                        column("name", "VARCHAR(64)")))
                .build();

        String cql = generator.generateCreateTable(table);

        assertTrue(cql.contains("`ts` TIMESTAMP"), cql);
        assertTrue(cql.indexOf("`ts`") < cql.indexOf("`id`"), cql);
    }

    @Test
    void decimalIsMappedToDoubleBecauseTdengineHasNoDecimalType() {
        TableMeta table = TableMeta.builder()
                .schemaName("dbx")
                .tableName("dbx_dec")
                .columns(Arrays.asList(
                        column("ts", "TIMESTAMP"),
                        column("amount", "DECIMAL(12,2)")))
                .build();

        String cql = generator.generateCreateTable(table);

        assertTrue(cql.contains("`amount` DOUBLE"), cql);
        assertFalse(cql.contains("DECIMAL"), cql);
        assertFalse(cql.contains("(12,2)"), cql);
    }

    @Test
    void notNullAndCommentsAreNotEmittedBecauseTdengineRejectsBoth() {
        TableMeta table = TableMeta.builder()
                .schemaName("dbx")
                .tableName("dbx_cm")
                .comment("table comment")
                .columns(Arrays.asList(
                        ColumnMeta.builder().columnName("ts").originalTypeName("TIMESTAMP").nullable(false).build(),
                        ColumnMeta.builder().columnName("c").originalTypeName("INT").nullable(false)
                                .comment("col comment").build()))
                .build();

        String cql = generator.generateCreateTable(table);

        assertFalse(cql.contains("NOT NULL"), cql);
        assertFalse(cql.contains("COMMENT"), cql);
        assertFalse(cql.contains("table comment"), cql);
    }

    @Test
    void characterAndBinaryTypesKeepTheirDeclaredLength() {
        TableMeta table = TableMeta.builder()
                .schemaName("dbx")
                .tableName("dbx_len")
                .columns(Arrays.asList(
                        column("ts", "TIMESTAMP"),
                        ColumnMeta.builder().columnName("name").originalTypeName("VARCHAR")
                                .charMaxLength(64).nullable(true).build(),
                        ColumnMeta.builder().columnName("fixed").originalTypeName("CHAR")
                                .charMaxLength(10).nullable(true).build(),
                        ColumnMeta.builder().columnName("payload").originalTypeName("VARBINARY")
                                .precision(32).nullable(true).build()))
                .build();

        String cql = generator.generateCreateTable(table);

        assertTrue(cql.contains("`name` VARCHAR(64)"), cql);
        assertTrue(cql.contains("`fixed` NCHAR(10)"), cql);
        assertTrue(cql.contains("`payload` VARBINARY(32)"), cql);
    }

    @Test
    void unknownTypesDegradeToVarcharInsteadOfReachingTheServer() {
        TableMeta table = TableMeta.builder()
                .schemaName("dbx")
                .tableName("dbx_unknown")
                .columns(Arrays.asList(
                        column("ts", "TIMESTAMP"),
                        column("weird", "SOMEFUTURETYPE")))
                .build();

        String cql = generator.generateCreateTable(table);

        assertTrue(cql.contains("`weird` VARCHAR(255)"), cql);
        assertFalse(cql.contains("SOMEFUTURETYPE"), cql);
    }

    @Test
    void conflictStrategiesUseTdengineSyntax() {
        TableMeta table = TableMeta.builder()
                .schemaName("dbx")
                .tableName("dbx_conflict")
                .columns(Collections.singletonList(column("ts", "TIMESTAMP")))
                .build();

        assertTrue(generator.handleConflict(table, 1).startsWith("CREATE TABLE IF NOT EXISTS"));
        assertTrue(generator.handleConflict(table, 2).startsWith("DROP TABLE IF EXISTS"));
        assertEquals(generator.generateCreateTable(table), generator.handleConflict(table, 3));
    }

    @Test
    void secondaryIndexesAreNotGenerated() {
        TableMeta table = TableMeta.builder()
                .schemaName("dbx")
                .tableName("dbx_ix")
                .columns(Collections.singletonList(column("ts", "TIMESTAMP")))
                .indexes(Collections.singletonList(com.sqlmanager.engine.metadata.model.IndexMeta.builder()
                        .indexName("idx_c")
                        .columnNames(Collections.singletonList("c"))
                        .unique(false)
                        .build()))
                .build();

        assertTrue(generator.generateCreateIndexes(table).isEmpty());
    }

    private ColumnMeta column(String name, String type) {
        return ColumnMeta.builder()
                .columnName(name)
                .originalTypeName(type)
                .nullable(true)
                .build();
    }
}

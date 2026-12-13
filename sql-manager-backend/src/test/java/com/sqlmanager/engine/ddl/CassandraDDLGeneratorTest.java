package com.sqlmanager.engine.ddl;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DBX-05: CQL has no declared length/precision and no NOT NULL; every rejection asserted here was
 * reproduced on Cassandra 4.1.12 through cassandra-jdbc-wrapper 4.14.0.
 */
class CassandraDDLGeneratorTest {

    private final CassandraDDLGenerator generator = new CassandraDDLGenerator();

    @Test
    void singleColumnKeyUsesTheInlinePrimaryKeyForm() {
        TableMeta table = TableMeta.builder()
                .schemaName("dbx")
                .tableName("dbx_pk1")
                .columns(Arrays.asList(
                        column("id", "INT"),
                        column("name", "TEXT"),
                        column("amount", "DECIMAL")))
                .primaryKey(TableMeta.PrimaryKeyMeta.builder()
                        .columnNames(Collections.singletonList("id"))
                        .build())
                .build();

        String cql = generator.generateCreateTable(table);

        assertEquals("CREATE TABLE dbx.dbx_pk1 (\n"
                + "id int PRIMARY KEY,\n"
                + "name text,\n"
                + "amount decimal\n"
                + ")", cql);
        // CQL rejects these outright.
        assertFalse(cql.contains("varchar("), cql);
        assertFalse(cql.contains("NOT NULL"), cql);
    }

    @Test
    void compoundKeySplitsPartitionAndClusteringColumns() {
        TableMeta table = TableMeta.builder()
                .schemaName("dbx")
                .tableName("dbx_pk2")
                .columns(Arrays.asList(
                        column("tenant", "INT"),
                        column("id", "INT"),
                        column("name", "TEXT")))
                .primaryKey(TableMeta.PrimaryKeyMeta.builder()
                        .columnNames(Arrays.asList("tenant", "id"))
                        .build())
                .build();

        String cql = generator.generateCreateTable(table);

        assertTrue(cql.contains("PRIMARY KEY ((tenant), id)"), cql);
        assertTrue(cql.contains("WITH CLUSTERING ORDER BY (id ASC)"), cql);
        assertFalse(cql.contains("tenant int PRIMARY KEY"), cql);
    }

    @Test
    void declaredLengthAndPrecisionAreCollapsedBecauseCqlRejectsThem() {
        TableMeta table = TableMeta.builder()
                .schemaName("dbx")
                .tableName("dbx_types")
                .columns(Arrays.asList(
                        column("id", "INT"),
                        column("a", "VARCHAR(64)"),
                        column("b", "DECIMAL(12,2)"),
                        column("c", "DATETIME")))
                .primaryKey(TableMeta.PrimaryKeyMeta.builder()
                        .columnNames(Collections.singletonList("id"))
                        .build())
                .build();

        String cql = generator.generateCreateTable(table);

        assertTrue(cql.contains("a text"), cql);
        assertTrue(cql.contains("b decimal"), cql);
        assertTrue(cql.contains("c timestamp"), cql);
        assertFalse(cql.contains("VARCHAR(64)"), cql);
        assertFalse(cql.contains("DECIMAL(12,2)"), cql);
        assertFalse(cql.contains("DATETIME"), cql);
    }

    @Test
    void tableWithoutPrimaryKeyIsRejectedBeforeItReachesTheServer() {
        TableMeta table = TableMeta.builder()
                .schemaName("dbx")
                .tableName("dbx_nokey")
                .columns(Collections.singletonList(column("id", "INT")))
                .build();

        assertThrows(IllegalArgumentException.class, () -> generator.generateCreateTable(table));
    }

    @Test
    void upperCaseIdentifiersAreQuotedSoCassandraDoesNotFoldThem() {
        assertEquals("dbx", generator.quoteIdentifier("dbx"));
        assertEquals("\"MyTable\"", generator.quoteIdentifier("MyTable"));
        assertEquals("\"a\"\"b\"", generator.quoteIdentifier("a\"b"));
    }

    @Test
    void secondaryIndexesAreNotGenerated() {
        TableMeta table = TableMeta.builder()
                .schemaName("dbx")
                .tableName("dbx_ix")
                .columns(Collections.singletonList(column("id", "INT")))
                .primaryKey(TableMeta.PrimaryKeyMeta.builder()
                        .columnNames(Collections.singletonList("id"))
                        .build())
                .indexes(Collections.singletonList(com.sqlmanager.engine.metadata.model.IndexMeta.builder()
                        .indexName("idx_name")
                        .columnNames(Collections.singletonList("name"))
                        .unique(false)
                        .build()))
                .build();

        assertTrue(generator.generateCreateIndexes(table).isEmpty());
    }

    @Test
    void conflictStrategiesUseCqlIfNotExistsAndDropIfExists() {
        TableMeta table = TableMeta.builder()
                .schemaName("dbx")
                .tableName("dbx_conflict")
                .columns(Collections.singletonList(column("id", "INT")))
                .primaryKey(TableMeta.PrimaryKeyMeta.builder()
                        .columnNames(Collections.singletonList("id"))
                        .build())
                .build();

        assertTrue(generator.handleConflict(table, 1).startsWith("CREATE TABLE IF NOT EXISTS"));
        assertTrue(generator.handleConflict(table, 2).startsWith("DROP TABLE IF EXISTS"));
        assertEquals(generator.generateCreateTable(table), generator.handleConflict(table, 3));
    }

    private ColumnMeta column(String name, String type) {
        return ColumnMeta.builder()
                .columnName(name)
                .originalTypeName(type)
                .nullable(true)
                .build();
    }
}

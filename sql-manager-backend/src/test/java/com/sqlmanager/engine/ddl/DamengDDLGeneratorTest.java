package com.sqlmanager.engine.ddl;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.IndexMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DamengDDLGeneratorTest {

    private final DamengDDLGenerator generator = new DamengDDLGenerator();

    @Test
    void declaresItsOwnDatabaseType() {
        assertEquals("DAMENG", generator.getDbType());
    }

    @Test
    void buildsQuotedIdentityPrimaryKeyTableWithComments() {
        String ddl = generator.generateCreateTable(externalMetadataTable());

        assertTrue(ddl.startsWith("CREATE TABLE \"app\".\"orders\""));
        // 身份列：达梦官方示例的 NOT NULL IDENTITY(1,1)，且不与 DEFAULT 同时出现
        assertTrue(ddl.contains("\"id\" INT NOT NULL IDENTITY(1,1)"));
        assertFalse(ddl.contains("IDENTITY DEFAULT"));
        assertTrue(ddl.contains("\"label\" VARCHAR(32) DEFAULT 'O''Brien'"));
        assertTrue(ddl.contains("\"created_at\" TIMESTAMP DEFAULT CURRENT_TIMESTAMP"));
        // 不安全的源类型必须回退到 VARCHAR(255)，绝不拼接进 DDL
        assertTrue(ddl.contains("\"unsafe_type\" VARCHAR(255)"));
        assertFalse(ddl.toUpperCase().contains("DROP TABLE"));
        assertTrue(ddl.contains("PRIMARY KEY (\"id\")"));
        assertTrue(ddl.contains("COMMENT ON TABLE \"app\".\"orders\" IS 'Owner''s; migration notes';"));
        assertTrue(ddl.contains("COMMENT ON COLUMN \"app\".\"orders\".\"id\" IS 'primary key; identity';"));
    }

    @Test
    void preservesUnquotedCaseSensitiveIdentifiersWithoutFolding() {
        TableMeta table = TableMeta.builder()
                .schemaName("SYSDBA")
                .tableName("USERS")
                .columns(Collections.singletonList(ColumnMeta.builder()
                        .columnName("ID")
                        .originalTypeName("BIGINT")
                        .nullable(false)
                        .build()))
                .build();

        String ddl = generator.generateCreateTable(table);

        // 达梦使用双引号标识符且大小写敏感，因此不做 PG 式小写折叠
        assertTrue(ddl.startsWith("CREATE TABLE \"SYSDBA\".\"USERS\""));
        assertTrue(ddl.contains("\"ID\" BIGINT NOT NULL"));
    }

    @Test
    void rendersNamedPrimaryKeyAndCompositeKeys() {
        TableMeta table = TableMeta.builder()
                .schemaName("app")
                .tableName("order_items")
                .columns(Arrays.asList(
                        ColumnMeta.builder().columnName("order_id").originalTypeName("BIGINT").build(),
                        ColumnMeta.builder().columnName("line_no").originalTypeName("INT").build()))
                .primaryKey(TableMeta.PrimaryKeyMeta.builder()
                        .constraintName("PK_order_items")
                        .columnNames(Arrays.asList("order_id", "line_no"))
                        .build())
                .build();

        String ddl = generator.generateCreateTable(table);

        assertTrue(ddl.contains("CONSTRAINT \"PK_order_items\" PRIMARY KEY (\"order_id\", \"line_no\")"));
    }

    @Test
    void generatesUniqueAndPlainSecondaryIndexes() {
        List<String> indexes = generator.generateCreateIndexes(tableWithIndexes());

        assertEquals(2, indexes.size());
        assertTrue(indexes.get(0).startsWith("CREATE UNIQUE INDEX \"UX_orders_label\" ON \"app\".\"orders\" (\"label\");"));
        assertTrue(indexes.get(1).startsWith("CREATE INDEX \"IX_orders_amount\" ON \"app\".\"orders\" (\"amount\");"));
    }

    @Test
    void skipsIndexesWithoutNameOrColumns() {
        TableMeta table = TableMeta.builder()
                .schemaName("app")
                .tableName("orders")
                .columns(Collections.singletonList(ColumnMeta.builder()
                        .columnName("id").originalTypeName("INT").build()))
                .indexes(Arrays.asList(
                        IndexMeta.builder().indexName("  ").columnNames(Collections.singletonList("id")).build(),
                        IndexMeta.builder().indexName("IX_blank").columnNames(Collections.emptyList()).build(),
                        null))
                .build();

        assertTrue(generator.generateCreateIndexes(table).isEmpty());
        assertTrue(generator.generateCreateIndexes(TableMeta.builder()
                .tableName("orders")
                .columns(Collections.singletonList(ColumnMeta.builder()
                        .columnName("id").originalTypeName("INT").build()))
                .build()).isEmpty());
    }

    @Test
    void conflictStrategyUsesIfNotExistsAndIdempotentDropWithoutCascade() {
        TableMeta table = externalMetadataTable();

        String skip = generator.handleConflict(table, 1);
        String replace = generator.handleConflict(table, 2);
        String failFast = generator.handleConflict(table, 3);
        String fallback = generator.handleConflict(table, 99);

        assertTrue(skip.startsWith("CREATE TABLE IF NOT EXISTS \"app\".\"orders\""));
        assertTrue(replace.startsWith("DROP TABLE IF EXISTS \"app\".\"orders\";\nCREATE TABLE \"app\".\"orders\""));
        assertFalse(replace.toUpperCase().contains("CASCADE"));
        // 报错策略保持普通建表语句，让目标库在表已存在时显式失败
        assertTrue(failFast.startsWith("CREATE TABLE \"app\".\"orders\""));
        assertFalse(failFast.startsWith("CREATE TABLE IF NOT EXISTS"));
        assertEquals(failFast, fallback);
    }

    @Test
    void autoIncrementDefaultsToIdentityAndNeverEmitsBothClauses() {
        TableMeta table = TableMeta.builder()
                .schemaName("app")
                .tableName("counters")
                .columns(Collections.singletonList(ColumnMeta.builder()
                        .columnName("id")
                        .originalTypeName("BIGINT")
                        .autoIncrement(true)
                        .defaultValue("0")
                        .nullable(true)
                        .build()))
                .build();

        String ddl = generator.generateCreateTable(table);

        assertTrue(ddl.contains("\"id\" BIGINT NOT NULL IDENTITY(1,1)"));
        assertFalse(ddl.contains("DEFAULT"));
        assertFalse(ddl.contains("BIGINT NOT NULL NOT NULL"));
    }

    @Test
    void invalidDefaultExpressionsAreOmittedInsteadOfBeingPasted() {
        TableMeta table = TableMeta.builder()
                .schemaName("app")
                .tableName("events")
                .columns(Arrays.asList(
                        ColumnMeta.builder().columnName("payload").originalTypeName("VARCHAR(64)")
                                .defaultValue("(SELECT 1); DROP TABLE audit;--").nullable(true).build(),
                        ColumnMeta.builder().columnName("flag").originalTypeName("BIT")
                                .defaultValue("TRUE").nullable(true).build()))
                .build();

        String ddl = generator.generateCreateTable(table);

        assertTrue(ddl.contains("\"flag\" BIT DEFAULT 1"));
        assertFalse(ddl.contains("DROP TABLE"));
        assertFalse(ddl.contains("payload\" VARCHAR(64) DEFAULT"));
    }

    private TableMeta externalMetadataTable() {
        return TableMeta.builder()
                .schemaName("app")
                .tableName("orders")
                .comment("Owner's; migration notes")
                .primaryKey(TableMeta.PrimaryKeyMeta.builder()
                        .columnNames(Collections.singletonList("id"))
                        .build())
                .columns(Arrays.asList(
                        ColumnMeta.builder().columnName("id")
                                .originalTypeName("INT")
                                .autoIncrement(true)
                                .defaultValue("1")
                                .nullable(false)
                                .comment("primary key; identity")
                                .build(),
                        ColumnMeta.builder().columnName("created_at")
                                .originalTypeName("TIMESTAMP")
                                .defaultValue("SYSDATE")
                                .nullable(true)
                                .build(),
                        ColumnMeta.builder().columnName("label")
                                .originalTypeName("VARCHAR(32)")
                                .defaultValue("N'O''Brien'")
                                .nullable(true)
                                .build(),
                        ColumnMeta.builder().columnName("unsafe_type")
                                .originalTypeName("INT); DROP TABLE audit_log;--")
                                .defaultValue("0); DROP TABLE audit_log;--")
                                .nullable(true)
                                .build()))
                .build();
    }

    private TableMeta tableWithIndexes() {
        return TableMeta.builder()
                .schemaName("app")
                .tableName("orders")
                .columns(Arrays.asList(
                        ColumnMeta.builder().columnName("label").originalTypeName("VARCHAR(32)").build(),
                        ColumnMeta.builder().columnName("amount").originalTypeName("DECIMAL(19,4)").build()))
                .indexes(Arrays.asList(
                        IndexMeta.builder().indexName("UX_orders_label").unique(true)
                                .columnNames(Collections.singletonList("label")).build(),
                        IndexMeta.builder().indexName("IX_orders_amount").unique(false)
                                .columnNames(Collections.singletonList("amount")).build()))
                .build();
    }
}

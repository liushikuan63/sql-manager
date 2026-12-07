package com.sqlmanager.engine.ddl;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.IndexMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SQLServerDDLGeneratorTest {

    private final SQLServerDDLGenerator generator = new SQLServerDDLGenerator();

    @Test
    void createsSqlServerTableWithIdentityDefaultsPrimaryKeyAndQuotedIdentifiers() {
        String ddl = generator.generateCreateTable(ordersTable());

        assertTrue(ddl.startsWith("CREATE TABLE [dbo].[orders] ("));
        assertTrue(ddl.contains("  [id] INT IDENTITY(1,1) NOT NULL"));
        assertTrue(ddl.contains("  [code] NVARCHAR(32) DEFAULT N'NEW' NOT NULL"));
        assertTrue(ddl.contains("  [created_at] DATETIME2 DEFAULT SYSUTCDATETIME()"));
        assertTrue(ddl.contains("  CONSTRAINT [PK_orders] PRIMARY KEY ([id])"));
        assertTrue(ddl.endsWith(");"));
        assertEquals("[book]]mark]", generator.quoteIdentifier("book]mark"));
    }

    @Test
    void createsOrdinaryAndUniqueIndexesWithColumnOrder() {
        List<String> indexes = generator.generateCreateIndexes(ordersTable());

        assertEquals(2, indexes.size());
        assertEquals("CREATE UNIQUE INDEX [UX_orders_code] ON [dbo].[orders] ([code] ASC);", indexes.get(0));
        assertEquals("CREATE INDEX [IX_orders_created] ON [dbo].[orders] ([created_at] DESC);", indexes.get(1));
    }

    @Test
    void conflictSqlIsExecutableBeforeSqlServer2016AndSafeForSemicolonSplitter() {
        String createIfMissing = generator.handleConflict(ordersTable(), 1);
        String replace = generator.handleConflict(ordersTable(), 2);

        assertTrue(createIfMissing.startsWith("IF OBJECT_ID(N'[dbo].[orders]', N'U') IS NULL\nBEGIN\nCREATE TABLE"));
        assertTrue(createIfMissing.endsWith("\nEND;"));
        assertEquals(1, semicolonCount(createIfMissing));
        assertFalse(createIfMissing.contains("DROP TABLE IF EXISTS"));

        assertTrue(replace.startsWith("IF OBJECT_ID(N'[dbo].[orders]', N'U') IS NOT NULL\nDROP TABLE [dbo].[orders];"));
        assertTrue(replace.contains("\nCREATE TABLE [dbo].[orders] ("));
        assertFalse(replace.contains("DROP TABLE IF EXISTS"));
    }

    @Test
    void convertsKnownCrossDialectDefaultsAndDropsUnknownOrUnsafeDefaults() {
        TableMeta table = TableMeta.builder()
                .schemaName("dbo")
                .tableName("defaults_test")
                .columns(Arrays.asList(
                        ColumnMeta.builder().columnName("oracle_now").originalTypeName("DATETIME2")
                                .defaultValue("SYSDATE").build(),
                        ColumnMeta.builder().columnName("postgres_now").originalTypeName("DATETIME2")
                                .defaultValue("now()").build(),
                        ColumnMeta.builder().columnName("unsupported").originalTypeName("INT")
                                .defaultValue("nextval('sequence_name')").build(),
                        ColumnMeta.builder().columnName("unsafe_default").originalTypeName("INT")
                                .defaultValue("0); DROP TABLE audit_log;--").build(),
                        ColumnMeta.builder().columnName("unsafe_type")
                                .originalTypeName("INT); DROP TABLE audit_log;--").build()))
                .build();

        String ddl = generator.generateCreateTable(table);

        assertTrue(ddl.contains("[oracle_now] DATETIME2 DEFAULT SYSDATETIME()"));
        assertTrue(ddl.contains("[postgres_now] DATETIME2 DEFAULT SYSDATETIME()"));
        assertTrue(ddl.contains("[unsupported] INT"));
        assertTrue(ddl.contains("[unsafe_default] INT"));
        assertTrue(ddl.contains("[unsafe_type] VARCHAR(255)"));
        assertFalse(ddl.contains("NEXTVAL"));
        assertFalse(ddl.contains("DROP TABLE audit_log"));
    }

    @Test
    void ddlFactoryRegistersSqlServerGenerator() throws Exception {
        DDLGeneratorFactory factory = new DDLGeneratorFactory();
        setField(factory, "generators", Arrays.<DDLGenerator>asList(generator));

        factory.init();

        assertTrue(factory.isSupported("sqlserver"));
        assertSame(generator, factory.getGenerator("SQLSERVER"));
    }

    private TableMeta ordersTable() {
        return TableMeta.builder()
                .schemaName("dbo")
                .tableName("orders")
                .columns(Arrays.asList(
                        ColumnMeta.builder().columnName("id").originalTypeName("INT")
                                .autoIncrement(true).nullable(false).build(),
                        ColumnMeta.builder().columnName("code").originalTypeName("NVARCHAR(32)")
                                .defaultValue("N'NEW'").nullable(false).build(),
                        ColumnMeta.builder().columnName("created_at").originalTypeName("DATETIME2")
                                .defaultValue("SYSUTCDATETIME()").nullable(true).build()))
                .primaryKey(TableMeta.PrimaryKeyMeta.builder()
                        .constraintName("PK_orders")
                        .columnNames(Arrays.asList("id"))
                        .build())
                .indexes(Arrays.asList(
                        IndexMeta.builder().indexName("UX_orders_code").unique(true)
                                .columnNames(Arrays.asList("code")).sortOrders(Arrays.asList("ASC")).build(),
                        IndexMeta.builder().indexName("IX_orders_created").unique(false)
                                .columnNames(Arrays.asList("created_at")).sortOrders(Arrays.asList("DESC")).build()))
                .build();
    }

    private void setField(Object target, String fieldName, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(target, value);
    }

    private int semicolonCount(String sql) {
        int count = 0;
        for (int i = 0; i < sql.length(); i++) {
            if (sql.charAt(i) == ';') {
                count++;
            }
        }
        return count;
    }
}

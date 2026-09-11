package com.sqlmanager.engine.ddl;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.IndexMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CrossDialectDDLGeneratorTest {

    @Test
    void mysqlUsesSchemaSafeTypesDefaultsAndStandardCommentEscaping() {
        String ddl = new MySQLDDLGenerator().generateCreateTable(tableWithExternalMetadata());
        String index = new MySQLDDLGenerator().generateCreateIndexes(tableWithExternalMetadata()).get(0);

        assertTrue(ddl.startsWith("CREATE TABLE `app`.`orders`"));
        assertTrue(ddl.contains("`created_at` TIMESTAMP DEFAULT CURRENT_TIMESTAMP"));
        assertTrue(ddl.contains("`label` VARCHAR(32) DEFAULT 'O''Brien'"));
        assertTrue(ddl.contains("`unsafe_type` VARCHAR(255)"));
        assertTrue(ddl.contains("COMMENT='Owner''s; migration notes'"));
        assertTrue(index.contains(" ON `app`.`orders` "));
        assertFalse(ddl.contains("DROP TABLE"));
        assertFalse(ddl.contains("AUTO_INCREMENT DEFAULT"));
    }

    @Test
    void postgresqlAndHighGoUseSchemaSafeDefaultsAndComments() {
        assertPostgresFamilyDdl(new PostgreSQLDDLGenerator(), "PostgreSQL");
        assertPostgresFamilyDdl(new HighGoDDLGenerator(), "HighGo");
    }

    @Test
    void postgresFamilyReplacementNeverCascadesUnknownTargetDependencies() {
        String postgresql = new PostgreSQLDDLGenerator().handleConflict(tableWithExternalMetadata(), 2);
        String highGo = new HighGoDDLGenerator().handleConflict(tableWithExternalMetadata(), 2);

        assertTrue(postgresql.startsWith("DROP TABLE IF EXISTS \"app\".\"orders\";"));
        assertTrue(highGo.startsWith("DROP TABLE IF EXISTS \"app\".\"orders\";"));
        assertFalse(postgresql.toUpperCase().contains("CASCADE"));
        assertFalse(highGo.toUpperCase().contains("CASCADE"));
    }

    private void assertPostgresFamilyDdl(DDLGenerator generator, String ignoredName) {
        String ddl = generator.generateCreateTable(tableWithExternalMetadata());
        String index = generator.generateCreateIndexes(tableWithExternalMetadata()).get(0);

        assertTrue(ddl.startsWith("CREATE TABLE \"app\".\"orders\""));
        assertTrue(ddl.contains("\"created_at\" TIMESTAMP DEFAULT CURRENT_TIMESTAMP"));
        assertTrue(ddl.contains("\"label\" VARCHAR(32) DEFAULT 'O''Brien'"));
        assertTrue(ddl.contains("\"unsafe_type\" VARCHAR(255)"));
        assertTrue(ddl.contains("COMMENT ON TABLE \"app\".\"orders\" IS 'Owner''s; migration notes';"));
        assertTrue(index.contains(" ON \"app\".\"orders\" "));
        assertFalse(ddl.contains("DROP TABLE"));
        assertFalse(ddl.contains("SERIAL DEFAULT"));
    }

    private TableMeta tableWithExternalMetadata() {
        return TableMeta.builder()
                .schemaName("app")
                .tableName("orders")
                .comment("Owner's; migration notes")
                .columns(Arrays.asList(
                        ColumnMeta.builder().columnName("id").originalTypeName("INT")
                                .autoIncrement(true).defaultValue("1").nullable(false).build(),
                        ColumnMeta.builder().columnName("created_at").originalTypeName("TIMESTAMP")
                                .defaultValue("SYSDATE").nullable(true).build(),
                        ColumnMeta.builder().columnName("label").originalTypeName("VARCHAR(32)")
                                .defaultValue("N'O''Brien'").nullable(true).build(),
                        ColumnMeta.builder().columnName("unsafe_type")
                                .originalTypeName("INT); DROP TABLE audit_log;--")
                                .defaultValue("0); DROP TABLE audit_log;--").nullable(true).build()))
                .indexes(Arrays.asList(IndexMeta.builder().indexName("IX_orders_label")
                        .columnNames(Arrays.asList("label")).build()))
                .build();
    }
}

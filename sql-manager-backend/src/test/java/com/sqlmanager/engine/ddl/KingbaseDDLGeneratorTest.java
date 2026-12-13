package com.sqlmanager.engine.ddl;

import com.sqlmanager.common.util.JdbcUtil;
import com.sqlmanager.common.util.SqlDialectUtil;
import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.IndexMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DBX-01: KingbaseES runs in Oracle-compatibility mode by default, so its identifiers keep the
 * supplied case and its JDBC URL must avoid the server-side prepared-statement path.
 */
class KingbaseDDLGeneratorTest {

    @Test
    void keepsIdentifierCaseInsteadOfFoldingLikePostgreSql() {
        KingbaseDDLGenerator generator = new KingbaseDDLGenerator();

        assertEquals("\"USERS\"", generator.quoteIdentifier("USERS"));
        assertEquals("\"users\"", generator.quoteIdentifier("users"));

        // PostgreSQL folds pure-upper-case names to lower case; Kingbase must not, otherwise the
        // created quoted lower-case object cannot be resolved by unquoted SQL on that server.
        assertEquals("\"users\"", SqlDialectUtil.quoteIdentifier("USERS", "POSTGRESQL"));
        assertEquals("\"USERS\"", SqlDialectUtil.quoteIdentifier("USERS", "KINGBASE"));
    }

    @Test
    void buildsOracleModeDdlWithSchemaAndPrimaryKey() {
        TableMeta table = TableMeta.builder()
                .schemaName("PUBLIC")
                .tableName("DBX_PROBE")
                .columns(Arrays.asList(
                        ColumnMeta.builder().columnName("ID").originalTypeName("NUMERIC")
                                .precision(10).scale(0).nullable(false).primaryKey(true)
                                .ordinalPosition(1).build(),
                        ColumnMeta.builder().columnName("NAME").originalTypeName("VARCHAR")
                                .charMaxLength(64).nullable(false).ordinalPosition(2).build()))
                .primaryKey(TableMeta.PrimaryKeyMeta.builder()
                        .constraintName("DBX_PROBE_PKEY")
                        .columnNames(new ArrayList<>(Arrays.asList("ID")))
                        .build())
                .build();

        String ddl = new KingbaseDDLGenerator().generateCreateTable(table);

        assertTrue(ddl.startsWith("CREATE TABLE \"PUBLIC\".\"DBX_PROBE\" ("), ddl);
        assertTrue(ddl.contains("\"ID\" NUMERIC(10,0) NOT NULL"), ddl);
        assertTrue(ddl.contains("\"NAME\" VARCHAR(64) NOT NULL"), ddl);
        assertTrue(ddl.contains("PRIMARY KEY (\"ID\")"), ddl);
    }

    @Test
    void generatesIndexDdlAndOverwriteKeepsExplicitDrop() {
        TableMeta table = TableMeta.builder()
                .schemaName("PUBLIC")
                .tableName("DBX_PROBE_COPY")
                .columns(Arrays.asList(ColumnMeta.builder().columnName("NAME")
                        .originalTypeName("VARCHAR").charMaxLength(64).nullable(true)
                        .ordinalPosition(1).build()))
                .indexes(Arrays.asList(IndexMeta.builder().indexName("IX_NAME")
                        .columnNames(Arrays.asList("NAME")).sortOrders(Arrays.asList("ASC"))
                        .unique(false).build()))
                .build();

        KingbaseDDLGenerator generator = new KingbaseDDLGenerator();
        List<String> indexes = generator.generateCreateIndexes(table);
        assertEquals(1, indexes.size());
        assertEquals("CREATE INDEX \"IX_NAME\" ON \"PUBLIC\".\"DBX_PROBE_COPY\" (\"NAME\");",
                indexes.get(0));

        String overwrite = generator.handleConflict(table, 2);
        assertTrue(overwrite.startsWith("DROP TABLE IF EXISTS \"PUBLIC\".\"DBX_PROBE_COPY\";"), overwrite);
        assertFalse(overwrite.toLowerCase().contains("cascade"), overwrite);
    }

    @Test
    void jdbcUrlUsesSimpleQueryModeForOracleCompatibilityClusters() {
        String url = JdbcUtil.buildJdbcUrl("KINGBASE", "127.0.0.1", 54321, "TEST");

        // Without preferQueryMode=simple every parameterized statement on such a cluster fails
        // with "cache lookup failed for type <oid>" after the driver's startup probes fail.
        assertTrue(url.startsWith("jdbc:kingbase8://127.0.0.1:54321/TEST"), url);
        assertTrue(url.contains("preferQueryMode=simple"), url);
        assertEquals("com.kingbase8.Driver", JdbcUtil.getDriverClass("KINGBASE"));
    }
}

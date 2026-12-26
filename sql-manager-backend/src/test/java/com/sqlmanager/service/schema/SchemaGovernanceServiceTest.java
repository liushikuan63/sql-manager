package com.sqlmanager.service.schema;

import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.engine.ddl.DDLGeneratorFactory;
import com.sqlmanager.engine.ddl.PostgreSQLDDLGenerator;
import com.sqlmanager.engine.metadata.MetadataExtractor;
import com.sqlmanager.engine.metadata.MetadataExtractorFactory;
import com.sqlmanager.engine.metadata.PostgreSQLMetadataExtractor;
import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.engine.metadata.model.TableMeta;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SchemaGovernanceServiceTest {

    @Test
    @SuppressWarnings("unchecked")
    void missingTableUsesActualTargetNamespaceAndPreservesPostgresPhysicalNames() throws Exception {
        try (Connection db = DriverManager.getConnection("jdbc:h2:mem:;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE");
             Statement sql = db.createStatement()) {
            sql.execute("CREATE SCHEMA desired");
            sql.execute("CREATE SCHEMA \"ACTUAL\"");
            sql.execute("CREATE SCHEMA actual");
            sql.execute("CREATE TABLE desired.\"ORDERS\" (\"ID\" BIGINT PRIMARY KEY)");
            sql.execute("COMMENT ON COLUMN desired.\"ORDERS\".\"ID\" IS 'reference'");
            DataSource ds = new DataSource();
            ds.setDbType("POSTGRESQL");
            ds.setDbName("not_a_schema");
            SchemaGovernanceService service = serviceFor(ds, new SingleConnectionDataSource(db, true).getConnection());
            SchemaGovernanceService.SchemaDiffRequest request = new SchemaGovernanceService.SchemaDiffRequest();
            request.setSourceDatasourceId(1L);
            request.setSourceSchema("desired");
            request.setTargetDatasourceId(1L);
            request.setTargetSchema("ACTUAL");
            Map<String, Object> diff = service.diffSchemas(request);
            String ddl = (String) diff.get("combinedDdl");
            assertTrue(ddl.startsWith("CREATE TABLE \"ACTUAL\".\"ORDERS\""), ddl);
            assertTrue(ddl.contains("COMMENT ON COLUMN \"ACTUAL\".\"ORDERS\".\"ID\""), ddl);
            service.applyDdl(1L, "ACTUAL", (List<String>) diff.get("ddlStatements"), false, null, 1L);
            sql.execute("SELECT \"ID\" FROM \"ACTUAL\".\"ORDERS\"");
            assertEquals(Collections.emptyList(), service.diffSchemas(request).get("tables"));
            assertEquals(1, service.generateDictionary(1L, "", "JSON").get("tableCount"));
            assertEquals(0, service.generateDictionary(1L, "actual", "JSON").get("tableCount"));
        }
    }

    @Test
    void blankPostgresSchemaUsesConnectionDefaultForDictionaryAndEr() throws Exception {
        try (Connection db = DriverManager.getConnection("jdbc:h2:mem:;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE");
             Statement sql = db.createStatement()) {
            sql.execute("CREATE TABLE customers (id BIGINT PRIMARY KEY)");
            sql.execute("CREATE TABLE orders (customer_id BIGINT REFERENCES customers(id))");
            DataSource ds = new DataSource();
            ds.setDbType("POSTGRESQL");
            ds.setDbName("not_a_schema");
            SchemaGovernanceService service = serviceFor(ds, new SingleConnectionDataSource(db, true).getConnection());
            assertEquals(2, service.generateDictionary(1L, "", "JSON").get("tableCount"));
            assertEquals(1, service.extractErGraph(1L, "").get("relationCount"));
        }
    }

    @ParameterizedTest
    @CsvSource({"MYSQL,false", "POSTGRESQL,false", "POSTGRESQL,true"})
    void neverRunsDdlWhenNamespaceSelectionIsIgnoredOrRejected(String dialect, boolean rejected) throws Exception {
        DataSource ds = new DataSource();
        ds.setDbType(dialect);
        Connection db = mock(Connection.class);
        when(db.getCatalog()).thenReturn("original");
        when(db.getSchema()).thenReturn("original");
        when(db.createStatement()).thenReturn(mock(Statement.class));
        if (rejected) doThrow(new SQLException()).when(db).setSchema("selected");
        SchemaGovernanceService service = serviceFor(ds, db);
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
                service.applyDdl(1L, "selected", Collections.singletonList("CREATE TABLE orders (id INT)"), false, null, 1L));
        assertEquals("DDL_NAMESPACE_UNAVAILABLE", error.getMessage());
        verify(db, never()).createStatement();
    }

    @Test
    void mysqlSelectsAndChecksTheCatalogBeforeRunningDdl() throws Exception {
        DataSource ds = new DataSource();
        ds.setDbType("MYSQL");
        Connection db = mock(Connection.class);
        when(db.getCatalog()).thenReturn("selected");
        Statement sql = mock(Statement.class);
        when(db.createStatement()).thenReturn(sql);
        String ddl = "CREATE TABLE orders (id INT)";
        serviceFor(ds, db).applyDdl(1L, "selected", Collections.singletonList(ddl), false, null, 1L);
        InOrder sequence = Mockito.inOrder(db, sql);
        sequence.verify(db).setCatalog("selected");
        sequence.verify(db).getCatalog();
        sequence.verify(sql).execute(ddl);
    }

    private SchemaGovernanceService serviceFor(DataSource ds, Connection connection) throws Exception {
        DataSourceMapper mapper = mock(DataSourceMapper.class);
        when(mapper.selectById(1L)).thenReturn(ds);
        JdbcConnectionFactory connections = mock(JdbcConnectionFactory.class);
        when(connections.getConnection(ds)).thenReturn(connection);
        MetadataExtractorFactory metadata = mock(MetadataExtractorFactory.class);
        when(metadata.getExtractor("POSTGRESQL")).thenReturn(new PostgreSQLMetadataExtractor());
        when(metadata.getExtractor("MYSQL")).thenReturn(mock(MetadataExtractor.class));
        DDLGeneratorFactory generators = mock(DDLGeneratorFactory.class);
        when(generators.getGenerator("POSTGRESQL")).thenReturn(new PostgreSQLDDLGenerator());
        return new SchemaGovernanceService(mapper, connections, metadata, generators);
    }

    @Test
    void computesTableAndColumnDiffAndIncrementalDdl() {
        TableMeta srcUsers = TableMeta.builder()
                .tableName("users")
                .columns(Arrays.asList(
                        ColumnMeta.builder().columnName("id").originalTypeName("BIGINT").nullable(false).primaryKey(true).build(),
                        ColumnMeta.builder().columnName("email").originalTypeName("VARCHAR").charMaxLength(255).nullable(false).build(),
                        ColumnMeta.builder().columnName("phone").originalTypeName("VARCHAR").charMaxLength(32).nullable(true).build()
                ))
                .build();
        TableMeta srcOrders = TableMeta.builder()
                .tableName("orders")
                .columns(Collections.singletonList(
                        ColumnMeta.builder().columnName("id").originalTypeName("BIGINT").nullable(false).primaryKey(true).build()
                ))
                .build();

        TableMeta dstUsers = TableMeta.builder()
                .tableName("users")
                .columns(Arrays.asList(
                        ColumnMeta.builder().columnName("id").originalTypeName("BIGINT").nullable(false).primaryKey(true).build(),
                        ColumnMeta.builder().columnName("email").originalTypeName("VARCHAR").charMaxLength(128).nullable(true).build(),
                        ColumnMeta.builder().columnName("legacy_col").originalTypeName("INT").nullable(true).build()
                ))
                .build();
        TableMeta dstArchive = TableMeta.builder()
                .tableName("old_archive")
                .columns(Collections.emptyList())
                .build();

        SchemaGovernanceService service = new SchemaGovernanceService(null, null, null, null);
        Map<String, Object> diff = service.computeSchemaDiff(
                Arrays.asList(srcUsers, srcOrders),
                Arrays.asList(dstUsers, dstArchive),
                "POSTGRESQL",
                null);

        assertEquals(1, diff.get("addedTableCount"));
        assertEquals(1, diff.get("droppedTableCount"));
        assertEquals(1, diff.get("modifiedTableCount"));
        String combined = String.valueOf(diff.get("combinedDdl"));
        assertTrue(combined.contains("CREATE TABLE \"orders\""));
        assertTrue(combined.contains("ADD COLUMN \"phone\" VARCHAR(32)"));
        assertTrue(combined.contains("ALTER COLUMN \"email\" TYPE VARCHAR(255)"));
        assertTrue(combined.contains("ALTER COLUMN \"email\" SET NOT NULL"));
        assertTrue(combined.contains("-- REVIEW BEFORE EXECUTE: DROP TABLE \"old_archive\""));
    }

    @Test
    void postgresChangesOnlyTheRequestedAttributes() {
        String alter = "ALTER TABLE \"orders\" ALTER COLUMN \"qty\" ";
        assertEquals(alter + "SET NOT NULL;", ddl("INTEGER", false, "INTEGER", true, "POSTGRESQL"));
        assertEquals(alter + "DROP NOT NULL;", ddl("INTEGER", true, "INTEGER", false, "POSTGRESQL"));
        assertEquals(alter + "TYPE BIGINT;", ddl("BIGINT", true, "INTEGER", true, "POSTGRESQL"));
        assertEquals(alter + "TYPE BIGINT, ALTER COLUMN \"qty\" SET NOT NULL;",
                ddl("BIGINT", false, "INTEGER", true, "POSTGRESQL"));
        assertEquals(alter + "TYPE INTEGER, ALTER COLUMN \"qty\" DROP NOT NULL;",
                ddl("INTEGER", true, "BIGINT", false, "POSTGRESQL"));
        assertEquals("", ddl("INTEGER", true, "INTEGER", true, "POSTGRESQL"));
        assertEquals("ALTER TABLE \"orders\" MODIFY COLUMN \"qty\" BIGINT NOT NULL;",
                ddl("BIGINT", false, "INTEGER", true, "MYSQL"));
    }

    @ParameterizedTest
    @CsvSource({"timestamp,timestamp(3)", "timestamptz,timestamp(3) with time zone",
            "time,time(3)", "timetz,time(3) with time zone"})
    void postgresTemporalPrecisionIsIndependentOfNullability(String type, String expected) {
        String widened = expected.replace("(3)", "(6)");
        String alter = "ALTER TABLE \"orders\" ALTER COLUMN \"qty\" TYPE ";
        TableMeta high = temporal(type, 6, false);
        TableMeta low = temporal(type, 3, true);
        Map<String, Object> narrow = temporalDiff(low, high, "POSTGRESQL");
        assertEquals(alter + expected + ", ALTER COLUMN \"qty\" DROP NOT NULL;", narrow.get("combinedDdl"));
        assertEquals(widened + " NOT NULL", firstChange(narrow).get("beforeType"));
        assertEquals(expected + " NULL", firstChange(narrow).get("afterType"));
        assertEquals(alter + widened + ", ALTER COLUMN \"qty\" SET NOT NULL;",
                temporalDiff(high, low, "POSTGRESQL").get("combinedDdl"));
        assertEquals(alter + expected + ";", temporalDiff(low, temporal(type, 6, true), "POSTGRESQL").get("combinedDdl"));
        assertEquals(alter + expected.replace("(3)", "(0)") + ";",
                temporalDiff(temporal(type, 0, true), low, "POSTGRESQL").get("combinedDdl"));
        assertEquals("", temporalDiff(temporal(type, null, false), high, "POSTGRESQL").get("combinedDdl"));
        assertEquals("", temporalDiff(temporal(expected, null, true), low, "POSTGRESQL").get("combinedDdl"));
    }

    @Test
    void postgresDefaultPrecisionAndTypeAliasesHaveNoPhantomDiff() {
        assertEquals("", ddl("timestamp(6) without time zone", true, "TIMESTAMP", true, "POSTGRESQL"));
        assertEquals("", ddl("timestamp with time zone", true, "timestamptz(6)", true, "POSTGRESQL"));
        assertEquals("", ddl("time(0) with time zone", true, "timetz(0)", true, "POSTGRESQL"));
        assertEquals("ALTER TABLE \"orders\" ALTER COLUMN \"qty\" TYPE time(6) with time zone;",
                ddl("timetz", true, "time", true, "POSTGRESQL"));
        assertEquals("ALTER TABLE \"orders\" ALTER COLUMN \"qty\" DROP NOT NULL;",
                ddl("TIMESTAMP", true, "timestamp(6)", false, "POSTGRESQL"));
    }

    @ParameterizedTest
    @CsvSource({"timestamp(3)", "time(0) with time zone", "timestamptz(5)", "timetz(1)"})
    void postgresPrecisionReviewIsEnforcedOnPreviewAndApply(String declaration) {
        DataSource pg = new DataSource();
        pg.setDbType("POSTGRESQL");
        DataSource other = new DataSource();
        other.setDbType("SQLSERVER");
        DataSourceMapper mapper = mock(DataSourceMapper.class);
        when(mapper.selectById(1L)).thenReturn(pg);
        when(mapper.selectById(2L)).thenReturn(other);
        SchemaGovernanceService service = new SchemaGovernanceService(mapper, null, null, null);
        String sql = "ALTER TABLE orders ALTER COLUMN \"qty\"\" value\" TYPE " + declaration + ";";
        List<String> statements = Collections.singletonList(sql);
        Map<String, Object> dry = service.dryRunDdl(1L, "actual", statements);
        assertEquals(true, dry.get("destructive"));
        assertEquals(true, dry.get("temporalPrecisionReview"));
        assertTrue(dry.get("warnings").toString().contains("PG_TEMPORAL_PRECISION_REVIEW"));
        String token = (String) dry.get("confirmToken");
        assertEquals("DESTRUCTIVE_DDL_CONFIRM_REQUIRED", assertThrows(IllegalArgumentException.class,
                () -> service.applyDdl(1L, "actual", statements, false, token, 1L)).getMessage());
        assertEquals("DDL_CONFIRM_TOKEN_REQUIRED", assertThrows(IllegalArgumentException.class,
                () -> service.applyDdl(1L, "actual", statements, true, null, 1L)).getMessage());
        assertEquals("DDL_CONFIRM_TOKEN_INVALID", assertThrows(IllegalArgumentException.class,
                () -> service.applyDdl(1L, "other", statements, true, token, 1L)).getMessage());
        assertEquals(false, service.dryRunDdl(2L, "actual", statements).get("destructive"));
        assertEquals(false, service.dryRunDdl(1L, "actual", Arrays.asList(
                "ALTER TABLE orders ALTER COLUMN qty TYPE timestamp(6)",
                "ALTER TABLE orders ADD COLUMN eta time(2)",
                "ALTER TABLE orders ALTER COLUMN qty TYPE numeric(10,3)")).get("destructive"));
    }

    @Test
    void ddlReviewSkipsLeadingCommentsButRejectsEmptyAndNestedPlaceholders() {
        SchemaGovernanceService service = new SchemaGovernanceService(null, null, null, null);
        for (String commentOnly : Arrays.asList("-- review\r\n; /* only */", "/* outer /* inner */ still comment */",
                " # review", "/* unfinished", " ; ; ")) {
            Map<String, Object> dry = service.dryRunDdl(1L, "public", Collections.singletonList(commentOnly));
            assertEquals(true, dry.get("reviewRequired"), commentOnly);
            assertTrue(dry.get("warnings").toString().contains("DDL_REVIEW_REQUIRED"));
        }
        String sql = "/* review */ -- approved\r\nCOMMENT ON TABLE t IS '-- keep this; /*and this*/'";
        assertTrue(!service.dryRunDdl(1L, "public", Collections.singletonList(sql)).containsKey("reviewRequired"));
    }

    @Test
    void offlineDryRunRemainsAvailableAndMixedRisksAreNotMasked() {
        SchemaGovernanceService service = new SchemaGovernanceService(null, null, null, null);
        assertEquals(false, service.dryRunDdl(1L, "public", Collections.singletonList(
                "ALTER TABLE orders ALTER COLUMN qty SET NOT NULL")).get("destructive"));
        Map<String, Object> mixed = service.dryRunDdl(1L, "public", Arrays.asList(
                "ALTER TABLE orders ALTER COLUMN placed_at TYPE timestamp(3)",
                "-- REVIEW BEFORE EXECUTE: ALTER TABLE orders DROP COLUMN legacy"));
        assertEquals(true, mixed.get("destructive"));
        assertEquals(true, mixed.get("temporalPrecisionReview"));
        assertEquals(true, mixed.get("otherDestructive"));
    }

    @Test
    void otherDialectsIgnoreTemporalScaleAndPgDoesNotUseNumericScaleAsTemporal() {
        assertEquals("", temporalDiff(temporal("timestamp", 3, true), temporal("timestamp", 6, true), "SQLSERVER")
                .get("combinedDdl"));
        assertEquals("ALTER TABLE \"orders\" MODIFY COLUMN \"qty\" time NULL;",
                temporalDiff(temporal("time", 3, true), temporal("time", 6, false), "MYSQL").get("combinedDdl"));
        assertEquals("", temporalDiff(temporal("date", 3, true), temporal("date", 6, true), "POSTGRESQL")
                .get("combinedDdl"));
    }

    private TableMeta temporal(String type, Integer digits, boolean nullable) {
        TableMeta table = orders(type, nullable);
        table.getColumns().get(0).setScale(digits);
        return table;
    }

    private Map<String, Object> temporalDiff(TableMeta desired, TableMeta actual, String dialect) {
        return new SchemaGovernanceService(null, null, null, null).computeSchemaDiff(
                Collections.singletonList(desired), Collections.singletonList(actual), dialect, null);
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void postgresKeepsBothColumnIdentitiesRegardlessOfOrder(boolean sourceMixedFirst, boolean targetMixedFirst) {
        TableMeta source = TableMeta.builder().tableName("orders")
                .columns(inOrder(sourceMixedFirst, qty("Qty", false), qty("qty", true))).build();
        TableMeta target = TableMeta.builder().tableName("orders")
                .columns(inOrder(targetMixedFirst, qty("Qty", true), qty("qty", true))).build();
        Map<String, Object> diff = new SchemaGovernanceService(null, null, null, null).computeSchemaDiff(
                Collections.singletonList(source), Collections.singletonList(target), "POSTGRESQL", null);
        assertEquals("ALTER TABLE \"orders\" ALTER COLUMN \"Qty\" SET NOT NULL;", diff.get("combinedDdl"));
        assertEquals("Qty", firstChange(diff).get("columnName"));
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void postgresKeepsBothTableIdentitiesRegardlessOfOrder(boolean sourceMixedFirst, boolean targetMixedFirst) {
        TableMeta source = TableMeta.builder().tableName("Orders").columns(Collections.singletonList(qty("qty", false))).build();
        TableMeta target = TableMeta.builder().tableName("Orders").columns(Collections.singletonList(qty("qty", true))).build();
        TableMeta sibling = orders("INTEGER", true);
        Map<String, Object> diff = new SchemaGovernanceService(null, null, null, null).computeSchemaDiff(
                inOrder(sourceMixedFirst, source, sibling), inOrder(targetMixedFirst, target, sibling), "postgresql", null);
        assertEquals("ALTER TABLE \"Orders\" ALTER COLUMN \"qty\" SET NOT NULL;", diff.get("combinedDdl"));
        assertEquals(1, diff.get("modifiedTableCount"));
    }

    @Test
    void otherDialectsKeepCaseInsensitiveTableAndColumnMatching() {
        TableMeta source = TableMeta.builder().tableName("Orders").columns(Collections.singletonList(qty("Qty", false))).build();
        TableMeta target = orders("INTEGER", true);
        Map<String, Object> diff = new SchemaGovernanceService(null, null, null, null).computeSchemaDiff(
                Collections.singletonList(source), Collections.singletonList(target), "MYSQL", null);
        assertEquals("ALTER TABLE \"Orders\" MODIFY COLUMN \"Qty\" INTEGER NOT NULL;", diff.get("combinedDdl"));
    }

    private static <T> List<T> inOrder(boolean mixedFirst, T mixed, T lower) {
        return mixedFirst ? Arrays.asList(mixed, lower) : Arrays.asList(lower, mixed);
    }

    private static ColumnMeta qty(String name, boolean nullable) {
        return ColumnMeta.builder().columnName(name).originalTypeName("INTEGER").nullable(nullable).build();
    }

    @Test
    void nullabilityWarningsDescribeLockAndValidationWithoutChangingDestructiveConfirmation() {
        String sql = "ALTER TABLE \"orders\" ALTER COLUMN \"qty\" SET NOT NULL;";
        Map<String, Object> inspection = SchemaGovernanceService.inspectDdlStatements(Collections.singletonList(sql));
        assertEquals(false, inspection.get("destructive"));
        assertTrue(inspection.get("warnings").toString().contains("ACCESS EXCLUSIVE"));
        assertTrue(inspection.get("warnings").toString().contains("NULL"));
    }

    @Test
    void diffCountsOnlyTargetNullsAndWithholdsExecutableDdlUntilAnIndependentBackfill() throws Exception {
        String url = "jdbc:h2:mem:;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE";
        try (Connection db = DriverManager.getConnection(url); Statement sql = db.createStatement()) {
            sql.execute("CREATE SCHEMA desired");
            sql.execute("CREATE SCHEMA actual");
            sql.execute("CREATE TABLE desired.orders (qty BIGINT NOT NULL)");
            sql.execute("CREATE TABLE actual.orders (qty INTEGER)");
            sql.execute("CREATE TABLE public.orders (qty INTEGER NOT NULL)");
            DataSource source = new DataSource();
            source.setDbType("POSTGRESQL");
            DataSourceMapper mapper = mock(DataSourceMapper.class);
            when(mapper.selectById(1L)).thenReturn(source);
            JdbcConnectionFactory connections = mock(JdbcConnectionFactory.class);
            when(connections.getConnection(source)).thenReturn(new SingleConnectionDataSource(db, true).getConnection());
            MetadataExtractorFactory metadata = mock(MetadataExtractorFactory.class);
            when(metadata.getExtractor("POSTGRESQL")).thenReturn(new PostgreSQLMetadataExtractor());
            SchemaGovernanceService service = new SchemaGovernanceService(mapper, connections, metadata, null);
            SchemaGovernanceService.SchemaDiffRequest request = new SchemaGovernanceService.SchemaDiffRequest();
            request.setSourceDatasourceId(1L); request.setSourceSchema("desired");
            request.setTargetDatasourceId(1L); request.setTargetSchema("actual");

            Map<String, Object> empty = service.diffSchemas(request);
            assertEquals("ALTER TABLE \"actual\".\"orders\" ALTER COLUMN \"qty\" TYPE BIGINT, ALTER COLUMN \"qty\" SET NOT NULL;",
                    empty.get("combinedDdl"));
            assertEquals(0L, firstChange(empty).get("nullCount"));
            assertEquals("ACCESS EXCLUSIVE", firstChange(empty).get("lockMode"));
            assertEquals("SET NOT NULL", firstChange(empty).get("nullabilityAction"));
            sql.execute("INSERT INTO actual.orders VALUES (NULL), (4), (NULL)");
            Map<String, Object> blocked = service.diffSchemas(request);
            assertEquals(1, blocked.get("modifiedTableCount"));
            assertEquals(Collections.emptyList(), blocked.get("ddlStatements"));
            assertEquals("", blocked.get("combinedDdl"));
            assertEquals(2L, firstChange(blocked).get("nullCount"));
            assertEquals("NULL_BACKFILL_REQUIRED", firstChange(blocked).get("blockedReason"));
            assertEquals(true, blocked.get("blocked"));
        }
    }

    private Map<?, ?> firstChange(Map<String, Object> diff) {
        Map<?, ?> table = (Map<?, ?>) ((List<?>) diff.get("tables")).get(0);
        return (Map<?, ?>) ((List<?>) table.get("columnChanges")).get(0);
    }

    private String ddl(String desired, boolean nullable, String actual, boolean wasNullable, String dialect) {
        return new SchemaGovernanceService(null, null, null, null).computeSchemaDiff(
                Collections.singletonList(orders(desired, nullable)), Collections.singletonList(orders(actual, wasNullable)),
                dialect, null).get("combinedDdl").toString();
    }

    private TableMeta orders(String type, boolean nullable) {
        return TableMeta.builder().tableName("orders").columns(Collections.singletonList(
                ColumnMeta.builder().columnName("qty").originalTypeName(type).nullable(nullable).build())).build();
    }

    @Test
    void rendersMarkdownDictionaryAndBuildsErGraph() {
        TableMeta users = TableMeta.builder()
                .tableName("users")
                .comment("User accounts")
                .columns(Collections.singletonList(
                        ColumnMeta.builder().columnName("id").originalTypeName("BIGINT").nullable(false).primaryKey(true).comment("PK").build()
                ))
                .build();
        TableMeta orders = TableMeta.builder()
                .tableName("orders")
                .columns(Arrays.asList(
                        ColumnMeta.builder().columnName("id").originalTypeName("BIGINT").nullable(false).primaryKey(true).build(),
                        ColumnMeta.builder().columnName("user_id").originalTypeName("BIGINT").nullable(false).build()
                ))
                .build();

        String md = SchemaGovernanceService.renderMarkdownDictionary("prod-pg", "public", Arrays.asList(users, orders));
        assertTrue(md.contains("# Data Dictionary: prod-pg (`public`)"));
        assertTrue(md.contains("## users"));
        assertTrue(md.contains("| `id` | BIGINT | NO | PK |"));

        Map<String, Object> er = SchemaGovernanceService.buildErGraph(
                Arrays.asList(users, orders),
                Collections.singletonList(new SchemaGovernanceService.ForeignKeyEdge(
                        "fk_orders_user", "orders", "user_id", "users", "id")));
        assertEquals(2, er.get("tableCount"));
        assertEquals(1, er.get("relationCount"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> edges = (List<Map<String, Object>>) er.get("edges");
        assertEquals("orders", edges.get(0).get("source"));
        assertEquals("users", edges.get(0).get("target"));
    }
}

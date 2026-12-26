package com.sqlmanager.service.schema;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.engine.ddl.DDLGeneratorFactory;
import com.sqlmanager.engine.ddl.PostgreSQLDDLGenerator;
import com.sqlmanager.engine.metadata.MetadataExtractorFactory;
import com.sqlmanager.engine.metadata.PostgreSQLMetadataExtractor;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.service.validation.ValidationRepairException;
import com.sqlmanager.service.validation.ValidationRepairManifest;
import com.sqlmanager.service.validation.ValidationRepairSnapshot;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Explicit only: mvn -o -B -ntp -f sql-manager-backend/pom.xml -Dtest=SchemaGovernancePostgresIT test
 * Use a disposable PG 12+ container. Random schemas and their ordinary tables exist only within
 * one rolled-back transaction: JDBC reports temporary tables as a different type than TABLE.
 */
class SchemaGovernancePostgresIT {
    private final String prefix = "df28_" + UUID.randomUUID().toString().replace("-", "");
    private final String desired = prefix + "_src";
    private final String actual = prefix + "_dst";
    private final DataSource pg = new DataSource();
    private final MetadataExtractorFactory metadata = mock(MetadataExtractorFactory.class);
    private final SchemaGovernanceService.SchemaDiffRequest request = new SchemaGovernanceService.SchemaDiffRequest();
    private SchemaGovernanceService service;
    private Connection db;

    @BeforeEach
    void isolatedDatabase() throws Exception {
        assertTrue(required("DF28_PG_CONTAINER").matches("df28-[A-Za-z0-9][A-Za-z0-9_.-]*"), "df28- container required");
        assertTrue("df28_it".equals(required("DF28_PG_DATABASE")), "only df28_it is permitted");
        String port = required("DF28_PG_PORT");
        assertTrue(port.matches("[1-9][0-9]{4}") && Integer.parseInt(port) <= 65535, "high loopback port required");
        db = DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + port + "/df28_it?connectTimeout=5&socketTimeout=30",
                required("DF28_PG_USER"), required("DF28_PG_PASSWORD"));
        db.setAutoCommit(false);
        assertEquals("PostgreSQL", db.getMetaData().getDatabaseProductName());
        assertTrue(db.getMetaData().getDatabaseMajorVersion() >= 12);
        assertEquals("df28_it", scalar("SELECT current_database()"));
        execute("SET LOCAL lock_timeout = '3s'");
        execute("SET LOCAL statement_timeout = '10s'");
        execute("CREATE SCHEMA " + desired);
        execute("CREATE SCHEMA " + actual);

        pg.setId(1L);
        pg.setDbType("POSTGRESQL");
        DataSourceMapper mapper = mock(DataSourceMapper.class);
        when(mapper.selectById(1L)).thenReturn(pg);
        JdbcConnectionFactory connections = mock(JdbcConnectionFactory.class);
        when(connections.getConnection(pg)).thenReturn(new SingleConnectionDataSource(db, true).getConnection());
        when(metadata.getExtractor("POSTGRESQL")).thenReturn(new PostgreSQLMetadataExtractor());
        DDLGeneratorFactory generators = mock(DDLGeneratorFactory.class);
        when(generators.getGenerator("POSTGRESQL")).thenReturn(new PostgreSQLDDLGenerator());
        service = new SchemaGovernanceService(mapper, connections, metadata, generators);
        request.setSourceDatasourceId(1L); request.setSourceSchema(desired);
        request.setTargetDatasourceId(1L); request.setTargetSchema(actual);
    }

    @AfterEach
    void discard() throws SQLException {
        if (db == null) return;
        try {
            if (!db.getAutoCommit()) db.rollback();
        } finally {
            db.close();
        }
    }

    @Test
    void graphExcludesOtherSchemasEvenWhenParentsHaveIdenticalNames() throws Exception {
        execute("CREATE TABLE " + desired + ".parent (id integer PRIMARY KEY)");
        execute("CREATE TABLE " + actual + ".parent (id integer PRIMARY KEY)");
        execute("CREATE TABLE " + actual + ".child (local_id integer REFERENCES " + actual
                + ".parent, remote_id integer REFERENCES " + desired + ".parent)");
        Map<String, Object> graph = service.extractErGraph(1L, actual);
        assertEquals(1, graph.get("relationCount"));
        assertEquals(1, graph.get("omittedRelationCount"));
        assertTrue(graph.get("edges").toString().contains("local_id -> id"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void diffKeepsReviewTextButOnlySendsExecutableStatementsToApply() throws Exception {
        execute("CREATE TABLE " + desired + ".items (id integer NOT NULL)");
        execute("CREATE TABLE " + actual + ".items (id integer, old_column integer)");
        execute("CREATE TABLE " + actual + ".archive (id integer)");
        Map<String, Object> diff = service.diffSchemas(request);
        assertEquals(2, diff.get("reviewOnlyCount"));
        assertTrue(diff.get("combinedDdl").toString().contains("DROP COLUMN"));
        assertTrue(diff.get("combinedDdl").toString().contains("DROP TABLE"));
        List<String> sql = (List<String>) diff.get("ddlStatements");
        assertEquals(1, sql.size());
        assertTrue(sql.get(0).contains("SET NOT NULL"));
        Map<String, Object> dry = service.dryRunDdl(1L, actual, sql);
        assertEquals(1, dry.get("statementCount"));
        Map<String, Object> result = service.applyDdl(1L, actual, sql, true, (String) dry.get("confirmToken"), 1L);
        assertEquals(1, result.get("executedCount"));
        Map<String, Object> after = service.diffSchemas(request);
        assertEquals(2, after.get("reviewOnlyCount"));
        assertEquals(Collections.emptyList(), after.get("ddlStatements"));
        execute("SELECT old_column FROM " + actual + ".items");
        execute("SELECT id FROM " + actual + ".archive");
    }

    @Test
    void reviewPlaceholderBlocksEntireBatchBeforeAnyStatementIsApplied() throws Exception {
        List<String> statements = java.util.Arrays.asList("CREATE TABLE reviewed (id integer)",
                "-- REVIEW BEFORE EXECUTE: DROP TABLE old_archive;");
        Map<String, Object> dry = service.dryRunDdl(1L, actual, statements);
        IllegalArgumentException rejected = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> service.applyDdl(1L, actual, statements, true, (String) dry.get("confirmToken"), 1L));
        assertEquals("DDL_REVIEW_REQUIRED", rejected.getMessage());
        assertEquals("0", scalar("SELECT count(*) FROM information_schema.tables WHERE table_schema='"
                + actual + "' AND table_name='reviewed'"));
    }

    @Test
    void appliesOnlyRequiredActionsAndRecomparesBothWays() throws Exception {
        execute("CREATE TABLE " + desired + ".orders (qty integer NOT NULL)");
        execute("CREATE TABLE " + actual + ".orders (qty integer)");
        applyAndCompare("SET NOT NULL", "integer", "NO");
        execute("INSERT INTO " + actual + ".orders VALUES (23)");
        execute("ALTER TABLE " + desired + ".orders ALTER COLUMN qty DROP NOT NULL");
        applyAndCompare("DROP NOT NULL", "integer", "YES");
        execute("ALTER TABLE " + desired + ".orders ALTER COLUMN qty TYPE bigint");
        applyAndCompare("TYPE int8", "bigint", "YES");
        execute("ALTER TABLE " + desired + ".orders ALTER COLUMN qty TYPE integer, ALTER COLUMN qty SET NOT NULL");
        applyAndCompare("TYPE int4, ALTER COLUMN \"qty\" SET NOT NULL", "integer", "NO");
        execute("ALTER TABLE " + desired + ".orders ALTER COLUMN qty TYPE bigint, ALTER COLUMN qty DROP NOT NULL");
        applyAndCompare("TYPE int8, ALTER COLUMN \"qty\" DROP NOT NULL", "bigint", "YES");
        assertEquals("23", scalar("SELECT qty FROM " + actual + ".orders"));
    }

    @ParameterizedTest
    @CsvSource({"Orders,true,true", "Orders,false,true", "orders,true,false", "orders,false,false"})
    void appliesOnlyToTheExactTableAndColumn(String changedTable, boolean sourceMixedFirst,
                                             boolean targetMixedFirst) throws Exception {
        String sibling = changedTable.equals("Orders") ? "orders" : "Orders";
        String columns = targetMixedFirst ? "(\"Qty\" integer, qty integer)" : "(qty integer, \"Qty\" integer)";
        String desiredColumns = sourceMixedFirst ? "(\"Qty\" integer NOT NULL, qty integer)"
                : "(qty integer, \"Qty\" integer NOT NULL)";
        execute("CREATE TABLE " + desired + ".\"" + changedTable + "\" " + desiredColumns);
        execute("CREATE TABLE " + desired + ".\"" + sibling + "\" " + columns);
        execute("CREATE TABLE " + actual + ".\"" + changedTable + "\" " + columns);
        execute("CREATE TABLE " + actual + ".\"" + sibling + "\" " + columns);
        execute("INSERT INTO " + actual + ".\"" + changedTable + "\" (\"Qty\", qty) VALUES (23, NULL)");
        execute("INSERT INTO " + actual + ".\"" + sibling + "\" VALUES (NULL, NULL)");

        Map<String, Object> diff = service.diffSchemas(request);
        assertEquals(false, diff.get("blocked"));
        assertEquals(1, diff.get("modifiedTableCount"));
        @SuppressWarnings("unchecked") List<String> statements = (List<String>) diff.get("ddlStatements");
        assertEquals(Collections.singletonList("ALTER TABLE \"" + actual + "\".\"" + changedTable
                + "\" ALTER COLUMN \"Qty\" SET NOT NULL;"), statements);
        Map<?, ?> table = (Map<?, ?>) ((List<?>) diff.get("tables")).get(0);
        assertEquals(changedTable, table.get("tableName"));
        List<?> changes = (List<?>) table.get("columnChanges");
        assertEquals(1, changes.size());
        assertEquals("Qty", ((Map<?, ?>) changes.get(0)).get("columnName"));
        assertEquals(0L, ((Map<?, ?>) changes.get(0)).get("nullCount"));
        Map<String, Object> dryRun = service.dryRunDdl(1L, actual, statements);
        Map<String, Object> applied = service.applyDdl(1L, actual, statements, false, (String) dryRun.get("confirmToken"), 1L);
        assertEquals(1, applied.get("executedCount"));
        assertColumn(changedTable, "Qty", "integer", "NO");
        assertColumn(changedTable, "qty", "integer", "YES");
        assertColumn(sibling, "Qty", "integer", "YES");
        assertColumn(sibling, "qty", "integer", "YES");
        Map<String, Object> after = service.diffSchemas(request);
        assertEquals(Collections.emptyList(), after.get("tables"));
        assertEquals(Collections.emptyList(), after.get("ddlStatements"));
    }

    @ParameterizedTest
    @CsvSource({"timestamp,false", "timestamp,true", "time,false", "time,true"})
    void temporalPrecisionAndNullabilityAreVerifiedIndependently(String type, boolean withZone) throws Exception {
        String suffix = withZone ? " with time zone" : "";
        String fullType = type + (withZone ? suffix : " without time zone");
        String high = type + "(6)" + suffix;
        String low = type + "(3)" + suffix;
        String literal = (type.equals("timestamp") ? "2026-01-01 " : "") + "12:34:00.123789" + (withZone ? "+00" : "");
        String fraction = "SELECT CAST(extract(second FROM qty) * 1000000 AS integer) FROM " + actual + ".orders";
        execute("CREATE TABLE " + desired + ".orders (qty " + low + ")");
        execute("CREATE TABLE " + actual + ".orders (qty " + high + " NOT NULL)");
        execute("INSERT INTO " + actual + ".orders VALUES ('" + literal + "')");
        assertTemporalColumn(fullType, 6, "NO");
        assertEquals("123789", scalar(fraction));

        List<String> narrow = plan("TYPE " + low + ", ALTER COLUMN \"qty\" DROP NOT NULL");
        Map<String, Object> preview = service.dryRunDdl(1L, actual, narrow);
        assertEquals(true, preview.get("destructive"));
        assertEquals(true, preview.get("temporalPrecisionReview"));
        String token = (String) preview.get("confirmToken");
        assertEquals("DESTRUCTIVE_DDL_CONFIRM_REQUIRED", assertThrows(IllegalArgumentException.class,
                () -> service.applyDdl(1L, actual, narrow, false, token, 1L)).getMessage());
        assertEquals("DDL_CONFIRM_TOKEN_REQUIRED", assertThrows(IllegalArgumentException.class,
                () -> service.applyDdl(1L, actual, narrow, true, null, 1L)).getMessage());
        assertTemporalColumn(fullType, 6, "NO");
        assertEquals("123789", scalar(fraction));
        assertEquals(1, service.applyDdl(1L, actual, narrow, true, token, 1L).get("executedCount"));
        assertTemporalColumn(fullType, 3, "YES");
        assertEquals("124000", scalar(fraction));
        assertEquals(Collections.emptyList(), service.diffSchemas(request).get("tables"));
        assertEquals("DDL_CONFIRM_TOKEN_INVALID", assertThrows(IllegalArgumentException.class,
                () -> service.applyDdl(1L, actual, narrow, true, token, 1L)).getMessage());

        execute("ALTER TABLE " + desired + ".orders ALTER COLUMN qty TYPE " + high + ", ALTER COLUMN qty SET NOT NULL");
        applyAndCompare("TYPE " + high + ", ALTER COLUMN \"qty\" SET NOT NULL", fullType, "NO");
        assertTemporalColumn(fullType, 6, "NO");
        assertEquals("124000", scalar(fraction), "widening cannot restore a previously rounded value");
        execute("INSERT INTO " + actual + ".orders VALUES ('" + literal + "')");
        assertEquals("1", scalar("SELECT count(*) FROM " + actual + ".orders WHERE qty = '" + literal + "'"));
        execute("ALTER TABLE " + desired + ".orders ALTER COLUMN qty TYPE " + type + suffix);
        assertEquals(Collections.emptyList(), service.diffSchemas(request).get("tables"), "PG defaults to 6 digits");
    }

    @Test
    void zeroToThreeChangesOnlyPrecisionAndRequiresConservativeReview() throws Exception {
        execute("CREATE TABLE " + desired + ".orders (qty timestamp(3))");
        execute("CREATE TABLE " + actual + ".orders (qty timestamp(0))");
        List<String> widen = plan("TYPE timestamp(3)");
        assertTemporalColumn("timestamp without time zone", 0, "YES");
        Map<String, Object> preview = service.dryRunDdl(1L, actual, widen);
        assertEquals(true, preview.get("temporalPrecisionReview"));
        assertEquals(1, service.applyDdl(1L, actual, widen, true, (String) preview.get("confirmToken"), 1L)
                .get("executedCount"));
        assertTemporalColumn("timestamp without time zone", 3, "YES");
        assertEquals(Collections.emptyList(), service.diffSchemas(request).get("tables"));
    }

    private void assertTemporalColumn(String type, int digits, String nullable) throws SQLException {
        assertEquals(type + ":" + digits + ":" + nullable, scalar(
                "SELECT data_type || ':' || datetime_precision || ':' || is_nullable FROM information_schema.columns"
                        + " WHERE table_schema='" + actual + "' AND table_name='orders' AND column_name='qty'"));
    }

    @Test
    void existingAndLateNullsNeverCauseBackfillOrPartialTypeChange() throws Exception {
        execute("CREATE TABLE " + desired + ".orders (qty bigint NOT NULL)");
        execute("CREATE TABLE " + actual + ".orders (qty integer)");
        List<String> stale = plan("TYPE int8, ALTER COLUMN \"qty\" SET NOT NULL");
        execute("INSERT INTO " + actual + ".orders VALUES (NULL), (18), (NULL)");
        Map<String, Object> blocked = service.diffSchemas(request);
        assertEquals(true, blocked.get("blocked"));
        assertEquals(1, blocked.get("modifiedTableCount"));
        assertEquals(Collections.emptyList(), blocked.get("ddlStatements"));
        Map<?, ?> table = (Map<?, ?>) ((List<?>) blocked.get("tables")).get(0);
        Map<?, ?> change = (Map<?, ?>) ((List<?>) table.get("columnChanges")).get(0);
        assertEquals(2L, change.get("nullCount"));
        assertEquals("NULL_BACKFILL_REQUIRED", change.get("blockedReason"));
        Savepoint beforeAttempt = db.setSavepoint();
        IllegalStateException failed = assertThrows(IllegalStateException.class,
                () -> service.applyDdl(1L, actual, stale, false, null, 1L));
        assertEquals("23502", ((SQLException) failed.getCause()).getSQLState());
        assertTrue(failed.getMessage().startsWith("NULL_BACKFILL_REQUIRED"));
        db.rollback(beforeAttempt);
        assertColumn("integer", "YES");
        assertEquals("2", scalar("SELECT count(*) FROM " + actual + ".orders WHERE qty IS NULL"));
        assertEquals("18", scalar("SELECT qty FROM " + actual + ".orders WHERE qty IS NOT NULL"));
        assertEquals(true, service.diffSchemas(request).get("blocked"));
    }

    @Test
    void previewSelectsLiteralTableAndRejectsTheGeneratedSibling() throws Exception {
        execute("CREATE TABLE " + desired + ".order_1 (id integer PRIMARY KEY, qty integer, is_ok boolean)");
        execute("CREATE TABLE " + actual + ".order_1 (id integer PRIMARY KEY, qty integer, is_ok boolean)");
        execute("CREATE TABLE " + actual + ".ordera1 (id integer PRIMARY KEY, qty integer GENERATED ALWAYS AS (id+100) STORED, is_ok boolean)");
        execute("INSERT INTO " + desired + ".order_1 VALUES (5, 41, true)");
        execute("INSERT INTO " + actual + ".order_1 VALUES (5, 19, false)");
        execute("INSERT INTO " + actual + ".ordera1 (id, is_ok) VALUES (5, true)");
        ValidationRepairSnapshot snapshot = new ValidationRepairSnapshot(metadata, new ObjectMapper());
        MigrationTask task = new MigrationTask();
        task.setSrcSchema(desired); task.setSrcTable("order_1");
        task.setDestSchema(actual); task.setDestTable("order_1");
        ValidationRepairManifest preview = snapshot.inspect(db, db, task, pg, pg);
        assertEquals(1, preview.getSourceRows());
        assertEquals(1, preview.getTargetRows());
        assertEquals(1, preview.getChanges().size());
        assertEquals("5", preview.getChanges().get(0).getKey());
        assertEquals("UPDATE", preview.getChanges().get(0).getOperation());
        assertEquals("19", preview.getChanges().get(0).getBefore().get(1).getValue());
        assertEquals("41", preview.getChanges().get(0).getAfter().get(1).getValue());
        assertEquals("false", preview.getChanges().get(0).getBefore().get(2).getValue());
        task.setDestTable("ordera1");
        ValidationRepairException rejected = assertThrows(ValidationRepairException.class,
                () -> snapshot.inspect(db, db, task, pg, pg));
        assertEquals(422, rejected.getStatus());
        assertEquals("validation.repairFlow.unsupported", rejected.getMessageKey());
        assertEquals("19", scalar("SELECT qty FROM " + actual + ".order_1"));
        assertEquals("105", scalar("SELECT qty FROM " + actual + ".ordera1"));
    }

    private List<String> plan(String actions) throws Exception {
        Map<String, Object> diff = service.diffSchemas(request);
        assertEquals(false, diff.get("blocked"));
        assertEquals(1, diff.get("modifiedTableCount"));
        @SuppressWarnings("unchecked") List<String> statements = (List<String>) diff.get("ddlStatements");
        assertEquals(Collections.singletonList("ALTER TABLE \"" + actual + "\".\"orders\" ALTER COLUMN \"qty\" " + actions + ";"), statements);
        return statements;
    }

    private void applyAndCompare(String actions, String type, String nullable) throws Exception {
        List<String> statements = plan(actions);
        Map<String, Object> dryRun = service.dryRunDdl(1L, actual, statements);
        Map<String, Object> applied = service.applyDdl(1L, actual, statements, false, (String) dryRun.get("confirmToken"), 1L);
        assertEquals(true, applied.get("applied"));
        assertEquals(1, applied.get("executedCount"));
        assertColumn(type, nullable);
        Map<String, Object> after = service.diffSchemas(request);
        assertEquals(0, after.get("modifiedTableCount"));
        assertEquals(Collections.emptyList(), after.get("tables"));
        assertEquals(Collections.emptyList(), after.get("ddlStatements"));
    }

    private void assertColumn(String type, String nullable) throws SQLException {
        assertColumn("orders", "qty", type, nullable);
    }

    private void assertColumn(String table, String column, String type, String nullable) throws SQLException {
        assertEquals(type + ":" + nullable, scalar("SELECT data_type || ':' || is_nullable FROM information_schema.columns"
                + " WHERE table_schema='" + actual + "' AND table_name='" + table + "' AND column_name='" + column + "'"));
    }

    private static String required(String key) {
        String value = System.getenv(key);
        assertTrue(value != null && !value.trim().isEmpty(), key + " is required");
        return value;
    }

    private void execute(String sql) throws SQLException {
        try (Statement statement = db.createStatement()) { statement.execute(sql); }
    }

    private String scalar(String sql) throws SQLException {
        try (Statement statement = db.createStatement(); ResultSet rows = statement.executeQuery(sql)) {
            assertTrue(rows.next());
            String result = rows.getString(1);
            assertFalse(rows.next());
            return result;
        }
    }
}

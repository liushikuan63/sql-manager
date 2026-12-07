package com.sqlmanager.engine.migration;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BatchWriterCompatibilityTest {

    @Test
    void mysqlCivilDatetimeBindingsPreserveCalendarFieldsInsteadOfImplicitInstantConversion() throws Exception {
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        java.sql.Timestamp source = java.sql.Timestamp.valueOf("2026-11-07 12:30:00.123456");
        MigrationContext context = MigrationContext.builder()
                .destDbType("MYSQL").destTable("civil_rows")
                .columnMappings(Arrays.asList(MigrationContext.ColumnMapping.builder()
                        .destColumnName("created_at").destTypeName("DATETIME(6)")
                        .destJdbcType(java.sql.Types.TIMESTAMP).build())).build();

        new BatchWriter().writeBatch(connection, context,
                java.util.Collections.singletonList(new Object[]{source}));

        verify(statement).setObject(1, source.toLocalDateTime());
        verify(statement).executeBatch();
    }

    @Test
    void mysqlDuplicateProbeUsesTheSameCivilBindingAsTheInsert() throws Exception {
        Connection connection = mock(Connection.class);
        PreparedStatement insert = mock(PreparedStatement.class);
        PreparedStatement probe = mock(PreparedStatement.class);
        ResultSet existing = mock(ResultSet.class);
        when(connection.prepareStatement(anyString())).thenReturn(insert, probe);
        when(insert.executeUpdate()).thenThrow(new SQLException("duplicate", "23000", 1062));
        when(probe.executeQuery()).thenReturn(existing);
        when(existing.next()).thenReturn(true);
        java.sql.Timestamp source = java.sql.Timestamp.valueOf("2026-11-07 12:30:00.123456");
        MigrationContext context = MigrationContext.builder().destDbType("MYSQL").destTable("civil_pk")
                .ignoreDup(true).primaryKeyColumns(Arrays.asList("occurred_at"))
                .columnMappings(Arrays.asList(MigrationContext.ColumnMapping.builder()
                        .destColumnName("occurred_at").destTypeName("DATETIME(6)").build())).build();

        new BatchWriter().writeBatch(connection, context,
                java.util.Collections.singletonList(new Object[]{source}));

        verify(insert).setObject(1, source.toLocalDateTime());
        verify(probe).setObject(1, source.toLocalDateTime());
    }

    @Test
    void ignoreDuplicateKeepsNonDuplicateRowsOnMySqlFamilyTargets() throws Exception {
        try (Connection connection = DriverManager.getConnection(
                "jdbc:h2:mem:writer;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1")) {
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement()) {
                statement.execute("CREATE TABLE destination_records (id INT PRIMARY KEY, value_text VARCHAR(64))");
            }

            MigrationContext context = MigrationContext.builder()
                    .taskId(7L)
                    .destDbType("MYSQL")
                    .destTable("destination_records")
                    .ignoreDup(true)
                    .primaryKeyColumns(Arrays.asList("id"))
                    .columnMappings(Arrays.asList(
                            MigrationContext.ColumnMapping.builder().destColumnName("id").build(),
                            MigrationContext.ColumnMapping.builder().destColumnName("value_text").build()))
                    .build();

            new BatchWriter().writeBatch(connection, context, Arrays.asList(
                    new Object[] {1, "first"},
                    new Object[] {1, "duplicate"},
                    new Object[] {2, "second"}));
            connection.commit();

            try (Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM destination_records")) {
                assertTrue(rows.next());
                assertEquals(2, rows.getInt(1));
            }
        }
    }

    @Test
    void ignoreDuplicateDoesNotHideNonPrimaryUniqueConstraintConflicts() throws Exception {
        try (Connection connection = DriverManager.getConnection(
                "jdbc:h2:mem:writer-unique;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1")) {
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement()) {
                statement.execute("CREATE TABLE destination_records (id INT PRIMARY KEY, code VARCHAR(64) UNIQUE)");
            }

            MigrationContext context = MigrationContext.builder()
                    .taskId(8L)
                    .destDbType("MYSQL")
                    .destTable("destination_records")
                    .ignoreDup(true)
                    .primaryKeyColumns(Arrays.asList("id"))
                    .columnMappings(Arrays.asList(
                            MigrationContext.ColumnMapping.builder().destColumnName("id").build(),
                            MigrationContext.ColumnMapping.builder().destColumnName("code").build()))
                    .build();

            BatchWriter writer = new BatchWriter();
            writer.writeBatch(connection, context, Arrays.<Object[]>asList(new Object[] {1, "already-used"}));
            connection.commit();

            assertThrows(SQLException.class, () -> writer.writeBatch(connection, context,
                    Arrays.<Object[]>asList(new Object[] {2, "already-used"})));
            connection.rollback();
        }
    }

    @Test
    void postgresIgnoreDuplicateTargetsTheCompletePrimaryKeyOnly() throws Exception {
        MigrationContext context = MigrationContext.builder()
                .destDbType("POSTGRESQL")
                .destTable("destination_records")
                .ignoreDup(true)
                .primaryKeyColumns(Arrays.asList("tenant_id", "record_id"))
                .columnMappings(Arrays.asList(
                        MigrationContext.ColumnMapping.builder()
                                .destColumnName("tenant_id").destTypeName("UUID").build(),
                        MigrationContext.ColumnMapping.builder()
                                .destColumnName("record_id").destTypeName("BIT(16)").build(),
                        MigrationContext.ColumnMapping.builder()
                                .destColumnName("code").destTypeName("JSONB").build()))
                .build();
        BatchWriter writer = new BatchWriter();

        Object binding = resolvePrimaryKeyBinding(writer, context);
        String sql = buildInsertSql(writer, context, binding);

        assertTrue(sql.contains("VALUES (CAST(? AS UUID), CAST(? AS BIT(16)), CAST(? AS JSONB))"), sql);
        assertTrue(sql.contains("ON CONFLICT (\"tenant_id\", \"record_id\") DO NOTHING"));
    }

    @Test
    void postgresPrimaryKeyBindingPrefersExactQuotedIdentifier() throws Exception {
        MigrationContext context = MigrationContext.builder()
                .destDbType("POSTGRESQL")
                .destTable("quoted_identifiers")
                .ignoreDup(true)
                .primaryKeyColumns(Arrays.asList("Code"))
                .columnMappings(Arrays.asList(
                        mapping("code", "VARCHAR"),
                        mapping("Code", "VARCHAR")))
                .build();

        Object binding = resolvePrimaryKeyBinding(new BatchWriter(), context);

        Field rowIndexes = binding.getClass().getDeclaredField("rowIndexes");
        rowIndexes.setAccessible(true);
        assertEquals(Arrays.asList(1), rowIndexes.get(binding));
    }

    @Test
    void highGoPrimaryKeyBindingAllowsOneCaseInsensitiveFallback() throws Exception {
        MigrationContext context = MigrationContext.builder()
                .destDbType("HIGHGO")
                .destTable("quoted_identifiers")
                .ignoreDup(true)
                .primaryKeyColumns(Arrays.asList("CODE"))
                .columnMappings(Arrays.asList(mapping("Code", "VARCHAR")))
                .build();

        Object binding = resolvePrimaryKeyBinding(new BatchWriter(), context);

        Field rowIndexes = binding.getClass().getDeclaredField("rowIndexes");
        rowIndexes.setAccessible(true);
        assertEquals(Arrays.asList(0), rowIndexes.get(binding));
    }

    @Test
    void highGoPrimaryKeyBindingRejectsAmbiguousCaseInsensitiveFallback() {
        MigrationContext context = MigrationContext.builder()
                .destDbType("HIGHGO")
                .destTable("quoted_identifiers")
                .ignoreDup(true)
                .primaryKeyColumns(Arrays.asList("CODE"))
                .columnMappings(Arrays.asList(
                        mapping("Code", "VARCHAR"),
                        mapping("code", "VARCHAR")))
                .build();

        SQLException exception = assertThrows(SQLException.class,
                () -> new BatchWriter().writeBatch(mock(Connection.class), context,
                        Arrays.<Object[]>asList(new Object[] {"upper", "lower"})));

        assertTrue(exception.getMessage().contains("大小写歧义"), exception.getMessage());
    }

    @Test
    void highGoAddBatchCastsWhitelistedNativeStringTypes() throws Exception {
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        MigrationContext context = MigrationContext.builder()
                .destDbType("HIGHGO")
                .destSchema("public")
                .destTable("native_records")
                .columnMappings(Arrays.asList(
                        mapping("json_value", "JSON"),
                        mapping("jsonb_value", "jsonb"),
                        mapping("external_id", "UUID"),
                        mapping("xml_value", "XML"),
                        mapping("fixed_bits", "BIT ( 8 )"),
                        mapping("varying_bits", "BIT VARYING(32)"),
                        mapping("network", "INET"),
                        mapping("jsonb_values", "JSONB[]")))
                .build();
        Object[] row = {
                "{\"json\":true}", "{\"jsonb\":true}",
                "123e4567-e89b-12d3-a456-426614174000", "<root/>",
                "10101010", "1010", "192.0.2.1", "{\"{}\",\"{}\"}"
        };

        new BatchWriter().writeBatch(connection, context, Arrays.<Object[]>asList(row));

        verify(connection).prepareStatement(sql.capture());
        assertTrue(sql.getValue().contains(
                "VALUES (CAST(? AS JSON), CAST(? AS JSONB), CAST(? AS UUID), CAST(? AS XML), "
                        + "CAST(? AS BIT(8)), CAST(? AS VARBIT(32)), CAST(? AS INET), "
                        + "CAST(? AS JSONB[]))"), sql.getValue());
        for (int i = 0; i < row.length; i++) {
            verify(statement).setObject(i + 1, row[i]);
        }
        verify(statement).addBatch();
        verify(statement).executeBatch();
    }

    @Test
    void postgresCastWhitelistDoesNotEmbedUntrustedOrInvalidTypes() throws Exception {
        MigrationContext context = MigrationContext.builder()
                .destDbType("POSTGRESQL")
                .destTable("native_records")
                .columnMappings(Arrays.asList(
                        mapping("unsafe", "JSONB); DROP TABLE audit; --"),
                        mapping("ordinary", "VARCHAR(255)"),
                        mapping("zero_bits", "BIT(0)"),
                        mapping("huge_bits", "VARBIT(999999999)")))
                .build();

        String sql = buildInsertSql(new BatchWriter(), context, null);

        assertTrue(sql.contains("VALUES (?, ?, ?, ?)"), sql);
        assertFalse(sql.contains("DROP TABLE"), sql);
    }

    @Test
    void sqlServerWithoutPrimaryKeyRejectsUnstableOffsetFallback() {
        MigrationContext context = MigrationContext.builder()
                .srcDbType("SQLSERVER")
                .srcTable("source_records")
                .readBatchSize(50)
                .columnMappings(Arrays.asList(
                        MigrationContext.ColumnMapping.builder().srcColumnName("id").build()))
                .build();
        assertThrows(SQLException.class, () -> new BatchReader().readBatch(null, context, 100L));
    }

    private MigrationContext.ColumnMapping mapping(String column, String type) {
        return MigrationContext.ColumnMapping.builder()
                .destColumnName(column)
                .destTypeName(type)
                .build();
    }

    private String buildInsertSql(BatchWriter writer, MigrationContext context, Object primaryKeyBinding)
            throws Exception {
        Class<?> bindingClass = Class.forName(BatchWriter.class.getName() + "$PrimaryKeyBinding");
        Method build = BatchWriter.class.getDeclaredMethod(
                "buildInsertSQL", MigrationContext.class, bindingClass);
        build.setAccessible(true);
        return (String) build.invoke(writer, context, primaryKeyBinding);
    }

    private Object resolvePrimaryKeyBinding(BatchWriter writer, MigrationContext context) throws Exception {
        Method resolve = BatchWriter.class.getDeclaredMethod("resolvePrimaryKeyBinding", MigrationContext.class);
        resolve.setAccessible(true);
        return resolve.invoke(writer, context);
    }
}

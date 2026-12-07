package com.sqlmanager.engine.migration;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.ZoneOffset;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class BatchReaderCursorCompatibilityTest {

    @Test
    void mysqlTimestampReadsAnInstantAndRestoresOnlyExplicitOffsetCheckpoints() throws Exception {
        ResultSet rows = mock(ResultSet.class);
        Timestamp timestamp = Timestamp.from(Instant.parse("2026-11-07T12:30:00.123456Z"));
        when(rows.getTimestamp(1)).thenReturn(timestamp);
        MigrationContext.ColumnMapping mapping = MigrationContext.ColumnMapping.builder()
                .srcColumnName("occurred_at").srcTypeName("TIMESTAMP(6)")
                .srcJdbcType(Types.TIMESTAMP).build();
        assertEquals(timestamp.toInstant().atOffset(ZoneOffset.UTC),
                new BatchReader().readColumnValue(rows, 1, mapping, "MYSQL"));

        MigrationContext context = MigrationContext.builder().srcDbType("MYSQL")
                .primaryKeyColumns(Arrays.asList("occurred_at"))
                .sourceTableMeta(TableMeta.builder().columns(Arrays.asList(ColumnMeta.builder()
                        .columnName("occurred_at").jdbcType(Types.TIMESTAMP)
                        .originalTypeName("TIMESTAMP(6)").build())).build()).build();
        assertEquals(Arrays.asList(timestamp.toInstant().atOffset(ZoneOffset.UTC)),
                bind("2026-11-07T12:30:00.123456Z", context));
        InvocationTargetException legacy = assertThrows(InvocationTargetException.class,
                () -> bind("2026-11-07 12:30:00.123456", context));
        assertTrue(legacy.getCause() instanceof SQLException);
    }

    @Test
    void timeCursorV2RoundTripsNanosAndKeepsSameTimestampRowsDistinct() {
        Timestamp timestamp = Timestamp.from(Instant.ofEpochSecond(1_710_000_000L, 987_654_321));
        String first = BatchReader.formatTimeCursor(timestamp, "AAABbbAACAAABCDAAA");
        String second = BatchReader.formatTimeCursor(timestamp, "AAABbbAACAAABCDAAB");

        assertEquals("TS2|1710000000|987654321|AAABbbAACAAABCDAAA", first);
        assertTrue(BatchReader.isValidTimeCursorFormat(first));
        assertTrue(BatchReader.isValidTimeCursorFormat(second));
        assertFalse(first.equals(second));

        Object[] parsed = BatchReader.parseTimeCursor(first);
        assertEquals(timestamp.toInstant(), ((Timestamp) parsed[0]).toInstant());
        assertEquals(987_654_321, ((Timestamp) parsed[0]).getNanos());
        assertEquals("AAABbbAACAAABCDAAA", parsed[1]);
    }

    @Test
    void legacyMillisecondTimeCursorIsRecognizedButNeverResumed() {
        String legacy = "TS|1710000000123|AAABbbAACAAABCDAAA";

        assertFalse(BatchReader.isValidTimeCursorFormat(legacy));
        assertEquals(null, BatchReader.parseTimeCursor(legacy));
        assertFalse(BatchReader.isValidTimeCursorFormat("TS2|1710000000|1000000000|rowid"));
        assertFalse(BatchReader.isValidTimeCursorFormat("TS2|1710000000|123456789|"));
    }

    @Test
    void postgresTimestampWithTimeZoneUsesTheTypedJdbc42Value() throws Exception {
        ResultSet resultSet = mock(ResultSet.class);
        OffsetDateTime source = OffsetDateTime.parse("2024-01-02T03:04:05.123456+05:30");
        when(resultSet.getObject(1, OffsetDateTime.class)).thenReturn(source);
        MigrationContext.ColumnMapping mapping = MigrationContext.ColumnMapping.builder()
                .srcTypeName("timestamptz")
                .srcJdbcType(Types.TIMESTAMP)
                .build();

        Object value = new BatchReader().readColumnValue(resultSet, 1, mapping, "POSTGRESQL");

        assertEquals(source, value);
        verify(resultSet).getObject(1, OffsetDateTime.class);
    }

    @Test
    void postgresTimestampFallbackPreservesInstantAndNanosAtUtc() throws Exception {
        ResultSet resultSet = mock(ResultSet.class);
        Timestamp source = Timestamp.from(Instant.parse("2024-01-01T21:34:05.123456789Z"));
        when(resultSet.getObject(1, OffsetDateTime.class))
                .thenThrow(new java.sql.SQLFeatureNotSupportedException("typed getObject unavailable"));
        when(resultSet.getObject(1)).thenReturn(source);
        MigrationContext.ColumnMapping mapping = MigrationContext.ColumnMapping.builder()
                .srcTypeName("timestamp(6) with time zone")
                .srcJdbcType(Types.TIMESTAMP)
                .build();

        Object value = new BatchReader().readColumnValue(resultSet, 1, mapping, "HIGHGO");

        assertEquals(source.toInstant().atOffset(ZoneOffset.UTC), value);
        assertEquals(123_456_789, ((OffsetDateTime) value).getNano());
    }

    @Test
    void postgresTimeWithTimeZoneUsesOffsetTime() throws Exception {
        ResultSet resultSet = mock(ResultSet.class);
        OffsetTime source = OffsetTime.parse("03:04:05.123456+05:30");
        when(resultSet.getObject(1, OffsetTime.class)).thenReturn(source);
        MigrationContext.ColumnMapping mapping = MigrationContext.ColumnMapping.builder()
                .srcTypeName("timetz")
                .srcJdbcType(Types.TIME)
                .build();

        assertEquals(source, new BatchReader().readColumnValue(resultSet, 1, mapping, "POSTGRESQL"));
    }

    @Test
    void primaryKeyCheckpointReusesTheTypedValueAlreadyReadForTheRow() throws Exception {
        OffsetDateTime source = OffsetDateTime.parse("2024-01-02T03:04:05.123456Z");
        MigrationContext context = MigrationContext.builder()
                .primaryKeyColumns(Arrays.asList("occurred_at"))
                .columnMappings(Arrays.asList(MigrationContext.ColumnMapping.builder()
                        .srcColumnName("occurred_at")
                        .srcTypeName("timestamptz")
                        .build()))
                .build();

        Object checkpoint = new BatchReader().primaryKeyValueFromRow(
                new Object[] {source}, context, 0);

        assertTrue(checkpoint == source);
    }

    @Test
    void ambiguousCaseFoldedPrimaryKeyMappingFailsClosed() {
        MigrationContext context = MigrationContext.builder()
                .primaryKeyColumns(Arrays.asList("CODE"))
                .columnMappings(Arrays.asList(
                        MigrationContext.ColumnMapping.builder().srcColumnName("Code").build(),
                        MigrationContext.ColumnMapping.builder().srcColumnName("code").build()))
                .build();

        SQLException failure = assertThrows(SQLException.class,
                () -> new BatchReader().primaryKeyValueFromRow(
                        new Object[] {"first", "second"}, context, 0));

        assertTrue(failure.getMessage().contains("匹配多个"), failure.getMessage());
    }

    @Test
    void sqlServerCompositeCursorUsesLexicographicSqlAndMatchingBindingOrder() throws Exception {
        MigrationContext twoColumns = contextFor("tenant_id", "folder_id");
        String twoColumnSql = buildReadSql(twoColumns, new Object[] {"tenant-a", "folder-b"});
        assertTrue(twoColumnSql.contains("(([tenant_id] > ?) OR ([tenant_id] = ? AND [folder_id] > ?))"));
        assertEquals(Arrays.asList("tenant-a", "tenant-a", "folder-b"),
                bind(new Object[] {"tenant-a", "folder-b"}, twoColumns));

        MigrationContext threeColumns = contextFor("tenant_id", "folder_id", "document_id");
        String threeColumnSql = buildReadSql(threeColumns, new Object[] {"tenant-a", "folder-b", "document-c"});
        assertTrue(threeColumnSql.contains("(([tenant_id] > ?) OR ([tenant_id] = ? AND [folder_id] > ?)"
                + " OR ([tenant_id] = ? AND [folder_id] = ? AND [document_id] > ?))"));
        assertEquals(Arrays.asList("tenant-a", "tenant-a", "folder-b", "tenant-a", "folder-b", "document-c"),
                bind(new Object[] {"tenant-a", "folder-b", "document-c"}, threeColumns));
    }

    @Test
    void postgresFamilyUuidCheckpointRestoresNativeUuidAfterRestart() throws Exception {
        UUID checkpoint = UUID.fromString("01994b2a-e400-7c7f-a751-ea7d45745590");

        for (String dbType : Arrays.asList("POSTGRESQL", "HIGHGO")) {
            MigrationContext context = nativePkContext(dbType,
                    ColumnMeta.builder().columnName("id").jdbcType(Types.OTHER)
                            .originalTypeName("uuid").build());

            List<Object> bound = bind(checkpoint.toString(), context);

            assertEquals(1, bound.size());
            assertEquals(checkpoint, bound.get(0));
            assertTrue(bound.get(0) instanceof UUID);
        }
    }

    @Test
    void postgresNativeOffsetTemporalCheckpointsRestoreJdbc42Values() throws Exception {
        MigrationContext context = nativePkContext("POSTGRESQL",
                ColumnMeta.builder().columnName("recorded_at").jdbcType(Types.OTHER)
                        .originalTypeName("timestamp(6) with time zone").build(),
                ColumnMeta.builder().columnName("local_key").jdbcType(Types.OTHER)
                        .originalTypeName("timetz").build());

        List<Object> bound = bind(
                "2026-09-11 10:20:30.123456+08|10:20:30.123456+0800", context);

        assertEquals(Arrays.asList(
                OffsetDateTime.parse("2026-09-11T10:20:30.123456+08:00"),
                OffsetTime.parse("10:20:30.123456+08:00")), bound);
    }

    @Test
    void postgresNativeCheckpointCorruptionFailsClosedInsteadOfBindingVarchar() {
        MigrationContext uuidContext = nativePkContext("HIGHGO",
                ColumnMeta.builder().columnName("id").jdbcType(Types.OTHER)
                        .originalTypeName("UUID").build());
        MigrationContext timestampContext = nativePkContext("POSTGRESQL",
                ColumnMeta.builder().columnName("recorded_at").jdbcType(Types.OTHER)
                        .originalTypeName("TIMESTAMPTZ").build());

        InvocationTargetException uuidError = assertThrows(InvocationTargetException.class,
                () -> bind("1-1-1-1-1", uuidContext));
        InvocationTargetException timestampError = assertThrows(InvocationTargetException.class,
                () -> bind("2026-09-11 10:20:30.123456", timestampContext));

        assertTrue(uuidError.getCause() instanceof SQLException);
        assertTrue(uuidError.getCause().getMessage().contains("UUID"));
        assertTrue(timestampError.getCause() instanceof SQLException);
        assertTrue(timestampError.getCause().getMessage().contains("UTC 偏移量"));
    }

    @Test
    void sourcesWithoutPrimaryKeyFailBeforeAnyUnstableOffsetRead() {
        for (String dbType : Arrays.asList("MYSQL", "POSTGRESQL", "HIGHGO", "SQLSERVER", "UNKNOWN")) {
            MigrationContext context = MigrationContext.builder()
                    .srcDbType(dbType)
                    .srcTable("source_records")
                    .readBatchSize(50)
                    .columnMappings(Arrays.asList(
                            MigrationContext.ColumnMapping.builder().srcColumnName("id").build()))
                    .build();
            Connection connection = mock(Connection.class);

            SQLException error = assertThrows(SQLException.class,
                    () -> new BatchReader().readBatch(connection, context, null));

            assertTrue(error.getMessage().contains("无主键表"), error.getMessage());
            assertTrue(error.getMessage().contains("稳定物理游标"), error.getMessage());
            assertTrue(error.getMessage().contains("结构迁移"), error.getMessage());
            verifyNoInteractions(connection);
        }
    }

    @Test
    void oracleFamilyIndexedTimeFieldWithoutBoundsUsesRowidAndKeepsNullRows() throws Exception {
        for (String dbType : Arrays.asList("ORACLE", "DAMENG")) {
            BatchReader reader = new BatchReader();
            MigrationContext context = indexedTimeContext(dbType, null, null);
            Connection connection = mock(Connection.class);
            PreparedStatement statement = mock(PreparedStatement.class);
            ResultSet rows = mock(ResultSet.class);
            ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
            when(connection.prepareStatement(anyString())).thenReturn(statement);
            when(statement.executeQuery()).thenReturn(rows);
            when(rows.next()).thenReturn(false);

            reader.readBatch(connection, context, null);

            verify(connection).prepareStatement(sql.capture());
            assertTrue(sql.getValue().contains("ROWID row_id__"), sql.getValue());
            assertTrue(sql.getValue().contains("ORDER BY ROWID"), sql.getValue());
            assertFalse(sql.getValue().contains("time_val__"), sql.getValue());
            assertFalse(sql.getValue().contains("IS NOT NULL"), sql.getValue());
        }
    }

    @Test
    void oracleFamilyWithoutPrimaryKeyRejectsLegacyNumericOffsetCheckpoint() {
        for (String dbType : Arrays.asList("ORACLE", "DAMENG")) {
            for (Object checkpoint : Arrays.asList(100L, "100")) {
                MigrationContext context = indexedTimeContext(dbType, null, null);
                Connection connection = mock(Connection.class);

                SQLException error = assertThrows(SQLException.class,
                        () -> new BatchReader().readBatch(connection, context, checkpoint));

                assertTrue(error.getMessage().contains("旧 OFFSET 数字断点"), error.getMessage());
                assertTrue(error.getMessage().contains("ROWID"), error.getMessage());
                assertTrue(error.getMessage().contains("清除任务断点"), error.getMessage());
                verifyNoInteractions(connection);
            }
        }
    }

    @Test
    void oracleFamilyCountWithOnlyTimeFieldIncludesNullRows() throws Exception {
        for (String dbType : Arrays.asList("ORACLE", "DAMENG")) {
            BatchReader reader = new BatchReader();
            MigrationContext context = indexedTimeContext(dbType, null, null);
            Connection connection = mock(Connection.class);
            Statement statement = mock(Statement.class);
            ResultSet rows = mock(ResultSet.class);
            ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
            when(connection.createStatement()).thenReturn(statement);
            when(statement.executeQuery(anyString())).thenReturn(rows);
            when(rows.next()).thenReturn(true);
            when(rows.getLong(1)).thenReturn(2L);

            assertEquals(2L, reader.countTotalRows(connection, context));

            verify(statement).executeQuery(sql.capture());
            assertFalse(sql.getValue().contains("IS NOT NULL"), sql.getValue());
            assertFalse(sql.getValue().contains(" WHERE "), sql.getValue());
        }
    }

    @Test
    void oracleIndexedTimeCursorStillAppliesAConfiguredBoundary() throws Exception {
        BatchReader reader = new BatchReader();
        MigrationContext context = indexedTimeContext("ORACLE", "2024-01-01 00:00:00", null);
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet rows = mock(ResultSet.class);
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(rows);
        when(rows.next()).thenReturn(false);

        reader.readBatch(connection, context, null);

        verify(connection).prepareStatement(sql.capture());
        assertTrue(sql.getValue().contains("time_val__"), sql.getValue());
        assertTrue(sql.getValue().contains(
                "CREATED_AT >= TO_DATE('2024-01-01 00:00:00','YYYY-MM-DD HH24:MI:SS')"), sql.getValue());
        assertTrue(sql.getValue().contains("\"CREATED_AT\" IS NOT NULL"), sql.getValue());
        assertTrue(sql.getValue().contains("ORDER BY \"CREATED_AT\", ROWID"), sql.getValue());
        assertTrue(sql.getValue().indexOf("ORDER BY \"CREATED_AT\", ROWID")
                < sql.getValue().lastIndexOf(") WHERE ROWNUM <="), sql.getValue());
    }

    @Test
    void unboundedLegacyTimeCheckpointFailsClosedInsteadOfChangingCursorOrder() {
        MigrationContext context = indexedTimeContext("ORACLE", null, null);

        SQLException error = assertThrows(SQLException.class,
                () -> new BatchReader().readBatch(mock(Connection.class), context,
                        "TS2|1710000000|123456789|AAABbbAACAAABCDAAA"));

        assertTrue(error.getMessage().contains("清除任务断点"), error.getMessage());
    }

    private String buildReadSql(MigrationContext context, Object lastPk) throws Exception {
        Method method = BatchReader.class.getDeclaredMethod("buildReadSQL", MigrationContext.class, Object.class);
        method.setAccessible(true);
        return (String) method.invoke(new BatchReader(), context, lastPk);
    }

    private List<Object> bind(Object checkpoint, MigrationContext context) throws Exception {
        List<Object> values = new ArrayList<>();
        InvocationHandler handler = (proxy, method, args) -> {
            if ("setObject".equals(method.getName())) {
                values.add(args[1]);
                return null;
            }
            if ("toString".equals(method.getName())) {
                return "recording-prepared-statement";
            }
            throw new UnsupportedOperationException(method.getName());
        };
        PreparedStatement statement = (PreparedStatement) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class[] {PreparedStatement.class}, handler);
        Method method = BatchReader.class.getDeclaredMethod(
                "bindCursorParams", PreparedStatement.class, Object.class, MigrationContext.class);
        method.setAccessible(true);
        method.invoke(new BatchReader(), statement, checkpoint, context);
        return values;
    }

    private MigrationContext contextFor(String... primaryKeyColumns) {
        List<ColumnMeta> columns = new ArrayList<>();
        List<MigrationContext.ColumnMapping> mappings = new ArrayList<>();
        for (String column : primaryKeyColumns) {
            columns.add(ColumnMeta.builder().columnName(column).jdbcType(Types.VARCHAR).build());
            mappings.add(MigrationContext.ColumnMapping.builder().srcColumnName(column).build());
        }
        return MigrationContext.builder()
                .srcDbType("SQLSERVER")
                .srcTable("source_records")
                .primaryKeyColumns(Arrays.asList(primaryKeyColumns))
                .sourceTableMeta(TableMeta.builder().columns(columns).build())
                .columnMappings(mappings)
                .readBatchSize(50)
                .build();
    }

    private MigrationContext nativePkContext(String dbType, ColumnMeta... columns) {
        List<String> primaryKeyColumns = new ArrayList<>();
        List<MigrationContext.ColumnMapping> mappings = new ArrayList<>();
        for (ColumnMeta column : columns) {
            primaryKeyColumns.add(column.getColumnName());
            mappings.add(MigrationContext.ColumnMapping.builder()
                    .srcColumnName(column.getColumnName()).build());
        }
        return MigrationContext.builder()
                .srcDbType(dbType)
                .srcTable("source_records")
                .primaryKeyColumns(primaryKeyColumns)
                .sourceTableMeta(TableMeta.builder().columns(Arrays.asList(columns)).build())
                .columnMappings(mappings)
                .readBatchSize(50)
                .build();
    }

    private MigrationContext indexedTimeContext(String dbType, String start, String end) {
        return MigrationContext.builder()
                .srcDbType(dbType)
                .srcSchema("APP")
                .srcTable("SOURCE_RECORDS")
                .timeField("CREATED_AT")
                .timeStart(start)
                .timeEnd(end)
                .timeCursorIndexed(true)
                .timeCursorIndexName("IDX_SOURCE_CREATED_AT")
                .columnMappings(Arrays.asList(
                        MigrationContext.ColumnMapping.builder().srcColumnName("ID").build()))
                .readBatchSize(50)
                .build();
    }
}

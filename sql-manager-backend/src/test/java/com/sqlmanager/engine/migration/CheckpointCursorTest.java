package com.sqlmanager.engine.migration;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CheckpointCursorTest {

    @Test
    void escapedCompositeCheckpointRoundTripsPipesAndBackslashes() throws Exception {
        Object[] original = {"left|right", "path\\segment", "", "\\|"};

        String serialized = serialize(original);

        assertArrayEquals(new String[] {"left|right", "path\\segment", "", "\\|"},
                CheckpointManager.splitPkValues(serialized));
    }

    @Test
    void legacyCompositeCheckpointKeepsEmptySegments() {
        assertArrayEquals(new String[] {"", "middle", "", ""},
                CheckpointManager.splitPkValues("|middle||"));
        assertArrayEquals(new String[] {"first", "second"},
                CheckpointManager.splitPkValues("first|second"));
    }

    @Test
    void singleStringPrimaryKeyWithPipeBindsAsOneValue() throws Exception {
        String checkpoint = "customer|west\\archive";

        assertEquals(checkpoint, serialize(checkpoint));
        assertEquals(Arrays.asList(checkpoint), bind(checkpoint, contextFor("id")));
    }

    @Test
    void escapedCompositeCheckpointBindsRestoredValues() throws Exception {
        String checkpoint = serialize(new Object[] {"tenant|alpha", "folder\\2026"});

        assertEquals(Arrays.asList("tenant|alpha", "folder\\2026"),
                bind(checkpoint, contextFor("tenant_id", "folder_id")));
    }

    @Test
    void emptyStringPrimaryKeyRemainsAnEmptyStringCursor() throws Exception {
        assertEquals(Arrays.asList(""), bind("", contextFor("id")));
    }

    @Test
    void compositeStringPrimaryKeyPreservesEmptyComponents() throws Exception {
        String checkpoint = serialize(new Object[] {"", "tenant"});

        assertEquals(Arrays.asList("", "tenant"),
                bind(checkpoint, contextFor("region", "tenant_id")));
    }

    @Test
    void emptyNonCharacterPrimaryKeyCheckpointFailsClosed() {
        InvocationTargetException failure = assertThrows(InvocationTargetException.class,
                () -> bind("", contextForType("id", Types.BIGINT)));

        assertTrue(failure.getCause() instanceof SQLException);
        assertTrue(failure.getCause().getMessage().contains("非字符主键断点为空"));
    }

    @Test
    void binaryPrimaryKeyUsesReversibleBase64AcrossRestart() throws Exception {
        byte[] original = new byte[] {0, 1, 2, (byte) 0xff};
        String checkpoint = serialize(original);

        assertTrue(checkpoint.startsWith(CheckpointManager.BINARY_CHECKPOINT_PREFIX));
        Object restored = bind(checkpoint, contextForType("id", Types.VARBINARY)).get(0);
        assertTrue(restored instanceof byte[]);
        assertArrayEquals(original, (byte[]) restored);
    }

    @Test
    void compositeBinaryAndStringCheckpointRoundTrips() throws Exception {
        byte[] original = new byte[] {9, 8, 7};
        String checkpoint = serialize(new Object[] {original, "tenant|west"});
        MigrationContext context = contextForTypes(
                new String[] {"binary_id", "tenant_id"},
                new int[] {Types.BINARY, Types.VARCHAR});

        List<Object> restored = bind(checkpoint, context);

        assertArrayEquals(original, (byte[]) restored.get(0));
        assertEquals("tenant|west", restored.get(1));
    }

    @Test
    void legacyBinaryObjectIdentityCheckpointFailsClosed() {
        InvocationTargetException failure = assertThrows(InvocationTargetException.class,
                () -> bind("[B@1a2b3c", contextForType("id", Types.VARBINARY)));

        assertTrue(failure.getCause() instanceof SQLException);
        assertTrue(failure.getCause().getMessage().contains("旧版 Java 对象标识"));
    }

    @Test
    void timeCursorFormatRemainsDistinctFromPrimaryKeyCheckpointParsing() throws Exception {
        String cursor = "TS2|1710000000|123456789|AAABbbAACAAABCDAAA";

        assertEquals(cursor, serialize(cursor));
        assertTrue(BatchReader.isValidTimeCursorFormat(cursor));
        assertFalse(BatchReader.isValidTimeCursorFormat("TS|1710000000123|AAABbbAACAAABCDAAA"));
        assertFalse(BatchReader.isValidTimeCursorFormat("TS|not-a-timestamp|rowid"));
        assertFalse(BatchReader.isValidTimeCursorFormat("TS|1710000000123|"));
        assertFalse(BatchReader.isValidTimeCursorFormat("customer|west"));
    }

    @Test
    void mysqlDateTimeRoundTripsFromReadBatchThroughPersistedCursorToJdbc() throws Exception {
        MigrationContext context = mysqlDateTimeContext("DATETIME(6)");
        Connection connection = mock(Connection.class);
        PreparedStatement query = mock(PreparedStatement.class);
        ResultSet rows = mock(ResultSet.class);
        when(connection.prepareStatement(anyString())).thenReturn(query);
        when(query.executeQuery()).thenReturn(rows);
        when(rows.next()).thenReturn(true, false, false);
        LocalDateTime key = LocalDateTime.of(2026, 12, 19, 15, 30, 45, 123456000);
        when(rows.getObject(1)).thenReturn(key);

        BatchReader.BatchResult first = new BatchReader().readBatch(connection, context, null);
        String checkpoint = serialize(first.getLastPkValue());
        assertEquals("2026-12-19T15:30:45.123456", checkpoint);
        new BatchReader().readBatch(connection, context, checkpoint);

        ArgumentCaptor<Object> bound = ArgumentCaptor.forClass(Object.class);
        verify(query).setObject(eq(1), bound.capture());
        assertEquals(key, bound.getValue());
    }

    @Test
    void mysqlDateTimeAcceptsLegacyTimestampAndShortLocalDateTime() throws Exception {
        MigrationContext context = mysqlDateTimeContext("DATETIME");
        Timestamp old = Timestamp.valueOf("2026-12-19 15:30:45.123456");
        assertEquals(Arrays.asList(old.toLocalDateTime()), bind(serialize(old), context));
        assertEquals(Arrays.asList(LocalDateTime.of(2026, 12, 19, 15, 30)),
                bind("2026-12-19 15:30:00", context));
        for (String text : Arrays.asList("2026-12-19T15:30", "2026-12-19T15:30:01",
                "2024-02-29T00:00:00.001", "2026-03-08T02:30:00.000001")) {
            LocalDateTime value = LocalDateTime.parse(text);
            assertEquals(Arrays.asList(value), bind(serialize(value), context));
        }
    }

    @Test
    void mysqlCompositeCursorRestoresEscapedTextAndAdjacentMicrosecondsInOrder() throws Exception {
        MigrationContext context = contextForTypes(new String[] {"tenant", "event_time", "seq"},
                new int[] {Types.VARCHAR, Types.TIMESTAMP, Types.INTEGER});
        context.setSrcDbType("MYSQL");
        context.getSourceTableMeta().getColumns().get(1).setOriginalTypeName("datetime(6)");
        LocalDateTime first = LocalDateTime.parse("2026-12-19T15:30:45.123456");
        for (LocalDateTime value : Arrays.asList(first, first.plusNanos(1000))) {
            Object[] key = {"tenant|west\\archive", value, 42L};
            assertEquals(Arrays.asList(key), bind(serialize(key), context));
        }
        InvocationTargetException invalid = assertThrows(InvocationTargetException.class,
                () -> bind("tenant|2026-12-19T15:30:45.123456Z|42", context));
        assertTrue(invalid.getCause() instanceof SQLException);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "bogus", "2026-12-19", "2026-12-19 garbage", "2026-12-19T",
            "2026-02-29T15:30:45", "2026-02-29 15:30:45", "2026-12-19T24:00:00",
            "2026-12-19 15:60:00", "2026-12-19T15:30:45.", "2026-12-19T15:30:45.1234567",
            "2026-12-19T15:30:45.123456Z", "2026-12-19 15:30:45+08:00",
            "2026-12-19T15:30:45.123456junk", "2026-12-19 15:30:45.123456 ", "0000-01-01T00:00"})
    void mysqlDateTimeRejectsInvalidCheckpointsBeforeExecutingQuery(String checkpoint) throws Exception {
        Connection connection = mock(Connection.class);
        PreparedStatement query = mock(PreparedStatement.class);
        when(connection.prepareStatement(anyString())).thenReturn(query);
        when(query.executeQuery()).thenReturn(mock(ResultSet.class));
        assertThrows(SQLException.class, () -> new BatchReader().readBatch(connection,
                mysqlDateTimeContext("DATETIME(6)"), checkpoint));
        verify(query, never()).executeQuery();
    }

    @Test
    void otherDatetimeDialectsKeepTimestampPrecisionAndMysqlDateStillAcceptsDateOnly() throws Exception {
        MigrationContext context = mysqlDateTimeContext("DATETIME");
        context.setSrcDbType("SQLSERVER");
        String timestamp = "2026-12-19 15:30:45.1234567";
        assertEquals(Arrays.asList(Timestamp.valueOf(timestamp)), bind(timestamp, context));
        MigrationContext date = contextForType("id", Types.DATE);
        date.setSrcDbType("MYSQL");
        date.getSourceTableMeta().getColumns().get(0).setOriginalTypeName("DATE");
        assertEquals(Arrays.asList(Timestamp.valueOf("2026-12-19 00:00:00")), bind("2026-12-19", date));
    }

    @Test
    void mysqlDateTimeITRequiresTheExactRunningContainerAndLoopbackMapping() throws Exception {
        String name = "df28-mysql-test";
        String port = "55128";
        String inspect = "/df28-mysql-test true host42 {\"3306/tcp\":[{\"HostIp\":\"127.0.0.1\","
                + "\"HostPort\":\"55128\"}],\"33060/tcp\":null}";
        MySqlDateTimeCheckpointIT.validateTarget(name, port);
        assertEquals("host42", MySqlDateTimeCheckpointIT.checkedHostname(name, port, inspect));
        assertThrows(AssertionError.class, () -> MySqlDateTimeCheckpointIT.validateTarget("mysql", port));
        assertThrows(AssertionError.class, () -> MySqlDateTimeCheckpointIT.validateTarget(name, "3306"));
        assertThrows(AssertionError.class, () -> MySqlDateTimeCheckpointIT.validateTarget(name, "55128/db"));
        for (String bad : Arrays.asList(inspect.replace(name, "df28-other"), inspect.replace("true", "false"),
                inspect.replace(port, "55129"), inspect.replace("127.0.0.1", "0.0.0.0"),
                inspect.replace("null", "[{\"HostIp\":\"0.0.0.0\",\"HostPort\":\"55129\"}]"))) {
            assertThrows(AssertionError.class, () -> MySqlDateTimeCheckpointIT.checkedHostname(name, port, bad));
        }
    }

    private MigrationContext mysqlDateTimeContext(String type) {
        MigrationContext context = contextForType("event_time", Types.TIMESTAMP);
        context.setSrcDbType("MYSQL");
        context.setSrcTable("events");
        context.setReadBatchSize(1);
        context.setColumnMappings(Arrays.asList(MigrationContext.ColumnMapping.builder()
                .srcColumnName("event_time").srcTypeName(type).srcJdbcType(Types.TIMESTAMP).build()));
        context.getSourceTableMeta().getColumns().get(0).setOriginalTypeName(type);
        return context;
    }

    private String serialize(Object value) throws Exception {
        Method method = CheckpointManager.class.getDeclaredMethod("serializePk", Object.class);
        method.setAccessible(true);
        return (String) method.invoke(new CheckpointManager(), value);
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
        for (String column : primaryKeyColumns) {
            columns.add(ColumnMeta.builder()
                    .columnName(column)
                    .jdbcType(Types.VARCHAR)
                    .build());
        }
        return MigrationContext.builder()
                .srcDbType("POSTGRESQL")
                .primaryKeyColumns(Arrays.asList(primaryKeyColumns))
                .sourceTableMeta(TableMeta.builder().columns(columns).build())
                .build();
    }

    private MigrationContext contextForType(String primaryKeyColumn, int jdbcType) {
        return contextForTypes(new String[] {primaryKeyColumn}, new int[] {jdbcType});
    }

    private MigrationContext contextForTypes(String[] primaryKeyColumns, int[] jdbcTypes) {
        List<ColumnMeta> columns = new ArrayList<>();
        for (int i = 0; i < primaryKeyColumns.length; i++) {
            columns.add(ColumnMeta.builder()
                    .columnName(primaryKeyColumns[i])
                    .jdbcType(jdbcTypes[i])
                    .build());
        }
        return MigrationContext.builder()
                .srcDbType("POSTGRESQL")
                .primaryKeyColumns(Arrays.asList(primaryKeyColumns))
                .sourceTableMeta(TableMeta.builder()
                        .columns(columns)
                        .build())
                .build();
    }
}

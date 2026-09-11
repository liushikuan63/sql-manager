package com.sqlmanager.engine.migration;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

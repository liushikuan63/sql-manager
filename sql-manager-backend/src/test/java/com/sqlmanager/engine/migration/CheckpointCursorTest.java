package com.sqlmanager.engine.migration;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.PreparedStatement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
    void timeCursorFormatRemainsDistinctFromPrimaryKeyCheckpointParsing() throws Exception {
        String cursor = "TS|1710000000123|AAABbbAACAAABCDAAA";

        assertEquals(cursor, serialize(cursor));
        assertTrue(BatchReader.isValidTimeCursorFormat(cursor));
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
}

package com.sqlmanager.engine.migration;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BatchReaderCursorCompatibilityTest {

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
    void legacyMillisecondTimeCursorRemainsExplicitlyReadable() {
        String legacy = "TS|1710000000123|AAABbbAACAAABCDAAA";

        assertTrue(BatchReader.isValidTimeCursorFormat(legacy));
        Object[] parsed = BatchReader.parseTimeCursor(legacy);
        assertEquals(1_710_000_000_123L, ((Timestamp) parsed[0]).getTime());
        assertEquals("AAABbbAACAAABCDAAA", parsed[1]);
        assertFalse(BatchReader.isValidTimeCursorFormat("TS2|1710000000|1000000000|rowid"));
        assertFalse(BatchReader.isValidTimeCursorFormat("TS2|1710000000|123456789|"));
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
    void sqlServerWithoutPrimaryKeyFailsBeforeAnyUnstableOffsetRead() {
        MigrationContext context = MigrationContext.builder()
                .srcDbType("SQLSERVER")
                .srcTable("source_records")
                .readBatchSize(50)
                .columnMappings(Arrays.asList(
                        MigrationContext.ColumnMapping.builder().srcColumnName("id").build()))
                .build();

        SQLException error = assertThrows(SQLException.class,
                () -> new BatchReader().readBatch(null, context, null));
        assertTrue(error.getMessage().contains("无主键表"));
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
}

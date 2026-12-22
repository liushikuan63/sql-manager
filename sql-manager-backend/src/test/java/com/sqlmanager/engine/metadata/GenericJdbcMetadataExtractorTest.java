package com.sqlmanager.engine.metadata;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.IndexMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GenericJdbcMetadataExtractorTest {

    @Test
    void postgresqlExtractorBuildsReusableStandardMetadataModel() {
        PostgreSQLMetadataExtractor extractor = new PostgreSQLMetadataExtractor();
        Connection connection = connection("warehouse", "public", metadata(null));

        TableMeta table = extractor.extractFullTable(connection, "public", "orders");

        assertEquals("public", table.getSchemaName());
        assertEquals("orders", table.getTableName());
        assertEquals("订单数据", table.getComment());
        assertEquals(Arrays.asList("tenant_id", "id"), table.getPrimaryKey().getColumnNames());
        assertEquals("PK_orders", table.getPrimaryKey().getConstraintName());

        List<ColumnMeta> columns = table.getColumns();
        assertEquals(Arrays.asList("tenant_id", "id", "code", "created_at"), columnNames(columns));
        assertTrue(columns.get(0).isPrimaryKey());
        assertTrue(columns.get(1).isAutoIncrement());
        assertFalse(columns.get(1).isNullable());
        assertEquals("int4", columns.get(1).getOriginalTypeName());
        assertNull(columns.get(1).getPrecision());
        assertNull(columns.get(3).getPrecision());
        assertEquals(Integer.valueOf(6), columns.get(3).getScale());
        assertEquals("VARCHAR", columns.get(2).getBridgeType());
        assertEquals(Integer.valueOf(32), columns.get(2).getCharMaxLength());
        assertEquals("N/A", columns.get(2).getDefaultValue());

        assertEquals(2, table.getIndexes().size());
        IndexMeta normalIndex = table.getIndexes().get(0);
        assertEquals("IX_orders_created", normalIndex.getIndexName());
        assertFalse(normalIndex.isUnique());
        assertEquals(Collections.singletonList("DESC"), normalIndex.getSortOrders());
        IndexMeta uniqueIndex = table.getIndexes().get(1);
        assertEquals("UX_orders_code", uniqueIndex.getIndexName());
        assertTrue(uniqueIndex.isUnique());
        assertEquals(Collections.singletonList("code"), uniqueIndex.getColumnNames());
    }

    @ParameterizedTest
    @CsvSource({"time,TIME,0", "timetz,TIME,3", "timetz,TIME_WITH_TIMEZONE,2", "timestamp,TIMESTAMP,3",
            "timestamptz,TIMESTAMP,5", "timestamptz,TIMESTAMP_WITH_TIMEZONE,6"})
    void onlyPostgresKeepsTemporalFractionalSeconds(String type, java.sql.JDBCType jdbcType, int digits) {
        DatabaseMetaData md = (DatabaseMetaData) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class[] {DatabaseMetaData.class}, (proxy, method, args) -> {
                    if ("getPrimaryKeys".equals(method.getName())) return resultSet(Collections.emptyList());
                    if ("getColumns".equals(method.getName())) return resultSet(Collections.singletonList(row(
                            "TABLE_CAT", "warehouse", "TABLE_SCHEM", "public", "TABLE_NAME", "orders", "COLUMN_NAME", "created_at",
                            "DATA_TYPE", jdbcType.getVendorTypeNumber(), "TYPE_NAME", type, "COLUMN_SIZE", 29, "DECIMAL_DIGITS", digits)));
                    return defaultValue(method.getReturnType());
                });
        Connection db = connection("warehouse", "public", md);
        ColumnMeta pg = new PostgreSQLMetadataExtractor().extractColumns(db, "public", "orders").get(0);
        assertEquals(type, pg.getOriginalTypeName());
        assertNull(pg.getPrecision(), "COLUMN_SIZE is a display width, not temporal precision");
        assertEquals(Integer.valueOf(digits), pg.getScale());
        ColumnMeta sqlServer = new SQLServerMetadataExtractor().extractColumns(db, "public", "orders").get(0);
        assertNull(sqlServer.getScale());
        assertNull(sqlServer.getPrecision());
    }

    @Test
    void usesTheDriverEscapeForLiteralsAndDoesNotAssumeBackslash() {
        assertEquals("rate!!!_!%", JdbcMetadataIdentifiers.pattern("rate!_%", "!"));
        assertEquals("rate_%", JdbcMetadataIdentifiers.pattern("rate_%", ""));
        assertNull(JdbcMetadataIdentifiers.pattern(null, "!"));
    }

    @Test
    void sqlServerExtractorPassesConnectionCatalogToStandardMetadataApi() {
        AtomicReference<String> catalogArgument = new AtomicReference<>();
        SQLServerMetadataExtractor extractor = new SQLServerMetadataExtractor();
        Connection connection = connection("migration_db", "dbo", metadata(catalogArgument));

        List<TableMeta> tables = extractor.extractTables(connection, "dbo");

        assertEquals("migration_db", catalogArgument.get());
        assertEquals(1, tables.size());
        assertEquals("dbo", tables.get(0).getSchemaName());
        assertEquals("orders", tables.get(0).getTableName());
    }

    @Test
    void factoryRegistersPostgresqlAndSqlServerWithoutPretendingDamengIsPresent() throws Exception {
        PostgreSQLMetadataExtractor postgresql = new PostgreSQLMetadataExtractor();
        SQLServerMetadataExtractor sqlServer = new SQLServerMetadataExtractor();
        MetadataExtractorFactory factory = new MetadataExtractorFactory();
        setField(factory, "extractors", Arrays.<MetadataExtractor>asList(postgresql, sqlServer));

        factory.init();

        assertTrue(factory.isSupported("postgresql"));
        assertTrue(factory.isSupported("SQLSERVER"));
        assertFalse(factory.isSupported("DAMENG"));
        assertSame(postgresql, factory.getExtractor("POSTGRESQL"));
        assertSame(sqlServer, factory.getExtractor("sqlserver"));
        assertEquals("DAMENG", new DamengMetadataExtractor().getDbType());
    }

    private List<String> columnNames(List<ColumnMeta> columns) {
        List<String> names = new ArrayList<>();
        for (ColumnMeta column : columns) {
            names.add(column.getColumnName());
        }
        return names;
    }

    private void setField(Object target, String fieldName, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(target, value);
    }

    private Connection connection(String catalog, String schema, DatabaseMetaData metadata) {
        InvocationHandler handler = (proxy, method, args) -> {
            if ("getMetaData".equals(method.getName())) {
                return metadata;
            }
            if ("getCatalog".equals(method.getName())) {
                return catalog;
            }
            if ("getSchema".equals(method.getName())) {
                return schema;
            }
            if ("close".equals(method.getName())) {
                return null;
            }
            if ("toString".equals(method.getName())) {
                return "metadata-test-connection";
            }
            return defaultValue(method.getReturnType());
        };
        return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class[] {Connection.class}, handler);
    }

    private DatabaseMetaData metadata(AtomicReference<String> catalogArgument) {
        InvocationHandler handler = (proxy, method, args) -> {
            if ("getTables".equals(method.getName())) {
                if (catalogArgument != null) {
                    catalogArgument.set((String) args[0]);
                }
                return resultSet(Collections.singletonList(row(
                        "TABLE_CAT", args[0],
                        "TABLE_SCHEM", "dbo".equals(args[1]) ? "dbo" : "public",
                        "TABLE_NAME", "orders",
                        "REMARKS", "订单数据")));
            }
            if ("getColumns".equals(method.getName())) {
                return resultSet(Arrays.asList(
                        row("TABLE_NAME", "orders", "TABLE_SCHEM", "public", "COLUMN_NAME", "created_at", "DATA_TYPE", Types.TIMESTAMP, "TYPE_NAME", "timestamp",
                                "COLUMN_SIZE", 29, "DECIMAL_DIGITS", 6, "IS_NULLABLE", "YES",
                                "COLUMN_DEF", null, "REMARKS", "创建时间", "IS_AUTOINCREMENT", "NO", "ORDINAL_POSITION", 4),
                        row("TABLE_NAME", "orders", "TABLE_SCHEM", "public", "COLUMN_NAME", "id", "DATA_TYPE", Types.INTEGER, "TYPE_NAME", "int4",
                                "COLUMN_SIZE", 10, "DECIMAL_DIGITS", 0, "IS_NULLABLE", "NO",
                                "COLUMN_DEF", null, "REMARKS", "主键", "IS_AUTOINCREMENT", "YES", "ORDINAL_POSITION", 2),
                        row("TABLE_NAME", "orders", "TABLE_SCHEM", "public", "COLUMN_NAME", "code", "DATA_TYPE", Types.VARCHAR, "TYPE_NAME", "varchar",
                                "COLUMN_SIZE", 32, "DECIMAL_DIGITS", null, "IS_NULLABLE", "YES",
                                "COLUMN_DEF", "N/A", "REMARKS", "订单编码", "IS_AUTOINCREMENT", "NO", "ORDINAL_POSITION", 3),
                        row("TABLE_NAME", "orderx", "TABLE_SCHEM", "public", "COLUMN_NAME", "wrong_table"),
                        row("TABLE_NAME", "orders", "TABLE_SCHEM", "other", "COLUMN_NAME", "wrong_schema"),
                        row("TABLE_NAME", "orders", "TABLE_SCHEM", "public", "COLUMN_NAME", "tenant_id", "DATA_TYPE", Types.BIGINT, "TYPE_NAME", "int8",
                                "COLUMN_SIZE", 19, "DECIMAL_DIGITS", 0, "IS_NULLABLE", "NO",
                                "COLUMN_DEF", null, "REMARKS", "租户", "IS_AUTOINCREMENT", "NO", "ORDINAL_POSITION", 1)));
            }
            if ("getPrimaryKeys".equals(method.getName())) {
                return resultSet(Arrays.asList(
                        row("COLUMN_NAME", "id", "KEY_SEQ", 2, "PK_NAME", "PK_orders"),
                        row("COLUMN_NAME", "tenant_id", "KEY_SEQ", 1, "PK_NAME", "PK_orders")));
            }
            if ("getIndexInfo".equals(method.getName())) {
                return resultSet(Arrays.asList(
                        row("TYPE", DatabaseMetaData.tableIndexOther, "INDEX_NAME", "UX_orders_code",
                                "COLUMN_NAME", "code", "NON_UNIQUE", false, "ASC_OR_DESC", "A", "ORDINAL_POSITION", 1),
                        row("TYPE", DatabaseMetaData.tableIndexOther, "INDEX_NAME", "PK_orders",
                                "COLUMN_NAME", "tenant_id", "NON_UNIQUE", false, "ASC_OR_DESC", "A", "ORDINAL_POSITION", 1),
                        row("TYPE", DatabaseMetaData.tableIndexOther, "INDEX_NAME", "PK_orders",
                                "COLUMN_NAME", "id", "NON_UNIQUE", false, "ASC_OR_DESC", "A", "ORDINAL_POSITION", 2),
                        row("TYPE", DatabaseMetaData.tableIndexOther, "INDEX_NAME", "IX_orders_created",
                                "COLUMN_NAME", "created_at", "NON_UNIQUE", true, "ASC_OR_DESC", "D", "ORDINAL_POSITION", 1),
                        row("TYPE", DatabaseMetaData.tableIndexStatistic, "INDEX_NAME", null,
                                "COLUMN_NAME", null, "NON_UNIQUE", true, "ASC_OR_DESC", null, "ORDINAL_POSITION", 0)));
            }
            if ("toString".equals(method.getName())) {
                return "metadata-test-database-meta-data";
            }
            return defaultValue(method.getReturnType());
        };
        return (DatabaseMetaData) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class[] {DatabaseMetaData.class}, handler);
    }

    private ResultSet resultSet(List<Map<String, Object>> rows) {
        InvocationHandler handler = new InvocationHandler() {
            private int cursor = -1;
            private boolean wasNull;

            @Override
            public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args) {
                String name = method.getName();
                if ("next".equals(name)) {
                    cursor++;
                    return cursor < rows.size();
                }
                if ("getString".equals(name)) {
                    Object value = value(args[0]);
                    return value == null ? null : String.valueOf(value);
                }
                if ("getInt".equals(name)) {
                    Object value = value(args[0]);
                    return value instanceof Number ? ((Number) value).intValue()
                            : value == null ? 0 : Integer.parseInt(String.valueOf(value));
                }
                if ("getLong".equals(name)) {
                    // 生产代码用 getLong 读取元数据数值（避免超过 int 范围的声明长度抛错），
                    // 桩必须同样实现该方法，否则会返回原始类型默认值 0 而让排序断言失真
                    Object value = value(args[0]);
                    return value instanceof Number ? ((Number) value).longValue()
                            : value == null ? 0L : Long.parseLong(String.valueOf(value));
                }
                if ("getBoolean".equals(name)) {
                    Object value = value(args[0]);
                    if (value instanceof Boolean) {
                        return value;
                    }
                    if (value instanceof Number) {
                        return ((Number) value).intValue() != 0;
                    }
                    return value != null && ("true".equalsIgnoreCase(String.valueOf(value))
                            || "yes".equalsIgnoreCase(String.valueOf(value)) || "1".equals(value));
                }
                if ("wasNull".equals(name)) {
                    return wasNull;
                }
                if ("close".equals(name)) {
                    return null;
                }
                if ("toString".equals(name)) {
                    return "metadata-test-result-set";
                }
                return defaultValue(method.getReturnType());
            }

            private Object value(Object column) {
                Object value = rows.get(cursor).get(String.valueOf(column));
                wasNull = value == null;
                return value;
            }
        };
        return (ResultSet) Proxy.newProxyInstance(getClass().getClassLoader(), new Class[] {ResultSet.class}, handler);
    }

    private Map<String, Object> row(Object... values) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (int i = 0; i < values.length; i += 2) {
            row.put((String) values[i], values[i + 1]);
        }
        return row;
    }

    private Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) {
            return null;
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == byte.class) {
            return (byte) 0;
        }
        if (type == short.class) {
            return (short) 0;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == float.class) {
            return 0F;
        }
        if (type == double.class) {
            return 0D;
        }
        if (type == char.class) {
            return '\0';
        }
        return null;
    }
}

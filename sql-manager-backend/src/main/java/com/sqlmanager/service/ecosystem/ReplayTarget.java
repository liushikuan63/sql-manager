package com.sqlmanager.service.ecosystem;

import com.fasterxml.jackson.databind.JsonNode;
import com.sqlmanager.service.etl.EtlFlowException;
import com.sqlmanager.service.etl.EtlJdbcCompiler;
import com.sqlmanager.service.etl.EtlGraphContract;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.Calendar;
import java.util.HashSet;
import java.util.Set;
import java.util.TimeZone;

/** Recheck the published target inside the INSERT transaction, never using client-provided identifiers. */
final class ReplayTarget {
    private ReplayTarget() { }

    static String identifier(JsonNode parent, String field, boolean blankAllowed) {
        try { return EtlGraphContract.identifier(parent, field, blankAllowed); }
        catch (EtlGraphContract.ContractException invalid) { throw new EtlFlowException("ETL_SNAPSHOT_CORRUPT", 503); }
    }

    // MySQL changes an explicit 0 into a new generated key unless this mode is active.
    static void requireExplicitZero(Connection conn) throws SQLException {
        try (Statement query = conn.createStatement()) {
            query.setQueryTimeout(10);
            try (ResultSet mode = query.executeQuery("SELECT @@session.sql_mode")) {
                if (!mode.next()) throw changed();
                String value = mode.getString(1);
                if (value == null || mode.next() || !java.util.Arrays.stream(value.split(","))
                        .map(String::trim).anyMatch("NO_AUTO_VALUE_ON_ZERO"::equalsIgnoreCase)) throw changed();
            }
        }
    }

    static void verify(Connection conn, JsonNode sink, String qualifiedTable, boolean mysql) throws Exception {
        DatabaseMetaData meta = conn.getMetaData();
        String catalog = sink.get("catalog").textValue();
        String schema = mysql ? null : sink.get("schema").textValue();
        String table = sink.get("table").textValue();
        if (conn.getAutoCommit() || !meta.supportsTransactions() || (!mysql && !catalog.equals(conn.getCatalog()))
                || !(mysql ? "MySQL" : "PostgreSQL").equalsIgnoreCase(meta.getDatabaseProductName())
                || meta.getDatabaseMajorVersion() != (mysql ? 8 : 16)
                || meta.getDatabaseMajorVersion() != sink.path("serverMajorVersion").intValue()
                || !sink.path("driverName").asText().equals(meta.getDriverName())
                || !sink.path("driverVersion").asText().equals(meta.getDriverVersion())) throw changed();
        // Hold the target relation's metadata lock until transaction end, just like the worker.
        try (Statement query = conn.createStatement()) {
            query.setQueryTimeout(10);
            if (mysql) query.execute("SET SESSION time_zone = '+00:00'");
            try (ResultSet probe = query.executeQuery("SELECT * FROM " + qualifiedTable + " WHERE 1=0")) {
                if (probe.next() || probe.getMetaData().getColumnCount() != sink.get("columns").size()) throw changed();
            }
        }
        // InnoDB and strict mode must still be true after acquiring the lock.
        if (mysql && !EtlJdbcCompiler.matchesTargetIdentity(conn, "MYSQL", catalog, table,
                sink.get("serverIdentity").textValue(), sink.get("tableIdentity").textValue())) throw changed();
        String escape = meta.getSearchStringEscape();
        String schemaPattern = mysql ? null : pattern(schema, escape);
        String tablePattern = pattern(table, escape);
        try (ResultSet rows = meta.getTables(catalog, schemaPattern, tablePattern, new String[]{"TABLE"})) {
            if (!rows.next() || !table.equals(rows.getString("TABLE_NAME"))
                    || !("TABLE".equalsIgnoreCase(rows.getString("TABLE_TYPE")) || "BASE TABLE".equalsIgnoreCase(rows.getString("TABLE_TYPE")))
                    || (!mysql && !schema.equals(rows.getString("TABLE_SCHEM")))
                    || (!catalog.equals(rows.getString("TABLE_CAT")) && (mysql || rows.getString("TABLE_CAT") != null))
                    || rows.next()) throw changed();
        }
        JsonNode columns = sink.get("columns"), keys = sink.get("primaryKeys");
        int index = 0;
        try (ResultSet rows = meta.getColumns(catalog, schemaPattern, tablePattern, "%")) {
            while (rows.next()) {
                if (!table.equals(rows.getString("TABLE_NAME")) || index >= columns.size()) throw changed();
                JsonNode column = columns.get(index++);
                if (!column.path("name").asText().equals(rows.getString("COLUMN_NAME")) || index != rows.getInt("ORDINAL_POSITION")
                        || column.path("sqlType").intValue() != rows.getInt("DATA_TYPE")
                        || !column.path("typeName").asText().equalsIgnoreCase(rows.getString("TYPE_NAME"))
                        || column.path("precision").intValue() != rows.getInt("COLUMN_SIZE")
                        || column.path("scale").intValue() != rows.getInt("DECIMAL_DIGITS")
                        || (column.path("nullable").booleanValue() ? DatabaseMetaData.columnNullable : DatabaseMetaData.columnNoNulls) != rows.getInt("NULLABLE")
                        || !(column.path("autoIncrement").booleanValue() ? "YES" : "NO").equalsIgnoreCase(rows.getString("IS_AUTOINCREMENT"))
                        || !(column.path("generated").booleanValue() ? "YES" : "NO").equalsIgnoreCase(rows.getString("IS_GENERATEDCOLUMN"))
                        || column.path("defaultPresent").booleanValue() != (rows.getString("COLUMN_DEF") != null)) throw changed();
            }
        }
        if (index != columns.size() || keys == null || !keys.isArray() || keys.size() == 0) throw changed();
        Set<Integer> seen = new HashSet<>();
        try (ResultSet rows = meta.getPrimaryKeys(catalog, schema, table)) {
            while (rows.next()) {
                int n = rows.getInt("KEY_SEQ");
                if (n < 1 || n > keys.size() || !seen.add(n) || !keys.get(n - 1).asText().equals(rows.getString("COLUMN_NAME"))) throw changed();
            }
        }
        if (seen.size() != keys.size()) throw changed();
    }

    private static String pattern(String identifier, String escape) {
        if (escape == null || escape.isEmpty()) {
            if (identifier.contains("_") || identifier.contains("%")) throw changed();
            return identifier;
        }
        return identifier.replace(escape, escape + escape).replace("_", escape + "_").replace("%", escape + "%");
    }

    static void bind(PreparedStatement statement, int index, Object value, boolean mysql) throws SQLException {
        if (value instanceof Long) statement.setLong(index, (Long) value);
        else if (value instanceof Boolean) statement.setBoolean(index, (Boolean) value);
        else if (value instanceof BigDecimal) statement.setBigDecimal(index, (BigDecimal) value);
        else if (value instanceof byte[]) statement.setBytes(index, (byte[]) value);
        else if (value instanceof LocalDate) statement.setObject(index, value, Types.DATE);
        else if (value instanceof LocalTime) statement.setObject(index, value, Types.TIME);
        else if (value instanceof LocalDateTime) statement.setObject(index, value, Types.TIMESTAMP);
        else if (value instanceof Instant) {
            if (mysql) statement.setTimestamp(index, Timestamp.from((Instant) value), Calendar.getInstance(TimeZone.getTimeZone("UTC")));
            else statement.setObject(index, ((Instant) value).atOffset(ZoneOffset.UTC));
        } else statement.setObject(index, value);
    }

    private static EtlFlowException changed() { return new EtlFlowException("ETL_CONNECTION_CHANGED", 409); }
}

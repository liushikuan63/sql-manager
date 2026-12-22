package com.sqlmanager.common.util;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.ZoneOffset;
import java.util.Locale;

/** MySQL TIMESTAMP is an instant, while DATETIME contains calendar fields.
 * Connector/J must use connectionTimeZone=SERVER and preserveInstants=true so
 * reading a TIMESTAMP never invents a server time zone from the application JVM. */
public final class JdbcTemporalValues {
    private JdbcTemporalValues() {
    }

    public static boolean isMySqlTimestamp(String dbType, String nativeType) {
        return "MYSQL".equalsIgnoreCase(dbType) && "TIMESTAMP".equals(baseType(nativeType));
    }

    public static boolean isMySqlDateTime(String dbType, String nativeType) {
        return "MYSQL".equalsIgnoreCase(dbType) && "DATETIME".equals(baseType(nativeType));
    }

    public static Object read(ResultSet rows, int column, String dbType, String nativeType)
            throws SQLException {
        if (isMySqlTimestamp(dbType, nativeType)) {
            Timestamp value = rows.getTimestamp(column);
            return value == null ? null : value.toInstant().atOffset(ZoneOffset.UTC);
        }
        return rows.getObject(column);
    }

    public static void bind(PreparedStatement statement, int parameter, Object value,
                            String dbType, String nativeType) throws SQLException {
        String type = baseType(nativeType);
        if ("MYSQL".equalsIgnoreCase(dbType) && value instanceof Timestamp
                && ("DATETIME".equals(type) || "TIMESTAMP".equals(type))) {
            // setObject(Timestamp) selects JDBC TIMESTAMP and Connector/J then
            // converts its instant. LocalDateTime preserves civil source fields.
            value = ((Timestamp) value).toLocalDateTime();
        }
        statement.setObject(parameter, value);
    }

    private static String baseType(String nativeType) {
        if (nativeType == null) return "";
        return nativeType.trim().toUpperCase(Locale.ROOT).replaceFirst("\\s*\\(.*$", "");
    }
}

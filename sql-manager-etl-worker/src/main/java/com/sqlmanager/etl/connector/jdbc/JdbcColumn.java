package com.sqlmanager.etl.connector.jdbc;

import com.sqlmanager.etl.core.FieldDefinition;
import com.sqlmanager.etl.core.ValueType;
import java.sql.Types;
import java.util.Locale;

/** Frozen JDBC metadata. precision/scale are JDBC COLUMN_SIZE/DECIMAL_DIGITS, not guesses. */
public record JdbcColumn(String name, boolean nullable, FieldDefinition field, int jdbcType,
                         String databaseTypeName, int precision, int scale, boolean identity) {
    public JdbcColumn {
        if (name == null || name.isBlank() || databaseTypeName == null || databaseTypeName.isBlank()
                || (field != null && (precision < 0 || scale < 0)) || (field != null
                && (!name.equals(field.name()) || nullable != field.nullable()))) {
            throw new IllegalArgumentException("INVALID_COLUMN");
        }
        if (field != null && field.type() == ValueType.DECIMAL
                && (precision != field.precision() || scale != field.scale())) {
            throw new IllegalArgumentException("INVALID_COLUMN");
        }
    }

    public JdbcColumn(FieldDefinition field, int jdbcType, String databaseTypeName,
                      int precision, int scale, boolean identity) {
        this(field.name(), field.nullable(), field, jdbcType, databaseTypeName, precision, scale, identity);
    }

    int fractionalSecondPrecision(JdbcDialect dialect) {
        return fractionalSecondPrecision(dialect, databaseTypeName, precision, scale);
    }

    public static int fractionalSecondPrecision(JdbcDialect dialect, String typeName, int precision, int scale) {
        if (dialect != JdbcDialect.MYSQL8) return scale >= 0 && scale <= 9 ? scale : -1;
        int base = switch (typeName.toUpperCase(Locale.ROOT)) {
            case "TIME" -> 8;
            case "DATETIME", "TIMESTAMP" -> 19;
            default -> -1;
        };
        if (base < 0) return -1;
        // Connector/J getColumns encodes fractional seconds in COLUMN_SIZE even when DECIMAL_DIGITS is zero.
        int digits = precision == base ? 0 : precision >= base + 2 && precision <= base + 7 ? precision - base - 1 : -1;
        return digits >= 0 && (scale == 0 || scale == digits) ? digits : -1;
    }

    boolean supported(JdbcDialect dialect) {
        if (field == null || databaseTypeName.toUpperCase(Locale.ROOT).contains("UNSIGNED")) return false;
        String typeName = databaseTypeName.toLowerCase(Locale.ROOT);
        boolean zonedTimestamp = typeName.equals("timestamptz") || typeName.equals("timestamp with time zone");
        boolean zonedTime = typeName.equals("timetz") || typeName.equals("time with time zone");
        return switch (field.type()) {
            case BOOLEAN -> (jdbcType == Types.BOOLEAN || jdbcType == Types.BIT) && precision == 1;
            case INT64 -> jdbcType == Types.TINYINT || jdbcType == Types.SMALLINT
                    || jdbcType == Types.INTEGER || jdbcType == Types.BIGINT;
            case DECIMAL -> jdbcType == Types.DECIMAL || jdbcType == Types.NUMERIC;
            case STRING -> jdbcType == Types.CHAR || jdbcType == Types.VARCHAR || jdbcType == Types.LONGVARCHAR
                    || jdbcType == Types.NCHAR || jdbcType == Types.NVARCHAR || jdbcType == Types.LONGNVARCHAR
                    || jdbcType == Types.CLOB || jdbcType == Types.NCLOB;
            case BINARY -> jdbcType == Types.BINARY || jdbcType == Types.VARBINARY
                    || jdbcType == Types.LONGVARBINARY || jdbcType == Types.BLOB;
            case DATE -> jdbcType == Types.DATE && !(dialect == JdbcDialect.MYSQL8 && typeName.equals("year"));
            case TIME -> jdbcType == Types.TIME && !zonedTime && fractionalSecondPrecision(dialect) >= 0;
            case LOCAL_DATETIME -> jdbcType == Types.TIMESTAMP && !zonedTimestamp && fractionalSecondPrecision(dialect) >= 0
                    && !(dialect == JdbcDialect.MYSQL8 && databaseTypeName.equalsIgnoreCase("TIMESTAMP"));
            // PG JDBC 42.7.1 advertises timestamptz as TIMESTAMP (93), not 2014.
            case INSTANT -> fractionalSecondPrecision(dialect) >= 0 && (jdbcType == Types.TIMESTAMP_WITH_TIMEZONE
                    || (dialect == JdbcDialect.POSTGRESQL16 && jdbcType == Types.TIMESTAMP && zonedTimestamp)
                    || (dialect == JdbcDialect.MYSQL8 && jdbcType == Types.TIMESTAMP
                    && databaseTypeName.equalsIgnoreCase("TIMESTAMP")));
        };
    }
}

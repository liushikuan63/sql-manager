package com.sqlmanager.engine.typemapping;

import com.sqlmanager.engine.metadata.model.ColumnMeta;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Converts driver-specific source declarations into the vocabulary used by the
 * built-in mapping catalog. This class deliberately normalizes source types
 * only; destination capacity and dialect decisions remain explicit rules.
 */
final class SourceTypeNormalizer {

    private static final Pattern NUMERIC_PARAMETERS = Pattern.compile(
            "\\(\\s*(-?[0-9]+)\\s*(?:,\\s*(-?[0-9]+)\\s*)?(?:\\s+(?:CHAR|BYTE))?\\)");
    private static final Pattern UNSIGNED = Pattern.compile("(?i)(?:^|\\s)UNSIGNED(?:\\s|$)");
    private static final Pattern ZEROFILL = Pattern.compile("(?i)(?:^|\\s)ZEROFILL(?:\\s|$)");

    private static final Set<String> DECIMAL_TYPES = setOf("DECIMAL", "NUMERIC", "NUMBER");
    private static final Set<String> CHARACTER_TYPES = setOf(
            "CHAR", "NCHAR", "VARCHAR", "NVARCHAR", "VARCHAR2", "NVARCHAR2");
    private static final Set<String> BINARY_LENGTH_TYPES = setOf("BINARY", "VARBINARY", "RAW");
    private static final Set<String> MYSQL_INTEGER_TYPES = setOf(
            "TINYINT", "SMALLINT", "MEDIUMINT", "INT", "BIGINT");
    private static final Set<String> MYSQL_TEMPORAL_TYPES = setOf("TIME", "DATETIME", "TIMESTAMP");

    private SourceTypeNormalizer() {
    }

    static String normalize(String srcDbType, ColumnMeta column) {
        if (column == null || isBlank(column.getOriginalTypeName())) {
            return "UNKNOWN";
        }

        String database = srcDbType == null ? "" : srcDbType.trim().toUpperCase(Locale.ROOT);
        String rawType = normalizeWhitespace(column.getOriginalTypeName());
        switch (database) {
            case "MYSQL":
                return normalizeMySql(rawType, column);
            case "POSTGRESQL":
            case "HIGHGO":
                return normalizePostgreSqlFamily(rawType, column);
            case "ORACLE":
            case "DAMENG":
                return normalizeOracleFamily(rawType, column);
            case "SQLSERVER":
                return normalizeSqlServer(rawType, column);
            default:
                return normalizeParameters(rawType, column);
        }
    }

    private static String normalizeMySql(String rawType, ColumnMeta column) {
        if (rawType.startsWith("ENUM(")) {
            return "ENUM";
        }
        if (rawType.startsWith("SET(")) {
            return "SET";
        }

        boolean unsigned = UNSIGNED.matcher(rawType).find() || ZEROFILL.matcher(rawType).find();
        String declaration = UNSIGNED.matcher(rawType).replaceAll(" ");
        declaration = ZEROFILL.matcher(declaration).replaceAll(" ");
        declaration = normalizeWhitespace(declaration);

        String baseType = baseType(declaration);
        if ("INTEGER".equals(baseType)) {
            baseType = "INT";
        }
        if (MYSQL_INTEGER_TYPES.contains(baseType)) {
            // MySQL integer parentheses are display width, not numeric precision.
            // TINYINT(1) is not proof that the stored value domain is Boolean.
            return baseType + (unsigned ? " UNSIGNED" : "");
        }
        if (DECIMAL_TYPES.contains(baseType)) {
            return decimalDeclaration(baseType, declaration, column);
        }
        if (CHARACTER_TYPES.contains(baseType) || BINARY_LENGTH_TYPES.contains(baseType)) {
            return lengthDeclaration(baseType, declaration, column);
        }
        if ("BIT".equals(baseType)) {
            return lengthDeclaration(baseType, declaration, column);
        }
        if ("FLOAT".equals(baseType)) {
            // In MySQL FLOAT(p), p=0..24 selects single precision while
            // p=25..53 selects double precision. Dropping p here can silently
            // narrow FLOAT(25..53) values in cross-database mappings.
            Integer binaryPrecision = firstParameter(declaration);
            return binaryPrecision == null ? baseType : baseType + "(" + binaryPrecision + ")";
        }
        if (MYSQL_TEMPORAL_TYPES.contains(baseType)) {
            Integer fractionalPrecision = firstParameter(declaration);
            return fractionalPrecision == null ? baseType : baseType + "(" + fractionalPrecision + ")";
        }
        return baseType;
    }

    private static String normalizePostgreSqlFamily(String rawType, ColumnMeta column) {
        String baseType;
        if (rawType.startsWith("TIMESTAMP") && rawType.contains("WITH TIME ZONE")) {
            return "TIMESTAMP WITH TIME ZONE";
        }
        if (rawType.startsWith("TIMESTAMP") && rawType.contains("WITHOUT TIME ZONE")) {
            baseType = "TIMESTAMP";
        } else if (rawType.startsWith("TIME") && rawType.contains("WITH TIME ZONE")) {
            return "TIME WITH TIME ZONE";
        } else if (rawType.startsWith("TIME") && rawType.contains("WITHOUT TIME ZONE")) {
            baseType = "TIME";
        } else {
            baseType = baseType(rawType);
        }

        switch (baseType) {
            case "INT2":
                baseType = "SMALLINT";
                break;
            case "INT4":
                baseType = "INTEGER";
                break;
            case "INT8":
                baseType = "BIGINT";
                break;
            case "FLOAT4":
                baseType = "REAL";
                break;
            case "FLOAT8":
                baseType = "DOUBLE PRECISION";
                break;
            case "BOOL":
                baseType = "BOOLEAN";
                break;
            case "BPCHAR":
                baseType = "CHAR";
                break;
            case "CHARACTER VARYING":
                baseType = "VARCHAR";
                break;
            case "TIMESTAMPTZ":
                return "TIMESTAMP WITH TIME ZONE";
            case "TIMETZ":
                return "TIME WITH TIME ZONE";
            case "SERIAL4":
                baseType = "SERIAL";
                break;
            case "SERIAL8":
                baseType = "BIGSERIAL";
                break;
            default:
                break;
        }

        if (DECIMAL_TYPES.contains(baseType)) {
            return decimalDeclaration(baseType, rawType, column);
        }
        if (CHARACTER_TYPES.contains(baseType)) {
            return lengthDeclaration(baseType, rawType, column);
        }
        if ("BIT".equals(baseType) || "BIT VARYING".equals(baseType)) {
            return lengthDeclaration(baseType, rawType, column);
        }
        return baseType;
    }

    private static String normalizeOracleFamily(String rawType, ColumnMeta column) {
        if (rawType.startsWith("TIMESTAMP") && rawType.contains("WITH LOCAL TIME ZONE")) {
            return "TIMESTAMP WITH LOCAL TIME ZONE";
        }
        if (rawType.startsWith("TIMESTAMP") && rawType.contains("WITH TIME ZONE")) {
            return "TIMESTAMP WITH TIME ZONE";
        }
        if (rawType.startsWith("TIMESTAMP")) {
            return "TIMESTAMP";
        }

        String baseType = baseType(rawType);
        if (DECIMAL_TYPES.contains(baseType)) {
            if (!hasNumericParameters(rawType) && isUnknownOracleNumberShape(column)) {
                // Oracle reports an unconstrained NUMBER as precision 0 / scale -127.
                // Some compatible drivers expose precision 38 with the same scale
                // sentinel. Treating either shape as NUMBER(38,0) would silently
                // discard fractional values and numbers outside a fixed scale.
                return baseType;
            }
            return decimalDeclaration(baseType, rawType, column);
        }
        if (CHARACTER_TYPES.contains(baseType) || BINARY_LENGTH_TYPES.contains(baseType)) {
            return lengthDeclaration(baseType, rawType, column);
        }
        return baseType;
    }

    private static boolean hasNumericParameters(String declaration) {
        return NUMERIC_PARAMETERS.matcher(declaration).find();
    }

    private static boolean isUnknownOracleNumberShape(ColumnMeta column) {
        Integer precision = column.getPrecision();
        Integer scale = column.getScale();
        return (scale != null && scale == -127)
                || precision == null || precision <= 0;
    }

    private static String normalizeSqlServer(String rawType, ColumnMeta column) {
        String baseType = baseType(rawType);
        if ("TIMESTAMP".equals(baseType) || "ROWVERSION".equals(baseType)) {
            // SQL Server TIMESTAMP is an 8-byte row version, not a date/time value.
            return "ROWVERSION";
        }
        if (DECIMAL_TYPES.contains(baseType)) {
            return decimalDeclaration(baseType, rawType, column);
        }
        if (CHARACTER_TYPES.contains(baseType) || BINARY_LENGTH_TYPES.contains(baseType)) {
            Integer length = firstParameter(rawType);
            if (containsMax(rawType) || isSqlServerMaxLength(baseType, length, column)) {
                return baseType + "(MAX)";
            }
            return lengthDeclaration(baseType, rawType, column);
        }
        return baseType;
    }

    private static String normalizeParameters(String rawType, ColumnMeta column) {
        String baseType = baseType(rawType);
        if (DECIMAL_TYPES.contains(baseType)) {
            return decimalDeclaration(baseType, rawType, column);
        }
        if (CHARACTER_TYPES.contains(baseType) || BINARY_LENGTH_TYPES.contains(baseType)) {
            return lengthDeclaration(baseType, rawType, column);
        }
        return baseType;
    }

    private static String decimalDeclaration(String baseType, String declaration, ColumnMeta column) {
        Integer precision = firstParameter(declaration);
        Integer scale = secondParameter(declaration);
        if (precision == null) {
            precision = positive(column.getPrecision());
        }
        if (scale == null && precision != null) {
            scale = column.getScale();
        }
        if (precision == null) {
            return baseType;
        }
        if (scale == null) {
            return baseType + "(" + precision + ")";
        }
        if (scale < 0) {
            // NUMBER(p,-s) can hold p+abs(s) integer digits. Widen the target
            // precision so values remain representable even though rounding
            // semantics cannot be encoded in ordinary DECIMAL/NUMERIC.
            precision = precision - scale;
            scale = 0;
        }
        return baseType + "(" + precision + "," + scale + ")";
    }

    private static String lengthDeclaration(String baseType, String declaration, ColumnMeta column) {
        Integer length = firstParameter(declaration);
        if (length == null) {
            length = positive(column.getCharMaxLength());
        }
        if (length == null && BINARY_LENGTH_TYPES.contains(baseType)) {
            length = positive(column.getPrecision());
        }
        return length == null ? baseType : baseType + "(" + length + ")";
    }

    private static boolean isSqlServerMaxLength(String baseType, Integer declaredLength, ColumnMeta column) {
        Integer length = declaredLength != null ? declaredLength : positive(column.getCharMaxLength());
        if (length == null && BINARY_LENGTH_TYPES.contains(baseType)) {
            length = positive(column.getPrecision());
        }
        if (length == null) {
            return false;
        }
        if ("NVARCHAR".equals(baseType)) {
            return length > 4000;
        }
        return ("VARCHAR".equals(baseType) || "VARBINARY".equals(baseType)) && length > 8000;
    }

    private static Integer firstParameter(String declaration) {
        Matcher matcher = NUMERIC_PARAMETERS.matcher(declaration);
        return matcher.find() ? Integer.valueOf(matcher.group(1)) : null;
    }

    private static Integer secondParameter(String declaration) {
        Matcher matcher = NUMERIC_PARAMETERS.matcher(declaration);
        if (!matcher.find() || matcher.group(2) == null) {
            return null;
        }
        return Integer.valueOf(matcher.group(2));
    }

    private static String baseType(String declaration) {
        int parameterStart = declaration.indexOf('(');
        return (parameterStart >= 0 ? declaration.substring(0, parameterStart) : declaration).trim();
    }

    private static boolean containsMax(String declaration) {
        return declaration.matches(".*\\(\\s*MAX\\s*\\).*");
    }

    private static String normalizeWhitespace(String value) {
        return value.trim().toUpperCase(Locale.ROOT).replaceAll("\\s+", " ");
    }

    private static Integer positive(Integer value) {
        return value != null && value > 0 ? value : null;
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    private static Set<String> setOf(String... values) {
        return new HashSet<>(Arrays.asList(values));
    }
}

package com.sqlmanager.engine.typemapping;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Validates the small SQL type-expression subset that may be emitted into DDL.
 *
 * <p>Type names cannot be represented by JDBC parameters. User-defined mapping
 * rules therefore need a strict grammar before their destination type reaches a
 * DDL generator. This validator intentionally accepts type declarations only,
 * not arbitrary column-definition fragments.</p>
 */
public final class SqlTypeExpressionValidator {

    private static final int MAX_EXPRESSION_LENGTH = 128;
    private static final int MAX_NUMERIC_PARAMETER = 1_000_000;
    private static final String PARAMETER_SUFFIX =
            "(?:\\([A-Z0-9_]+(?:,[A-Z0-9_]+)?(?: (?:CHAR|BYTE))?\\))?";

    private static final Pattern TYPE_EXPRESSION = Pattern.compile(
            "^[A-Z][A-Z0-9_]*(?: [A-Z][A-Z0-9_]*)*(?:\\([A-Z0-9_]+(?:,[A-Z0-9_]+)?(?: (?:CHAR|BYTE))?\\))?"
                    + "(?: [A-Z][A-Z0-9_]*(?:\\([A-Z0-9_]+(?:,[A-Z0-9_]+)?(?: (?:CHAR|BYTE))?\\))?)*$");
    private static final Pattern PARAMETER_GROUP = Pattern.compile(
            "\\(([A-Z0-9_]+)(?:,([A-Z0-9_]+))?(?: (?:CHAR|BYTE))?\\)");
    private static final Pattern WORD = Pattern.compile("[A-Z][A-Z0-9_]*");
    private static final Pattern DECIMAL_LITERAL = Pattern.compile("[0-9]+");
    private static final Pattern SIMPLE_TYPE = Pattern.compile(
            "^[A-Z][A-Z0-9_]*" + PARAMETER_SUFFIX + "$");
    private static final Pattern VARYING_TYPE = Pattern.compile(
            "^(?:(?:NATIONAL )?(?:CHAR|CHARACTER)|BIT) VARYING" + PARAMETER_SUFFIX + "$");
    private static final Pattern NATIONAL_CHARACTER_TYPE = Pattern.compile(
            "^NATIONAL (?:CHAR|CHARACTER)" + PARAMETER_SUFFIX + "$");
    private static final Pattern ZONED_TEMPORAL_TYPE = Pattern.compile(
            "^(?:TIME|TIMESTAMP)" + PARAMETER_SUFFIX
                    + " (?:WITH(?: LOCAL)?|WITHOUT) TIME ZONE$");
    private static final Pattern INTERVAL_TYPE = Pattern.compile(
            "^INTERVAL (?:YEAR|MONTH|DAY|HOUR|MINUTE|SECOND)" + PARAMETER_SUFFIX
                    + "(?: TO (?:YEAR|MONTH|DAY|HOUR|MINUTE|SECOND)" + PARAMETER_SUFFIX + ")?$");
    private static final Pattern MYSQL_UNSIGNED_TYPE = Pattern.compile(
            "^(?:TINYINT|SMALLINT|MEDIUMINT|INT|INTEGER|BIGINT|DECIMAL|NUMERIC|FLOAT|DOUBLE|REAL)"
                    + PARAMETER_SUFFIX + " UNSIGNED$");

    private static final Set<String> TEMPLATE_PARAMETERS = Collections.unmodifiableSet(new HashSet<>(
            Arrays.asList("N", "P", "S", "LEN", "LENGTH")));
    private static final Set<String> DANGEROUS_TOKENS = Collections.unmodifiableSet(new HashSet<>(
            Arrays.asList("ALTER", "CALL", "CHECK", "COLLATE", "COMMENT", "CONSTRAINT", "CREATE",
                    "DECLARE", "DEFAULT", "DELETE", "DROP", "EXEC", "EXECUTE", "FOREIGN", "FROM",
                    "GENERATED", "GRANT", "IDENTITY", "INSERT", "INTO", "JOIN", "KEY", "MERGE",
                    "NOT", "NULL", "ON", "PRIMARY", "REFERENCES", "REVOKE", "SELECT", "SET",
                    "TRUNCATE", "UNION", "UNIQUE", "UPDATE", "USE", "WHERE", "ALWAYS", "AS",
                    "AUTO_INCREMENT")));
    private static final Set<String> SQL_SERVER_MAX_TYPES = Collections.unmodifiableSet(new HashSet<>(
            Arrays.asList("VARCHAR", "NVARCHAR", "VARBINARY")));
    private static final Set<String> SQL_SERVER_FRACTIONAL_SECOND_TYPES = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList("TIME", "DATETIME2", "DATETIMEOFFSET")));
    private static final Set<String> POSTGRESQL_FRACTIONAL_SECOND_TYPES = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList("TIME", "TIMESTAMP")));
    private static final Set<String> DECIMAL_TYPES = Collections.unmodifiableSet(new HashSet<>(
            Arrays.asList("DECIMAL", "NUMERIC", "NUMBER")));
    private static final Map<String, Set<String>> DIALECT_ALLOWED_BASE_TYPES = createDialectTypeAllowlist();

    private SqlTypeExpressionValidator() {
    }

    /**
     * Validates and normalizes a target type declaration.
     *
     * @param typeExpression destination type or mapping template
     * @param destinationDbType destination database type
     * @param allowTemplates whether n/p/s-style mapping template parameters are allowed
     */
    public static ValidationResult validate(String typeExpression, String destinationDbType,
                                            boolean allowTemplates) {
        if (typeExpression == null || typeExpression.trim().isEmpty()) {
            return ValidationResult.invalid("type expression is blank");
        }
        if (typeExpression.length() > MAX_EXPRESSION_LENGTH) {
            return ValidationResult.invalid("type expression is too long");
        }

        String normalized = normalizeWhitespace(typeExpression);
        if (containsForbiddenPunctuation(normalized)) {
            return ValidationResult.invalid("type expression contains forbidden punctuation");
        }
        if (!TYPE_EXPRESSION.matcher(normalized).matches()) {
            return ValidationResult.invalid("type expression does not match the supported grammar");
        }
        if (!hasTypeOnlyShape(normalized, destinationDbType)) {
            return ValidationResult.invalid("type expression contains unsupported words or column-definition clauses");
        }

        Matcher wordMatcher = WORD.matcher(normalized);
        while (wordMatcher.find()) {
            if (DANGEROUS_TOKENS.contains(wordMatcher.group())) {
                return ValidationResult.invalid("type expression contains a forbidden SQL keyword");
            }
        }

        String baseType = extractBaseType(normalized);
        ValidationResult dialectType = validateDialectType(normalized, baseType, destinationDbType);
        if (!dialectType.isValid()) {
            return dialectType;
        }
        Matcher parameterMatcher = PARAMETER_GROUP.matcher(normalized);
        while (parameterMatcher.find()) {
            if (("MAX".equals(parameterMatcher.group(1)) && parameterMatcher.group(2) != null)
                    || "MAX".equals(parameterMatcher.group(2))) {
                return ValidationResult.invalid("MAX must be the only type parameter");
            }
            ValidationResult first = validateParameter(parameterMatcher.group(1), baseType, destinationDbType,
                    allowTemplates);
            if (!first.isValid()) {
                return first;
            }
            if (parameterMatcher.group(2) != null) {
                ValidationResult second = validateParameter(parameterMatcher.group(2), baseType, destinationDbType,
                        allowTemplates);
                if (!second.isValid()) {
                    return second;
                }
            }
            ValidationResult templateLayout = validateTemplateLayout(baseType, parameterMatcher.group(1),
                    parameterMatcher.group(2));
            if (!templateLayout.isValid()) {
                return templateLayout;
            }
            ValidationResult dialectRange = validateDialectRange(baseType, parameterMatcher.group(1),
                    parameterMatcher.group(2), destinationDbType);
            if (!dialectRange.isValid()) {
                return dialectRange;
            }
        }
        return ValidationResult.valid(normalized);
    }

    public static boolean isValid(String typeExpression, String destinationDbType, boolean allowTemplates) {
        return validate(typeExpression, destinationDbType, allowTemplates).isValid();
    }

    private static ValidationResult validateParameter(String parameter, String baseType, String destinationDbType,
                                                       boolean allowTemplates) {
        if (DECIMAL_LITERAL.matcher(parameter).matches()) {
            try {
                if (Integer.parseInt(parameter) > MAX_NUMERIC_PARAMETER) {
                    return ValidationResult.invalid("type parameter exceeds the supported range");
                }
                return ValidationResult.valid(null);
            } catch (NumberFormatException e) {
                return ValidationResult.invalid("type parameter exceeds the supported range");
            }
        }
        if ("MAX".equals(parameter)) {
            if ("SQLSERVER".equalsIgnoreCase(destinationDbType) && SQL_SERVER_MAX_TYPES.contains(baseType)) {
                return ValidationResult.valid(null);
            }
            return ValidationResult.invalid("MAX is only valid for SQL Server character or binary types");
        }
        if (allowTemplates && TEMPLATE_PARAMETERS.contains(parameter)) {
            return ValidationResult.valid(null);
        }
        return ValidationResult.invalid("type parameter is not a supported number, MAX, or mapping placeholder");
    }

    private static ValidationResult validateDialectRange(String baseType, String firstParameter,
                                                          String secondParameter, String destinationDbType) {
        if (!isDecimalLiteral(firstParameter)
                || (secondParameter != null && !isDecimalLiteral(secondParameter))) {
            return ValidationResult.valid(null);
        }

        int first = Integer.parseInt(firstParameter);
        int second = secondParameter == null ? 0 : Integer.parseInt(secondParameter);
        String database = destinationDbType == null ? "" : destinationDbType.trim().toUpperCase(Locale.ROOT);
        if (DECIMAL_TYPES.contains(baseType)) {
            return validateDecimalRange(first, second, database);
        }
        if ("MYSQL".equals(database)) {
            if (("CHAR".equals(baseType) || "NCHAR".equals(baseType) || "BINARY".equals(baseType))
                    && first > 255) {
                return ValidationResult.invalid("MySQL fixed character or binary length exceeds 255");
            }
            if (("VARCHAR".equals(baseType) || "NVARCHAR".equals(baseType) || "VARBINARY".equals(baseType))
                    && first > 65535) {
                return ValidationResult.invalid("MySQL variable character or binary length exceeds 65535");
            }
            if ("BIT".equals(baseType) && (first < 1 || first > 64)) {
                return ValidationResult.invalid("MySQL BIT length must be between 1 and 64");
            }
            if ("FLOAT".equals(baseType) && first > 53) {
                return ValidationResult.invalid("MySQL FLOAT binary precision must be between 0 and 53");
            }
            if (("TIME".equals(baseType) || "DATETIME".equals(baseType) || "TIMESTAMP".equals(baseType))
                    && first > 6) {
                return ValidationResult.invalid("MySQL fractional seconds precision exceeds 6");
            }
        }
        if ("SQLSERVER".equals(database)) {
            if (("NCHAR".equals(baseType) || "NVARCHAR".equals(baseType)) && first > 4000) {
                return ValidationResult.invalid("SQL Server Unicode character length exceeds 4000; use MAX");
            }
            if (("CHAR".equals(baseType) || "VARCHAR".equals(baseType)
                    || "BINARY".equals(baseType) || "VARBINARY".equals(baseType)) && first > 8000) {
                return ValidationResult.invalid("SQL Server character or binary length exceeds 8000; use MAX");
            }
            if ("FLOAT".equals(baseType) && (first < 1 || first > 53)) {
                return ValidationResult.invalid("SQL Server FLOAT precision must be between 1 and 53");
            }
            if (SQL_SERVER_FRACTIONAL_SECOND_TYPES.contains(baseType) && (first < 0 || first > 7)) {
                return ValidationResult.invalid("SQL Server fractional seconds precision must be between 0 and 7");
            }
        }
        if (("POSTGRESQL".equals(database) || "HIGHGO".equals(database))
                && POSTGRESQL_FRACTIONAL_SECOND_TYPES.contains(baseType)
                && (first < 0 || first > 6)) {
            return ValidationResult.invalid("PostgreSQL-compatible fractional seconds precision must be between 0 and 6");
        }
        return ValidationResult.valid(null);
    }

    private static ValidationResult validateDecimalRange(int precision, int scale, String database) {
        if (precision < 1) {
            return ValidationResult.invalid("decimal precision must be positive");
        }
        switch (database) {
            case "MYSQL":
                if (precision > 65 || scale > 30 || scale > precision) {
                    return ValidationResult.invalid("MySQL DECIMAL exceeds precision 65 or scale 30");
                }
                break;
            case "SQLSERVER":
                if (precision > 38 || scale > precision) {
                    return ValidationResult.invalid("SQL Server DECIMAL exceeds precision 38");
                }
                break;
            case "ORACLE":
                if (precision > 38) {
                    return ValidationResult.invalid("destination NUMBER exceeds precision 38");
                }
                break;
            case "DAMENG":
                // 达梦 NUMBER/DECIMAL 要求小数位不大于精度（m>=n），与 Oracle 允许 s>p 不同；
                // 违反时在规划阶段失败关闭，而不是把不可创建的结构交给目标库
                if (precision > 38 || scale > precision) {
                    return ValidationResult.invalid(
                            "Dameng NUMBER/DECIMAL requires precision <= 38 and scale <= precision");
                }
                break;
            case "POSTGRESQL":
            case "HIGHGO":
                if (precision > 1000 || scale > 1000) {
                    return ValidationResult.invalid("destination NUMERIC exceeds precision or scale 1000");
                }
                break;
            case "STARROCKS":
                // StarRocks DECIMAL defaults to DECIMAL128: precision <= 38, scale <= precision.
                if (precision > 38 || scale > precision) {
                    return ValidationResult.invalid("StarRocks DECIMAL requires precision <= 38 and scale <= precision");
                }
                break;
            case "DORIS":
                // Doris DECIMALV3 allows precision <= 38 and scale <= precision.
                if (precision > 38 || scale > precision) {
                    return ValidationResult.invalid("Doris DECIMAL requires precision <= 38 and scale <= precision");
                }
                break;
            case "HIVE":
                // Verified on Hive 4.0.0: DECIMAL precision <= 38 and scale <= precision.
                if (precision > 38 || scale > precision) {
                    return ValidationResult.invalid("Hive DECIMAL requires precision <= 38 and scale <= precision");
                }
                break;
            default:
                break;
        }
        return ValidationResult.valid(null);
    }

    private static ValidationResult validateTemplateLayout(String baseType, String firstParameter,
                                                           String secondParameter) {
        if (secondParameter != null && !DECIMAL_TYPES.contains(baseType)) {
            return ValidationResult.invalid("only decimal types may declare two parameters");
        }
        if (!DECIMAL_TYPES.contains(baseType)) {
            return ValidationResult.valid(null);
        }
        String first = firstParameter == null ? null : firstParameter.toUpperCase(Locale.ROOT);
        String second = secondParameter == null ? null : secondParameter.toUpperCase(Locale.ROOT);
        if (TEMPLATE_PARAMETERS.contains(first) && !"P".equals(first)) {
            return ValidationResult.invalid("decimal precision placeholder must be P");
        }
        if (TEMPLATE_PARAMETERS.contains(second) && !"S".equals(second)) {
            return ValidationResult.invalid("decimal scale placeholder must be S");
        }
        return ValidationResult.valid(null);
    }

    private static boolean isDecimalLiteral(String value) {
        return value != null && DECIMAL_LITERAL.matcher(value).matches();
    }

    private static ValidationResult validateDialectType(String normalized, String baseType,
                                                        String destinationDbType) {
        String database = normalizeDatabase(destinationDbType);
        Set<String> allowedBaseTypes = DIALECT_ALLOWED_BASE_TYPES.get(database);
        if (allowedBaseTypes == null) {
            return ValidationResult.invalid("destination database dialect has no supported type allowlist");
        }
        if (!allowedBaseTypes.contains(baseType)) {
            return ValidationResult.invalid("base type " + baseType
                    + " is not allowed for destination dialect " + database);
        }

        boolean postgresqlFamily = "POSTGRESQL".equals(database) || "HIGHGO".equals(database)
                || "KINGBASE".equals(database);
        boolean oracleFamily = "ORACLE".equals(database) || "DAMENG".equals(database);
        if ((VARYING_TYPE.matcher(normalized).matches()
                || NATIONAL_CHARACTER_TYPE.matcher(normalized).matches()) && !postgresqlFamily) {
            return ValidationResult.invalid("VARYING and NATIONAL CHARACTER declarations are not allowed for "
                    + database);
        }
        if (ZONED_TEMPORAL_TYPE.matcher(normalized).matches()) {
            if (postgresqlFamily && normalized.contains("WITH LOCAL TIME ZONE")) {
                return ValidationResult.invalid("WITH LOCAL TIME ZONE is not allowed for " + database);
            }
            if (oracleFamily && ("TIME".equals(baseType)
                    || normalized.contains("WITHOUT TIME ZONE"))) {
                return ValidationResult.invalid("temporal zone qualifier is not allowed for " + database);
            }
            if (!postgresqlFamily && !oracleFamily) {
                return ValidationResult.invalid("temporal zone qualifiers are not allowed for " + database);
            }
        }
        if (hasOracleLengthSemantic(normalized) && !oracleFamily) {
            return ValidationResult.invalid("CHAR/BYTE length semantics are only allowed for Oracle-compatible targets");
        }
        return ValidationResult.valid(null);
    }

    private static boolean hasOracleLengthSemantic(String normalized) {
        Matcher parameters = PARAMETER_GROUP.matcher(normalized);
        while (parameters.find()) {
            String group = parameters.group();
            if (group.endsWith(" CHAR)") || group.endsWith(" BYTE)")) {
                return true;
            }
        }
        return false;
    }

    private static Map<String, Set<String>> createDialectTypeAllowlist() {
        Map<String, Set<String>> allowlist = new HashMap<>();
        allowlist.put("MYSQL", immutableSet(
                "BIT", "BOOL", "BOOLEAN", "TINYINT", "SMALLINT", "MEDIUMINT", "INT", "INTEGER",
                "BIGINT", "DECIMAL", "NUMERIC", "FLOAT", "DOUBLE", "REAL", "DATE", "TIME",
                "DATETIME", "TIMESTAMP", "YEAR", "CHAR", "NCHAR", "VARCHAR", "NVARCHAR",
                "BINARY", "VARBINARY", "TINYTEXT", "TEXT", "MEDIUMTEXT", "LONGTEXT", "TINYBLOB",
                "BLOB", "MEDIUMBLOB", "LONGBLOB", "JSON", "SERIAL"));

        Set<String> postgresqlTypes = immutableSet(
                "SMALLINT", "INT", "INTEGER", "BIGINT", "DECIMAL", "NUMERIC", "REAL", "FLOAT",
                "DOUBLE", "SMALLSERIAL", "SERIAL", "BIGSERIAL", "MONEY", "CHAR", "CHARACTER",
                "VARCHAR", "NATIONAL", "TEXT", "BYTEA", "DATE", "TIME", "TIMESTAMP", "INTERVAL",
                "BOOLEAN", "BIT", "VARBIT", "UUID", "XML", "JSON", "JSONB");
        allowlist.put("POSTGRESQL", postgresqlTypes);
        allowlist.put("HIGHGO", postgresqlTypes);
        // DBX-01: KingbaseES is a PostgreSQL-kernel product; its Oracle-compatibility mode
        // changes identifier casing and system catalog names, not the type vocabulary.
        allowlist.put("KINGBASE", postgresqlTypes);

        allowlist.put("SQLSERVER", immutableSet(
                "BIGINT", "INT", "INTEGER", "SMALLINT", "TINYINT", "BIT", "DECIMAL", "NUMERIC",
                "MONEY", "SMALLMONEY", "FLOAT", "REAL", "DATE", "TIME", "DATETIME", "DATETIME2",
                "SMALLDATETIME", "DATETIMEOFFSET", "CHAR", "VARCHAR", "TEXT", "NCHAR", "NVARCHAR",
                "NTEXT", "BINARY", "VARBINARY", "IMAGE", "ROWVERSION", "TIMESTAMP",
                "UNIQUEIDENTIFIER", "XML"));

        allowlist.put("ORACLE", immutableSet(
                "CHAR", "NCHAR", "VARCHAR", "VARCHAR2", "NVARCHAR2", "LONG", "CLOB", "NCLOB",
                "RAW", "BLOB", "BFILE", "NUMBER", "DECIMAL", "NUMERIC", "INTEGER", "FLOAT",
                "BINARY_FLOAT", "BINARY_DOUBLE", "DATE", "TIMESTAMP", "INTERVAL", "ROWID", "UROWID",
                "XMLTYPE"));

        // DBX-03: StarRocks and Doris share the MySQL type vocabulary but add OLAP-only types
        // (STRING, LARGEINT, DECIMALV3). Listing them explicitly keeps fail-closed behaviour for
        // anything not verified on a real instance.
        Set<String> olapTypes = immutableSet(
                "BIT", "BOOL", "BOOLEAN", "TINYINT", "SMALLINT", "INT", "INTEGER", "BIGINT",
                "LARGEINT", "DECIMAL", "DECIMALV2", "DECIMALV3", "NUMERIC", "FLOAT", "DOUBLE",
                "REAL", "DATE", "DATETIME", "TIMESTAMP", "CHAR", "VARCHAR", "STRING", "TEXT",
                "JSON", "JSONB", "BINARY", "VARBINARY");
        allowlist.put("STARROCKS", olapTypes);
        allowlist.put("DORIS", olapTypes);

        // DBX-04: Hive has no TEXT/BLOB/JSON/DATETIME; the verified vocabulary on 4.0.0 is the
        // list below (SHOW CREATE TABLE round-trip for every entry). Types outside it must be
        // mapped before validation instead of being sent to the server to fail.
        allowlist.put("HIVE", immutableSet(
                "TINYINT", "SMALLINT", "INT", "BIGINT", "FLOAT", "DOUBLE", "DECIMAL", "NUMERIC",
                "STRING", "VARCHAR", "CHAR", "BOOLEAN", "DATE", "TIMESTAMP", "BINARY",
                "TIMESTAMPLOCALTZ", "ARRAY", "MAP", "STRUCT"));

        // DBX-05: Cassandra has no declared length or precision (varchar(64) and decimal(12,2)
        // are parse errors) and no NOT NULL; the type vocabulary is the one below.
        allowlist.put("CASSANDRA", immutableSet(
                "TINYINT", "SMALLINT", "INT", "BIGINT", "VARINT", "DECIMAL", "FLOAT", "DOUBLE",
                "BOOLEAN", "ASCII", "TEXT", "VARCHAR", "BLOB", "DATE", "TIME", "TIMESTAMP",
                "UUID", "TIMEUUID", "INET", "COUNTER", "LIST", "SET", "MAP", "TUPLE", "FROZEN"));
        // DBX-05: TDengine 3.3 has no DECIMAL/NOT NULL/COMMENT and no unsigned integers.
        allowlist.put("TDENGINE", immutableSet(
                "TINYINT", "SMALLINT", "INT", "BIGINT", "FLOAT", "DOUBLE", "BOOL", "BOOLEAN",
                "VARCHAR", "NCHAR", "BINARY", "VARBINARY", "GEOMETRY", "TIMESTAMP", "JSON"));

        allowlist.put("DAMENG", immutableSet(
                "BIT", "BOOLEAN", "TINYINT", "SMALLINT", "INT", "INTEGER", "BIGINT", "DECIMAL",
                "NUMERIC", "NUMBER", "FLOAT", "DOUBLE", "REAL", "BINARY_FLOAT", "BINARY_DOUBLE",
                "CHAR", "CHARACTER", "NCHAR", "VARCHAR", "VARCHAR2", "NVARCHAR", "NVARCHAR2", "TEXT",
                "LONG", "CLOB", "NCLOB", "BINARY", "VARBINARY", "RAW", "BLOB", "IMAGE", "DATE",
                "TIME", "DATETIME", "TIMESTAMP", "INTERVAL", "ROWID", "UROWID", "XML", "XMLTYPE"));
        return Collections.unmodifiableMap(allowlist);
    }

    private static Set<String> immutableSet(String... values) {
        return Collections.unmodifiableSet(new HashSet<>(Arrays.asList(values)));
    }

    private static String normalizeDatabase(String destinationDbType) {
        return destinationDbType == null ? "" : destinationDbType.trim().toUpperCase(Locale.ROOT);
    }

    private static boolean hasTypeOnlyShape(String normalized, String destinationDbType) {
        if (SIMPLE_TYPE.matcher(normalized).matches()
                || "DOUBLE PRECISION".equals(normalized)
                || "LONG RAW".equals(normalized)
                || "LONG VARCHAR".equals(normalized)
                || "LONG VARBINARY".equals(normalized)
                || VARYING_TYPE.matcher(normalized).matches()
                || NATIONAL_CHARACTER_TYPE.matcher(normalized).matches()
                || ZONED_TEMPORAL_TYPE.matcher(normalized).matches()
                || INTERVAL_TYPE.matcher(normalized).matches()) {
            return true;
        }
        return "MYSQL".equalsIgnoreCase(destinationDbType)
                && MYSQL_UNSIGNED_TYPE.matcher(normalized).matches();
    }

    private static String extractBaseType(String normalized) {
        int end = normalized.length();
        int space = normalized.indexOf(' ');
        int parameter = normalized.indexOf('(');
        if (space >= 0) {
            end = Math.min(end, space);
        }
        if (parameter >= 0) {
            end = Math.min(end, parameter);
        }
        return normalized.substring(0, end);
    }

    private static String normalizeWhitespace(String value) {
        return value.trim()
                .toUpperCase(Locale.ROOT)
                .replaceAll("\\s+", " ")
                .replaceAll("\\s*\\(\\s*", "(")
                .replaceAll("\\s*\\)", ")")
                .replaceAll("\\s*,\\s*", ",");
    }

    private static boolean containsForbiddenPunctuation(String value) {
        return value.contains(";") || value.contains("--") || value.contains("/*") || value.contains("*/")
                || value.indexOf('\'') >= 0 || value.indexOf('\"') >= 0 || value.indexOf('`') >= 0
                || value.indexOf('[') >= 0 || value.indexOf(']') >= 0 || value.indexOf('\\') >= 0;
    }

    public static final class ValidationResult {
        private final boolean valid;
        private final String normalized;
        private final String reason;

        private ValidationResult(boolean valid, String normalized, String reason) {
            this.valid = valid;
            this.normalized = normalized;
            this.reason = reason;
        }

        private static ValidationResult valid(String normalized) {
            return new ValidationResult(true, normalized, null);
        }

        private static ValidationResult invalid(String reason) {
            return new ValidationResult(false, null, reason);
        }

        public boolean isValid() {
            return valid;
        }

        public String getNormalized() {
            return normalized;
        }

        public String getReason() {
            return reason;
        }
    }
}

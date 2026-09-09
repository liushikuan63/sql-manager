package com.sqlmanager.engine.typemapping;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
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

    private static final Pattern TYPE_EXPRESSION = Pattern.compile(
            "^[A-Z][A-Z0-9_]*(?: [A-Z][A-Z0-9_]*)*(?:\\([A-Z0-9_]+(?:,[A-Z0-9_]+)?(?: (?:CHAR|BYTE))?\\))?"
                    + "(?: [A-Z][A-Z0-9_]*(?:\\([A-Z0-9_]+(?:,[A-Z0-9_]+)?(?: (?:CHAR|BYTE))?\\))?)*$");
    private static final Pattern PARAMETER_GROUP = Pattern.compile(
            "\\(([A-Z0-9_]+)(?:,([A-Z0-9_]+))?(?: (?:CHAR|BYTE))?\\)");
    private static final Pattern WORD = Pattern.compile("[A-Z][A-Z0-9_]*");
    private static final Pattern DECIMAL_LITERAL = Pattern.compile("[0-9]+");

    private static final Set<String> TEMPLATE_PARAMETERS = Collections.unmodifiableSet(new HashSet<>(
            Arrays.asList("N", "P", "S", "LEN", "LENGTH")));
    private static final Set<String> DANGEROUS_TOKENS = Collections.unmodifiableSet(new HashSet<>(
            Arrays.asList("ALTER", "CALL", "CHECK", "COLLATE", "COMMENT", "CONSTRAINT", "CREATE",
                    "DECLARE", "DEFAULT", "DELETE", "DROP", "EXEC", "EXECUTE", "FOREIGN", "FROM",
                    "GRANT", "INSERT", "INTO", "JOIN", "KEY", "MERGE", "PRIMARY", "REFERENCES",
                    "REVOKE", "SELECT", "SET", "TRUNCATE", "UNION", "UPDATE", "USE", "WHERE")));
    private static final Set<String> SQL_SERVER_MAX_TYPES = Collections.unmodifiableSet(new HashSet<>(
            Arrays.asList("VARCHAR", "NVARCHAR", "VARBINARY")));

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

        Matcher wordMatcher = WORD.matcher(normalized);
        while (wordMatcher.find()) {
            if (DANGEROUS_TOKENS.contains(wordMatcher.group())) {
                return ValidationResult.invalid("type expression contains a forbidden SQL keyword");
            }
        }

        String baseType = normalized.substring(0, normalized.indexOf(' ') >= 0
                ? normalized.indexOf(' ') : normalized.indexOf('(') >= 0
                ? normalized.indexOf('(') : normalized.length());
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

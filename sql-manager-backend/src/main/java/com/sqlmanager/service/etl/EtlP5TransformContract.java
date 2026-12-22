package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import static com.sqlmanager.service.etl.EtlGraphContract.identifier;
import static com.sqlmanager.service.etl.EtlGraphContract.invalid;
import static com.sqlmanager.service.etl.EtlGraphContract.text;

/**
 * P5 transform operators (MASK, EXPRESSION, JSON_EXTRACT, UNNEST), expanded JDBC dialects,
 * and HTTP Source v2 contract validators.
 */
public final class EtlP5TransformContract {
    public static final String MASK = "MASK";
    public static final String EXPRESSION = "EXPRESSION";
    public static final String JSON_EXTRACT = "JSON_EXTRACT";
    public static final String UNNEST = "UNNEST";

    public static final Set<String> P5_TRANSFORM_KINDS = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList(MASK, EXPRESSION, JSON_EXTRACT, UNNEST)));

    public static final Set<String> MASK_STRATEGIES = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList("PHONE", "ID_CARD", "EMAIL", "BANK_CARD", "NAME", "SHA256", "CUSTOM")));

    public static final Set<String> JSON_ERROR_POLICIES = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList("NULL", "REJECT", "DEFAULT")));

    public static final Set<String> SUPPORTED_JDBC_DIALECTS = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList(
                    "MYSQL", "TIDB", "OCEANBASE", "GBASE8A",
                    "POSTGRESQL", "OPENGAUSS", "GAUSSDB", "ANTDB", "POLARDB_PG", "KINGBASE",
                    "ORACLE", "SQLSERVER", "MSSQL", "CLICKHOUSE", "DORIS", "STARROCKS", "DAMENG", "DM")));

    public static final Set<String> HTTP_AUTH_TYPES = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList("NONE", "BEARER", "BASIC", "API_KEY", "OAUTH2")));

    public static final Set<String> HTTP_PAGINATION_MODES = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList("NONE", "PAGE_NUMBER", "OFFSET", "CURSOR")));

    private static final int MAX_UNNEST_EXPAND = 10000;
    private static final int MAX_HTTP_PAGES = 1000;

    private EtlP5TransformContract() { }

    public static boolean isP5Transform(String kind) {
        return kind != null && P5_TRANSFORM_KINDS.contains(kind);
    }

    public static boolean isSupportedJdbcDialect(String dialect) {
        return dialect != null && SUPPORTED_JDBC_DIALECTS.contains(dialect.toUpperCase(Locale.ROOT));
    }

    public static void validateConfig(String kind, JsonNode config) {
        if (config == null || !config.isObject()) {
            throw invalid("ETL_CONFIG_INVALID");
        }
        if (MASK.equals(kind)) {
            validateMask(config);
        } else if (EXPRESSION.equals(kind)) {
            validateExpression(config);
        } else if (JSON_EXTRACT.equals(kind)) {
            validateJsonExtract(config);
        } else if (UNNEST.equals(kind)) {
            validateUnnest(config);
        } else {
            throw invalid("ETL_OPERATOR_UNAVAILABLE");
        }
    }

    public static void validateMask(JsonNode config) {
        JsonNode rules = config.get("rules");
        if (rules == null || !rules.isArray() || rules.size() == 0 || rules.size() > 64) {
            throw invalid("ETL_MASK_RULES_INVALID");
        }
        for (JsonNode r : rules) {
            if (!r.isObject()) throw invalid("ETL_MASK_RULES_INVALID");
            identifier(r, "field", false);
            String strategy = text(r, "strategy", 32, false).toUpperCase(Locale.ROOT);
            if (!MASK_STRATEGIES.contains(strategy)) {
                throw invalid("ETL_MASK_STRATEGY_INVALID");
            }
        }
    }

    public static void validateExpression(JsonNode config) {
        JsonNode rules = config.get("rules");
        if (rules == null || !rules.isArray() || rules.size() == 0 || rules.size() > 32) {
            throw invalid("ETL_EXPRESSION_RULES_INVALID");
        }
        for (JsonNode r : rules) {
            if (!r.isObject()) throw invalid("ETL_EXPRESSION_RULES_INVALID");
            identifier(r, "targetField", false);
            String expr = text(r, "expression", 1024, false);
            if (expr.contains(";") || expr.toLowerCase(Locale.ROOT).contains("runtime.getruntime")) {
                throw invalid("ETL_EXPRESSION_UNSAFE");
            }
            text(r, "type", 32, false);
        }
    }

    private static final Pattern ARRAY_WILDCARD = Pattern.compile("\\[[\\x00-\\x20]*\\*[\\x00-\\x20]*]");
    private static final Pattern PROJECTION_STEP = Pattern.compile("[^\\[\\]*]*(?:\\[\\s*(\\*|[0-9]+)\\s*])?");

    static boolean hasArrayWildcard(String path) {
        return ARRAY_WILDCARD.matcher(path).find();
    }

    // Keep the wildcard grammar in sync with Worker TransformOperatorsP5. Do not reinterpret scalar paths.
    private static void validateProjection(String rawPath) {
        String path = rawPath.trim();
        if (path.startsWith("$.")) path = path.substring(2);
        else if (path.startsWith("$")) path = path.substring(1);
        for (String step : path.replace("][", "].[").split("\\.", -1)) {
            java.util.regex.Matcher matcher = PROJECTION_STEP.matcher(step);
            if (step.trim().isEmpty() || !matcher.matches()) throw invalid("ETL_JSON_EXTRACT_INVALID");
            String index = matcher.group(1);
            if (index != null && !"*".equals(index)) {
                try { Integer.parseInt(index); }
                catch (NumberFormatException overflow) { throw invalid("ETL_JSON_EXTRACT_INVALID"); }
            }
        }
    }

    public static void validateJsonExtract(JsonNode config) {
        JsonNode extractions = config.get("extractions");
        if (extractions == null || !extractions.isArray() || extractions.size() == 0 || extractions.size() > 64) {
            throw invalid("ETL_JSON_EXTRACT_INVALID");
        }
        String defaultSrc = config.has("sourceField") && !config.get("sourceField").isNull()
                ? identifier(config, "sourceField", false) : null;
        for (JsonNode e : extractions) {
            if (!e.isObject()) throw invalid("ETL_JSON_EXTRACT_INVALID");
            String src = e.has("sourceField") && !e.get("sourceField").isNull()
                    ? identifier(e, "sourceField", false) : defaultSrc;
            if (src == null) throw invalid("ETL_JSON_EXTRACT_SOURCE_REQUIRED");
            String path = text(e, "path", 256, false);
            if (hasArrayWildcard(path)) {
                validateProjection(path);
                if (e.hasNonNull("type") && !"STRING".equalsIgnoreCase(text(e, "type", 32, false))) {
                    throw invalid("ETL_JSON_EXTRACT_INVALID");
                }
            }
            identifier(e, "targetField", false);
            if (e.has("onError") && !e.get("onError").isNull()) {
                String onError = text(e, "onError", 16, false).toUpperCase(Locale.ROOT);
                if (!JSON_ERROR_POLICIES.contains(onError)) throw invalid("ETL_JSON_EXTRACT_ON_ERROR_INVALID");
            }
        }
    }

    public static void validateUnnest(JsonNode config) {
        identifier(config, "sourceField", false);
        identifier(config, "targetField", false);
        if (config.has("maxExpandPerRow") && !config.get("maxExpandPerRow").isNull()) {
            int max = config.get("maxExpandPerRow").asInt(-1);
            if (max < 1 || max > MAX_UNNEST_EXPAND) {
                throw invalid("ETL_UNNEST_MAX_EXPAND_INVALID");
            }
        }
    }

    public static void validateHttpSourceV2(JsonNode config) {
        if (config == null || !config.isObject()) throw invalid("ETL_HTTP_V2_INVALID");
        if (config.has("authType") && !config.get("authType").isNull()) {
            String auth = text(config, "authType", 16, false).toUpperCase(Locale.ROOT);
            if (!HTTP_AUTH_TYPES.contains(auth)) throw invalid("ETL_HTTP_AUTH_TYPE_INVALID");
        }
        if (config.has("method") && !config.get("method").isNull()) {
            String method = text(config, "method", 16, false).toUpperCase(Locale.ROOT);
            if (!"GET".equals(method) && !"POST".equals(method)) throw invalid("ETL_HTTP_METHOD_INVALID");
        }
        if (config.has("paginationMode") && !config.get("paginationMode").isNull()) {
            String pm = text(config, "paginationMode", 32, false).toUpperCase(Locale.ROOT);
            if (!HTTP_PAGINATION_MODES.contains(pm)) throw invalid("ETL_HTTP_PAGINATION_INVALID");
        }
        if (config.has("maxPages") && !config.get("maxPages").isNull()) {
            int maxPages = config.get("maxPages").asInt(-1);
            if (maxPages < 1 || maxPages > MAX_HTTP_PAGES) throw invalid("ETL_HTTP_MAX_PAGES_INVALID");
        }
    }
}

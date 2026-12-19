package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

final class EtlFileSchema {
    private EtlFileSchema() { }

    static ArrayNode validateConfig(JsonNode config) {
        EtlGraphContract.fields(config, "assetId", "format", "fields");
        String assetId = EtlGraphContract.text(config, "assetId", 36, false);
        if (!assetId.matches("[0-9a-f]{8}-[0-9a-f]{4}-8[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")) {
            throw EtlGraphContract.invalid("ETL_FILE_ID_INVALID");
        }
        String format = EtlGraphContract.text(config, "format", 16, false);
        if (!Arrays.asList("CSV", "JSON_ARRAY", "NDJSON", "XLSX").contains(format)) {
            throw EtlGraphContract.invalid("ETL_FILE_FORMAT_UNAVAILABLE");
        }
        return validateFields(config.get("fields"));
    }

    static final String[] HTTP_V2_OPTIONAL_FIELDS = {
            "method", "requestBody", "paginationMode", "pageParam", "sizeParam",
            "startPage", "pageSize", "cursorParam", "nextCursorPath", "recordsPath", "oauthTokenUrl"
    };

    static ArrayNode validateHttpConfig(JsonNode config) {
        EtlGraphContract.fields(config, "url", "format", "fields", "maxBytes", "maxPages", "retry",
                "secretRef", "authType", "authHeader",
                "method", "requestBody", "paginationMode", "pageParam", "sizeParam",
                "startPage", "pageSize", "cursorParam", "nextCursorPath", "recordsPath", "oauthTokenUrl");
        EtlGraphContract.text(config, "url", 4096, false);
        String format = EtlGraphContract.text(config, "format", 16, false);
        if (!Arrays.asList("CSV", "JSON_ARRAY", "NDJSON").contains(format)) {
            throw EtlGraphContract.invalid("ETL_HTTP_FORMAT_UNAVAILABLE");
        }
        EtlGraphContract.integer(config, "maxBytes", 1, 67108864);
        httpMaxPages(config);
        if (config.has("retry")) EtlHttpRetryContract.validate(config.get("retry"));
        if (config.has("secretRef")) {
            String ref = EtlGraphContract.text(config, "secretRef", 128, true);
            if (!ref.isEmpty() && !EtlRouteOutboundContract.isValidSecretRef(ref)) {
                throw EtlGraphContract.invalid("ETL_HTTP_AUTH_INVALID");
            }
        }
        if (config.has("authType")) {
            String auth = EtlGraphContract.text(config, "authType", 16, false).toUpperCase(java.util.Locale.ROOT);
            if (!EtlP5TransformContract.HTTP_AUTH_TYPES.contains(auth)) {
                throw EtlGraphContract.invalid("ETL_HTTP_AUTH_INVALID");
            }
        }
        if (config.has("authHeader")) {
            String header = EtlGraphContract.text(config, "authHeader", 64, true);
            if (!header.isEmpty() && !header.matches("[A-Za-z0-9_.-]{1,64}")) {
                throw EtlGraphContract.invalid("ETL_HTTP_AUTH_INVALID");
            }
        }
        if (config.has("method")) {
            boolean hasV2Field = config.has("requestBody") || config.has("paginationMode")
                    || config.has("pageParam") || config.has("sizeParam")
                    || config.has("startPage") || config.has("pageSize")
                    || config.has("cursorParam") || config.has("nextCursorPath")
                    || config.has("recordsPath") || config.has("oauthTokenUrl");
            if (!hasV2Field) {
                throw EtlGraphContract.invalid("ETL_UNKNOWN_FIELD");
            }
            String method = EtlGraphContract.text(config, "method", 16, false).toUpperCase(java.util.Locale.ROOT);
            if (!"GET".equals(method) && !"POST".equals(method)) {
                throw EtlGraphContract.invalid("ETL_HTTP_CONFIG_INVALID");
            }
        }
        if (config.has("requestBody")) {
            EtlGraphContract.text(config, "requestBody", 65536, true);
        }
        if (config.has("paginationMode")) {
            String mode = EtlGraphContract.text(config, "paginationMode", 32, false).toUpperCase(java.util.Locale.ROOT);
            if (!Arrays.asList("NONE", "PAGE_NUMBER", "OFFSET", "CURSOR").contains(mode)) {
                throw EtlGraphContract.invalid("ETL_HTTP_CONFIG_INVALID");
            }
        }
        if (config.has("oauthTokenUrl")) {
            String tokenUrl = EtlGraphContract.text(config, "oauthTokenUrl", 4096, true);
            if (!tokenUrl.isEmpty()) {
                EtlHttpPolicy.persistenceUrl(tokenUrl);
            }
        }
        if (config.has("pageParam")) EtlGraphContract.text(config, "pageParam", 64, true);
        if (config.has("sizeParam")) EtlGraphContract.text(config, "sizeParam", 64, true);
        if (config.has("cursorParam")) EtlGraphContract.text(config, "cursorParam", 64, true);
        if (config.has("startPage")) EtlGraphContract.integer(config, "startPage", 0, 100000);
        if (config.has("pageSize")) EtlGraphContract.integer(config, "pageSize", 1, 10000);
        if (config.has("nextCursorPath")) EtlGraphContract.text(config, "nextCursorPath", 256, true);
        if (config.has("recordsPath")) EtlGraphContract.text(config, "recordsPath", 256, true);
        return validateFields(config.get("fields"));
    }

    static int httpMaxPages(JsonNode config) {
        return config != null && config.has("maxPages")
                ? (int) EtlGraphContract.integer(config, "maxPages", 1, 100) : 1;
    }

    static ArrayNode validateFields(JsonNode fields) {
        if (fields == null || !fields.isArray() || fields.size() < 1 || fields.size() > 256) {
            throw EtlGraphContract.invalid("ETL_INVALID_ARRAY");
        }
        Set<String> names = new HashSet<>();
        for (JsonNode field : fields) {
            EtlGraphContract.fields(field, "name", "type", "nullable", "precision", "scale", "maxLength", "fractionalSecondPrecision");
            String name = EtlGraphContract.identifier(field, "name", false);
            if (!names.add(name)) throw EtlGraphContract.invalid("ETL_FILE_DUPLICATE_FIELD");
            String type = EtlGraphContract.text(field, "type", 32, false);
            if (!field.has("nullable") || !field.get("nullable").isBoolean()) {
                throw EtlGraphContract.invalid("ETL_FILE_SCHEMA_INVALID");
            }
            switch (type) {
                case "DECIMAL":
                    EtlGraphContract.fields(field, "name", "type", "nullable", "precision", "scale");
                    long precision = EtlGraphContract.integer(field, "precision", 1, 1000);
                    EtlGraphContract.integer(field, "scale", 0, precision);
                    break;
                case "STRING":
                case "BINARY":
                    EtlGraphContract.fields(field, "name", "type", "nullable", "maxLength");
                    EtlGraphContract.integer(field, "maxLength", 1, 1048576);
                    break;
                case "TIME":
                case "LOCAL_DATETIME":
                case "INSTANT":
                    EtlGraphContract.fields(field, "name", "type", "nullable", "fractionalSecondPrecision");
                    EtlGraphContract.integer(field, "fractionalSecondPrecision", 0, 9);
                    break;
                case "BOOLEAN":
                case "INT64":
                case "DATE":
                    EtlGraphContract.fields(field, "name", "type", "nullable");
                    break;
                default:
                    throw EtlGraphContract.invalid("ETL_FILE_TYPE_UNAVAILABLE");
            }
        }
        return (ArrayNode) fields;
    }
}

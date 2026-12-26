package com.sqlmanager.service.etl;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;

import java.io.IOException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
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
        return validateHttpConfig(config, false);
    }

    static ArrayNode validateHttpConfig(JsonNode config, boolean historical) {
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
        String auth = config.has("authType")
                ? EtlGraphContract.text(config, "authType", 16, false).toUpperCase(Locale.ROOT) : "";
        if ((!auth.isEmpty() && !EtlP5TransformContract.HTTP_AUTH_TYPES.contains(auth))
                || ("NONE".equals(auth) && !config.path("secretRef").asText().isEmpty())) {
            throw EtlGraphContract.invalid("ETL_HTTP_AUTH_INVALID");
        }
        if (config.has("authHeader")) {
            String header = EtlGraphContract.text(config, "authHeader", 64, true);
            if (!header.isEmpty() && ((!auth.isEmpty() && !"API_KEY".equals(auth))
                    || !header.matches("[A-Za-z0-9_.-]{1,64}")
                    || Arrays.asList("host", "content-length", "transfer-encoding", "connection", "cookie",
                    "proxy-authorization", "content-type", "accept-encoding").contains(header.toLowerCase(Locale.ROOT)))) {
                throw EtlGraphContract.invalid("ETL_HTTP_AUTH_INVALID");
            }
        }
        String method = config.has("method")
                ? EtlGraphContract.text(config, "method", 16, false).toUpperCase(Locale.ROOT) : "GET";
        String mode = config.has("paginationMode")
                ? EtlGraphContract.text(config, "paginationMode", 32, false).toUpperCase(Locale.ROOT) : "NONE";
        if (!("GET".equals(method) || "POST".equals(method)) || !EtlP5TransformContract.HTTP_PAGINATION_MODES.contains(mode)) {
            throw invalidHttpConfig();
        }
        if (config.has("requestBody")) {
            if (!"POST".equals(method)) throw invalidHttpConfig();
            validateHttpRequestBody(EtlGraphContract.text(config, "requestBody", 65536, false));
        }
        if ("OAUTH2".equals(auth)) {
            EtlHttpPolicy.persistenceUrl(EtlGraphContract.text(config, "oauthTokenUrl", 4096, false));
        } else if (config.has("oauthTokenUrl")) {
            throw invalidHttpConfig();
        }
        // V2 parses JSON arrays; status retries belong to the original Link-based GET transport.
        if (("POST".equals(method) || !"NONE".equals(mode) || "OAUTH2".equals(auth)
                || !config.path("recordsPath").asText().isEmpty())
                && (!"JSON_ARRAY".equals(format) || config.has("retry"))) throw invalidHttpConfig();
        validatePagination(config, mode, historical);
        return validateFields(config.get("fields"));
    }

    static boolean hasHttpV2Options(JsonNode config) {
        for (String key : HTTP_V2_OPTIONAL_FIELDS) if (config.has(key)) return true;
        return "OAUTH2".equalsIgnoreCase(config.path("authType").asText());
    }

    private static void validatePagination(JsonNode config, String mode, boolean historical) {
        boolean numbered = "PAGE_NUMBER".equals(mode) || "OFFSET".equals(mode);
        if (!numbered && (config.has("pageParam") || config.has("sizeParam")
                || config.has("startPage") || config.has("pageSize"))) throw invalidHttpConfig();
        // A root array cannot also expose a cursor field on the response object.
        boolean cursor = "CURSOR".equals(mode);
        // Older published snapshots could omit the path or explicitly address the root.
        boolean requireNestedRecords = cursor && !historical;
        if (requireNestedRecords || config.has("recordsPath")) {
            validateHttpPath(config, "recordsPath", !requireNestedRecords);
        }
        if (cursor) {
            validateHttpPath(config, "nextCursorPath", false);
        } else if (config.has("nextCursorPath") || config.has("cursorParam")) {
            throw invalidHttpConfig();
        }
        for (String key : Arrays.asList("pageParam", "sizeParam", "cursorParam")) {
            if (!config.has(key)) continue;
            String param = EtlGraphContract.text(config, key, 64, false);
            if (!param.matches("[A-Za-z0-9_.-]+")) throw invalidHttpConfig();
            // Apply the same query-key policy as for parameters present in the original URL.
            EtlHttpPolicy.persistenceUrl("https://example.invalid/?" + param + "=1");
        }
        if (config.has("startPage")) EtlGraphContract.integer(config, "startPage", 0, 100000);
        if (config.has("pageSize")) EtlGraphContract.integer(config, "pageSize", 1, 10000);
        if (config.has("sizeParam") && !config.has("pageSize")) throw invalidHttpConfig();
        if (config.has("pageSize")) {
            boolean offset = "OFFSET".equals(mode);
            String page = config.path("pageParam").asText(offset ? "offset" : "page");
            String size = config.path("sizeParam").asText(offset ? "limit" : "size");
            if (page.equals(size)) throw invalidHttpConfig();
        }
    }

    private static void validateHttpPath(JsonNode config, String field, boolean rootAllowed) {
        String path = EtlGraphContract.text(config, field, 256, rootAllowed);
        if (rootAllowed && (path.isEmpty() || "$".equals(path))) return;
        if (!path.matches("(\\$\\.)?[A-Za-z0-9_-]+(\\.[A-Za-z0-9_-]+)*")) throw invalidHttpConfig();
    }

    private static final JsonFactory HTTP_BODY_JSON = new JsonFactory().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);

    /** JSON embedded in a string bypasses the normal recursive definition key check. Never surface parser input. */
    static void validateHttpRequestBody(String body) {
        if (body == null || body.length() > 65536) throw invalidHttpConfig();
        try (JsonParser parser = HTTP_BODY_JSON.createParser(body)) {
            int depth = 0;
            int roots = 0;
            for (JsonToken token; (token = parser.nextToken()) != null; ) {
                if (depth == 0 && ++roots != 1) throw invalidHttpConfig();
                if (token.isStructStart() && ++depth > 32) throw invalidHttpConfig();
                if (token.isStructEnd()) depth--;
                if (token == JsonToken.FIELD_NAME) {
                    String key = parser.getCurrentName().replaceAll("[^a-zA-Z0-9]", "").toLowerCase(Locale.ROOT);
                    if (Arrays.asList("password", "passwd", "pwd", "secret", "clientsecret", "credentials", "credential",
                            "username", "token", "accesstoken", "refreshtoken", "apikey", "accesskey", "secretkey",
                            "privatekey", "url", "jdbcurl", "connectionurl", "connectionstring", "authorization",
                            "cookie", "session", "sessionid", "bearer").contains(key)) throw invalidHttpConfig();
                }
            }
            if (roots != 1) throw invalidHttpConfig();
        } catch (IOException invalid) {
            throw invalidHttpConfig();
        }
    }

    private static EtlGraphContract.ContractException invalidHttpConfig() {
        return EtlGraphContract.invalid("ETL_HTTP_CONFIG_INVALID");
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

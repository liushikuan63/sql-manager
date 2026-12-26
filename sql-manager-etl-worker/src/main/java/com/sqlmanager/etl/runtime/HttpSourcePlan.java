package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.sqlmanager.etl.connector.file.FileRecordSource;
import com.sqlmanager.etl.connector.file.RecordFileLimits;
import com.sqlmanager.etl.connector.http.HttpEndpointPolicy;
import com.sqlmanager.etl.connector.http.HttpRecordSource;
import com.sqlmanager.etl.connector.http.HttpSourceV2Executor;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.runtime.RecordSnapshotSupport.FieldSpec;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** One immutable HTTP input contract shared by JDBC and file-output capabilities. */
final class HttpSourcePlan {
    private static final List<String> FROZEN_OPTIONS = List.of("secretRef", "authType", "authHeader",
            "method", "requestBody", "paginationMode", "pageParam", "sizeParam", "startPage", "pageSize",
            "cursorParam", "nextCursorPath", "recordsPath", "oauthTokenUrl");
    private static final Set<String> RESERVED_HEADERS = Set.of("host", "content-length", "transfer-encoding",
            "connection", "cookie", "proxy-authorization", "content-type", "accept-encoding");

    private static final Set<String> SENSITIVE_BODY_KEYS = Set.of("password", "passwd", "pwd", "secret", "clientsecret",
            "credentials", "credential", "username", "token", "accesstoken", "refreshtoken", "apikey", "accesskey",
            "secretkey", "privatekey", "url", "jdbcurl", "connectionurl", "connectionstring", "authorization",
            "cookie", "session", "sessionid", "bearer");

    final String nodeId;
    final String url;
    final String origin;
    final String policyId;
    final String policyHash;
    final long maxBytes;
    final int maxPages;
    final int maxRetries;
    final FileRecordSource.Format format;
    final List<FieldSpec> fields;
    final RecordSchema schema;
    final String secretRef;
    final String authType;
    final String authHeader;
    final String method;
    final String requestBody;
    final String paginationMode;
    final String pageParam;
    final String sizeParam;
    final int startPage;
    final int pageSize;
    final String cursorParam;
    final String nextCursorPath;
    final String recordsPath;
    final String oauthTokenUrl;

    private HttpSourcePlan(JsonNode source, int maxRetries) throws IOException {
        nodeId = SnapshotPlan.nodeId(source, "nodeId");
        url = WorkerJson.text(source, "url", HttpEndpointPolicy.MAX_URL_LENGTH, false);
        origin = WorkerJson.text(source, "origin", HttpEndpointPolicy.MAX_URL_LENGTH, false);
        policyId = WorkerJson.text(source, "policyId", 64, false);
        policyHash = lowerHash(source, "policyHash");
        maxBytes = WorkerJson.integer(source, "maxBytes", 1, RecordFileLimits.MAX_BYTES);
        maxPages = (int) SnapshotPlan.optionalInteger(source, "maxPages", 1, 1, 100);
        this.maxRetries = maxRetries;
        format = FileRecordSource.Format.valueOf(WorkerJson.text(source, "format", 32, false));
        fields = List.copyOf(RecordSnapshotSupport.fields(WorkerJson.array(source, "fields", 1, 256)));
        schema = RecordSnapshotSupport.schema(fields);
        secretRef = source.has("secretRef") ? WorkerJson.text(source, "secretRef", 128, true) : "";
        authType = source.has("authType") ? WorkerJson.text(source, "authType", 16, false).toUpperCase(Locale.ROOT) : "";
        authHeader = source.has("authHeader") ? WorkerJson.text(source, "authHeader", 64, true) : "";
        method = source.has("method") ? WorkerJson.text(source, "method", 16, false).toUpperCase(Locale.ROOT) : "GET";
        requestBody = source.has("requestBody") ? WorkerJson.text(source, "requestBody", 65536, false) : null;
        paginationMode = source.has("paginationMode")
                ? WorkerJson.text(source, "paginationMode", 32, false).toUpperCase(Locale.ROOT) : "NONE";
        boolean offset = "OFFSET".equals(paginationMode);
        pageParam = source.has("pageParam") ? WorkerJson.text(source, "pageParam", 64, false) : (offset ? "offset" : "page");
        sizeParam = source.has("sizeParam") ? WorkerJson.text(source, "sizeParam", 64, false) : (offset ? "limit" : "size");
        startPage = (int) SnapshotPlan.optionalInteger(source, "startPage", offset ? 0 : 1, 0, 100000);
        pageSize = source.has("pageSize") ? (int) WorkerJson.integer(source, "pageSize", 1, 10000) : 0;
        cursorParam = source.has("cursorParam") ? WorkerJson.text(source, "cursorParam", 64, false) : "cursor";
        nextCursorPath = source.has("nextCursorPath") ? WorkerJson.text(source, "nextCursorPath", 256, false) : "";
        recordsPath = source.has("recordsPath") ? WorkerJson.text(source, "recordsPath", 256, true) : "";
        oauthTokenUrl = source.has("oauthTokenUrl") ? WorkerJson.text(source, "oauthTokenUrl", 4096, false) : "";
        validateOptions(source);
    }

    static void allowedDagConfig(JsonNode config) throws IOException {
        WorkerJson.allowed(config, "url", "format", "fields", "maxBytes", "maxPages", "retry",
                "secretRef", "authType", "authHeader", "method", "requestBody", "paginationMode", "pageParam",
                "sizeParam", "startPage", "pageSize", "cursorParam", "nextCursorPath", "recordsPath", "oauthTokenUrl");
    }

    private void validateOptions(JsonNode source) throws IOException {
        if (!Set.of("GET", "POST").contains(method) || requestBody != null && !"POST".equals(method)
                || usesV2() && (format != FileRecordSource.Format.JSON_ARRAY || source.has("retry"))) throw WorkerJson.invalid();
        if (requestBody != null) validateRequestBody();
        validateAuth(source);
        validatePagination(source);
    }

    /** Match the publishing contract even when both copies of a frozen JSON string are malformed. */
    private void validateRequestBody() throws IOException {
        try (JsonParser parser = WorkerJson.JSON.getFactory().createParser(requestBody)) {
            int depth = 0;
            int roots = 0;
            for (JsonToken token; (token = parser.nextToken()) != null; ) {
                if (depth == 0 && ++roots != 1) throw WorkerJson.invalid();
                if (token.isStructStart() && ++depth > 32) throw WorkerJson.invalid();
                if (token.isStructEnd()) depth--;
                if (token == JsonToken.FIELD_NAME) {
                    String key = parser.currentName().replaceAll("[^a-zA-Z0-9]", "").toLowerCase(Locale.ROOT);
                    if (SENSITIVE_BODY_KEYS.contains(key)) throw WorkerJson.invalid();
                }
            }
            if (roots != 1) throw WorkerJson.invalid();
        }
    }

    private void validateAuth(JsonNode source) throws IOException {
        if (!Set.of("", "NONE", "BASIC", "BEARER", "API_KEY", "OAUTH2").contains(authType)
                || !secretRef.isEmpty() && (!secretRef.matches("[A-Za-z0-9._:/@-]+") || "NONE".equals(authType))
                || secretRef.isEmpty() && !authType.isEmpty() && !"NONE".equals(authType)
                || "OAUTH2".equals(authType) != source.has("oauthTokenUrl")) throw WorkerJson.invalid();
        if (!authHeader.isEmpty() && (!authType.isEmpty() && !"API_KEY".equals(authType)
                || !authHeader.matches("[A-Za-z0-9_.-]+") || RESERVED_HEADERS.contains(authHeader.toLowerCase(Locale.ROOT)))) {
            throw WorkerJson.invalid();
        }
        if (!oauthTokenUrl.isEmpty()) HttpEndpointPolicy.canonicalUrl(oauthTokenUrl);
    }

    private void validatePagination(JsonNode source) throws IOException {
        HttpSourceV2Executor.PaginationMode mode = HttpSourceV2Executor.PaginationMode.valueOf(paginationMode);
        if (mode != HttpSourceV2Executor.PaginationMode.OFFSET && mode != HttpSourceV2Executor.PaginationMode.PAGE_NUMBER
                && (source.has("pageParam") || source.has("sizeParam") || source.has("startPage") || source.has("pageSize"))) {
            throw WorkerJson.invalid();
        }
        boolean rootArray = recordsPath.isEmpty() || "$".equals(recordsPath);
        if (!rootArray && !validPath(recordsPath)) throw WorkerJson.invalid();
        if (mode == HttpSourceV2Executor.PaginationMode.CURSOR) {
            if (rootArray || !validPath(nextCursorPath)) throw WorkerJson.invalid();
        } else if (source.has("cursorParam") || source.has("nextCursorPath")) throw WorkerJson.invalid();
        if (!pageParam.matches("[A-Za-z0-9_.-]+") || !sizeParam.matches("[A-Za-z0-9_.-]+")
                || !cursorParam.matches("[A-Za-z0-9_.-]+") || pageSize > 0 && pageParam.equals(sizeParam)
                || source.has("sizeParam") && pageSize == 0) throw WorkerJson.invalid();
    }

    private static boolean validPath(String path) {
        return path.matches("(\\$\\.)?[A-Za-z0-9_-]+(\\.[A-Za-z0-9_-]+)*");
    }

    static HttpSourcePlan parse(JsonNode source, JsonNode sourceNode, String capability) throws IOException {
        try {
            boolean dagV7 = FileDagProgram.ROUTE_OUTBOUND_CAPABILITY.equals(capability);
            if (dagV7) {
                WorkerJson.allowed(source, "nodeId", "kind", "url", "origin", "policyId", "policyHash",
                        "format", "maxBytes", "maxPages", "fields", "retry", "secretRef", "authType", "authHeader",
                        "method", "requestBody", "paginationMode", "pageParam", "sizeParam",
                        "startPage", "pageSize", "cursorParam", "nextCursorPath", "recordsPath", "oauthTokenUrl");
            } else {
                WorkerJson.allowed(source, "nodeId", "kind", "url", "origin", "policyId", "policyHash",
                        "format", "maxBytes", "maxPages", "fields", "retry", "secretRef", "authType", "authHeader");
            }
            JsonNode config = WorkerJson.object(sourceNode, "config");
            if (dagV7) {
                allowedDagConfig(config);
                if ("XLSX".equals(config.path("format").asText())) throw WorkerJson.invalid();
            } else {
                WorkerJson.allowed(config, "url", "format", "fields", "maxBytes", "maxPages", "retry",
                        "secretRef", "authType", "authHeader");
            }
            // A missing option and an explicit value (including zero) are different frozen contracts.
            for (String key : FROZEN_OPTIONS) {
                if (source.path(key).isNull() || !source.path(key).equals(config.path(key))) throw WorkerJson.invalid();
            }
            int maxRetries;
            if (dagV7) {
                if (!source.path("retry").equals(config.path("retry"))) throw WorkerJson.invalid();
                maxRetries = 0;
                if (source.has("retry")) {
                    JsonNode retry = WorkerJson.object(source, "retry");
                    WorkerJson.fields(retry, "policyId", "maxRetries");
                    if (!"http-status-retry-v1".equals(WorkerJson.text(retry, "policyId", 64, false))) throw WorkerJson.invalid();
                    maxRetries = (int) WorkerJson.integer(retry, "maxRetries", 0, 3);
                }
            } else {
                maxRetries = HttpRetryContract.maxRetries(source, capability);
                if (maxRetries != HttpRetryContract.maxRetries(config, capability)) throw WorkerJson.invalid();
            }
            String url = WorkerJson.text(source, "url", HttpEndpointPolicy.MAX_URL_LENGTH, false);
            if (!"HTTP_SOURCE".equals(WorkerJson.text(sourceNode, "kind", 32, false))
                    || source.has("kind") && !"HTTP_SOURCE".equals(WorkerJson.text(source, "kind", 32, false))
                    || !dagV7 && "OAUTH2".equalsIgnoreCase(source.path("authType").asText())
                    || !SnapshotPlan.nodeId(source, "nodeId").equals(SnapshotPlan.nodeId(sourceNode, "id"))
                    || !url.equals(HttpEndpointPolicy.canonicalUrl(url))
                    || !url.equals(HttpEndpointPolicy.canonicalUrl(WorkerJson.text(config, "url", HttpEndpointPolicy.MAX_URL_LENGTH, false)))
                    || !WorkerJson.text(source, "origin", HttpEndpointPolicy.MAX_URL_LENGTH, false).equals(HttpEndpointPolicy.canonicalOrigin(url))
                    || !"http-public-v1".equals(WorkerJson.text(source, "policyId", 64, false))
                    || !WorkerJson.text(source, "format", 32, false).equals(WorkerJson.text(config, "format", 32, false))
                    || WorkerJson.integer(source, "maxBytes", 1, RecordFileLimits.MAX_BYTES) != WorkerJson.integer(config, "maxBytes", 1, RecordFileLimits.MAX_BYTES)
                    || SnapshotPlan.optionalInteger(source, "maxPages", 1, 1, 100) != SnapshotPlan.optionalInteger(config, "maxPages", 1, 1, 100)
                    || !WorkerJson.array(source, "fields", 1, 256).equals(WorkerJson.array(config, "fields", 1, 256))) throw WorkerJson.invalid();
            return new HttpSourcePlan(source, maxRetries);
        } catch (IOException | RuntimeException failure) {
            throw WorkerJson.invalid();
        }
    }

    HttpEndpointPolicy policy(JsonNode http) throws IOException {
        try {
            WorkerJson.fields(http, "policyId", "policyHash", "allowedOrigins");
            if (!policyId.equals(WorkerJson.text(http, "policyId", 64, false))
                    || !WorkerJson.sameHash(policyHash, lowerHash(http, "policyHash"))) throw WorkerJson.invalid();
            ArrayNode allowed = WorkerJson.array(http, "allowedOrigins", 1, HttpEndpointPolicy.MAX_ORIGINS);
            List<String> origins = new ArrayList<>(allowed.size());
            String previous = null;
            for (JsonNode value : allowed) {
                if (!value.isTextual()) throw WorkerJson.invalid();
                String current = value.textValue();
                if (!current.equals(HttpEndpointPolicy.canonicalOrigin(current))
                        || previous != null && previous.compareTo(current) >= 0) throw WorkerJson.invalid();
                origins.add(current);
                previous = current;
            }
            if (!origins.contains(origin) || !WorkerJson.sameHash(policyHash, WorkerJson.snapshotHash(allowed))) throw WorkerJson.invalid();
            if (!oauthTokenUrl.isEmpty() && !origins.contains(HttpEndpointPolicy.canonicalOrigin(oauthTokenUrl))) throw WorkerJson.invalid();
            return new HttpEndpointPolicy(new LinkedHashSet<>(origins), InetAddress::getAllByName);
        } catch (IOException | RuntimeException failure) {
            throw WorkerJson.invalid();
        }
    }

    RecordSource source(HttpEndpointPolicy policy, ExecutionHooks hooks, long startedNanos,
                        long maxRows, int maxValueBytes, int timeoutSeconds) {
        return source(policy, hooks, startedNanos, maxRows, maxValueBytes, timeoutSeconds, Map.of());
    }

    RecordSource source(HttpEndpointPolicy policy, ExecutionHooks hooks, long startedNanos,
                        long maxRows, int maxValueBytes, int timeoutSeconds, Map<String, String> secrets) {
        RecordFileLimits limits = new RecordFileLimits(RecordFileLimits.MAX_BYTES, maxRows,
                maxValueBytes, RecordFileLimits.MAX_RECORD_BYTES);
        long deadlineNanos = startedNanos + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        String secret = secretRef.isEmpty() || secrets == null ? null : secrets.get(secretRef);
        if (!secretRef.isEmpty() && (secret == null || secret.isBlank() || secret.chars().anyMatch(Character::isISOControl))) {
            throw new IllegalArgumentException("HTTP_SOURCE_SECRET_MISSING");
        }
        if (policy == null || hooks == null) throw new IllegalArgumentException("HTTP_ARGUMENT");
        boolean oauth = "OAUTH2".equals(authType);
        Map<String, String> headers = oauth ? Map.of() : resolveAuthHeaders(secret);
        if (usesV2()) {
            HttpSourceV2Executor.RequestSpec spec = new HttpSourceV2Executor.RequestSpec(url, method, headers, requestBody,
                    oauth ? HttpSourceV2Executor.AuthType.OAUTH2 : HttpSourceV2Executor.AuthType.NONE,
                    oauth ? secret : null, null, null, null, null,
                    HttpSourceV2Executor.PaginationMode.valueOf(paginationMode), pageParam, sizeParam, startPage, pageSize,
                    cursorParam, nextCursorPath, maxPages, recordsPath, timeoutSeconds, oauthTokenUrl);
            return checkedSource(new RecordSource() {
                @Override public void read(RowConsumer consumer) throws Exception {
                    new HttpSourceV2Executor().read(spec, policy, schema, limits, maxBytes, deadlineNanos, hooks, consumer);
                }
                @Override public void close() { /* read owns the HTTP client and closes it before returning. */ }
            });
        }
        return checkedSource(new HttpRecordSource(url, schema, limits, format, maxBytes, maxPages, maxRetries,
                policy, hooks, deadlineNanos, headers));
    }

    boolean usesV2() {
        return "POST".equals(method) || "OAUTH2".equals(authType) || !"NONE".equals(paginationMode) || !recordsPath.isEmpty();
    }

    private Map<String, String> resolveAuthHeaders(String secretValue) {
        if (secretValue == null) return Map.of();
        if ("API_KEY".equals(authType) || !authHeader.isEmpty()) {
            String headerName = authHeader.isEmpty() ? "X-API-Key" : authHeader;
            return Map.of(headerName, secretValue);
        }
        if ("BASIC".equals(authType)) {
            String encoded = secretValue.regionMatches(true, 0, "Basic ", 0, 6)
                    ? secretValue
                    : "Basic " + Base64.getEncoder().encodeToString(secretValue.getBytes(StandardCharsets.UTF_8));
            return Map.of("Authorization", encoded);
        }
        String value = secretValue.contains(" ") ? secretValue : "Bearer " + secretValue;
        return Map.of("Authorization", value);
    }

    RecordSource checkedSource(RecordSource delegate) {
        return new RecordSource() {
            @Override public void read(RowConsumer consumer) throws Exception {
                delegate.read(row -> {
                    RecordSnapshotSupport.checkRow(schema, fields, row, "HTTP_FIELD_LIMIT");
                    consumer.accept(row);
                });
            }
            @Override public void close() throws Exception { delegate.close(); }
        };
    }

    private static String lowerHash(JsonNode node, String field) throws IOException {
        String hash = WorkerJson.text(node, field, 64, false);
        if (!hash.matches("[0-9a-f]{64}")) throw WorkerJson.invalid();
        return hash;
    }
}

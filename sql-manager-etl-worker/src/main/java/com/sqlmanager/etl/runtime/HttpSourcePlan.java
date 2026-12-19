package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.sqlmanager.etl.connector.file.FileRecordSource;
import com.sqlmanager.etl.connector.file.RecordFileLimits;
import com.sqlmanager.etl.connector.http.HttpEndpointPolicy;
import com.sqlmanager.etl.connector.http.HttpRecordSource;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.runtime.RecordSnapshotSupport.FieldSpec;

import java.io.IOException;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** One immutable HTTP input contract shared by JDBC and file-output capabilities. */
final class HttpSourcePlan {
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
        secretRef = source.has("secretRef") && !source.get("secretRef").isNull()
                ? WorkerJson.text(source, "secretRef", 256, true) : "";
        authType = source.has("authType") && !source.get("authType").isNull()
                ? WorkerJson.text(source, "authType", 32, true) : "";
        authHeader = source.has("authHeader") && !source.get("authHeader").isNull()
                ? WorkerJson.text(source, "authHeader", 64, true) : "";
        method = source.has("method") && !source.get("method").isNull()
                ? WorkerJson.text(source, "method", 16, false).toUpperCase(java.util.Locale.ROOT) : "GET";
        requestBody = source.has("requestBody") && !source.get("requestBody").isNull()
                ? WorkerJson.text(source, "requestBody", 65536, true) : null;
        paginationMode = source.has("paginationMode") && !source.get("paginationMode").isNull()
                ? WorkerJson.text(source, "paginationMode", 32, false).toUpperCase(java.util.Locale.ROOT) : "NONE";
        pageParam = source.has("pageParam") && !source.get("pageParam").isNull()
                ? WorkerJson.text(source, "pageParam", 64, true) : "page";
        sizeParam = source.has("sizeParam") && !source.get("sizeParam").isNull()
                ? WorkerJson.text(source, "sizeParam", 64, true) : "size";
        startPage = (int) SnapshotPlan.optionalInteger(source, "startPage", 1, 0, 100000);
        pageSize = (int) SnapshotPlan.optionalInteger(source, "pageSize", 0, 0, 10000);
        cursorParam = source.has("cursorParam") && !source.get("cursorParam").isNull()
                ? WorkerJson.text(source, "cursorParam", 64, true) : "cursor";
        nextCursorPath = source.has("nextCursorPath") && !source.get("nextCursorPath").isNull()
                ? WorkerJson.text(source, "nextCursorPath", 256, true) : "";
        recordsPath = source.has("recordsPath") && !source.get("recordsPath").isNull()
                ? WorkerJson.text(source, "recordsPath", 256, true) : "";
        oauthTokenUrl = source.has("oauthTokenUrl") && !source.get("oauthTokenUrl").isNull()
                ? WorkerJson.text(source, "oauthTokenUrl", 4096, true) : "";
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
                WorkerJson.allowed(config, "url", "format", "fields", "maxBytes", "maxPages", "retry",
                        "secretRef", "authType", "authHeader",
                        "method", "requestBody", "paginationMode", "pageParam", "sizeParam",
                        "startPage", "pageSize", "cursorParam", "nextCursorPath", "recordsPath", "oauthTokenUrl");
            } else {
                WorkerJson.allowed(config, "url", "format", "fields", "maxBytes", "maxPages", "retry",
                        "secretRef", "authType", "authHeader");
            }
            int maxRetries;
            if (dagV7) {
                if (source.has("retry") != config.has("retry")) throw WorkerJson.invalid();
                if (source.has("retry")) {
                    JsonNode r1 = WorkerJson.object(source, "retry");
                    JsonNode r2 = WorkerJson.object(config, "retry");
                    WorkerJson.fields(r1, "policyId", "maxRetries");
                    WorkerJson.fields(r2, "policyId", "maxRetries");
                    maxRetries = (int) WorkerJson.integer(r1, "maxRetries", 0, 3);
                    if (maxRetries != (int) WorkerJson.integer(r2, "maxRetries", 0, 3)) throw WorkerJson.invalid();
                } else {
                    maxRetries = 0;
                }
            } else {
                maxRetries = HttpRetryContract.maxRetries(source, capability);
                if (maxRetries != HttpRetryContract.maxRetries(config, capability)) throw WorkerJson.invalid();
            }
            String url = WorkerJson.text(source, "url", HttpEndpointPolicy.MAX_URL_LENGTH, false);
            if (!"HTTP_SOURCE".equals(WorkerJson.text(sourceNode, "kind", 32, false))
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
            return new HttpEndpointPolicy(new LinkedHashSet<>(origins), InetAddress::getAllByName);
        } catch (IOException | RuntimeException failure) {
            throw WorkerJson.invalid();
        }
    }

    RecordSource source(HttpEndpointPolicy policy, ExecutionHooks hooks, long startedNanos,
                        long maxRows, int maxValueBytes, int timeoutSeconds) {
        return source(policy, hooks, startedNanos, maxRows, maxValueBytes, timeoutSeconds, java.util.Map.of());
    }

    RecordSource source(HttpEndpointPolicy policy, ExecutionHooks hooks, long startedNanos,
                        long maxRows, int maxValueBytes, int timeoutSeconds, java.util.Map<String, String> secrets) {
        RecordFileLimits limits = new RecordFileLimits(RecordFileLimits.MAX_BYTES, maxRows,
                maxValueBytes, RecordFileLimits.MAX_RECORD_BYTES);
        long deadlineNanos = startedNanos + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        java.util.Map<String, String> headers = "OAUTH2".equalsIgnoreCase(authType)
                ? java.util.Map.of() : resolveAuthHeaders(secrets);
        if (usesV2()) {
            String rawSecret = (secretRef != null && !secretRef.isEmpty() && secrets != null)
                    ? secrets.get(secretRef) : null;
            return checkedSource(v2RecordSource(policy, headers, rawSecret, maxRows, timeoutSeconds));
        }
        return checkedSource(new HttpRecordSource(url, schema, limits, format, maxBytes, maxPages, maxRetries,
                policy, hooks, deadlineNanos, headers));
    }

    boolean usesV2() {
        return "POST".equalsIgnoreCase(method)
                || "OAUTH2".equalsIgnoreCase(authType)
                || (paginationMode != null && !"NONE".equalsIgnoreCase(paginationMode))
                || (recordsPath != null && !recordsPath.isBlank());
    }

    private RecordSource v2RecordSource(HttpEndpointPolicy policy, java.util.Map<String, String> headers,
                                        String rawSecret, long maxRows, int timeoutSeconds) {
        return new RecordSource() {
            @Override
            public void read(RowConsumer consumer) throws Exception {
                com.sqlmanager.etl.connector.http.HttpSourceV2Executor executor =
                        new com.sqlmanager.etl.connector.http.HttpSourceV2Executor();
                com.sqlmanager.etl.connector.http.HttpSourceV2Executor.PaginationMode pMode =
                        com.sqlmanager.etl.connector.http.HttpSourceV2Executor.PaginationMode.valueOf(
                                paginationMode == null || paginationMode.isBlank() ? "NONE" : paginationMode);
                com.sqlmanager.etl.connector.http.HttpSourceV2Executor.AuthType v2Auth;
                String apiKeyName = null;
                String apiKeyLocation = null;
                if ("OAUTH2".equalsIgnoreCase(authType)) {
                    v2Auth = com.sqlmanager.etl.connector.http.HttpSourceV2Executor.AuthType.OAUTH2;
                } else if ("API_KEY_QUERY".equalsIgnoreCase(authType)) {
                    v2Auth = com.sqlmanager.etl.connector.http.HttpSourceV2Executor.AuthType.API_KEY;
                    apiKeyName = authHeader != null && !authHeader.isBlank() ? authHeader : "api_key";
                    apiKeyLocation = "QUERY";
                } else if ("API_KEY".equalsIgnoreCase(authType) && authHeader != null && authHeader.startsWith("query:")) {
                    v2Auth = com.sqlmanager.etl.connector.http.HttpSourceV2Executor.AuthType.API_KEY;
                    apiKeyName = authHeader.substring("query:".length());
                    apiKeyLocation = "QUERY";
                } else {
                    v2Auth = com.sqlmanager.etl.connector.http.HttpSourceV2Executor.AuthType.NONE;
                }
                com.sqlmanager.etl.connector.http.HttpSourceV2Executor.RequestSpec spec =
                        new com.sqlmanager.etl.connector.http.HttpSourceV2Executor.RequestSpec(
                                url, method, headers, requestBody,
                                v2Auth, rawSecret, null, null, apiKeyName, apiKeyLocation,
                                pMode, pageParam, sizeParam, startPage, pageSize,
                                cursorParam, nextCursorPath, maxPages, recordsPath, timeoutSeconds,
                                oauthTokenUrl);
                List<java.util.Map<String, Object>> rows = executor.fetchAll(spec, policy);
                long count = 0;
                for (java.util.Map<String, Object> rowMap : rows) {
                    if (++count > maxRows) {
                        throw new RecordSource.LimitExceeded(com.sqlmanager.etl.connector.jdbc.FailureCode.ROW_LIMIT_EXCEEDED);
                    }
                    List<Object> values = new ArrayList<>(schema.size());
                    for (int i = 0; i < schema.size(); i++) {
                        com.sqlmanager.etl.core.FieldDefinition fd = schema.field(i);
                        values.add(coerceV2Value(fd, rowMap.get(fd.name())));
                    }
                    consumer.accept(new com.sqlmanager.etl.core.TypedRecord(schema, values));
                }
            }

            @Override
            public void close() {
                // HttpSourceV2Executor closes its HTTP client per fetchAll call.
            }
        };
    }

    private static Object coerceV2Value(com.sqlmanager.etl.core.FieldDefinition fd, Object raw) {
        if (raw == null) return null;
        return switch (fd.type().name()) {
            case "STRING" -> String.valueOf(raw);
            case "INT64" -> raw instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(raw).trim());
            case "BOOLEAN" -> raw instanceof Boolean b ? b : Boolean.parseBoolean(String.valueOf(raw).trim());
            case "DECIMAL" -> raw instanceof java.math.BigDecimal bd ? bd : new java.math.BigDecimal(String.valueOf(raw).trim());
            case "DATE" -> raw instanceof java.time.LocalDate d ? d : java.time.LocalDate.parse(String.valueOf(raw).trim());
            case "TIMESTAMP_UTC", "TIMESTAMP" -> raw instanceof java.time.Instant inst ? inst : java.time.Instant.parse(String.valueOf(raw).trim());
            case "BINARY", "BYTES" -> raw instanceof byte[] b ? b : java.util.Base64.getDecoder().decode(String.valueOf(raw).trim());
            default -> raw;
        };
    }

    private java.util.Map<String, String> resolveAuthHeaders(java.util.Map<String, String> secrets) {
        if (secretRef == null || secretRef.isEmpty() || secrets == null) return java.util.Map.of();
        String secretValue = secrets.get(secretRef);
        if (secretValue == null || secretValue.isEmpty()) return java.util.Map.of();
        String type = authType == null ? "" : authType.trim().toUpperCase(java.util.Locale.ROOT);
        if ("API_KEY".equals(type) || (authHeader != null && !authHeader.isBlank())) {
            String headerName = (authHeader == null || authHeader.isBlank()) ? "X-API-Key" : authHeader.trim();
            return java.util.Map.of(headerName, secretValue);
        }
        if ("BASIC".equals(type)) {
            String encoded = secretValue.regionMatches(true, 0, "Basic ", 0, 6)
                    ? secretValue
                    : "Basic " + java.util.Base64.getEncoder().encodeToString(
                            secretValue.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.Map.of("Authorization", encoded);
        }
        String value = secretValue.contains(" ") ? secretValue : "Bearer " + secretValue;
        return java.util.Map.of("Authorization", value);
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

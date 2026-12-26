package com.sqlmanager.etl.connector.http;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.sqlmanager.etl.connector.file.JsonRecordCodec;
import com.sqlmanager.etl.connector.file.RecordFileLimits;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.RecordSchema;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.util.Timeout;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * P5-C: HTTP Source v2 client supporting Bearer/Basic/ApiKey auth, GET/POST with JSON body,
 * PAGE_NUMBER, OFFSET and CURSOR pagination, and JSONPath-lite recordsPath extraction.
 */
public final class HttpSourceV2Executor {
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .setNodeFactory(JsonNodeFactory.withExactBigDecimals(true));
    public static final int MAX_PAGES_HARD_CAP = 1000;

    public enum AuthType { NONE, BEARER, BASIC, API_KEY, OAUTH2 }
    public enum PaginationMode { NONE, PAGE_NUMBER, OFFSET, CURSOR }

    public record RequestSpec(
            String url,
            String method,
            Map<String, String> headers,
            String requestBody,
            AuthType authType,
            String authToken,
            String authUsername,
            String authPassword,
            String apiKeyName,
            String apiKeyLocation, // Header only, retained for existing request constructors.
            PaginationMode paginationMode,
            String pageParam,
            String sizeParam,
            int startPage,
            int pageSize,
            String cursorParam,
            String nextCursorPath,
            int maxPages,
            String recordsPath,
            int timeoutSeconds,
            String oauthTokenUrl
    ) {
        @Override public String toString() {
            return "RequestSpec[authType=" + authType + ", paginationMode=" + paginationMode + "]";
        }

        public RequestSpec(
                String url,
                String method,
                Map<String, String> headers,
                String requestBody,
                AuthType authType,
                String authToken,
                String authUsername,
                String authPassword,
                String apiKeyName,
                String apiKeyLocation,
                PaginationMode paginationMode,
                String pageParam,
                String sizeParam,
                int startPage,
                int pageSize,
                String cursorParam,
                String nextCursorPath,
                int maxPages,
                String recordsPath,
                int timeoutSeconds) {
            this(url, method, headers, requestBody, authType, authToken, authUsername, authPassword,
                    apiKeyName, apiKeyLocation, paginationMode, pageParam, sizeParam, startPage, pageSize,
                    cursorParam, nextCursorPath, maxPages, recordsPath, timeoutSeconds, null);
        }
    }

    public List<Map<String, Object>> fetchAll(RequestSpec spec) throws IOException {
        return fetchAll(spec, null);
    }

    public List<Map<String, Object>> fetchAll(RequestSpec spec, HttpEndpointPolicy policy) throws IOException {
        List<Map<String, Object>> rows = new ArrayList<>();
        try {
            readPages(spec, policy, Long.MAX_VALUE, Long.MAX_VALUE, null, (records, total) -> {
                if (total > MAX_TOTAL_ROWS) throw new IOException("HTTP_SOURCE_ROW_LIMIT_EXCEEDED");
                for (JsonNode item : records) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> row = MAPPER.convertValue(item, LinkedHashMap.class);
                    rows.add(row);
                }
            });
        } catch (IOException | RuntimeException failure) {
            throw failure;
        } catch (Exception ignored) {
            throw new IOException("HTTP_SOURCE_READ_FAILED");
        }
        return rows;
    }

    /** Use the same typed JSON and field limits as a legacy HTTP source. The budgets span all pages. */
    public void read(RequestSpec spec, HttpEndpointPolicy policy, RecordSchema schema, RecordFileLimits limits,
                     long maxBytes, long deadlineNanos, ExecutionHooks hooks, RecordSource.RowConsumer consumer) throws Exception {
        JsonRecordCodec codec = new JsonRecordCodec();
        readPages(spec, policy, maxBytes, deadlineNanos, hooks, (records, total) -> {
            if (total > limits.maxRows()) throw new RecordSource.LimitExceeded(FailureCode.ROW_LIMIT_EXCEEDED);
            byte[] data = MAPPER.writeValueAsBytes(records);
            codec.read(new ByteArrayInputStream(data), schema, limits, JsonRecordCodec.InputFormat.ARRAY, consumer::accept);
        });
    }

    @FunctionalInterface
    private interface PageConsumer {
        void accept(JsonNode records, long totalRows) throws Exception;
    }

    private void readPages(RequestSpec spec, HttpEndpointPolicy policy, long maxBytes, long deadlineNanos,
                           ExecutionHooks hooks, PageConsumer consumer) throws Exception {
        if (spec.authType() == AuthType.API_KEY && "QUERY".equalsIgnoreCase(spec.apiKeyLocation())) {
            throw new IOException("HTTP_SOURCE_AUTH_LOCATION_UNSUPPORTED");
        }
        int maxPages = Math.min(Math.max(1, spec.maxPages() <= 0 ? 100 : spec.maxPages()), MAX_PAGES_HARD_CAP);
        int timeoutSec = Math.min(Math.max(1, spec.timeoutSeconds() <= 0 ? 30 : spec.timeoutSeconds()), 120);
        checkActive(deadlineNanos, hooks);
        try (CloseableHttpClient client = HttpClients.custom()
                .disableRedirectHandling()
                .disableAutomaticRetries()
                .disableCookieManagement()
                .setConnectionManager(buildPinnedManagerIfApplicable(spec, policy))
                .setDefaultRequestConfig(requestConfig(timeoutSec, deadlineNanos))
                .build()) {
            RequestSpec effective = resolveOAuth2IfNeeded(client, spec, policy, deadlineNanos);
            int index = Math.max(0, effective.startPage());
            String cursor = null;
            Set<String> cursors = new HashSet<>();
            long remaining = maxBytes;
            long totalRows = 0;
            for (int page = 0; page < maxPages; page++) {
                if (page > 0 || spec.authType() == AuthType.OAUTH2) checkActive(deadlineNanos, hooks);
                if (remaining <= 0) throw new IOException("HTTP_BODY_LIMIT");
                String targetUrl = buildPageUrl(effective, index, cursor);
                if (policy != null) policy.authorize(targetUrl);
                byte[] body = executeOnce(client, effective, targetUrl, remaining, deadlineNanos, timeoutSec);
                remaining -= body.length;
                JsonNode root = parseResponse(body);
                JsonNode records = navigate(root, effective.recordsPath());
                if (records == null || !records.isArray()) throw new IOException("HTTP_SOURCE_RECORDS_PATH");
                for (JsonNode item : records) if (!item.isObject()) throw new IOException("HTTP_SOURCE_RECORD_INVALID");
                checkActive(deadlineNanos, hooks);
                totalRows += records.size();
                consumer.accept(records, totalRows);
                if (effective.paginationMode() == PaginationMode.CURSOR) {
                    JsonNode next = navigate(root, effective.nextCursorPath());
                    if (next == null || next.isNull() || next.isMissingNode()) break;
                    if (!next.isTextual() && !next.isIntegralNumber()) throw new IOException("HTTP_SOURCE_CURSOR_INVALID");
                    cursor = next.asText();
                    if (cursor.isBlank()) break;
                    if (!cursors.add(cursor)) throw new IOException("HTTP_PAGE_CYCLE");
                    if (page + 1 == maxPages) throw new IOException("HTTP_PAGE_LIMIT");
                } else {
                    if (effective.paginationMode() == null || effective.paginationMode() == PaginationMode.NONE
                            || records.isEmpty() || records.size() < effective.pageSize()) break;
                    int step = effective.pageSize() > 0 ? effective.pageSize() : records.size();
                    index += effective.paginationMode() == PaginationMode.OFFSET ? step : 1;
                }
            }
        }
    }

    private static void checkActive(long deadlineNanos, ExecutionHooks hooks) throws Exception {
        if (Thread.currentThread().isInterrupted()) throw new ExecutionHooks.Halt(FailureCode.CANCELLED);
        if (System.nanoTime() >= deadlineNanos) throw new IOException("HTTP_DEADLINE");
        if (hooks != null) hooks.checkMayWrite();
    }

    private static RequestConfig requestConfig(int timeoutSeconds, long deadlineNanos) throws IOException {
        long remaining = deadlineNanos == Long.MAX_VALUE ? Long.MAX_VALUE : deadlineNanos - System.nanoTime();
        if (remaining <= 0) throw new IOException("HTTP_DEADLINE");
        Timeout timeout = Timeout.ofMilliseconds(Math.max(1, Math.min(timeoutSeconds * 1000L, TimeUnit.NANOSECONDS.toMillis(remaining))));
        return RequestConfig.custom().setConnectionRequestTimeout(timeout).setResponseTimeout(timeout)
                .setRedirectsEnabled(false).build();
    }

    private static JsonNode parseResponse(byte[] body) throws IOException {
        try {
            JsonNode parsed = MAPPER.readTree(body);
            if (parsed == null || parsed.isMissingNode()) throw new IOException();
            return parsed;
        } catch (IOException | RuntimeException ignored) {
            // Parser messages can contain response bytes, including the OAuth access token.
            throw new IOException("HTTP_SOURCE_RESPONSE_INVALID");
        }
    }

    private org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager buildPinnedManagerIfApplicable(
            RequestSpec spec, HttpEndpointPolicy policy) throws IOException {
        if (policy == null) {
            return org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder.create().build();
        }
        // The OAuth issuer can have a different origin. Both sockets must dial an authorized address.
        Map<String, InetAddress> pinned = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        HttpEndpointPolicy.ValidatedTarget resource = policy.authorize(spec.url());
        pinned.put(resource.uri().getHost(), resource.pinnedAddresses().get(0));
        if (spec.authType() == AuthType.OAUTH2) {
            HttpEndpointPolicy.ValidatedTarget issuer = policy.authorize(spec.oauthTokenUrl());
            pinned.putIfAbsent(issuer.uri().getHost(), issuer.pinnedAddresses().get(0));
        }
        return org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder.create()
                .setDnsResolver(new org.apache.hc.client5.http.DnsResolver() {
                    @Override
                    public InetAddress[] resolve(String host) throws java.net.UnknownHostException {
                        InetAddress address = pinned.get(host);
                        if (address == null) throw new java.net.UnknownHostException("HTTP_SOURCE_HOST_UNBOUND");
                        return new InetAddress[] { address };
                    }

                    @Override
                    public String resolveCanonicalHostname(String host) {
                        return host;
                    }
                })
                .build();
    }

    private RequestSpec resolveOAuth2IfNeeded(
            CloseableHttpClient client, RequestSpec spec, HttpEndpointPolicy policy, long deadlineNanos) throws IOException {
        if (spec.authType() != AuthType.OAUTH2) {
            return spec;
        }
        if (spec.oauthTokenUrl() == null || spec.oauthTokenUrl().isBlank()) {
            throw new IOException("HTTP_SOURCE_OAUTH2_TOKEN_URL_MISSING");
        }
        com.sqlmanager.etl.runtime.WorkerNetworkGuard.validateHttpUrl(spec.oauthTokenUrl(), "HTTP_SOURCE_OAUTH2");
        if (policy != null) {
            policy.authorize(spec.oauthTokenUrl());
        }
        String clientId = spec.authUsername() != null ? spec.authUsername() : "";
        String clientSecret = spec.authPassword() != null ? spec.authPassword() : "";
        if (clientId.isEmpty() && spec.authToken() != null && spec.authToken().contains(":")) {
            int idx = spec.authToken().indexOf(':');
            clientId = spec.authToken().substring(0, idx);
            clientSecret = spec.authToken().substring(idx + 1);
        }
        if (clientId.isBlank() || clientSecret.isBlank()) throw new IOException("HTTP_SOURCE_OAUTH2_CREDENTIALS_INVALID");
        HttpPost post = new HttpPost(spec.oauthTokenUrl());
        String form = "grant_type=client_credentials&client_id=" + enc(clientId)
                + "&client_secret=" + enc(clientSecret);
        post.setEntity(new StringEntity(form, ContentType.APPLICATION_FORM_URLENCODED));
        byte[] tokenBody = client.execute(post, resp -> {
            int code = resp.getCode();
            byte[] b = resp.getEntity() == null ? new byte[0] : readBoundedBody(resp.getEntity(), MAX_RESPONSE_BYTES, deadlineNanos);
            if (code < 200 || code >= 300) {
                throw new IOException("HTTP_SOURCE_OAUTH2_STATUS_" + code);
            }
            return b;
        });
        JsonNode tokenJson = parseResponse(tokenBody);
        String accessToken = tokenJson.path("access_token").textValue();
        if (accessToken == null || accessToken.isBlank() || accessToken.chars().anyMatch(Character::isISOControl)) {
            throw new IOException("HTTP_SOURCE_OAUTH2_NO_ACCESS_TOKEN");
        }
        return new RequestSpec(
                spec.url(), spec.method(), spec.headers(), spec.requestBody(),
                AuthType.BEARER, accessToken, null, null, spec.apiKeyName(), spec.apiKeyLocation(),
                spec.paginationMode(), spec.pageParam(), spec.sizeParam(), spec.startPage(), spec.pageSize(),
                spec.cursorParam(), spec.nextCursorPath(), spec.maxPages(), spec.recordsPath(),
                spec.timeoutSeconds(), spec.oauthTokenUrl());
    }

    private String buildPageUrl(RequestSpec spec, int page, String cursor) {
        StringBuilder sb = new StringBuilder(spec.url());
        boolean hasQuery = spec.url().contains("?");
        if (spec.paginationMode() == PaginationMode.PAGE_NUMBER || spec.paginationMode() == PaginationMode.OFFSET) {
            String defaultPage = spec.paginationMode() == PaginationMode.OFFSET ? "offset" : "page";
            String defaultSize = spec.paginationMode() == PaginationMode.OFFSET ? "limit" : "size";
            String pp = spec.pageParam() != null && !spec.pageParam().isBlank() ? spec.pageParam() : defaultPage;
            String sp = spec.sizeParam() != null && !spec.sizeParam().isBlank() ? spec.sizeParam() : defaultSize;
            sb.append(hasQuery ? '&' : '?').append(enc(pp)).append('=').append(page);
            if (spec.pageSize() > 0) {
                sb.append('&').append(enc(sp)).append('=').append(spec.pageSize());
            }
        } else if (spec.paginationMode() == PaginationMode.CURSOR && cursor != null) {
            String cp = spec.cursorParam() != null && !spec.cursorParam().isBlank() ? spec.cursorParam() : "cursor";
            sb.append(hasQuery ? '&' : '?').append(enc(cp)).append('=').append(enc(cursor));
        }
        return sb.toString();
    }

    private byte[] executeOnce(CloseableHttpClient client, RequestSpec spec, String url, long remaining,
                               long deadlineNanos, int timeoutSec) throws IOException {
        com.sqlmanager.etl.runtime.WorkerNetworkGuard.validateHttpUrl(url, "HTTP_SOURCE_V2");
        boolean isPost = "POST".equalsIgnoreCase(spec.method());
        HttpUriRequestBase req = isPost ? new HttpPost(url) : new HttpGet(url);
        req.setConfig(requestConfig(timeoutSec, deadlineNanos));
        if (spec.headers() != null) {
            for (Map.Entry<String, String> e : spec.headers().entrySet()) {
                req.setHeader(e.getKey(), e.getValue());
            }
        }
        applyAuthHeader(req, spec);
        if (isPost && spec.requestBody() != null) {
            req.setEntity(new StringEntity(spec.requestBody(), ContentType.APPLICATION_JSON));
        }
        return client.execute(req, response -> {
            int code = response.getCode();
            byte[] body = response.getEntity() == null ? new byte[0] : readBoundedBody(response.getEntity(), remaining, deadlineNanos);
            if (code < 200 || code >= 300) {
                throw new IOException("HTTP_SOURCE_STATUS_" + code);
            }
            return body;
        });
    }

    private static final int MAX_RESPONSE_BYTES = 16 * 1024 * 1024;
    private static final int MAX_TOTAL_ROWS = 100_000;

    private static byte[] readBoundedBody(org.apache.hc.core5.http.HttpEntity entity, long remaining,
                                          long deadlineNanos) throws IOException {
        long limit = Math.min(remaining, MAX_RESPONSE_BYTES);
        if (entity.getContentLength() > limit) throw new IOException("HTTP_BODY_LIMIT");
        try (InputStream input = entity.getContent()) {
            if (input == null) return new byte[0];
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) != -1) {
                if (System.nanoTime() >= deadlineNanos) throw new IOException("HTTP_DEADLINE");
                if (output.size() + read > limit) throw new IOException("HTTP_BODY_LIMIT");
                output.write(buffer, 0, read);
            }
            return output.toByteArray();
        }
    }

    private void applyAuthHeader(HttpUriRequestBase req, RequestSpec spec) {
        if (spec.authType() == null || spec.authType() == AuthType.NONE) return;
        switch (spec.authType()) {
            case BEARER -> req.setHeader("Authorization", "Bearer " + (spec.authToken() == null ? "" : spec.authToken()));
            case BASIC -> {
                String raw = (spec.authUsername() == null ? "" : spec.authUsername()) + ":"
                        + (spec.authPassword() == null ? "" : spec.authPassword());
                String encoded = Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
                req.setHeader("Authorization", "Basic " + encoded);
            }
            case API_KEY -> {
                if (!"QUERY".equalsIgnoreCase(spec.apiKeyLocation()) && spec.apiKeyName() != null) {
                    req.setHeader(spec.apiKeyName(), spec.authToken() == null ? "" : spec.authToken());
                }
            }
            case OAUTH2, NONE -> { }
        }
    }

    private static JsonNode navigate(JsonNode root, String path) {
        if (root == null) return null;
        if (path == null || path.isBlank() || "$".equals(path.trim())) return root;
        String p = path.trim();
        if (p.startsWith("$.")) p = p.substring(2);
        else if (p.startsWith("$")) p = p.substring(1);
        JsonNode cur = root;
        for (String seg : p.split("\\.")) {
            if (cur == null || cur.isMissingNode() || cur.isNull()) return null;
            if (!seg.isEmpty()) cur = cur.path(seg);
        }
        return cur;
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}

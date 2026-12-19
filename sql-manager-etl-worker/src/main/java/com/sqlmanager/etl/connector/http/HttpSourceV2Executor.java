package com.sqlmanager.etl.connector.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.util.Timeout;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * P5-C: HTTP Source v2 client supporting Bearer/Basic/ApiKey auth, GET/POST with JSON body,
 * PAGE_NUMBER & CURSOR pagination, and JSONPath-lite recordsPath extraction.
 */
public final class HttpSourceV2Executor {
    private static final ObjectMapper MAPPER = new ObjectMapper();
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
            String apiKeyLocation, // HEADER or QUERY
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
        int maxPages = Math.min(Math.max(1, spec.maxPages() <= 0 ? 100 : spec.maxPages()), MAX_PAGES_HARD_CAP);
        int timeoutSec = Math.min(Math.max(1, spec.timeoutSeconds() <= 0 ? 30 : spec.timeoutSeconds()), 120);
        RequestConfig config = RequestConfig.custom()
                .setConnectionRequestTimeout(Timeout.ofSeconds(timeoutSec))
                .setResponseTimeout(Timeout.ofSeconds(timeoutSec))
                .setRedirectsEnabled(false)
                .build();

        List<Map<String, Object>> allRows = new ArrayList<>();
        org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager connMgr =
                buildPinnedManagerIfApplicable(spec.url(), policy);
        try (CloseableHttpClient client = HttpClients.custom()
                .disableRedirectHandling()
                .setConnectionManager(connMgr)
                .setDefaultRequestConfig(config)
                .build()) {
            RequestSpec effectiveSpec = resolveOAuth2IfNeeded(client, spec, policy);
            int page = Math.max(0, effectiveSpec.startPage());
            int offset = Math.max(0, effectiveSpec.startPage());
            String cursor = null;

            for (int fetchedPages = 0; fetchedPages < maxPages; fetchedPages++) {
                int indexValue = effectiveSpec.paginationMode() == PaginationMode.OFFSET ? offset : page;
                String targetUrl = buildPageUrl(effectiveSpec, indexValue, cursor);
                if (policy != null) {
                    policy.authorize(targetUrl);
                }
                String responseBody = executeOnce(client, effectiveSpec, targetUrl);
                JsonNode root = MAPPER.readTree(responseBody);
                JsonNode recordsNode = navigate(root, effectiveSpec.recordsPath());
                if (recordsNode == null || !recordsNode.isArray() || recordsNode.isEmpty()) {
                    break;
                }
                for (JsonNode item : recordsNode) {
                    if (item.isObject()) {
                        if (allRows.size() >= MAX_TOTAL_ROWS) {
                            throw new IOException("HTTP_SOURCE_ROW_LIMIT_EXCEEDED: max " + MAX_TOTAL_ROWS + " rows");
                        }
                        @SuppressWarnings("unchecked")
                        Map<String, Object> row = MAPPER.convertValue(item, LinkedHashMap.class);
                        allRows.add(row);
                    }
                }
                if (effectiveSpec.paginationMode() == null || effectiveSpec.paginationMode() == PaginationMode.NONE) {
                    break;
                }
                if (effectiveSpec.paginationMode() == PaginationMode.PAGE_NUMBER) {
                    if (effectiveSpec.pageSize() > 0 && recordsNode.size() < effectiveSpec.pageSize()) break;
                    page++;
                } else if (effectiveSpec.paginationMode() == PaginationMode.OFFSET) {
                    int step = effectiveSpec.pageSize() > 0 ? effectiveSpec.pageSize() : recordsNode.size();
                    if (effectiveSpec.pageSize() > 0 && recordsNode.size() < effectiveSpec.pageSize()) break;
                    offset += step;
                } else if (effectiveSpec.paginationMode() == PaginationMode.CURSOR) {
                    JsonNode nextNode = navigate(root, effectiveSpec.nextCursorPath());
                    if (nextNode == null || nextNode.isNull() || nextNode.asText().isBlank()) break;
                    cursor = nextNode.asText();
                }
            }
        }
        return allRows;
    }

    private org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager buildPinnedManagerIfApplicable(
            String url, HttpEndpointPolicy policy) throws IOException {
        if (policy == null) {
            return org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder.create().build();
        }
        HttpEndpointPolicy.ValidatedTarget validated = policy.authorize(url);
        java.net.InetAddress pinned = validated.pinnedAddresses().get(0);
        String expectedHost = validated.uri().getHost();
        return org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder.create()
                .setDnsResolver(new org.apache.hc.client5.http.DnsResolver() {
                    @Override
                    public java.net.InetAddress[] resolve(String host) throws java.net.UnknownHostException {
                        if (expectedHost != null && expectedHost.equalsIgnoreCase(host)) {
                            return new java.net.InetAddress[] { pinned };
                        }
                        return java.net.InetAddress.getAllByName(host);
                    }

                    @Override
                    public String resolveCanonicalHostname(String host) {
                        return host;
                    }
                })
                .build();
    }

    private RequestSpec resolveOAuth2IfNeeded(
            CloseableHttpClient client, RequestSpec spec, HttpEndpointPolicy policy) throws IOException {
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
        HttpPost post = new HttpPost(spec.oauthTokenUrl());
        String form = "grant_type=client_credentials&client_id=" + enc(clientId)
                + "&client_secret=" + enc(clientSecret);
        post.setEntity(new StringEntity(form, ContentType.APPLICATION_FORM_URLENCODED));
        String tokenBody = client.execute(post, resp -> {
            int code = resp.getCode();
            String b = resp.getEntity() == null ? "" : readBoundedBody(resp.getEntity());
            if (code < 200 || code >= 300) {
                throw new IOException("HTTP_SOURCE_OAUTH2_STATUS_" + code);
            }
            return b;
        });
        JsonNode tokenJson = MAPPER.readTree(tokenBody);
        String accessToken = tokenJson.path("access_token").asText("");
        if (accessToken.isBlank()) {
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
        if (spec.authType() == AuthType.API_KEY && "QUERY".equalsIgnoreCase(spec.apiKeyLocation())
                && spec.apiKeyName() != null && !spec.apiKeyName().isBlank()) {
            sb.append(hasQuery ? '&' : '?')
                    .append(enc(spec.apiKeyName())).append('=').append(enc(spec.authToken() == null ? "" : spec.authToken()));
            hasQuery = true;
        }
        if (spec.paginationMode() == PaginationMode.PAGE_NUMBER || spec.paginationMode() == PaginationMode.OFFSET) {
            String defaultPage = spec.paginationMode() == PaginationMode.OFFSET ? "offset" : "page";
            String defaultSize = spec.paginationMode() == PaginationMode.OFFSET ? "limit" : "size";
            String pp = spec.pageParam() != null && !spec.pageParam().isBlank() ? spec.pageParam() : defaultPage;
            String sp = spec.sizeParam() != null && !spec.sizeParam().isBlank() ? spec.sizeParam() : defaultSize;
            sb.append(hasQuery ? '&' : '?').append(enc(pp)).append('=').append(page);
            hasQuery = true;
            if (spec.pageSize() > 0) {
                sb.append('&').append(enc(sp)).append('=').append(spec.pageSize());
            }
        } else if (spec.paginationMode() == PaginationMode.CURSOR && cursor != null) {
            String cp = spec.cursorParam() != null && !spec.cursorParam().isBlank() ? spec.cursorParam() : "cursor";
            sb.append(hasQuery ? '&' : '?').append(enc(cp)).append('=').append(enc(cursor));
        }
        return sb.toString();
    }

    private String executeOnce(CloseableHttpClient client, RequestSpec spec, String url) throws IOException {
        com.sqlmanager.etl.runtime.WorkerNetworkGuard.validateHttpUrl(url, "HTTP_SOURCE_V2");
        boolean isPost = "POST".equalsIgnoreCase(spec.method());
        HttpUriRequestBase req = isPost ? new HttpPost(url) : new HttpGet(url);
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
            String body = response.getEntity() == null ? "" : readBoundedBody(response.getEntity());
            if (code < 200 || code >= 300) {
                throw new IOException("HTTP_SOURCE_STATUS_" + code);
            }
            return body;
        });
    }

    private static final int MAX_RESPONSE_BYTES = 16 * 1024 * 1024;
    private static final int MAX_TOTAL_ROWS = 100_000;

    private static String readBoundedBody(org.apache.hc.core5.http.HttpEntity entity) throws IOException {
        try (java.io.InputStream is = entity.getContent()) {
            if (is == null) {
                return "";
            }
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int total = 0;
            int read;
            while ((read = is.read(buf)) != -1) {
                total += read;
                if (total > MAX_RESPONSE_BYTES) {
                    throw new IOException("HTTP_SOURCE_RESPONSE_TOO_LARGE: exceeded " + MAX_RESPONSE_BYTES + " bytes");
                }
                out.write(buf, 0, read);
            }
            return out.toString(StandardCharsets.UTF_8);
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

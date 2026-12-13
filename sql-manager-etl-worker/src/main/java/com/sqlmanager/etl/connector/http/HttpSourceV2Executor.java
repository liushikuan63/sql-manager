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

    public enum AuthType { NONE, BEARER, BASIC, API_KEY }
    public enum PaginationMode { NONE, PAGE_NUMBER, CURSOR }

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
            int timeoutSeconds
    ) { }

    public List<Map<String, Object>> fetchAll(RequestSpec spec) throws IOException {
        int maxPages = Math.min(Math.max(1, spec.maxPages() <= 0 ? 100 : spec.maxPages()), MAX_PAGES_HARD_CAP);
        int timeoutSec = Math.min(Math.max(1, spec.timeoutSeconds() <= 0 ? 30 : spec.timeoutSeconds()), 120);
        RequestConfig config = RequestConfig.custom()
                .setConnectionRequestTimeout(Timeout.ofSeconds(timeoutSec))
                .setResponseTimeout(Timeout.ofSeconds(timeoutSec))
                .build();

        List<Map<String, Object>> allRows = new ArrayList<>();
        try (CloseableHttpClient client = HttpClients.custom()
                .disableRedirectHandling()
                .setDefaultRequestConfig(config)
                .build()) {
            int page = Math.max(0, spec.startPage());
            String cursor = null;

            for (int fetchedPages = 0; fetchedPages < maxPages; fetchedPages++) {
                String targetUrl = buildPageUrl(spec, page, cursor);
                String responseBody = executeOnce(client, spec, targetUrl);
                JsonNode root = MAPPER.readTree(responseBody);
                JsonNode recordsNode = navigate(root, spec.recordsPath());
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
                if (spec.paginationMode() == null || spec.paginationMode() == PaginationMode.NONE) {
                    break;
                }
                if (spec.paginationMode() == PaginationMode.PAGE_NUMBER) {
                    if (spec.pageSize() > 0 && recordsNode.size() < spec.pageSize()) break;
                    page++;
                } else if (spec.paginationMode() == PaginationMode.CURSOR) {
                    JsonNode nextNode = navigate(root, spec.nextCursorPath());
                    if (nextNode == null || nextNode.isNull() || nextNode.asText().isBlank()) break;
                    cursor = nextNode.asText();
                }
            }
        }
        return allRows;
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
        if (spec.paginationMode() == PaginationMode.PAGE_NUMBER) {
            String pp = spec.pageParam() != null && !spec.pageParam().isBlank() ? spec.pageParam() : "page";
            String sp = spec.sizeParam() != null && !spec.sizeParam().isBlank() ? spec.sizeParam() : "size";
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
            case NONE -> { }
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

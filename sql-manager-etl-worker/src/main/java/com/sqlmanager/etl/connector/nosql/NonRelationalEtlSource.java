package com.sqlmanager.etl.connector.nosql;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * R8-B10 (REQ-R8-14): Non-relational ETL sources for Elasticsearch (_search),
 * Redis (RESP SCAN + GET), and MongoDB (Data API /action/find).
 */
public final class NonRelationalEtlSource {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<LinkedHashMap<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private NonRelationalEtlSource() {
    }

    public static long readElasticsearch(
            String endpointUrl,
            String indexName,
            String queryJson,
            int pageSize,
            int maxRows,
            String authHeader,
            int timeoutMs,
            Consumer<Map<String, Object>> consumer) throws IOException {
        if (endpointUrl == null || endpointUrl.isBlank() || indexName == null || indexName.isBlank()) {
            throw new IllegalArgumentException("ELASTICSEARCH_SOURCE endpointUrl and indexName are required");
        }
        String base = endpointUrl.endsWith("/") ? endpointUrl.substring(0, endpointUrl.length() - 1) : endpointUrl;
        String urlStr = base + "/" + indexName + "/_search";
        com.sqlmanager.etl.runtime.WorkerNetworkGuard.validateHttpUrl(urlStr, "ELASTICSEARCH_SOURCE");

        int effectivePage = Math.max(1, Math.min(1000, pageSize));
        int effectiveMax = Math.max(1, maxRows);
        long emitted = 0L;
        int from = 0;

        while (emitted < effectiveMax) {
            int fetchSize = (int) Math.min(effectivePage, effectiveMax - emitted);
            LinkedHashMap<String, Object> req = new LinkedHashMap<>();
            req.put("from", from);
            req.put("size", fetchSize);
            if (queryJson != null && !queryJson.isBlank()) {
                req.put("query", MAPPER.readTree(queryJson));
            } else {
                req.put("query", Map.of("match_all", Map.of()));
            }
            JsonNode resp = postJson(urlStr, MAPPER.writeValueAsBytes(req), authHeader, timeoutMs, "Elasticsearch _search");
            JsonNode hits = resp.path("hits").path("hits");
            if (!hits.isArray() || hits.isEmpty()) {
                break;
            }
            for (JsonNode hit : hits) {
                if (emitted >= effectiveMax) {
                    break;
                }
                LinkedHashMap<String, Object> row = new LinkedHashMap<>();
                if (hit.has("_id")) {
                    row.put("_id", hit.get("_id").asText());
                }
                JsonNode src = hit.path("_source");
                if (src.isObject()) {
                    row.putAll(MAPPER.convertValue(src, MAP_TYPE));
                }
                consumer.accept(row);
                emitted++;
            }
            if (hits.size() < fetchSize) {
                break;
            }
            from += hits.size();
        }
        return emitted;
    }

    public static long readMongoDb(
            String dataApiUrl,
            String database,
            String collection,
            Map<String, Object> filter,
            int pageSize,
            int maxRows,
            String authHeader,
            int timeoutMs,
            Consumer<Map<String, Object>> consumer) throws IOException {
        if (dataApiUrl == null || dataApiUrl.isBlank()
                || database == null || database.isBlank()
                || collection == null || collection.isBlank()) {
            throw new IllegalArgumentException("MONGODB_SOURCE dataApiUrl, database, and collection are required");
        }
        String base = dataApiUrl.endsWith("/") ? dataApiUrl.substring(0, dataApiUrl.length() - 1) : dataApiUrl;
        String urlStr = base.endsWith("/action/find") ? base : base + "/action/find";
        com.sqlmanager.etl.runtime.WorkerNetworkGuard.validateHttpUrl(urlStr, "MONGODB_SOURCE");

        int effectivePage = Math.max(1, Math.min(1000, pageSize));
        int effectiveMax = Math.max(1, maxRows);
        long emitted = 0L;
        int skip = 0;

        while (emitted < effectiveMax) {
            int limit = (int) Math.min(effectivePage, effectiveMax - emitted);
            LinkedHashMap<String, Object> req = new LinkedHashMap<>();
            req.put("database", database);
            req.put("collection", collection);
            req.put("filter", filter == null ? Map.of() : filter);
            req.put("skip", skip);
            req.put("limit", limit);

            JsonNode resp = postJson(urlStr, MAPPER.writeValueAsBytes(req), authHeader, timeoutMs, "MongoDB find");
            JsonNode docs = resp.path("documents");
            if (!docs.isArray() || docs.isEmpty()) {
                break;
            }
            for (JsonNode doc : docs) {
                if (emitted >= effectiveMax) {
                    break;
                }
                LinkedHashMap<String, Object> row = doc.isObject()
                        ? MAPPER.convertValue(doc, MAP_TYPE)
                        : new LinkedHashMap<>();
                consumer.accept(row);
                emitted++;
            }
            if (docs.size() < limit) {
                break;
            }
            skip += docs.size();
        }
        return emitted;
    }

    public static long readRedis(
            String host,
            int port,
            String keyPattern,
            int scanCount,
            int maxRows,
            int timeoutMs,
            String authSecret,
            Consumer<Map<String, Object>> consumer) throws IOException {
        com.sqlmanager.etl.runtime.WorkerNetworkGuard.validateHost(host, "REDIS_SOURCE");
        String pattern = (keyPattern == null || keyPattern.isBlank()) ? "*" : keyPattern;
        int count = Math.max(1, Math.min(1000, scanCount));
        int effectiveMax = Math.max(1, maxRows);
        int effectiveTimeoutMs = Math.max(1000, timeoutMs);
        long emitted = 0L;

        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), Math.min(effectiveTimeoutMs, 10_000));
            socket.setSoTimeout(effectiveTimeoutMs);
            OutputStream os = socket.getOutputStream();
            java.io.BufferedInputStream in = new java.io.BufferedInputStream(socket.getInputStream());
            if (authSecret != null && !authSecret.isEmpty()) {
                int colon = authSecret.indexOf(':');
                String authCmd = colon > 0 && colon < authSecret.length() - 1
                        ? respArray("AUTH", authSecret.substring(0, colon), authSecret.substring(colon + 1))
                        : respArray("AUTH", authSecret);
                os.write(authCmd.getBytes(StandardCharsets.UTF_8));
                os.flush();
                String authResp = readRespLine(in);
                if (authResp == null || !authResp.startsWith("+")) {
                    throw new IOException("Redis AUTH failed: " + authResp);
                }
            }
            String cursor = "0";
            do {
                String scanCmd = respArray("SCAN", cursor, "MATCH", pattern, "COUNT", String.valueOf(count));
                os.write(scanCmd.getBytes(StandardCharsets.UTF_8));
                os.flush();
                String arrayHdr = readRespLine(in);
                if (arrayHdr == null || !arrayHdr.startsWith("*2")) {
                    throw new IOException("Redis SCAN unexpected response: " + arrayHdr);
                }
                cursor = readBulkString(in);
                String keysHdr = readRespLine(in);
                if (keysHdr == null || !keysHdr.startsWith("*")) {
                    throw new IOException("Redis SCAN keys array malformed: " + keysHdr);
                }
                int keyCount = Integer.parseInt(keysHdr.substring(1));
                List<String> keys = new ArrayList<>(keyCount);
                for (int i = 0; i < keyCount; i++) {
                    keys.add(readBulkString(in));
                }
                for (String key : keys) {
                    if (emitted >= effectiveMax) {
                        return emitted;
                    }
                    os.write(respArray("GET", key).getBytes(StandardCharsets.UTF_8));
                    os.flush();
                    String val = readBulkString(in);
                    LinkedHashMap<String, Object> row = new LinkedHashMap<>();
                    row.put("key", key);
                    row.put("value", val);
                    consumer.accept(row);
                    emitted++;
                }
            } while (!"0".equals(cursor) && emitted < effectiveMax);
        }
        return emitted;
    }

    private static String readRespLine(java.io.InputStream in) throws IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(64);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\r') {
                int next = in.read();
                if (next == '\n' || next == -1) {
                    break;
                }
                bos.write(b);
                bos.write(next);
            } else if (b == '\n') {
                break;
            } else {
                bos.write(b);
            }
        }
        if (b == -1 && bos.size() == 0) {
            return null;
        }
        return bos.toString(StandardCharsets.UTF_8);
    }

    private static String readBulkString(java.io.InputStream in) throws IOException {
        String lenLine = readRespLine(in);
        if (lenLine == null || !lenLine.startsWith("$")) {
            throw new IOException("Redis bulk string expected, got: " + lenLine);
        }
        int len = Integer.parseInt(lenLine.substring(1));
        if (len < 0) {
            return null;
        }
        byte[] buf = new byte[len];
        int offset = 0;
        while (offset < len) {
            int n = in.read(buf, offset, len - offset);
            if (n < 0) {
                throw new IOException("Unexpected EOF reading Redis bulk string");
            }
            offset += n;
        }
        // consume trailing CRLF
        readRespLine(in);
        return new String(buf, StandardCharsets.UTF_8);
    }

    private static JsonNode postJson(String urlStr, byte[] payload, String authHeader, int timeoutMs, String label) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setRequestMethod("POST");
        int effectiveTimeoutMs = Math.max(1000, timeoutMs);
        conn.setConnectTimeout(Math.min(effectiveTimeoutMs, 10_000));
        conn.setReadTimeout(effectiveTimeoutMs);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        String trimmedAuth = authHeader == null ? "" : authHeader.trim();
        if (!trimmedAuth.isEmpty()) {
            conn.setRequestProperty("Authorization", trimmedAuth);
        }
        try (OutputStream os = conn.getOutputStream()) {
            os.write(payload);
        }
        int code = conn.getResponseCode();
        StringBuilder body = new StringBuilder();
        try (java.io.InputStream is = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream()) {
            if (is != null) {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                    char[] buf = new char[4096];
                    int read;
                    while ((read = reader.read(buf)) != -1 && body.length() < 4 * 1024 * 1024) {
                        body.append(buf, 0, read);
                    }
                }
            }
        } finally {
            conn.disconnect();
        }
        if (code >= 300 && code < 400) {
            throw new IOException(label + " rejected redirect HTTP " + code);
        }
        if (code < 200 || code >= 300) {
            throw new IOException(label + " failed with HTTP " + code);
        }
        return body.length() == 0 ? MAPPER.createObjectNode() : MAPPER.readTree(body.toString());
    }

    private static String respArray(String... args) {
        StringBuilder sb = new StringBuilder();
        sb.append('*').append(args.length).append("\r\n");
        for (String arg : args) {
            byte[] b = arg.getBytes(StandardCharsets.UTF_8);
            sb.append('$').append(b.length).append("\r\n").append(arg).append("\r\n");
        }
        return sb.toString();
    }
}

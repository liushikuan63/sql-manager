package com.sqlmanager.etl.connector.nosql;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * P7 Non-relational ETL sink helpers for Elasticsearch (_bulk NDJSON),
 * MongoDB (HTTP Data API / proxy), and Redis (pure-Java RESP over TCP).
 */
public final class NonRelationalEtlSink {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private NonRelationalEtlSink() {
    }

    /**
     * Writes a batch of documents to Elasticsearch using the standard _bulk NDJSON API.
     */
    public static int writeElasticsearchBulk(
            String endpointUrl,
            String indexName,
            String idField,
            List<Map<String, Object>> docs,
            String bearerToken) throws IOException {
        return writeElasticsearchBulk(endpointUrl, indexName, idField, docs, bearerToken, 15_000);
    }

    public static int writeElasticsearchBulk(
            String endpointUrl,
            String indexName,
            String idField,
            List<Map<String, Object>> docs,
            String authOrBearerToken,
            int timeoutMs) throws IOException {
        if (docs == null || docs.isEmpty()) {
            return 0;
        }
        StringBuilder ndjson = new StringBuilder();
        for (Map<String, Object> doc : docs) {
            java.util.LinkedHashMap<String, Object> indexMeta = new java.util.LinkedHashMap<>();
            indexMeta.put("_index", indexName);
            if (idField != null && !idField.isEmpty() && doc.get(idField) != null) {
                indexMeta.put("_id", String.valueOf(doc.get(idField)));
            }
            java.util.Map<String, Object> actionLine = java.util.Collections.singletonMap("index", indexMeta);
            ndjson.append(MAPPER.writeValueAsString(actionLine)).append('\n');
            ndjson.append(MAPPER.writeValueAsString(doc)).append('\n');
        }
        String urlStr = endpointUrl.endsWith("/") ? endpointUrl + "_bulk" : endpointUrl + "/_bulk";
        validateHttpTarget(urlStr);
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setRequestMethod("POST");
        int effectiveTimeoutMs = Math.max(1000, timeoutMs);
        conn.setConnectTimeout(Math.min(effectiveTimeoutMs, 10_000));
        conn.setReadTimeout(effectiveTimeoutMs);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/x-ndjson; charset=UTF-8");
        String trimmedAuth = authOrBearerToken == null ? "" : authOrBearerToken.trim();
        if (!trimmedAuth.isEmpty()) {
            String headerVal = trimmedAuth.contains(" ") ? trimmedAuth : "Bearer " + trimmedAuth;
            conn.setRequestProperty("Authorization", headerVal);
        }
        try (OutputStream os = conn.getOutputStream()) {
            os.write(ndjson.toString().getBytes(StandardCharsets.UTF_8));
        }
        int code = conn.getResponseCode();
        StringBuilder respBody = new StringBuilder();
        final int maxResponseChars = 1024 * 1024;
        try (java.io.InputStream is = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream()) {
            if (is != null) {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                    char[] buf = new char[4096];
                    int read;
                    while ((read = reader.read(buf)) != -1) {
                        int remaining = maxResponseChars - respBody.length();
                        if (remaining <= 0) {
                            break;
                        }
                        respBody.append(buf, 0, Math.min(read, remaining));
                    }
                }
            }
        } finally {
            conn.disconnect();
        }
        if (code < 200 || code >= 300) {
            throw new IOException("Elasticsearch _bulk failed with HTTP " + code);
        }
        if (respBody.length() > 0) {
            com.fasterxml.jackson.databind.JsonNode root = MAPPER.readTree(respBody.toString());
            if (root != null && root.path("errors").asBoolean(false)) {
                throw new IOException("Elasticsearch _bulk reported item errors");
            }
        }
        return docs.size();
    }

    /**
     * Writes key-value records to Redis using pure-Java RESP protocol (SET key value [EX ttl]).
     */
    public static int writeRedisBatch(
            String host,
            int port,
            String keyPrefix,
            String keyField,
            int ttlSeconds,
            List<Map<String, Object>> records) throws IOException {
        return writeRedisBatch(host, port, keyPrefix, keyField, ttlSeconds, records, 5_000);
    }

    public static int writeRedisBatch(
            String host,
            int port,
            String keyPrefix,
            String keyField,
            int ttlSeconds,
            List<Map<String, Object>> records,
            int timeoutMs) throws IOException {
        return writeRedisBatch(host, port, keyPrefix, keyField, ttlSeconds, records, timeoutMs, null);
    }

    public static int writeRedisBatch(
            String host,
            int port,
            String keyPrefix,
            String keyField,
            int ttlSeconds,
            List<Map<String, Object>> records,
            int timeoutMs,
            String authSecret) throws IOException {
        if (records == null || records.isEmpty()) {
            return 0;
        }
        if (keyField == null || keyField.trim().isEmpty()) {
            throw new IllegalArgumentException("REDIS_SINK keyField must not be blank");
        }
        for (Map<String, Object> rec : records) {
            Object keyVal = rec == null ? null : rec.get(keyField);
            if (keyVal == null || String.valueOf(keyVal).isEmpty()) {
                throw new IOException("REDIS_SINK row missing non-empty keyField '" + keyField + "'");
            }
        }
        com.sqlmanager.etl.runtime.WorkerNetworkGuard.validateHost(host, "Redis target");
        int written = 0;
        int effectiveTimeoutMs = Math.max(1000, timeoutMs);
        try (Socket socket = new Socket()) {
            socket.connect(new java.net.InetSocketAddress(host, port), Math.min(effectiveTimeoutMs, 10_000));
            socket.setSoTimeout(effectiveTimeoutMs);
            OutputStream os = socket.getOutputStream();
            BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            if (authSecret != null && !authSecret.isEmpty()) {
                int colon = authSecret.indexOf(':');
                String authCmd = colon > 0 && colon < authSecret.length() - 1
                        ? respArray("AUTH", authSecret.substring(0, colon), authSecret.substring(colon + 1))
                        : respArray("AUTH", authSecret);
                os.write(authCmd.getBytes(StandardCharsets.UTF_8));
                os.flush();
                String authResp = reader.readLine();
                if (authResp == null || !authResp.startsWith("+")) {
                    throw new IOException("Redis AUTH failed: " + authResp);
                }
            }
            for (Map<String, Object> rec : records) {
                Object keyVal = rec.get(keyField);
                if (keyVal == null) {
                    continue;
                }
                String fullKey = (keyPrefix == null ? "" : keyPrefix) + keyVal;
                String jsonVal = MAPPER.writeValueAsString(rec);
                String cmd = ttlSeconds > 0
                        ? respArray("SET", fullKey, jsonVal, "EX", String.valueOf(ttlSeconds))
                        : respArray("SET", fullKey, jsonVal);
                os.write(cmd.getBytes(StandardCharsets.UTF_8));
                os.flush();
                String resp = reader.readLine();
                if (resp == null || !resp.startsWith("+")) {
                    throw new IOException("Redis SET failed: " + resp);
                }
                written++;
            }
        }
        return written;
    }

    /**
     * R8-B10 (REQ-R8-14): Writes a batch of documents to MongoDB via Data API / HTTP Bridge (/action/insertMany).
     * Validates HTTP 2xx status and insertedIds response array.
     */
    public static int writeMongoDbBatch(
            String dataApiUrl,
            String database,
            String collection,
            List<Map<String, Object>> docs,
            String authHeader,
            int timeoutMs) throws IOException {
        if (docs == null || docs.isEmpty()) {
            return 0;
        }
        if (dataApiUrl == null || dataApiUrl.isBlank()) {
            throw new IllegalArgumentException("MONGODB_SINK dataApiUrl is required");
        }
        if (database == null || database.isBlank() || collection == null || collection.isBlank()) {
            throw new IllegalArgumentException("MONGODB_SINK database and collection are required");
        }
        String base = dataApiUrl.endsWith("/") ? dataApiUrl.substring(0, dataApiUrl.length() - 1) : dataApiUrl;
        String urlStr = base.endsWith("/action/insertMany") ? base : base + "/action/insertMany";
        validateHttpTarget(urlStr);

        java.util.LinkedHashMap<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("database", database);
        body.put("collection", collection);
        body.put("documents", docs);
        byte[] payload = MAPPER.writeValueAsBytes(body);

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
        StringBuilder respBody = new StringBuilder();
        try (java.io.InputStream is = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream()) {
            if (is != null) {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                    char[] buf = new char[4096];
                    int read;
                    while ((read = reader.read(buf)) != -1 && respBody.length() < 1024 * 1024) {
                        respBody.append(buf, 0, read);
                    }
                }
            }
        } finally {
            conn.disconnect();
        }
        if (code < 200 || code >= 300) {
            throw new IOException("MongoDB insertMany failed with HTTP " + code);
        }
        if (respBody.length() > 0) {
            com.fasterxml.jackson.databind.JsonNode root = MAPPER.readTree(respBody.toString());
            if (root != null && root.has("error") && !root.get("error").isNull()) {
                throw new IOException("MongoDB insertMany reported error: " + root.get("error").asText());
            }
            if (root != null && root.has("insertedIds") && root.get("insertedIds").isArray()
                    && root.get("insertedIds").size() != docs.size()) {
                throw new IOException("MongoDB insertMany partial ACK: expected " + docs.size()
                        + " insertedIds, got " + root.get("insertedIds").size());
            }
        }
        return docs.size();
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

    private static void validateHttpTarget(String rawUrl) throws IOException {
        com.sqlmanager.etl.runtime.WorkerNetworkGuard.validateHttpUrl(rawUrl, "NoSQL endpoint");
    }
}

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
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(15000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/x-ndjson; charset=UTF-8");
        if (bearerToken != null && !bearerToken.isEmpty()) {
            conn.setRequestProperty("Authorization", "Bearer " + bearerToken);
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
        if (records == null || records.isEmpty()) {
            return 0;
        }
        com.sqlmanager.etl.runtime.WorkerNetworkGuard.validateHost(host, "Redis target");
        for (Map<String, Object> rec : records) {
            Object keyVal = rec == null ? null : rec.get(keyField);
            if (keyVal == null || String.valueOf(keyVal).isEmpty()) {
                throw new IOException("REDIS_SINK row missing non-empty keyField '" + keyField + "'");
            }
        }
        int written = 0;
        try (Socket socket = new Socket()) {
            socket.connect(new java.net.InetSocketAddress(host, port), 5000);
            socket.setSoTimeout(5000);
            OutputStream os = socket.getOutputStream();
            BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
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

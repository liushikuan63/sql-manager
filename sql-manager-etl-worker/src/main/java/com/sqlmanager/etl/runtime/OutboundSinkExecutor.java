package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.ExecutionResult;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.connector.jdbc.JdbcBudgets;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.core.TypedRecord;
import org.apache.hc.client5.http.classic.methods.HttpPatch;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.classic.methods.HttpPut;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.util.Timeout;

import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * P3: Outbound sink executor supporting HTTP_SINK, KAFKA_SINK, RABBITMQ_SINK, and ROCKETMQ_SINK.
 * Batches incoming rows, serializes to JSON/NDJSON, dispatches via {@link OutboundTransport},
 * and reports standard {@link ExecutionResult} and {@link NodeMetrics}.
 */
final class OutboundSinkExecutor {
    private final OutboundTransport transport;

    OutboundSinkExecutor() {
        this(DEFAULT_TRANSPORT);
    }

    OutboundSinkExecutor(OutboundTransport transport) {
        this.transport = transport == null ? DEFAULT_TRANSPORT : transport;
    }

    static boolean isOutboundKind(String kind) {
        return "KAFKA_SINK".equals(kind) || "RABBITMQ_SINK".equals(kind)
                || "ROCKETMQ_SINK".equals(kind) || "HTTP_SINK".equals(kind)
                || "ELASTICSEARCH_SINK".equals(kind) || "REDIS_SINK".equals(kind)
                || "MONGODB_SINK".equals(kind) || "OBJECT_STORAGE_SINK".equals(kind);
    }

    ExecutionResult execute(String nodeId, String sinkKind, JsonNode config, RecordSchema schema,
                            RecordSource source, JdbcBudgets budgets, ExecutionHooks hooks,
                            long started, NodeMetrics metrics) {
        return execute(nodeId, sinkKind, config, schema, source, budgets, hooks, started, metrics, Map.of());
    }

    ExecutionResult execute(String nodeId, String sinkKind, JsonNode config, RecordSchema schema,
                            RecordSource source, JdbcBudgets budgets, ExecutionHooks hooks,
                            long started, NodeMetrics metrics, Map<String, String> secrets) {
        // Legacy snapshots may omit defaults. Give every transport the same validated limits as the source.
        ObjectNode runtimeConfig = applySecrets(sinkKind, config, secrets).deepCopy();
        runtimeConfig.put("batchSize", budgets.batchSize());
        runtimeConfig.put("timeoutSeconds", Math.min(300, budgets.timeoutSeconds()));
        // Acknowledgements and cancellation checks must track each individual HTTP delivery.
        boolean singleRecord = "HTTP_SINK".equals(sinkKind) && "SINGLE_RECORD".equals(runtimeConfig.path("batchMode").asText());
        int batchSize = singleRecord ? 1 : budgets.batchSize();
        String keyField = runtimeConfig.has("keyField") && !runtimeConfig.get("keyField").isNull()
                ? runtimeConfig.get("keyField").asText("") : "";
        int keyIndex = -1;
        if (!keyField.isEmpty()) {
            for (int i = 0; i < schema.size(); i++) {
                if (keyField.equals(schema.field(i).name())) {
                    keyIndex = i;
                    break;
                }
            }
        }
        final int resolvedKeyIndex = keyIndex;
        boolean isObjectStorage = "OBJECT_STORAGE_SINK".equals(sinkKind);
        boolean hasBatchPlaceholder = isObjectStorage && runtimeConfig.path("uri").asText("").contains("{batch}");
        final long maxSingleObjectBytes = 16L * 1024L * 1024L;
        int[] batchNo = {0};
        List<List<OutboundTransport.Message>> pendingBatches = new ArrayList<>();
        List<OutboundTransport.Message> buffer = new ArrayList<>(batchSize);
        long[] readRows = {0L};
        long[] sentRows = {0L};
        long[] valueBytes = {0L};
        boolean commitStarted = false;
        try (RecordSource owned = source) {
            owned.read(row -> {
                if (Thread.currentThread().isInterrupted()) throw new ExecutionHooks.Halt(FailureCode.CANCELLED);
                hooks.checkMayWrite();
                readRows[0]++;
                if (readRows[0] > budgets.maxRows()) {
                    throw new RecordSource.LimitExceeded(FailureCode.ROW_LIMIT_EXCEEDED);
                }
                String payload = serializeRecord(schema, row);
                String key = resolvedKeyIndex >= 0 && row.get(resolvedKeyIndex) != null
                        ? String.valueOf(row.get(resolvedKeyIndex)) : null;
                valueBytes[0] += payload.getBytes(StandardCharsets.UTF_8).length;
                if (isObjectStorage && !hasBatchPlaceholder && valueBytes[0] > maxSingleObjectBytes) {
                    throw new RecordSource.LimitExceeded(FailureCode.VALUE_LIMIT_EXCEEDED);
                }
                buffer.add(new OutboundTransport.Message(key, payload));
                if (buffer.size() >= batchSize && (!isObjectStorage || hasBatchPlaceholder)) {
                    pendingBatches.add(List.copyOf(buffer));
                    buffer.clear();
                }
            });
            if (!buffer.isEmpty()) {
                pendingBatches.add(List.copyOf(buffer));
                buffer.clear();
            }
            hooks.checkMayWrite();
            ExecutionHooks.CommitDecision decision = hooks.beforeCommit();
            if (decision == ExecutionHooks.CommitDecision.REJECTED) {
                hooks.afterRollback();
                return failed(FailureCode.CANCELLED, readRows[0], 0L, valueBytes[0], started);
            }
            if (decision != ExecutionHooks.CommitDecision.ACKNOWLEDGED) {
                try { hooks.outcomeUnknown(); } catch (Exception ignored) { }
                long elapsed = Math.max(0L, (System.nanoTime() - started) / 1_000_000L);
                return new ExecutionResult(ExecutionResult.Status.COMMIT_OUTCOME_UNKNOWN, FailureCode.COMMIT_ACK_FAILED,
                        ExecutionResult.TargetState.UNKNOWN, readRows[0], 0L, valueBytes[0], elapsed);
            }
            commitStarted = true;
            for (List<OutboundTransport.Message> batch : pendingBatches) {
                if (Thread.currentThread().isInterrupted()) throw new ExecutionHooks.Halt(FailureCode.CANCELLED);
                hooks.checkMayWrite();
                JsonNode batchConfig = hasBatchPlaceholder
                        ? withResolvedBatchUri(runtimeConfig, ++batchNo[0])
                        : runtimeConfig;
                transport.sendBatch(sinkKind, batchConfig, batch);
                sentRows[0] += batch.size();
                if (metrics != null) metrics.record(nodeId, NodeMetrics.Outcome.OUTPUT, batch.size(), null);
            }
            hooks.afterCommit();
            long elapsed = Math.max(0L, (System.nanoTime() - started) / 1_000_000L);
            return new ExecutionResult(ExecutionResult.Status.SUCCEEDED, FailureCode.NONE,
                    ExecutionResult.TargetState.COMMITTED, readRows[0], sentRows[0], valueBytes[0], elapsed);
        } catch (ExecutionHooks.Halt halt) {
            if (commitStarted) {
                try { hooks.outcomeUnknown(); } catch (Exception ignored) { }
                long elapsed = Math.max(0L, (System.nanoTime() - started) / 1_000_000L);
                return new ExecutionResult(ExecutionResult.Status.COMMIT_OUTCOME_UNKNOWN, halt.code(),
                        ExecutionResult.TargetState.UNKNOWN, readRows[0], sentRows[0], valueBytes[0], elapsed);
            }
            try { hooks.afterRollback(); } catch (Exception ignored) { }
            return failed(halt.code(), readRows[0], 0L, valueBytes[0], started);
        } catch (RecordSource.LimitExceeded limit) {
            try { hooks.afterRollback(); } catch (Exception ignored) { }
            return failed(limit.code(), readRows[0], 0L, valueBytes[0], started);
        } catch (Exception failure) {
            if (commitStarted) {
                try { hooks.outcomeUnknown(); } catch (Exception ignored) { }
                long elapsed = Math.max(0L, (System.nanoTime() - started) / 1_000_000L);
                return new ExecutionResult(ExecutionResult.Status.COMMIT_OUTCOME_UNKNOWN, FailureCode.COMMIT_FAILED,
                        ExecutionResult.TargetState.UNKNOWN, readRows[0], sentRows[0], valueBytes[0], elapsed);
            }
            try { hooks.afterRollback(); } catch (Exception ignored) { }
            return failed(FailureCode.COMMIT_FAILED, readRows[0], 0L, valueBytes[0], started);
        }
    }

    static JsonNode applySecrets(String sinkKind, JsonNode config, Map<String, String> secrets) {
        if (config == null || !config.isObject() || secrets == null || secrets.isEmpty()) return config;
        String ref = config.path("secretRef").asText("").trim();
        if (ref.isEmpty()) return config;
        String secretValue = secrets.get(ref);
        if (secretValue == null || secretValue.isEmpty()) return config;
        ObjectNode copy = ((ObjectNode) config).deepCopy();
        if ("REDIS_SINK".equals(sinkKind)) {
            copy.put("_resolvedSecret", secretValue);
            return copy;
        }
        if ("RABBITMQ_SINK".equals(sinkKind)) {
            String auth = secretValue.regionMatches(true, 0, "Basic ", 0, 6)
                    ? secretValue
                    : secretValue.contains(":")
                    ? "Basic " + Base64.getEncoder().encodeToString(secretValue.getBytes(StandardCharsets.UTF_8))
                    : "Bearer " + secretValue;
            copy.put("_resolvedAuthHeader", auth);
            return copy;
        }
        if ("KAFKA_SINK".equals(sinkKind) || "ROCKETMQ_SINK".equals(sinkKind)) {
            String auth = secretValue.contains(" ") ? secretValue : "Bearer " + secretValue;
            copy.put("_resolvedAuthHeader", auth);
            return copy;
        }
        // HTTP_SINK, ELASTICSEARCH_SINK, OBJECT_STORAGE_SINK
        if ("OBJECT_STORAGE_SINK".equals(sinkKind)) {
            copy.put("_resolvedSecret", secretValue);
        }
        String existing = resolveAuthHeader(copy);
        if (existing.isEmpty()) {
            ObjectNode headers = copy.has("headers") && copy.get("headers").isObject()
                    ? (ObjectNode) copy.get("headers") : copy.putObject("headers");
            String auth = secretValue.contains(" ") ? secretValue : "Bearer " + secretValue;
            headers.put("Authorization", auth);
        }
        return copy;
    }

    private static ExecutionResult failed(FailureCode code, long readRows, long sentRows, long valueBytes, long started) {
        ExecutionResult.TargetState state = sentRows > 0
                ? ExecutionResult.TargetState.PARTIALLY_COMMITTED
                : ExecutionResult.TargetState.NOT_STARTED;
        long elapsed = Math.max(0L, (System.nanoTime() - started) / 1_000_000L);
        return new ExecutionResult(ExecutionResult.Status.FAILED, code, state, readRows, sentRows, valueBytes, elapsed);
    }

    static String serializeRecord(RecordSchema schema, TypedRecord row) {
        ObjectNode obj = WorkerJson.JSON.createObjectNode();
        for (int i = 0; i < schema.size(); i++) {
            String name = schema.field(i).name();
            Object v = row.get(i);
            if (v == null) {
                obj.putNull(name);
            } else if (v instanceof Boolean b) {
                obj.put(name, b);
            } else if (v instanceof Long l) {
                obj.put(name, l);
            } else if (v instanceof Integer iv) {
                obj.put(name, iv);
            } else if (v instanceof BigDecimal bd) {
                obj.put(name, bd);
            } else if (v instanceof byte[] bytes) {
                obj.put(name, Base64.getEncoder().encodeToString(bytes));
            } else {
                obj.put(name, v.toString());
            }
        }
        return obj.toString();
    }

    static final OutboundTransport DEFAULT_TRANSPORT = (sinkKind, config, batch) -> {
        switch (sinkKind) {
            case "HTTP_SINK" -> sendHttp(config, batch);
            case "KAFKA_SINK" -> sendKafka(config, batch);
            case "RABBITMQ_SINK" -> sendRabbitMq(config, batch);
            case "ROCKETMQ_SINK" -> sendRocketMq(config, batch);
            case "ELASTICSEARCH_SINK" -> sendElasticsearch(config, batch);
            case "REDIS_SINK" -> sendRedis(config, batch);
            case "MONGODB_SINK" -> sendMongoDb(config, batch);
            case "OBJECT_STORAGE_SINK" -> sendObjectStorage(config, batch);
            default -> throw new IOException("UNSUPPORTED_OUTBOUND_SINK: " + sinkKind);
        }
    };

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> toDocList(List<OutboundTransport.Message> batch) throws IOException {
        List<Map<String, Object>> docs = new ArrayList<>(batch.size());
        for (OutboundTransport.Message msg : batch) {
            docs.add(WorkerJson.JSON.readValue(msg.payload(), java.util.LinkedHashMap.class));
        }
        return docs;
    }

    private static String resolveAuthHeader(JsonNode config) {
        JsonNode headers = config.path("headers");
        if (headers.isObject()) {
            java.util.Iterator<Map.Entry<String, JsonNode>> fields = headers.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                if ("authorization".equalsIgnoreCase(entry.getKey()) && entry.getValue().isTextual()) {
                    String val = entry.getValue().asText("").trim();
                    if (!val.isEmpty()) {
                        return val;
                    }
                }
            }
        }
        String token = config.path("bearerToken").asText("").trim();
        return token.isEmpty() ? "" : "Bearer " + token;
    }

    private static String extractBearerToken(JsonNode config) {
        String authHeader = resolveAuthHeader(config);
        if (authHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return authHeader.substring(7).trim();
        }
        return authHeader;
    }

    private static void sendElasticsearch(JsonNode config, List<OutboundTransport.Message> batch) throws IOException {
        String endpoint = config.path("endpointUrl").asText("");
        String indexName = config.path("indexName").asText("dataforge");
        String idField = config.path("idField").asText("");
        String authHeader = resolveAuthHeader(config);
        int timeoutMs = Math.max(1, config.path("timeoutSeconds").asInt(15)) * 1000;
        com.sqlmanager.etl.connector.nosql.NonRelationalEtlSink.writeElasticsearchBulk(
                endpoint, indexName, idField, toDocList(batch), authHeader, timeoutMs);
    }

    private static void sendRedis(JsonNode config, List<OutboundTransport.Message> batch) throws IOException {
        String host = config.path("host").asText("127.0.0.1");
        int port = config.path("port").asInt(6379);
        String keyPrefix = config.path("keyPrefix").asText("");
        String keyField = config.path("keyField").asText("id");
        int ttlSeconds = config.path("ttlSeconds").asInt(0);
        int timeoutMs = Math.max(1, config.path("timeoutSeconds").asInt(15)) * 1000;
        List<Map<String, Object>> docs = toDocList(batch);
        String authSecret = config.path("_resolvedSecret").asText("");
        int written = com.sqlmanager.etl.connector.nosql.NonRelationalEtlSink.writeRedisBatch(
                host, port, keyPrefix, keyField, ttlSeconds, docs, timeoutMs, authSecret.isEmpty() ? null : authSecret);
        if (written != docs.size()) {
            throw new IOException("REDIS_SINK skipped " + (docs.size() - written)
                    + " rows with null keyField '" + keyField + "'");
        }
    }

    private static JsonNode withResolvedBatchUri(JsonNode config, int batchNumber) {
        ObjectNode copy = config.isObject() ? ((ObjectNode) config).deepCopy() : WorkerJson.JSON.createObjectNode();
        String uri = copy.path("uri").asText("");
        copy.put("uri", uri.replace("{batch}", String.valueOf(batchNumber)));
        return copy;
    }

    private static void sendMongoDb(JsonNode config, List<OutboundTransport.Message> batch) throws IOException {
        String dataApiUrl = config.path("dataApiUrl").asText(config.path("endpointUrl").asText(""));
        String database = config.path("database").asText("");
        String collection = config.path("collection").asText("");
        String authHeader = resolveAuthHeader(config);
        int timeoutMs = Math.max(1, config.path("timeoutSeconds").asInt(15)) * 1000;
        com.sqlmanager.etl.connector.nosql.NonRelationalEtlSink.writeMongoDbBatch(
                dataApiUrl, database, collection, toDocList(batch), authHeader, timeoutMs);
    }

    private static void sendObjectStorage(JsonNode config, List<OutboundTransport.Message> batch) throws IOException {
        String targetUri = config.path("uri").asText("");
        com.sqlmanager.etl.connector.file.RemoteObjectStorageClient.StorageLocation loc =
                com.sqlmanager.etl.connector.file.RemoteObjectStorageClient.parseUri(targetUri);
        StringBuilder ndjson = new StringBuilder();
        for (OutboundTransport.Message msg : batch) {
            ndjson.append(msg.payload()).append('\n');
        }
        byte[] payload = ndjson.toString().getBytes(StandardCharsets.UTF_8);
        int timeoutMs = Math.max(1, config.path("timeoutSeconds").asInt(30)) * 1000;
        if (loc.scheme() == com.sqlmanager.etl.connector.file.RemoteObjectStorageClient.Scheme.S3
                || loc.scheme() == com.sqlmanager.etl.connector.file.RemoteObjectStorageClient.Scheme.MINIO
                || loc.scheme() == com.sqlmanager.etl.connector.file.RemoteObjectStorageClient.Scheme.OSS) {
            String endpoint = config.path("endpointUrl").asText("");
            String region = config.path("region").asText("us-east-1");
            String accessKey = config.path("accessKey").asText("");
            String secretKey = config.path("secretKey").asText(config.path("_resolvedSecret").asText(""));
            com.sqlmanager.etl.connector.file.RemoteObjectStorageClient.S3Credentials creds =
                    new com.sqlmanager.etl.connector.file.RemoteObjectStorageClient.S3Credentials(
                            endpoint, region, accessKey, secretKey);
            com.sqlmanager.etl.connector.file.RemoteObjectStorageClient.putS3Object(
                    targetUri, creds, payload, "application/x-ndjson", timeoutMs);
            return;
        }
        if (loc.scheme() != com.sqlmanager.etl.connector.file.RemoteObjectStorageClient.Scheme.HTTP
                && loc.scheme() != com.sqlmanager.etl.connector.file.RemoteObjectStorageClient.Scheme.HTTPS) {
            throw new IOException("OBJECT_STORAGE_SINK only permits http://, https://, s3://, minio://, or oss:// endpoints; local paths are forbidden");
        }
        String authHeader = resolveAuthHeader(config);
        com.sqlmanager.etl.connector.file.RemoteObjectStorageClient.putObject(
                targetUri, payload, "application/x-ndjson", authHeader, timeoutMs);
    }

    private static void sendHttp(JsonNode config, List<OutboundTransport.Message> batch) throws IOException {
        String url = config.path("url").asText("");
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException ex) {
            throw new IOException("HTTP_SINK_INVALID_URL", ex);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IOException("HTTP_SINK_INVALID_SCHEME");
        }
        validateOutboundHttpHost(uri);
        String fallback = config.path("batchSize").asInt(100) == 1 ? "SINGLE_RECORD" : "JSON_ARRAY";
        switch (config.path("batchMode").asText(fallback)) {
            case "SINGLE_RECORD" -> {
                for (OutboundTransport.Message message : batch) {
                    sendHttpBody(config, uri, message.payload(), ContentType.APPLICATION_JSON);
                }
            }
            case "NDJSON" -> {
                String body = batch.stream().map(OutboundTransport.Message::payload).collect(Collectors.joining("\n", "", "\n"));
                sendHttpBody(config, uri, body, ContentType.create("application/x-ndjson", StandardCharsets.UTF_8));
            }
            case "JSON_ARRAY" -> {
                String body = batch.stream().map(OutboundTransport.Message::payload).collect(Collectors.joining(",", "[", "]"));
                sendHttpBody(config, uri, body, ContentType.APPLICATION_JSON);
            }
            default -> throw new IOException("HTTP_SINK_INVALID_BATCH_MODE");
        }
    }

    private static void sendHttpBody(JsonNode config, URI uri, String body, ContentType contentType) throws IOException {
        String method = config.path("method").asText("POST").toUpperCase(Locale.ROOT);
        int timeoutSeconds = Math.max(1, Math.min(300, config.path("timeoutSeconds").asInt(30)));
        int retryCount = Math.max(0, Math.min(5, config.path("retryCount").asInt(2)));
        RequestConfig reqCfg = RequestConfig.custom()
                .setConnectTimeout(Timeout.ofSeconds(timeoutSeconds))
                .setResponseTimeout(Timeout.ofSeconds(timeoutSeconds))
                .build();

        IOException lastError = null;
        for (int attempt = 0; attempt <= retryCount; attempt++) {
            int status = 0;
            try (CloseableHttpClient client = HttpClients.custom()
                    .disableRedirectHandling()
                    .disableAutomaticRetries()
                    .setDefaultRequestConfig(reqCfg)
                    .build()) {
                HttpUriRequestBase request = switch (method) {
                    case "PUT" -> new HttpPut(uri);
                    case "PATCH" -> new HttpPatch(uri);
                    default -> new HttpPost(uri);
                };
                request.setEntity(new StringEntity(body, contentType));
                if (config.has("headers") && config.get("headers").isObject()) {
                    Iterator<Map.Entry<String, JsonNode>> it = config.get("headers").fields();
                    while (it.hasNext()) {
                        Map.Entry<String, JsonNode> entry = it.next();
                        request.setHeader(entry.getKey(), entry.getValue().asText(""));
                    }
                }
                status = client.execute(request, response -> {
                    int code = response.getCode();
                    if (response.getEntity() != null) EntityUtils.consumeQuietly(response.getEntity());
                    return code;
                });
            } catch (IOException ex) {
                lastError = ex;
            }
            if (status >= 200 && status < 300) return;
            if (status != 0) {
                lastError = new IOException("HTTP_SINK_STATUS_" + status);
                if (status < 500 && status != 429) throw lastError;
            }
            if (attempt < retryCount) {
                try {
                    Thread.sleep(Math.min(2000L, 100L * (1L << attempt)));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException("HTTP_SINK_INTERRUPTED", ie);
                }
            }
        }
        throw lastError != null ? lastError : new IOException("HTTP_SINK_FAILED");
    }

    private static void sendKafka(JsonNode config, List<OutboundTransport.Message> batch) throws IOException {
        String bootstrap = config.path("bootstrapServers").asText("");
        String topic = config.path("topic").asText("");
        int timeoutSeconds = Math.max(1, Math.min(300, config.path("timeoutSeconds").asInt(30)));
        if (!bootstrap.startsWith("http://") && !bootstrap.startsWith("https://")) {
            throw new IOException("ETL_MQ_HTTP_BRIDGE_REQUIRED: KAFKA_SINK requires an http(s):// Kafka REST Proxy endpoint; raw TCP framing is disabled");
        }
        String base = bootstrap.endsWith("/") ? bootstrap.substring(0, bootstrap.length() - 1) : bootstrap;
        ObjectNode restPayload = WorkerJson.JSON.createObjectNode();
        ArrayNode records = restPayload.putArray("records");
        for (OutboundTransport.Message msg : batch) {
            ObjectNode rec = records.addObject();
            if (msg.key() != null) rec.put("key", msg.key());
            rec.set("value", WorkerJson.JSON.readTree(msg.payload()));
        }
        JsonNode ack = postJson(base + "/topics/" + topic, restPayload.toString(), timeoutSeconds,
                "application/vnd.kafka.json.v2+json", config.path("_resolvedAuthHeader").asText(""));
        JsonNode offsets = ack.path("offsets");
        if (!offsets.isArray() || offsets.size() != batch.size()) {
            throw new IOException("ETL_MQ_ACK_REJECTED: incomplete Kafka REST Proxy acknowledgments");
        }
        for (JsonNode entry : offsets) {
            JsonNode partition = entry.path("partition");
            JsonNode offset = entry.path("offset");
            if ((entry.hasNonNull("error_code") && entry.path("error_code").asInt(-1) != 0)
                    || !partition.isIntegralNumber() || !partition.canConvertToInt() || partition.intValue() < 0
                    || !offset.isIntegralNumber() || !offset.canConvertToLong() || offset.longValue() < 0) {
                throw new IOException("ETL_MQ_ACK_REJECTED: invalid Kafka REST Proxy offset");
            }
        }
    }

    private static String pathSegment(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static void sendRabbitMq(JsonNode config, List<OutboundTransport.Message> batch) throws IOException {
        String host = config.path("host").asText("");
        String vhost = config.path("virtualHost").asText("/");
        String exchange = config.path("exchange").asText("");
        String routingKey = config.path("routingKey").asText("");
        int timeoutSeconds = Math.max(1, Math.min(300, config.path("timeoutSeconds").asInt(30)));
        if (!host.startsWith("http://") && !host.startsWith("https://")) {
            throw new IOException("ETL_MQ_HTTP_BRIDGE_REQUIRED: RABBITMQ_SINK requires an http(s):// RabbitMQ Management HTTP API endpoint; raw TCP framing is disabled");
        }
        String base = host.endsWith("/") ? host.substring(0, host.length() - 1) : host;
        String exchangeName = exchange.isEmpty() ? "amq.default" : exchange;
        String url = base + "/api/exchanges/" + pathSegment(vhost) + "/" + pathSegment(exchangeName) + "/publish";
        for (OutboundTransport.Message msg : batch) {
            ObjectNode body = WorkerJson.JSON.createObjectNode();
            body.putObject("properties");
            body.put("routing_key", routingKey);
            body.put("payload", msg.payload());
            body.put("payload_encoding", "string");
            JsonNode ack = postJson(url, body.toString(), timeoutSeconds, "application/json",
                    config.path("_resolvedAuthHeader").asText(""));
            if (!ack.path("routed").booleanValue()) {
                throw new IOException("ETL_MQ_ACK_REJECTED: RabbitMQ publish was not routed");
            }
        }
    }

    private static void sendRocketMq(JsonNode config, List<OutboundTransport.Message> batch) throws IOException {
        String namesrv = config.path("namesrvAddr").asText("");
        String topic = config.path("topic").asText("");
        String tag = config.path("tag").asText("");
        int timeoutSeconds = Math.max(1, Math.min(300, config.path("timeoutSeconds").asInt(30)));
        if (!namesrv.startsWith("http://") && !namesrv.startsWith("https://")) {
            throw new IOException("ETL_MQ_HTTP_BRIDGE_REQUIRED: ROCKETMQ_SINK requires an http(s):// RocketMQ HTTP Bridge endpoint; raw TCP framing is disabled");
        }
        String base = namesrv.endsWith("/") ? namesrv.substring(0, namesrv.length() - 1) : namesrv;
        ObjectNode body = WorkerJson.JSON.createObjectNode();
        body.put("topic", topic);
        if (!tag.isEmpty()) body.put("tag", tag);
        ArrayNode msgs = body.putArray("messages");
        for (OutboundTransport.Message msg : batch) {
            ObjectNode m = msgs.addObject();
            if (msg.key() != null) m.put("key", msg.key());
            m.put("body", msg.payload());
        }
        JsonNode ack = postJson(base + "/topics/" + pathSegment(topic) + "/messages", body.toString(), timeoutSeconds,
                "application/json", config.path("_resolvedAuthHeader").asText(""));
        JsonNode error = ack.path("error");
        if (!ack.path("success").booleanValue()
                || (ack.hasNonNull("error") && (!error.isTextual() || !error.textValue().isBlank()))) {
            throw new IOException("ETL_MQ_ACK_REJECTED: RocketMQ HTTP bridge did not confirm publication");
        }
    }

    private static JsonNode postJson(String url, String jsonBody, int timeoutSeconds, String mime, String authHeader) throws IOException {
        URI uri = URI.create(url);
        validateOutboundHttpHost(uri);
        RequestConfig reqCfg = RequestConfig.custom()
                .setConnectTimeout(Timeout.ofSeconds(timeoutSeconds))
                .setResponseTimeout(Timeout.ofSeconds(timeoutSeconds))
                .build();
        try (CloseableHttpClient client = HttpClients.custom()
                .disableRedirectHandling()
                .disableAutomaticRetries()
                .setDefaultRequestConfig(reqCfg)
                .build()) {
            HttpPost post = new HttpPost(uri);
            if (authHeader != null && !authHeader.isEmpty()) {
                post.setHeader("Authorization", authHeader);
            }
            post.setEntity(new StringEntity(jsonBody, ContentType.create(mime, StandardCharsets.UTF_8)));
            return client.execute(post, response -> {
                int code = response.getCode();
                if (code < 200 || code >= 300) {
                    throw new IOException("OUTBOUND_HTTP_STATUS_" + code);
                }
                JsonNode ack = response.getEntity() == null ? null : WorkerJson.JSON.readTree(response.getEntity().getContent());
                if (ack == null || !ack.isObject()) {
                    throw new IOException("ETL_MQ_ACK_REJECTED: missing HTTP bridge acknowledgment");
                }
                return ack;
            });
        }
    }

    private static void validateOutboundHttpHost(URI uri) throws IOException {
        WorkerNetworkGuard.validateHttpUrl(uri.toString(), "HTTP_SINK");
    }
}

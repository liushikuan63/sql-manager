package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static com.sqlmanager.service.etl.EtlGraphContract.*;

/**
 * Contract for file-dag-v7 conditional branching ({@code ROUTE}) and outbound message/webhook sinks
 * ({@code KAFKA_SINK}, {@code RABBITMQ_SINK}, {@code ROCKETMQ_SINK}, {@code HTTP_SINK}).
 */
final class EtlRouteOutboundContract {
    static final String ROUTE_KIND = "ROUTE";
    static final String KAFKA_SINK = "KAFKA_SINK";
    static final String RABBITMQ_SINK = "RABBITMQ_SINK";
    static final String ROCKETMQ_SINK = "ROCKETMQ_SINK";
    static final String HTTP_SINK = "HTTP_SINK";
    static final String ELASTICSEARCH_SINK = "ELASTICSEARCH_SINK";
    static final String REDIS_SINK = "REDIS_SINK";
    static final String OBJECT_STORAGE_SINK = "OBJECT_STORAGE_SINK";

    static final int MAX_V7_SINKS = 8;
    static final int MAX_ROUTE_CASES = 8;

    static final Set<String> OUTBOUND_SINK_KINDS = Collections.unmodifiableSet(new HashSet<String>(Arrays.asList(
            KAFKA_SINK, RABBITMQ_SINK, ROCKETMQ_SINK, HTTP_SINK,
            ELASTICSEARCH_SINK, REDIS_SINK, OBJECT_STORAGE_SINK)));

    private EtlRouteOutboundContract() { }

    static boolean isRoute(String kind) {
        return ROUTE_KIND.equals(kind);
    }

    static boolean isOutboundSink(String kind) {
        return OUTBOUND_SINK_KINDS.contains(kind);
    }

    static boolean isAnySource(String kind) {
        return "FILE_SOURCE".equals(kind) || "HTTP_SOURCE".equals(kind) || "JDBC_SOURCE".equals(kind);
    }

    static boolean isAnySink(String kind) {
        return "JDBC_SINK".equals(kind) || "FILE_SINK".equals(kind) || isOutboundSink(kind);
    }

    static boolean isValidSecretRef(String secretRef) {
        return secretRef != null && !secretRef.isEmpty() && secretRef.length() <= 128
                && secretRef.matches("[A-Za-z0-9._:/@-]+");
    }

    static boolean triggersV7(JsonNode nodes) {
        if (nodes == null || !nodes.isArray()) return false;
        for (JsonNode node : nodes) {
            String kind = node.path("kind").asText();
            if (isRoute(kind) || isOutboundSink(kind)
                    || "HTTP_SOURCE".equals(kind) || "JDBC_SOURCE".equals(kind) || "FILE_SINK".equals(kind)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Validates a ROUTE node config and returns the exact set of declared output port names
     * ({@code case_0..case_7} plus optional {@code default}).
     */
    static Set<String> validateRouteConfig(JsonNode config) {
        fields(config, "matchMode", "cases", "defaultPort");
        if (config.has("matchMode")) {
            String mode = text(config, "matchMode", 16, false);
            if (!"FIRST_MATCH".equals(mode) && !"ALL_MATCH".equals(mode)) {
                throw invalid("ETL_ROUTE_INVALID");
            }
        }
        JsonNode casesNode = config.get("cases");
        if (casesNode == null || !casesNode.isArray() || casesNode.size() < 1 || casesNode.size() > MAX_ROUTE_CASES) {
            throw invalid("ETL_ROUTE_INVALID");
        }
        Set<String> declaredPorts = new LinkedHashSet<String>();
        for (JsonNode branch : casesNode) {
            fields(branch, "port", "label", "predicate");
            String port = text(branch, "port", 16, false);
            if (!port.matches("case_[0-7]") || !declaredPorts.add(port)) {
                throw invalid("ETL_ROUTE_INVALID");
            }
            if (branch.has("label")) {
                text(branch, "label", 64, true);
            }
            JsonNode predicate = branch.get("predicate");
            if (predicate == null || !predicate.isObject()) {
                throw invalid("ETL_ROUTE_INVALID");
            }
            EtlChainContract.validatePredicate(predicate);
        }
        if (config.has("defaultPort")) {
            String defaultPort = text(config, "defaultPort", 16, false);
            if (!"default".equals(defaultPort)) {
                throw invalid("ETL_ROUTE_INVALID");
            }
            declaredPorts.add(defaultPort);
        }
        return declaredPorts;
    }

    static void routeDefaults(ObjectNode config) {
        if (!config.has("matchMode")) {
            config.put("matchMode", "FIRST_MATCH");
        }
    }

    static void validateOutboundSinkConfig(String kind, JsonNode config) {
        validateOutboundSinkConfig(kind, config, false);
    }

    static void validateOutboundSinkConfig(String kind, JsonNode config, boolean historyRead) {
        if (config == null || !config.isObject()) {
            throw invalid("ETL_OUTBOUND_SINK_INVALID");
        }
        switch (kind) {
            case KAFKA_SINK:
                validateBridge(text(config, "bootstrapServers", 512, false), historyRead, kind);
                validateKafka(config);
                break;
            case RABBITMQ_SINK:
                validateBridge(text(config, "host", 512, false), historyRead, kind);
                validateRabbitMq(config);
                break;
            case ROCKETMQ_SINK:
                validateBridge(text(config, "namesrvAddr", 512, false), historyRead, kind);
                validateRocketMq(config);
                break;
            case HTTP_SINK:
                validateHttp(config);
                break;
            case ELASTICSEARCH_SINK:
                validateElasticsearch(config);
                break;
            case REDIS_SINK:
                validateRedis(config);
                break;
            case OBJECT_STORAGE_SINK:
                validateObjectStorage(config);
                break;
            default:
                throw invalid("ETL_OPERATOR_UNAVAILABLE");
        }
        validateCommonOutbound(config, historyRead);
    }

    static void outboundSinkDefaults(String kind, ObjectNode config) {
        if (!config.has("batchSize")) config.put("batchSize", HTTP_SINK.equals(kind) ? 50 : 100);
        if (!config.has("maxRows")) config.put("maxRows", 10000);
        if (!config.has("timeoutSeconds")) config.put("timeoutSeconds", HTTP_SINK.equals(kind) ? 30 : 60);
        if (!config.has("maxValueBytes")) config.put("maxValueBytes", 65536);
        switch (kind) {
            case KAFKA_SINK:
                if (!config.has("format")) config.put("format", "JSON");
                if (!config.has("acks")) config.put("acks", "all");
                break;
            case RABBITMQ_SINK:
                if (!config.has("port") && !config.path("host").asText().contains("://")) config.put("port", 5672);
                if (!config.has("virtualHost")) config.put("virtualHost", "/");
                if (!config.has("deliveryMode")) config.put("deliveryMode", "PERSISTENT");
                break;
            case ROCKETMQ_SINK:
                if (!config.has("producerGroup")) config.put("producerGroup", "dataforge-etl-producer");
                break;
            case HTTP_SINK:
                if (!config.has("method")) config.put("method", "POST");
                if (!config.has("batchMode")) {
                    // Before batchMode was honored, a one-row batch was sent as a JSON object.
                    config.put("batchMode", config.path("batchSize").asInt() == 1 ? "SINGLE_RECORD" : "JSON_ARRAY");
                }
                if (!config.has("retryCount")) config.put("retryCount", 2);
                break;
            case REDIS_SINK:
                if (!config.has("port")) config.put("port", 6379);
                if (!config.has("ttlSeconds")) config.put("ttlSeconds", 0);
                break;
            default:
                break;
        }
    }

    private static void validateBridge(String address, boolean historyRead, String kind) {
        // Old snapshots store native broker addresses. Preserve their original reservation keys for history only.
        if (historyRead && !address.contains("://")) {
            if (RABBITMQ_SINK.equals(kind)) {
                if (!address.trim().matches("[A-Za-z0-9._:-]+")) throw invalid("ETL_OUTBOUND_SINK_INVALID");
                return;
            }
            for (String endpoint : address.trim().split(KAFKA_SINK.equals(kind) ? "," : "[;,]")) {
                if (!endpoint.trim().matches("[A-Za-z0-9._-]+:[0-9]{1,5}")) throw invalid("ETL_OUTBOUND_SINK_INVALID");
            }
            return;
        }
        try {
            URI uri = URI.create(address);
            if ((address.startsWith("http://") || address.startsWith("https://")) && uri.getHost() != null
                    && uri.getRawUserInfo() == null && uri.getRawQuery() == null && uri.getRawFragment() == null
                    && !uri.getRawAuthority().endsWith(":") && uri.getPort() != 0 && uri.getPort() <= 65535) return;
        } catch (IllegalArgumentException malformed) {
            // Surface a stable validation code without embedding the configured URL.
        }
        throw invalid("ETL_MQ_HTTP_BRIDGE_REQUIRED");
    }

    private static String bridgeTarget(String address) {
        if (!address.contains("://")) return address.trim();
        URI uri = URI.create(address);
        int port = uri.getPort();
        int defaultPort = "https".equals(uri.getScheme()) ? 443 : 80;
        String path = uri.getRawPath();
        return uri.getScheme() + "://" + uri.getHost().toLowerCase(Locale.ROOT)
                + (port < 0 || port == defaultPort ? "" : ":" + port)
                + (path.endsWith("/") ? path.substring(0, path.length() - 1) : path);
    }

    private static void validateKafka(JsonNode config) {
        fields(config, "bootstrapServers", "topic", "keyField", "format", "acks", "headers",
                "secretRef", "batchSize", "maxRows", "timeoutSeconds", "maxValueBytes");
        String topic = text(config, "topic", 249, false);
        if (!topic.matches("[A-Za-z0-9._-]+")) throw invalid("ETL_OUTBOUND_SINK_INVALID");
        if (config.has("keyField")) text(config, "keyField", 128, true);
        if (config.has("format")) {
            String format = text(config, "format", 16, false);
            if (!"JSON".equals(format) && !"NDJSON".equals(format)) throw invalid("ETL_OUTBOUND_SINK_INVALID");
        }
        if (config.has("acks")) {
            String acks = text(config, "acks", 8, false);
            if (!"all".equals(acks) && !"1".equals(acks) && !"0".equals(acks)) throw invalid("ETL_OUTBOUND_SINK_INVALID");
        }
    }

    private static void validateRabbitMq(JsonNode config) {
        fields(config, "host", "port", "virtualHost", "exchange", "routingKey", "routingKeyField",
                "deliveryMode", "headers", "secretRef", "batchSize", "maxRows", "timeoutSeconds", "maxValueBytes");
        optionalInteger(config, "port", 1, 65535);
        if (config.has("virtualHost")) text(config, "virtualHost", 128, false);
        String exchange = text(config, "exchange", 255, true);
        String routingKey = config.has("routingKey") ? text(config, "routingKey", 255, true) : "";
        String routingKeyField = config.has("routingKeyField") ? text(config, "routingKeyField", 128, true) : "";
        if (exchange.isEmpty() && routingKey.isEmpty() && routingKeyField.isEmpty()) {
            throw invalid("ETL_OUTBOUND_SINK_INVALID");
        }
        if (config.has("deliveryMode")) {
            String mode = text(config, "deliveryMode", 16, false);
            if (!"PERSISTENT".equals(mode) && !"TRANSIENT".equals(mode)) throw invalid("ETL_OUTBOUND_SINK_INVALID");
        }
    }

    private static void validateRocketMq(JsonNode config) {
        fields(config, "namesrvAddr", "topic", "tag", "tagField", "keyField", "producerGroup",
                "headers", "secretRef", "batchSize", "maxRows", "timeoutSeconds", "maxValueBytes");
        String topic = text(config, "topic", 255, false);
        if (!topic.matches("[A-Za-z0-9._%-]+")) throw invalid("ETL_OUTBOUND_SINK_INVALID");
        if (config.has("tag")) text(config, "tag", 128, true);
        if (config.has("tagField")) text(config, "tagField", 128, true);
        if (config.has("keyField")) text(config, "keyField", 128, true);
        if (config.has("producerGroup")) {
            String group = text(config, "producerGroup", 128, false);
            if (!group.matches("[A-Za-z0-9._%-]+")) throw invalid("ETL_OUTBOUND_SINK_INVALID");
        }
    }

    private static void validateHttp(JsonNode config) {
        fields(config, "url", "method", "batchMode", "headers", "secretRef", "retryCount",
                "batchSize", "maxRows", "timeoutSeconds", "maxValueBytes");
        String url = text(config, "url", 2048, false).trim();
        try {
            URI uri = URI.create(url);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if ((!"http".equals(scheme) && !"https".equals(scheme)) || uri.getHost() == null || uri.getHost().isEmpty()) {
                throw invalid("ETL_OUTBOUND_SINK_INVALID");
            }
        } catch (IllegalArgumentException badUri) {
            throw invalid("ETL_OUTBOUND_SINK_INVALID");
        }
        if (config.has("method")) {
            String method = text(config, "method", 16, false).toUpperCase(Locale.ROOT);
            if (!"POST".equals(method) && !"PUT".equals(method) && !"PATCH".equals(method)) {
                throw invalid("ETL_OUTBOUND_SINK_INVALID");
            }
        }
        if (config.has("batchMode")) {
            String batchMode = text(config, "batchMode", 32, false);
            if (!"SINGLE_RECORD".equals(batchMode) && !"JSON_ARRAY".equals(batchMode) && !"NDJSON".equals(batchMode)) {
                throw invalid("ETL_OUTBOUND_SINK_INVALID");
            }
        }
        optionalInteger(config, "retryCount", 0, 5);
    }

    private static void validateElasticsearch(JsonNode config) {
        fields(config, "endpointUrl", "indexName", "idField", "headers", "secretRef",
                "batchSize", "maxRows", "timeoutSeconds", "maxValueBytes");
        validateHttpSchemeUrl(text(config, "endpointUrl", 2048, false).trim());
        String indexName = text(config, "indexName", 255, false).trim();
        if (!indexName.matches("[A-Za-z0-9._-]+")) {
            throw invalid("ETL_OUTBOUND_SINK_INVALID");
        }
        if (config.has("idField")) {
            text(config, "idField", 128, true);
        }
    }

    private static void validateRedis(JsonNode config) {
        fields(config, "host", "port", "keyPrefix", "keyField", "ttlSeconds", "headers", "secretRef",
                "batchSize", "maxRows", "timeoutSeconds", "maxValueBytes");
        String host = text(config, "host", 255, false).trim();
        if (!host.matches("[A-Za-z0-9._:-]+")) {
            throw invalid("ETL_OUTBOUND_SINK_INVALID");
        }
        optionalInteger(config, "port", 1, 65535);
        if (config.has("keyPrefix")) {
            text(config, "keyPrefix", 128, true);
        }
        text(config, "keyField", 128, false);
        optionalInteger(config, "ttlSeconds", 0, 2592000);
    }

    private static void validateObjectStorage(JsonNode config) {
        fields(config, "uri", "headers", "secretRef",
                "batchSize", "maxRows", "timeoutSeconds", "maxValueBytes");
        String rawUri = text(config, "uri", 2048, false).trim();
        validateHttpSchemeUrl(rawUri.replace("{batch}", "1"));
    }

    private static void validateHttpSchemeUrl(String url) {
        try {
            URI uri = URI.create(url);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if ((!"http".equals(scheme) && !"https".equals(scheme)) || uri.getHost() == null || uri.getHost().isEmpty()) {
                throw invalid("ETL_OUTBOUND_SINK_INVALID");
            }
        } catch (IllegalArgumentException badUri) {
            throw invalid("ETL_OUTBOUND_SINK_INVALID");
        }
    }

    private static void validateCommonOutbound(JsonNode config, boolean historyRead) {
        if (config.has("secretRef")) {
            String secretRef = text(config, "secretRef", 128, true);
            if (!secretRef.isEmpty() && !isValidSecretRef(secretRef)) {
                throw invalid("ETL_OUTBOUND_SINK_INVALID");
            }
        }
        if (config.has("headers")) {
            JsonNode headers = config.get("headers");
            if (headers == null || !headers.isObject() || headers.size() > 32) {
                throw invalid("ETL_OUTBOUND_SINK_INVALID");
            }
            for (Iterator<Map.Entry<String, JsonNode>> it = headers.fields(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> entry = it.next();
                String key = entry.getKey();
                JsonNode val = entry.getValue();
                if (key == null || !key.matches("[A-Za-z0-9_.-]{1,64}") || val == null || !val.isTextual()
                        || val.textValue().length() > 512) {
                    throw invalid("ETL_OUTBOUND_SINK_INVALID");
                }
            }
        }
        // Older v7 publications admitted larger values than the worker can execute.
        optionalInteger(config, "batchSize", 1, historyRead ? 1000 : 500);
        optionalInteger(config, "maxRows", 1, 100000);
        optionalInteger(config, "timeoutSeconds", 1, historyRead ? 600 : 300);
        optionalInteger(config, "maxValueBytes", 1024, 1048576);
    }

    private static void optionalInteger(JsonNode config, String field, long min, long max) {
        if (config.has(field)) {
            integer(config, field, min, max);
        }
    }

    /**
     * Validates that every case predicate inside a ROUTE node references valid fields in {@code inputFields}
     * by delegating each branch predicate to {@link EtlChainPlanner}'s FILTER schema validator.
     */
    static void validateRouteAgainstSchema(String nodeId, JsonNode config, ArrayNode inputFields, int maxValueBytes) {
        JsonNode cases = config.get("cases");
        if (cases == null || !cases.isArray() || cases.size() < 1) {
            throw invalid("ETL_ROUTE_INVALID");
        }
        for (int i = 0; i < cases.size(); i++) {
            JsonNode predicate = cases.get(i).get("predicate");
            ObjectNode syntheticFilter = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
            syntheticFilter.put("id", nodeId + "__case_" + i);
            syntheticFilter.put("kind", "FILTER");
            syntheticFilter.putObject("config").set("predicate", predicate.deepCopy());
            EtlChainPlanner.step(syntheticFilter, inputFields, maxValueBytes);
        }
    }

    /**
     * Deterministic 64-hex target reservation key for an outbound sink.
     */
    static String targetKey(String kind, JsonNode config) {
        String descriptor;
        switch (kind) {
            case KAFKA_SINK:
                descriptor = "KAFKA|" + bridgeTarget(config.path("bootstrapServers").asText(""))
                        + "|" + config.path("topic").asText("").trim();
                break;
            case RABBITMQ_SINK:
                String host = config.path("host").asText("");
                descriptor = "RABBITMQ|" + bridgeTarget(host)
                        + (host.contains("://") ? "" : ":" + config.path("port").asInt(5672))
                        + "|" + config.path("virtualHost").asText("/")
                        + "|" + config.path("exchange").asText("")
                        + "|" + config.path("routingKey").asText("");
                break;
            case ROCKETMQ_SINK:
                descriptor = "ROCKETMQ|" + bridgeTarget(config.path("namesrvAddr").asText(""))
                        + "|" + config.path("topic").asText("").trim()
                        + "|" + config.path("tag").asText("");
                break;
            case HTTP_SINK:
                descriptor = "HTTP|" + config.path("method").asText("POST").toUpperCase(Locale.ROOT)
                        + "|" + config.path("url").asText("").trim();
                break;
            case ELASTICSEARCH_SINK:
                descriptor = "ELASTICSEARCH|" + config.path("endpointUrl").asText("").trim()
                        + "|" + config.path("indexName").asText("").trim();
                break;
            case REDIS_SINK:
                descriptor = "REDIS|" + config.path("host").asText("").trim()
                        + ":" + config.path("port").asInt(6379)
                        + "|" + config.path("keyPrefix").asText("");
                break;
            case OBJECT_STORAGE_SINK:
                descriptor = "OBJECT_STORAGE|" + config.path("uri").asText("").trim();
                break;
            default:
                throw invalid("ETL_OPERATOR_UNAVAILABLE");
        }
        return sha256Hex(descriptor);
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(64);
            for (byte b : bytes) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (Exception fatal) {
            throw new IllegalStateException("SHA-256 unavailable", fatal);
        }
    }
}

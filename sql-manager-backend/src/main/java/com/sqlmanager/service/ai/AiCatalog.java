package com.sqlmanager.service.ai;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Only the operator's deployment configuration can supply an endpoint. Invalid lists fail closed. */
@Component
final class AiCatalog {
    private static final ObjectMapper JSON = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final Map<String, Provider> entries = new LinkedHashMap<>();

    AiCatalog(@Value("${app.ai.providers-json:[]}") String config) {
        try {
            require(config != null && config.length() <= 65536);
            JsonNode list = JSON.readTree(config);
            require(list.isArray() && list.size() <= 32);
            for (JsonNode row : list) {
                Provider provider = new Provider(row);
                require(entries.put(provider.id, provider) == null);
            }
        } catch (Exception malformed) {
            // Optional capability: never propagate a configuration value or prevent unrelated startup.
            entries.clear();
        }
    }

    boolean available() { return !entries.isEmpty(); }

    Provider get(String id) {
        Provider provider = entries.get(id);
        if (provider == null) throw new IllegalArgumentException("AI_CONFIG_REQUIRED");
        return provider;
    }

    ArrayNode describe(JsonNode policy) {
        ArrayNode result = JsonNodeFactory.instance.arrayNode();
        for (Provider provider : entries.values()) {
            if (policy == null || provider.allowedBy(policy)) result.add(provider.describe());
        }
        return result;
    }

    static final class Provider {
        final String id, kind, endpoint, fingerprint;
        final boolean requiresKey, structured, local;
        private final ObjectNode view;
        private final Set<String> models = new HashSet<>();

        private Provider(JsonNode row) {
            require(row.isObject() && row.size() == 8);
            id = text(row, "id", 64);
            require(id.matches("[a-zA-Z0-9][a-zA-Z0-9._-]*"));
            text(row, "label", 100);
            kind = text(row, "kind", 32);
            boolean ollama = "OLLAMA".equals(kind);
            require(ollama || "OPENAI_COMPATIBLE".equals(kind));
            local = flag(row, "local");
            structured = flag(row, "structured");
            requiresKey = flag(row, "requiresKey");
            endpoint = text(row, "endpoint", 2048);
            URI uri = URI.create(endpoint);
            require("https".equals(uri.getScheme()) || (ollama && local && !requiresKey && "http".equals(uri.getScheme())));
            require(uri.getHost() != null && uri.getRawUserInfo() == null && uri.getRawQuery() == null
                    && uri.getRawFragment() == null && uri.getPort() != 0 && uri.getPort() <= 65535
                    && uri.normalize().equals(uri) && uri.getRawPath().matches("/[a-zA-Z0-9._/-]+")
                    && uri.getRawPath().endsWith(ollama ? "/api/chat" : "/chat/completions"));
            require(row.path("models").isArray() && row.get("models").size() > 0 && row.get("models").size() <= 128);
            for (JsonNode model : row.get("models")) require(models.add(textValue(model, 256)));
            fingerprint = hash(id + "\n" + kind + "\n" + endpoint + "\n" + requiresKey + "\n" + local);
            view = ((ObjectNode) row).deepCopy();
            view.remove("endpoint");
        }

        boolean supports(String model) { return models.contains(model); }
        ObjectNode describe() { return view.deepCopy(); }
        boolean allowedBy(JsonNode policy) {
            if (policy.path("localOnly").asBoolean(true) && !local) return false;
            for (JsonNode allowed : policy.path("providerIds")) if (id.equals(allowed.textValue())) return true;
            return false;
        }
    }

    static ObjectNode object() { return JsonNodeFactory.instance.objectNode(); }
    static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("AI_INVALID_REQUEST");
    }
    static boolean flag(JsonNode row, String name) {
        require(row.path(name).isBoolean());
        return row.get(name).booleanValue();
    }
    static String text(JsonNode row, String name, int length) { return textValue(row.path(name), length); }
    private static String textValue(JsonNode value, int length) {
        String s = value.textValue();
        require(s != null && !s.isEmpty() && s.length() <= length && s.equals(s.trim())
                && s.chars().noneMatch(Character::isISOControl));
        return s;
    }
    static long number(JsonNode row, String name, long min, long max) {
        JsonNode n = row.path(name);
        require(n.isIntegralNumber() && n.canConvertToLong() && n.longValue() >= min && n.longValue() <= max);
        return n.longValue();
    }
    static void only(ObjectNode body, String... allowed) {
        body.fieldNames().forEachRemaining(k -> require(Arrays.asList(allowed).contains(k)));
    }
    static String hash(String value) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(64);
            for (byte b : bytes) hex.append(Integer.toHexString((b & 255) | 256).substring(1));
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException("AI_UNAVAILABLE"); }
    }
}

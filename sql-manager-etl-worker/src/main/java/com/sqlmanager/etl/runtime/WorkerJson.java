package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Set;
import java.util.TreeSet;

/** The wire parser never performs Jackson coercion or exposes parser messages. */
final class WorkerJson {
    static final int START_BYTES = 2_097_152;
    static final int FRAME_BYTES = 16_384;
    /** Optional flow-definition key; tolerated but never interpreted by the worker. */
    static final String PARAMETERS = "parameters";
    /** Definition-level JDBC binding selector: the local numeric data source id. */
    static final String DATA_SOURCE_ID = "dataSourceId";
    /** Definition-level JDBC binding selector: the target-environment data source name. */
    static final String DATA_SOURCE_REF = "dataSourceRef";
    static final ObjectMapper JSON = new ObjectMapper(new JsonFactory()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION))
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .setNodeFactory(JsonNodeFactory.withExactBigDecimals(true));

    private WorkerJson() { }

    static ObjectNode readFrame(InputStream input, int limit) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(Math.min(limit, 4096));
        while (true) {
            int value = input.read();
            if (value == -1) throw invalid(); // Even the last NDJSON object must end in LF.
            if (value == '\n') break;
            if (bytes.size() == limit) throw invalid();
            bytes.write(value);
        }
        return parse(bytes.toByteArray());
    }

    static ObjectNode parse(byte[] bytes) throws IOException {
        try {
            String text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
            int depth = 0;
            int roots = 0;
            try (JsonParser parser = JSON.getFactory().createParser(text)) {
                JsonToken token;
                while ((token = parser.nextToken()) != null) {
                    if (token == JsonToken.START_OBJECT || token == JsonToken.START_ARRAY) {
                        if (depth++ == 0) roots++;
                        if (depth > 32) throw invalid();
                    } else if (token == JsonToken.END_OBJECT || token == JsonToken.END_ARRAY) {
                        depth--;
                    } else if (token.isScalarValue() && depth == 0) {
                        roots++;
                    }
                    if (roots > 1 || (token.isNumeric() && parser.getTextLength() > 128)) throw invalid();
                    if (token == JsonToken.VALUE_STRING || token == JsonToken.FIELD_NAME) {
                        validUnicode(parser.getText());
                    }
                }
            }
            JsonNode root = JSON.readTree(text);
            if (roots != 1 || depth != 0 || root == null || !root.isObject()) throw invalid();
            return (ObjectNode) root;
        } catch (IOException | RuntimeException failure) {
            throw invalid();
        }
    }

    static JsonNode canonical(JsonNode value) {
        if (value.isObject()) {
            ObjectNode sorted = JSON.createObjectNode();
            Set<String> names = new TreeSet<>();
            value.fieldNames().forEachRemaining(names::add);
            for (String name : names) sorted.set(name, canonical(value.get(name)));
            return sorted;
        }
        if (value.isArray()) {
            ArrayNode array = JSON.createArrayNode();
            for (JsonNode item : value) array.add(canonical(item));
            return array;
        }
        return value.deepCopy();
    }

    static String hash(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("WORKER_INTERNAL_ERROR");
        }
    }

    static String snapshotHash(JsonNode snapshot) { return hash(canonical(snapshot).toString()); }

    static boolean same(String left, String right) {
        return left != null && right != null && MessageDigest.isEqual(
                left.getBytes(StandardCharsets.UTF_8), right.getBytes(StandardCharsets.UTF_8));
    }

    static boolean same(long left, long right) {
        return MessageDigest.isEqual(ByteBuffer.allocate(Long.BYTES).putLong(left).array(),
                ByteBuffer.allocate(Long.BYTES).putLong(right).array());
    }

    static boolean sameHash(String left, String right) {
        try { return MessageDigest.isEqual(HexFormat.of().parseHex(left), HexFormat.of().parseHex(right)); }
        catch (IllegalArgumentException | NullPointerException failure) { return false; }
    }

    static void fields(JsonNode object, String... names) throws IOException {
        allowed(object, names);
        if (object.size() != names.length) throw invalid();
        for (String name : names) if (!object.has(name)) throw invalid();
    }

    /**
     * Same required-field contract as {@link #fields}, plus the optional flow-definition
     * {@code parameters} array. Its presence is tolerated but it must be a JSON array; the
     * worker never reads, resolves or stores element values, and every other unknown key is
     * still rejected.
     */
    static void fieldsWithParameters(JsonNode object, String... names) throws IOException {
        String[] permitted = java.util.Arrays.copyOf(names, names.length + 1);
        permitted[names.length] = PARAMETERS;
        allowed(object, permitted);
        JsonNode parameters = object.get(PARAMETERS);
        if (parameters != null && !parameters.isArray()) throw invalid();
        for (String name : names) if (!object.has(name)) throw invalid();
    }

    /**
     * Same required-field contract as {@link #fields}, except the JDBC binding selector is
     * optional per key but exactly one of {@code dataSourceId} and {@code dataSourceRef} must
     * be present. The plan budgets mirror the sink definition config, so both sites can carry
     * either selector while every other key stays required and unknown keys are still rejected.
     */
    static void fieldsWithBinding(JsonNode object, String... names) throws IOException {
        String[] permitted = java.util.Arrays.copyOf(names, names.length + 2);
        permitted[names.length] = DATA_SOURCE_ID;
        permitted[names.length + 1] = DATA_SOURCE_REF;
        allowed(object, permitted);
        bindingId(object);
        for (String name : names) if (!object.has(name)) throw invalid();
    }

    /**
     * Validates a definition-level JDBC binding selector: exactly one of {@code dataSourceId}
     * and {@code dataSourceRef}. Returns the numeric id in ID mode and {@code -1} in REF mode;
     * the worker never resolves a reference, so REF mode is tolerated but never interpreted.
     */
    static long bindingId(JsonNode config) throws IOException {
        boolean id = config.has(DATA_SOURCE_ID);
        boolean ref = config.has(DATA_SOURCE_REF);
        if (id == ref) throw invalid();
        if (id) return integer(config, DATA_SOURCE_ID, 1, Long.MAX_VALUE);
        text(config, DATA_SOURCE_REF, 128, false);
        return -1L;
    }

    /**
     * Compares a binding selector with the frozen execution identity. REF mode has no local id,
     * so only ID mode constrains {@code connectionId}; the plan remains the only execution identity.
     */
    static boolean bindsConnection(JsonNode config, long connectionId) throws IOException {
        long binding = bindingId(config);
        return binding < 0 || binding == connectionId;
    }

    static void allowed(JsonNode object, String... names) throws IOException {
        if (object == null || !object.isObject()) throw invalid();
        Set<String> allowed = new HashSet<>(java.util.Arrays.asList(names));
        var fields = object.fieldNames();
        while (fields.hasNext()) if (!allowed.contains(fields.next())) throw invalid();
    }

    static JsonNode object(JsonNode parent, String name) throws IOException {
        JsonNode value = parent.get(name);
        if (value == null || !value.isObject()) throw invalid();
        return value;
    }

    static ArrayNode array(JsonNode parent, String name, int minimum, int maximum) throws IOException {
        JsonNode value = parent.get(name);
        if (value == null || !value.isArray() || value.size() < minimum || value.size() > maximum) throw invalid();
        return (ArrayNode) value;
    }

    static String text(JsonNode parent, String name, int maximum, boolean blank) throws IOException {
        JsonNode value = parent.get(name);
        if (value == null || !value.isTextual() || value.textValue().length() > maximum
                || (!blank && value.textValue().isBlank())) throw invalid();
        return value.textValue();
    }

    static String identifier(JsonNode parent, String name, boolean blank) throws IOException {
        String value = text(parent, name, 128, blank);
        for (int i = 0; i < value.length(); i++) {
            if (Character.isISOControl(value.charAt(i)) || Character.isSurrogate(value.charAt(i))) throw invalid();
        }
        return value;
    }

    static long integer(JsonNode parent, String name, long minimum, long maximum) throws IOException {
        JsonNode value = parent.get(name);
        if (value == null || !value.isIntegralNumber() || !value.canConvertToLong()
                || value.longValue() < minimum || value.longValue() > maximum) throw invalid();
        return value.longValue();
    }

    static boolean bool(JsonNode parent, String name) throws IOException {
        JsonNode value = parent.get(name);
        if (value == null || !value.isBoolean()) throw invalid();
        return value.booleanValue();
    }

    static String hex(JsonNode parent, String name) throws IOException {
        String value = text(parent, name, 64, false);
        if (!value.matches("[0-9A-Fa-f]{64}")) throw invalid();
        return value;
    }

    private static void validUnicode(String text) throws IOException {
        for (int i = 0; i < text.length(); i++) {
            char value = text.charAt(i);
            if (Character.isHighSurrogate(value)) {
                if (++i >= text.length() || !Character.isLowSurrogate(text.charAt(i))) throw invalid();
            } else if (Character.isLowSurrogate(value)) throw invalid();
        }
    }

    static IOException invalid() { return new IOException("WORKER_PROTOCOL_ERROR"); }
}

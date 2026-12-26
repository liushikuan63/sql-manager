package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.sqlmanager.etl.core.FieldDefinition;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.core.TypedRecord;
import com.sqlmanager.etl.core.ValueType;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * P5 high-value transform operators: MASK, EXPRESSION, JSON_EXTRACT, and UNNEST.
 */
public final class TransformOperatorsP5 {
    // Scalar paths, wildcard projections and UNNEST must read the same value and scale.
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .setNodeFactory(JsonNodeFactory.withExactBigDecimals(true));
    public static final int DEFAULT_MAX_UNNEST = 1000;
    public static final int MAX_UNNEST_LIMIT = 10_000;

    private TransformOperatorsP5() { }

    // ---------------------------------------------------------------- MASK

    public enum MaskStrategy {
        PHONE, ID_CARD, EMAIL, BANK_CARD, NAME, SHA256, CUSTOM
    }

    public static String applyMask(String value, MaskStrategy strategy, String salt,
                                   int prefixKeep, int suffixKeep, char maskChar) {
        if (value == null || value.isEmpty()) return value;
        return switch (strategy) {
            case PHONE -> maskKeep(value, 3, 4, '*');
            case ID_CARD -> maskKeep(value, 4, 4, '*');
            case BANK_CARD -> {
                String clean = value.replaceAll("\\s+", "");
                yield maskKeep(clean, 4, 4, '*');
            }
            case EMAIL -> {
                int at = value.indexOf('@');
                if (at <= 0) yield maskKeep(value, 1, 0, '*');
                String local = value.substring(0, at);
                String domain = value.substring(at);
                String maskedLocal = local.length() <= 1 ? "*" : local.charAt(0) + "***";
                yield maskedLocal + domain;
            }
            case NAME -> {
                if (value.length() <= 1) yield "*";
                if (value.length() == 2) yield value.charAt(0) + "*";
                yield value.charAt(0) + "*".repeat(value.length() - 2) + value.charAt(value.length() - 1);
            }
            case SHA256 -> sha256Hex((salt == null ? "" : salt) + value);
            case CUSTOM -> maskKeep(value, Math.max(0, prefixKeep), Math.max(0, suffixKeep), maskChar);
        };
    }

    private static String maskKeep(String s, int prefix, int suffix, char maskChar) {
        int len = s.length();
        if (len <= prefix + suffix) {
            return String.valueOf(maskChar).repeat(len);
        }
        int maskedLen = len - prefix - suffix;
        return s.substring(0, prefix) + String.valueOf(maskChar).repeat(maskedLen) + s.substring(len - suffix);
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA256_UNAVAILABLE", e);
        }
    }

    // ---------------------------------------------------------------- JSON_EXTRACT

    private static final Pattern ARRAY_WILDCARD = Pattern.compile("\\[[\\x00-\\x20]*\\*[\\x00-\\x20]*]");
    private static final Pattern PROJECTION_STEP = Pattern.compile("[^\\[\\]*]*(?:\\[\\s*(\\*|[0-9]+)\\s*])?");

    /**
     * Evaluates a JSONPath-lite expression (e.g. {@code $.a.b[0].c}, {@code data.items[*].id})
     * against a JSON string and returns the extracted value (String/primitive or JSON text).
     * Each wildcard returns an ordered JSON array. Missing or null suffixes occupy a null slot;
     * nested wildcards preserve nesting, and onError/default applies to the whole extraction.
     */
    public static String extractJsonPath(String jsonText, String path, String onError, String defaultValue) {
        if (jsonText == null || jsonText.isBlank()) {
            return handleJsonError(onError, defaultValue, "JSON_INPUT_EMPTY");
        }
        try {
            return extractCompiledPath(jsonText, compileJsonPath(path), onError, defaultValue);
        } catch (IllegalArgumentException invalid) {
            return handleJsonError(onError, defaultValue, "JSON_EXTRACT_ERROR");
        }
    }

    static String extractCompiledPath(String jsonText, JsonPath path, String onError, String defaultValue) {
        if (jsonText == null || jsonText.isBlank()) {
            return handleJsonError(onError, defaultValue, "JSON_INPUT_EMPTY");
        }
        try {
            JsonNode root = MAPPER.readTree(jsonText);
            JsonNode current = navigate(root, path.steps(), 0);
            if (current == null || current.isMissingNode() || current.isNull()) {
                return "DEFAULT".equalsIgnoreCase(onError) ? defaultValue : null;
            }
            return current.isValueNode() ? current.asText() : MAPPER.writeValueAsString(current);
        } catch (Exception e) {
            return handleJsonError(onError, defaultValue, "JSON_EXTRACT_ERROR");
        }
    }

    private static String handleJsonError(String onError, String defaultValue, String code) {
        if ("REJECT".equalsIgnoreCase(onError)) {
            throw new IllegalArgumentException(code);
        }
        if ("DEFAULT".equalsIgnoreCase(onError)) {
            return defaultValue;
        }
        return null;
    }

    record JsonPath(List<String> steps, boolean wildcard) { }

    // Validate every projection step, even if a missing field or an empty array would skip it.
    // Keep in sync with EtlP5TransformContract; ordinary scalar paths retain their original onError behavior.
    static JsonPath compileJsonPath(String rawPath) {
        String path = rawPath == null ? "" : rawPath.trim();
        boolean wildcard = ARRAY_WILDCARD.matcher(path).find();
        if (path.startsWith("$.")) path = path.substring(2);
        else if (path.startsWith("$")) path = path.substring(1);
        // Adjacent scalar indices used to reach onError; expand them only in wildcard expressions.
        if (wildcard) path = path.replace("][", "].[");
        List<String> steps = List.of(path.split("\\.", -1));
        if (wildcard) {
            for (String step : steps) {
                var matcher = PROJECTION_STEP.matcher(step);
                if (step.trim().isEmpty() || !matcher.matches()) throw new IllegalArgumentException("JSON_EXTRACT_ERROR");
                String index = matcher.group(1);
                if (index != null && !"*".equals(index)) Integer.parseInt(index);
            }
        }
        return new JsonPath(steps, wildcard);
    }

    private static JsonNode navigate(JsonNode cur, List<String> segments, int start) {
        for (int i = start; i < segments.size(); i++) {
            if (cur == null || cur.isNull()) return null;
            String seg = segments.get(i);
            if (seg.isEmpty()) continue;
            int bracket = seg.indexOf('[');
            if (bracket < 0 || !seg.endsWith("]")) {
                cur = cur.get(seg);
                continue;
            }
            if (bracket > 0) cur = cur.get(seg.substring(0, bracket));
            String index = seg.substring(bracket + 1, seg.length() - 1).trim();
            if ("*".equals(index)) {
                if (cur == null || !cur.isArray()) return null;
                if (i + 1 == segments.size()) return cur;
                ArrayNode projected = MAPPER.createArrayNode();
                for (JsonNode element : cur) projected.add(navigate(element, segments, i + 1));
                return projected;
            }
            int idx = Integer.parseInt(index);
            cur = cur != null && cur.isArray() && idx >= 0 ? cur.get(idx) : null;
        }
        return cur;
    }

    // ---------------------------------------------------------------- UNNEST

    /**
     * Explodes a single {@link TypedRecord} into 0..N rows by expanding a JSON array string
     * (or delimited string) in {@code sourceField} into {@code targetField} (and optional {@code indexField}).
     */
    public static List<TypedRecord> expandUnnest(TypedRecord row, RecordSchema outputSchema,
                                                 String sourceField, String targetField,
                                                 String indexField, String delimiter,
                                                 boolean keepEmpty, int maxExpandPerRow) {
        Object raw = row.get(sourceField);
        List<String> elements = parseUnnestElements(raw, delimiter);
        int cap = Math.min(Math.max(1, maxExpandPerRow), MAX_UNNEST_LIMIT);
        if (elements.size() > cap) {
            throw new IllegalArgumentException("UNNEST_MAX_EXPAND_EXCEEDED");
        }
        List<TypedRecord> result = new ArrayList<>();
        if (elements.isEmpty()) {
            if (keepEmpty) {
                result.add(buildUnnestedRow(row, outputSchema, targetField, null, indexField, null));
            }
            return result;
        }
        for (int i = 0; i < elements.size(); i++) {
            result.add(buildUnnestedRow(row, outputSchema, targetField, elements.get(i), indexField, (long) i));
        }
        return result;
    }

    private static List<String> parseUnnestElements(Object raw, String delimiter) {
        List<String> out = new ArrayList<>();
        if (raw == null) return out;
        String text = raw.toString().trim();
        if (text.isEmpty()) return out;
        if (delimiter != null && !delimiter.isEmpty()) {
            for (String part : text.split(java.util.regex.Pattern.quote(delimiter), -1)) {
                out.add(part);
            }
            return out;
        }
        try {
            JsonNode node = MAPPER.readTree(text);
            if (node != null && node.isArray()) {
                for (JsonNode item : node) {
                    if (item == null || item.isNull()) out.add(null);
                    else out.add(item.isValueNode() ? item.asText() : MAPPER.writeValueAsString(item));
                }
                return out;
            }
            if (node != null && !node.isNull()) {
                out.add(node.isValueNode() ? node.asText() : MAPPER.writeValueAsString(node));
            }
            return out;
        } catch (Exception e) {
            throw new IllegalArgumentException("UNNEST_INVALID_JSON_ARRAY");
        }
    }

    private static TypedRecord buildUnnestedRow(TypedRecord source, RecordSchema outputSchema,
                                                String targetField, Object targetVal,
                                                String indexField, Long idxVal) {
        Object[] values = new Object[outputSchema.fields().size()];
        for (int i = 0; i < outputSchema.fields().size(); i++) {
            FieldDefinition fd = outputSchema.fields().get(i);
            String name = fd.name();
            if (name.equals(targetField)) {
                values[i] = coerce(targetVal, fd.type());
            } else if (indexField != null && name.equals(indexField)) {
                values[i] = idxVal;
            } else {
                int srcIdx = source.schema().indexOf(name);
                if (srcIdx >= 0) values[i] = source.get(srcIdx);
            }
        }
        return new TypedRecord(outputSchema, java.util.Arrays.asList(values));
    }

    // ---------------------------------------------------------------- Value Coercion

    public static Object coerce(Object value, ValueType targetType) {
        if (value == null) return null;
        return switch (targetType) {
            case STRING -> value.toString();
            case INT64 -> {
                if (value instanceof Long l) yield l;
                if (value instanceof Number n) yield exactLong(n);
                yield Long.parseLong(value.toString().trim());
            }
            case DECIMAL -> {
                if (value instanceof BigDecimal bd) yield bd;
                yield new BigDecimal(value.toString().trim());
            }
            case BOOLEAN -> {
                if (value instanceof Boolean b) yield b;
                String text = value instanceof Number n ? Long.toString(exactLong(n))
                        : value.toString().trim().toLowerCase(Locale.ROOT);
                yield switch (text) {
                    case "true", "1" -> true;
                    case "false", "0" -> false;
                    default -> throw new IllegalArgumentException("INVALID_BOOLEAN");
                };
            }
            default -> value;
        };
    }

    private static long exactLong(Number number) {
        BigDecimal decimal = number instanceof BigDecimal bd ? bd : new BigDecimal(number.toString());
        return decimal.signum() == 0 ? 0L : decimal.longValueExact();
    }

    /** Utility to build a field map for schema inspection. */
    public static Map<String, Integer> fieldIndexMap(RecordSchema schema) {
        Map<String, Integer> map = new LinkedHashMap<>();
        for (int i = 0; i < schema.fields().size(); i++) {
            map.put(schema.fields().get(i).name(), i);
        }
        return map;
    }
}

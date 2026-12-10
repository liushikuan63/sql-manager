package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Pure read-only JSON Pointer diff aligned with {@code flowLifecycle.js compareFlowDefinitions}.
 *
 * <p>Objects are compared by property path (key order ignored), arrays by index. Missing values
 * display as {@code ∅}, JSON null as {@code null}. Numbers keep their exact textual identity:
 * values are never routed through {@code double}. The root path is {@code /}. At most {@code limit}
 * changes are reported; once the limit is reached {@code truncated=true} and comparison stops.</p>
 *
 * <p>This class performs no I/O and never resolves environment bindings or references.</p>
 */
public final class EtlPromotionDiff {
    public static final int DEFAULT_LIMIT = 200;
    public static final int MAX_LIMIT = 500;
    public static final String MISSING = "\u2205";

    /** Sentinel used only for equality so a missing value never equals JSON null or a JSON string. */
    private static final String MISSING_IDENTITY = "\u0000etl-missing";
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private EtlPromotionDiff() { }

    /**
     * Compares two JSON values. Returns {@code identical}, {@code changes} and {@code truncated}.
     * A non-positive or oversized limit is a caller error and is rejected rather than clamped.
     */
    public static Map<String, Object> compare(JsonNode before, JsonNode after, int limit) {
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new IllegalArgumentException("limit must be between 1 and " + MAX_LIMIT);
        }
        List<Map<String, Object>> changes = new ArrayList<>();
        boolean[] truncated = {false};
        compare(before, after, "", limit, changes, truncated);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("identical", changes.isEmpty() && !truncated[0]);
        result.put("changes", changes);
        result.put("truncated", truncated[0]);
        return result;
    }

    private static void compare(JsonNode left, JsonNode right, String path, int limit,
                                List<Map<String, Object>> changes, boolean[] truncated) {
        if (truncated[0] || identity(left).equals(identity(right))) { return; }
        boolean scalar = isScalar(left) || isScalar(right);
        if (!scalar && left.isArray() == right.isArray()) {
            if (left.isArray()) {
                int size = Math.max(left.size(), right.size());
                for (int index = 0; index < size; index++) {
                    compare(index < left.size() ? left.get(index) : null,
                            index < right.size() ? right.get(index) : null,
                            path + "/" + index, limit, changes, truncated);
                    if (truncated[0]) { break; }
                }
            } else {
                Set<String> keys = new LinkedHashSet<>();
                left.fieldNames().forEachRemaining(keys::add);
                right.fieldNames().forEachRemaining(keys::add);
                for (String key : keys) {
                    compare(left.has(key) ? left.get(key) : null,
                            right.has(key) ? right.get(key) : null,
                            path + "/" + escape(key), limit, changes, truncated);
                    if (truncated[0]) { break; }
                }
            }
        } else if (changes.size() >= limit) {
            truncated[0] = true;
        } else {
            Map<String, Object> change = new LinkedHashMap<>();
            change.put("path", path.isEmpty() ? "/" : path);
            change.put("before", display(left));
            change.put("after", display(right));
            changes.add(change);
        }
    }

    /** JSON Pointer escaping, identical to the frontend: {@code ~} -> {@code ~0}, {@code /} -> {@code ~1}. */
    private static String escape(String token) {
        return token.replace("~", "~0").replace("/", "~1");
    }

    /** Jackson container nodes are the only non-scalars; numeric nodes retain exact values. */
    private static boolean isScalar(JsonNode value) {
        return value == null || !value.isContainerNode();
    }

    private static String identity(JsonNode value) {
        return value == null ? MISSING_IDENTITY : stringify(value);
    }

    private static String display(JsonNode value) {
        return value == null ? MISSING : stringify(value);
    }

    /**
     * Compact JSON text equivalent to {@code JSON.stringify}. Field order is the node's insertion
     * order (equality between differently ordered objects is resolved by recursive comparison).
     */
    public static String stringify(JsonNode value) {
        if (value == null || value.isMissingNode()) { return null; }
        StringBuilder out = new StringBuilder();
        append(value, out);
        return out.toString();
    }

    private static void append(JsonNode value, StringBuilder out) {
        if (value == null || value.isMissingNode()) {
            out.append("null");
        } else if (value.isObject()) {
            out.append('{');
            boolean first = true;
            java.util.Iterator<Map.Entry<String, JsonNode>> fields = value.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                if (!first) { out.append(','); }
                first = false;
                quote(field.getKey(), out);
                out.append(':');
                append(field.getValue(), out);
            }
            out.append('}');
        } else if (value.isArray()) {
            out.append('[');
            for (int index = 0; index < value.size(); index++) {
                if (index > 0) { out.append(','); }
                append(value.get(index), out);
            }
            out.append(']');
        } else if (value.isTextual()) {
            quote(value.textValue(), out);
        } else if (value.isNumber()) {
            out.append(value.asText());
        } else if (value.isBoolean()) {
            out.append(value.booleanValue() ? "true" : "false");
        } else if (value.isNull()) {
            out.append("null");
        } else {
            out.append(value.toString());
        }
    }

    private static void quote(String value, StringBuilder out) {
        out.append('"');
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            switch (character) {
                case '"': out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '\b': out.append("\\b"); break;
                case '\f': out.append("\\f"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\t': out.append("\\t"); break;
                default:
                    if (character < 0x20) {
                        out.append("\\u00").append(HEX[(character >>> 4) & 0x0f]).append(HEX[character & 0x0f]);
                    } else {
                        out.append(character);
                    }
            }
        }
        out.append('"');
    }

    /** Exposed for tests and callers that need equality without allocating a diff result. */
    public static boolean equal(JsonNode left, JsonNode right) {
        return Objects.equals(identity(left), identity(right));
    }
}

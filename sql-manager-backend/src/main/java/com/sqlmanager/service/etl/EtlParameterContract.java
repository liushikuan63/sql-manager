package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Strict, versioned typed run parameters declared on the flow definition.
 *
 * <p>Schema lives in {@code definition.parameters} and is frozen with the published version. Values
 * are resolved once per run and frozen on the run row, never written back into the immutable
 * snapshot definition. INT64 and DECIMAL accept only JSON strings so an exact value can never be
 * damaged by a floating-point round trip; the worker neither resolves nor executes parameters.
 */
public final class EtlParameterContract {
    public static final String FIELD = "parameters";
    static final int MAX_PARAMETERS = 64;
    private static final int MAX_NAME = 64;
    private static final int MAX_STRING_LENGTH = 4096;
    private static final int MAX_DECIMAL_PRECISION = 38;
    private static final int MAX_INTEGER_TEXT = 20;
    private static final int MAX_DECIMAL_TEXT = 40;
    private static final Set<String> TYPES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "STRING", "INT64", "DECIMAL", "BOOLEAN")));
    private static final Set<String> SENSITIVE = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "password", "passwd", "pwd", "secret", "clientsecret", "credentials", "credential", "username",
            "token", "accesstoken", "refreshtoken", "apikey", "accesskey", "secretkey", "privatekey",
            "url", "jdbcurl", "connectionurl", "connectionstring")));

    private EtlParameterContract() { }

    // ---------------------------------------------------------------- schema

    /** Definition-level gate shared by every strict validator. Absent field keeps legacy behaviour. */
    public static void validateSchema(JsonNode definition) {
        JsonNode declared = definition.get(FIELD);
        if (declared == null) return;
        if (!declared.isArray() || declared.size() > MAX_PARAMETERS) throw schema();
        Set<String> names = new HashSet<>();
        for (JsonNode parameter : declared) {
            String name = declare(parameter);
            if (!names.add(name)) throw invalid("ETL_PARAMETER_DUPLICATE");
        }
    }

    /** Allowed definition keys: the historical three plus the optional parameter schema. */
    public static String[] definitionFields() {
        return new String[]{"protocolVersion", "nodes", "edges", FIELD};
    }

    private static String declare(JsonNode parameter) {
        if (parameter == null || !parameter.isObject()) throw schema();
        String type = text(parameter, "type");
        if (!TYPES.contains(type)) throw schema();
        Set<String> allowed = new HashSet<>(Arrays.asList("name", "type", "required", "default", "nullable"));
        if ("STRING".equals(type)) { allowed.add("maxLength"); }
        if ("INT64".equals(type) || "DECIMAL".equals(type)) { allowed.addAll(Arrays.asList("min", "max")); }
        if ("DECIMAL".equals(type)) { allowed.addAll(Arrays.asList("precision", "scale")); }
        Iterator<String> fields = parameter.fieldNames();
        while (fields.hasNext()) {
            if (!allowed.contains(fields.next())) throw schema();
        }
        String name = text(parameter, "name");
        if (name.length() > MAX_NAME || !name.matches("[A-Za-z_][A-Za-z0-9_]{0,63}")) throw schema();
        if (SENSITIVE.contains(normalize(name))) throw invalid("ETL_PARAMETER_SENSITIVE");
        boolean required = flag(parameter, "required");
        boolean nullable = flag(parameter, "nullable");
        // required means "must be supplied"; nullable means "null is an allowed value". Both together
        // are coherent: the caller must supply something, and that something may be null.
        if (parameter.has("default")) {
            // A default that cannot itself resolve would make the definition unschedulable.
            check(parameter, name, type, parameter.get("default"), nullable);
        } else if (required) {
            // Required without a default is legal: the caller must supply it at run creation.
        }
        if ("DECIMAL".equals(type)) {
            int precision = declaredInteger(parameter, "precision", 1, MAX_DECIMAL_PRECISION);
            int scale = declaredInteger(parameter, "scale", 0, precision);
            if (parameter.has("default")) {
                JsonNode value = parameter.get("default");
                if (!value.isNull()) {
                    BigDecimal decimal = decimal(value);
                    if (decimal.scale() > scale || decimal.precision() - decimal.scale() > precision - scale) {
                        throw schema();
                    }
                }
            }
        }
        if ("STRING".equals(type) && parameter.has("maxLength")) {
            declaredInteger(parameter, "maxLength", 1, MAX_STRING_LENGTH);
        }
        if (parameter.has("min") || parameter.has("max")) {
            try { compareBounds(parameter, type); }
            catch (EtlGraphContract.ContractException range) {
                // A malformed declaration bound is a schema defect, not a caller range violation.
                if (range.getCode().startsWith("ETL_PARAMETER_")) throw schema();
                throw range;
            }
        }
        return name;
    }

    /** Declaration-time numeric bounds are schema defects, never caller value violations. */
    private static int declaredInteger(JsonNode parameter, String field, int minimum, int maximum) {
        JsonNode value = parameter.get(field);
        if (value == null || !value.isIntegralNumber() || !value.canConvertToInt()) throw schema();
        int number = value.intValue();
        if (number < minimum || number > maximum) throw schema();
        return number;
    }

    private static void compareBounds(JsonNode parameter, String type) {
        JsonNode min = parameter.get("min");
        JsonNode max = parameter.get("max");
        BigDecimal floor = min == null ? null : bound(min, type);
        BigDecimal ceiling = max == null ? null : bound(max, type);
        if (floor != null && ceiling != null && floor.compareTo(ceiling) > 0) throw schema();
    }

    private static BigDecimal bound(JsonNode value, String type) {
        if ("INT64".equals(type)) {
            if (value == null || !value.isTextual()) throw schema();
            BigInteger integer = integerText(value.textValue());
            if (integer.compareTo(INT64_MIN) < 0 || integer.compareTo(INT64_MAX) > 0) {
                throw invalid("ETL_PARAMETER_RANGE");
            }
            return new BigDecimal(integer);
        }
        return decimal(value);
    }

    // ----------------------------------------------------------------- values

    /**
     * Resolves the override map against the frozen schema. Explicit value beats the declared
     * default; a non-required parameter with neither is simply absent from the result.
     *
     * @return the resolved values, or {@code null} when the definition declares no parameters
     */
    public static ObjectNode resolve(JsonNode definition, JsonNode overrides) {
        // Schema validity is a precondition of every resolution, not only of publication.
        if (definition != null) validateSchema(definition);
        JsonNode declared = definition == null ? null : definition.get(FIELD);
        if (declared == null) {
            if (overrides != null && overrides.size() > 0) throw invalid("ETL_PARAMETER_UNKNOWN");
            return null;
        }
        if (!declared.isArray()) throw schema();
        if (overrides != null && !overrides.isObject()) throw schema();
        Map<String, JsonNode> declarations = new LinkedHashMap<>();        for (JsonNode parameter : declared) {
            declarations.put(text(parameter, "name"), parameter);
        }
        if (overrides != null) {
            Iterator<String> supplied = overrides.fieldNames();
            while (supplied.hasNext()) {
                if (!declarations.containsKey(supplied.next())) throw invalid("ETL_PARAMETER_UNKNOWN");
            }
        }
        ObjectNode resolved = JsonNodeFactory.instance.objectNode();
        for (Map.Entry<String, JsonNode> entry : declarations.entrySet()) {
            String name = entry.getKey();
            JsonNode parameter = entry.getValue();
            String type = text(parameter, "type");
            boolean nullable = flag(parameter, "nullable");
            JsonNode value;
            if (overrides != null && overrides.has(name)) {
                value = overrides.get(name);
            } else if (parameter.has("default")) {
                value = parameter.get("default");
            } else if (flag(parameter, "required")) {
                throw invalid("ETL_PARAMETER_REQUIRED");
            } else {
                continue;
            }
            resolved.set(name, check(parameter, name, type, value, nullable));
        }
        return resolved;
    }

    /** Validates one value and returns its exact frozen representation. */
    private static JsonNode check(JsonNode parameter, String name, String type, JsonNode value, boolean nullable) {
        if (value == null || value.isNull()) {
            if (!nullable) throw invalid("ETL_PARAMETER_TYPE");
            return JsonNodeFactory.instance.nullNode();
        }
        if ("BOOLEAN".equals(type)) {
            if (!value.isBoolean()) throw invalid("ETL_PARAMETER_TYPE");
            return JsonNodeFactory.instance.booleanNode(value.booleanValue());
        }
        if (!value.isTextual()) throw invalid("ETL_PARAMETER_TYPE");
        String text = value.textValue();
        if ("STRING".equals(type)) {
            int maximum = parameter.has("maxLength") ? integer(parameter, "maxLength", 1, MAX_STRING_LENGTH) : MAX_STRING_LENGTH;
            if (text.length() > maximum) throw invalid("ETL_PARAMETER_RANGE");
            for (int index = 0; index < text.length(); index++) {
                if (Character.isISOControl(text.charAt(index))) throw invalid("ETL_PARAMETER_TYPE");
            }
            return JsonNodeFactory.instance.textNode(text);
        }
        if ("INT64".equals(type)) {
            BigInteger integer = integerText(text);
            if (integer.compareTo(INT64_MIN) < 0 || integer.compareTo(INT64_MAX) > 0) throw invalid("ETL_PARAMETER_RANGE");
            within(parameter, new BigDecimal(integer), type);
            return JsonNodeFactory.instance.textNode(text);
        }
        BigDecimal decimal = decimal(value);
        within(parameter, decimal, type);
        int precision = parameter.has("precision") ? integer(parameter, "precision", 1, MAX_DECIMAL_PRECISION) : MAX_DECIMAL_PRECISION;
        int scale = parameter.has("scale") ? integer(parameter, "scale", 0, precision) : Math.max(decimal.scale(), 0);
        if (decimal.scale() > scale || decimal.precision() - decimal.scale() > precision - scale) {
            throw invalid("ETL_PARAMETER_RANGE");
        }
        // The submitted text is retained verbatim: no BigDecimal#toString or double conversion.
        return JsonNodeFactory.instance.textNode(text);
    }

    private static void within(JsonNode parameter, BigDecimal value, String type) {
        JsonNode min = parameter.get("min");
        JsonNode max = parameter.get("max");
        if (min != null && value.compareTo(bound(min, type)) < 0) throw invalid("ETL_PARAMETER_RANGE");
        if (max != null && value.compareTo(bound(max, type)) > 0) throw invalid("ETL_PARAMETER_RANGE");
    }

    private static final BigInteger INT64_MIN = BigInteger.valueOf(Long.MIN_VALUE);
    private static final BigInteger INT64_MAX = BigInteger.valueOf(Long.MAX_VALUE);

    private static BigInteger integerText(String text) {
        if (text == null || text.isEmpty() || text.length() > MAX_INTEGER_TEXT || !text.matches("-?(0|[1-9][0-9]*)")) {
            throw invalid("ETL_PARAMETER_TYPE");
        }
        try {
            return new BigInteger(text);
        } catch (NumberFormatException invalid) {
            throw invalid("ETL_PARAMETER_TYPE");
        }
    }

    private static BigDecimal decimal(JsonNode value) {
        if (value == null || !value.isTextual()) throw invalid("ETL_PARAMETER_TYPE");
        String text = value.textValue();
        if (text.isEmpty() || text.length() > MAX_DECIMAL_TEXT || !text.matches("-?(0|[1-9][0-9]*)(\\.[0-9]+)?")) {
            throw invalid("ETL_PARAMETER_TYPE");
        }
        try {
            return new BigDecimal(text);
        } catch (NumberFormatException invalid) {
            throw invalid("ETL_PARAMETER_TYPE");
        }
    }

    // ------------------------------------------------------------------ hash

    /** Stable identity of the resolved values: sorted by name, type-tagged, exact text retained. */
    public static String hash(ObjectNode resolved) {
        if (resolved == null) return null;
        ArrayNode canonical = JsonNodeFactory.instance.arrayNode();
        Set<String> names = new TreeSet<>();
        resolved.fieldNames().forEachRemaining(names::add);
        for (String name : names) {
            JsonNode value = resolved.get(name);
            ObjectNode tagged = JsonNodeFactory.instance.objectNode();
            if (value == null || value.isNull()) {
                tagged.put("t", "NULL");
            } else if (value.isBoolean()) {
                tagged.put("t", "BOOLEAN").put("v", value.booleanValue());
            } else {
                // INT64 and DECIMAL keep their exact submitted text; STRING is stored as-is.
                tagged.put("t", "TEXT").put("v", value.textValue());
            }
            canonical.add(JsonNodeFactory.instance.arrayNode().add(name).add(tagged));
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(64);
            for (byte item : digest) {
                hex.append(Character.forDigit((item >>> 4) & 15, 16)).append(Character.forDigit(item & 15, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable");
        }
    }

    // ----------------------------------------------------------------- utils

    private static String normalize(String name) {
        return name.replace("_", "").replace("-", "").toLowerCase(Locale.ROOT);
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual()) throw schema();
        return value.textValue();
    }

    private static boolean flag(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null) return false;
        if (!value.isBoolean()) throw schema();
        return value.booleanValue();
    }

    private static int integer(JsonNode node, String field, int minimum, int maximum) {
        JsonNode value = node.get(field);
        if (value == null || !value.isIntegralNumber() || !value.canConvertToInt()) throw schema();
        int number = value.intValue();
        if (number < minimum || number > maximum) throw invalid("ETL_PARAMETER_RANGE");
        return number;
    }

    static List<String> names(JsonNode definition) {
        JsonNode declared = definition == null ? null : definition.get(FIELD);
        if (declared == null || !declared.isArray()) return Collections.emptyList();
        List<String> names = new ArrayList<>();
        for (JsonNode parameter : declared) {
            JsonNode name = parameter.get("name");
            if (name != null && name.isTextual()) names.add(name.textValue());
        }
        return names;
    }

    private static EtlGraphContract.ContractException schema() { return invalid("ETL_PARAMETER_SCHEMA"); }

    private static EtlGraphContract.ContractException invalid(String code) { return EtlGraphContract.invalid(code); }
}

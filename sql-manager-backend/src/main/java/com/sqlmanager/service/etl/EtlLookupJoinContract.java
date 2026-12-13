package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static com.sqlmanager.service.etl.EtlGraphContract.fields;
import static com.sqlmanager.service.etl.EtlGraphContract.identifier;
import static com.sqlmanager.service.etl.EtlGraphContract.integer;
import static com.sqlmanager.service.etl.EtlGraphContract.invalid;
import static com.sqlmanager.service.etl.EtlGraphContract.text;

/**
 * EXP-11A/11B: strict LOOKUP and JOIN configuration, plus capability-independent schema
 * derivation. Every rejection carries a fixed contract code and never any field value.
 */
final class EtlLookupJoinContract {
    private static final int MAX_KEYS = 4;
    private static final int MAX_PROJECT = 16;

    private EtlLookupJoinContract() { }

    static void validateConfig(String kind, JsonNode config) {
        String code = code(kind);
        try {
            if ("LOOKUP".equals(kind)) {
                lookupConfig(config);
            } else if ("JOIN".equals(kind)) {
                joinConfig(config);
            } else {
                throw invalid("ETL_OPERATOR_UNAVAILABLE");
            }
        } catch (EtlGraphContract.ContractException failure) {
            // Shape and config problems always surface as the node's own contract code.
            if (code.equals(failure.getCode())) throw failure;
            throw invalid(code);
        }
    }

    /** LOOKUP output: main input fields in original order, then projected lookup fields in project order. */
    static ArrayNode outputFields(String kind, JsonNode config, ArrayNode inputFields, ArrayNode secondaryFields) {
        validateConfig(kind, config);
        if ("LOOKUP".equals(kind)) return lookupOutput(config, inputFields, secondaryFields);
        if ("JOIN".equals(kind)) return joinOutput(config, inputFields, secondaryFields);
        throw invalid("ETL_OPERATOR_UNAVAILABLE");
    }

    private static void lookupConfig(JsonNode config) {
        fields(config, "match", "key", "project", "onMissing", "maxRows", "maxBufferBytes");
        ArrayNode match = array(config, "match", 1, MAX_KEYS);
        Set<String> mains = new HashSet<String>();
        Set<String> lookups = new HashSet<String>();
        for (JsonNode item : match) {
            fields(item, "main", "lookup");
            if (!mains.add(identifier(item, "main", false)) || !lookups.add(identifier(item, "lookup", false))) {
                throw invalid("ETL_LOOKUP_INVALID");
            }
        }
        if (config.has("key")) {
            JsonNode key = config.get("key");
            if (key == null || !key.isArray() || key.size() != match.size()) throw invalid("ETL_LOOKUP_INVALID");
            for (int i = 0; i < match.size(); i++) {
                JsonNode value = key.get(i);
                if (value == null || !value.isTextual()
                        || !value.textValue().equals(match.get(i).get("main").textValue())) {
                    throw invalid("ETL_LOOKUP_INVALID");
                }
            }
        }
        ArrayNode project = array(config, "project", 1, MAX_PROJECT);
        Set<String> projected = new HashSet<String>();
        Set<String> aliases = new HashSet<String>();
        for (JsonNode item : project) {
            fields(item, "lookup", "as");
            if (!projected.add(identifier(item, "lookup", false)) || !aliases.add(identifier(item, "as", false))) {
                throw invalid("ETL_LOOKUP_INVALID");
            }
        }
        String onMissing = text(config, "onMissing", 16, false);
        if (!"FAIL".equals(onMissing) && !"NULL".equals(onMissing)) throw invalid("ETL_LOOKUP_INVALID");
        optionalInteger(config, "maxRows", 1, 100000);
        optionalInteger(config, "maxBufferBytes", 1024, 67108864);
    }

    private static void joinConfig(JsonNode config) {
        fields(config, "type", "keys", "project", "maxOutputRows", "maxBufferBytes", "maxFanoutPerKey");
        String type = text(config, "type", 16, false);
        if (!"INNER".equals(type) && !"LEFT".equals(type)) throw invalid("ETL_JOIN_INVALID");
        ArrayNode keys = array(config, "keys", 1, MAX_KEYS);
        Set<String> lefts = new HashSet<String>();
        Set<String> rights = new HashSet<String>();
        for (JsonNode item : keys) {
            fields(item, "left", "right");
            if (!lefts.add(identifier(item, "left", false)) || !rights.add(identifier(item, "right", false))) {
                throw invalid("ETL_JOIN_INVALID");
            }
        }
        if (config.has("project")) {
            ArrayNode project = array(config, "project", 1, MAX_PROJECT);
            Set<String> projected = new HashSet<String>();
            Set<String> aliases = new HashSet<String>();
            for (JsonNode item : project) {
                fields(item, "right", "as");
                if (!projected.add(identifier(item, "right", false)) || !aliases.add(identifier(item, "as", false))) {
                    throw invalid("ETL_JOIN_INVALID");
                }
            }
        }
        optionalInteger(config, "maxOutputRows", 1, 100000);
        optionalInteger(config, "maxBufferBytes", 1024, 67108864);
        optionalInteger(config, "maxFanoutPerKey", 1, 1000);
    }

    private static ArrayNode lookupOutput(JsonNode config, ArrayNode inputFields, ArrayNode lookupFields) {
        Map<String, JsonNode> main = byName(inputFields);
        Map<String, JsonNode> lookup = byName(lookupFields);
        for (JsonNode match : config.get("match")) {
            JsonNode mainField = main.get(match.get("main").textValue());
            JsonNode lookupField = lookup.get(match.get("lookup").textValue());
            // A missing key field is a cross-side schema conflict (contract section 8.1).
            if (mainField == null || lookupField == null) throw invalid("ETL_JOIN_SCHEMA_CONFLICT");
            keyType(mainField, lookupField);
        }
        String onMissing = config.get("onMissing").textValue();
        ArrayNode output = JsonNodeFactory.instance.arrayNode();
        Set<String> names = new HashSet<String>();
        for (JsonNode field : inputFields) {
            output.add(field.deepCopy());
            names.add(field.get("name").textValue());
        }
        for (JsonNode item : config.get("project")) {
            JsonNode source = lookup.get(item.get("lookup").textValue());
            if (source == null) throw invalid("ETL_LOOKUP_INVALID");
            String alias = item.get("as").textValue();
            if (!names.add(alias)) throw invalid("ETL_JOIN_SCHEMA_CONFLICT");
            ObjectNode projection = source.deepCopy();
            projection.put("name", alias);
            if ("NULL".equals(onMissing)) projection.put("nullable", true);
            output.add(projection);
        }
        return output;
    }

    private static ArrayNode joinOutput(JsonNode config, ArrayNode leftFields, ArrayNode rightFields) {
        Map<String, JsonNode> left = byName(leftFields);
        Map<String, JsonNode> right = byName(rightFields);
        for (JsonNode key : config.get("keys")) {
            JsonNode leftField = left.get(key.get("left").textValue());
            JsonNode rightField = right.get(key.get("right").textValue());
            // A missing key field is a cross-side schema conflict (contract section 8.1).
            if (leftField == null || rightField == null) throw invalid("ETL_JOIN_SCHEMA_CONFLICT");
            keyType(leftField, rightField);
        }
        String type = config.get("type").textValue();
        boolean leftJoin = "LEFT".equals(type);
        ArrayNode output = JsonNodeFactory.instance.arrayNode();
        Set<String> names = new HashSet<String>();
        for (JsonNode field : leftFields) {
            output.add(field.deepCopy());
            names.add(field.get("name").textValue());
        }
        JsonNode project = config.get("project");
        if (project == null) {
            // Default projection is every right field under its original name.
            for (JsonNode field : rightFields) {
                String name = field.get("name").textValue();
                if (!names.add(name)) throw invalid("ETL_JOIN_SCHEMA_CONFLICT");
                ObjectNode projection = field.deepCopy();
                if (leftJoin) projection.put("nullable", true);
                output.add(projection);
            }
        } else {
            for (JsonNode item : project) {
                JsonNode source = right.get(item.get("right").textValue());
                if (source == null) throw invalid("ETL_JOIN_INVALID");
                String alias = item.get("as").textValue();
                if (!names.add(alias)) throw invalid("ETL_JOIN_SCHEMA_CONFLICT");
                ObjectNode projection = source.deepCopy();
                projection.put("name", alias);
                if (leftJoin) projection.put("nullable", true);
                output.add(projection);
            }
        }
        return output;
    }

    /** Keys compare by exact type; DECIMAL also requires identical precision and scale, BINARY never keys. */
    private static void keyType(JsonNode left, JsonNode right) {
        String type = left.get("type").textValue();
        if (!type.equals(right.get("type").textValue()) || "BINARY".equals(type)) {
            throw invalid("ETL_JOIN_SCHEMA_CONFLICT");
        }
        if ("DECIMAL".equals(type)
                && (left.get("precision").intValue() != right.get("precision").intValue()
                || left.get("scale").intValue() != right.get("scale").intValue())) {
            throw invalid("ETL_JOIN_SCHEMA_CONFLICT");
        }
    }

    private static Map<String, JsonNode> byName(ArrayNode fields) {
        Map<String, JsonNode> result = new LinkedHashMap<String, JsonNode>();
        for (JsonNode field : fields) result.put(field.get("name").textValue(), field);
        return result;
    }

    private static String code(String kind) {
        return "LOOKUP".equals(kind) ? "ETL_LOOKUP_INVALID"
                : "JOIN".equals(kind) ? "ETL_JOIN_INVALID" : "ETL_OPERATOR_UNAVAILABLE";
    }

    private static ArrayNode array(JsonNode node, String field, int minimum, int maximum) {
        JsonNode value = node.get(field);
        if (value == null || !value.isArray() || value.size() < minimum || value.size() > maximum) {
            throw invalid("ETL_INVALID_ARRAY");
        }
        return (ArrayNode) value;
    }

    private static void optionalInteger(JsonNode node, String field, long minimum, long maximum) {
        if (node.has(field)) integer(node, field, minimum, maximum);
    }
}

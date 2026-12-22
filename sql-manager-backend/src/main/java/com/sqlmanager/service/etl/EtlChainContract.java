package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static com.sqlmanager.service.etl.EtlGraphContract.canonical;
import static com.sqlmanager.service.etl.EtlGraphContract.fields;
import static com.sqlmanager.service.etl.EtlGraphContract.identifier;
import static com.sqlmanager.service.etl.EtlGraphContract.integer;
import static com.sqlmanager.service.etl.EtlGraphContract.invalid;
import static com.sqlmanager.service.etl.EtlGraphContract.text;

public final class EtlChainContract {
    public static final int PROTOCOL_VERSION = 2;
    private static final int MAX_FILTER_DEPTH = 8;
    private static final int MAX_FILTER_NODES = 128;
    private static final int MAX_KEYS = 8;
    private static final int MAX_AGGREGATES = 16;

    private EtlChainContract() { }

    public static ObjectNode validate(JsonNode definition) {
        fields(definition, EtlParameterContract.definitionFields());
        EtlParameterContract.validateSchema(definition);
        if (integer(definition, "protocolVersion", 1, Integer.MAX_VALUE) != PROTOCOL_VERSION) {
            throw invalid("ETL_PROTOCOL_UNSUPPORTED");
        }
        ArrayNode nodes = array(definition, "nodes", 3, 18);
        ArrayNode edges = array(definition, "edges", nodes.size() - 1, nodes.size() - 1);
        Map<String, JsonNode> byId = new HashMap<>();
        String sourceId = null;
        String sinkId = null;
        for (JsonNode node : nodes) {
            fields(node, "id", "kind", "config");
            String id = id(node, "id");
            if (byId.put(id, node) != null) throw invalid("ETL_DUPLICATE_NODE");
            String kind = text(node, "kind", 32, false);
            if ("FILE_SOURCE".equals(kind) || "HTTP_SOURCE".equals(kind) || "JDBC_SOURCE".equals(kind)) {
                if (sourceId != null) throw invalid("ETL_P2_LINEAR_GRAPH_REQUIRED");
                sourceId = id;
            } else if ("JDBC_SINK".equals(kind) || "FILE_SINK".equals(kind)) {
                if (sinkId != null) throw invalid("ETL_P2_LINEAR_GRAPH_REQUIRED");
                sinkId = id;
            }
            config(kind, node.get("config"));
        }
        if (sourceId == null || sinkId == null) throw invalid("ETL_P2_LINEAR_GRAPH_REQUIRED");
        JsonNode sourceConfig = byId.get(sourceId).path("config");
        if ("QUERY".equals(sourceConfig.path("sourceMode").asText())) {
            JsonNode sink = byId.get(sinkId);
            if (!"JDBC_SINK".equals(sink.path("kind").asText())
                    || !"INSERT".equals(sink.path("config").path("writeMode").asText("INSERT"))) {
                throw invalid("ETL_QUERY_TOPOLOGY_UNSUPPORTED");
            }
            if (!sameDataSourceBinding(sourceConfig, sink.path("config"))) {
                throw invalid("ETL_QUERY_TOPOLOGY_UNSUPPORTED");
            }
            QuerySqlContract.Validated sql;
            try { sql = QuerySqlContract.validate(sourceConfig.path("querySql").textValue()); }
            catch (RuntimeException rejected) { throw invalid("ETL_QUERY_SQL_REJECTED"); }
            Set<String> names = new HashSet<>();
            for (JsonNode parameter : definition.path("parameters")) names.add(parameter.path("name").textValue());
            if (!names.equals(sql.parameterNames)) throw invalid("ETL_PARAMETER_SCHEMA");
        }
        // Stateful operators buffer across records: only the JDBC sink chain may carry them here.
        if ("FILE_SINK".equals(byId.get(sinkId).path("kind").asText())) {
            for (JsonNode node : byId.values()) {
                if (stateful(node.path("kind").asText())) throw invalid("ETL_OPERATOR_UNAVAILABLE");
            }
        }
        if ("FILE_SINK".equals(byId.get(sinkId).path("kind").asText())
                && !"FILE_SOURCE".equals(byId.get(sourceId).path("kind").asText())
                && !"HTTP_SOURCE".equals(byId.get(sourceId).path("kind").asText())
                && !"JDBC_SOURCE".equals(byId.get(sourceId).path("kind").asText())) {
            throw invalid("ETL_OPERATOR_UNAVAILABLE");
        }

        Map<String, String> successors = new HashMap<>();
        Map<String, Integer> in = new HashMap<>();
        Map<String, Integer> out = new HashMap<>();
        for (String id : byId.keySet()) {
            in.put(id, 0);
            out.put(id, 0);
        }
        Set<String> edgeIds = new HashSet<>();
        Set<String> connections = new HashSet<>();
        for (JsonNode edge : edges) {
            fields(edge, "id", "source", "sourcePort", "target", "targetPort");
            if (!edgeIds.add(id(edge, "id"))) throw invalid("ETL_DUPLICATE_EDGE");
            String source = id(edge, "source");
            String target = id(edge, "target");
            if (!byId.containsKey(source) || !byId.containsKey(target)) throw invalid("ETL_UNKNOWN_NODE");
            if (source.equals(target)) throw invalid("ETL_CYCLE");
            String sourcePort = text(edge, "sourcePort", 16, false);
            String targetPort = text(edge, "targetPort", 16, false);
            if (!"out".equals(sourcePort) || !"in".equals(targetPort)
                    || sinkId.equals(source) || sourceId.equals(target)) {
                throw invalid("ETL_INVALID_PORT");
            }
            if (!connections.add(source + ":" + target)) throw invalid("ETL_DUPLICATE_EDGE");
            if (out.get(source) != 0 || in.get(target) != 0) throw invalid("ETL_INVALID_CARDINALITY");
            successors.put(source, target);
            out.put(source, 1);
            in.put(target, 1);
        }
        for (String id : byId.keySet()) {
            if (in.get(id) != (sourceId.equals(id) ? 0 : 1)
                    || out.get(id) != (sinkId.equals(id) ? 0 : 1)) {
                throw invalid("ETL_INVALID_CARDINALITY");
            }
        }
        Set<String> visited = new HashSet<>();
        String current = sourceId;
        while (current != null) {
            if (!visited.add(current)) throw invalid("ETL_CYCLE");
            if (sinkId.equals(current)) break;
            current = successors.get(current);
        }
        // With exact degrees, any component outside the source-to-sink chain is a cycle.
        if (!sinkId.equals(current) || visited.size() != nodes.size()) throw invalid("ETL_CYCLE");

        ObjectNode result = definition.deepCopy();
        for (JsonNode node : result.withArray("nodes")) {
            if ("JDBC_SINK".equals(node.path("kind").asText())) {
                sinkDefaults((ObjectNode) node.get("config"));
            } else if ("FILE_SINK".equals(node.path("kind").asText())) {
                EtlFileOutputContract.defaults((ObjectNode) node.get("config"));
            }
        }
        return (ObjectNode) canonical(result);
    }

    static void config(String kind, JsonNode config) {
        switch (kind) {
            case "FILE_SOURCE":
                EtlFileSchema.validateConfig(config);
                return;
            case "HTTP_SOURCE":
                EtlFileSchema.validateHttpConfig(config);
                return;
            case "JDBC_SOURCE":
                EtlGraphContract.config(kind, config);
                return;
            case "JDBC_SINK":
                sink(config);
                return;
            case "FILE_SINK":
                EtlFileOutputContract.config(config);
                return;
            case "MAP":
                fields(config, "mappings");
                Set<String> targets = new HashSet<>();
                for (JsonNode mapping : array(config, "mappings", 1, 256)) {
                    fields(mapping, "source", "target");
                    identifier(mapping, "source", false);
                    if (!targets.add(identifier(mapping, "target", false))) {
                        throw invalid("ETL_DUPLICATE_MAPPING");
                    }
                }
                return;
            case "TYPE_CAST":
                fields(config, "fields");
                EtlFileSchema.validateFields(config.get("fields"));
                return;
            case "STRING":
                fields(config, "fields");
                Set<String> normalized = new HashSet<>();
                for (JsonNode operation : array(config, "fields", 1, 256)) {
                    fields(operation, "name", "action");
                    if (!normalized.add(identifier(operation, "name", false))) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
                    String action = text(operation, "action", 16, false);
                    if (!"TRIM".equals(action) && !"LOWER".equals(action) && !"UPPER".equals(action)) {
                        throw invalid("ETL_OPERATOR_UNAVAILABLE");
                    }
                }
                return;
            case "NUMBER":
                number(config);
                return;
            case "TEXT":
                textOperations(config);
                return;
            case "DATE":
                dateOperations(config);
                return;
            case "MASK":
            case "EXPRESSION":
            case "JSON_EXTRACT":
            case "UNNEST":
                EtlP5TransformContract.validateConfig(kind, config);
                return;
            case "NULL_POLICY":
                nullPolicy(config);
                return;
            case "FILTER":
                fields(config, "predicate");
                predicate(config.get("predicate"), 1, new int[1]);
                return;
            case "ASSERT":
                fields(config, "predicate", "quality");
                predicate(config.get("predicate"), 1, new int[1]);
                if (config.has("quality")) EtlQualityContract.validate(config.get("quality"));
                return;
            case "SORT":
                sort(config);
                return;
            case "DEDUP":
                dedup(config);
                return;
            case "GROUP_BY":
                groupBy(config);
                return;
            default:
                throw invalid("ETL_OPERATOR_UNAVAILABLE");
        }
    }

    /** The stateful set is fixed; a new buffered operator needs its own capability version. */
    static boolean stateful(String kind) {
        return "SORT".equals(kind) || "DEDUP".equals(kind) || "GROUP_BY".equals(kind);
    }

    private static void sort(JsonNode config) {
        fields(config, "keys", "maxRows", "maxBufferBytes");
        orderedKeys(config);
        optionalInteger(config, "maxRows", 1, 100000);
        optionalInteger(config, "maxBufferBytes", 1024, 67108864);
    }

    private static void dedup(JsonNode config) {
        fields(config, "keys", "keep", "maxRows", "maxBufferBytes");
        keyNames(config);
        // Only exact FIRST is defined; LAST is a separate later card.
        if (!"FIRST".equals(text(config, "keep", 16, false))) throw invalid("ETL_OPERATOR_UNAVAILABLE");
        optionalInteger(config, "maxRows", 1, 100000);
        optionalInteger(config, "maxBufferBytes", 1024, 67108864);
    }

    private static void groupBy(JsonNode config) {
        fields(config, "groupBy", "aggregates", "maxGroups", "maxStateBytes");
        Set<String> names = groupNames(config);
        for (JsonNode aggregate : array(config, "aggregates", 1, MAX_AGGREGATES)) {
            fields(aggregate, "name", "function", "field");
            String name = identifier(aggregate, "name", false);
            if (!names.add(name)) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
            String function = text(aggregate, "function", 16, false);
            switch (function) {
                case "COUNT":
                    // COUNT(*) omits the field; COUNT(field) names an existing column later.
                    if (aggregate.has("field")) identifier(aggregate, "field", false);
                    break;
                case "SUM":
                case "MIN":
                case "MAX":
                    identifier(aggregate, "field", false);
                    break;
                default:
                    throw invalid("ETL_OPERATOR_UNAVAILABLE");
            }
        }
        optionalInteger(config, "maxGroups", 1, 100000);
        optionalInteger(config, "maxStateBytes", 1024, 67108864);
    }

    /** SORT keys are complete objects: field, direction and NULL placement are all required. */
    private static void orderedKeys(JsonNode config) {
        JsonNode keys = config.get("keys");
        if (keys == null || !keys.isArray() || keys.size() < 1 || keys.size() > MAX_KEYS) throw invalid("ETL_INVALID_ARRAY");
        Set<String> names = new HashSet<>();
        for (JsonNode key : keys) {
            fields(key, "field", "direction", "nulls");
            if (!names.add(identifier(key, "field", false))) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
            String direction = text(key, "direction", 16, false);
            if (!"ASC".equals(direction) && !"DESC".equals(direction)) throw invalid("ETL_OPERATOR_UNAVAILABLE");
            String nulls = text(key, "nulls", 16, false);
            if (!"FIRST".equals(nulls) && !"LAST".equals(nulls)) throw invalid("ETL_OPERATOR_UNAVAILABLE");
        }
    }

    /** DEDUP keys are bare column names; exact FIRST keeps the first row of each key group. */
    private static void keyNames(JsonNode config) {
        JsonNode keys = config.get("keys");
        if (keys == null || !keys.isArray() || keys.size() < 1 || keys.size() > MAX_KEYS) throw invalid("ETL_INVALID_ARRAY");
        Set<String> names = new HashSet<>();
        for (JsonNode key : keys) {
            if (!names.add(name(key))) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
        }
    }

    private static Set<String> groupNames(JsonNode config) {
        JsonNode groupBy = config.get("groupBy");
        // An empty array is the global aggregation and stays legal.
        if (groupBy == null || !groupBy.isArray() || groupBy.size() > MAX_KEYS) throw invalid("ETL_INVALID_ARRAY");
        Set<String> names = new HashSet<>();
        for (JsonNode field : groupBy) {
            if (!names.add(name(field))) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
        }
        return names;
    }

    /** Field names appear as bare JSON strings; they reuse the identifier character rules. */
    private static String name(JsonNode value) {
        if (value == null || !value.isTextual() || value.textValue().length() > 128
                || value.textValue().trim().isEmpty()) throw invalid("ETL_INVALID_TEXT");
        String name = value.textValue();
        for (int i = 0; i < name.length(); i++) {
            if (Character.isISOControl(name.charAt(i)) || Character.isSurrogate(name.charAt(i))) {
                throw invalid("ETL_INVALID_IDENTIFIER");
            }
        }
        return name;
    }

    private static void textOperations(JsonNode config) {
        fields(config, "fields");
        Set<String> names = new HashSet<>();
        for (JsonNode operation : array(config, "fields", 1, 256)) {
            if (!names.add(identifier(operation, "name", false))) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
            String action = text(operation, "action", 16, false);
            switch (action) {
                case "TRIM": case "LOWER": case "UPPER": case "LTRIM": case "RTRIM":
                    fields(operation, "name", "action");
                    break;
                case "REPLACE":
                    fields(operation, "name", "action", "search", "replacement");
                    text(operation, "search", 1024, true);
                    if (operation.get("search").textValue().isEmpty()) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
                    text(operation, "replacement", 1024, true);
                    break;
                case "PREFIX": case "SUFFIX":
                    fields(operation, "name", "action", "value");
                    text(operation, "value", 1024, true);
                    break;
                case "SUBSTRING":
                    fields(operation, "name", "action", "start", "length");
                    integer(operation, "start", 0, 1048576);
                    integer(operation, "length", 0, 1048576);
                    break;
                default: throw invalid("ETL_OPERATOR_UNAVAILABLE");
            }
        }
    }

    private static void dateOperations(JsonNode config) {
        fields(config, "fields");
        Set<String> names = new HashSet<>();
        for (JsonNode operation : array(config, "fields", 1, 256)) {
            if (!names.add(identifier(operation, "name", false))) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
            String action = text(operation, "action", 16, false);
            if ("ADD".equals(action)) {
                fields(operation, "name", "action", "unit", "amount");
                integer(operation, "amount", -366000, 366000);
            } else if ("TRUNCATE".equals(action)) {
                fields(operation, "name", "action", "unit");
            } else throw invalid("ETL_OPERATOR_UNAVAILABLE");
            String unit = text(operation, "unit", 16, false);
            if (!new HashSet<>(java.util.Arrays.asList("YEARS", "MONTHS", "DAYS", "HOURS", "MINUTES", "SECONDS")).contains(unit)) {
                throw invalid("ETL_OPERATOR_UNAVAILABLE");
            }
        }
    }

    private static boolean sameDataSourceBinding(JsonNode source, JsonNode sink) {
        boolean sourceById = source.has("dataSourceId");
        boolean sinkById = sink.has("dataSourceId");
        if (sourceById != sinkById) return false;
        if (sourceById) return source.path("dataSourceId").asLong(-1L) == sink.path("dataSourceId").asLong(-2L);
        return source.has("dataSourceRef") && sink.has("dataSourceRef")
                && source.path("dataSourceRef").asText("").equals(sink.path("dataSourceRef").asText(""));
    }

    private static void sink(JsonNode config) {
        fields(config, "dataSourceId", "dataSourceRef", "schema", "table", "batchSize", "maxRows",
                "timeoutSeconds", "maxValueBytes", "writeMode", "tableCreation");
        EtlGraphContract.tableCreation(config);
        optionalInteger(config, "batchSize", 1, 500);
        optionalInteger(config, "maxRows", 1, 100000);
        optionalInteger(config, "timeoutSeconds", 1, 600);
        optionalInteger(config, "maxValueBytes", 1024, 1048576);
        if (config.has("writeMode") && !new java.util.HashSet<>(java.util.Arrays.asList(
                "INSERT", "UPSERT", "DELETE_MARKED")).contains(text(config, "writeMode", 16, false))) {
            throw invalid("ETL_WRITE_MODE_UNAVAILABLE");
        }
        EtlGraphContract.dataSource(config);
        identifier(config, "schema", true);
        identifier(config, "table", false);
    }

    private static void number(JsonNode config) {
        fields(config, "fields");
        Set<String> names = new HashSet<>();
        for (JsonNode operation : array(config, "fields", 1, 256)) {
            fields(operation, "name", "action", "operand", "roundingMode");
            if (!names.add(identifier(operation, "name", false))) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
            String action = text(operation, "action", 16, false);
            boolean binary = "ADD".equals(action) || "SUBTRACT".equals(action)
                    || "MULTIPLY".equals(action) || "DIVIDE".equals(action);
            if (!binary && !"ABS".equals(action) && !"NEGATE".equals(action)) {
                throw invalid("ETL_OPERATOR_UNAVAILABLE");
            }
            if (binary) {
                String operand = text(operation, "operand", 128, false);
                if (!operand.matches("-?(0|[1-9][0-9]*)(\\.[0-9]+)?")
                        || ("DIVIDE".equals(action) && new BigDecimal(operand).signum() == 0)) {
                    throw invalid("ETL_CHAIN_SCHEMA_INVALID");
                }
            } else if (operation.has("operand")) {
                throw invalid("ETL_CHAIN_SCHEMA_INVALID");
            }
            String roundingMode = text(operation, "roundingMode", 16, false);
            try {
                RoundingMode.valueOf(roundingMode);
            } catch (IllegalArgumentException ex) {
                throw invalid("ETL_CHAIN_SCHEMA_INVALID");
            }
        }
    }

    private static void nullPolicy(JsonNode config) {
        fields(config, "fields");
        Set<String> names = new HashSet<>();
        for (JsonNode field : array(config, "fields", 1, 256)) {
            fields(field, "name", "action", "value");
            if (!names.add(identifier(field, "name", false))) throw invalid("ETL_DUPLICATE_NULL_POLICY");
            String action = text(field, "action", 16, false);
            if ("FAIL".equals(action)) {
                if (field.has("value")) throw invalid("ETL_NULL_VALUE_FORBIDDEN");
            } else if ("DEFAULT".equals(action)) {
                literal(field.get("value"));
            } else {
                throw invalid("ETL_NULL_ACTION_UNAVAILABLE");
            }
        }
    }

    static void validatePredicate(JsonNode predicate) {
        predicate(predicate, 1, new int[1]);
    }

    private static void predicate(JsonNode predicate, int depth, int[] budget) {
        if (depth > MAX_FILTER_DEPTH) throw invalid("ETL_FILTER_DEPTH");
        if (++budget[0] > MAX_FILTER_NODES) throw invalid("ETL_FILTER_NODES");
        fields(predicate, "op", "args", "arg", "field", "value");
        String op = text(predicate, "op", 16, false);
        switch (op) {
            case "AND":
            case "OR":
                fields(predicate, "op", "args");
                for (JsonNode arg : array(predicate, "args", 2, 16)) {
                    predicate(arg, depth + 1, budget);
                }
                return;
            case "NOT":
                fields(predicate, "op", "arg");
                predicate(predicate.get("arg"), depth + 1, budget);
                return;
            case "IS_NULL":
            case "IS_NOT_NULL":
                fields(predicate, "op", "field");
                identifier(predicate, "field", false);
                return;
            case "EQ":
            case "NE":
            case "LT":
            case "LE":
            case "GT":
            case "GE":
                fields(predicate, "op", "field", "value");
                identifier(predicate, "field", false);
                literal(predicate.get("value"));
                return;
            default:
                throw invalid("ETL_FILTER_OPERATOR_UNAVAILABLE");
        }
    }

    private static void literal(JsonNode value) {
        if (value == null || !(value.isTextual() || value.isBoolean() || value.isNumber())) {
            throw invalid("ETL_INVALID_LITERAL");
        }
        if (value.isTextual() && value.textValue().length() > 4096) {
            throw invalid("ETL_STRING_TOO_LONG");
        }
        // BigDecimal can exceed the double range while remaining a finite JSON number.
        if (value.isFloatingPointNumber() && !value.isBigDecimal()
                && (Double.isNaN(value.doubleValue()) || Double.isInfinite(value.doubleValue()))) {
            throw invalid("ETL_INVALID_LITERAL");
        }
    }

    private static String id(JsonNode node, String field) {
        String id = text(node, field, 128, false);
        if (!id.matches("[A-Za-z_][A-Za-z0-9_-]{0,127}")) throw invalid("ETL_INVALID_ID");
        return id;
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

    static void sinkDefaults(ObjectNode config) {
        defaultInteger(config, "batchSize", 200);
        defaultInteger(config, "maxRows", 10000);
        defaultInteger(config, "timeoutSeconds", 300);
        defaultInteger(config, "maxValueBytes", 65536);
        if (!config.has("writeMode")) config.put("writeMode", "INSERT");
    }

    private static void defaultInteger(ObjectNode node, String field, int value) {
        if (!node.has(field)) node.put(field, value);
    }
}

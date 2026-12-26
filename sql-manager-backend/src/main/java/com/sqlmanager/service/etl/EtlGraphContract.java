package com.sqlmanager.service.etl;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.engine.validation.ValidationQueryScope;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeSet;

public final class EtlGraphContract {
    public static final int PROTOCOL_VERSION = 1;
    public static final int MAX_JSON_BYTES = 262144;
    public static final int MAX_IMPORT_JSON_BYTES = 1048576;
    private static final ObjectMapper JSON = new ObjectMapper(new JsonFactory()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION))
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .setNodeFactory(JsonNodeFactory.withExactBigDecimals(true));

    private EtlGraphContract() { }

    public static ObjectNode readObject(InputStream input) {
        return readObject(input, MAX_JSON_BYTES);
    }

    /** Imports include a portable envelope and may contain whitespace from external editors. */
    public static ObjectNode readObject(InputStream input, int maxBytes) {
        if (maxBytes < 1 || maxBytes > MAX_IMPORT_JSON_BYTES) throw new IllegalArgumentException("Invalid JSON byte budget");
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int length;
            while ((length = input.read(buffer)) != -1) {
                if (bytes.size() + length > maxBytes) throw invalid("ETL_REQUEST_TOO_LARGE");
                bytes.write(buffer, 0, length);
            }
            String text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes.toByteArray())).toString();
            int depth = 0;
            int roots = 0;
            int tokens = 0;
            try (JsonParser parser = JSON.getFactory().createParser(text)) {
                JsonToken token;
                while ((token = parser.nextToken()) != null) {
                    if (++tokens > 50000) throw invalid("ETL_REQUEST_TOO_LARGE");
                    if (token == JsonToken.START_OBJECT || token == JsonToken.START_ARRAY) {
                        if (depth++ == 0) roots++;
                        if (depth > 32) throw invalid("ETL_JSON_DEPTH");
                    } else if (token == JsonToken.END_OBJECT || token == JsonToken.END_ARRAY) {
                        depth--;
                    } else if (token.isScalarValue() && depth == 0) {
                        roots++;
                    }
                    if (roots > 1) throw invalid("ETL_INVALID_JSON");
                    if ((token == JsonToken.FIELD_NAME || token == JsonToken.VALUE_STRING)
                            && parser.getTextLength() > 4096) throw invalid("ETL_STRING_TOO_LONG");
                    if (token.isNumeric() && parser.getTextLength() > 128) {
                        throw invalid("ETL_NUMBER_TOO_LONG");
                    }
                }
            }
            JsonNode node = JSON.readTree(text);
            if (roots != 1 || node == null || !node.isObject()) throw invalid("ETL_INVALID_JSON");
            return (ObjectNode) node;
        } catch (CharacterCodingException ex) {
            throw invalid("ETL_INVALID_UTF8");
        } catch (IOException ex) {
            throw invalid("ETL_INVALID_JSON");
        }
    }

    public static ObjectNode validate(JsonNode definition) {
        fields(definition, EtlParameterContract.definitionFields());
        EtlParameterContract.validateSchema(definition);
        // Query is a distinct source, never an optional predicate on a TABLE or a DAG node.
        for (JsonNode node : definition.path("nodes")) {
            JsonNode config = node.path("config");
            if ("HTTP_SOURCE".equals(node.path("kind").asText()) && EtlFileSchema.hasHttpV2Options(config)
                    && (integer(definition, "protocolVersion", 1, Integer.MAX_VALUE) != EtlChainContract.PROTOCOL_VERSION
                    || !EtlDagContract.applies(definition) || EtlRejectSnapshotContract.applies(definition))) {
                throw invalid("ETL_UNKNOWN_FIELD");
            }
            if (!"JDBC_SOURCE".equals(node.path("kind").asText()) || !config.has("sourceMode")) continue;
            if (integer(definition, "protocolVersion", 1, Integer.MAX_VALUE) != EtlChainContract.PROTOCOL_VERSION
                    || EtlDagContract.applies(definition) || EtlRejectSnapshotContract.applies(definition)) {
                throw invalid("ETL_QUERY_TOPOLOGY_UNSUPPORTED");
            }
        }
        if (integer(definition, "protocolVersion", 1, Integer.MAX_VALUE) == EtlChainContract.PROTOCOL_VERSION) {
            if (EtlRejectSnapshotContract.applies(definition)) return EtlRejectSnapshotContract.validateDefinition(definition);
            return EtlDagContract.applies(definition) ? EtlDagContract.validate(definition) : EtlChainContract.validate(definition);
        }
        if (integer(definition, "protocolVersion", 1, Integer.MAX_VALUE) != PROTOCOL_VERSION) {
            throw invalid("ETL_PROTOCOL_UNSUPPORTED");
        }
        ArrayNode nodes = array(definition, "nodes", 3, 3);
        ArrayNode edges = array(definition, "edges", 2, 2);
        Map<String, JsonNode> byId = new HashMap<>();
        Set<String> kinds = new HashSet<>();
        for (JsonNode node : nodes) {
            fields(node, "id", "kind", "config");
            String id = id(node, "id");
            if (byId.put(id, node) != null) throw invalid("ETL_DUPLICATE_NODE");
            String kind = text(node, "kind", 32, false);
            if (!Arrays.asList("JDBC_SOURCE", "FILE_SOURCE", "HTTP_SOURCE", "MAP", "JDBC_SINK").contains(kind)) {
                throw invalid("ETL_OPERATOR_UNAVAILABLE");
            }
            if (!kinds.add(kind)) throw invalid("ETL_P1_LINEAR_GRAPH_REQUIRED");
            config(kind, node.get("config"));
        }
        if (kinds.size() != 3 || !kinds.contains("MAP") || !kinds.contains("JDBC_SINK")
                || !(kinds.contains("JDBC_SOURCE") || kinds.contains("FILE_SOURCE") || kinds.contains("HTTP_SOURCE"))) {
            throw invalid("ETL_P1_LINEAR_GRAPH_REQUIRED");
        }
        Map<String, List<String>> successors = new HashMap<>();
        Map<String, Integer> in = new HashMap<>();
        Map<String, Integer> out = new HashMap<>();
        for (String id : byId.keySet()) {
            successors.put(id, new ArrayList<>());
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
                    || "JDBC_SINK".equals(byId.get(source).path("kind").asText())
                    || "JDBC_SOURCE".equals(byId.get(target).path("kind").asText())
                    || "FILE_SOURCE".equals(byId.get(target).path("kind").asText())
                    || "HTTP_SOURCE".equals(byId.get(target).path("kind").asText())) {
                throw invalid("ETL_INVALID_PORT");
            }
            if (!connections.add(source + ":" + target)) throw invalid("ETL_DUPLICATE_EDGE");
            successors.get(source).add(target);
            in.put(target, in.get(target) + 1);
            out.put(source, out.get(source) + 1);
        }
        Map<String, Integer> remaining = new HashMap<>(in);
        PriorityQueue<String> ready = new PriorityQueue<>();
        for (String id : byId.keySet()) if (remaining.get(id) == 0) ready.add(id);
        int visited = 0;
        while (!ready.isEmpty()) {
            String id = ready.remove();
            visited++;
            for (String target : successors.get(id)) {
                remaining.put(target, remaining.get(target) - 1);
                if (remaining.get(target) == 0) ready.add(target);
            }
        }
        if (visited != nodes.size()) throw invalid("ETL_CYCLE");
        for (Map.Entry<String, JsonNode> entry : byId.entrySet()) {
            String kind = entry.getValue().path("kind").asText();
            boolean source = "JDBC_SOURCE".equals(kind) || "FILE_SOURCE".equals(kind) || "HTTP_SOURCE".equals(kind);
            if (in.get(entry.getKey()) != (source ? 0 : 1)
                    || out.get(entry.getKey()) != ("JDBC_SINK".equals(kind) ? 0 : 1)) {
                throw invalid("ETL_INVALID_CARDINALITY");
            }
        }
        ObjectNode result = definition.deepCopy();
        for (JsonNode node : result.withArray("nodes")) {
            if ("JDBC_SINK".equals(node.path("kind").asText())) {
                ObjectNode config = (ObjectNode) node.get("config");
                defaultInteger(config, "batchSize", 200);
                defaultInteger(config, "maxRows", 10000);
                defaultInteger(config, "timeoutSeconds", 300);
                defaultInteger(config, "maxValueBytes", 65536);
                if (!config.has("writeMode")) config.put("writeMode", "INSERT");
            }
        }
        return (ObjectNode) canonical(result);
    }

    public static void fields(JsonNode node, String... allowed) {
        if (node == null || !node.isObject()) throw invalid("ETL_OBJECT_REQUIRED");
        Set<String> names = new HashSet<>(Arrays.asList(allowed));
        Iterator<String> fields = node.fieldNames();
        while (fields.hasNext()) if (!names.contains(fields.next())) throw invalid("ETL_UNKNOWN_FIELD");
    }

    public static String text(JsonNode node, String field, int maximum, boolean blankAllowed) {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual() || value.textValue().length() > maximum
                || (!blankAllowed && value.textValue().trim().isEmpty())) {
            throw invalid("ETL_INVALID_TEXT");
        }
        return value.textValue();
    }

    public static long integer(JsonNode node, String field, long minimum, long maximum) {
        JsonNode value = node.get(field);
        if (value == null || !value.isIntegralNumber() || !value.canConvertToLong()
                || value.longValue() < minimum || value.longValue() > maximum) {
            throw invalid("ETL_INVALID_INTEGER");
        }
        return value.longValue();
    }

    public static JsonNode canonical(JsonNode node) {
        if (node.isObject()) {
            ObjectNode sorted = JSON.createObjectNode();
            Set<String> fields = new TreeSet<>();
            node.fieldNames().forEachRemaining(fields::add);
            for (String field : fields) sorted.set(field, canonical(node.get(field)));
            return sorted;
        }
        if (node.isArray()) {
            ArrayNode sorted = JSON.createArrayNode();
            for (JsonNode value : node) sorted.add(canonical(value));
            return sorted;
        }
        return node.deepCopy();
    }

    static void config(String kind, JsonNode config) {
        if ("MAP".equals(kind)) {
            fields(config, "mappings");
            Set<String> targets = new HashSet<>();
            for (JsonNode mapping : array(config, "mappings", 1, 256)) {
                fields(mapping, "source", "target");
                identifier(mapping, "source", false);
                if (!targets.add(identifier(mapping, "target", false))) throw invalid("ETL_DUPLICATE_MAPPING");
            }
            return;
        }
        if ("FILE_SOURCE".equals(kind)) {
            EtlFileSchema.validateConfig(config);
            return;
        }
        if ("HTTP_SOURCE".equals(kind)) {
            EtlFileSchema.validateHttpConfig(config);
            return;
        }
        if ("JDBC_SOURCE".equals(kind)) {
            String sourceMode = config.has("sourceMode") ? text(config, "sourceMode", 16, false) : "TABLE";
            if (!"TABLE".equals(sourceMode) && !"QUERY".equals(sourceMode)) throw invalid("ETL_QUERY_SOURCE_MODE_INVALID");
            if ("QUERY".equals(sourceMode)) {
                fields(config, "dataSourceId", "dataSourceRef", "sourceMode", "querySql");
                String querySql = text(config, "querySql", 16384, false);
                if (querySql.trim().isEmpty()) throw invalid("ETL_QUERY_SQL_REQUIRED");
                dataSource(config);
                return;
            }
            if (config.has("querySql")) throw invalid("ETL_QUERY_SOURCE_MODE_INVALID");
            fields(config, "dataSourceId", "dataSourceRef", "schema", "table", "whereCondition",
                    "watermarkColumns", "watermarkMode", "deleteFlagColumn", "sourceMode");
            if (config.has("deleteFlagColumn")) identifier(config, "deleteFlagColumn", false);
            if (config.has("whereCondition")) {
                String predicate = text(config, "whereCondition", 1024, true).trim();
                try {
                    ValidationQueryScope.sourcePredicate(predicate, null, null, null, "MYSQL");
                } catch (RuntimeException ex) {
                    throw invalid("ETL_PREDICATE_UNSUPPORTED");
                }
            }
        } else {
            fields(config, "dataSourceId", "dataSourceRef", "schema", "table", "batchSize", "maxRows",
                    "timeoutSeconds", "maxValueBytes", "writeMode", "tableCreation");
            tableCreation(config);
            optionalInteger(config, "batchSize", 1, 500);
            optionalInteger(config, "maxRows", 1, 100000);
            optionalInteger(config, "timeoutSeconds", 1, 600);
            optionalInteger(config, "maxValueBytes", 1024, 1048576);
            if (config.has("writeMode") && !"INSERT".equals(text(config, "writeMode", 16, false))) {
                throw invalid("ETL_WRITE_MODE_UNAVAILABLE");
            }
        }
        dataSource(config);
        identifier(config, "schema", true);
        identifier(config, "table", false);
    }

    /**
     * EXP-08B: one JDBC endpoint is identified either by local id or by deployment-scoped name.
     * Exactly one form is allowed; a logical reference is never resolved here.
     */
    static long dataSource(JsonNode config) {
        boolean byId = config.has("dataSourceId");
        boolean byRef = config.has("dataSourceRef");
        if (byId && byRef) throw invalid("ETL_ENVIRONMENT_BINDING_AMBIGUOUS");
        if (byRef) {
            identifier(config, "dataSourceRef", false);
            return -1L;
        }
        if (!byId) throw invalid("ETL_ENVIRONMENT_BINDING_MISSING");
        return integer(config, "dataSourceId", 1, Long.MAX_VALUE);
    }

    static void tableCreation(JsonNode config) {
        if (!config.has("tableCreation")) return;
        JsonNode option = config.get("tableCreation");
        String mode = option.path("mode").textValue();
        JsonNode keys = option.path("primaryKeys");
        if (!option.isObject() || option.size() != 2 || !("BEFORE_PUBLISH".equals(mode) || "ON_RUN".equals(mode))
                || !keys.isArray() || keys.size() == 0 || keys.size() > 16
                || !creationIdentifier(config.path("schema")) || !creationIdentifier(config.path("table"))) {
            throw invalid("ETL_TABLE_CREATION_INVALID");
        }
        Set<String> seen = new HashSet<>();
        for (JsonNode key : keys) {
            if (!creationIdentifier(key) || !seen.add(key.textValue().toUpperCase(java.util.Locale.ROOT))) {
                throw invalid("ETL_TABLE_CREATION_INVALID");
            }
        }
    }

    private static boolean creationIdentifier(JsonNode node) {
        String value = node.textValue();
        return value != null && value.length() <= 64 && value.matches("[\\p{L}_][\\p{L}\\p{Nd}_]*");
    }

    public static String identifier(JsonNode node, String field, boolean blankAllowed) {
        String value = text(node, field, 128, blankAllowed);
        for (int i = 0; i < value.length(); i++) {
            if (Character.isISOControl(value.charAt(i)) || Character.isSurrogate(value.charAt(i))) {
                throw invalid("ETL_INVALID_IDENTIFIER");
            }
        }
        return value;
    }

    private static String id(JsonNode node, String field) {
        String id = text(node, field, 128, false);
        if (!id.matches("[A-Za-z_][A-Za-z0-9_-]{0,127}")) throw invalid("ETL_INVALID_ID");
        return id;
    }

    private static ArrayNode array(JsonNode node, String field, int minimum, int maximum) {
        JsonNode array = node.get(field);
        if (array == null || !array.isArray() || array.size() < minimum || array.size() > maximum) {
            throw invalid("ETL_INVALID_ARRAY");
        }
        return (ArrayNode) array;
    }

    private static void optionalInteger(JsonNode node, String field, long minimum, long maximum) {
        if (node.has(field)) integer(node, field, minimum, maximum);
    }

    private static void defaultInteger(ObjectNode node, String field, int value) {
        if (!node.has(field)) node.put(field, value);
    }

    static ContractException invalid(String code) {
        return new ContractException(code);
    }

    public static final class ContractException extends RuntimeException {
        private final String code;

        private ContractException(String code) {
            super(code);
            this.code = code;
        }

        public String getCode() { return code; }
    }
}

package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class EtlChainPlanner {
    private EtlChainPlanner() { }

    static ObjectNode compile(JsonNode definition) {
        return compile(definition, null);
    }

    static ObjectNode compile(JsonNode definition, JsonNode frozenSource) {
        ObjectNode graph = EtlChainContract.validate(definition);
        Map<String, JsonNode> nodes = new LinkedHashMap<>();
        Map<String, String> next = new LinkedHashMap<>();
        JsonNode source = null;
        JsonNode sink = null;
        for (JsonNode node : graph.get("nodes")) {
            nodes.put(node.get("id").textValue(), node);
            String kind = node.get("kind").textValue();
            if ("FILE_SOURCE".equals(kind) || "HTTP_SOURCE".equals(kind) || "JDBC_SOURCE".equals(kind)) source = node;
            if ("JDBC_SINK".equals(kind) || "FILE_SINK".equals(kind)) sink = node;
        }
        for (JsonNode edge : graph.get("edges")) {
            next.put(edge.get("source").textValue(), edge.get("target").textValue());
        }
        if (source == null || sink == null) throw invalid();
        int maxValueBytes = sink.get("config").has("maxValueBytes")
                ? (int) EtlGraphContract.integer(sink.get("config"), "maxValueBytes", 1024, 1048576)
                : 65536;
        ArrayNode fields = "JDBC_SOURCE".equals(source.get("kind").textValue())
                ? jdbcFields(frozenSource) : EtlFileSchema.validateFields(source.get("config").get("fields")).deepCopy();
        ArrayNode steps = JsonNodeFactory.instance.arrayNode();
        String current = next.get(source.get("id").textValue());
        while (current != null && !current.equals(sink.get("id").textValue())) {
            if (steps.size() >= 16) throw invalid();
            JsonNode node = nodes.get(current);
            if (node == null) throw invalid();
            ObjectNode step = step(node, fields, maxValueBytes);
            steps.add(step);
            fields = (ArrayNode) step.get("outputFields");
            current = next.get(current);
        }
        if (steps.size() < 1 || current == null) throw invalid();
        ObjectNode result = JsonNodeFactory.instance.objectNode();
        result.set("steps", steps);
        result.set("outputFields", fields);
        return result;
    }

    static ObjectNode step(JsonNode node, ArrayNode fields, int maxValueBytes) {
        String kind = node.get("kind").textValue();
        ArrayNode output;
        switch (kind) {
            case "MAP":
                output = map(fields, node.get("config"));
                break;
            case "TYPE_CAST":
                output = cast(fields, node.get("config"));
                break;
            case "NULL_POLICY":
                output = nullPolicy(fields, node.get("config"), maxValueBytes);
                break;
            case "STRING":
            case "TEXT":
            case "NUMBER":
            case "DATE":
                EtlChainContract.config(kind, node.get("config"));
                Map<String, JsonNode> named = fieldsByName(fields);
                for (JsonNode operation : node.get("config").get("fields")) {
                    JsonNode field = named.get(operation.get("name").textValue());
                    if (field == null) throw invalid();
                    String type = field.get("type").textValue();
                    if ("DATE".equals(kind)) {
                        String unit = operation.get("unit").textValue();
                        if (!("DATE".equals(type) || "TIME".equals(type) || "LOCAL_DATETIME".equals(type) || "INSTANT".equals(type))
                                || "DATE".equals(type) && !("YEARS".equals(unit) || "MONTHS".equals(unit) || "DAYS".equals(unit))
                                || "TIME".equals(type) && !("HOURS".equals(unit) || "MINUTES".equals(unit) || "SECONDS".equals(unit))) throw invalid();
                    } else if ("NUMBER".equals(kind) ? !"INT64".equals(type) && !"DECIMAL".equals(type) : !"STRING".equals(type)) throw invalid();
                }
                output = fields.deepCopy();
                break;
            case "FILTER":
            case "ASSERT":
                predicate(node.get("config").get("predicate"), fieldsByName(fields), maxValueBytes, 1, new int[1]);
                output = fields.deepCopy();
                break;
            case "SORT":
            case "DEDUP":
                // Both preserve row identity and every column declaration.
                EtlChainContract.config(kind, node.get("config"));
                orderKeys(node.get("config"), fields, kind);
                output = fields.deepCopy();
                break;
            case "GROUP_BY":
                EtlChainContract.config(kind, node.get("config"));
                output = groupBy(fields, node.get("config"));
                break;
            case EtlP5TransformContract.MASK:
                EtlP5TransformContract.validateConfig(kind, node.get("config"));
                output = maskStep(fields, node.get("config"));
                break;
            case EtlP5TransformContract.EXPRESSION:
                EtlP5TransformContract.validateConfig(kind, node.get("config"));
                output = expressionStep(fields, node.get("config"));
                break;
            case EtlP5TransformContract.JSON_EXTRACT:
                EtlP5TransformContract.validateConfig(kind, node.get("config"));
                output = jsonExtractStep(fields, node.get("config"));
                break;
            case EtlP5TransformContract.UNNEST:
                EtlP5TransformContract.validateConfig(kind, node.get("config"));
                output = unnestStep(fields, node.get("config"));
                break;
            default:
                throw invalid();
        }
        ObjectNode step = JsonNodeFactory.instance.objectNode();
        step.put("nodeId", node.get("id").textValue());
        step.put("kind", kind);
        step.set("config", node.get("config").deepCopy());
        step.set("inputFields", fields.deepCopy());
        step.set("outputFields", output.deepCopy());
        return step;
    }

    private static ArrayNode maskStep(ArrayNode fields, JsonNode config) {
        Map<String, JsonNode> named = fieldsByName(fields);
        for (JsonNode rule : config.get("rules")) {
            String name = EtlGraphContract.identifier(rule, "field", false);
            if (!named.containsKey(name)) throw invalid();
        }
        return fields.deepCopy();
    }

    private static ArrayNode expressionStep(ArrayNode fields, JsonNode config) {
        ArrayNode output = fields.deepCopy();
        Map<String, JsonNode> named = fieldsByName(output);
        for (JsonNode rule : config.get("rules")) {
            String target = EtlGraphContract.identifier(rule, "targetField", false);
            String type = EtlGraphContract.text(rule, "type", 32, false).toUpperCase(java.util.Locale.ROOT);
            if (!named.containsKey(target)) {
                ObjectNode field = p5Field(target, type, rule, 256);
                output.add(field);
                named.put(target, field);
            }
        }
        return output;
    }

    private static ArrayNode jsonExtractStep(ArrayNode fields, JsonNode config) {
        ArrayNode output = fields.deepCopy();
        Map<String, JsonNode> named = fieldsByName(output);
        String defaultSrc = config.has("sourceField") && !config.get("sourceField").isNull()
                ? EtlGraphContract.identifier(config, "sourceField", false) : null;
        for (JsonNode ext : config.get("extractions")) {
            String src = ext.has("sourceField") && !ext.get("sourceField").isNull()
                    ? EtlGraphContract.identifier(ext, "sourceField", false) : defaultSrc;
            if (src == null || !named.containsKey(src)) throw invalid();
            String target = EtlGraphContract.identifier(ext, "targetField", false);
            String type = ext.has("type") && !ext.get("type").isNull()
                    ? EtlGraphContract.text(ext, "type", 32, false).toUpperCase(java.util.Locale.ROOT)
                    : "STRING";
            if (!named.containsKey(target)) {
                ObjectNode field = p5Field(target, type, ext, 1024);
                output.add(field);
                named.put(target, field);
            } else if (EtlP5TransformContract.hasArrayWildcard(ext.get("path").textValue())
                    && !"STRING".equals(named.get(target).path("type").asText())) {
                throw invalid(); // Existing columns keep their original type, even for default STRING rules.
            }
        }
        return output;
    }

    private static ArrayNode unnestStep(ArrayNode fields, JsonNode config) {
        ArrayNode output = fields.deepCopy();
        Map<String, JsonNode> named = fieldsByName(output);
        String sourceField = EtlGraphContract.identifier(config, "sourceField", false);
        if (!named.containsKey(sourceField)) throw invalid();
        String targetField = EtlGraphContract.identifier(config, "targetField", false);
        String targetType = config.has("targetType") && !config.get("targetType").isNull()
                ? EtlGraphContract.text(config, "targetType", 32, false).toUpperCase(java.util.Locale.ROOT)
                : "STRING";
        if (!named.containsKey(targetField)) {
            ObjectNode field = p5Field(targetField, targetType, config, 1024);
            output.add(field);
            named.put(targetField, field);
        }
        if (config.has("indexField") && !config.get("indexField").isNull()
                && !config.get("indexField").asText().trim().isEmpty()) {
            String indexField = EtlGraphContract.identifier(config, "indexField", false);
            if (!named.containsKey(indexField)) {
                ObjectNode idx = JsonNodeFactory.instance.objectNode()
                        .put("name", indexField).put("type", "INT64").put("nullable", true);
                output.add(idx);
                named.put(indexField, idx);
            }
        }
        return output;
    }

    private static ObjectNode p5Field(String name, String type, JsonNode config, int defaultMaxLength) {
        ObjectNode field = JsonNodeFactory.instance.objectNode()
                .put("name", name).put("type", type).put("nullable", true);
        switch (type) {
            case "DECIMAL":
                long precision = config.has("precision") ? EtlGraphContract.integer(config, "precision", 1, 38) : 18;
                long scale = config.has("scale") ? EtlGraphContract.integer(config, "scale", 0, Math.min(18, precision)) : 4;
                field.put("precision", precision).put("scale", scale);
                break;
            case "STRING":
            case "BINARY":
                long maxLen = config.has("maxLength")
                        ? EtlGraphContract.integer(config, "maxLength", 1, 65536) : defaultMaxLength;
                field.put("maxLength", maxLen);
                break;
            case "TIME":
            case "LOCAL_DATETIME":
            case "INSTANT":
                long frac = config.has("fractionalSecondPrecision")
                        ? EtlGraphContract.integer(config, "fractionalSecondPrecision", 0, 9) : 3;
                field.put("fractionalSecondPrecision", frac);
                break;
            case "BOOLEAN":
            case "INT64":
            case "DATE":
                break;
            default:
                throw invalid();
        }
        return field;
    }

    static ArrayNode identityMappings(JsonNode fields) {
        ArrayNode mappings = JsonNodeFactory.instance.arrayNode();
        for (JsonNode field : fields) {
            String name = field.get("name").textValue();
            mappings.addObject().put("source", name).put("target", name);
        }
        return mappings;
    }

    static ArrayNode jdbcFields(JsonNode source) {
        JsonNode columns = source == null ? null : source.get("columns");
        if (columns == null || !columns.isArray() || columns.size() < 1 || columns.size() > 256) throw invalid();
        String dialect = EtlGraphContract.text(source, "dialect", 16, false);
        ArrayNode fields = JsonNodeFactory.instance.arrayNode();
        for (JsonNode column : columns) {
            String name = EtlGraphContract.identifier(column, "name", false);
            String type = EtlGraphContract.text(column, "type", 32, false);
            if (column.get("nullable") == null || !column.get("nullable").isBoolean()
                    || column.get("unsigned") == null || !column.get("unsigned").isBoolean()
                    || column.get("unsigned").booleanValue()) throw invalid();
            ObjectNode field = fields.addObject().put("name", name).put("type", type)
                    .put("nullable", column.get("nullable").booleanValue());
            switch (type) {
                case "DECIMAL":
                    field.put("precision", EtlGraphContract.integer(column, "precision", 1, 1000));
                    field.put("scale", EtlGraphContract.integer(column, "scale", 0, field.get("precision").intValue()));
                    break;
                case "STRING":
                case "BINARY":
                    field.put("maxLength", Math.min(1048576, EtlGraphContract.integer(column, "precision", 1, Integer.MAX_VALUE)));
                    break;
                case "TIME":
                case "LOCAL_DATETIME":
                case "INSTANT":
                    int digits = EtlJdbcCompiler.fractionalSecondPrecision(column, dialect);
                    if (digits < 0 || digits > 9) throw invalid();
                    field.put("fractionalSecondPrecision", digits);
                    break;
                case "INT64":
                case "BOOLEAN":
                case "DATE":
                    break;
                default:
                    throw invalid();
            }
        }
        return EtlFileSchema.validateFields(fields);
    }

    // Both publication and replay select from the same validated linear graph.
    static String capability(JsonNode graph) {
        return EtlQualityContract.capability(baseCapability(graph), graph);
    }

    private static String baseCapability(JsonNode graph) {
        String sourceKind = null;
        boolean hasString = false;
        boolean hasNumber = false;
        boolean hasStateful = false;
        boolean jdbcWatermark = false;
        String writeMode = "INSERT";
        boolean deleteFlag = false;
        boolean querySource = false;
        for (JsonNode node : graph.get("nodes")) {
            String kind = node.get("kind").textValue();
            if ("FILE_SOURCE".equals(kind) || "HTTP_SOURCE".equals(kind) || "JDBC_SOURCE".equals(kind)) sourceKind = kind;
            if ("STRING".equals(kind)) hasString = true;
            if ("NUMBER".equals(kind)) hasNumber = true;
            if (EtlChainContract.stateful(kind)) hasStateful = true;
            if ("JDBC_SOURCE".equals(kind) && node.path("config").has("watermarkMode")) jdbcWatermark = true;
            if ("JDBC_SOURCE".equals(kind) && node.path("config").has("deleteFlagColumn")) deleteFlag = true;
            if ("JDBC_SOURCE".equals(kind) && "QUERY".equals(node.path("config").path("sourceMode").asText())) {
                querySource = true;
            }
            if ("JDBC_SINK".equals(kind) && node.path("config").has("writeMode")) {
                writeMode = node.path("config").path("writeMode").asText();
            }
        }
        if (querySource) {
            if (!"INSERT".equals(writeMode) || deleteFlag || jdbcWatermark) throw invalid();
            if (hasStateful) return EtlJdbcCompiler.QUERY_JDBC_STATEFUL_CHAIN_CAPABILITY_VERSION;
            if (hasAdvancedTransforms(graph)) return EtlJdbcCompiler.QUERY_JDBC_ADVANCED_CHAIN_CAPABILITY_VERSION;
            if (hasString || hasNumber) return EtlJdbcCompiler.QUERY_JDBC_EXTENDED_CHAIN_CAPABILITY_VERSION;
            return EtlJdbcCompiler.QUERY_JDBC_CHAIN_CAPABILITY_VERSION;
        }
        // EXP-13B: the upsert capability is the only one that admits a non-INSERT target write.
        if (!"INSERT".equals(writeMode) || deleteFlag) {
            if (!"JDBC_SOURCE".equals(sourceKind) || hasStateful || hasAdvancedTransforms(graph)
                    || hasValueTransforms(graph)) throw EtlGraphContract.invalid("ETL_WRITE_MODE_UNAVAILABLE");
            return EtlJdbcCompiler.UPSERT_JDBC_CHAIN_CAPABILITY_VERSION;
        }
        if (jdbcWatermark) {
            if ("JDBC_SOURCE".equals(sourceKind)) return EtlJdbcCompiler.WATERMARK_JDBC_CHAIN_CAPABILITY_VERSION;
            throw invalid();
        }
        if (hasStateful) {
            if ("FILE_SOURCE".equals(sourceKind)) return EtlJdbcCompiler.STATEFUL_CHAIN_CAPABILITY_VERSION;
            if ("HTTP_SOURCE".equals(sourceKind)) return EtlHttpRetryContract.capability(
                    EtlJdbcCompiler.HTTP_STATEFUL_CHAIN_CAPABILITY_VERSION, graph);
            if ("JDBC_SOURCE".equals(sourceKind)) return EtlJdbcCompiler.JDBC_STATEFUL_CHAIN_CAPABILITY_VERSION;
            throw invalid();
        }
        if (hasAdvancedTransforms(graph)) {
            if ("FILE_SOURCE".equals(sourceKind)) return EtlJdbcCompiler.ADVANCED_CHAIN_CAPABILITY_VERSION;
            if ("HTTP_SOURCE".equals(sourceKind)) return EtlHttpRetryContract.capability(
                    EtlJdbcCompiler.HTTP_ADVANCED_CHAIN_CAPABILITY_VERSION, graph);
            if ("JDBC_SOURCE".equals(sourceKind)) return EtlJdbcCompiler.JDBC_ADVANCED_CHAIN_CAPABILITY_VERSION;
            throw invalid();
        }
        if ("FILE_SOURCE".equals(sourceKind)) {
            if (hasNumber) return EtlJdbcCompiler.NUMBER_CHAIN_CAPABILITY_VERSION;
            return hasString ? EtlJdbcCompiler.STRING_CHAIN_CAPABILITY_VERSION : EtlJdbcCompiler.CHAIN_CAPABILITY_VERSION;
        }
        if ("HTTP_SOURCE".equals(sourceKind)) return EtlHttpRetryContract.capability(hasString || hasNumber
                ? EtlJdbcCompiler.HTTP_EXTENDED_CHAIN_CAPABILITY_VERSION : EtlJdbcCompiler.HTTP_CHAIN_CAPABILITY_VERSION, graph);
        if ("JDBC_SOURCE".equals(sourceKind)) return hasString || hasNumber
                ? EtlJdbcCompiler.JDBC_EXTENDED_CHAIN_CAPABILITY_VERSION : EtlJdbcCompiler.JDBC_CHAIN_CAPABILITY_VERSION;
        throw invalid();
    }

    static boolean hasValueTransforms(JsonNode graph) {
        for (JsonNode node : graph.path("nodes")) {
            if ("STRING".equals(node.path("kind").asText()) || "NUMBER".equals(node.path("kind").asText())) return true;
        }
        return false;
    }

    static boolean hasAdvancedTransforms(JsonNode graph) {
        for (JsonNode node : graph.path("nodes")) {
            if (Arrays.asList("TEXT", "DATE", "ASSERT").contains(node.path("kind").asText())) return true;
        }
        return false;
    }

    static void validateSnapshot(JsonNode snapshot) {
        EtlGraphContract.fields(snapshot, "protocolVersion", "capabilityVersion", "definition", "plan",
                "connections", "targetKeys");
        if (snapshot.size() != 6 || EtlGraphContract.integer(snapshot, "protocolVersion", 2, 2) != 2) throw invalid();
        ObjectNode graph = EtlChainContract.validate(snapshot.get("definition"));
        JsonNode plan = snapshot.get("plan");
        EtlGraphContract.fields(plan, "source", "sink", "steps", "outputFields", "mappings", "budgets");
        JsonNode source = plan.get("source");
        JsonNode sink = plan.get("sink");
        if (plan.size() != 6 || source == null || !source.isObject() || sink == null || !sink.isObject()) throw invalid();
        JsonNode sourceNode = null;
        JsonNode sinkNode = null;
        for (JsonNode node : graph.get("nodes")) {
            String kind = node.get("kind").textValue();
            if ("FILE_SOURCE".equals(kind) || "HTTP_SOURCE".equals(kind) || "JDBC_SOURCE".equals(kind)) sourceNode = node;
            if ("JDBC_SINK".equals(kind)) sinkNode = node;
        }
        if (sourceNode == null || sinkNode == null || !sourceNode.get("id").equals(source.get("nodeId"))
                || !sinkNode.get("id").equals(sink.get("nodeId"))
                || !same(sinkNode.get("config"), plan.get("budgets"))) throw invalid();
        String kind = sourceNode.get("kind").textValue();
        String declaredCapability = EtlGraphContract.text(snapshot, "capabilityVersion", 64, false);
        // EXP-13B: a frozen snapshot that claims an older capability may not smuggle a new write mode.
        assertWriteModeCapability(sourceNode, sinkNode, declaredCapability);
        String expectedCapability = capability(graph);
        if (!expectedCapability.equals(declaredCapability)) throw invalid();
        Map<Long, String> expectedReferences = new LinkedHashMap<>();
        boolean querySource = EtlJdbcCompiler.queryChainCapability(declaredCapability);
        if (querySource && !"JDBC_SOURCE".equals(kind)) throw invalid();
        if (querySource) {
            validateQuerySource(source, sourceNode, sinkNode, graph, plan.get("budgets"), expectedReferences);
        } else if ("FILE_SOURCE".equals(kind)) {
            EtlGraphContract.fields(source, "nodeId", "assetId", "sizeBytes", "sha256", "storageIdentity", "format", "fields");
            if (source.size() != 7) throw invalid();
            for (String key : Arrays.asList("assetId", "format", "fields")) {
                if (!sourceNode.get("config").get(key).equals(source.get(key))) throw invalid();
            }
            EtlGraphContract.integer(source, "sizeBytes", 1, 67108864);
            if (!EtlGraphContract.text(source, "sha256", 64, false).matches("[0-9a-f]{64}")
                    || !EtlGraphContract.text(source, "storageIdentity", 64, false).matches("[0-9a-f]{64}")) throw invalid();
        } else if ("HTTP_SOURCE".equals(kind)) {
            EtlHttpSourceContract.validate(sourceNode, source, expectedCapability);
        } else {
            java.util.List<String> allowed = new java.util.ArrayList<>(Arrays.asList(
                    "nodeId", "connectionId", "configurationHash", "dialect", "catalog", "schema", "table",
                    "tableIdentity", "serverIdentity", "driverName", "driverVersion", "serverMajorVersion",
                    "columns", "primaryKeys", "whereCondition"));
            int expectedSize = 15;
            if (source.has("watermarkMode") || source.has("watermarkColumns")) {
                allowed.add("watermarkColumns");
                allowed.add("watermarkMode");
                expectedSize += 2;
            }
            if (source.has("deleteFlagColumn")) {
                allowed.add("deleteFlagColumn");
                expectedSize += 1;
            }
            EtlGraphContract.fields(source, allowed.toArray(new String[0]));
            if (source.size() != expectedSize || !source.has("whereCondition")) throw invalid();
            if (source.has("watermarkMode") || source.has("watermarkColumns")) {
                if (!"APPEND_ONLY".equals(EtlGraphContract.text(source, "watermarkMode", 16, false))
                        || !same(source.get("watermarkColumns"), sourceNode.get("config").get("watermarkColumns"))) {
                    throw invalid();
                }
            }
            if (source.has("deleteFlagColumn")
                    && (!sourceNode.get("config").has("deleteFlagColumn")
                    || !source.get("deleteFlagColumn").equals(sourceNode.get("config").get("deleteFlagColumn")))) {
                throw invalid();
            }
            bindTable(source, sourceNode, expectedReferences);
            String predicate = sourceNode.get("config").has("whereCondition")
                    ? sourceNode.get("config").get("whereCondition").textValue().trim() : "";
            if (!predicate.equals(EtlGraphContract.text(source, "whereCondition", 1024, true))
                    || source.get("tableIdentity").equals(sink.get("tableIdentity"))) throw invalid();
        }
        ObjectNode derived = compile(graph, source);
        ArrayNode mappings = identityMappings(derived.get("outputFields"));
        if (!same(derived.get("steps"), plan.get("steps")) || !same(derived.get("outputFields"), plan.get("outputFields"))
                || !same(mappings, plan.get("mappings"))) throw invalid();
        if ("JDBC_SOURCE".equals(kind)) {
            String deleteFlag;
            try {
                deleteFlag = EtlJdbcCompiler.applyWriteMode((ObjectNode) source, (ObjectNode) sink, mappings,
                        sinkNode.get("config"), sourceNode.get("config"), derived.get("steps"));
                if (deleteFlag != null) {
                    ObjectNode output = JsonNodeFactory.instance.objectNode();
                    output.set("fields", derived.get("outputFields"));
                    EtlJdbcCompiler.validateRecordMappings(output, (ObjectNode) sink, mappings);
                }
            } catch (EtlJdbcCompiler.CompilationException rejected) {
                throw EtlGraphContract.invalid(rejected.getCode());
            }
            if (deleteFlag == null ? source.has("deleteFlagColumn")
                    : !deleteFlag.equals(source.path("deleteFlagColumn").asText())) throw invalid();
        }
        bindTable(sink, sinkNode, expectedReferences);
        JsonNode refs = snapshot.get("connections");
        JsonNode targets = snapshot.get("targetKeys");
        if (refs == null || !refs.isArray() || refs.size() != expectedReferences.size()
                || targets == null || !targets.isArray() || targets.size() != 1) throw invalid();
        Set<Long> ids = new HashSet<>();
        for (JsonNode ref : refs) {
            EtlGraphContract.fields(ref, "id", "configurationHash", "credentialRef");
            long id = EtlGraphContract.integer(ref, "id", 1, Long.MAX_VALUE);
            if (ref.size() != 3 || !ids.add(id) || !expectedReferences.containsKey(id)
                    || !("datasource:" + id).equals(EtlGraphContract.text(ref, "credentialRef", 64, false))
                    || !expectedReferences.get(id).equals(EtlGraphContract.text(ref, "configurationHash", 64, false))) throw invalid();
        }
        String identity = EtlGraphContract.text(sink, "tableIdentity", 64, false);
        if (!identity.matches("[0-9a-f]{64}") || !targets.get(0).isTextual()
                || !identity.equals(targets.get(0).textValue())) throw invalid();
    }

    /** A frozen snapshot may select a new write mode only when it declares the upsert capability. */
    static void assertWriteModeCapability(JsonNode sourceNode, JsonNode sinkNode, String declaredCapability) {
        boolean nonInsert = sinkNode.get("config").has("writeMode")
                && !"INSERT".equals(sinkNode.get("config").path("writeMode").asText());
        if ((nonInsert || sourceNode.get("config").has("deleteFlagColumn"))
                && !EtlJdbcCompiler.UPSERT_JDBC_CHAIN_CAPABILITY_VERSION.equals(
                        EtlQualityContract.baseCapability(declaredCapability))) {
            throw EtlGraphContract.invalid("ETL_WRITE_MODE_UNAVAILABLE");
        }
    }

    private static void validateQuerySource(JsonNode source, JsonNode sourceNode, JsonNode sinkNode,
                                            JsonNode graph, JsonNode sinkBudget, Map<Long, String> references) {
        EtlGraphContract.fields(source, "nodeId", "connectionId", "configurationHash", "dialect", "catalog", "schema",
                "sourceMode", "querySql", "queryHash", "parameterSchema", "parameterOrder", "parameterSchemaHash",
                "outputSchemaHash", "serverIdentity", "driverName", "driverVersion", "serverMajorVersion", "columns",
                "queryBudget");
        if (source.size() != 19 || !"QUERY".equals(EtlGraphContract.text(source, "sourceMode", 16, false))
                || !sourceNode.path("id").equals(source.get("nodeId"))
                || !"QUERY".equals(EtlGraphContract.text(sourceNode.get("config"), "sourceMode", 16, false))) throw invalid();
        long connectionId = EtlGraphContract.integer(source, "connectionId", 1, Long.MAX_VALUE);
        String configurationHash = EtlGraphContract.text(source, "configurationHash", 64, false);
        String dialect = EtlGraphContract.text(source, "dialect", 16, false);
        if (!configurationHash.matches("[0-9a-f]{64}")
                || !("MYSQL".equals(dialect) || "POSTGRESQL".equals(dialect))
                || !EtlGraphContract.text(source, "serverIdentity", 64, false).matches("[0-9a-f]{64}")
                || EtlGraphContract.text(source, "driverName", 256, false).trim().isEmpty()
                || EtlGraphContract.text(source, "driverVersion", 256, false).trim().isEmpty()) throw invalid();
        int expectedMajor = "MYSQL".equals(dialect) ? 8 : 16;
        if (EtlGraphContract.integer(source, "serverMajorVersion", expectedMajor, expectedMajor) != expectedMajor) throw invalid();
        String catalog = EtlGraphContract.text(source, "catalog", 256, false);
        String schema = EtlGraphContract.text(source, "schema", 256, true);
        if (catalog.trim().isEmpty() || ("MYSQL".equals(dialect) ? !schema.isEmpty() : schema.trim().isEmpty())) throw invalid();
        JsonNode config = sourceNode.get("config");
        if (!EtlGraphContract.text(config, "querySql", 16384, false).trim()
                .equals(EtlGraphContract.text(source, "querySql", 16384, false))) throw invalid();
        QuerySqlContract.Validated query;
        try { query = QuerySqlContract.validate(source.path("querySql").asText()); }
        catch (RuntimeException rejected) { throw invalid(); }
        if (!EtlJdbcCompiler.hash(query.normalizedSql).equals(EtlGraphContract.text(source, "queryHash", 64, false))
                || !query.parameterOrder.equals(textArray(source.get("parameterOrder"), 4096))) throw invalid();

        ArrayNode expectedParameters = JsonNodeFactory.instance.arrayNode();
        JsonNode definitionParameters = graph.get("parameters");
        if (definitionParameters != null) {
            if (!definitionParameters.isArray() || definitionParameters.size() > 64) throw invalid();
            for (JsonNode parameter : definitionParameters) expectedParameters.add(parameter.deepCopy());
        }
        JsonNode frozenParameters = source.get("parameterSchema");
        if (frozenParameters == null || !frozenParameters.isArray() || frozenParameters.size() > 64
                || !same(expectedParameters, frozenParameters)) throw invalid();
        Set<String> parameterNames = new HashSet<>();
        for (JsonNode parameter : frozenParameters) {
            String name = EtlGraphContract.identifier(parameter, "name", false);
            if (!parameterNames.add(name)) throw invalid();
        }
        if (!parameterNames.equals(query.parameterNames)
                || !EtlJdbcCompiler.hash(EtlGraphContract.canonical(expectedParameters).toString())
                .equals(EtlGraphContract.text(source, "parameterSchemaHash", 64, false))) throw invalid();
        ArrayNode expectedColumns = array(source, "columns");
        if (expectedColumns.size() < 1 || expectedColumns.size() > 256) throw invalid();
        validateQueryColumns(expectedColumns);
        if (!EtlJdbcCompiler.hash(EtlGraphContract.canonical(expectedColumns).toString())
                .equals(EtlGraphContract.text(source, "outputSchemaHash", 64, false))) throw invalid();
        ObjectNode expectedBudget = EtlJdbcCompiler.queryBudget(sinkNode.get("config"));
        if (!same(expectedBudget, source.get("queryBudget")) || !same(sinkNode.get("config"), sinkBudget)) throw invalid();
        bindQuery(source, sourceNode, references);
    }

    private static void validateQueryColumns(ArrayNode columns) {
        Set<String> names = new HashSet<>();
        for (JsonNode column : columns) {
            EtlGraphContract.fields(column, "name", "sqlType", "typeName", "precision", "scale", "nullable",
                    "autoIncrement", "generated", "defaultPresent", "unsigned", "type");
            String name = EtlGraphContract.identifier(column, "name", false);
            String type = EtlGraphContract.text(column, "type", 32, false);
            if (!names.add(name.toLowerCase(java.util.Locale.ROOT))
                    || !Arrays.asList("INT64", "DECIMAL", "STRING", "BINARY", "BOOLEAN", "DATE", "TIME",
                    "LOCAL_DATETIME", "INSTANT").contains(type)
                    || EtlGraphContract.integer(column, "sqlType", Integer.MIN_VALUE, Integer.MAX_VALUE) == 0
                    || EtlGraphContract.integer(column, "precision", 0, Integer.MAX_VALUE) < 0
                    || EtlGraphContract.integer(column, "scale", 0, Integer.MAX_VALUE) < 0
                    || EtlGraphContract.text(column, "typeName", 256, false).trim().isEmpty()
                    || column.get("unsigned") == null || !column.get("unsigned").isBoolean()
                    || column.get("unsigned").booleanValue()) throw invalid();
            if ("DECIMAL".equals(type)) {
                EtlGraphContract.integer(column, "precision", 1, 1000);
                EtlGraphContract.integer(column, "scale", 0, 1000);
            } else if ("STRING".equals(type) || "BINARY".equals(type)) {
                EtlGraphContract.integer(column, "precision", 1, Integer.MAX_VALUE);
            }
            for (String flag : Arrays.asList("nullable", "autoIncrement", "generated", "defaultPresent")) {
                if (column.get(flag) == null || !column.get(flag).isBoolean()) throw invalid();
            }
            for (String unsupported : Arrays.asList("autoIncrement", "generated", "defaultPresent")) {
                if (column.get(unsupported).booleanValue()) throw invalid();
            }
        }
    }

    private static List<String> textArray(JsonNode node, int maximum) {
        if (node == null || !node.isArray() || node.size() > maximum) throw invalid();
        List<String> values = new ArrayList<>();
        for (JsonNode item : node) {
            if (!item.isTextual() || item.textValue().trim().isEmpty()) throw invalid();
            values.add(item.textValue());
        }
        return values;
    }

    private static void bindQuery(JsonNode query, JsonNode node, Map<Long, String> references) {
        JsonNode config = node.get("config");
        long id = EtlGraphContract.integer(query, "connectionId", 1, Long.MAX_VALUE);
        if (config.has("dataSourceRef")) {
            EtlGraphContract.identifier(config, "dataSourceRef", false);
        } else if (id != EtlGraphContract.integer(config, "dataSourceId", 1, Long.MAX_VALUE)) {
            throw invalid();
        }
        String hash = EtlGraphContract.text(query, "configurationHash", 64, false);
        String previous = references.put(id, hash);
        if (previous != null && !previous.equals(hash)) throw invalid();
    }

    static void bindTable(JsonNode table, JsonNode node, Map<Long, String> references) {
        JsonNode config = node.get("config");
        long id = EtlGraphContract.integer(table, "connectionId", 1, Long.MAX_VALUE);
        // A logical reference has no local id in the frozen definition; the plan's connectionId
        // came from the deployment resolver and is covered by the snapshot hash.
        if (config.has("dataSourceRef")) {
            EtlGraphContract.identifier(config, "dataSourceRef", false);
        } else if (id != EtlGraphContract.integer(config, "dataSourceId", 1, Long.MAX_VALUE)) {
            throw invalid();
        }
        if (!config.get("table").equals(table.get("table"))) throw invalid();
        String schema = EtlGraphContract.identifier(config, "schema", true);
        if (!schema.isEmpty()) {
            String namespace = "MYSQL".equals(table.path("dialect").asText()) ? "catalog" : "schema";
            if (!schema.equals(EtlGraphContract.identifier(table, namespace, true))) throw invalid();
        }
        String hash = EtlGraphContract.text(table, "configurationHash", 64, false);
        if (!hash.matches("[0-9a-f]{64}")) throw invalid();
        String previous = references.put(id, hash);
        if (previous != null && !previous.equals(hash)) throw invalid();
    }

    static boolean same(JsonNode expected, JsonNode actual) {
        return expected != null && actual != null && expected.equals((left, right) -> {
            if (left.isIntegralNumber() && right.isIntegralNumber()) {
                return left.bigIntegerValue().compareTo(right.bigIntegerValue());
            }
            return left.equals(right) ? 0 : 1;
        }, actual);
    }

    private static ArrayNode map(ArrayNode fields, JsonNode config) {
        EtlGraphContract.fields(config, "mappings");
        Map<String, JsonNode> input = fieldsByName(fields);
        Set<String> names = new HashSet<>();
        ArrayNode output = JsonNodeFactory.instance.arrayNode();
        for (JsonNode mapping : array(config, "mappings")) {
            EtlGraphContract.fields(mapping, "source", "target");
            String source = EtlGraphContract.identifier(mapping, "source", false);
            String target = EtlGraphContract.identifier(mapping, "target", false);
            JsonNode field = input.get(source);
            if (field == null || !names.add(target)) throw invalid();
            ObjectNode renamed = field.deepCopy();
            renamed.put("name", target);
            output.add(renamed);
        }
        return output;
    }

    /** SORT and DEDUP only read keys: they never add, remove, retype or reorder a column. */
    private static void orderKeys(JsonNode config, ArrayNode fields, String kind) {
        Map<String, JsonNode> input = fieldsByName(fields);
        for (JsonNode key : config.get("keys")) {
            String name = "SORT".equals(kind) ? EtlGraphContract.identifier(key, "field", false) : key.textValue();
            JsonNode field = input.get(name);
            if (field == null) throw invalid();
            // Buffered keys must be stably comparable, so opaque bytes are not orderable here.
            if ("BINARY".equals(field.get("type").textValue())) throw invalid();
        }
    }

    /**
     * Output order is groupBy (reusing the input declaration) then aggregates in declared order.
     * DECIMAL sums widen to precision 38 while keeping the source scale exactly.
     */
    private static ArrayNode groupBy(ArrayNode fields, JsonNode config) {
        Map<String, JsonNode> input = fieldsByName(fields);
        ArrayNode output = JsonNodeFactory.instance.arrayNode();
        Set<String> names = new HashSet<>();
        for (JsonNode group : config.get("groupBy")) {
            String name = group.textValue();
            JsonNode field = input.get(name);
            if (field == null || !names.add(name)) throw invalid();
            output.add(field.deepCopy());
        }
        for (JsonNode aggregate : config.get("aggregates")) {
            String name = EtlGraphContract.identifier(aggregate, "name", false);
            if (!names.add(name)) throw invalid();
            String function = aggregate.get("function").textValue();
            ObjectNode field = JsonNodeFactory.instance.objectNode();
            if ("COUNT".equals(function)) {
                // COUNT(*) and COUNT(field) both count rows/non-null values, never NULL themselves.
                if (aggregate.has("field")) require(input, aggregate, null);
                field.put("name", name).put("type", "INT64").put("nullable", false);
            } else if ("SUM".equals(function)) {
                JsonNode source = require(input, aggregate, "BINARY");
                String type = source.get("type").textValue();
                if ("INT64".equals(type)) {
                    field.put("name", name).put("type", "INT64");
                } else if ("DECIMAL".equals(type)) {
                    field.put("name", name).put("type", "DECIMAL")
                            .put("precision", 38).put("scale", source.get("scale").intValue());
                } else throw invalid();
                field.put("nullable", true);
            } else {
                // MIN/MAX keep the source type and constraints; only the name and nullability change.
                JsonNode source = require(input, aggregate, "BINARY");
                field = source.deepCopy();
                field.put("name", name).put("nullable", true);
            }
            output.add(field);
        }
        return output;
    }

    private static JsonNode require(Map<String, JsonNode> input, JsonNode aggregate, String forbidden) {
        JsonNode field = input.get(EtlGraphContract.identifier(aggregate, "field", false));
        if (field == null) throw invalid();
        if (forbidden != null && forbidden.equals(field.get("type").textValue())) throw invalid();
        return field;
    }

    private static ArrayNode cast(ArrayNode fields, JsonNode config) {
        EtlGraphContract.fields(config, "fields");
        ArrayNode declarations = EtlFileSchema.validateFields(config.get("fields"));
        Map<String, JsonNode> replacements = fieldsByName(declarations);
        Map<String, JsonNode> input = fieldsByName(fields);
        for (Map.Entry<String, JsonNode> entry : replacements.entrySet()) {
            JsonNode before = input.get(entry.getKey());
            JsonNode after = entry.getValue();
            if (before == null || before.get("nullable").booleanValue() != after.get("nullable").booleanValue()) {
                throw invalid();
            }
            String from = before.get("type").textValue();
            String to = after.get("type").textValue();
            if (!from.equals(to) && !"STRING".equals(from) && !"STRING".equals(to)
                    && !("INT64".equals(from) && "DECIMAL".equals(to))
                    && !("DECIMAL".equals(from) && "INT64".equals(to))) {
                throw EtlGraphContract.invalid("ETL_CHAIN_CAST_UNSUPPORTED");
            }
        }
        ArrayNode output = JsonNodeFactory.instance.arrayNode();
        for (JsonNode field : fields) {
            JsonNode replacement = replacements.get(field.get("name").textValue());
            output.add((replacement == null ? field : replacement).deepCopy());
        }
        return output;
    }

    private static ArrayNode nullPolicy(ArrayNode fields, JsonNode config, int maxValueBytes) {
        EtlGraphContract.fields(config, "fields");
        Map<String, JsonNode> input = fieldsByName(fields);
        Set<String> selected = new HashSet<>();
        for (JsonNode policy : array(config, "fields")) {
            EtlGraphContract.fields(policy, "name", "action", "value");
            String name = EtlGraphContract.identifier(policy, "name", false);
            JsonNode field = input.get(name);
            if (field == null || !selected.add(name)) throw invalid();
            String action = EtlGraphContract.text(policy, "action", 16, false);
            if ("FAIL".equals(action)) {
                if (policy.has("value")) throw invalid();
            } else if ("DEFAULT".equals(action)) {
                literal(field, policy.get("value"), maxValueBytes);
            } else {
                throw invalid();
            }
        }
        ArrayNode output = fields.deepCopy();
        for (JsonNode field : output) {
            if (selected.contains(field.get("name").textValue())) ((ObjectNode) field).put("nullable", false);
        }
        return output;
    }

    private static void predicate(JsonNode node, Map<String, JsonNode> fields, int maxValueBytes,
                                  int depth, int[] count) {
        if (depth > 8 || ++count[0] > 128) throw EtlGraphContract.invalid("ETL_CHAIN_FILTER_INVALID");
        String op = EtlGraphContract.text(node, "op", 16, false);
        if ("AND".equals(op) || "OR".equals(op)) {
            EtlGraphContract.fields(node, "op", "args");
            JsonNode args = node.get("args");
            if (args == null || !args.isArray() || args.size() < 2 || args.size() > 16) throw invalid();
            for (JsonNode arg : args) predicate(arg, fields, maxValueBytes, depth + 1, count);
            return;
        }
        if ("NOT".equals(op)) {
            EtlGraphContract.fields(node, "op", "arg");
            predicate(node.get("arg"), fields, maxValueBytes, depth + 1, count);
            return;
        }
        boolean nullCheck = "IS_NULL".equals(op) || "IS_NOT_NULL".equals(op);
        if (nullCheck) EtlGraphContract.fields(node, "op", "field");
        else EtlGraphContract.fields(node, "op", "field", "value");
        JsonNode field = fields.get(EtlGraphContract.identifier(node, "field", false));
        if (field == null) throw invalid();
        if (nullCheck) return;
        if (!Arrays.asList("EQ", "NE", "LT", "LE", "GT", "GE").contains(op)) throw invalid();
        String type = field.get("type").textValue();
        if (("BOOLEAN".equals(type) || "BINARY".equals(type)) && !"EQ".equals(op) && !"NE".equals(op)) {
            throw EtlGraphContract.invalid("ETL_CHAIN_FILTER_INVALID");
        }
        literal(field, node.get("value"), maxValueBytes);
    }

    private static void literal(JsonNode field, JsonNode value, int maxValueBytes) {
        try {
            if (value == null || value.isNull() || value.isContainerNode()) throw invalid();
            String type = field.get("type").textValue();
            if (value.isTextual()) {
                String text = value.textValue();
                if (text.length() > 4096) throw invalid();
                unicode(text);
                if (text.getBytes(StandardCharsets.UTF_8).length > maxValueBytes) throw invalid();
            }
            switch (type) {
                case "INT64":
                    if (!value.isIntegralNumber() || !value.canConvertToLong()) throw invalid();
                    break;
                case "DECIMAL":
                    if (!value.isNumber() || value.asText().length() > 4096) throw invalid();
                    BigDecimal decimal = value.decimalValue();
                    long integerDigits = decimal.signum() == 0 ? 0
                            : Math.max(0L, (long) decimal.precision() - decimal.scale());
                    if (decimal.scale() > field.get("scale").intValue()
                            || integerDigits > field.get("precision").intValue() - field.get("scale").intValue()
                            || decimal.toString().getBytes(StandardCharsets.UTF_8).length > maxValueBytes) throw invalid();
                    break;
                case "BOOLEAN":
                    if (!value.isBoolean()) throw invalid();
                    break;
                case "STRING":
                    String text = string(value);
                    if (text.codePointCount(0, text.length()) > field.get("maxLength").intValue()) throw invalid();
                    break;
                case "BINARY":
                    String encoded = string(value);
                    byte[] bytes = Base64.getDecoder().decode(encoded);
                    if (!Base64.getEncoder().encodeToString(bytes).equals(encoded)
                            || bytes.length > field.get("maxLength").intValue() || bytes.length > maxValueBytes) throw invalid();
                    break;
                case "DATE":
                    LocalDate.parse(temporal(value), DateTimeFormatter.ISO_LOCAL_DATE);
                    break;
                case "TIME":
                    fractional(field, LocalTime.parse(temporal(value), DateTimeFormatter.ISO_LOCAL_TIME).getNano());
                    break;
                case "LOCAL_DATETIME":
                    fractional(field, LocalDateTime.parse(temporal(value), DateTimeFormatter.ISO_LOCAL_DATE_TIME).getNano());
                    break;
                case "INSTANT":
                    String instantText = temporal(value);
                    TemporalAccessor parsed = DateTimeFormatter.ISO_INSTANT.parse(instantText);
                    int separator = instantText.indexOf('T');
                    if (separator < 0 || instantText.startsWith("24:", separator + 1)
                            || Boolean.TRUE.equals(parsed.query(DateTimeFormatter.parsedLeapSecond()))) throw invalid();
                    fractional(field, Instant.from(parsed).getNano());
                    break;
                default:
                    throw invalid();
            }
        } catch (RuntimeException ignored) {
            throw EtlGraphContract.invalid("ETL_CHAIN_LITERAL_INVALID");
        }
    }

    private static String string(JsonNode value) {
        if (!value.isTextual()) throw invalid();
        return value.textValue();
    }

    private static String temporal(JsonNode value) {
        String text = string(value);
        if (text.isEmpty() || text.length() > 64) throw invalid();
        return text;
    }

    private static void unicode(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (++i >= text.length() || !Character.isLowSurrogate(text.charAt(i))) throw invalid();
            } else if (Character.isLowSurrogate(c)) throw invalid();
        }
    }

    private static void fractional(JsonNode field, int nanos) {
        int quantum = 1;
        for (int i = field.get("fractionalSecondPrecision").intValue(); i < 9; i++) quantum *= 10;
        if (nanos % quantum != 0) throw invalid();
    }

    private static ArrayNode array(JsonNode node, String name) {
        JsonNode value = node.get(name);
        if (value == null || !value.isArray() || value.size() < 1 || value.size() > 256) throw invalid();
        return (ArrayNode) value;
    }

    private static Map<String, JsonNode> fieldsByName(ArrayNode fields) {
        Map<String, JsonNode> result = new LinkedHashMap<>();
        for (JsonNode field : EtlFileSchema.validateFields(fields)) result.put(field.get("name").textValue(), field);
        return result;
    }

    private static EtlGraphContract.ContractException invalid() {
        return EtlGraphContract.invalid("ETL_CHAIN_SCHEMA_INVALID");
    }
}

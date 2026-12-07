package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.Map;

/** Fixed output capabilities. Source bindings are frozen and no client pathname is accepted. */
final class EtlFileOutputContract {
    static final String CAPABILITY = "file-output-v1";
    static final String JSON_CAPABILITY = "file-output-v2";
    static final String HTTP_CAPABILITY = "http-file-output-v1";
    static final String HTTP_JSON_CAPABILITY = "http-file-output-v2";
    static final String JDBC_CAPABILITY = "jdbc-file-output-v1";
    static final String JDBC_JSON_CAPABILITY = "jdbc-file-output-v2";
    static final long MAX_BYTES = 67108864L;
    private EtlFileOutputContract() { }

    static boolean supports(String capability) {
        return EtlArtifactFormat.supports(capability, "FILE_SOURCE")
                || httpSource(capability) || jdbcSource(capability);
    }

    static boolean httpSource(String capability) {
        return EtlArtifactFormat.supports(capability, "HTTP_SOURCE");
    }

    static boolean jdbcSource(String capability) {
        return EtlArtifactFormat.supports(capability, "JDBC_SOURCE");
    }

    static EtlArtifactFormat format(JsonNode snapshot) {
        validateSnapshot(snapshot);
        return EtlArtifactFormat.fromCapability(snapshot.get("capabilityVersion").textValue());
    }

    static void config(JsonNode config) {
        EtlGraphContract.fields(config, "format", "maxRows", "timeoutSeconds", "maxValueBytes", "maxBytes");
        EtlArtifactFormat.fromName(EtlGraphContract.text(config, "format", 16, false));
        optional(config, "maxRows", 1, 100000);
        optional(config, "timeoutSeconds", 1, 600);
        optional(config, "maxValueBytes", 1024, 1048576);
        optional(config, "maxBytes", 8388608, MAX_BYTES);
    }

    static void defaults(ObjectNode config) {
        if (!config.has("maxRows")) config.put("maxRows", 10000);
        if (!config.has("timeoutSeconds")) config.put("timeoutSeconds", 300);
        if (!config.has("maxValueBytes")) config.put("maxValueBytes", 65536);
        if (!config.has("maxBytes")) config.put("maxBytes", MAX_BYTES);
    }

    static boolean applies(JsonNode definition) {
        for (JsonNode node : definition.path("nodes")) {
            if ("FILE_SINK".equals(node.path("kind").asText())) return true;
        }
        return false;
    }

    static void validateSnapshot(JsonNode snapshot) {
        EtlGraphContract.fields(snapshot, "protocolVersion", "capabilityVersion", "definition", "plan", "connections", "targetKeys");
        if (snapshot.size() != 6 || EtlGraphContract.integer(snapshot, "protocolVersion", 2, 2) != 2) throw invalid();
        String capability = EtlGraphContract.text(snapshot, "capabilityVersion", 64, false);
        if (!supports(capability)) throw invalid();
        boolean http = httpSource(capability);
        boolean jdbc = jdbcSource(capability);
        String sourceKind = http ? "HTTP_SOURCE" : jdbc ? "JDBC_SOURCE" : "FILE_SOURCE";
        EtlArtifactFormat format = EtlArtifactFormat.fromCapability(capability);
        ObjectNode graph = EtlChainContract.validate(snapshot.get("definition"));
        if (!capability.equals(format.capability(sourceKind, graph))) throw invalid();
        JsonNode sourceNode = null, sinkNode = null;
        for (JsonNode node : graph.get("nodes")) {
            if (sourceKind.equals(node.path("kind").asText())) sourceNode = node;
            if ("FILE_SINK".equals(node.path("kind").asText())) sinkNode = node;
        }
        if (sourceNode == null || sinkNode == null || !sourceNode.get("id").equals(snapshot.at("/plan/source/nodeId"))) throw invalid();
        JsonNode plan = snapshot.path("plan");
        EtlGraphContract.fields(plan, "source", "sink", "steps", "outputFields", "mappings", "budgets");
        if (plan.size() != 6) throw invalid();
        JsonNode source = plan.path("source"), sink = plan.path("sink");
        EtlGraphContract.fields(sink, "nodeId", "format", "storageIdentity");
        if (sink.size() != 3 || !sourceNode.get("id").equals(source.get("nodeId"))
                || !sinkNode.get("id").equals(sink.get("nodeId"))
                || !format.name().equals(sink.path("format").asText())
                || !format.name().equals(sinkNode.path("config").path("format").asText())) throw invalid();
        if (http) {
            EtlHttpSourceContract.validate(sourceNode, source, capability);
        } else if (jdbc) {
            EtlGraphContract.fields(source, "nodeId", "connectionId", "configurationHash", "dialect", "catalog", "schema", "table",
                    "tableIdentity", "serverIdentity", "driverName", "driverVersion", "serverMajorVersion", "columns", "primaryKeys", "whereCondition");
            if (source.size() != 15 || !source.has("whereCondition")) throw invalid();
            Map<Long, String> expectedReferences = new LinkedHashMap<>();
            EtlChainPlanner.bindTable(source, sourceNode, expectedReferences);
            String predicate = sourceNode.get("config").has("whereCondition")
                    ? sourceNode.get("config").get("whereCondition").textValue().trim() : "";
            if (!predicate.equals(EtlGraphContract.text(source, "whereCondition", 1024, true))) throw invalid();
            String dialect = EtlGraphContract.text(source, "dialect", 16, false);
            if (!("MYSQL".equals(dialect) || "POSTGRESQL".equals(dialect))
                    || !EtlGraphContract.text(source, "tableIdentity", 64, false).matches("[0-9a-f]{64}")
                    || !EtlGraphContract.text(source, "serverIdentity", 64, false).matches("[0-9a-f]{64}")) throw invalid();
            EtlChainPlanner.jdbcFields(source);
            validateConnections(snapshot.get("connections"), expectedReferences);
        } else {
            EtlGraphContract.fields(source, "nodeId", "assetId", "sizeBytes", "sha256", "storageIdentity", "format", "fields");
            if (source.size() != 7) throw invalid();
            for (String field : new String[]{"assetId", "format", "fields"}) {
                if (!EtlChainPlanner.same(sourceNode.get("config").get(field), source.get(field))) throw invalid();
            }
            EtlGraphContract.integer(source, "sizeBytes", 1, MAX_BYTES);
            for (String field : new String[]{"sha256", "storageIdentity"}) lowerHash(source, field);
        }
        String storage = lowerHash(sink, "storageIdentity");
        if (!http && !jdbc && storage.equals(source.get("storageIdentity").textValue())) throw invalid();
        ObjectNode derived = EtlChainPlanner.compile(graph, source);
        if (!EtlChainPlanner.same(derived.get("steps"), plan.get("steps"))
                || !EtlChainPlanner.same(derived.get("outputFields"), plan.get("outputFields"))
                || !EtlChainPlanner.same(EtlChainPlanner.identityMappings(derived.get("outputFields")), plan.get("mappings"))
                || !EtlChainPlanner.same(sinkNode.get("config"), plan.get("budgets"))
                || !snapshot.path("connections").isArray() || (!jdbc && snapshot.get("connections").size() != 0)
                || !snapshot.path("targetKeys").isArray() || snapshot.get("targetKeys").size() != 1
                || !targetKey(storage).equals(snapshot.get("targetKeys").get(0).asText())) throw invalid();
    }

    static ObjectNode descriptor(JsonNode value) { return descriptor(value, EtlArtifactFormat.CSV); }

    static ObjectNode descriptor(JsonNode value, EtlArtifactFormat expectedFormat) {
        EtlGraphContract.fields(value, "artifactId", "nodeId", "format", "sizeBytes", "sha256", "rowCount");
        if (expectedFormat == null || value.size() != 6
                || !expectedFormat.name().equals(EtlGraphContract.text(value, "format", 16, false))) throw invalid();
        ObjectNode result = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        result.put("artifactId", lowerHash(value, "artifactId"));
        result.put("nodeId", EtlGraphContract.text(value, "nodeId", 128, false));
        result.put("format", expectedFormat.name());
        result.put("sizeBytes", EtlGraphContract.integer(value, "sizeBytes", expectedFormat.minimumBytes(), MAX_BYTES));
        result.put("sha256", lowerHash(value, "sha256"));
        result.put("rowCount", EtlGraphContract.integer(value, "rowCount", 0, 100000));
        if (expectedFormat == EtlArtifactFormat.NDJSON
                && (result.path("sizeBytes").longValue() == 0) != (result.path("rowCount").longValue() == 0)) throw invalid();
        return result;
    }

    static String targetKey(String storage) { return EtlJdbcCompiler.hash("file-output-root-v1\n" + storage); }

    static String artifactId(String runId, long generation, String hash, String nodeId) {
        return EtlJdbcCompiler.hash("file-artifact-v1\n" + runId + "\n" + generation + "\n" + hash + "\n" + nodeId);
    }

    private static void validateConnections(JsonNode connections, Map<Long, String> expectedReferences) {
        if (connections == null || !connections.isArray() || connections.size() != expectedReferences.size()
                || expectedReferences.size() != 1) throw invalid();
        java.util.Set<Long> ids = new java.util.HashSet<>();
        for (JsonNode reference : connections) {
            EtlGraphContract.fields(reference, "id", "configurationHash", "credentialRef");
            long id = EtlGraphContract.integer(reference, "id", 1, Long.MAX_VALUE);
            if (reference.size() != 3 || !ids.add(id) || !expectedReferences.containsKey(id)
                    || !("datasource:" + id).equals(EtlGraphContract.text(reference, "credentialRef", 64, false))
                    || !expectedReferences.get(id).equals(EtlGraphContract.text(reference, "configurationHash", 64, false))) {
                throw invalid();
            }
        }
    }

    static String lowerHash(JsonNode value, String name) {
        String hash = EtlGraphContract.text(value, name, 64, false);
        if (!hash.matches("[0-9a-f]{64}")) throw invalid();
        return hash;
    }

    private static void optional(JsonNode node, String name, long minimum, long maximum) {
        if (node.has(name)) EtlGraphContract.integer(node, name, minimum, maximum);
    }
    private static EtlGraphContract.ContractException invalid() { return EtlGraphContract.invalid("ETL_FILE_OUTPUT_INVALID"); }
}

package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.mapper.DataSourceMapper;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * EXP-08B: resolves logical {@code dataSourceRef} names inside the current deployment and
 * derives the immutable version binding from a compiled snapshot. It never reads or writes
 * credentials, and never rewrites the frozen definition.
 */
public final class EtlEnvironmentBinding {
    private static final ObjectMapper JSON = new ObjectMapper();

    private EtlEnvironmentBinding() { }

    /** A reference must be usable as a data source name before it can be looked up. */
    public static String requireRef(String ref) {
        if (ref == null || ref.trim().isEmpty() || ref.length() > 128) {
            throw new EtlFlowException("ETL_ENVIRONMENT_BINDING_MISSING", 422);
        }
        for (int i = 0; i < ref.length(); i++) {
            char character = ref.charAt(i);
            if (Character.isISOControl(character) || Character.isSurrogate(character)) {
                throw new EtlFlowException("ETL_ENVIRONMENT_BINDING_MISSING", 422);
            }
        }
        return ref;
    }

    /** Resolves one live data source by exact name in this deployment. */
    public static DataSource resolve(DataSourceMapper dataSources, String ref) {
        String name = requireRef(ref);
        List<DataSource> matches = dataSources.selectActiveByName(name);
        if (matches == null || matches.isEmpty()) {
            throw new EtlFlowException("ETL_ENVIRONMENT_BINDING_MISSING", 422);
        }
        if (matches.size() > 1) {
            throw new EtlFlowException("ETL_ENVIRONMENT_BINDING_AMBIGUOUS", 409);
        }
        DataSource dataSource = matches.get(0);
        if (dataSource.getId() == null) {
            throw new EtlFlowException("ETL_ENVIRONMENT_BINDING_MISSING", 422);
        }
        return dataSource;
    }

    /** Credential-free view used by the designer to resolve a reference before metadata reads. */
    public static ObjectNode resolvedView(String ref, DataSource dataSource) {
        ObjectNode result = JSON.createObjectNode().put("ref", ref);
        result.putObject("dataSource")
                .put("id", dataSource.getId())
                .put("name", dataSource.getName())
                .put("dbType", dataSource.getDbType())
                .put("host", dataSource.getHost())
                .put("port", dataSource.getPort() == null ? 0 : dataSource.getPort())
                .put("dbName", dataSource.getDbName());
        result.put("configurationHash", EtlJdbcCompiler.configurationHash(dataSource));
        return result;
    }

    /**
     * Derives the version binding exclusively from the frozen definition and the compiled plan.
     * The plan is authoritative for connection ids, configuration hashes and target identities.
     */
    public static ObjectNode describe(JsonNode definition, JsonNode snapshot, EtlEnvironment environment) {
        if (definition == null || !definition.isObject() || snapshot == null || !snapshot.isObject()
                || environment == null) {
            throw new IllegalStateException("binding context unavailable");
        }
        ObjectNode binding = JSON.createObjectNode().put("schemaVersion", 1);
        binding.set("environment", environment.describe());
        ArrayNode entries = binding.putArray("entries");
        Map<String, JsonNode> tables = compiledTables(snapshot.path("plan"));
        List<JsonNode> nodes = new ArrayList<>();
        for (JsonNode node : definition.path("nodes")) nodes.add(node);
        nodes.sort(Comparator.comparing(node -> node.path("id").asText()));
        for (JsonNode node : nodes) {
            String kind = node.path("kind").asText();
            if (!"JDBC_SOURCE".equals(kind) && !"JDBC_SINK".equals(kind)) continue;
            String nodeId = node.path("id").asText();
            JsonNode table = tables.get(nodeId);
            if (table == null) throw new IllegalStateException("compiled JDBC table missing for " + nodeId);
            JsonNode config = node.path("config");
            ObjectNode entry = entries.addObject();
            entry.put("nodeId", nodeId);
            entry.put("kind", kind);
            if (config.has("dataSourceRef")) {
                entry.put("mode", "REF");
                entry.put("ref", config.path("dataSourceRef").asText());
            } else {
                entry.put("mode", "ID");
            }
            entry.put("connectionId", table.path("connectionId").asLong());
            entry.put("configurationHash", table.path("configurationHash").asText());
            entry.put("tableIdentity", table.path("tableIdentity").asText());
            entry.put("serverIdentity", table.path("serverIdentity").asText());
        }
        return binding;
    }

    /** Stable hash of the binding object, matching the stored canonical bytes. */
    public static String hash(ObjectNode binding) {
        return EtlJdbcCompiler.hash(EtlGraphContract.canonical(binding).toString());
    }

    private static Map<String, JsonNode> compiledTables(JsonNode plan) {
        Map<String, JsonNode> tables = new LinkedHashMap<>();
        putTable(tables, plan.path("source"));
        putTable(tables, plan.path("sink"));
        JsonNode sources = plan.path("sources");
        if (sources.isArray()) for (JsonNode source : sources) putTable(tables, source);
        JsonNode sinks = plan.path("sinks");
        if (sinks.isArray()) for (JsonNode sink : sinks) putTable(tables, sink);
        return tables;
    }

    private static void putTable(Map<String, JsonNode> tables, JsonNode table) {
        if (!table.isObject()) return;
        String nodeId = table.path("nodeId").asText();
        if (nodeId.isEmpty()) return;
        if (tables.put(nodeId, table) != null) {
            throw new IllegalStateException("duplicate compiled table for " + nodeId);
        }
    }
}
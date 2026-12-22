package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** Per-compilation scratch data. SQL is never read from a request or stored in a worker snapshot. */
final class EtlTargetPlans {
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    private final boolean preview;
    final Map<String, Target> targets = new LinkedHashMap<>();

    EtlTargetPlans(boolean preview) { this.preview = preview; }

    static final class Target {
        final JsonNode node;
        final ObjectNode frozen;
        final String mode, namespace, table, dialect, ddl;

        Target(JsonNode node, ObjectNode frozen, String ddl) {
            this.node = node;
            this.frozen = frozen.deepCopy();
            this.mode = node.at("/config/tableCreation/mode").textValue();
            this.namespace = node.at("/config/schema").textValue();
            this.table = node.at("/config/table").textValue();
            this.dialect = frozen.get("dialect").textValue();
            this.ddl = ddl;
        }

        boolean exists() { return ddl.isEmpty(); }

        ObjectNode view(JsonNode snapshot) {
            ObjectNode view = JSON.objectNode().put("nodeId", node.get("id").textValue()).put("mode", mode)
                    .put("dialect", dialect).put("namespace", namespace).put("table", table)
                    .put("ddl", ddl).put("exists", exists()).put("created", false);
            view.set("primaryKeys", frozen.get("primaryKeys").deepCopy());
            ArrayNode columns = view.putArray("columns");
            for (JsonNode column : frozen.get("columns")) {
                columns.addObject().put("name", column.get("name").textValue()).put("type", column.get("type").textValue())
                        .put("nullable", column.get("nullable").booleanValue());
            }
            return view.put("planHash", EtlJdbcCompiler.hash(EtlGraphContract.canonical(snapshot).toString() + "\n" + view));
        }
    }

    Target get(String id) {
        Target target = targets.get(id);
        if (target == null) throw new EtlFlowException("ETL_TABLE_CREATION_INVALID", 422);
        return target;
    }

    void existing(JsonNode node, ObjectNode frozen) {
        if (!node.at("/config/tableCreation/primaryKeys").equals(frozen.get("primaryKeys"))) {
            throw new EtlFlowException("ETL_PRIMARY_KEY_MAPPING_REQUIRED", 422);
        }
        targets.put(node.get("id").textValue(), new Target(node, frozen, ""));
    }

    void planMissing(JsonNode node, ObjectNode frozen, ArrayNode output) {
        JsonNode config = node.get("config");
        if (!preview && !"ON_RUN".equals(config.at("/tableCreation/mode").textValue())) {
            throw new EtlFlowException("ETL_TABLE_NOT_FOUND", 422);
        }
        ObjectNode plan = EtlTargetDdl.plan(frozen.get("dialect").textValue(), config.get("schema").textValue(),
                config.get("table").textValue(), output, config.at("/tableCreation/primaryKeys"));
        frozen.set("columns", plan.get("columns"));
        frozen.set("primaryKeys", plan.get("primaryKeys"));
        targets.put(node.get("id").textValue(), new Target(node, frozen, plan.get("ddl").textValue()));
    }

    static boolean automatic(JsonNode snapshot) {
        for (JsonNode node : snapshot.at("/definition/nodes")) {
            if ("JDBC_SINK".equals(node.path("kind").textValue())
                    && "ON_RUN".equals(node.at("/config/tableCreation/mode").textValue())) return true;
        }
        return false;
    }

    static ArrayNode mappedFields(ObjectNode source, ArrayNode mappings) {
        ArrayNode fields = JSON.arrayNode();
        Map<String, JsonNode> input = new LinkedHashMap<>();
        boolean jdbc = source.has("columns");
        for (JsonNode field : source.path(jdbc ? "columns" : "fields")) input.put(field.path("name").textValue(), field);
        for (JsonNode mapping : mappings) {
            JsonNode from = input.get(mapping.get("source").textValue());
            if (from == null) throw new EtlFlowException("ETL_MAPPING_COLUMN_NOT_FOUND", 422);
            ObjectNode field = from.deepCopy();
            fields.add(field.put("name", mapping.get("target").textValue()));
        }
        if (!jdbc) return fields;
        ObjectNode mapped = JSON.objectNode();
        mapped.set("dialect", source.get("dialect"));
        mapped.set("columns", fields);
        return EtlChainPlanner.jdbcFields(mapped);
    }

    static ArrayNode acceptedFields(JsonNode graph, ObjectNode source) {
        ArrayNode fields = source.get("fields").deepCopy();
        for (JsonNode node : graph.get("nodes")) {
            if (!"ASSERT".equals(node.path("kind").textValue())) continue;
            String nonNull = EtlRejectSnapshotContract.acceptedNonNull(node);
            for (JsonNode field : fields) {
                if (field.get("name").textValue().equals(nonNull)) ((ObjectNode) field).put("nullable", false);
            }
        }
        return fields;
    }

    /** An empty JDBC metadata result alone cannot distinguish missing privileges from a missing table. */
    static boolean missing(Connection connection, String dialect, String namespace, String table) throws SQLException {
        if ("POSTGRESQL".equals(dialect)) {
            if (namespace.startsWith("pg_") || "information_schema".equals(namespace)) throw unsupported();
            try (PreparedStatement sql = connection.prepareStatement(
                    "SELECT c.relkind, pg_catalog.has_schema_privilege(n.oid,'USAGE'), "
                    + "pg_catalog.has_schema_privilege(n.oid,'CREATE') FROM pg_catalog.pg_namespace n "
                    + "LEFT JOIN pg_catalog.pg_class c ON c.relnamespace=n.oid AND c.relname=? WHERE n.nspname=?")) {
                sql.setQueryTimeout(10);
                sql.setString(1, table);
                sql.setString(2, namespace);
                try (ResultSet row = sql.executeQuery()) {
                    if (!row.next() || !row.getBoolean(2)) throw unsupported();
                    String kind = row.getString(1);
                    if (kind == null && !row.getBoolean(3)) throw unsupported();
                    if (row.next() || kind != null && !"r".equals(kind)) throw unsupported();
                    return kind == null;
                }
            }
        }
        if (!"MYSQL".equals(dialect)) throw unsupported();
        try (PreparedStatement sql = connection.prepareStatement("SELECT SCHEMA_NAME, @@lower_case_table_names, "
                + "@@explicit_defaults_for_timestamp FROM information_schema.SCHEMATA WHERE SCHEMA_NAME=?")) {
            sql.setString(1, namespace);
            sql.setQueryTimeout(10);
            try (ResultSet row = sql.executeQuery()) {
                if (!row.next() || !namespace.equals(row.getString(1)) || !row.getBoolean(3)
                        || row.getInt(2) == 1 && !table.equals(table.toLowerCase(Locale.ROOT)) || row.next()) throw unsupported();
            }
        }
        try (Statement sql = connection.createStatement()) {
            sql.setQueryTimeout(10);
            try (ResultSet ignored = sql.executeQuery("SELECT 1 FROM " + EtlJdbcCompiler.quoted(dialect, namespace)
                    + "." + EtlJdbcCompiler.quoted(dialect, table) + " WHERE 1=0")) {
                return false;
            } catch (SQLException problem) {
                if (problem.getErrorCode() == 1146 && "42S02".equals(problem.getSQLState())) return true;
                throw problem;
            }
        }
    }

    private static EtlFlowException unsupported() { return new EtlFlowException("ETL_TABLE_CREATION_UNSUPPORTED", 422); }
}

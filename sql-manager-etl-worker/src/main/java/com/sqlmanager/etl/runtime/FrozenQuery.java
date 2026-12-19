package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.JdbcBudgets;
import com.sqlmanager.etl.connector.jdbc.JdbcColumn;
import com.sqlmanager.etl.connector.jdbc.JdbcDialect;
import com.sqlmanager.etl.connector.jdbc.JdbcQueryRecordSource;
import java.io.IOException;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** A result projection has no table identity, primary key, or watermark. */
final class FrozenQuery {
    final String nodeId, configurationHash, serverIdentity, driverName, driverVersion, catalog, schema;
    final long connectionId;
    final JdbcDialect dialect;
    final List<JdbcColumn> columns;
    final Map<String, JsonNode> metadata;
    private final QuerySqlContract.Validated sql;
    private final Map<String, JsonNode> parameters = new HashMap<>();
    private final JsonNode budget;

    static FrozenQuery parse(JsonNode snapshot, JsonNode source) throws IOException {
        return new FrozenQuery(snapshot.at("/plan/source"), source, snapshot.path("definition"));
    }

    private FrozenQuery(JsonNode node, JsonNode source, JsonNode definition) throws IOException {
        WorkerJson.fields(node, "nodeId", "connectionId", "configurationHash", "dialect", "catalog", "schema",
                "sourceMode", "querySql", "queryHash", "parameterSchema", "parameterOrder", "parameterSchemaHash",
                "outputSchemaHash", "serverIdentity", "driverName", "driverVersion", "serverMajorVersion", "columns",
                "queryBudget");
        JsonNode config = WorkerJson.object(source, "config");
        nodeId = SnapshotPlan.nodeId(node, "nodeId");
        connectionId = WorkerJson.integer(node, "connectionId", 1, Long.MAX_VALUE);
        configurationHash = WorkerJson.hex(node, "configurationHash");
        serverIdentity = WorkerJson.hex(node, "serverIdentity");
        driverName = WorkerJson.text(node, "driverName", 256, false);
        driverVersion = WorkerJson.text(node, "driverVersion", 256, false);
        dialect = JdbcDialect.fromProtocolName(WorkerJson.text(node, "dialect", 16, false));
        if (dialect == null || !nodeId.equals(source.path("id").textValue()) || !WorkerJson.bindsConnection(config, connectionId)
                || !"QUERY".equals(node.path("sourceMode").textValue()) || !"QUERY".equals(config.path("sourceMode").textValue())) {
            throw WorkerJson.invalid();
        }
        boolean mysql = dialect == JdbcDialect.MYSQL8;
        WorkerJson.integer(node, "serverMajorVersion", mysql ? 8 : 16, mysql ? 8 : 16);
        catalog = WorkerJson.identifier(node, "catalog", false);
        schema = WorkerJson.identifier(node, "schema", mysql);
        if (mysql && !schema.isEmpty()) throw WorkerJson.invalid();
        sql = QuerySqlContract.validate(WorkerJson.text(config, "querySql", 16384, false));
        if (!sql.normalizedSql.equals(WorkerJson.text(node, "querySql", 16384, false))
                || !WorkerJson.sameHash(WorkerJson.hash(sql.normalizedSql), WorkerJson.hex(node, "queryHash"))) throw WorkerJson.invalid();
        JsonNode declarations = WorkerJson.array(node, "parameterSchema", 0, 64);
        JsonNode declared = definition.has("parameters") ? definition.get("parameters") : WorkerJson.JSON.createArrayNode();
        if (!declared.equals(declarations) || !WorkerJson.sameHash(WorkerJson.snapshotHash(declarations), WorkerJson.hex(node, "parameterSchemaHash"))) {
            throw WorkerJson.invalid();
        }
        for (JsonNode p : declarations) {
            String name = WorkerJson.text(p, "name", 64, false);
            if (parameters.put(name, p) != null) throw WorkerJson.invalid();
        }
        if (!parameters.keySet().equals(sql.parameterNames)
                || !WorkerJson.JSON.valueToTree(sql.parameterOrder).equals(WorkerJson.array(node, "parameterOrder", 0, 4096))) throw WorkerJson.invalid();
        JsonNode projection = WorkerJson.array(node, "columns", 1, 256);
        if (!WorkerJson.sameHash(WorkerJson.snapshotHash(projection), WorkerJson.hex(node, "outputSchemaHash"))) throw WorkerJson.invalid();
        metadata = new LinkedHashMap<>();
        columns = List.copyOf(SnapshotPlan.columns(node, metadata));
        Set<String> names = new HashSet<>();
        for (JdbcColumn c : columns) {
            JsonNode field = metadata.get(c.name());
            if (!names.add(c.name().toLowerCase(Locale.ROOT)) || c.identity() || field.path("generated").booleanValue()
                    || field.path("defaultPresent").booleanValue() || !SnapshotPlan.supported(field, dialect)) throw WorkerJson.invalid();
        }
        budget = WorkerJson.object(node, "queryBudget");
        WorkerJson.fields(budget, "maxRows", "timeoutSeconds", "maxValueBytes", "maxTotalBytes");
    }

    void checkSink(SnapshotPlan.FrozenTable sink) throws IOException {
        if (connectionId != sink.connectionId) throw WorkerJson.invalid();
        if (dialect != sink.jdbc.dialect() || !configurationHash.equals(sink.configurationHash)
                || !serverIdentity.equals(sink.serverIdentity) || !driverName.equals(sink.driverName)
                || !driverVersion.equals(sink.driverVersion) || dialect == JdbcDialect.POSTGRESQL16 && !catalog.equals(sink.catalog)) {
            throw WorkerJson.invalid();
        }
    }

    void checkBudget(JdbcBudgets limits) throws IOException {
        if (WorkerJson.integer(budget, "maxRows", 1, 100000) != limits.maxRows()
                || WorkerJson.integer(budget, "timeoutSeconds", 1, 600) != limits.timeoutSeconds()
                || WorkerJson.integer(budget, "maxValueBytes", 1024, 1048576) != limits.maxValueBytes()
                || WorkerJson.integer(budget, "maxTotalBytes", 1, JdbcBudgets.DEFAULT_BATCH_BYTES) != limits.maxBatchBytes()) {
            throw WorkerJson.invalid();
        }
    }

    static void validateValue(JsonNode declaration, JsonNode value) throws IOException {
        String type = declaration.path("type").asText();
        if ("BOOLEAN".equals(type)) { if (!value.isBoolean()) throw WorkerJson.invalid(); return; }
        String text = value.textValue();
        if (text == null) throw WorkerJson.invalid();
        if ("STRING".equals(type)) {
            if (text.length() > SnapshotPlan.optionalInteger(declaration, "maxLength", 4096, 1, 4096)
                    || text.chars().anyMatch(Character::isISOControl)) throw WorkerJson.invalid();
            return;
        }
        boolean integer = "INT64".equals(type);
        if (text.length() > (integer ? 20 : 40) || !text.matches(integer ? "-?(0|[1-9][0-9]*)" : "-?(0|[1-9][0-9]*)([.][0-9]+)?")) throw WorkerJson.invalid();
        try {
            BigDecimal number = new BigDecimal(text);
            if (integer) number.longValueExact();
            else {
                long precision = SnapshotPlan.optionalInteger(declaration, "precision", 38, 1, 38);
                long scale = SnapshotPlan.optionalInteger(declaration, "scale", number.scale(), 0, precision);
                if (number.scale() > scale || number.precision() - number.scale() > precision - scale) throw WorkerJson.invalid();
            }
            if (declaration.has("min") && number.compareTo(new BigDecimal(declaration.path("min").asText())) < 0
                    || declaration.has("max") && number.compareTo(new BigDecimal(declaration.path("max").asText())) > 0) throw WorkerJson.invalid();
        } catch (NumberFormatException | ArithmeticException outOfRange) { throw WorkerJson.invalid(); }
    }

    JdbcQueryRecordSource open(Connection connection, JdbcBudgets limits, ExecutionHooks hooks, ObjectNode values) throws IOException {
        List<JdbcQueryRecordSource.Binding> bindings = new ArrayList<>();
        for (String name : sql.parameterOrder) {
            if (values == null || !values.has(name)) throw WorkerJson.invalid();
            JsonNode v = values.get(name);
            bindings.add(switch (parameters.get(name).path("type").asText()) {
                case "INT64" -> new JdbcQueryRecordSource.Binding(Types.BIGINT, v.isNull() ? null : Long.valueOf(v.textValue()));
                case "DECIMAL" -> new JdbcQueryRecordSource.Binding(Types.DECIMAL, v.isNull() ? null : new BigDecimal(v.textValue()));
                case "BOOLEAN" -> new JdbcQueryRecordSource.Binding(Types.BOOLEAN, v.isNull() ? null : v.booleanValue());
                case "STRING" -> new JdbcQueryRecordSource.Binding(Types.VARCHAR, v.textValue());
                default -> throw WorkerJson.invalid();
            });
        }
        return new JdbcQueryRecordSource(connection, sql.jdbcSql, limits, columns, dialect, hooks, bindings);
    }
}

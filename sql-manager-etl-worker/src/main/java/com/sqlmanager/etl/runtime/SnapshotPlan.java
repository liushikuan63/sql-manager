package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.sqlmanager.etl.connector.jdbc.JdbcBatchPlan;
import com.sqlmanager.etl.connector.jdbc.JdbcBudgets;
import com.sqlmanager.etl.connector.jdbc.JdbcColumn;
import com.sqlmanager.etl.connector.jdbc.JdbcDialect;
import com.sqlmanager.etl.connector.jdbc.JdbcPredicate;
import com.sqlmanager.etl.connector.jdbc.JdbcTable;
import com.sqlmanager.etl.core.FieldDefinition;
import com.sqlmanager.etl.core.ValueType;

import java.io.IOException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Strict adapter for the published jdbc-batch-v1 snapshot, not an SQL/DSL interpreter. */
final class SnapshotPlan {
    final FrozenTable source;
    final FrozenTable sink;
    final JdbcBatchPlan jdbc;
    final Map<Long, String> connectionHashes;
    final String mapNodeId;

    private SnapshotPlan(FrozenTable source, FrozenTable sink, JdbcBatchPlan jdbc,
                         Map<Long, String> connectionHashes, String mapNodeId) {
        this.source = source;
        this.sink = sink;
        this.jdbc = jdbc;
        this.connectionHashes = Map.copyOf(connectionHashes);
        this.mapNodeId = mapNodeId;
    }

    static SnapshotPlan parse(JsonNode snapshot) throws IOException {
        try {
            WorkerJson.fields(snapshot, "protocolVersion", "capabilityVersion", "definition", "plan", "connections", "targetKeys");
            if (WorkerJson.integer(snapshot, "protocolVersion", 1, Long.MAX_VALUE) != 1
                    || !"jdbc-batch-v1".equals(WorkerJson.text(snapshot, "capabilityVersion", 64, false))) throw WorkerJson.invalid();
            Map<String, JsonNode> definition = definition(WorkerJson.object(snapshot, "definition"));
            JsonNode plan = WorkerJson.object(snapshot, "plan");
            WorkerJson.fields(plan, "source", "sink", "mappings", "budgets");
            FrozenTable source = table(WorkerJson.object(plan, "source"), true);
            FrozenTable sink = table(WorkerJson.object(plan, "sink"), false);
            // EXP-13B: the delete flag exists only under the chain upsert capability.
            if (source.deleteFlagColumn != null) throw WorkerJson.invalid();
            if (WorkerJson.sameHash(source.tableIdentity, sink.tableIdentity)) throw WorkerJson.invalid();
            if (source.connectionId == sink.connectionId && (source.jdbc.dialect() != sink.jdbc.dialect()
                    || !source.configurationHash.equals(sink.configurationHash)
                    || !source.serverIdentity.equals(sink.serverIdentity)
                    || !source.driverName.equals(sink.driverName) || !source.driverVersion.equals(sink.driverVersion)
                    || (source.jdbc.dialect() == JdbcDialect.POSTGRESQL16 && !source.catalog.equals(sink.catalog)))) {
                throw WorkerJson.invalid();
            }
            checkNode(source, definition.get("JDBC_SOURCE"), true);
            checkNode(sink, definition.get("JDBC_SINK"), false);
            ArrayNode mappings = WorkerJson.array(plan, "mappings", 1, 256);
            if (!mappings.equals(definition.get("MAP").get("config").get("mappings"))) throw WorkerJson.invalid();
            List<JdbcBatchPlan.Mapping> converted = mappings(source, sink, mappings);
            JsonNode budget = WorkerJson.object(plan, "budgets");
            WorkerJson.fieldsWithBinding(budget, "schema", "table", "writeMode", "batchSize", "maxRows", "timeoutSeconds", "maxValueBytes");
            JsonNode sinkConfig = definition.get("JDBC_SINK").get("config");
            if (!WorkerJson.bindsConnection(budget, sink.connectionId)
                    || !WorkerJson.identifier(budget, "schema", true).equals(WorkerJson.identifier(sinkConfig, "schema", true))
                    || !WorkerJson.identifier(budget, "table", false).equals(sink.jdbc.table())
                    || !"INSERT".equals(WorkerJson.text(budget, "writeMode", 16, false))) throw WorkerJson.invalid();
            int batchSize = (int) WorkerJson.integer(budget, "batchSize", 1, 500);
            long maxRows = WorkerJson.integer(budget, "maxRows", 1, 100_000);
            int timeout = (int) WorkerJson.integer(budget, "timeoutSeconds", 1, 600);
            int maxValueBytes = (int) WorkerJson.integer(budget, "maxValueBytes", 1024, 1_048_576);
            if (batchSize != optionalInteger(sinkConfig, "batchSize", 200, 1, 500)
                    || maxRows != optionalInteger(sinkConfig, "maxRows", 10_000, 1, 100_000)
                    || timeout != optionalInteger(sinkConfig, "timeoutSeconds", 300, 1, 600)
                    || maxValueBytes != optionalInteger(sinkConfig, "maxValueBytes", 65_536, 1024, 1_048_576)) throw WorkerJson.invalid();
            JdbcBudgets budgets = new JdbcBudgets(batchSize, maxRows, timeout, maxValueBytes,
                    8L * 1024 * 1024, Math.min(batchSize, 200));
            Map<Long, String> hashes = new HashMap<>();
            for (JsonNode ref : WorkerJson.array(snapshot, "connections", 1, 2)) {
                WorkerJson.fields(ref, "id", "configurationHash", "credentialRef");
                long id = WorkerJson.integer(ref, "id", 1, Long.MAX_VALUE);
                String hash = WorkerJson.hex(ref, "configurationHash");
                if (!WorkerJson.text(ref, "credentialRef", 64, false).equals("datasource:" + id)
                        || hashes.put(id, hash) != null) throw WorkerJson.invalid();
            }
            Set<Long> expected = new HashSet<>(List.of(source.connectionId, sink.connectionId));
            if (!hashes.keySet().equals(expected) || !source.configurationHash.equals(hashes.get(source.connectionId))
                    || !sink.configurationHash.equals(hashes.get(sink.connectionId))) throw WorkerJson.invalid();
            ArrayNode targets = WorkerJson.array(snapshot, "targetKeys", 1, 1);
            if (!targets.get(0).isTextual() || !targets.get(0).textValue().equals(sink.tableIdentity)) throw WorkerJson.invalid();
            JdbcPredicate predicate = JdbcPredicate.parse(source.whereCondition, source.jdbc.recordSchema());
            return new SnapshotPlan(source, sink, new JdbcBatchPlan(source.jdbc, sink.jdbc, converted, predicate, budgets), hashes,
                    nodeId(definition.get("MAP"), "id"));
        } catch (IllegalArgumentException | ArithmeticException | NullPointerException failure) {
            throw WorkerJson.invalid();
        }
    }

    static FrozenTable table(JsonNode node, boolean source) throws IOException {
        if (source) {
            java.util.List<String> allowed = new ArrayList<>(java.util.Arrays.asList(
                    "nodeId", "connectionId", "configurationHash", "dialect", "catalog", "schema",
                    "table", "tableIdentity", "serverIdentity", "driverName", "driverVersion", "serverMajorVersion",
                    "columns", "primaryKeys", "whereCondition"));
            if (node.has("watermarkMode") || node.has("watermarkColumns")) {
                allowed.add("watermarkColumns");
                allowed.add("watermarkMode");
            }
            if (node.has("deleteFlagColumn")) allowed.add("deleteFlagColumn");
            if (node.has("kind") && "JDBC_SOURCE".equals(node.path("kind").asText())) allowed.add("kind");
            WorkerJson.fields(node, allowed.toArray(new String[0]));
        } else WorkerJson.fields(node, "nodeId", "connectionId", "configurationHash", "dialect", "catalog", "schema", "table", "tableIdentity", "serverIdentity", "driverName", "driverVersion", "serverMajorVersion", "columns", "primaryKeys");
        String nodeId = nodeId(node, "nodeId");
        long connectionId = WorkerJson.integer(node, "connectionId", 1, Long.MAX_VALUE);
        String configHash = WorkerJson.hex(node, "configurationHash");
        String dialect = WorkerJson.text(node, "dialect", 16, false);
        JdbcDialect jdbcDialect = JdbcDialect.fromProtocolName(dialect);
        if (jdbcDialect == null) throw WorkerJson.invalid();
        int major = (int) WorkerJson.integer(node, "serverMajorVersion", 1, Integer.MAX_VALUE);
        if (jdbcDialect == JdbcDialect.MYSQL8 && major != 8) throw WorkerJson.invalid();
        if (jdbcDialect == JdbcDialect.POSTGRESQL16 && major != 16) throw WorkerJson.invalid();
        String catalog = WorkerJson.identifier(node, "catalog", false);
        String schema = WorkerJson.identifier(node, "schema", jdbcDialect.usesCatalogAsSchema());
        if (jdbcDialect == JdbcDialect.MYSQL8 && !schema.isEmpty()) throw WorkerJson.invalid();
        String name = WorkerJson.identifier(node, "table", false);
        Map<String, JsonNode> metadata = new LinkedHashMap<>();
        List<JdbcColumn> columns = columns(node, metadata);
        List<String> keys = new ArrayList<>();
        for (JsonNode key : WorkerJson.array(node, "primaryKeys", 1, 16)) {
            if (!key.isTextual() || !metadata.containsKey(key.textValue())) throw WorkerJson.invalid();
            keys.add(key.textValue());
        }
        JdbcTable table = new JdbcTable(jdbcDialect, jdbcDialect.usesCatalogAsSchema() ? catalog : schema, name, columns, keys);
        List<String> watermarkColumns = new ArrayList<>();
        String watermarkMode = null;
        if (source && node.has("watermarkMode")) {
            watermarkMode = WorkerJson.text(node, "watermarkMode", 16, false);
            if (!"APPEND_ONLY".equals(watermarkMode)) throw WorkerJson.invalid();
            for (JsonNode column : WorkerJson.array(node, "watermarkColumns", 1, 8)) {
                String value = column.isTextual() ? column.textValue() : null;
                if (value == null || !metadata.containsKey(value) || !keys.contains(value)
                        || watermarkColumns.contains(value)) throw WorkerJson.invalid();
                watermarkColumns.add(value);
            }
            if (watermarkColumns.isEmpty()) throw WorkerJson.invalid();
        } else if (node.has("watermarkColumns")) {
            throw WorkerJson.invalid();
        }
        String deleteFlagColumn = null;
        if (source && node.has("deleteFlagColumn")) {
            deleteFlagColumn = WorkerJson.identifier(node, "deleteFlagColumn", false);
            JsonNode flag = metadata.get(deleteFlagColumn);
            if (flag == null || !"BOOLEAN".equals(flag.path("type").asText())) throw WorkerJson.invalid();
        }
        return new FrozenTable(nodeId, connectionId, configHash, catalog, schema,
                WorkerJson.hex(node, "tableIdentity"), WorkerJson.hex(node, "serverIdentity"),
                WorkerJson.text(node, "driverName", 256, false), WorkerJson.text(node, "driverVersion", 256, false),
                major, source ? WorkerJson.text(node, "whereCondition", 1024, true) : "", table, Map.copyOf(metadata),
                watermarkColumns, watermarkMode, deleteFlagColumn);
    }

    static List<JdbcColumn> columns(JsonNode node, Map<String, JsonNode> metadata) throws IOException {
        List<JdbcColumn> columns = new ArrayList<>();
        for (JsonNode column : WorkerJson.array(node, "columns", 1, 512)) {
            WorkerJson.fields(column, "name", "sqlType", "typeName", "precision", "scale", "nullable", "autoIncrement", "generated", "defaultPresent", "unsigned", "type");
            String columnName = WorkerJson.identifier(column, "name", false);
            int sqlType = (int) WorkerJson.integer(column, "sqlType", Integer.MIN_VALUE, Integer.MAX_VALUE);
            String typeName = WorkerJson.text(column, "typeName", 256, false);
            int precision = (int) WorkerJson.integer(column, "precision", Integer.MIN_VALUE, Integer.MAX_VALUE);
            int scale = (int) WorkerJson.integer(column, "scale", Integer.MIN_VALUE, Integer.MAX_VALUE);
            boolean nullable = WorkerJson.bool(column, "nullable");
            boolean autoIncrement = WorkerJson.bool(column, "autoIncrement");
            WorkerJson.bool(column, "generated");
            WorkerJson.bool(column, "defaultPresent");
            boolean unsigned = WorkerJson.bool(column, "unsigned");
            if (unsigned != typeName.toUpperCase(Locale.ROOT).contains("UNSIGNED")) throw WorkerJson.invalid();
            String type = WorkerJson.text(column, "type", 32, false);
            FieldDefinition field = null;
            if (!"UNSUPPORTED".equals(type)) {
                ValueType valueType = ValueType.valueOf(type);
                field = new FieldDefinition(columnName, valueType, nullable,
                        valueType == ValueType.DECIMAL ? precision : null, valueType == ValueType.DECIMAL ? scale : null);
            }
            if (metadata.put(columnName, column) != null) throw WorkerJson.invalid();
            columns.add(new JdbcColumn(columnName, nullable, field, sqlType, typeName, precision, scale, autoIncrement));
        }
        return columns;
    }

    private static List<JdbcBatchPlan.Mapping> mappings(FrozenTable source, FrozenTable sink, ArrayNode mappings) throws IOException {
        List<JdbcBatchPlan.Mapping> result = new ArrayList<>();
        Map<String, String> targetToSource = new HashMap<>();
        for (JsonNode mapping : mappings) {
            WorkerJson.fields(mapping, "source", "target");
            String from = WorkerJson.identifier(mapping, "source", false);
            String to = WorkerJson.identifier(mapping, "target", false);
            JsonNode src = source.columns.get(from);
            JsonNode dst = sink.columns.get(to);
            if (src == null || dst == null || targetToSource.put(to, from) != null
                    || dst.get("generated").booleanValue() || src.get("unsigned").booleanValue() || dst.get("unsigned").booleanValue()) throw WorkerJson.invalid();
            String type = src.get("type").textValue();
            if ("UNSUPPORTED".equals(type) || !type.equals(dst.get("type").textValue())
                    || (src.get("nullable").booleanValue() && !dst.get("nullable").booleanValue())) throw WorkerJson.invalid();
            if (!supported(src, source.jdbc.dialect()) || !supported(dst, sink.jdbc.dialect())) throw WorkerJson.invalid();
            int precision = src.get("precision").intValue();
            int scale = src.get("scale").intValue();
            int targetPrecision = dst.get("precision").intValue();
            int targetScale = dst.get("scale").intValue();
            if ("DECIMAL".equals(type) && (targetScale < scale || targetPrecision - targetScale < precision - scale)) throw WorkerJson.invalid();
            if ("INT64".equals(type) && integerBits(src.get("sqlType").intValue()) > integerBits(dst.get("sqlType").intValue())) throw WorkerJson.invalid();
            if (("STRING".equals(type) || "BINARY".equals(type))
                    && (precision <= 0 || targetPrecision <= 0 || precision > targetPrecision)) throw WorkerJson.invalid();
            if (("TIME".equals(type) || "LOCAL_DATETIME".equals(type) || "INSTANT".equals(type))
                    && fractionalSecondPrecision(src, source.jdbc.dialect()) > fractionalSecondPrecision(dst, sink.jdbc.dialect())) throw WorkerJson.invalid();
            result.add(new JdbcBatchPlan.Mapping(from, to));
        }
        Set<String> sourceKeys = new HashSet<>(source.jdbc.primaryKey());
        Set<String> mappedKeys = new HashSet<>();
        for (String key : sink.jdbc.primaryKey()) {
            String from = targetToSource.get(key);
            if (!sourceKeys.contains(from) || !mappedKeys.add(from)) throw WorkerJson.invalid();
        }
        if (!mappedKeys.equals(sourceKeys)) throw WorkerJson.invalid();
        for (Map.Entry<String, JsonNode> entry : sink.columns.entrySet()) {
            JsonNode column = entry.getValue();
            if (!targetToSource.containsKey(entry.getKey()) && !column.get("nullable").booleanValue()
                    && !column.get("defaultPresent").booleanValue() && !column.get("autoIncrement").booleanValue()
                    && !column.get("generated").booleanValue()) throw WorkerJson.invalid();
        }
        return List.copyOf(result);
    }

    static int fractionalSecondPrecision(JsonNode column, JdbcDialect dialect) {
        return JdbcColumn.fractionalSecondPrecision(dialect, column.get("typeName").textValue(),
                column.get("precision").intValue(), column.get("scale").intValue());
    }

    static boolean supported(JsonNode column, JdbcDialect dialect) {
        int sql = column.get("sqlType").intValue();
        int precision = column.get("precision").intValue();
        int scale = column.get("scale").intValue();
        String typeName = column.get("typeName").textValue().toLowerCase(Locale.ROOT);
        boolean zonedTimestamp = typeName.equals("timestamptz") || typeName.equals("timestamp with time zone");
        boolean zonedTime = typeName.equals("timetz") || typeName.equals("time with time zone");
        return switch (column.get("type").textValue()) {
            case "BOOLEAN" -> (sql == Types.BOOLEAN || sql == Types.BIT) && precision == 1;
            case "INT64" -> integerBits(sql) != 0;
            case "DECIMAL" -> sql == Types.DECIMAL || sql == Types.NUMERIC;
            case "STRING" -> sql == Types.CHAR || sql == Types.VARCHAR || sql == Types.LONGVARCHAR
                    || sql == Types.NCHAR || sql == Types.NVARCHAR || sql == Types.LONGNVARCHAR || sql == Types.CLOB || sql == Types.NCLOB;
            case "BINARY" -> sql == Types.BINARY || sql == Types.VARBINARY || sql == Types.LONGVARBINARY || sql == Types.BLOB;
            case "DATE" -> sql == Types.DATE && !(dialect == JdbcDialect.MYSQL8 && typeName.equals("year"));
            case "TIME" -> sql == Types.TIME && !zonedTime && fractionalSecondPrecision(column, dialect) >= 0;
            case "LOCAL_DATETIME" -> sql == Types.TIMESTAMP && !zonedTimestamp && fractionalSecondPrecision(column, dialect) >= 0
                    && !(dialect == JdbcDialect.MYSQL8 && typeName.equals("timestamp"));
            case "INSTANT" -> fractionalSecondPrecision(column, dialect) >= 0 && (sql == Types.TIMESTAMP_WITH_TIMEZONE
                    || (dialect == JdbcDialect.POSTGRESQL16 && sql == Types.TIMESTAMP && zonedTimestamp)
                    || (dialect == JdbcDialect.MYSQL8 && sql == Types.TIMESTAMP && typeName.equals("timestamp")));
            default -> false;
        };
    }

    private static int integerBits(int sqlType) {
        return switch (sqlType) {
            case Types.TINYINT -> 8;
            case Types.SMALLINT -> 16;
            case Types.INTEGER -> 32;
            case Types.BIGINT -> 64;
            default -> 0;
        };
    }

    private static Map<String, JsonNode> definition(JsonNode definition) throws IOException {
        WorkerJson.fieldsWithParameters(definition, "protocolVersion", "nodes", "edges");
        if (WorkerJson.integer(definition, "protocolVersion", 1, Long.MAX_VALUE) != 1) throw WorkerJson.invalid();
        Map<String, JsonNode> nodes = new HashMap<>();
        Map<String, String> kinds = new HashMap<>();
        for (JsonNode node : WorkerJson.array(definition, "nodes", 3, 3)) {
            WorkerJson.fields(node, "id", "kind", "config");
            String id = nodeId(node, "id");
            String kind = WorkerJson.text(node, "kind", 32, false);
            if (!Set.of("JDBC_SOURCE", "MAP", "JDBC_SINK").contains(kind)
                    || nodes.put(kind, node) != null || kinds.put(id, kind) != null) throw WorkerJson.invalid();
            JsonNode config = WorkerJson.object(node, "config");
            if (kind.equals("MAP")) {
                WorkerJson.fields(config, "mappings");
                for (JsonNode mapping : WorkerJson.array(config, "mappings", 1, 256)) {
                    WorkerJson.fields(mapping, "source", "target");
                    WorkerJson.identifier(mapping, "source", false);
                    WorkerJson.identifier(mapping, "target", false);
                }
            } else {
                if (kind.equals("JDBC_SOURCE")) {
                    WorkerJson.allowed(config, "dataSourceId", "dataSourceRef", "schema", "table", "whereCondition");
                    if (config.has("whereCondition")) WorkerJson.text(config, "whereCondition", 1024, true);
                } else {
                    WorkerJson.allowed(config, "dataSourceId", "dataSourceRef", "schema", "table", "writeMode", "batchSize", "maxRows", "timeoutSeconds", "maxValueBytes");
                    if (config.has("writeMode") && !WorkerJson.text(config, "writeMode", 16, false).equals("INSERT")) throw WorkerJson.invalid();
                    optionalInteger(config, "batchSize", 200, 1, 500);
                    optionalInteger(config, "maxRows", 10_000, 1, 100_000);
                    optionalInteger(config, "timeoutSeconds", 300, 1, 600);
                    optionalInteger(config, "maxValueBytes", 65_536, 1024, 1_048_576);
                }
                WorkerJson.bindingId(config);
                WorkerJson.identifier(config, "schema", true);
                WorkerJson.identifier(config, "table", false);
            }
        }
        Set<String> ids = new HashSet<>();
        Set<String> paths = new HashSet<>();
        for (JsonNode edge : WorkerJson.array(definition, "edges", 2, 2)) {
            WorkerJson.fields(edge, "id", "source", "sourcePort", "target", "targetPort");
            if (!ids.add(nodeId(edge, "id"))) throw WorkerJson.invalid();
            String from = kinds.get(nodeId(edge, "source"));
            String to = kinds.get(nodeId(edge, "target"));
            if (from == null || to == null || !"out".equals(WorkerJson.text(edge, "sourcePort", 16, false))
                    || !"in".equals(WorkerJson.text(edge, "targetPort", 16, false))) throw WorkerJson.invalid();
            String path = from + ":" + to;
            if (!(path.equals("JDBC_SOURCE:MAP") || path.equals("MAP:JDBC_SINK")) || !paths.add(path)) throw WorkerJson.invalid();
        }
        if (paths.size() != 2) throw WorkerJson.invalid();
        return nodes;
    }

    static void checkNode(FrozenTable table, JsonNode node, boolean source) throws IOException {
        JsonNode config = node.get("config");
        String configuredSchema = WorkerJson.identifier(config, "schema", true);
        if (!table.nodeId.equals(WorkerJson.text(node, "id", 128, false))
                || !WorkerJson.bindsConnection(config, table.connectionId)
                || !table.jdbc.table().equals(WorkerJson.identifier(config, "table", false))
                || (!configuredSchema.isEmpty() && !table.jdbc.schema().equals(configuredSchema))) throw WorkerJson.invalid();
        if (source) {
            String predicate = config.has("whereCondition") ? WorkerJson.text(config, "whereCondition", 1024, true).trim() : "";
            if (!table.whereCondition.equals(predicate)) throw WorkerJson.invalid();
            if (table.watermarkMode != null) {
                if (!table.watermarkMode.equals(WorkerJson.text(config, "watermarkMode", 16, false))) throw WorkerJson.invalid();
                JsonNode columns = WorkerJson.array(config, "watermarkColumns", 1, 8);
                if (columns.size() != table.watermarkColumns.size()) throw WorkerJson.invalid();
                for (int index = 0; index < columns.size(); index++) {
                    if (!columns.get(index).isTextual()
                            || !table.watermarkColumns.get(index).equals(columns.get(index).textValue())) {
                        throw WorkerJson.invalid();
                    }
                }
            } else if (config.has("watermarkMode") || config.has("watermarkColumns")) {
                throw WorkerJson.invalid();
            }
            if (table.deleteFlagColumn != null) {
                if (!table.deleteFlagColumn.equals(WorkerJson.identifier(config, "deleteFlagColumn", false))) {
                    throw WorkerJson.invalid();
                }
            } else if (config.has("deleteFlagColumn")) {
                throw WorkerJson.invalid();
            }
        }
    }

    static String nodeId(JsonNode node, String field) throws IOException {
        String id = WorkerJson.text(node, field, 128, false);
        if (!id.matches("[A-Za-z_][A-Za-z0-9_-]{0,127}")) throw WorkerJson.invalid();
        return id;
    }

    static long optionalInteger(JsonNode node, String field, long fallback, long minimum, long maximum) throws IOException {
        return node.has(field) ? WorkerJson.integer(node, field, minimum, maximum) : fallback;
    }

    static final class FrozenTable {
        final String nodeId;
        final long connectionId;
        final String configurationHash;
        final String catalog;
        final String schema;
        final String tableIdentity;
        final String serverIdentity;
        final String driverName;
        final String driverVersion;
        final int serverMajorVersion;
        final String whereCondition;
        final JdbcTable jdbc;
        final Map<String, JsonNode> columns;
        final List<String> watermarkColumns;
        final String watermarkMode;
        final String deleteFlagColumn;

        private FrozenTable(String nodeId, long connectionId, String configurationHash, String catalog, String schema,
                            String tableIdentity, String serverIdentity, String driverName, String driverVersion,
                            int serverMajorVersion, String whereCondition, JdbcTable jdbc, Map<String, JsonNode> columns,
                            List<String> watermarkColumns, String watermarkMode, String deleteFlagColumn) {
            this.nodeId = nodeId; this.connectionId = connectionId; this.configurationHash = configurationHash;
            this.catalog = catalog; this.schema = schema; this.tableIdentity = tableIdentity; this.serverIdentity = serverIdentity;
            this.driverName = driverName; this.driverVersion = driverVersion; this.serverMajorVersion = serverMajorVersion;
            this.whereCondition = whereCondition; this.jdbc = jdbc; this.columns = columns;
            this.watermarkColumns = watermarkColumns; this.watermarkMode = watermarkMode;
            this.deleteFlagColumn = deleteFlagColumn;
        }
    }
}

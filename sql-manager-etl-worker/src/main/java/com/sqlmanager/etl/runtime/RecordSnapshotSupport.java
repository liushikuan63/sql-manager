package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.sqlmanager.etl.connector.jdbc.JdbcBatchPlan;
import com.sqlmanager.etl.connector.jdbc.JdbcBudgets;
import com.sqlmanager.etl.connector.jdbc.RecordJdbcPlan;
import com.sqlmanager.etl.core.FieldDefinition;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.core.TypedRecord;
import com.sqlmanager.etl.core.ValueType;

import java.io.IOException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class RecordSnapshotSupport {
    private RecordSnapshotSupport() { }

    record FieldSpec(FieldDefinition field, int maxLength, int fractionalSecondPrecision) { }

    static RecordSchema schema(List<FieldSpec> fields) {
        return new RecordSchema(fields.stream().map(FieldSpec::field).toList());
    }

    static List<FieldSpec> fields(ArrayNode declarations) throws IOException {
        List<FieldSpec> result = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (JsonNode node : declarations) {
            String name = WorkerJson.identifier(node, "name", false);
            if (!names.add(name)) throw WorkerJson.invalid();
            ValueType type = ValueType.valueOf(WorkerJson.text(node, "type", 32, false));
            boolean nullable = WorkerJson.bool(node, "nullable");
            Integer precision = null;
            Integer scale = null;
            int maxLength = 0;
            int fractional = -1;
            switch (type) {
                case DECIMAL -> {
                    WorkerJson.fields(node, "name", "type", "nullable", "precision", "scale");
                    precision = (int) WorkerJson.integer(node, "precision", 1, 1000);
                    scale = (int) WorkerJson.integer(node, "scale", 0, precision);
                }
                case STRING, BINARY -> {
                    WorkerJson.fields(node, "name", "type", "nullable", "maxLength");
                    maxLength = (int) WorkerJson.integer(node, "maxLength", 1, 1_048_576);
                }
                case TIME, LOCAL_DATETIME, INSTANT -> {
                    WorkerJson.fields(node, "name", "type", "nullable", "fractionalSecondPrecision");
                    fractional = (int) WorkerJson.integer(node, "fractionalSecondPrecision", 0, 9);
                }
                default -> WorkerJson.fields(node, "name", "type", "nullable");
            }
            result.add(new FieldSpec(new FieldDefinition(name, type, nullable, precision, scale), maxLength, fractional));
        }
        return List.copyOf(result);
    }

    static void checkRow(RecordSchema schema, List<FieldSpec> fields, TypedRecord row, String errorCode) {
        if (row == null || !schema.equals(row.schema())) throw new IllegalArgumentException(errorCode);
        for (int i = 0; i < fields.size(); i++) {
            Object value = row.get(i);
            if (value == null) continue;
            FieldSpec spec = fields.get(i);
            if (value instanceof String text && text.codePointCount(0, text.length()) > spec.maxLength
                    || value instanceof byte[] bytes && bytes.length > spec.maxLength) throw new IllegalArgumentException(errorCode);
            int nanos = switch (spec.field.type()) {
                case TIME -> ((LocalTime) value).getNano();
                case LOCAL_DATETIME -> ((LocalDateTime) value).getNano();
                case INSTANT -> ((Instant) value).getNano();
                default -> -1;
            };
            if (nanos >= 0) {
                int quantum = 1;
                for (int digits = spec.fractionalSecondPrecision; digits < 9; digits++) quantum *= 10;
                if (nanos % quantum != 0) throw new IllegalArgumentException(errorCode);
            }
        }
    }

    static List<JdbcBatchPlan.Mapping> mappings(List<FieldSpec> fields, SnapshotPlan.FrozenTable sink,
                                               ArrayNode mappings) throws IOException {
        return mappings(fields, sink, mappings, null);
    }

    static List<JdbcBatchPlan.Mapping> mappings(List<FieldSpec> fields, SnapshotPlan.FrozenTable sink,
                                               ArrayNode mappings, RejectFileOutputSnapshotPlan.AcceptedRows accepted) throws IOException {
        Map<String, FieldSpec> source = new LinkedHashMap<>();
        fields.forEach(spec -> source.put(spec.field.name(), spec));
        Set<String> targets = new HashSet<>();
        List<JdbcBatchPlan.Mapping> result = new ArrayList<>();
        for (JsonNode mapping : mappings) {
            WorkerJson.fields(mapping, "source", "target");
            String from = WorkerJson.identifier(mapping, "source", false);
            String to = WorkerJson.identifier(mapping, "target", false);
            FieldSpec spec = source.get(from);
            JsonNode dst = sink.columns.get(to);
            if (spec == null || dst == null || !targets.add(to) || dst.get("generated").booleanValue()
                    || dst.get("unsigned").booleanValue() || !SnapshotPlan.supported(dst, sink.jdbc.dialect())
                    || !spec.field.type().name().equals(dst.get("type").textValue())) throw WorkerJson.invalid();
            if (spec.field.nullable() && !dst.get("nullable").booleanValue()
                    && (accepted == null || !accepted.provesNonNull(from, to))) throw WorkerJson.invalid();
            int precision = dst.get("precision").intValue();
            int scale = dst.get("scale").intValue();
            switch (spec.field.type()) {
                case INT64 -> {
                    if (dst.get("sqlType").intValue() != Types.BIGINT) throw WorkerJson.invalid();
                }
                case DECIMAL -> {
                    if (scale < spec.field.scale() || (long) precision - scale < spec.field.precision() - spec.field.scale()) throw WorkerJson.invalid();
                }
                case STRING, BINARY -> {
                    if (precision <= 0 || spec.maxLength > precision) throw WorkerJson.invalid();
                }
                case TIME, LOCAL_DATETIME, INSTANT -> {
                    if (spec.fractionalSecondPrecision > SnapshotPlan.fractionalSecondPrecision(dst, sink.jdbc.dialect())) throw WorkerJson.invalid();
                }
                default -> { }
            }
            result.add(new JdbcBatchPlan.Mapping(from, to));
        }
        if (!targets.containsAll(sink.jdbc.primaryKey())) throw WorkerJson.invalid();
        for (Map.Entry<String, JsonNode> entry : sink.columns.entrySet()) {
            JsonNode column = entry.getValue();
            if (!targets.contains(entry.getKey()) && !column.get("nullable").booleanValue()
                    && !column.get("defaultPresent").booleanValue() && !column.get("autoIncrement").booleanValue()
                    && !column.get("generated").booleanValue()) throw WorkerJson.invalid();
        }
        return List.copyOf(result);
    }

    record Budgets(JdbcBudgets budgets, RecordJdbcPlan.WriteMode writeMode) { }

    static JdbcBudgets budgets(JsonNode budget, SnapshotPlan.FrozenTable sink, JsonNode config,
                               List<JdbcBatchPlan.Mapping> mappings) throws IOException {
        return budgetsAndMode(budget, sink, config, mappings).budgets();
    }

    static Budgets budgetsAndMode(JsonNode budget, SnapshotPlan.FrozenTable sink, JsonNode config,
                                  List<JdbcBatchPlan.Mapping> mappings) throws IOException {
        JdbcSinkContract.checkBudget(budget, sink, config, mappings);
        String mode = WorkerJson.text(budget, "writeMode", 16, false);
        RecordJdbcPlan.WriteMode writeMode = switch (mode) {
            case "INSERT" -> RecordJdbcPlan.WriteMode.INSERT;
            case "UPSERT" -> RecordJdbcPlan.WriteMode.UPSERT;
            case "DELETE_MARKED" -> RecordJdbcPlan.WriteMode.DELETE_MARKED;
            default -> throw WorkerJson.invalid();
        };
        String configuredMode = config.has("writeMode") ? WorkerJson.text(config, "writeMode", 16, false) : "INSERT";
        if (!WorkerJson.bindsConnection(budget, sink.connectionId)
                || !WorkerJson.identifier(budget, "schema", true).equals(WorkerJson.identifier(config, "schema", true))
                || !WorkerJson.identifier(budget, "table", false).equals(sink.jdbc.table())
                || !mode.equals(configuredMode)) throw WorkerJson.invalid();
        int batchSize = (int) WorkerJson.integer(budget, "batchSize", 1, 500);
        long maxRows = WorkerJson.integer(budget, "maxRows", 1, 100_000);
        int timeout = (int) WorkerJson.integer(budget, "timeoutSeconds", 1, 600);
        int maxValueBytes = (int) WorkerJson.integer(budget, "maxValueBytes", 1024, 1_048_576);
        if (batchSize != SnapshotPlan.optionalInteger(config, "batchSize", 200, 1, 500)
                || maxRows != SnapshotPlan.optionalInteger(config, "maxRows", 10_000, 1, 100_000)
                || timeout != SnapshotPlan.optionalInteger(config, "timeoutSeconds", 300, 1, 600)
                || maxValueBytes != SnapshotPlan.optionalInteger(config, "maxValueBytes", 65_536, 1024, 1_048_576)) throw WorkerJson.invalid();
        return new Budgets(new JdbcBudgets(batchSize, maxRows, timeout, maxValueBytes, 8L * 1024 * 1024, Math.min(batchSize, 200)), writeMode);
    }
}

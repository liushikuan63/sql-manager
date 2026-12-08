package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.file.TextValueCodec;
import com.sqlmanager.etl.connector.jdbc.JdbcBudgets;
import com.sqlmanager.etl.core.FieldDefinition;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.core.TypedRecord;
import com.sqlmanager.etl.core.ValueType;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Immutable, bounded, independently schema-checked operators. No serialized schema is trusted. */
final class TransformChain {
    private static final String INVALID = "TRANSFORM_INVALID";
    private static final String VALUE_INVALID = "TRANSFORM_VALUE_INVALID";
    private final List<RecordSnapshotSupport.FieldSpec> sourceSpecs;
    private final RecordSchema sourceSchema;
    private final List<BoundStage> stages;
    private final ArrayNode outputFields;
    private final int maxValueBytes;

    private TransformChain(List<RecordSnapshotSupport.FieldSpec> sourceSpecs, List<BoundStage> stages, int maxValueBytes) {
        this.sourceSpecs = List.copyOf(sourceSpecs);
        this.sourceSchema = RecordSnapshotSupport.schema(sourceSpecs);
        this.stages = List.copyOf(stages);
        this.outputFields = declarations(stages.getLast().stage().specs());
        this.maxValueBytes = maxValueBytes;
    }

    /** Internal quality entry; snapshot admission remains gated by an explicit future capability. */
    static TransformChain compileQuality(ArrayNode sourceFields, ArrayNode steps, int maxValueBytes) throws IOException {
        return compile(sourceFields, steps, maxValueBytes, true);
    }

    static TransformChain compile(ArrayNode sourceFields, ArrayNode steps, int maxValueBytes) throws IOException {
        return compile(sourceFields, steps, maxValueBytes, false);
    }

    private static TransformChain compile(ArrayNode sourceFields, ArrayNode steps, int maxValueBytes,
                                          boolean qualityEnabled) throws IOException {
        try {
            if (maxValueBytes < 1 || steps == null || steps.isEmpty() || steps.size() > 16) throw invalid();
            List<RecordSnapshotSupport.FieldSpec> source = fields(sourceFields);
            List<RecordSnapshotSupport.FieldSpec> current = source;
            List<BoundStage> compiled = new ArrayList<>();
            Set<String> ids = new HashSet<>();
            for (JsonNode step : steps) {
                WorkerJson.fields(step, "nodeId", "kind", "config", "inputFields", "outputFields");
                String nodeId = SnapshotPlan.nodeId(step, "nodeId");
                if (!ids.add(nodeId)) throw invalid();
                if (!current.equals(fields(WorkerJson.array(step, "inputFields", 1, 256)))) throw invalid();
                JsonNode config = WorkerJson.object(step, "config");
                String kind = WorkerJson.text(step, "kind", 32, false);
                Stage stage = switch (kind) {
                    case "MAP" -> map(current, config, maxValueBytes);
                    case "TYPE_CAST" -> cast(current, config);
                    case "NULL_POLICY" -> nullPolicy(current, config, maxValueBytes);
                    case "FILTER" -> filter(current, config, maxValueBytes);
                    case "STRING" -> string(current, config);
                    case "NUMBER" -> number(current, config);
                    case "TEXT" -> text(current, config, maxValueBytes);
                    case "DATE" -> date(current, config);
                    case "ASSERT" -> assertion(current, config, maxValueBytes, qualityEnabled);
                    default -> throw invalid();
                };
                if (!stage.specs().equals(fields(WorkerJson.array(step, "outputFields", 1, 256)))) throw invalid();
                compiled.add(new BoundStage(nodeId, kind, stage));
                current = stage.specs();
            }
            return new TransformChain(source, compiled, maxValueBytes);
        } catch (IOException | RuntimeException rejected) {
            // Core/Jackson diagnostics may contain field names or literal values.
            throw invalid();
        }
    }

    ArrayNode outputFields() { return outputFields.deepCopy(); }
    RecordSchema outputSchema() { return stages.getLast().stage().schema(); }
    List<RecordSnapshotSupport.FieldSpec> outputSpecs() { return stages.getLast().stage().specs(); }

    void registerMetrics(NodeMetrics metrics) {
        for (BoundStage stage : stages) metrics.register(stage.nodeId(), stage.kind());
    }

    TypedRecord apply(TypedRecord row) throws Exception {
        return apply(row, null);
    }

    TypedRecord apply(TypedRecord row, NodeMetrics metrics) throws Exception {
        if (stages.stream().anyMatch(bound -> bound.stage().assertion() != null)) throw valueInvalid();
        return apply(row, metrics, null);
    }

    private TypedRecord apply(TypedRecord row, NodeMetrics metrics, Execution execution) throws Exception {
        try {
            // The collector belongs to the execution, so reusing a compiled plan cannot leak counts across runs.
            if (metrics != null) registerMetrics(metrics);
            check(sourceSchema, sourceSpecs, row, maxValueBytes);
            TypedRecord current = row;
            for (int index = 0; index < stages.size(); index++) {
                BoundStage bound = stages.get(index);
                Stage stage = bound.stage();
                if (stage.assertion() != null) {
                    current = execution.assertRow(index, bound, current);
                    if (current == null) return null;
                    continue;
                }
                try {
                    current = stage.operator().apply(current);
                    if (current != null) check(stage.schema(), stage.specs(), current, maxValueBytes);
                } catch (RuntimeException rejected) {
                    if (metrics != null) metrics.record(bound.nodeId(), NodeMetrics.Outcome.REJECTED, 1,
                            new NodeMetrics.ErrorDetail(NodeMetrics.ErrorCode.TRANSFORM_VALUE_INVALID,
                                    rejected instanceof RuleFailure failure ? failure.ruleIndex : null,
                                    rejected instanceof RuleFailure failure ? failure.fieldIndex : null));
                    throw valueInvalid();
                }
                if (metrics != null) metrics.record(bound.nodeId(), current == null
                        ? NodeMetrics.Outcome.DROPPED : NodeMetrics.Outcome.OUTPUT, 1, null);
                if (current == null) return null;
            }
            return current;
        } catch (RuntimeException rejected) {
            throw valueInvalid();
        }
    }

    @FunctionalInterface
    interface Rejections {
        /** A bounded destination must accept the row before it can count as rejected. */
        void accept(String nodeId, int ruleIndex, Integer fieldIndex, TypedRecord row) throws Exception;
    }

    Execution execution(NodeMetrics metrics) { return new Execution(metrics, null); }
    Execution execution(NodeMetrics metrics, Rejections rejections) { return new Execution(metrics, rejections); }

    /** B5a only admits a single ASSERT with an exact, frozen rejection record declaration. */
    boolean matchesRejectDestination(String nodeId, int ruleIndex, Integer fieldIndex,
                                     List<RecordSnapshotSupport.FieldSpec> fields) {
        if (stages.size() != 1 || ruleIndex != 0 || !sourceSpecs.equals(fields)) return false;
        BoundStage bound = stages.getFirst();
        AssertionRule rule = bound.stage().assertion();
        return bound.nodeId().equals(nodeId) && rule != null
                && rule.policy().action() == AssertionQualityPolicy.Action.REJECT
                && java.util.Objects.equals(rule.fieldIndex(), fieldIndex);
    }

    /** Single-use run state. The source lifecycle gate owns callback/thread admission. */
    final class Execution {
        private final NodeMetrics metrics;
        private final Rejections rejections;
        private final long[] inputs = new long[stages.size()];
        private final long[] failures = new long[stages.size()];
        private boolean finished, failed;

        private Execution(NodeMetrics metrics, Rejections rejections) {
            this.metrics = metrics;
            this.rejections = rejections;
            if (metrics != null) registerMetrics(metrics);
        }

        TypedRecord apply(TypedRecord row) throws Exception {
            if (finished || failed) throw new IllegalStateException("QUALITY_STATE_INVALID");
            try { return TransformChain.this.apply(row, metrics, this); }
            catch (Exception | Error failure) { failed = true; throw failure; }
        }

        private TypedRecord assertRow(int index, BoundStage bound, TypedRecord row) throws Exception {
            AssertionRule rule = bound.stage().assertion();
            if (inputs[index] == Long.MAX_VALUE) throw new IOException("QUALITY_COUNT_OVERFLOW");
            boolean violation = rule.predicate().test(row) != Truth.TRUE;
            inputs[index]++;
            if (!violation) {
                if (metrics != null) metrics.record(bound.nodeId(), NodeMetrics.Outcome.OUTPUT, 1, null);
                return row;
            }
            failures[index]++;
            NodeMetrics.ErrorDetail detail = new NodeMetrics.ErrorDetail(NodeMetrics.ErrorCode.TRANSFORM_VALUE_INVALID,
                    0, rule.fieldIndex());
            switch (rule.policy().action()) {
                case WARN -> {
                    if (metrics != null) {
                        metrics.record(bound.nodeId(), NodeMetrics.Outcome.OUTPUT, 1, null);
                        metrics.log(detail.code(), bound.nodeId(), detail.ruleIndex(), detail.fieldIndex());
                    }
                    return row;
                }
                case DROP -> {
                    if (metrics != null) {
                        metrics.record(bound.nodeId(), NodeMetrics.Outcome.DROPPED, 1, null);
                        metrics.log(detail.code(), bound.nodeId(), detail.ruleIndex(), detail.fieldIndex());
                    }
                    return null;
                }
                case REJECT -> {
                    // No output destination means failure, never a silent DROP or a fake artifact.
                    if (metrics != null) metrics.input(bound.nodeId(), 1);
                    if (rejections == null) throw new IOException("QUALITY_REJECT_UNAVAILABLE");
                    rejections.accept(bound.nodeId(), 0, rule.fieldIndex(), row);
                    if (metrics != null) metrics.complete(bound.nodeId(), NodeMetrics.Outcome.REJECTED, 1, detail);
                    return null;
                }
                default -> throw new IllegalStateException("QUALITY_STATE_INVALID");
            }
        }

        void finish() {
            if (finished || failed) throw new IllegalStateException("QUALITY_STATE_INVALID");
            finished = true;
            // Every node uses its own full input denominator, including FALSE and UNKNOWN rows.
            for (int index = 0; index < stages.size(); index++) {
                BoundStage bound = stages.get(index);
                AssertionRule rule = bound.stage().assertion();
                if (rule != null && rule.policy().exceeded(inputs[index], failures[index])) {
                    if (metrics != null) metrics.log(NodeMetrics.ErrorCode.TRANSFORM_VALUE_INVALID,
                            bound.nodeId(), 0, rule.fieldIndex());
                    throw new IllegalArgumentException("QUALITY_THRESHOLD_EXCEEDED");
                }
            }
        }
    }

    private static List<RecordSnapshotSupport.FieldSpec> fields(ArrayNode declarations) throws IOException {
        if (declarations == null || declarations.isEmpty() || declarations.size() > 256) throw invalid();
        return RecordSnapshotSupport.fields(declarations);
    }

    private static Stage map(List<RecordSnapshotSupport.FieldSpec> input, JsonNode config, int budget) throws IOException {
        WorkerJson.fields(config, "mappings");
        ArrayNode mappings = WorkerJson.array(config, "mappings", 1, 256);
        RecordSchema schema = RecordSnapshotSupport.schema(input);
        int[] indexes = new int[mappings.size()];
        List<RecordSnapshotSupport.FieldSpec> output = new ArrayList<>();
        Set<String> targets = new HashSet<>();
        for (int i = 0; i < mappings.size(); i++) {
            JsonNode mapping = mappings.get(i);
            WorkerJson.fields(mapping, "source", "target");
            indexes[i] = schema.indexOf(WorkerJson.identifier(mapping, "source", false));
            String target = WorkerJson.identifier(mapping, "target", false);
            if (!targets.add(target)) throw invalid();
            RecordSnapshotSupport.FieldSpec spec = input.get(indexes[i]);
            FieldDefinition from = spec.field();
            output.add(new RecordSnapshotSupport.FieldSpec(new FieldDefinition(target, from.type(), from.nullable(),
                    from.precision(), from.scale()), spec.maxLength(), spec.fractionalSecondPrecision()));
        }
        RecordSchema result = RecordSnapshotSupport.schema(output);
        return new Stage(result, output, row -> {
            long[] sizes = new long[input.size()];
            Arrays.fill(sizes, -1);
            long bytes = 0;
            for (int index : indexes) {
                if (sizes[index] < 0) sizes[index] = valueBytes(row.get(index), budget);
                bytes += sizes[index];
                if (bytes > JdbcBudgets.DEFAULT_BATCH_BYTES) throw valueInvalid();
            }
            List<Object> values = new ArrayList<>(indexes.length);
            for (int index : indexes) values.add(row.get(index));
            // TypedRecord clones binary on ingress and on every accessor.
            return new TypedRecord(result, values);
        });
    }

    private static Stage string(List<RecordSnapshotSupport.FieldSpec> input, JsonNode config) throws IOException {
        WorkerJson.fields(config, "fields");
        ArrayNode operations = WorkerJson.array(config, "fields", 1, 256);
        RecordSchema schema = RecordSnapshotSupport.schema(input);
        int[] indexes = new int[operations.size()];
        String[] actions = new String[operations.size()];
        Set<String> names = new HashSet<>();
        for (int i = 0; i < operations.size(); i++) {
            JsonNode operation = operations.get(i);
            WorkerJson.fields(operation, "name", "action");
            String name = WorkerJson.identifier(operation, "name", false);
            if (!names.add(name)) throw invalid();
            indexes[i] = schema.indexOf(name);
            if (input.get(indexes[i]).field().type() != ValueType.STRING) throw invalid();
            actions[i] = WorkerJson.text(operation, "action", 16, false);
            if (!Set.of("TRIM", "LOWER", "UPPER").contains(actions[i])) throw invalid();
        }
        return new Stage(schema, input, row -> {
            List<Object> values = new ArrayList<>(row.values());
            for (int i = 0; i < indexes.length; i++) {
                String value = (String) row.get(indexes[i]);
                if (value == null) continue;
                String transformed = switch (actions[i]) {
                    case "TRIM" -> value.strip();
                    case "LOWER" -> value.toLowerCase(Locale.ROOT);
                    case "UPPER" -> value.toUpperCase(Locale.ROOT);
                    default -> throw valueInvalid();
                };
                values.set(indexes[i], transformed);
            }
            return new TypedRecord(schema, values);
        });
    }

    private static Stage number(List<RecordSnapshotSupport.FieldSpec> input, JsonNode config) throws IOException {
        WorkerJson.fields(config, "fields");
        ArrayNode operations = WorkerJson.array(config, "fields", 1, 256);
        RecordSchema schema = RecordSnapshotSupport.schema(input);
        int[] indexes = new int[operations.size()];
        String[] actions = new String[operations.size()];
        BigDecimal[] operands = new BigDecimal[operations.size()];
        RoundingMode[] rounding = new RoundingMode[operations.size()];
        Set<String> names = new HashSet<>();
        for (int i = 0; i < operations.size(); i++) {
            JsonNode operation = operations.get(i);
            String action = WorkerJson.text(operation, "action", 16, false);
            boolean binary = Set.of("ADD", "SUBTRACT", "MULTIPLY", "DIVIDE").contains(action);
            if (!binary && !Set.of("ABS", "NEGATE").contains(action)) throw invalid();
            if (binary) WorkerJson.fields(operation, "name", "action", "operand", "roundingMode");
            else WorkerJson.fields(operation, "name", "action", "roundingMode");
            String name = WorkerJson.identifier(operation, "name", false);
            if (!names.add(name)) throw invalid();
            indexes[i] = schema.indexOf(name);
            ValueType type = input.get(indexes[i]).field().type();
            if (type != ValueType.INT64 && type != ValueType.DECIMAL) throw invalid();
            actions[i] = action;
            rounding[i] = RoundingMode.valueOf(WorkerJson.text(operation, "roundingMode", 16, false));
            if (binary) {
                String operand = WorkerJson.text(operation, "operand", 128, false);
                if (!operand.matches("-?(0|[1-9][0-9]*)(\\.[0-9]+)?")) throw invalid();
                operands[i] = new BigDecimal(operand);
                if (action.equals("DIVIDE") && operands[i].signum() == 0) throw invalid();
            }
        }
        return new Stage(schema, input, row -> {
            List<Object> values = new ArrayList<>(row.values());
            for (int i = 0; i < indexes.length; i++) {
                int index = indexes[i];
                try {
                    Object value = row.get(index);
                    if (value == null) continue;
                    FieldDefinition field = input.get(index).field();
                    int scale = field.type() == ValueType.INT64 ? 0 : field.scale();
                    BigDecimal decimal = value instanceof Long integer ? BigDecimal.valueOf(integer) : (BigDecimal) value;
                    // TypedRecord bounds nonzero precision/scale. Normalize zero before any arithmetic:
                    // its legal Integer.MIN_VALUE scale must never request an unbounded power of ten.
                    if (decimal.signum() == 0) decimal = BigDecimal.ZERO;
                    BigDecimal result = switch (actions[i]) {
                        case "ADD" -> decimal.add(operands[i]);
                        case "SUBTRACT" -> decimal.subtract(operands[i]);
                        case "MULTIPLY" -> decimal.multiply(operands[i]);
                        case "DIVIDE" -> decimal.divide(operands[i], scale, rounding[i]);
                        case "ABS" -> decimal.abs();
                        case "NEGATE" -> decimal.negate();
                        default -> throw valueInvalid();
                    };
                    result = result.setScale(scale, rounding[i]);
                    values.set(index, field.type() == ValueType.INT64 ? result.longValueExact() : result);
                } catch (RuntimeException rejected) { throw new RuleFailure(i, index); }
            }
            // TypedRecord enforces DECIMAL precision/scale; apply checks every stage's byte budgets.
            return new TypedRecord(schema, values);
        });
    }

    private static Stage text(List<RecordSnapshotSupport.FieldSpec> input, JsonNode config, int budget) throws IOException {
        WorkerJson.fields(config, "fields");
        ArrayNode operations = WorkerJson.array(config, "fields", 1, 256);
        RecordSchema schema = RecordSnapshotSupport.schema(input);
        int[] indexes = new int[operations.size()];
        List<JsonNode> rules = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (int i = 0; i < operations.size(); i++) {
            JsonNode rule = operations.get(i);
            String name = WorkerJson.identifier(rule, "name", false);
            if (!names.add(name)) throw invalid();
            indexes[i] = schema.indexOf(name);
            if (input.get(indexes[i]).field().type() != ValueType.STRING) throw invalid();
            switch (WorkerJson.text(rule, "action", 16, false)) {
                case "TRIM", "LOWER", "UPPER", "LTRIM", "RTRIM" -> WorkerJson.fields(rule, "name", "action");
                case "REPLACE" -> {
                    WorkerJson.fields(rule, "name", "action", "search", "replacement");
                    if (WorkerJson.text(rule, "search", 1024, true).isEmpty()) throw invalid();
                    WorkerJson.text(rule, "replacement", 1024, true);
                }
                case "PREFIX", "SUFFIX" -> {
                    WorkerJson.fields(rule, "name", "action", "value");
                    WorkerJson.text(rule, "value", 1024, true);
                }
                case "SUBSTRING" -> {
                    WorkerJson.fields(rule, "name", "action", "start", "length");
                    WorkerJson.integer(rule, "start", 0, 1_048_576);
                    WorkerJson.integer(rule, "length", 0, 1_048_576);
                }
                default -> throw invalid();
            }
            rules.add(rule.deepCopy());
        }
        return new Stage(schema, input, row -> {
            List<Object> values = new ArrayList<>(row.values());
            for (int i = 0; i < indexes.length; i++) {
                try {
                    String value = (String) row.get(indexes[i]);
                    if (value != null) values.set(indexes[i], textValue(value, rules.get(i), budget));
                } catch (RuntimeException rejected) { throw new RuleFailure(i, indexes[i]); }
            }
            return new TypedRecord(schema, values);
        });
    }

    private static String textValue(String value, JsonNode rule, int budget) {
        return switch (rule.get("action").textValue()) {
            case "TRIM" -> value.strip();
            case "LOWER" -> value.toLowerCase(Locale.ROOT);
            case "UPPER" -> value.toUpperCase(Locale.ROOT);
            case "LTRIM" -> value.stripLeading();
            case "RTRIM" -> value.stripTrailing();
            case "PREFIX", "SUFFIX" -> {
                String affix = rule.get("value").textValue();
                if ((long) value.length() + affix.length() > budget) throw valueInvalid();
                yield rule.get("action").textValue().equals("PREFIX") ? affix + value : value + affix;
            }
            case "REPLACE" -> {
                String search = rule.get("search").textValue();
                String replacement = rule.get("replacement").textValue();
                long length = value.length();
                int index = value.indexOf(search);
                while (index >= 0) {
                    length += replacement.length() - search.length();
                    if (length > budget) throw valueInvalid();
                    index = value.indexOf(search, index + search.length());
                }
                yield value.replace(search, replacement);
            }
            case "SUBSTRING" -> {
                int count = value.codePointCount(0, value.length());
                int start = Math.min(count, rule.get("start").intValue());
                int end = (int) Math.min(count, (long) start + rule.get("length").intValue());
                yield value.substring(value.offsetByCodePoints(0, start), value.offsetByCodePoints(0, end));
            }
            default -> throw valueInvalid();
        };
    }

    private static Stage date(List<RecordSnapshotSupport.FieldSpec> input, JsonNode config) throws IOException {
        WorkerJson.fields(config, "fields");
        ArrayNode operations = WorkerJson.array(config, "fields", 1, 256);
        RecordSchema schema = RecordSnapshotSupport.schema(input);
        int[] indexes = new int[operations.size()];
        List<JsonNode> rules = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (int i = 0; i < operations.size(); i++) {
            JsonNode rule = operations.get(i);
            String name = WorkerJson.identifier(rule, "name", false);
            if (!names.add(name)) throw invalid();
            indexes[i] = schema.indexOf(name);
            ValueType type = input.get(indexes[i]).field().type();
            if (!Set.of(ValueType.DATE, ValueType.TIME, ValueType.LOCAL_DATETIME, ValueType.INSTANT).contains(type)) throw invalid();
            String action = WorkerJson.text(rule, "action", 16, false);
            if ("ADD".equals(action)) {
                WorkerJson.fields(rule, "name", "action", "unit", "amount");
                WorkerJson.integer(rule, "amount", -366_000, 366_000);
            } else if ("TRUNCATE".equals(action)) WorkerJson.fields(rule, "name", "action", "unit");
            else throw invalid();
            String unit = WorkerJson.text(rule, "unit", 16, false);
            if (!Set.of("YEARS", "MONTHS", "DAYS", "HOURS", "MINUTES", "SECONDS").contains(unit)
                    || type == ValueType.DATE && !Set.of("YEARS", "MONTHS", "DAYS").contains(unit)
                    || type == ValueType.TIME && !Set.of("HOURS", "MINUTES", "SECONDS").contains(unit)) throw invalid();
            rules.add(rule.deepCopy());
        }
        return new Stage(schema, input, row -> {
            List<Object> values = new ArrayList<>(row.values());
            for (int i = 0; i < indexes.length; i++) {
                try {
                    Object value = row.get(indexes[i]);
                    if (value != null) values.set(indexes[i], dateValue(value, rules.get(i)));
                } catch (RuntimeException rejected) { throw new RuleFailure(i, indexes[i]); }
            }
            return new TypedRecord(schema, values);
        });
    }

    private static Object dateValue(Object value, JsonNode rule) {
        boolean add = "ADD".equals(rule.get("action").textValue());
        String unit = rule.get("unit").textValue();
        if (add && rule.get("amount").longValue() == 0) return value;
        // Duration units retain Instant's full range. Calendar units use the UTC calendar.
        if (value instanceof Instant instant && !Set.of("YEARS", "MONTHS").contains(unit)) {
            ChronoUnit durationUnit = ChronoUnit.valueOf(unit);
            return add ? instant.plus(rule.get("amount").longValue(), durationUnit) : instant.truncatedTo(durationUnit);
        }
        LocalDateTime dateTime = switch (value) {
            case LocalDate date -> date.atStartOfDay();
            case LocalTime time -> LocalDate.of(1970, 1, 1).atTime(time);
            case LocalDateTime local -> local;
            case Instant instant -> LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
            default -> throw valueInvalid();
        };
        LocalDateTime result = add
                ? dateTime.plus(rule.get("amount").longValue(), ChronoUnit.valueOf(unit))
                : switch (unit) {
                    case "YEARS" -> dateTime.withDayOfYear(1).toLocalDate().atStartOfDay();
                    case "MONTHS" -> dateTime.withDayOfMonth(1).toLocalDate().atStartOfDay();
                    default -> dateTime.truncatedTo(ChronoUnit.valueOf(unit));
                };
        return switch (value) {
            case LocalDate ignored -> result.toLocalDate();
            case LocalTime ignored -> result.toLocalTime();
            case Instant ignored -> result.toInstant(ZoneOffset.UTC);
            default -> result;
        };
    }

    private static Stage assertion(List<RecordSnapshotSupport.FieldSpec> input, JsonNode config, int budget,
                                   boolean qualityEnabled) throws IOException {
        if (qualityEnabled) WorkerJson.allowed(config, "predicate", "quality");
        else WorkerJson.fields(config, "predicate");
        Predicate predicate = predicate(config.get("predicate"), input, budget, 1, new int[1]);
        JsonNode field = config.get("predicate").get("field");
        Integer fieldIndex = field == null ? null : RecordSnapshotSupport.schema(input).indexOf(field.textValue());
        if (config.has("quality")) {
            AssertionQualityPolicy policy = AssertionQualityPolicy.parse(config);
            return new Stage(RecordSnapshotSupport.schema(input), input, row -> row,
                    new AssertionRule(predicate, policy, fieldIndex));
        }
        return new Stage(RecordSnapshotSupport.schema(input), input, row -> {
            if (predicate.test(row) != Truth.TRUE) throw new RuleFailure(0, fieldIndex);
            return row;
        });
    }

    private static Stage cast(List<RecordSnapshotSupport.FieldSpec> input, JsonNode config) throws IOException {
        WorkerJson.fields(config, "fields");
        List<RecordSnapshotSupport.FieldSpec> casts = fields(WorkerJson.array(config, "fields", 1, 256));
        RecordSchema schema = RecordSnapshotSupport.schema(input);
        List<RecordSnapshotSupport.FieldSpec> output = new ArrayList<>(input);
        int[] indexes = new int[casts.size()];
        for (int i = 0; i < casts.size(); i++) {
            FieldDefinition target = casts.get(i).field();
            int index = schema.indexOf(target.name());
            FieldDefinition from = input.get(index).field();
            if (from.nullable() != target.nullable() || !castAllowed(from.type(), target.type())) throw invalid();
            indexes[i] = index;
            output.set(index, casts.get(i));
        }
        RecordSchema result = RecordSnapshotSupport.schema(output);
        return new Stage(result, output, row -> {
            List<Object> values = new ArrayList<>(row.values());
            for (int i = 0; i < indexes.length; i++) {
                int index = indexes[i];
                try {
                    values.set(index, convert(input.get(index).field(), casts.get(i).field(), row.get(index)));
                } catch (RuntimeException rejected) { throw new RuleFailure(i, index); }
            }
            return new TypedRecord(result, values);
        });
    }

    private static boolean castAllowed(ValueType from, ValueType to) {
        return from == to || from == ValueType.STRING || to == ValueType.STRING
                || from == ValueType.INT64 && to == ValueType.DECIMAL
                || from == ValueType.DECIMAL && to == ValueType.INT64;
    }

    private static Object convert(FieldDefinition from, FieldDefinition to, Object value) {
        if (value == null) return null;
        if (from.type() == ValueType.STRING && to.type() != ValueType.STRING) {
            // In particular, STRING -> DECIMAL must retain codec scale strictness.
            return TextValueCodec.parse(to, (String) value);
        }
        if (from.type() != ValueType.STRING && to.type() == ValueType.STRING) {
            return TextValueCodec.format(from, value);
        }
        if (from.type() == ValueType.DECIMAL && to.type() == ValueType.INT64) {
            BigDecimal decimal = (BigDecimal) value;
            return (decimal.signum() == 0 ? BigDecimal.ZERO : decimal).longValueExact();
        }
        if (to.type() == ValueType.DECIMAL) {
            BigDecimal decimal = from.type() == ValueType.INT64 ? BigDecimal.valueOf((Long) value) : (BigDecimal) value;
            // Avoid expanding a zero with scale == Integer.MIN_VALUE before bounded rescaling.
            if (decimal.signum() == 0) decimal = BigDecimal.ZERO;
            return decimal.setScale(to.scale(), RoundingMode.UNNECESSARY);
        }
        return value;
    }

    private static Stage nullPolicy(List<RecordSnapshotSupport.FieldSpec> input, JsonNode config, int budget) throws IOException {
        WorkerJson.fields(config, "fields");
        ArrayNode policies = WorkerJson.array(config, "fields", 1, 256);
        RecordSchema schema = RecordSnapshotSupport.schema(input);
        List<RecordSnapshotSupport.FieldSpec> output = new ArrayList<>(input);
        int[] indexes = new int[policies.size()];
        Object[] defaults = new Object[policies.size()];
        boolean[] fail = new boolean[policies.size()];
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < policies.size(); i++) {
            JsonNode policy = policies.get(i);
            String action = WorkerJson.text(policy, "action", 16, false);
            if (action.equals("FAIL")) {
                WorkerJson.fields(policy, "name", "action");
                fail[i] = true;
            } else if (action.equals("DEFAULT")) {
                WorkerJson.fields(policy, "name", "action", "value");
            } else throw invalid();
            String name = WorkerJson.identifier(policy, "name", false);
            if (!seen.add(name)) throw invalid();
            int index = schema.indexOf(name);
            indexes[i] = index;
            RecordSnapshotSupport.FieldSpec spec = input.get(index);
            if (!fail[i]) defaults[i] = literal(spec, policy.get("value"), budget);
            FieldDefinition field = spec.field();
            output.set(index, new RecordSnapshotSupport.FieldSpec(new FieldDefinition(name, field.type(), false,
                    field.precision(), field.scale()), spec.maxLength(), spec.fractionalSecondPrecision()));
        }
        RecordSchema result = RecordSnapshotSupport.schema(output);
        return new Stage(result, output, row -> {
            List<Object> values = new ArrayList<>(row.values());
            for (int i = 0; i < indexes.length; i++) {
                if (values.get(indexes[i]) == null) {
                    if (fail[i]) throw new RuleFailure(i, indexes[i]);
                    values.set(indexes[i], defaults[i]);
                }
            }
            return new TypedRecord(result, values);
        });
    }

    private static Stage filter(List<RecordSnapshotSupport.FieldSpec> input, JsonNode config, int budget) throws IOException {
        WorkerJson.fields(config, "predicate");
        Predicate predicate = predicate(config.get("predicate"), input, budget, 1, new int[1]);
        return new Stage(RecordSnapshotSupport.schema(input), input,
                row -> predicate.test(row) == Truth.TRUE ? row : null);
    }

    private static Predicate predicate(JsonNode node, List<RecordSnapshotSupport.FieldSpec> fields, int budget,
                                       int depth, int[] count) throws IOException {
        if (depth > 8 || ++count[0] > 128) throw invalid();
        String op = WorkerJson.text(node, "op", 16, false);
        if (op.equals("AND") || op.equals("OR")) {
            WorkerJson.fields(node, "op", "args");
            List<Predicate> children = new ArrayList<>();
            for (JsonNode child : WorkerJson.array(node, "args", 2, 16)) {
                children.add(predicate(child, fields, budget, depth + 1, count));
            }
            return row -> {
                Truth result = op.equals("AND") ? Truth.TRUE : Truth.FALSE;
                for (Predicate child : children) {
                    Truth next = child.test(row);
                    if (op.equals("AND")) {
                        if (next == Truth.FALSE) return Truth.FALSE;
                        if (next == Truth.UNKNOWN) result = Truth.UNKNOWN;
                    } else {
                        if (next == Truth.TRUE) return Truth.TRUE;
                        if (next == Truth.UNKNOWN) result = Truth.UNKNOWN;
                    }
                }
                return result;
            };
        }
        if (op.equals("NOT")) {
            WorkerJson.fields(node, "op", "arg");
            Predicate child = predicate(node.get("arg"), fields, budget, depth + 1, count);
            return row -> switch (child.test(row)) {
                case TRUE -> Truth.FALSE;
                case FALSE -> Truth.TRUE;
                case UNKNOWN -> Truth.UNKNOWN;
            };
        }
        if (op.equals("IS_NULL") || op.equals("IS_NOT_NULL")) {
            WorkerJson.fields(node, "op", "field");
            int index = RecordSnapshotSupport.schema(fields).indexOf(WorkerJson.identifier(node, "field", false));
            return row -> (row.get(index) == null) == op.equals("IS_NULL") ? Truth.TRUE : Truth.FALSE;
        }
        if (!Set.of("EQ", "NE", "LT", "LE", "GT", "GE").contains(op)) throw invalid();
        WorkerJson.fields(node, "op", "field", "value");
        int index = RecordSnapshotSupport.schema(fields).indexOf(WorkerJson.identifier(node, "field", false));
        RecordSnapshotSupport.FieldSpec spec = fields.get(index);
        ValueType type = spec.field().type();
        if ((type == ValueType.BOOLEAN || type == ValueType.BINARY) && !op.equals("EQ") && !op.equals("NE")) throw invalid();
        Object value = literal(spec, node.get("value"), budget);
        return row -> {
            Object actual = row.get(index);
            if (actual == null) return Truth.UNKNOWN;
            int comparison = compare(type, actual, value);
            boolean matches = switch (op) {
                case "EQ" -> comparison == 0;
                case "NE" -> comparison != 0;
                case "LT" -> comparison < 0;
                case "LE" -> comparison <= 0;
                case "GT" -> comparison > 0;
                case "GE" -> comparison >= 0;
                default -> throw valueInvalid();
            };
            return matches ? Truth.TRUE : Truth.FALSE;
        };
    }

    private static Object literal(RecordSnapshotSupport.FieldSpec spec, JsonNode node, int budget) throws IOException {
        if (node == null || node.isNull() || !node.isValueNode()
                || node.isTextual() && node.textValue().length() > 4096) throw invalid();
        Object value = switch (spec.field().type()) {
            case INT64 -> {
                if (!node.isIntegralNumber() || !node.canConvertToLong()) throw invalid();
                yield node.longValue();
            }
            case DECIMAL -> {
                if (!node.isNumber()) throw invalid();
                yield node.decimalValue();
            }
            case BOOLEAN -> {
                if (!node.isBoolean()) throw invalid();
                yield node.booleanValue();
            }
            default -> {
                if (!node.isTextual()) throw invalid();
                yield TextValueCodec.parse(spec.field(), node.textValue());
            }
        };
        List<RecordSnapshotSupport.FieldSpec> single = List.of(spec);
        RecordSchema schema = RecordSnapshotSupport.schema(single);
        check(schema, single, new TypedRecord(schema, List.of(value)), budget);
        return value;
    }

    private static int compare(ValueType type, Object left, Object right) {
        return switch (type) {
            case BOOLEAN -> Boolean.compare((Boolean) left, (Boolean) right);
            case BINARY -> Arrays.equals((byte[]) left, (byte[]) right) ? 0 : 1;
            case INT64 -> Long.compare((Long) left, (Long) right);
            case DECIMAL -> ((BigDecimal) left).compareTo((BigDecimal) right);
            case STRING -> compareCodePoints((String) left, (String) right);
            case DATE -> ((LocalDate) left).compareTo((LocalDate) right);
            case TIME -> ((LocalTime) left).compareTo((LocalTime) right);
            case LOCAL_DATETIME -> ((LocalDateTime) left).compareTo((LocalDateTime) right);
            case INSTANT -> ((Instant) left).compareTo((Instant) right);
        };
    }

    private static int compareCodePoints(String left, String right) {
        int i = 0, j = 0;
        while (i < left.length() && j < right.length()) {
            int a = left.codePointAt(i), b = right.codePointAt(j);
            if (a != b) return Integer.compare(a, b);
            i += Character.charCount(a);
            j += Character.charCount(b);
        }
        return Integer.compare(left.length() - i, right.length() - j);
    }

    static long check(RecordSchema schema, List<RecordSnapshotSupport.FieldSpec> specs, TypedRecord row, int budget) {
        RecordSnapshotSupport.checkRow(schema, specs, row, VALUE_INVALID);
        long bytes = 0;
        for (int i = 0; i < row.size(); i++) {
            bytes += valueBytes(row.get(i), budget);
            if (bytes > JdbcBudgets.DEFAULT_BATCH_BYTES) throw valueInvalid();
        }
        return bytes;
    }

    private static long valueBytes(Object value, int budget) {
        long bytes = switch (value) {
            case null -> 0;
            case String text -> utf8Bytes(text, budget);
            case byte[] binary -> binary.length;
            case BigDecimal number -> decimalBytes(number);
            case Boolean ignored -> 1;
            case Long ignored -> 8;
            case LocalDate ignored -> 4;
            case LocalTime ignored -> 8;
            case LocalDateTime ignored -> 12;
            case Instant ignored -> 12;
            default -> throw valueInvalid();
        };
        if (bytes > budget) throw valueInvalid();
        return bytes;
    }

    private static long utf8Bytes(String text, int budget) {
        long bytes = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (++i >= text.length() || !Character.isLowSurrogate(text.charAt(i))) throw valueInvalid();
                bytes += 4;
            } else if (Character.isLowSurrogate(c)) throw valueInvalid();
            else bytes += c <= 0x7f ? 1 : c <= 0x7ff ? 2 : 3;
            if (bytes > budget) throw valueInvalid();
        }
        return bytes;
    }

    private static long decimalBytes(BigDecimal value) {
        long scale = value.scale(), precision = value.precision();
        if (value.signum() == 0) return scale <= 0 ? 1 : scale + 2;
        long magnitude = scale <= 0 ? precision - scale : precision > scale ? precision + 1 : scale + 2;
        return magnitude + (value.signum() < 0 ? 1 : 0);
    }

    private static ArrayNode declarations(List<RecordSnapshotSupport.FieldSpec> specs) {
        ArrayNode result = WorkerJson.JSON.createArrayNode();
        for (RecordSnapshotSupport.FieldSpec spec : specs) {
            FieldDefinition field = spec.field();
            ObjectNode node = result.addObject().put("name", field.name()).put("type", field.type().name())
                    .put("nullable", field.nullable());
            switch (field.type()) {
                case DECIMAL -> node.put("precision", field.precision()).put("scale", field.scale());
                case STRING, BINARY -> node.put("maxLength", spec.maxLength());
                case TIME, LOCAL_DATETIME, INSTANT -> node.put("fractionalSecondPrecision", spec.fractionalSecondPrecision());
                default -> { }
            }
        }
        return result;
    }

    @FunctionalInterface private interface Operator { TypedRecord apply(TypedRecord row); }
    @FunctionalInterface private interface Predicate { Truth test(TypedRecord row); }
    private enum Truth { TRUE, FALSE, UNKNOWN }
    private record AssertionRule(Predicate predicate, AssertionQualityPolicy policy, Integer fieldIndex) { }
    private record Stage(RecordSchema schema, List<RecordSnapshotSupport.FieldSpec> specs, Operator operator,
                         AssertionRule assertion) {
        private Stage { specs = List.copyOf(specs); }
        private Stage(RecordSchema schema, List<RecordSnapshotSupport.FieldSpec> specs, Operator operator) {
            this(schema, specs, operator, null);
        }
    }
    private record BoundStage(String nodeId, String kind, Stage stage) { }
    /** Numeric attribution only; never retain the operator exception or its potentially sensitive message. */
    private static final class RuleFailure extends RuntimeException {
        final int ruleIndex;
        final Integer fieldIndex;
        RuleFailure(int ruleIndex, Integer fieldIndex) {
            super(VALUE_INVALID, null, false, false);
            this.ruleIndex = ruleIndex;
            this.fieldIndex = fieldIndex;
        }
    }
    private static IOException invalid() { return new IOException(INVALID); }
    private static IllegalArgumentException valueInvalid() { return new IllegalArgumentException(VALUE_INVALID); }
}

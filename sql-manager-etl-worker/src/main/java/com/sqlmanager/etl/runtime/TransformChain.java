package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.file.TextValueCodec;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.connector.jdbc.JdbcBudgets;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.connector.jdbc.StateLimitExceeded;
import com.sqlmanager.etl.core.FieldDefinition;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.core.TypedRecord;
import com.sqlmanager.etl.core.ValueType;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.MathContext;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Immutable, bounded, independently schema-checked operators. No serialized schema is trusted. */
final class TransformChain {
    private static final String INVALID = "TRANSFORM_INVALID";
    private static final String VALUE_INVALID = "TRANSFORM_VALUE_INVALID";
    private static final String STATE_PIPELINE_REQUIRED = "STATE_PIPELINE_REQUIRED";
    private static final int MAX_SORT_ROWS = 100_000;
    private static final int MAX_STATE_BYTES = 67_108_864;
    private final List<RecordSnapshotSupport.FieldSpec> sourceSpecs;
    private final RecordSchema sourceSchema;
    private final List<BoundStage> stages;
    private final ArrayNode outputFields;
    private final int maxValueBytes;
    private final boolean stateful;

    private TransformChain(List<RecordSnapshotSupport.FieldSpec> sourceSpecs, List<BoundStage> stages, int maxValueBytes) {
        this.sourceSpecs = List.copyOf(sourceSpecs);
        this.sourceSchema = RecordSnapshotSupport.schema(sourceSpecs);
        this.stages = List.copyOf(stages);
        this.outputFields = declarations(stages.getLast().stage().specs());
        this.maxValueBytes = maxValueBytes;
        this.stateful = stages.stream().anyMatch(bound -> bound.stage().stateful() != null);
    }

    /** Internal quality entry; snapshot admission remains gated by an explicit future capability. */
    static TransformChain compileQuality(ArrayNode sourceFields, ArrayNode steps, int maxValueBytes) throws IOException {
        return compile(sourceFields, steps, maxValueBytes, true, false);
    }

    /** Quality plus buffered operators (SORT / DEDUP / GROUP_BY); only the stateful capability admits this. */
    static TransformChain compileQuality(ArrayNode sourceFields, ArrayNode steps, int maxValueBytes,
                                         boolean statefulEnabled) throws IOException {
        return compile(sourceFields, steps, maxValueBytes, true, statefulEnabled);
    }

    static TransformChain compile(ArrayNode sourceFields, ArrayNode steps, int maxValueBytes) throws IOException {
        return compile(sourceFields, steps, maxValueBytes, false, false);
    }

    /** Row-by-row capabilities stay state-free; only the stateful capability may compile buffered stages. */
    static TransformChain compile(ArrayNode sourceFields, ArrayNode steps, int maxValueBytes,
                                  boolean statefulEnabled) throws IOException {
        return compile(sourceFields, steps, maxValueBytes, false, statefulEnabled);
    }

    private static TransformChain compile(ArrayNode sourceFields, ArrayNode steps, int maxValueBytes,
                                          boolean qualityEnabled, boolean statefulEnabled) throws IOException {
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
                    case "SORT" -> {
                        if (!statefulEnabled) throw invalid();
                        yield sort(current, config, maxValueBytes);
                    }
                    case "DEDUP" -> {
                        if (!statefulEnabled) throw invalid();
                        yield dedup(current, config, maxValueBytes);
                    }
                    case "GROUP_BY" -> {
                        if (!statefulEnabled) throw invalid();
                        yield groupBy(current, config, maxValueBytes);
                    }
                    case "MASK" -> maskStage(current, config);
                    case "EXPRESSION" -> expressionStage(current, config);
                    case "JSON_EXTRACT" -> jsonExtractStage(current, config);
                    case "UNNEST" -> unnestStage(current, config);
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

    /** True when at least one stage retains rows across the input stream. */
    boolean stateful() { return stateful; }

    void registerMetrics(NodeMetrics metrics) {
        for (BoundStage stage : stages) metrics.register(stage.nodeId(), stage.kind());
    }

    /** Row-by-row entry. A buffered chain must never be evaluated one row at a time. */
    TypedRecord apply(TypedRecord row) throws Exception {
        return apply(row, null);
    }

    TypedRecord apply(TypedRecord row, NodeMetrics metrics) throws Exception {
        if (stateful) throw statePipelineRequired();
        if (stages.stream().anyMatch(bound -> bound.stage().assertion() != null)) throw valueInvalid();
        return apply(row, metrics, null);
    }

    boolean isStateful() { return stateful; }

    boolean hasAssertion() { return stages.stream().anyMatch(bound -> bound.stage().assertion() != null); }

    boolean hasFlatMap() { return stages.stream().anyMatch(bound -> bound.stage().flatMap() != null); }

    List<TypedRecord> applyExpanded(TypedRecord row, NodeMetrics metrics) throws Exception {
        if (stateful) throw statePipelineRequired();
        if (hasAssertion()) throw valueInvalid();
        try {
            if (metrics != null) registerMetrics(metrics);
            check(sourceSchema, sourceSpecs, row, maxValueBytes);
            List<TypedRecord> current = List.of(row);
            for (int index = 0; index < stages.size(); index++) {
                BoundStage bound = stages.get(index);
                Stage stage = bound.stage();
                List<TypedRecord> nextRows = new ArrayList<>();
                for (TypedRecord item : current) {
                    if (stage.flatMap() != null) {
                        List<TypedRecord> expanded;
                        try {
                            expanded = stage.flatMap().apply(item);
                            for (TypedRecord out : expanded) {
                                check(stage.schema(), stage.specs(), out, maxValueBytes);
                                nextRows.add(out);
                            }
                            if (metrics != null) {
                                metrics.recordJoin(bound.nodeId(), 1, expanded.size(), expanded.isEmpty() ? 1 : 0);
                            }
                        } catch (RuntimeException rejected) {
                            if (metrics != null) {
                                metrics.record(bound.nodeId(), NodeMetrics.Outcome.REJECTED, 1,
                                        new NodeMetrics.ErrorDetail(NodeMetrics.ErrorCode.TRANSFORM_VALUE_INVALID,
                                                rejected instanceof RuleFailure failure ? failure.ruleIndex : null,
                                                rejected instanceof RuleFailure failure ? failure.fieldIndex : null));
                            }
                            throw valueInvalid();
                        }
                    } else {
                        TypedRecord next = applyStage(index, bound, item, metrics, null);
                        if (next != null) nextRows.add(next);
                    }
                }
                if (nextRows.isEmpty()) return List.of();
                current = nextRows;
            }
            return current;
        } catch (RuntimeException rejected) {
            throw valueInvalid();
        }
    }

    private TypedRecord apply(TypedRecord row, NodeMetrics metrics, Execution execution) throws Exception {
        try {
            // The collector belongs to the execution, so reusing a compiled plan cannot leak counts across runs.
            if (metrics != null) registerMetrics(metrics);
            check(sourceSchema, sourceSpecs, row, maxValueBytes);
            TypedRecord current = row;
            for (int index = 0; index < stages.size(); index++) {
                current = applyStage(index, stages.get(index), current, metrics, execution);
                if (current == null) return null;
            }
            return current;
        } catch (RuntimeException rejected) {
            throw valueInvalid();
        }
    }

    private TypedRecord applyStage(int index, BoundStage bound, TypedRecord current, NodeMetrics metrics,
                                   Execution execution) throws Exception {
        Stage stage = bound.stage();
        if (stage.assertion() != null) return execution.assertRow(index, bound, current);
        try {
            TypedRecord next = stage.operator().apply(current);
            if (next != null) check(stage.schema(), stage.specs(), next, maxValueBytes);
            if (metrics != null) metrics.record(bound.nodeId(), next == null
                    ? NodeMetrics.Outcome.DROPPED : NodeMetrics.Outcome.OUTPUT, 1, null);
            return next;
        } catch (RuntimeException rejected) {
            if (metrics != null) metrics.record(bound.nodeId(), NodeMetrics.Outcome.REJECTED, 1,
                    new NodeMetrics.ErrorDetail(NodeMetrics.ErrorCode.TRANSFORM_VALUE_INVALID,
                            rejected instanceof RuleFailure failure ? failure.ruleIndex : null,
                            rejected instanceof RuleFailure failure ? failure.fieldIndex : null));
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
        private final List<StageState> states = new ArrayList<>(stages.size());
        private boolean finished, failed;

        private Execution(NodeMetrics metrics, Rejections rejections) {
            this.metrics = metrics;
            this.rejections = rejections;
            for (BoundStage bound : stages) {
                states.add(bound.stage().stateful() == null ? null : bound.stage().stateful().create());
            }
            if (metrics != null) registerMetrics(metrics);
        }

        TypedRecord apply(TypedRecord row) throws Exception {
            if (finished || failed) throw new IllegalStateException("QUALITY_STATE_INVALID");
            if (stateful) throw statePipelineRequired();
            try { return TransformChain.this.apply(row, metrics, this); }
            catch (Exception | Error failure) { failed = true; discard(); throw failure; }
        }

        /**
         * Cross-record entry. Buffering stages retain rows and emit nothing here; every row that
         * reaches the end of the chain is handed to {@code out} immediately.
         */
        void accept(TypedRecord row, RecordSource.RowConsumer out) throws Exception {
            if (finished || failed) throw new IllegalStateException("QUALITY_STATE_INVALID");
            try {
                if (metrics != null) registerMetrics(metrics);
                check(sourceSchema, sourceSpecs, row, maxValueBytes);
                push(0, row, out);
            } catch (Exception | Error failure) {
                failed = true;
                discard();
                throw failure;
            }
        }

        /**
         * Flushes buffering stages in chain order, then applies the quality threshold gate.
         * Interruption is honoured before any buffered row is emitted, so a cancelled run can
         * never produce a partial sorted/deduplicated/aggregated prefix.
         */
        void finish(RecordSource.RowConsumer out) throws Exception {
            if (finished || failed) throw new IllegalStateException("QUALITY_STATE_INVALID");
            try {
                for (int index = 0; index < stages.size(); index++) {
                    StageState state = states.get(index);
                    if (state == null) continue;
                    if (Thread.currentThread().isInterrupted()) throw new ExecutionHooks.Halt(FailureCode.CANCELLED);
                    BoundStage bound = stages.get(index);
                    Stage stage = bound.stage();
                    int following = index + 1;
                    Flush flushed = state.flush(row -> {
                        check(stage.schema(), stage.specs(), row, maxValueBytes);
                        push(following, row, out);
                    });
                    // A global aggregate over zero input emits one synthetic row with no input row;
                    // no observation is manufactured for a denominator that never existed.
                    if (metrics != null && flushed.accepted() > 0) {
                        metrics.complete(bound.nodeId(), NodeMetrics.Outcome.OUTPUT, flushed.emitted(), null);
                        if (flushed.dropped() > 0) {
                            metrics.complete(bound.nodeId(), NodeMetrics.Outcome.DROPPED, flushed.dropped(), null);
                        }
                    }
                }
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
                finished = true;
            } catch (Exception | Error failure) {
                failed = true;
                discard();
                throw failure;
            }
        }

        /** Row-by-row completion for chains that never buffer; a buffered chain cannot use it. */
        void finish() {
            if (stateful) throw statePipelineRequired();
            try {
                finish(out -> { throw statePipelineRequired(); });
            } catch (RuntimeException | Error failure) {
                throw failure;
            } catch (Exception impossible) {
                throw statePipelineRequired();
            }
        }

        /** Releases every buffer without emitting. Repeated calls are harmless. */
        void discard() {
            for (StageState state : states) if (state != null) state.release();
        }

        private void push(int index, TypedRecord row, RecordSource.RowConsumer out) throws Exception {
            if (index == stages.size()) {
                out.accept(row);
                return;
            }
            BoundStage bound = stages.get(index);
            Stage stage = bound.stage();
            if (stage.assertion() != null) {
                TypedRecord next = assertRow(index, bound, row);
                if (next != null) push(index + 1, next, out);
                return;
            }
            if (stage.stateful() != null) {
                // Budget breaches are STATE_LIMIT_EXCEEDED, never a silent drop or a partial output.
                if (metrics != null) metrics.input(bound.nodeId(), 1);
                states.get(index).accept(row);
                return;
            }
            if (stage.flatMap() != null) {
                List<TypedRecord> expanded;
                try {
                    expanded = stage.flatMap().apply(row);
                    for (TypedRecord item : expanded) {
                        check(stage.schema(), stage.specs(), item, maxValueBytes);
                    }
                } catch (RuntimeException rejected) {
                    if (metrics != null) metrics.record(bound.nodeId(), NodeMetrics.Outcome.REJECTED, 1,
                            new NodeMetrics.ErrorDetail(NodeMetrics.ErrorCode.TRANSFORM_VALUE_INVALID,
                                    rejected instanceof RuleFailure failure ? failure.ruleIndex : null,
                                    rejected instanceof RuleFailure failure ? failure.fieldIndex : null));
                    throw valueInvalid();
                }
                if (expanded.isEmpty()) {
                    if (metrics != null) metrics.record(bound.nodeId(), NodeMetrics.Outcome.DROPPED, 1, null);
                } else {
                    if (metrics != null) metrics.record(bound.nodeId(), NodeMetrics.Outcome.OUTPUT, expanded.size(), null);
                    for (TypedRecord item : expanded) {
                        push(index + 1, item, out);
                    }
                }
                return;
            }
            TypedRecord next;
            try {
                next = stage.operator().apply(row);
                if (next != null) check(stage.schema(), stage.specs(), next, maxValueBytes);
            } catch (RuntimeException rejected) {
                if (metrics != null) metrics.record(bound.nodeId(), NodeMetrics.Outcome.REJECTED, 1,
                        new NodeMetrics.ErrorDetail(NodeMetrics.ErrorCode.TRANSFORM_VALUE_INVALID,
                                rejected instanceof RuleFailure failure ? failure.ruleIndex : null,
                                rejected instanceof RuleFailure failure ? failure.fieldIndex : null));
                throw valueInvalid();
            }
            if (metrics != null) metrics.record(bound.nodeId(), next == null
                    ? NodeMetrics.Outcome.DROPPED : NodeMetrics.Outcome.OUTPUT, 1, null);
            if (next != null) push(index + 1, next, out);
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
    }

    private static List<RecordSnapshotSupport.FieldSpec> fields(ArrayNode declarations) throws IOException {
        if (declarations == null || declarations.isEmpty() || declarations.size() > 256) throw invalid();
        return RecordSnapshotSupport.fields(declarations);
    }

    // ---------------------------------------------------------------- buffered operators

    private static Stage sort(List<RecordSnapshotSupport.FieldSpec> input, JsonNode config, int budget) throws IOException {
        // maxRows, maxBufferBytes and spill options are optional; keys is not.
        WorkerJson.allowed(config, "keys", "maxRows", "maxBufferBytes", "spillEnabled", "maxSpillBytes");
        RecordSchema schema = RecordSnapshotSupport.schema(input);
        List<KeySpec> keys = sortKeys(input, WorkerJson.array(config, "keys", 1, 8), schema);
        int maxRows = (int) SnapshotPlan.optionalInteger(config, "maxRows", 10_000, 1, MAX_SORT_ROWS);
        long maxBytes = SnapshotPlan.optionalInteger(config, "maxBufferBytes", 8_388_608L, 1024, MAX_STATE_BYTES);
        boolean spillEnabled = config.has("spillEnabled") && WorkerJson.bool(config, "spillEnabled");
        long maxSpillBytes = SnapshotPlan.optionalInteger(config, "maxSpillBytes", 1_073_741_824L, 1024, 10_737_418_240L);
        return new Stage(schema, input, null, null,
                (StateFactory) () -> new SortState(schema, keys, maxRows, maxBytes, budget, spillEnabled, maxSpillBytes));
    }

    private static Stage dedup(List<RecordSnapshotSupport.FieldSpec> input, JsonNode config, int budget) throws IOException {
        WorkerJson.allowed(config, "keys", "keep", "maxRows", "maxBufferBytes", "spillEnabled", "maxSpillBytes");
        RecordSchema schema = RecordSnapshotSupport.schema(input);
        List<String> keys = identifiers(WorkerJson.array(config, "keys", 1, 8), schema);
        // Only FIRST is admitted in this batch; LAST would need a different retention contract.
        if (!"FIRST".equals(WorkerJson.text(config, "keep", 16, false))) throw invalid();
        int maxRows = (int) SnapshotPlan.optionalInteger(config, "maxRows", 10_000, 1, MAX_SORT_ROWS);
        long maxBytes = SnapshotPlan.optionalInteger(config, "maxBufferBytes", 8_388_608L, 1024, MAX_STATE_BYTES);
        boolean spillEnabled = config.has("spillEnabled") && WorkerJson.bool(config, "spillEnabled");
        long maxSpillBytes = SnapshotPlan.optionalInteger(config, "maxSpillBytes", 1_073_741_824L, 1024, 10_737_418_240L);
        List<RecordSnapshotSupport.FieldSpec> keySpecs = new ArrayList<>(keys.size());
        for (String key : keys) keySpecs.add(input.get(schema.indexOf(key)));
        return new Stage(schema, input, null, null,
                (StateFactory) () -> new DedupState(schema, keySpecs, maxRows, maxBytes, budget, spillEnabled, maxSpillBytes));
    }

    private static Stage groupBy(List<RecordSnapshotSupport.FieldSpec> input, JsonNode config, int budget) throws IOException {
        WorkerJson.allowed(config, "groupBy", "aggregates", "maxGroups", "maxStateBytes", "spillEnabled", "maxSpillBytes");
        RecordSchema schema = RecordSnapshotSupport.schema(input);
        List<String> groupNames = identifiers(WorkerJson.array(config, "groupBy", 0, 8), schema);
        ArrayNode declarations = WorkerJson.array(config, "aggregates", 1, 16);
        int maxGroups = (int) SnapshotPlan.optionalInteger(config, "maxGroups", 10_000, 1, MAX_SORT_ROWS);
        long maxBytes = SnapshotPlan.optionalInteger(config, "maxStateBytes", 8_388_608L, 1024, MAX_STATE_BYTES);
        boolean spillEnabled = config.has("spillEnabled") && WorkerJson.bool(config, "spillEnabled");
        long maxSpillBytes = SnapshotPlan.optionalInteger(config, "maxSpillBytes", 1_073_741_824L, 1024, 10_737_418_240L);
        Set<String> used = new HashSet<>(groupNames);
        List<Aggregate> aggregates = new ArrayList<>(declarations.size());
        List<RecordSnapshotSupport.FieldSpec> output = new ArrayList<>(groupNames.size() + declarations.size());
        for (String name : groupNames) output.add(input.get(schema.indexOf(name)));
        for (JsonNode declaration : declarations) {
            String name = WorkerJson.identifier(declaration, "name", false);
            if (!used.add(name)) throw invalid();
            String function = WorkerJson.text(declaration, "function", 16, false);
            switch (function) {
                case "COUNT" -> {
                    if (declaration.has("field")) {
                        WorkerJson.fields(declaration, "name", "function", "field");
                        String field = WorkerJson.identifier(declaration, "field", false);
                        aggregates.add(Aggregate.count(name, schema.indexOf(field)));
                    } else {
                        WorkerJson.fields(declaration, "name", "function");
                        aggregates.add(Aggregate.count(name, -1));
                    }
                    output.add(new RecordSnapshotSupport.FieldSpec(
                            new FieldDefinition(name, ValueType.INT64, false), 0, -1));
                }
                case "SUM" -> {
                    WorkerJson.fields(declaration, "name", "function", "field");
                    int index = schema.indexOf(WorkerJson.identifier(declaration, "field", false));
                    RecordSnapshotSupport.FieldSpec source = input.get(index);
                    ValueType type = source.field().type();
                    if (type == ValueType.INT64) {
                        aggregates.add(Aggregate.sum(name, index, ValueType.INT64, -1));
                        output.add(new RecordSnapshotSupport.FieldSpec(
                                new FieldDefinition(name, ValueType.INT64, true), 0, -1));
                    } else if (type == ValueType.DECIMAL) {
                        int scale = source.field().scale();
                        aggregates.add(Aggregate.sum(name, index, ValueType.DECIMAL, scale));
                        output.add(new RecordSnapshotSupport.FieldSpec(
                                new FieldDefinition(name, ValueType.DECIMAL, true, 38, scale), 0, -1));
                    } else throw invalid();
                }
                case "MIN", "MAX" -> {
                    WorkerJson.fields(declaration, "name", "function", "field");
                    int index = schema.indexOf(WorkerJson.identifier(declaration, "field", false));
                    RecordSnapshotSupport.FieldSpec source = input.get(index);
                    ValueType type = source.field().type();
                    if (type == ValueType.BINARY) throw invalid();
                    boolean min = "MIN".equals(function);
                    aggregates.add(min ? Aggregate.min(name, index, type) : Aggregate.max(name, index, type));
                    FieldDefinition from = source.field();
                    output.add(new RecordSnapshotSupport.FieldSpec(new FieldDefinition(name, type, true,
                            from.precision(), from.scale()), source.maxLength(), source.fractionalSecondPrecision()));
                }
                default -> throw invalid();
            }
        }
        RecordSchema result = RecordSnapshotSupport.schema(output);
        return new Stage(result, output, null, null,
                (StateFactory) () -> new GroupState(schema, groupNames, aggregates, result,
                        maxGroups, maxBytes, budget, spillEnabled, maxSpillBytes));    }

    private static List<KeySpec> sortKeys(List<RecordSnapshotSupport.FieldSpec> input, ArrayNode declarations,
                                          RecordSchema schema) throws IOException {
        Set<String> names = new HashSet<>();
        List<KeySpec> keys = new ArrayList<>(declarations.size());
        for (JsonNode declaration : declarations) {
            WorkerJson.fields(declaration, "field", "direction", "nulls");
            String name = WorkerJson.identifier(declaration, "field", false);
            if (!names.add(name)) throw invalid();
            int index = schema.indexOf(name);
            if (input.get(index).field().type() == ValueType.BINARY) throw invalid();
            boolean descending = switch (WorkerJson.text(declaration, "direction", 16, false)) {
                case "ASC" -> false;
                case "DESC" -> true;
                default -> throw invalid();
            };
            boolean nullsFirst = switch (WorkerJson.text(declaration, "nulls", 16, false)) {
                case "FIRST" -> true;
                case "LAST" -> false;
                default -> throw invalid();
            };
            keys.add(new KeySpec(index, descending, nullsFirst));
        }
        return List.copyOf(keys);
    }

    private static List<String> identifiers(ArrayNode declarations, RecordSchema schema) throws IOException {
        Set<String> names = new HashSet<>();
        List<String> result = new ArrayList<>(declarations.size());
        for (JsonNode declaration : declarations) {
            if (!declaration.isTextual()) throw invalid();
            String name = declaration.textValue();
            if (name.isEmpty() || name.length() > 128) throw invalid();
            for (int i = 0; i < name.length(); i++) {
                if (Character.isISOControl(name.charAt(i)) || Character.isSurrogate(name.charAt(i))) throw invalid();
            }
            if (!names.add(name)) throw invalid();
            schema.indexOf(name);
            result.add(name);
        }
        return List.copyOf(result);
    }

    /** Ordered key comparison: NULL placement is independent of direction, as in SQL. */
    private static int compareKeys(List<KeySpec> keys, RecordSchema schema, TypedRecord left, TypedRecord right) {
        for (KeySpec key : keys) {
            Object a = left.get(key.index());
            Object b = right.get(key.index());
            if (a == null || b == null) {
                if (a == b) continue;
                // Nulls do not follow direction: FIRST stays first for ASC and DESC.
                return a == null ? (key.nullsFirst() ? -1 : 1) : (key.nullsFirst() ? 1 : -1);
            }
            int comparison = compare(schema.field(key.index()).type(), a, b);
            if (comparison != 0) return key.descending() ? -comparison : comparison;
        }
        return 0;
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

    /** P3: package-private predicate compiler reused by RouteOperator for branch evaluation. */
    static java.util.function.Predicate<TypedRecord> compilePredicate(
            JsonNode node, List<RecordSnapshotSupport.FieldSpec> fields, int budget) throws IOException {
        Predicate compiled = predicate(node, fields, budget, 1, new int[1]);
        return row -> compiled.test(row) == Truth.TRUE;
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

    /** Buffered row accounting reported to the node metrics once, at flush. */
    record Flush(long accepted, long emitted, long dropped) { }

    /** One single-use buffered accumulator per execution; never shared between runs. */
    private interface StageState {
        void accept(TypedRecord row) throws Exception;
        Flush flush(RecordSource.RowConsumer out) throws Exception;
        void release();
    }

    @FunctionalInterface
    private interface StateFactory {
        StageState create();
    }

    private record KeySpec(int index, boolean descending, boolean nullsFirst) { }

    /** Serialize a TypedRecord into a lossless Map for ExternalSpillEngine with sequence tie-breaker. */
    private static Map<String, Object> spillEncodeRow(RecordSchema schema, TypedRecord row, long seq) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("__seq", seq);
        for (int i = 0; i < schema.size(); i++) {
            FieldDefinition fd = schema.field(i);
            Object v = row.get(i);
            if (v == null) {
                map.put(fd.name(), null);
            } else if (v instanceof BigDecimal bd) {
                map.put(fd.name(), bd.toPlainString());
            } else if (v instanceof Long l) {
                map.put(fd.name(), String.valueOf(l));
            } else if (v instanceof Boolean b) {
                map.put(fd.name(), b);
            } else if (v instanceof byte[] bin) {
                map.put(fd.name(), java.util.Base64.getEncoder().encodeToString(bin));
            } else {
                map.put(fd.name(), v.toString());
            }
        }
        return map;
    }

    private static TypedRecord spillDecodeRow(RecordSchema schema, Map<String, Object> map) {
        List<Object> values = new ArrayList<>(schema.size());
        for (int i = 0; i < schema.size(); i++) {
            FieldDefinition fd = schema.field(i);
            Object raw = map.get(fd.name());
            if (raw == null) {
                values.add(null);
            } else {
                values.add(switch (fd.type()) {
                    case BOOLEAN -> raw instanceof Boolean b ? b : Boolean.parseBoolean(String.valueOf(raw));
                    case INT64 -> raw instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(raw));
                    case DECIMAL -> new BigDecimal(String.valueOf(raw));
                    case STRING -> String.valueOf(raw);
                    case BINARY -> java.util.Base64.getDecoder().decode(String.valueOf(raw));
                    case DATE -> LocalDate.parse(String.valueOf(raw));
                    case TIME -> LocalTime.parse(String.valueOf(raw));
                    case LOCAL_DATETIME -> LocalDateTime.parse(String.valueOf(raw));
                    case INSTANT -> Instant.parse(String.valueOf(raw));
                });
            }
        }
        return new TypedRecord(schema, values);
    }

    private static java.util.Comparator<Map<String, Object>> spillKeyComparator(RecordSchema schema, List<KeySpec> keys) {
        return (leftMap, rightMap) -> {
            TypedRecord left = spillDecodeRow(schema, leftMap);
            TypedRecord right = spillDecodeRow(schema, rightMap);
            int cmp = compareKeys(keys, schema, left, right);
            if (cmp != 0) return cmp;
            long ls = leftMap.get("__seq") instanceof Number n ? n.longValue() : 0L;
            long rs = rightMap.get("__seq") instanceof Number n ? n.longValue() : 0L;
            return Long.compare(ls, rs);
        };
    }

    /** Bounded, stable multi-key sort with optional ExternalSpillEngine disk spill on budget pressure. */
    private static final class SortState implements StageState {
        private final List<KeySpec> keys;
        private final int maxRows;
        private final long maxBytes;
        private final int valueBudget;
        private final RecordSchema schema;
        private final boolean spillEnabled;
        private final long maxSpillBytes;
        private final List<TypedRecord> rows = new ArrayList<>();
        private ExternalSpillEngine spillEngine;
        private long bytes;
        private long totalAccepted;

        SortState(RecordSchema schema, List<KeySpec> keys, int maxRows, long maxBytes, int valueBudget,
                  boolean spillEnabled, long maxSpillBytes) {
            this.schema = schema;
            this.keys = keys;
            this.maxRows = maxRows;
            this.maxBytes = maxBytes;
            this.valueBudget = valueBudget;
            this.spillEnabled = spillEnabled;
            this.maxSpillBytes = maxSpillBytes;
        }

        private void activateSpill() throws Exception {
            if (spillEngine == null) {
                spillEngine = new ExternalSpillEngine(null, Math.max(4096L, maxBytes), maxSpillBytes,
                        spillKeyComparator(schema, keys));
                for (int i = 0; i < rows.size(); i++) {
                    spillEngine.add(spillEncodeRow(schema, rows.get(i), i));
                }
                rows.clear();
                bytes = 0;
            }
        }

        @Override public void accept(TypedRecord row) throws Exception {
            long size = 0;
            for (int i = 0; i < row.size(); i++) size += valueBytes(row.get(i), valueBudget);
            if (spillEngine != null) {
                spillEngine.add(spillEncodeRow(schema, row, totalAccepted++));
                return;
            }
            if (rows.size() == maxRows || bytes + size > maxBytes) {
                if (!spillEnabled) throw new StateLimitExceeded();
                activateSpill();
                spillEngine.add(spillEncodeRow(schema, row, totalAccepted++));
                return;
            }
            bytes += size;
            rows.add(row);
            totalAccepted++;
        }

        @Override public Flush flush(RecordSource.RowConsumer out) throws Exception {
            try {
                if (spillEngine != null) {
                    final long[] emitted = {0L};
                    final Exception[] error = {null};
                    spillEngine.drainSorted(rec -> {
                        if (error[0] != null) return;
                        try {
                            if (Thread.currentThread().isInterrupted()) throw new ExecutionHooks.Halt(FailureCode.CANCELLED);
                            out.accept(spillDecodeRow(schema, rec));
                            emitted[0]++;
                        } catch (Exception ex) {
                            error[0] = ex;
                        }
                    });
                    if (error[0] != null) throw error[0];
                    return new Flush(totalAccepted, emitted[0], 0);
                }
                int size = rows.size();
                List<Integer> order = new ArrayList<>(size);
                for (int i = 0; i < size; i++) order.add(i);
                order.sort((left, right) -> {
                    int comparison = compareKeys(keys, schema, rows.get(left), rows.get(right));
                    return comparison != 0 ? comparison : Integer.compare(left, right);
                });
                for (int i = 0; i < size; i++) {
                    if (Thread.currentThread().isInterrupted()) throw new ExecutionHooks.Halt(FailureCode.CANCELLED);
                    out.accept(rows.get(order.get(i)));
                }
                return new Flush(size, size, 0);
            } finally {
                release();
            }
        }

        @Override public void release() {
            rows.clear();
            bytes = 0;
            if (spillEngine != null) {
                try { spillEngine.close(); } catch (IOException ignored) { }
                spillEngine = null;
            }
        }
    }

    /** Exact-key FIRST deduplication with optional ExternalSpillEngine disk spill. */
    private static final class DedupState implements StageState {
        private final RecordSchema schema;
        private final List<RecordSnapshotSupport.FieldSpec> keys;
        private final int maxRows;
        private final long maxBytes;
        private final int valueBudget;
        private final boolean spillEnabled;
        private final long maxSpillBytes;
        private final Map<Key, TypedRecord> retained = new LinkedHashMap<>();
        private ExternalSpillEngine spillEngine;
        private long bytes;
        private long accepted;
        private long dropped;

        DedupState(RecordSchema schema, List<RecordSnapshotSupport.FieldSpec> keys, int maxRows, long maxBytes,
                   int valueBudget, boolean spillEnabled, long maxSpillBytes) {
            this.schema = schema;
            this.keys = keys;
            this.maxRows = maxRows;
            this.maxBytes = maxBytes;
            this.valueBudget = valueBudget;
            this.spillEnabled = spillEnabled;
            this.maxSpillBytes = maxSpillBytes;
        }

        private List<KeySpec> dedupKeySpecs() {
            List<KeySpec> specs = new ArrayList<>(keys.size());
            for (RecordSnapshotSupport.FieldSpec fs : keys) {
                specs.add(new KeySpec(schema.indexOf(fs.field().name()), false, true));
            }
            return specs;
        }

        private void activateSpill() throws Exception {
            if (spillEngine == null) {
                List<KeySpec> keySpecs = dedupKeySpecs();
                spillEngine = new ExternalSpillEngine(null, Math.max(4096L, maxBytes), maxSpillBytes,
                        spillKeyComparator(schema, keySpecs));
                long seq = 0L;
                for (TypedRecord r : retained.values()) {
                    spillEngine.add(spillEncodeRow(schema, r, seq++));
                }
                retained.clear();
                bytes = 0;
            }
        }

        @Override public void accept(TypedRecord row) throws Exception {
            if (spillEngine != null) {
                spillEngine.add(spillEncodeRow(schema, row, accepted++));
                return;
            }
            if (accepted == maxRows) {
                if (!spillEnabled) throw new StateLimitExceeded();
                activateSpill();
                spillEngine.add(spillEncodeRow(schema, row, accepted++));
                return;
            }
            accepted++;
            Key key = Key.of(keys, row);
            if (retained.containsKey(key)) {
                dropped++;
                return;
            }
            long size = 0;
            for (int i = 0; i < row.size(); i++) size += valueBytes(row.get(i), valueBudget);
            if (bytes + size > maxBytes) {
                if (!spillEnabled) throw new StateLimitExceeded();
                activateSpill();
                spillEngine.add(spillEncodeRow(schema, row, accepted));
                return;
            }
            bytes += size;
            retained.put(key, row);
        }

        @Override public Flush flush(RecordSource.RowConsumer out) throws Exception {
            try {
                if (spillEngine != null) {
                    final Key[] lastKey = {null};
                    final long[] emitted = {0L};
                    final long[] spillDropped = {0L};
                    final Exception[] error = {null};
                    spillEngine.drainSorted(rec -> {
                        if (error[0] != null) return;
                        try {
                            if (Thread.currentThread().isInterrupted()) throw new ExecutionHooks.Halt(FailureCode.CANCELLED);
                            TypedRecord row = spillDecodeRow(schema, rec);
                            Key k = Key.of(keys, row);
                            if (lastKey[0] == null || !lastKey[0].equals(k)) {
                                lastKey[0] = k;
                                out.accept(row);
                                emitted[0]++;
                            } else {
                                spillDropped[0]++;
                            }
                        } catch (Exception ex) {
                            error[0] = ex;
                        }
                    });
                    if (error[0] != null) throw error[0];
                    return new Flush(accepted, emitted[0], dropped + spillDropped[0]);
                }
                long emitted = 0;
                for (TypedRecord row : retained.values()) {
                    if (Thread.currentThread().isInterrupted()) throw new ExecutionHooks.Halt(FailureCode.CANCELLED);
                    out.accept(row);
                    emitted++;
                }
                return new Flush(accepted, emitted, dropped);
            } finally {
                release();
            }
        }

        @Override public void release() {
            retained.clear();
            bytes = 0;
            if (spillEngine != null) {
                try { spillEngine.close(); } catch (IOException ignored) { }
                spillEngine = null;
            }
        }
    }

    /** Exact GROUP BY with COUNT/SUM/MIN/MAX and optional ExternalSpillEngine sort-merge grouping. */
    private static final class GroupState implements StageState {
        private final RecordSchema inputSchema;
        private final List<String> groupNames;
        private final int[] groupIndexes;
        private final List<Aggregate> aggregates;
        private final RecordSchema outputSchema;
        private final int maxGroups;
        private final long maxBytes;
        private final int valueBudget;
        private final boolean spillEnabled;
        private final long maxSpillBytes;
        private final Map<Key, Accumulator> groups = new LinkedHashMap<>();
        private final List<TypedRecord> spillSeedRows = new ArrayList<>();
        private ExternalSpillEngine spillEngine;
        private long bytes;
        private long accepted;

        GroupState(RecordSchema inputSchema, List<String> groupNames, List<Aggregate> aggregates,
                   RecordSchema outputSchema, int maxGroups, long maxBytes, int valueBudget,
                   boolean spillEnabled, long maxSpillBytes) {
            this.inputSchema = inputSchema;
            this.groupNames = groupNames;
            this.groupIndexes = groupNames.stream().mapToInt(inputSchema::indexOf).toArray();
            this.aggregates = aggregates;
            this.outputSchema = outputSchema;
            this.maxGroups = maxGroups;
            this.maxBytes = maxBytes;
            this.valueBudget = valueBudget;
            this.spillEnabled = spillEnabled;
            this.maxSpillBytes = maxSpillBytes;
        }

        private void activateSpill() throws Exception {
            if (spillEngine == null) {
                List<KeySpec> keySpecs = new ArrayList<>(groupIndexes.length);
                for (int idx : groupIndexes) {
                    keySpecs.add(new KeySpec(idx, false, true));
                }
                spillEngine = new ExternalSpillEngine(null, Math.max(4096L, maxBytes), maxSpillBytes,
                        spillKeyComparator(inputSchema, keySpecs));
                long seq = 0L;
                for (TypedRecord r : spillSeedRows) {
                    spillEngine.add(spillEncodeRow(inputSchema, r, seq++));
                }
                spillSeedRows.clear();
                groups.clear();
                bytes = 0;
            }
        }

        @Override public void accept(TypedRecord row) throws Exception {
            accepted++;
            if (spillEngine != null) {
                spillEngine.add(spillEncodeRow(inputSchema, row, accepted));
                return;
            }
            if (spillEnabled) {
                spillSeedRows.add(row);
                // Prevent unbounded memory growth when total row count is huge but group cardinality stays below maxGroups.
                if (spillSeedRows.size() > Math.max(maxGroups * 4, 8192)) {
                    activateSpill();
                    return;
                }
            }
            Key key = Key.at(groupIndexes, row);
            Accumulator accumulator = groups.get(key);
            if (accumulator == null) {
                long size = 0;
                for (int index : groupIndexes) size += valueBytes(row.get(index), valueBudget);
                size += 8L * aggregates.size();
                if (groups.size() == maxGroups || bytes + size > maxBytes) {
                    if (!spillEnabled) throw new StateLimitExceeded();
                    activateSpill();
                    return;
                }
                bytes += size;
                accumulator = new Accumulator(row, groupIndexes, aggregates);
                groups.put(key, accumulator);
            }
            accumulator.add(row);
        }

        @Override public Flush flush(RecordSource.RowConsumer out) throws Exception {
            try {
                if (spillEngine != null) {
                    final Key[] currentKey = {null};
                    final Accumulator[] currentAcc = {null};
                    final long[] emitted = {0L};
                    final Exception[] error = {null};
                    spillEngine.drainSorted(rec -> {
                        if (error[0] != null) return;
                        try {
                            if (Thread.currentThread().isInterrupted()) throw new ExecutionHooks.Halt(FailureCode.CANCELLED);
                            TypedRecord row = spillDecodeRow(inputSchema, rec);
                            Key k = Key.at(groupIndexes, row);
                            if (currentKey[0] == null) {
                                currentKey[0] = k;
                                currentAcc[0] = new Accumulator(row, groupIndexes, aggregates);
                            } else if (!currentKey[0].equals(k)) {
                                out.accept(currentAcc[0].row());
                                emitted[0]++;
                                currentKey[0] = k;
                                currentAcc[0] = new Accumulator(row, groupIndexes, aggregates);
                            }
                            currentAcc[0].add(row);
                        } catch (Exception ex) {
                            error[0] = ex;
                        }
                    });
                    if (error[0] != null) throw error[0];
                    if (currentAcc[0] != null) {
                        out.accept(currentAcc[0].row());
                        emitted[0]++;
                    }
                    return new Flush(accepted, emitted[0], Math.max(0, accepted - emitted[0]));
                }
                long emitted = 0;
                if (groups.isEmpty()) {
                    if (groupNames.isEmpty()) {
                        List<Object> values = new ArrayList<>(aggregates.size());
                        for (Aggregate aggregate : aggregates) values.add(aggregate.emptyResult());
                        out.accept(new TypedRecord(outputSchema, values));
                        emitted = 1;
                    }
                } else {
                    for (Accumulator accumulator : groups.values()) {
                        if (Thread.currentThread().isInterrupted()) throw new ExecutionHooks.Halt(FailureCode.CANCELLED);
                        out.accept(accumulator.row());
                        emitted++;
                    }
                }
                return new Flush(accepted, emitted, Math.max(0, accepted - emitted));
            } finally {
                release();
            }
        }

        @Override public void release() {
            groups.clear();
            spillSeedRows.clear();
            bytes = 0;
            if (spillEngine != null) {
                try { spillEngine.close(); } catch (IOException ignored) { }
                spillEngine = null;
            }
        }

        private final class Accumulator {
            private final List<Object> groupValues;
            private final long[] counts;
            private final boolean[] present;
            private final long[] intSums;
            private final BigDecimal[] decimalSums;
            private final Object[] extremes;
            private long rows;

            Accumulator(TypedRecord first, int[] indexes, List<Aggregate> aggregates) {
                groupValues = new ArrayList<>(indexes.length);
                for (int index : indexes) groupValues.add(first.get(index));
                counts = new long[aggregates.size()];
                present = new boolean[aggregates.size()];
                intSums = new long[aggregates.size()];
                decimalSums = new BigDecimal[aggregates.size()];
                extremes = new Object[aggregates.size()];
            }

            void add(TypedRecord row) {
                if (rows == Long.MAX_VALUE) throw new IllegalStateException(VALUE_INVALID);
                rows++;
                for (int i = 0; i < aggregates.size(); i++) {
                    Aggregate aggregate = aggregates.get(i);
                    if (aggregate.fieldIndex() < 0) {
                        counts[i]++; // COUNT(*) counts every row of the group, including all-NULL rows.
                        continue;
                    }
                    Object value = row.get(aggregate.fieldIndex());
                    if (value == null) continue;
                    counts[i]++;
                    present[i] = true;
                    switch (aggregate.function()) {
                        case COUNT -> { }
                        case SUM -> {
                            if (value instanceof Long integer) {
                                // Overflow is a data error, never a silent wrap-around.
                                try { intSums[i] = Math.addExact(intSums[i], integer); }
                                catch (ArithmeticException overflow) { throw valueInvalid(); }
                            } else {
                                BigDecimal current = decimalSums[i];
                                decimalSums[i] = current == null ? (BigDecimal) value : current.add((BigDecimal) value);
                            }
                        }
                        case MIN -> {
                            if (extremes[i] == null
                                    || compare(aggregate.type(), value, extremes[i]) < 0) extremes[i] = value;
                        }
                        case MAX -> {
                            if (extremes[i] == null
                                    || compare(aggregate.type(), value, extremes[i]) > 0) extremes[i] = value;
                        }
                    }
                }
            }

            TypedRecord row() {
                List<Object> values = new ArrayList<>(groupValues.size() + aggregates.size());
                values.addAll(groupValues);
                for (int i = 0; i < aggregates.size(); i++) {
                    Aggregate aggregate = aggregates.get(i);
                    values.add(switch (aggregate.function()) {
                        case COUNT -> counts[i];
                        case SUM -> present[i] ? (aggregate.integralSum()
                                ? (Object) intSums[i] : decimalSum(i, aggregate.decimalScale())) : null;
                        case MIN, MAX -> extremes[i];
                    });
                }
                return new TypedRecord(outputSchema, values);
            }

            private BigDecimal decimalSum(int index, int scale) {
                BigDecimal sum = decimalSums[index] == null ? BigDecimal.ZERO : decimalSums[index];
                BigDecimal scaled = sum.setScale(scale, RoundingMode.UNNECESSARY);
                if (scaled.precision() > 38) throw valueInvalid();
                return scaled;
            }
        }
    }

    /** Equivalence class for DEDUP keys and GROUP BY groups. */
    private static final class Key {
        private final Object[] values;

        private Key(Object[] values) { this.values = values; }

        static Key of(List<RecordSnapshotSupport.FieldSpec> specs, TypedRecord row) {
            Object[] values = new Object[specs.size()];
            for (int i = 0; i < values.length; i++) {
                Object value = row.get(specs.get(i).field().name());
                values[i] = value instanceof BigDecimal decimal && decimal.signum() == 0
                        ? BigDecimal.ZERO : value;
            }
            return new Key(values);
        }

        static Key at(int[] indexes, TypedRecord row) {
            Object[] values = new Object[indexes.length];
            for (int i = 0; i < values.length; i++) {
                Object value = row.get(indexes[i]);
                values[i] = value instanceof BigDecimal decimal && decimal.signum() == 0
                        ? BigDecimal.ZERO : value;
            }
            return new Key(values);
        }

        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof Key key) || key.values.length != values.length) return false;
            for (int i = 0; i < values.length; i++) {
                Object left = values[i], right = key.values[i];
                if (left == null || right == null) {
                    if (left != right) return false;
                } else if (left instanceof byte[] a) {
                    if (!(right instanceof byte[] b) || !Arrays.equals(a, b)) return false;
                } else if (left instanceof BigDecimal decimal) {
                    // DECIMAL key equivalence is numeric: 1.0 and 1.00 are the same group.
                    if (!(right instanceof BigDecimal other2) || decimal.compareTo(other2) != 0) return false;
                } else if (!left.equals(right)) return false;
            }
            return true;
        }

        @Override public int hashCode() {
            int result = 1;
            for (Object value : values) {
                result = 31 * result + (value == null ? 0 : value instanceof byte[] bytes ? Arrays.hashCode(bytes)
                        : value instanceof BigDecimal decimal ? decimal.stripTrailingZeros().hashCode()
                        : value.hashCode());
            }
            return result;
        }
    }

    private record Aggregate(String name, Function function, int fieldIndex, ValueType type, int decimalScale) {
        enum Function { COUNT, SUM, MIN, MAX }

        static Aggregate count(String name, int fieldIndex) {
            return new Aggregate(name, Function.COUNT, fieldIndex, ValueType.INT64, -1);
        }

        static Aggregate sum(String name, int fieldIndex, ValueType type, int scale) {
            return new Aggregate(name, Function.SUM, fieldIndex, type, scale);
        }

        static Aggregate min(String name, int fieldIndex, ValueType type) {
            return new Aggregate(name, Function.MIN, fieldIndex, type, -1);
        }

        static Aggregate max(String name, int fieldIndex, ValueType type) {
            return new Aggregate(name, Function.MAX, fieldIndex, type, -1);
        }

        boolean integralSum() { return function == Function.SUM && type == ValueType.INT64; }

        /** Result of an aggregate over zero input rows: COUNT is 0, everything else is NULL. */
        Object emptyResult() { return function == Function.COUNT ? (Object) 0L : null; }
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
    @FunctionalInterface private interface FlatMapOperator { List<TypedRecord> apply(TypedRecord row); }
    @FunctionalInterface private interface Predicate { Truth test(TypedRecord row); }
    private enum Truth { TRUE, FALSE, UNKNOWN }
    private record AssertionRule(Predicate predicate, AssertionQualityPolicy policy, Integer fieldIndex) { }
    private record Stage(RecordSchema schema, List<RecordSnapshotSupport.FieldSpec> specs, Operator operator,
                         AssertionRule assertion, StateFactory stateful, FlatMapOperator flatMap) {
        private Stage { specs = List.copyOf(specs); }
        private Stage(RecordSchema schema, List<RecordSnapshotSupport.FieldSpec> specs, Operator operator) {
            this(schema, specs, operator, null, null, null);
        }
        private Stage(RecordSchema schema, List<RecordSnapshotSupport.FieldSpec> specs, Operator operator,
                      AssertionRule assertion) {
            this(schema, specs, operator, assertion, null, null);
        }
        private Stage(RecordSchema schema, List<RecordSnapshotSupport.FieldSpec> specs, Operator operator,
                      AssertionRule assertion, StateFactory stateful) {
            this(schema, specs, operator, assertion, stateful, null);
        }
    }

    // ---------------------------------------------------------------- P5 operators (MASK / EXPRESSION / JSON_EXTRACT / UNNEST)

    private static Stage maskStage(List<RecordSnapshotSupport.FieldSpec> input, JsonNode config) throws IOException {
        WorkerJson.allowed(config, "rules");
        ArrayNode rulesNode = WorkerJson.array(config, "rules", 1, 64);
        RecordSchema schema = RecordSnapshotSupport.schema(input);
        record MaskRule(int idx, TransformOperatorsP5.MaskStrategy strategy, String salt,
                        int prefixKeep, int suffixKeep, char maskChar) { }
        List<MaskRule> rules = new ArrayList<>();
        for (JsonNode r : rulesNode) {
            WorkerJson.allowed(r, "field", "strategy", "salt", "prefixKeep", "suffixKeep", "maskChar");
            String field = WorkerJson.identifier(r, "field", false);
            int idx = schema.indexOf(field);
            if (idx < 0 || input.get(idx).field().type() != ValueType.STRING) throw invalid();
            TransformOperatorsP5.MaskStrategy strategy = TransformOperatorsP5.MaskStrategy.valueOf(
                    WorkerJson.text(r, "strategy", 32, false).toUpperCase(Locale.ROOT));
            String salt = r.has("salt") && !r.get("salt").isNull() ? WorkerJson.text(r, "salt", 128, true) : "";
            int prefixKeep = (int) SnapshotPlan.optionalInteger(r, "prefixKeep", 2, 0, 64);
            int suffixKeep = (int) SnapshotPlan.optionalInteger(r, "suffixKeep", 2, 0, 64);
            String mc = r.has("maskChar") && !r.get("maskChar").isNull() ? WorkerJson.text(r, "maskChar", 1, false) : "*";
            char maskChar = mc.isEmpty() ? '*' : mc.charAt(0);
            rules.add(new MaskRule(idx, strategy, salt, prefixKeep, suffixKeep, maskChar));
        }
        return new Stage(schema, input, row -> {
            Object[] values = new Object[input.size()];
            for (int i = 0; i < values.length; i++) values[i] = row.get(i);
            for (MaskRule rule : rules) {
                Object v = values[rule.idx];
                if (v != null) {
                    values[rule.idx] = TransformOperatorsP5.applyMask(
                            v.toString(), rule.strategy, rule.salt, rule.prefixKeep, rule.suffixKeep, rule.maskChar);
                }
            }
            return new TypedRecord(schema, java.util.Arrays.asList(values));
        });
    }

    private static Stage expressionStage(List<RecordSnapshotSupport.FieldSpec> input, JsonNode config) throws IOException {
        WorkerJson.allowed(config, "rules");
        ArrayNode rulesNode = WorkerJson.array(config, "rules", 1, 32);
        List<RecordSnapshotSupport.FieldSpec> outSpecs = new ArrayList<>(input);
        Map<String, Integer> nameToIdx = new LinkedHashMap<>();
        for (int i = 0; i < outSpecs.size(); i++) nameToIdx.put(outSpecs.get(i).field().name(), i);

        record ExprRule(int targetIdx, SafeExpressionEvaluator evaluator, ValueType type) { }
        List<ExprRule> compiled = new ArrayList<>();
        for (JsonNode r : rulesNode) {
            WorkerJson.allowed(r, "targetField", "expression", "type", "maxLength", "precision", "scale");
            String target = WorkerJson.identifier(r, "targetField", false);
            String expr = WorkerJson.text(r, "expression", SafeExpressionEvaluator.MAX_EXPRESSION_LENGTH, false);
            ValueType type = ValueType.valueOf(WorkerJson.text(r, "type", 32, false).toUpperCase(Locale.ROOT));
            // Frozen DECIMAL rules rely on DECIMAL64 for recurring quotients such as 1/3.
            // Applying it to INT64 would round Long.MAX_VALUE / 3 to a whole number.
            MathContext repeatingDivision = type == ValueType.DECIMAL ? MathContext.DECIMAL64 : MathContext.DECIMAL128;
            SafeExpressionEvaluator evaluator = SafeExpressionEvaluator.compile(expr, repeatingDivision);
            Integer idx = nameToIdx.get(target);
            if (idx == null) {
                int maxLen = (int) SnapshotPlan.optionalInteger(r, "maxLength", 256, 1, 65536);
                outSpecs.add(p5FieldSpec(target, type, r, maxLen));
                idx = outSpecs.size() - 1;
                nameToIdx.put(target, idx);
            }
            compiled.add(new ExprRule(idx, evaluator, type));
        }
        RecordSchema outSchema = RecordSnapshotSupport.schema(outSpecs);
        return new Stage(outSchema, outSpecs, row -> {
            Object[] values = new Object[outSpecs.size()];
            for (int i = 0; i < input.size(); i++) values[i] = row.get(i);
            for (ExprRule rule : compiled) {
                Object raw = rule.evaluator.evaluate(row);
                values[rule.targetIdx] = TransformOperatorsP5.coerce(raw, rule.type);
            }
            return new TypedRecord(outSchema, java.util.Arrays.asList(values));
        });
    }

    private static Stage jsonExtractStage(List<RecordSnapshotSupport.FieldSpec> input, JsonNode config) throws IOException {
        WorkerJson.allowed(config, "sourceField", "extractions", "onError");
        String defaultSource = config.has("sourceField") && !config.get("sourceField").isNull()
                ? WorkerJson.identifier(config, "sourceField", false) : null;
        String defaultOnError = config.has("onError") && !config.get("onError").isNull()
                ? WorkerJson.text(config, "onError", 16, false) : "NULL";
        ArrayNode extNode = WorkerJson.array(config, "extractions", 1, 64);

        List<RecordSnapshotSupport.FieldSpec> outSpecs = new ArrayList<>(input);
        Map<String, Integer> nameToIdx = new LinkedHashMap<>();
        for (int i = 0; i < outSpecs.size(); i++) nameToIdx.put(outSpecs.get(i).field().name(), i);

        record ExtractRule(int srcIdx, TransformOperatorsP5.JsonPath path, int targetIdx, ValueType type,
                           String onError, String defaultValue) { }
        List<ExtractRule> rules = new ArrayList<>();
        for (JsonNode e : extNode) {
            WorkerJson.allowed(e, "sourceField", "path", "targetField", "type", "onError", "defaultValue",
                    "maxLength", "precision", "scale");
            String srcField = e.has("sourceField") && !e.get("sourceField").isNull()
                    ? WorkerJson.identifier(e, "sourceField", false) : defaultSource;
            if (srcField == null || !nameToIdx.containsKey(srcField)) throw invalid();
            int srcIdx = nameToIdx.get(srcField);
            var path = TransformOperatorsP5.compileJsonPath(WorkerJson.text(e, "path", 256, false));
            String target = WorkerJson.identifier(e, "targetField", false);
            ValueType type = e.has("type") && !e.get("type").isNull()
                    ? ValueType.valueOf(WorkerJson.text(e, "type", 32, false).toUpperCase(Locale.ROOT))
                    : ValueType.STRING;
            String onError = e.has("onError") && !e.get("onError").isNull()
                    ? WorkerJson.text(e, "onError", 16, false) : defaultOnError;
            String defaultVal = e.has("defaultValue") && !e.get("defaultValue").isNull()
                    ? WorkerJson.text(e, "defaultValue", 1024, true) : null;
            Integer targetIdx = nameToIdx.get(target);
            if (path.wildcard() && (type != ValueType.STRING
                    || (targetIdx != null && outSpecs.get(targetIdx).field().type() != ValueType.STRING))) {
                throw invalid(); // Wildcards produce JSON array text, never a scalar coercion.
            }
            if (targetIdx == null) {
                int maxLen = (int) SnapshotPlan.optionalInteger(e, "maxLength", 1024, 1, 65536);
                outSpecs.add(p5FieldSpec(target, type, e, maxLen));
                targetIdx = outSpecs.size() - 1;
                nameToIdx.put(target, targetIdx);
            }
            rules.add(new ExtractRule(srcIdx, path, targetIdx, type, onError, defaultVal));
        }
        RecordSchema outSchema = RecordSnapshotSupport.schema(outSpecs);
        return new Stage(outSchema, outSpecs, row -> {
            Object[] values = new Object[outSpecs.size()];
            for (int i = 0; i < input.size(); i++) values[i] = row.get(i);
            for (ExtractRule rule : rules) {
                // Existing sources always read the original row; new columns come from earlier rules.
                Object srcVal = rule.srcIdx < input.size() ? row.get(rule.srcIdx) : values[rule.srcIdx];
                String extracted = TransformOperatorsP5.extractCompiledPath(
                        srcVal == null ? null : srcVal.toString(), rule.path, rule.onError, rule.defaultValue);
                values[rule.targetIdx] = TransformOperatorsP5.coerce(extracted, rule.type);
            }
            return new TypedRecord(outSchema, java.util.Arrays.asList(values));
        });
    }

    private static Stage unnestStage(List<RecordSnapshotSupport.FieldSpec> input, JsonNode config) throws IOException {
        WorkerJson.allowed(config, "sourceField", "targetField", "indexField", "delimiter",
                "keepEmpty", "maxExpandPerRow", "targetType", "maxLength", "precision", "scale");
        Set<String> existingNames = new HashSet<>();
        for (RecordSnapshotSupport.FieldSpec spec : input) existingNames.add(spec.field().name());
        String sourceField = WorkerJson.identifier(config, "sourceField", false);
        if (!existingNames.contains(sourceField)) throw invalid();
        String targetField = WorkerJson.identifier(config, "targetField", false);
        String indexField = config.has("indexField") && !config.get("indexField").isNull()
                && !config.get("indexField").asText().isBlank()
                ? WorkerJson.identifier(config, "indexField", false) : null;
        String delimiter = config.has("delimiter") && !config.get("delimiter").isNull()
                ? WorkerJson.text(config, "delimiter", 16, true) : null;
        boolean keepEmpty = config.has("keepEmpty") && WorkerJson.bool(config, "keepEmpty");
        int maxExpand = (int) SnapshotPlan.optionalInteger(config, "maxExpandPerRow",
                TransformOperatorsP5.DEFAULT_MAX_UNNEST, 1, TransformOperatorsP5.MAX_UNNEST_LIMIT);
        ValueType targetType = config.has("targetType") && !config.get("targetType").isNull()
                ? ValueType.valueOf(WorkerJson.text(config, "targetType", 32, false).toUpperCase(Locale.ROOT))
                : ValueType.STRING;
        int maxLen = (int) SnapshotPlan.optionalInteger(config, "maxLength", 1024, 1, 65536);

        List<RecordSnapshotSupport.FieldSpec> outSpecs = new ArrayList<>(input);
        if (existingNames.add(targetField)) {
            outSpecs.add(p5FieldSpec(targetField, targetType, config, maxLen));
        }
        if (indexField != null && existingNames.add(indexField)) {
            outSpecs.add(new RecordSnapshotSupport.FieldSpec(
                    new FieldDefinition(indexField, ValueType.INT64, true), 0, -1));
        }
        RecordSchema outSchema = RecordSnapshotSupport.schema(outSpecs);
        return new Stage(outSchema, outSpecs, null, null, null,
                row -> TransformOperatorsP5.expandUnnest(row, outSchema, sourceField, targetField,
                        indexField, delimiter, keepEmpty, maxExpand));
    }

    private static RecordSnapshotSupport.FieldSpec p5FieldSpec(String name, ValueType type, JsonNode config,
                                                               int maxLen) throws IOException {
        // Match EtlChainPlanner.p5Field. FieldDefinition also enforces scale <= precision for DECIMAL.
        int precision = (int) SnapshotPlan.optionalInteger(config, "precision", 18, 1, 38);
        int scale = (int) SnapshotPlan.optionalInteger(config, "scale", 4, 0, 18);
        FieldDefinition fd = type == ValueType.DECIMAL
                ? FieldDefinition.decimal(name, true, precision, scale) : new FieldDefinition(name, type, true);
        int ml = (type == ValueType.STRING || type == ValueType.BINARY) ? maxLen : 0;
        int frac = (type == ValueType.TIME || type == ValueType.LOCAL_DATETIME || type == ValueType.INSTANT) ? 3 : -1;
        return new RecordSnapshotSupport.FieldSpec(fd, ml, frac);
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
    private static IllegalStateException statePipelineRequired() {
        return new IllegalStateException(STATE_PIPELINE_REQUIRED);
    }
}

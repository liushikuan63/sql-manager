package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.sqlmanager.etl.connector.jdbc.DagOperatorFailure;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.core.FieldDefinition;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.core.TypedRecord;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Immutable equi JOIN plan. Every reader owns independent buckets and output counters. */
final class JoinOperator {
    private final List<RecordSnapshotSupport.FieldSpec> leftFields;
    private final List<RecordSnapshotSupport.FieldSpec> rightFields;
    private final RecordSchema rightSchema;
    private final List<Integer> leftKeyIndexes;
    private final List<Integer> rightKeyIndexes;
    private final List<Integer> projectIndexes;
    private final List<RecordSnapshotSupport.FieldSpec> output;
    private final RecordSchema outputSchema;
    private final boolean leftJoin;
    private final int maxOutputRows;
    private final int maxFanoutPerKey;
    private final long maxBufferBytes;
    private final int maxValueBytes;

    private JoinOperator(List<RecordSnapshotSupport.FieldSpec> leftFields, List<RecordSnapshotSupport.FieldSpec> rightFields,
                         RecordSchema rightSchema, List<Integer> leftKeyIndexes, List<Integer> rightKeyIndexes,
                         List<Integer> projectIndexes, List<RecordSnapshotSupport.FieldSpec> output, boolean leftJoin,
                         int maxOutputRows, int maxFanoutPerKey, long maxBufferBytes, int maxValueBytes) {
        this.leftFields = leftFields;
        this.rightFields = rightFields;
        this.rightSchema = rightSchema;
        this.leftKeyIndexes = leftKeyIndexes;
        this.rightKeyIndexes = rightKeyIndexes;
        this.projectIndexes = projectIndexes;
        this.output = List.copyOf(output);
        this.outputSchema = RecordSnapshotSupport.schema(output);
        this.leftJoin = leftJoin;
        this.maxOutputRows = maxOutputRows;
        this.maxFanoutPerKey = maxFanoutPerKey;
        this.maxBufferBytes = maxBufferBytes;
        this.maxValueBytes = maxValueBytes;
    }

    static JoinOperator compile(JsonNode config, List<RecordSnapshotSupport.FieldSpec> leftFields,
                                List<RecordSnapshotSupport.FieldSpec> rightFields, int maxValueBytes) throws IOException {
        WorkerJson.allowed(config, "type", "keys", "project", "maxOutputRows", "maxBufferBytes", "maxFanoutPerKey");
        boolean leftJoin = switch (WorkerJson.text(config, "type", 16, false)) {
            case "INNER" -> false;
            case "LEFT" -> true;
            default -> throw WorkerJson.invalid();
        };
        RecordSchema leftSchema = RecordSnapshotSupport.schema(leftFields);
        RecordSchema rightSchema = RecordSnapshotSupport.schema(rightFields);
        ArrayNode keys = WorkerJson.array(config, "keys", 1, 4);
        List<Integer> leftKeyIndexes = new ArrayList<>(keys.size());
        List<Integer> rightKeyIndexes = new ArrayList<>(keys.size());
        Set<String> uniqueLeft = new HashSet<>(), uniqueRight = new HashSet<>();
        for (JsonNode item : keys) {
            WorkerJson.fields(item, "left", "right");
            String left = WorkerJson.identifier(item, "left", false);
            String right = WorkerJson.identifier(item, "right", false);
            if (!uniqueLeft.add(left) || !uniqueRight.add(right)) throw WorkerJson.invalid();
            int leftIndex = DagKeys.index(leftSchema, left);
            int rightIndex = DagKeys.index(rightSchema, right);
            if (!DagKeys.compatible(leftFields.get(leftIndex), rightFields.get(rightIndex))) throw WorkerJson.invalid();
            leftKeyIndexes.add(leftIndex);
            rightKeyIndexes.add(rightIndex);
        }
        Set<String> outputNames = new HashSet<>();
        for (RecordSnapshotSupport.FieldSpec spec : leftFields) outputNames.add(spec.field().name());
        List<Integer> projectIndexes = new ArrayList<>();
        List<RecordSnapshotSupport.FieldSpec> output = new ArrayList<>(leftFields);
        if (config.has("project")) {
            ArrayNode project = WorkerJson.array(config, "project", 1, 16);
            Set<String> uniqueProject = new HashSet<>();
            for (JsonNode item : project) {
                WorkerJson.fields(item, "right", "as");
                String right = WorkerJson.identifier(item, "right", false);
                String as = WorkerJson.identifier(item, "as", false);
                if (!uniqueProject.add(right) || !outputNames.add(as)) throw WorkerJson.invalid();
                int index = DagKeys.index(rightSchema, right);
                projectIndexes.add(index);
                output.add(projected(rightFields.get(index), as, leftJoin));
            }
        } else {
            for (int index = 0; index < rightFields.size(); index++) {
                String name = rightFields.get(index).field().name();
                if (!outputNames.add(name)) throw WorkerJson.invalid();
                projectIndexes.add(index);
                output.add(projected(rightFields.get(index), name, leftJoin));
            }
        }
        int maxOutputRows = (int) SnapshotPlan.optionalInteger(config, "maxOutputRows", 10_000, 1, 100_000);
        long maxBufferBytes = SnapshotPlan.optionalInteger(config, "maxBufferBytes", 8_388_608L, 1024, 67_108_864);
        int maxFanoutPerKey = (int) SnapshotPlan.optionalInteger(config, "maxFanoutPerKey", 100, 1, 1000);
        return new JoinOperator(List.copyOf(leftFields), List.copyOf(rightFields), rightSchema,
                List.copyOf(leftKeyIndexes), List.copyOf(rightKeyIndexes), List.copyOf(projectIndexes), output,
                leftJoin, maxOutputRows, maxFanoutPerKey, maxBufferBytes, maxValueBytes);
    }

    private static RecordSnapshotSupport.FieldSpec projected(RecordSnapshotSupport.FieldSpec source, String name, boolean leftJoin) {
        FieldDefinition from = source.field();
        return new RecordSnapshotSupport.FieldSpec(new FieldDefinition(name, from.type(), leftJoin || from.nullable(),
                from.precision(), from.scale()), source.maxLength(), source.fractionalSecondPrecision());
    }

    List<RecordSnapshotSupport.FieldSpec> outputFields() { return List.copyOf(output); }

    final class Execution {
        private final Map<List<Object>, List<TypedRecord>> table = new HashMap<>();
        private long bytes;
        private long outputRows;

        /** One right row enters its insertion-ordered bucket. NULL keys never enter. */
        void build(TypedRecord row) throws Exception {
            List<Object> key = DagKeys.key(rightFields, rightKeyIndexes, row);
            if (key == null) return;
            long size = TransformChain.check(rightSchema, rightFields, row, maxValueBytes);
            List<TypedRecord> bucket = table.computeIfAbsent(key, ignored -> new ArrayList<>());
            if (bucket.size() == maxFanoutPerKey) throw new DagOperatorFailure(FailureCode.JOIN_CARDINALITY_EXCEEDED);
            if (bytes + size > maxBufferBytes) throw new DagOperatorFailure(FailureCode.JOIN_LIMIT_EXCEEDED);
            bucket.add(row);
            bytes += size;
        }

        /** Outputs expand in right-stream insertion order. */
        List<TypedRecord> apply(TypedRecord row) throws DagOperatorFailure {
            List<Object> key = DagKeys.key(leftFields, leftKeyIndexes, row);
            List<TypedRecord> bucket = key == null ? null : table.get(key);
            boolean matched = bucket != null && !bucket.isEmpty();
            if (!matched && !leftJoin) return List.of();
            // Reserve the entire fan-out before emitting, including a LEFT miss's null-padded row.
            int count = matched ? bucket.size() : 1;
            if (count > maxFanoutPerKey || outputRows + count > maxOutputRows) {
                throw new DagOperatorFailure(FailureCode.JOIN_CARDINALITY_EXCEEDED);
            }
            outputRows += count;
            if (!matched) return List.of(output(row, null));
            List<TypedRecord> result = new ArrayList<>(count);
            for (TypedRecord right : bucket) result.add(output(row, right));
            return result;
        }
    }

    private TypedRecord output(TypedRecord left, TypedRecord right) {
        List<Object> values = new ArrayList<>(leftFields.size() + projectIndexes.size());
        values.addAll(left.values());
        for (int index : projectIndexes) values.add(right == null ? null : right.get(index));
        return new TypedRecord(outputSchema, values);
    }
}

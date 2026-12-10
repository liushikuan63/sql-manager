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

/** EXP-11A bounded 1:1 LOOKUP state, built in read phase 1 and applied in phase 2. */
final class LookupOperator {
    private final List<RecordSnapshotSupport.FieldSpec> mainFields;
    private final List<RecordSnapshotSupport.FieldSpec> lookupFields;
    private final RecordSchema lookupSchema;
    private final List<Integer> mainKeyIndexes;
    private final List<Integer> lookupKeyIndexes;
    private final List<Integer> projectIndexes;
    private final List<RecordSnapshotSupport.FieldSpec> output;
    private final RecordSchema outputSchema;
    private final boolean failOnMissing;
    private final int maxRows;
    private final long maxBufferBytes;
    private final int maxValueBytes;
    private final Map<List<Object>, TypedRecord> table = new HashMap<>();
    private long rows;
    private long bytes;

    private LookupOperator(List<RecordSnapshotSupport.FieldSpec> mainFields, List<RecordSnapshotSupport.FieldSpec> lookupFields,
                           RecordSchema lookupSchema, List<Integer> mainKeyIndexes, List<Integer> lookupKeyIndexes,
                           List<Integer> projectIndexes, List<RecordSnapshotSupport.FieldSpec> output, boolean failOnMissing,
                           int maxRows, long maxBufferBytes, int maxValueBytes) {
        this.mainFields = mainFields;
        this.lookupFields = lookupFields;
        this.lookupSchema = lookupSchema;
        this.mainKeyIndexes = mainKeyIndexes;
        this.lookupKeyIndexes = lookupKeyIndexes;
        this.projectIndexes = projectIndexes;
        this.output = List.copyOf(output);
        this.outputSchema = RecordSnapshotSupport.schema(output);
        this.failOnMissing = failOnMissing;
        this.maxRows = maxRows;
        this.maxBufferBytes = maxBufferBytes;
        this.maxValueBytes = maxValueBytes;
    }

    static LookupOperator compile(JsonNode config, List<RecordSnapshotSupport.FieldSpec> mainFields,
                                  List<RecordSnapshotSupport.FieldSpec> lookupFields, int maxValueBytes) throws IOException {
        WorkerJson.allowed(config, "key", "match", "project", "onMissing", "maxRows", "maxBufferBytes");
        RecordSchema mainSchema = RecordSnapshotSupport.schema(mainFields);
        RecordSchema lookupSchema = RecordSnapshotSupport.schema(lookupFields);
        ArrayNode match = WorkerJson.array(config, "match", 1, 4);
        List<Integer> mainIndexes = new ArrayList<>(match.size());
        List<Integer> lookupIndexes = new ArrayList<>(match.size());
        List<String> mainNames = new ArrayList<>(match.size());
        Set<String> uniqueMain = new HashSet<>(), uniqueLookup = new HashSet<>();
        for (JsonNode item : match) {
            WorkerJson.fields(item, "main", "lookup");
            String main = WorkerJson.identifier(item, "main", false);
            String lookup = WorkerJson.identifier(item, "lookup", false);
            if (!uniqueMain.add(main) || !uniqueLookup.add(lookup)) throw WorkerJson.invalid();
            int mainIndex = DagKeys.index(mainSchema, main);
            int lookupIndex = DagKeys.index(lookupSchema, lookup);
            if (!DagKeys.compatible(mainFields.get(mainIndex), lookupFields.get(lookupIndex))) throw WorkerJson.invalid();
            mainIndexes.add(mainIndex);
            lookupIndexes.add(lookupIndex);
            mainNames.add(main);
        }
        if (config.has("key")) {
            ArrayNode declared = WorkerJson.array(config, "key", 1, 4);
            if (declared.size() != mainNames.size()) throw WorkerJson.invalid();
            for (int i = 0; i < declared.size(); i++) {
                if (!mainNames.get(i).equals(DagKeys.identifier(declared.get(i)))) throw WorkerJson.invalid();
            }
        }
        boolean failOnMissing = switch (WorkerJson.text(config, "onMissing", 16, false)) {
            case "FAIL" -> true;
            case "NULL" -> false;
            default -> throw WorkerJson.invalid();
        };
        ArrayNode project = WorkerJson.array(config, "project", 1, 16);
        List<Integer> projectIndexes = new ArrayList<>(project.size());
        Set<String> lookupProject = new HashSet<>();
        Set<String> outputNames = new HashSet<>();
        for (RecordSnapshotSupport.FieldSpec spec : mainFields) outputNames.add(spec.field().name());
        List<RecordSnapshotSupport.FieldSpec> output = new ArrayList<>(mainFields);
        for (JsonNode item : project) {
            WorkerJson.fields(item, "lookup", "as");
            String lookup = WorkerJson.identifier(item, "lookup", false);
            String as = WorkerJson.identifier(item, "as", false);
            if (!lookupProject.add(lookup) || !outputNames.add(as)) throw WorkerJson.invalid();
            int index = DagKeys.index(lookupSchema, lookup);
            projectIndexes.add(index);
            RecordSnapshotSupport.FieldSpec source = lookupFields.get(index);
            FieldDefinition from = source.field();
            output.add(new RecordSnapshotSupport.FieldSpec(new FieldDefinition(as, from.type(),
                    failOnMissing ? from.nullable() : true, from.precision(), from.scale()),
                    source.maxLength(), source.fractionalSecondPrecision()));
        }
        int maxRows = (int) SnapshotPlan.optionalInteger(config, "maxRows", 10_000, 1, 100_000);
        long maxBufferBytes = SnapshotPlan.optionalInteger(config, "maxBufferBytes", 8_388_608L, 1024, 67_108_864);
        return new LookupOperator(List.copyOf(mainFields), List.copyOf(lookupFields), lookupSchema,
                List.copyOf(mainIndexes), List.copyOf(lookupIndexes), List.copyOf(projectIndexes), output,
                failOnMissing, maxRows, maxBufferBytes, maxValueBytes);
    }

    List<RecordSnapshotSupport.FieldSpec> outputFields() { return List.copyOf(output); }

    /** Phase-1 build: one lookup row enters the table. NULL keys are ignored and never count as duplicates. */
    void build(TypedRecord row) throws Exception {
        List<Object> key = DagKeys.key(lookupFields, lookupKeyIndexes, row);
        if (key == null) return;
        long size = TransformChain.check(lookupSchema, lookupFields, row, maxValueBytes);
        if (table.containsKey(key)) throw new DagOperatorFailure(FailureCode.LOOKUP_DUPLICATE_KEY);
        if (rows == maxRows) throw new DagOperatorFailure(FailureCode.LOOKUP_LIMIT_EXCEEDED);
        if (bytes + size > maxBufferBytes) throw new DagOperatorFailure(FailureCode.LOOKUP_LIMIT_EXCEEDED);
        table.put(key, row);
        rows++;
        bytes += size;
    }

    /** Phase-2 lookup: returns the single output row, or null when onMissing=FAIL did not match. */
    TypedRecord apply(TypedRecord row) {
        List<Object> key = DagKeys.key(mainFields, mainKeyIndexes, row);
        TypedRecord match = key == null ? null : table.get(key);
        if (match == null) {
            if (failOnMissing) return null;
            List<Object> values = new ArrayList<>(row.size() + projectIndexes.size());
            values.addAll(row.values());
            for (int ignored : projectIndexes) values.add(null);
            return new TypedRecord(outputSchema, values);
        }
        List<Object> values = new ArrayList<>(row.size() + projectIndexes.size());
        values.addAll(row.values());
        for (int index : projectIndexes) values.add(match.get(index));
        return new TypedRecord(outputSchema, values);
    }

    void release() {
        table.clear();
        rows = 0;
        bytes = 0;
    }
}

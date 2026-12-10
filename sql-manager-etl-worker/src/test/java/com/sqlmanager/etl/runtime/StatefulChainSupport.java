package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.connector.jdbc.StateLimitExceeded;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.core.TypedRecord;
import org.junit.jupiter.api.function.Executable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Fixtures for the buffered operators. No file, JDBC or HTTP resource is opened. */
final class StatefulChainSupport {
    static final int BUDGET = 65_536;

    private StatefulChainSupport() { }

    static ObjectNode object() { return WorkerJson.JSON.createObjectNode(); }

    /** ObjectNode.set returns JsonNode, so keep the fluent type for nested test configs. */
    static ObjectNode set(ObjectNode target, String name, JsonNode value) {
        target.set(name, value);
        return target;
    }

    static ArrayNode array(JsonNode... nodes) {
        ArrayNode array = WorkerJson.JSON.createArrayNode();
        for (JsonNode node : nodes) array.add(node.deepCopy());
        return array;
    }

    static ObjectNode field(String name, String type) {
        ObjectNode field = object().put("name", name).put("type", type).put("nullable", true);
        switch (type) {
            case "DECIMAL" -> field.put("precision", 20).put("scale", 4);
            case "STRING", "BINARY" -> field.put("maxLength", 10_000);
            case "TIME", "LOCAL_DATETIME", "INSTANT" -> field.put("fractionalSecondPrecision", 9);
            default -> { }
        }
        return field;
    }

    static ObjectNode step(String id, String kind, JsonNode config, ArrayNode input, ArrayNode output) {
        ObjectNode step = object().put("nodeId", id).put("kind", kind);
        step.set("config", config.deepCopy());
        step.set("inputFields", input.deepCopy());
        step.set("outputFields", output.deepCopy());
        return step;
    }

    static ObjectNode sortKey(String name, String direction, String nulls) {
        return object().put("field", name).put("direction", direction).put("nulls", nulls);
    }

    static ObjectNode aggregate(String name, String function, String field) {
        ObjectNode node = object().put("name", name).put("function", function);
        if (field != null) node.put("field", field);
        return node;
    }

    static TypedRecord row(ArrayNode fields, Object... values) throws IOException {
        return new TypedRecord(RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(fields)),
                Arrays.asList(values));
    }

    static RecordSchema schema(ArrayNode fields) throws IOException {
        return RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(fields));
    }

    static TransformChain chain(ArrayNode source, ObjectNode step) throws IOException {
        return TransformChain.compileQuality(source, array(step), BUDGET, true);
    }

    /** Runs accept over every row, then finish, returning the rows finish flushed. */
    static List<TypedRecord> run(TransformChain chain, List<TypedRecord> rows) throws Exception {
        List<TypedRecord> output = new ArrayList<>();
        TransformChain.Execution execution = chain.execution(null);
        for (TypedRecord row : rows) execution.accept(row, output::add);
        execution.finish(output::add);
        return output;
    }

    static List<Object> values(List<TypedRecord> rows, String field) {
        List<Object> result = new ArrayList<>(rows.size());
        for (TypedRecord row : rows) result.add(row.get(field));
        return result;
    }

    static void assertStateLimit(Executable action) {
        StateLimitExceeded failure = assertThrows(StateLimitExceeded.class, action);
        assertEquals("STATE_LIMIT_EXCEEDED", failure.getMessage());
        assertNull(failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
    }

    static void assertInvalid(Executable action) {
        IOException failure = assertThrows(IOException.class, action);
        assertEquals("TRANSFORM_INVALID", failure.getMessage());
        assertNull(failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
    }

    static final ExecutionHooks HOOKS = new ExecutionHooks() {
        public void checkMayWrite() { }
        public CommitDecision beforeCommit() { throw new AssertionError("No transaction in these fixtures"); }
        public void afterCommit() { throw new AssertionError(); }
        public void afterRollback() { throw new AssertionError(); }
        public void outcomeUnknown() { throw new AssertionError(); }
    };

    /** A finite in-memory source that records whether it reached EOF and whether it was closed. */
    static final class ListSource implements RecordSource {
        private final List<TypedRecord> rows;
        boolean eof;
        boolean closed;
        ListSource(List<TypedRecord> rows) { this.rows = rows; }
        @Override public void read(RowConsumer consumer) throws Exception {
            for (TypedRecord row : rows) consumer.accept(row);
            eof = true;
        }
        @Override public void close() { closed = true; }
    }

    static ChainRecordSource source(RecordSource raw, TransformChain chain) {
        return new ChainRecordSource(raw, chain, HOOKS, System.nanoTime(), 10);
    }

    /** Cancels the calling thread exactly like a cooperative checkpoint would observe it. */
    static FailureCode cancelledCode(Executable action) {
        try {
            action.execute();
        } catch (ExecutionHooks.Halt halt) {
            return halt.code();
        } catch (Throwable other) {
            throw new AssertionError("Expected a cancellation halt, saw " + other, other);
        }
        throw new AssertionError("Expected a cancellation halt");
    }
}

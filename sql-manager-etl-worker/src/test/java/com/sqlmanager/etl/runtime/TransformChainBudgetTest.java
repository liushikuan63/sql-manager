package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.JdbcBudgets;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.TypedRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class TransformChainBudgetTest {
    private static final int VALUE_BYTES = 1_048_576;

    @ParameterizedTest
    @ValueSource(strings = {"BINARY", "STRING"})
    void mapAcceptsTheExactAggregateByteBoundary(String type) throws Exception {
        ArrayNode fields = fields(type, 1);
        int bytes = (int) (JdbcBudgets.DEFAULT_BATCH_BYTES / 256);
        TypedRecord result = expansion(fields, 256).apply(row(fields, value(type, bytes)));
        assertEquals(256, result.size());
        assertEquals(bytes, type.equals("BINARY") ? ((byte[]) result.get(255)).length : ((String) result.get(255)).length());
    }

    @ParameterizedTest
    @ValueSource(strings = {"BINARY", "STRING"})
    void mapRejectsAggregateBytesBeyondTheBoundary(String type) throws Exception {
        ArrayNode fields = fields(type, 1);
        int bytes = (int) (JdbcBudgets.DEFAULT_BATCH_BYTES / 256) + 1;
        TransformChain chain = expansion(fields, 256);
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> chain.apply(row(fields, value(type, bytes))));
        assertEquals("TRANSFORM_VALUE_INVALID", failure.getMessage());
    }

    @Test void mapCountsUtf8BytesRatherThanCharacterCount() throws Exception {
        ArrayNode fields = fields("STRING", 1);
        String value = "€".repeat(16_384);
        assertEquals(49_152, value.getBytes(StandardCharsets.UTF_8).length);
        TransformChain chain = expansion(fields, 171);
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> chain.apply(row(fields, value)));
        assertEquals("TRANSFORM_VALUE_INVALID", failure.getMessage());
    }

    @Test void oversizedSourceCannotBeHiddenByProjection() throws Exception {
        ArrayNode fields = fields("BINARY", 9);
        List<Object> values = new ArrayList<>();
        for (int i = 0; i < fields.size(); i++) values.add(new byte[VALUE_BYTES]);
        TypedRecord source = new TypedRecord(RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(fields)), values);
        TransformChain chain = expansion(fields, 1);
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> chain.apply(source));
        assertEquals("TRANSFORM_VALUE_INVALID", failure.getMessage());
    }

    @Test void binaryFanOutFailsSafelyUnderARestrictedHeapAndClosesTheSource() throws Exception {
        String executable = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win") ? "java.exe" : "java").toString();
        String classPath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Process process = new ProcessBuilder(executable, "-Xmx64m", "-cp", classPath, getClass().getName()).start();
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS), "Budget probe must terminate without exhausting the heap");
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
            String errors = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(0, process.exitValue(), errors);
            assertEquals("TRANSFORM_VALUE_INVALID;closed=true;emitted=0\n", output);
            assertEquals("", errors);
        } finally {
            if (process.isAlive()) { process.destroyForcibly(); process.waitFor(5, TimeUnit.SECONDS); }
        }
    }

    public static void main(String[] args) throws Exception {
        ArrayNode fields = fields("BINARY", 1);
        TransformChain transform = expansion(fields, 256);
        TypedRecord record = row(fields, new byte[600 * 1024]);
        AtomicBoolean closed = new AtomicBoolean();
        AtomicInteger emitted = new AtomicInteger();
        RecordSource raw = new RecordSource() {
            @Override public void read(RowConsumer consumer) throws Exception { consumer.accept(record); }
            @Override public void close() { closed.set(true); }
        };
        ExecutionHooks hooks = new ExecutionHooks() {
            @Override public void checkMayWrite() { }
            @Override public CommitDecision beforeCommit() { throw new AssertionError("Unexpected commit"); }
            @Override public void afterCommit() { throw new AssertionError("Unexpected commit"); }
            @Override public void afterRollback() { throw new AssertionError("Unexpected rollback hook"); }
            @Override public void outcomeUnknown() { throw new AssertionError("Unexpected unknown outcome"); }
        };
        try (ChainRecordSource source = new ChainRecordSource(raw, transform, hooks, System.nanoTime(), 10)) {
            source.read(ignored -> emitted.incrementAndGet());
            throw new AssertionError("Oversized expansion was accepted");
        } catch (IllegalArgumentException failure) {
            if (!"TRANSFORM_VALUE_INVALID".equals(failure.getMessage())) throw failure;
        }
        if (!closed.get() || emitted.get() != 0) throw new AssertionError("Source lifecycle or emission violated");
        System.out.println("TRANSFORM_VALUE_INVALID;closed=true;emitted=0");
    }

    private static ArrayNode fields(String type, int count) {
        ArrayNode fields = WorkerJson.JSON.createArrayNode();
        for (int i = 0; i < count; i++) fields.addObject().put("name", "f" + i).put("type", type)
                .put("nullable", false).put("maxLength", VALUE_BYTES);
        return fields;
    }

    private static Object value(String type, int bytes) {
        return type.equals("BINARY") ? new byte[bytes] : "a".repeat(bytes);
    }

    private static TypedRecord row(ArrayNode fields, Object value) throws Exception {
        return new TypedRecord(RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(fields)), List.of(value));
    }

    private static TransformChain expansion(ArrayNode input, int count) throws Exception {
        ArrayNode mappings = WorkerJson.JSON.createArrayNode();
        ArrayNode output = WorkerJson.JSON.createArrayNode();
        for (int i = 0; i < count; i++) {
            String name = "out" + i;
            mappings.addObject().put("source", "f0").put("target", name);
            output.add(input.get(0).deepCopy());
            ((ObjectNode) output.get(i)).put("name", name);
        }
        ObjectNode step = WorkerJson.JSON.createObjectNode().put("nodeId", "map").put("kind", "MAP");
        step.set("config", WorkerJson.JSON.createObjectNode().set("mappings", mappings));
        step.set("inputFields", input.deepCopy());
        step.set("outputFields", output);
        return TransformChain.compile(input, WorkerJson.JSON.createArrayNode().add(step), VALUE_BYTES);
    }
}

package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.TypedRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static com.sqlmanager.etl.runtime.FileRuntimeTestSupport.*;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

class FileSnapshotSourceTest {
    @TempDir Path temporary;

    @Test void realPosixFilesReadAllFormatsAndEmptyArraysWithoutSizeClamping() throws Exception {
        for (String format : List.of("CSV", "JSON_ARRAY", "NDJSON")) {
            String content = switch (format) {
                case "CSV" -> "id,amount\n1,1.2300\n";
                case "JSON_ARRAY" -> "[{\"id\":1,\"amount\":1.2300}]";
                default -> "{\"id\":1,\"amount\":1.2300}\n";
            };
            Path root = posixRoot(temporary);
            writeAsset(root, content);
            WorkerStart start = WorkerStart.parse(fileFrame(start(), root.toString(), content, format, defaultFields()));
            List<TypedRecord> rows = new ArrayList<>();
            try (RecordSource source = start.filePlan.source(start.fileRoot, null, 0L)) {
                source.read(rows::add);
                assertThrows(IllegalStateException.class, () -> source.read(rows::add));
            }
            assertEquals(1, rows.size());
            assertEquals(1L, rows.get(0).get("id"));
        }
        Path root = posixRoot(temporary);
        writeAsset(root, "[]");
        WorkerStart start = WorkerStart.parse(fileFrame(start(), root.toString(), "[]", "JSON_ARRAY", defaultFields()));
        try (RecordSource source = start.filePlan.source(start.fileRoot, null, 0L)) {
            source.read(row -> fail("empty asset must produce no rows"));
        }
    }

    @Test void enforcesUnicodeCodePointsAndDecodedBinaryLengthEvenForUnmappedFields() throws Exception {
        ObjectNode text = field("STRING").put("maxLength", 1);
        List<TypedRecord> rows = read(text, "\"😀\"");
        assertEquals("😀", rows.get(0).get("extra"));
        assertThrows(IllegalArgumentException.class, () -> read(text, "\"😀a\""));
        assertThrows(IllegalArgumentException.class, () -> read(text, "\"ab\""));
        ObjectNode binary = field("BINARY").put("maxLength", 1);
        assertArrayEquals(new byte[]{1}, (byte[]) read(binary, "\"AQ==\"").get(0).get("extra"));
        assertThrows(IllegalArgumentException.class, () -> read(binary, "\"AQI=\""));
    }

    @Test void temporalValuesMustBeExactlyRepresentableAtDeclaredPrecision() throws Exception {
        for (String type : List.of("TIME", "LOCAL_DATETIME", "INSTANT")) {
            String prefix = type.equals("TIME") ? "12:34:56" : "2026-01-02T12:34:56";
            String suffix = type.equals("INSTANT") ? "Z" : "";
            ObjectNode field = field(type).put("fractionalSecondPrecision", 3);
            assertEquals(1, read(field, "\"" + prefix + ".123000000" + suffix + "\"").size());
            assertThrows(IllegalArgumentException.class, () -> read(field, "\"" + prefix + ".123000001" + suffix + "\""));
            field.put("fractionalSecondPrecision", 0);
            assertEquals(1, read(field, "\"" + prefix + ".000000000" + suffix + "\"").size());
            assertThrows(IllegalArgumentException.class, () -> read(field, "\"" + prefix + ".000000001" + suffix + "\""));
            field.put("fractionalSecondPrecision", 9);
            assertEquals(1, read(field, "\"" + prefix + ".123456789" + suffix + "\"").size());
        }
    }

    @Test void coreDecimalNullAndExactTypeChecksAreNotBypassed() throws Exception {
        ObjectNode decimal = field("DECIMAL").put("precision", 4).put("scale", 2);
        assertEquals(1, read(decimal, "12.34").size());
        assertThrows(Exception.class, () -> read(decimal, "12.340"));
        assertThrows(Exception.class, () -> read(decimal, "123.45"));
        assertThrows(Exception.class, () -> read(decimal, "null"));
        assertThrows(Exception.class, () -> read(field("BOOLEAN"), "\"true\""));
        assertThrows(Exception.class, () -> read(field("INT64"), "1.5"));
        ObjectNode nullable = field("STRING").put("maxLength", 1).put("nullable", true);
        assertNull(read(nullable, "null").get(0).get("extra"));
    }

    @Test void consumerFailureIdentityAndDelegateCloseFailureArePreserved() throws Exception {
        Path root = posixRoot(temporary);
        String content = "[{\"id\":1,\"amount\":1.2300}]";
        writeAsset(root, content);
        WorkerStart start = WorkerStart.parse(fileFrame(start(), root.toString(), content, "JSON_ARRAY", defaultFields()));
        IOException marker = new IOException("consumer-marker");
        AtomicInteger calls = new AtomicInteger();
        try (RecordSource source = start.filePlan.source(start.fileRoot, null, 0L)) {
            assertSame(marker, assertThrows(IOException.class, () -> source.read(row -> {
                calls.incrementAndGet();
                throw marker;
            })));
        }
        assertEquals(1, calls.get());
        Path secondRoot = posixRoot(temporary);
        writeAsset(secondRoot, content);
        WorkerStart second = WorkerStart.parse(fileFrame(start(), secondRoot.toString(), content, "JSON_ARRAY", defaultFields()));
        RecordSource source = second.filePlan.source(second.fileRoot, null, 0L);
        source.read(row -> { });
        Files.delete(secondRoot.resolve(ASSET + ".blob"));
        IOException failure = assertThrows(IOException.class, source::close);
        assertSame(failure, assertThrows(IOException.class, source::close));
    }

    @Test void frozenSinkBudgetsAreAppliedToFileRowsAndFields() throws Exception {
        Path root = posixRoot(temporary);
        String content = "[{\"id\":1,\"amount\":1},{\"id\":2,\"amount\":2}]";
        writeAsset(root, content);
        ObjectNode frame = fileFrame(start(), root.toString(), content, "JSON_ARRAY", defaultFields());
        ((ObjectNode) frame.at("/snapshot/definition/nodes/2/config")).put("maxRows", 1);
        ((ObjectNode) frame.at("/snapshot/plan/budgets")).put("maxRows", 1);
        WorkerStart start = WorkerStart.parse(rehash(frame));
        try (RecordSource source = start.filePlan.source(start.fileRoot, null, 0L)) {
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> source.read(row -> { }));
            assertTrue(failure.getMessage().startsWith("JSON_ROWS "));
        }
        Path secondRoot = posixRoot(temporary);
        String wide = "[{\"id\":1,\"amount\":1,\"extra\":\"" + "x".repeat(1025) + "\"}]";
        writeAsset(secondRoot, wide);
        ArrayNode fields = defaultFields();
        fields.add(field("STRING").put("maxLength", 2000));
        ObjectNode secondFrame = fileFrame(start(), secondRoot.toString(), wide, "JSON_ARRAY", fields);
        ((ObjectNode) secondFrame.at("/snapshot/definition/nodes/2/config")).put("maxValueBytes", 1024);
        ((ObjectNode) secondFrame.at("/snapshot/plan/budgets")).put("maxValueBytes", 1024);
        WorkerStart second = WorkerStart.parse(rehash(secondFrame));
        try (RecordSource source = second.filePlan.source(second.fileRoot, null, 0L)) {
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> source.read(row -> { }));
            assertTrue(failure.getMessage().startsWith("JSON_FIELD_BYTES "));
        }
    }

    @Test void protocolTwoFileChainTransformsBeforeDeliveryAndChecksFilteredRows() throws Exception {
        Path root = posixRoot(temporary);
        String content = "[{\"id\":1,\"amount\":1.2300},{\"id\":2,\"amount\":2.5000}]";
        writeAsset(root, content);
        WorkerStart start = WorkerStart.parse(fileChainFrame(start(), root.toString(), content, "JSON_ARRAY", defaultFields()));
        List<TypedRecord> rows = new ArrayList<>();
        try (RecordSource source = start.filePlan.source(root.toString(), permissiveHooks(), System.nanoTime())) {
            source.read(rows::add);
        }
        assertEquals(1, rows.size());
        assertEquals(List.of("row_id", "total"), rows.get(0).schema().fields().stream().map(field -> field.name()).toList());
        assertEquals(2L, rows.get(0).get("row_id"));
        assertEquals(new java.math.BigDecimal("2.5000"), rows.get(0).get("total"));

        String invalid = "[{\"id\":1,\"amount\":1.123456789},{\"id\":2,\"amount\":2.5000}]";
        Path invalidRoot = posixRoot(temporary);
        writeAsset(invalidRoot, invalid);
        WorkerStart invalidStart = WorkerStart.parse(fileChainFrame(start(), invalidRoot.toString(), invalid, "JSON_ARRAY", defaultFields()));
        try (RecordSource source = invalidStart.filePlan.source(invalidRoot.toString(), permissiveHooks(), System.nanoTime())) {
            assertThrows(IllegalArgumentException.class, () -> source.read(rows::add));
        }
    }

    private static ExecutionHooks permissiveHooks() {
        return new ExecutionHooks() {
            @Override public void checkMayWrite() { }
            @Override public CommitDecision beforeCommit() { return CommitDecision.ACKNOWLEDGED; }
            @Override public void afterCommit() { }
            @Override public void afterRollback() { }
            @Override public void outcomeUnknown() { }
        };
    }

    private List<TypedRecord> read(ObjectNode extra, String jsonValue) throws Exception {
        Path root = posixRoot(temporary);
        String content = "[{\"id\":1,\"amount\":1.2300,\"extra\":" + jsonValue + "}]";
        writeAsset(root, content);
        ArrayNode fields = defaultFields();
        fields.add(extra.deepCopy());
        WorkerStart start = WorkerStart.parse(fileFrame(start(), root.toString(), content, "JSON_ARRAY", fields));
        List<TypedRecord> rows = new ArrayList<>();
        try (RecordSource source = start.filePlan.source(start.fileRoot, null, 0L)) { source.read(rows::add); }
        return rows;
    }

    private static ObjectNode field(String type) {
        return WorkerJson.JSON.createObjectNode().put("name", "extra").put("type", type).put("nullable", false);
    }
}

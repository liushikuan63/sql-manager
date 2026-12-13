package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.core.TypedRecord;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Java 21 content producer for the explicit Java 8 interop gate. The production encoder and
 * seal are exercised through MemoryOutput; these bytes do not prove physical publication,
 * source EOF, runtime admission, RESULT/ACK or parent confirmation.
 */
class RejectContentProducerIT {
    private static final long[] GENERATIONS = {1L, 9007199254740993L, Long.MAX_VALUE};
    private static final String TEXT = "中文😀\n\"quoted\"\\tail\t\r\b\f";
    private static final String DECIMAL = "12345678901234567890.12340000";
    private static final byte[] BINARY = {0, 1, 127, (byte) 128, (byte) 255};

    @Test void exportsSealedTypedContentAndOwningSnapshotForJava8Consumer() throws Exception {
        String directory = System.getenv("ETL_REJECT_CONTENT_WIRE_DIR");
        assertNotNull(directory, "ETL_REJECT_CONTENT_WIRE_DIR is required for this explicit IT");
        assertFalse(directory.trim().isEmpty(), "An explicit content wire directory is required");
        Path root = Path.of(directory);
        assertTrue(root.isAbsolute());
        assertTrue(Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS));
        assertFalse(Files.isSymbolicLink(root));
        try (Stream<Path> children = Files.list(root)) {
            assertEquals(0L, children.count(), "The producer never overwrites an earlier wire fixture");
        }

        ObjectNode manifest = WorkerJson.JSON.createObjectNode().put("schemaVersion", 1);
        ArrayNode files = manifest.putArray("files");
        for (int index = 0; index < GENERATIONS.length; index++) {
            boolean compound = index != 0, empty = index == 2;
            ObjectNode frame = frame(compound, empty, GENERATIONS[index]);
            RejectFileOutputSnapshotPlan snapshot = RejectFileOutputSnapshotPlan.parse(frame.get("snapshot"));
            RejectArtifactPlan plan = snapshot.derive(frame.get("runId").textValue(),
                    frame.get("generation").longValue(), frame.get("snapshotHash").textValue());
            assertEquals(compound ? null : Integer.valueOf(0), plan.fieldIndex());
            assertEquals(empty ? 0L : 3L, plan.budget().maxRows());
            assertNineTypesAndNullableBranches((ArrayNode) frame.at("/snapshot/plan/source/fields"));

            RejectArtifactWriterTest.MemoryOutput memory = new RejectArtifactWriterTest.MemoryOutput();
            byte[] raw;
            ObjectNode descriptor;
            try (RejectArtifactWriter writer = new RejectArtifactWriter(plan, memory, () -> { })) {
                TransformChain.Execution execution = snapshot.transform().execution(new NodeMetrics(), writer);
                if (!empty) for (TypedRecord row : rows(plan)) assertNull(execution.apply(row));
                execution.finish();
                descriptor = writer.seal().json();
                raw = memory.data.toByteArray();
                assertEquals(RejectArtifactWriter.State.SEALED, writer.observation().state());
                assertEquals(empty ? 0L : 3L, descriptor.get("rowCount").longValue());
                assertEquals(raw.length, descriptor.get("sizeBytes").longValue());
                assertEquals(hash(raw), descriptor.get("sha256").textValue());
                assertEquals(0, memory.publishes, "Memory sealing must not be reported as publication");
            }
            assertEquals(1, memory.finishes);
            assertEquals(1, memory.discards);
            assertEquals(0, memory.publishes);
            assertEquals(1, memory.closes);
            if (empty) assertArrayEquals(new byte[0], raw);
            else {
                String encoded = new String(raw, StandardCharsets.UTF_8);
                assertEquals(3L, encoded.chars().filter(value -> value == '\n').count());
                assertTrue(encoded.endsWith("\n"));
                assertFalse(encoded.contains("\r"));
                assertTrue(encoded.contains("\"amount\":" + DECIMAL));
                // Streaming consumers must preserve this legal final scale without BigDecimal(String).
                assertTrue(encoded.contains("\"amount\":0E+2147483648"));
                assertTrue(encoded.contains(".123456789"));
            }

            String stem = "content-" + (index + 1);
            ObjectNode bundle = WorkerJson.JSON.createObjectNode().put("fixtureVersion", 1)
                    .put("contentFilename", stem + ".ndjson");
            bundle.set("snapshot", frame.get("snapshot").deepCopy());
            bundle.putObject("execution").put("runId", frame.get("runId").textValue())
                    .put("generation", GENERATIONS[index]).put("snapshotHash", frame.get("snapshotHash").textValue());
            bundle.set("identity", plan.identity());
            bundle.set("descriptor", descriptor);
            write(root, files, stem + ".json", WorkerJson.JSON.writeValueAsBytes(bundle));
            write(root, files, stem + ".ndjson", raw);
        }
        assertEquals(6, files.size());
        Files.write(root.resolve("manifest.json"), WorkerJson.JSON.writeValueAsBytes(manifest), StandardOpenOption.CREATE_NEW);
        try (Stream<Path> children = Files.list(root)) { assertEquals(7L, children.count()); }
    }

    private static ObjectNode frame(boolean compound, boolean empty, long generation) {
        ObjectNode frame = RejectSnapshotPlanTest.frame(compound);
        frame.put("generation", generation);
        ArrayNode fields = fields();
        object(frame, "/snapshot/definition/nodes/0/config").set("fields", fields.deepCopy());
        ObjectNode guard = object(frame, "/snapshot/definition/nodes/1/config");
        ObjectNode predicate = guard.putObject("predicate");
        // Every synthetic non-null id violates both equivalent rules. Compound attribution stays null.
        if (compound) predicate.put("op", "NOT").putObject("arg").put("op", "IS_NOT_NULL").put("field", "id");
        else predicate.put("op", "IS_NULL").put("field", "id");
        object(frame, "/snapshot/definition/nodes/1/config/quality").put("maxFailures", empty ? 0 : 3);
        object(frame, "/snapshot/plan/source").set("fields", fields.deepCopy());
        ObjectNode plan = object(frame, "/snapshot/plan");
        plan.set("outputFields", fields.deepCopy());
        ObjectNode step = object(frame, "/snapshot/plan/steps/0");
        step.set("config", guard.deepCopy());
        step.set("inputFields", fields.deepCopy());
        step.set("outputFields", fields.deepCopy());
        ArrayNode mappings = plan.putArray("mappings");
        for (JsonNode field : fields) mappings.addObject().put("source", field.get("name").textValue())
                .put("target", field.get("name").textValue());
        ObjectNode reject = object(frame, "/snapshot/plan/reject");
        reject.set("recordFields", fields.deepCopy());
        reject.put("recordSchemaHash", WorkerJson.snapshotHash(fields));
        object(frame, "/snapshot/plan/reject/budget").put("maxRows", empty ? 0 : 3);
        return HttpFileOutputTestSupport.rebind(frame);
    }

    private static ArrayNode fields() {
        ArrayNode fields = FileRuntimeTestSupport.defaultFields();
        ((ObjectNode) fields.get(1)).put("nullable", true);
        fields.addObject().put("name", "text").put("type", "STRING").put("nullable", true).put("maxLength", 128);
        fields.addObject().put("name", "binary").put("type", "BINARY").put("nullable", true).put("maxLength", 32);
        for (String type : List.of("TIME", "LOCAL_DATETIME", "INSTANT")) fields.addObject().put("name", "f_" + type)
                .put("type", type).put("nullable", true).put("fractionalSecondPrecision", 9);
        fields.addObject().put("name", "flag").put("type", "BOOLEAN").put("nullable", true);
        fields.addObject().put("name", "day").put("type", "DATE").put("nullable", true);
        fields.addObject().put("name", "nullable_id").put("type", "INT64").put("nullable", true);
        return fields;
    }

    private static List<TypedRecord> rows(RejectArtifactPlan plan) {
        BigDecimal zero = new BigDecimal(BigInteger.ZERO, Integer.MIN_VALUE);
        assertEquals(Integer.MIN_VALUE, zero.scale());
        assertEquals("0E+2147483648", zero.toString());
        return List.of(new TypedRecord(plan.schema(), Arrays.asList(Long.MIN_VALUE, new BigDecimal(DECIMAL), TEXT,
                        BINARY, LocalTime.parse("12:34:56.123456789"), LocalDateTime.parse("2024-02-29T12:34:56.123456789"),
                        Instant.parse("2024-02-29T12:34:56.123456789Z"), true, LocalDate.parse("2024-02-29"), Long.MAX_VALUE)),
                new TypedRecord(plan.schema(), Arrays.asList(Long.MAX_VALUE, zero, "", new byte[0],
                        LocalTime.MIDNIGHT, LocalDateTime.parse("2000-01-01T00:00:00"), Instant.EPOCH,
                        false, LocalDate.parse("1970-01-01"), Long.MIN_VALUE)),
                new TypedRecord(plan.schema(), Arrays.asList(0L, null, null, null, null, null, null, null, null, null)));
    }

    private static void assertNineTypesAndNullableBranches(ArrayNode fields) {
        Set<String> all = new HashSet<>(), nullable = new HashSet<>();
        for (JsonNode field : fields) {
            String type = field.get("type").textValue();
            all.add(type);
            if (field.get("nullable").booleanValue()) nullable.add(type);
        }
        assertEquals(new HashSet<>(List.of("INT64", "DECIMAL", "STRING", "BINARY", "TIME", "LOCAL_DATETIME",
                "INSTANT", "BOOLEAN", "DATE")), all);
        assertEquals(all, nullable);
    }

    private static ObjectNode object(ObjectNode frame, String pointer) { return (ObjectNode) frame.at(pointer); }
    private static String hash(byte[] raw) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
    }
    private static void write(Path root, ArrayNode files, String name, byte[] raw) throws Exception {
        Files.write(root.resolve(name), raw, StandardOpenOption.CREATE_NEW);
        assertArrayEquals(raw, Files.readAllBytes(root.resolve(name)));
        files.addObject().put("path", name).put("bytes", raw.length).put("sha256", hash(raw));
    }
}

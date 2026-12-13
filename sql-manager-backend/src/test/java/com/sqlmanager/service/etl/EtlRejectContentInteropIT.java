package com.sqlmanager.service.etl;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Java 8 consumes the exact manifested Java 21 writer bytes, using a Plan independently
 * derived from the owning snapshot. MemoryOutput is not physical publish or runtime acceptance.
 */
class EtlRejectContentInteropIT {
    private static final String RUN = "12345678-1234-4234-9234-123456789abc";
    private static final long[] GENERATIONS = {1L, 9007199254740993L, Long.MAX_VALUE};
    private static final String TEXT = "中文😀\n\"quoted\"\\tail\t\r\b\f";
    private static final String DECIMAL = "12345678901234567890.12340000";
    private static final byte[] BINARY = {0, 1, 127, (byte) 128, (byte) 255};
    private static final String[] NAMES = {"id", "amount", "text", "binary", "f_TIME", "f_LOCAL_DATETIME",
            "f_INSTANT", "flag", "day", "nullable_id"};

    @Test void verifiesActualJava21ContentAgainstTheJava8SnapshotDerivedPlan() throws Exception {
        String directory = System.getenv("ETL_REJECT_CONTENT_WIRE_DIR");
        assertNotNull(directory, "Run the explicit Java 21 producer before this Java 8 IT");
        assertFalse(directory.trim().isEmpty(), "ETL_REJECT_CONTENT_WIRE_DIR is required");
        Path root = Paths.get(directory);
        assertTrue(root.isAbsolute());
        assertTrue(Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS));
        assertFalse(Files.isSymbolicLink(root));
        verifyManifest(root);

        for (int index = 0; index < GENERATIONS.length; index++) {
            boolean compound = index != 0, empty = index == 2;
            String stem = "content-" + (index + 1);
            ObjectNode bundle = read(root.resolve(stem + ".json"));
            EtlGraphContract.fields(bundle, "fixtureVersion", "snapshot", "execution", "identity", "descriptor", "contentFilename");
            assertEquals(6, bundle.size());
            assertEquals(1, EtlGraphContract.integer(bundle, "fixtureVersion", 1, 1));
            assertEquals(stem + ".ndjson", bundle.get("contentFilename").textValue());
            JsonNode execution = bundle.get("execution");
            EtlGraphContract.fields(execution, "runId", "generation", "snapshotHash");
            assertEquals(3, execution.size());
            assertEquals(RUN, execution.get("runId").textValue());
            assertEquals(GENERATIONS[index], EtlGraphContract.integer(execution, "generation", 1, Long.MAX_VALUE));
            assertEquals(EtlJdbcCompiler.hash(canonical(bundle.get("snapshot"))), execution.get("snapshotHash").textValue());

            EtlRejectArtifactContract.Plan plan = EtlRejectSnapshotContract.derive(bundle.get("snapshot"),
                    execution.get("runId").textValue(), execution.get("generation").longValue(),
                    execution.get("snapshotHash").textValue());
            assertEquals(canonical(bundle.get("identity")), canonical(plan.identity()));
            assertEquals(compound, plan.identity().get("fieldIndex").isNull());
            if (!compound) assertEquals(0, plan.identity().get("fieldIndex").intValue());
            assertNotEquals(plan.identity().get("mainArtifactId"), plan.identity().get("artifactId"));
            assertEquals(empty ? 0L : 3L, plan.budget().get("maxRows").longValue());
            assertNineTypesAndNullableBranches(plan.recordFields());

            ObjectNode descriptor = EtlRejectArtifactContract.descriptor(bundle.get("descriptor"), plan);
            assertEquals(canonical(bundle.get("descriptor")), canonical(descriptor));
            ObjectNode descriptorIdentity = descriptor.deepCopy();
            descriptorIdentity.remove(Arrays.asList("rowCount", "sizeBytes", "sha256"));
            assertEquals(canonical(plan.identity()), canonical(descriptorIdentity));
            Path content = root.resolve(bundle.get("contentFilename").textValue());
            byte[] raw = Files.readAllBytes(content);
            assertEquals(empty ? 0L : 3L, descriptor.get("rowCount").longValue());
            assertEquals(raw.length, descriptor.get("sizeBytes").longValue());
            assertEquals(hash(raw), descriptor.get("sha256").textValue());
            try (FileChannel input = FileChannel.open(content, StandardOpenOption.READ)) {
                EtlRejectContentVerifier.verify(input, plan, descriptor);
                assertEquals(raw.length, input.position());
            }
            assertArrayEquals(raw, Files.readAllBytes(content), "Consumption must not replace the producer bytes");
            if (empty) {
                assertArrayEquals(new byte[0], raw);
                assertEquals(EtlJdbcCompiler.hash(""), descriptor.get("sha256").textValue());
            } else assertBoundaryContent(raw, compound);
        }
        verifyManifest(root);
    }

    private static void verifyManifest(Path root) throws Exception {
        ObjectNode manifest = read(root.resolve("manifest.json"));
        EtlGraphContract.fields(manifest, "schemaVersion", "files");
        assertEquals(2, manifest.size());
        assertEquals(1, EtlGraphContract.integer(manifest, "schemaVersion", 1, 1));
        JsonNode entries = manifest.get("files");
        assertTrue(entries.isArray());
        assertEquals(6, entries.size());
        Set<String> expected = new HashSet<>();
        for (int index = 1; index <= 3; index++) {
            expected.add("content-" + index + ".json");
            expected.add("content-" + index + ".ndjson");
        }
        Set<String> seen = new HashSet<>();
        for (JsonNode entry : entries) {
            EtlGraphContract.fields(entry, "path", "bytes", "sha256");
            assertEquals(3, entry.size());
            String name = entry.get("path").textValue();
            assertTrue(expected.contains(name), "Only the six explicit payload/control files are allowed");
            assertTrue(seen.add(name));
            Path file = root.resolve(name);
            assertTrue(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS));
            assertFalse(Files.isSymbolicLink(file));
            byte[] raw = Files.readAllBytes(file);
            assertEquals(raw.length, EtlGraphContract.integer(entry, "bytes", 0, Long.MAX_VALUE));
            assertEquals(hash(raw), entry.get("sha256").textValue());
        }
        assertEquals(expected, seen);
        expected.add("manifest.json");
        try (Stream<Path> children = Files.list(root)) {
            assertEquals(expected, children.map(path -> path.getFileName().toString()).collect(Collectors.toSet()));
        }
    }

    private static void assertNineTypesAndNullableBranches(ArrayNode fields) {
        assertEquals(NAMES.length, fields.size());
        Set<String> all = new HashSet<>(), nullable = new HashSet<>();
        for (int index = 0; index < fields.size(); index++) {
            JsonNode field = fields.get(index);
            assertEquals(NAMES[index], field.get("name").textValue());
            String type = field.get("type").textValue();
            all.add(type);
            if (field.get("nullable").booleanValue()) nullable.add(type);
        }
        assertEquals(new HashSet<>(Arrays.asList("INT64", "DECIMAL", "STRING", "BINARY", "TIME", "LOCAL_DATETIME",
                "INSTANT", "BOOLEAN", "DATE")), all);
        assertEquals(all, nullable);
        assertEquals(30, fields.get(1).get("precision").intValue());
        assertEquals(8, fields.get(1).get("scale").intValue());
        for (int index = 4; index <= 6; index++) assertEquals(9, fields.get(index).get("fractionalSecondPrecision").intValue());
    }

    /** Numeric token text is intentional: BigDecimal(String) cannot parse the legal MIN_SCALE zero. */
    private static void assertBoundaryContent(byte[] raw, boolean compound) throws Exception {
        String text = new String(raw, StandardCharsets.UTF_8);
        assertTrue(text.endsWith("\n"));
        assertFalse(text.contains("\r"));
        int lf = 0;
        for (byte value : raw) if (value == '\n') lf++;
        assertEquals(3, lf);
        try (JsonParser parser = EtlFileOutputTestSupport.JSON.getFactory().createParser(raw)) {
            for (int row = 0; row < 3; row++) {
                assertEquals(JsonToken.START_OBJECT, parser.nextToken());
                scalar(parser, "schemaVersion", JsonToken.VALUE_NUMBER_INT, "1");
                scalar(parser, "nodeId", JsonToken.VALUE_STRING, "guard");
                scalar(parser, "ruleIndex", JsonToken.VALUE_NUMBER_INT, "0");
                scalar(parser, "fieldIndex", compound ? JsonToken.VALUE_NULL : JsonToken.VALUE_NUMBER_INT, compound ? "null" : "0");
                field(parser, "record");
                assertEquals(JsonToken.START_OBJECT, parser.nextToken());
                scalar(parser, "id", JsonToken.VALUE_NUMBER_INT,
                        row == 0 ? Long.toString(Long.MIN_VALUE) : row == 1 ? Long.toString(Long.MAX_VALUE) : "0");
                if (row == 2) {
                    for (int index = 1; index < NAMES.length; index++) scalar(parser, NAMES[index], JsonToken.VALUE_NULL, "null");
                } else {
                    scalar(parser, "amount", JsonToken.VALUE_NUMBER_FLOAT, row == 0 ? DECIMAL : "0E+2147483648");
                    scalar(parser, "text", JsonToken.VALUE_STRING, row == 0 ? TEXT : "");
                    scalar(parser, "binary", JsonToken.VALUE_STRING, row == 0 ? Base64.getEncoder().encodeToString(BINARY) : "");
                    scalar(parser, "f_TIME", JsonToken.VALUE_STRING, row == 0 ? "12:34:56.123456789" : "00:00:00");
                    scalar(parser, "f_LOCAL_DATETIME", JsonToken.VALUE_STRING,
                            row == 0 ? "2024-02-29T12:34:56.123456789" : "2000-01-01T00:00:00");
                    scalar(parser, "f_INSTANT", JsonToken.VALUE_STRING,
                            row == 0 ? "2024-02-29T12:34:56.123456789Z" : "1970-01-01T00:00:00Z");
                    scalar(parser, "flag", row == 0 ? JsonToken.VALUE_TRUE : JsonToken.VALUE_FALSE, row == 0 ? "true" : "false");
                    scalar(parser, "day", JsonToken.VALUE_STRING, row == 0 ? "2024-02-29" : "1970-01-01");
                    scalar(parser, "nullable_id", JsonToken.VALUE_NUMBER_INT,
                            row == 0 ? Long.toString(Long.MAX_VALUE) : Long.toString(Long.MIN_VALUE));
                }
                assertEquals(JsonToken.END_OBJECT, parser.nextToken());
                assertEquals(JsonToken.END_OBJECT, parser.nextToken());
            }
            assertNull(parser.nextToken());
        }
    }

    private static void scalar(JsonParser parser, String name, JsonToken token, String text) throws Exception {
        field(parser, name);
        assertEquals(token, parser.nextToken(), name);
        assertEquals(text, parser.getText(), name);
    }
    private static void field(JsonParser parser, String name) throws Exception {
        assertEquals(JsonToken.FIELD_NAME, parser.nextToken());
        assertEquals(name, parser.currentName());
    }
    private static ObjectNode read(Path path) throws Exception {
        assertTrue(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS));
        assertFalse(Files.isSymbolicLink(path));
        return EtlGraphContract.readObject(new ByteArrayInputStream(Files.readAllBytes(path)));
    }
    private static String canonical(JsonNode value) { return EtlGraphContract.canonical(value).toString(); }
    private static String hash(byte[] raw) throws Exception {
        StringBuilder result = new StringBuilder(64);
        for (byte value : MessageDigest.getInstance("SHA-256").digest(raw)) {
            result.append(Character.forDigit((value & 255) >>> 4, 16));
            result.append(Character.forDigit(value & 15, 16));
        }
        return result.toString();
    }
}

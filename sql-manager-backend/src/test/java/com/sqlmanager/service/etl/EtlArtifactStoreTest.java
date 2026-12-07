package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class EtlArtifactStoreTest {
    @TempDir Path temporary;

    @Test
    void unsupportedHostFailsClosedWithoutCreatingARootForEitherFormat() {
        assumeTrue(!nativeHost(), "Unsupported-host assertion applies only to a non-POSIX host");
        Path root = temporary.resolve("never-created");
        EtlArtifactStore store = new EtlArtifactStore(root.toString());
        for (ObjectNode snapshot : new ObjectNode[]{EtlFileOutputTestSupport.snapshot(), EtlFileOutputTestSupport.jsonSnapshot()}) {
            EtlFlowException error = assertThrows(EtlFlowException.class, () -> store.checkReady(snapshot));
            assertEquals("ETL_FILE_OUTPUT_HOST_UNSUPPORTED", error.getCode());
            assertFalse(Files.exists(root));
        }
    }

    @Nested
    class NativePublication {
        private Path root;
        private EtlArtifactStore store;

        @BeforeEach
        void secureRoot() throws Exception {
            assumeTrue(nativeHost(), "Positive publication requires native POSIX/unix file identity; skipped is not passed");
            root = Files.createDirectory(temporary.resolve("artifacts"),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            EtlFileRoot.open(root.toString());
            store = new EtlArtifactStore(root.toString());
        }

        @ParameterizedTest
        @ValueSource(strings = {"CSV", "JSON_ARRAY", "NDJSON"})
        void confirmsInspectsAndOpensOnlyTheVersionBoundExtension(String formatName) throws Exception {
            EtlArtifactFormat format = EtlArtifactFormat.fromName(formatName);
            ObjectNode snapshot = snapshot(format);
            String body = format == EtlArtifactFormat.NDJSON ? "{\"key\":9223372036854775807}\n"
                    : format == EtlArtifactFormat.JSON_ARRAY ? "[{\"key\":9007199254740993}]" : "key\r\n9007199254740993\r\n";
            ObjectNode descriptor = descriptor(snapshot, body);
            String artifactId = descriptor.path("artifactId").asText();
            write(root.resolve(artifactId + format.extension()), body);

            ObjectNode confirmed = store.confirm(snapshot, EtlFileOutputTestSupport.RUN, 2L,
                    EtlFileOutputTestSupport.hash(snapshot), descriptor);
            assertEquals(confirmed, store.confirm(snapshot, EtlFileOutputTestSupport.RUN, 2L,
                    EtlFileOutputTestSupport.hash(snapshot), descriptor));
            ObjectNode found = store.inspect(snapshot, EtlFileOutputTestSupport.RUN, 2L,
                    EtlFileOutputTestSupport.hash(snapshot), artifactId);
            assertTrue(EtlChainPlanner.same(confirmed, found),
                    "Persisted metadata must preserve every field and numeric value across JSON parsing");
            try (InputStream input = store.open(snapshot, found)) {
                assertArrayEquals(body.getBytes(StandardCharsets.UTF_8), org.springframework.util.StreamUtils.copyToByteArray(input));
            }
            assertFalse(Files.exists(root.resolve(artifactId + (format == EtlArtifactFormat.CSV ? ".json" : ".csv"))));
            ObjectNode wrong = descriptor.deepCopy().put("format", format == EtlArtifactFormat.CSV ? "JSON_ARRAY" : "CSV");
            assertThrows(RuntimeException.class, () -> store.confirm(snapshot, EtlFileOutputTestSupport.RUN,
                    2L, EtlFileOutputTestSupport.hash(snapshot), wrong));
        }

        @Test
        void jsonEmptyArrayIsExactlyTwoBytesAndCsvIsNeverUsedAsFallback() throws Exception {
            ObjectNode snapshot = snapshot(EtlArtifactFormat.JSON_ARRAY);
            ObjectNode descriptor = descriptor(snapshot, "[]").put("rowCount", 0);
            String artifactId = descriptor.path("artifactId").asText();
            write(root.resolve(artifactId + ".csv"), "[]");
            assertThrows(EtlFlowException.class, () -> store.confirm(snapshot, EtlFileOutputTestSupport.RUN, 2L,
                    EtlFileOutputTestSupport.hash(snapshot), descriptor));
            assertFalse(Files.exists(root.resolve(artifactId + ".confirmed")));
            write(root.resolve(artifactId + ".json"), "[]");
            assertEquals(2L, store.confirm(snapshot, EtlFileOutputTestSupport.RUN, 2L,
                    EtlFileOutputTestSupport.hash(snapshot), descriptor).path("sizeBytes").longValue());
        }

        @Test
        void ndjsonEmptyOutputIsConfirmedAndOpenedAsZeroBytes() throws Exception {
            ObjectNode snapshot = snapshot(EtlArtifactFormat.NDJSON);
            ObjectNode descriptor = descriptor(snapshot, "").put("rowCount", 0);
            write(root.resolve(descriptor.path("artifactId").asText() + ".ndjson"), "");
            ObjectNode confirmed = store.confirm(snapshot, EtlFileOutputTestSupport.RUN, 2L,
                    EtlFileOutputTestSupport.hash(snapshot), descriptor);
            assertEquals(0L, confirmed.path("sizeBytes").longValue());
            try (InputStream input = store.open(snapshot, confirmed)) {
                assertEquals(-1, input.read());
            }
            store.checkReady(snapshot);
            assertDoesNotThrow(() -> store.bootstrap(snapshot, "20000000-0000-0000-0000-000000000002", 2L,
                    EtlFileOutputTestSupport.hash(snapshot)));
            ObjectNode contradictory = descriptor.deepCopy().put("rowCount", 1);
            assertThrows(RuntimeException.class, () -> store.confirm(snapshot, EtlFileOutputTestSupport.RUN, 2L,
                    EtlFileOutputTestSupport.hash(snapshot), contradictory));
        }

        @Test
        void quotaAllowsMixedApprovedFormatsButRejectsUnapprovedSuffixes() throws Exception {
            write(root.resolve(EtlFileOutputTestSupport.repeat('a') + ".csv"), "key\r\n1\r\n");
            write(root.resolve(EtlFileOutputTestSupport.repeat('b') + ".json"), "[]");
            store.checkReady(snapshot(EtlArtifactFormat.JSON_ARRAY));
            store.checkReady(snapshot(EtlArtifactFormat.CSV));
            write(root.resolve(EtlFileOutputTestSupport.repeat('c') + ".ndjson"), "{}\n");
            store.checkReady(snapshot(EtlArtifactFormat.NDJSON));
            write(root.resolve(EtlFileOutputTestSupport.repeat('e') + ".avro"), "{}");
            assertThrows(EtlFlowException.class, () -> store.checkReady(snapshot(EtlArtifactFormat.JSON_ARRAY)));
        }

        @Test
        void sameLengthTamperingCannotBeOpenedAfterConfirmation() throws Exception {
            ObjectNode snapshot = snapshot(EtlArtifactFormat.JSON_ARRAY);
            ObjectNode descriptor = descriptor(snapshot, "[{\"key\":1}]");
            Path data = root.resolve(descriptor.path("artifactId").asText() + ".json");
            write(data, "[{\"key\":1}]");
            ObjectNode confirmed = store.confirm(snapshot, EtlFileOutputTestSupport.RUN, 2L,
                    EtlFileOutputTestSupport.hash(snapshot), descriptor);
            Files.write(data, "[{\"key\":2}]".getBytes(StandardCharsets.UTF_8), StandardOpenOption.WRITE);
            assertThrows(EtlFlowException.class, () -> store.open(snapshot, confirmed));
        }

        private ObjectNode snapshot(EtlArtifactFormat format) {
            ObjectNode snapshot = format == EtlArtifactFormat.CSV ? EtlFileOutputTestSupport.snapshot() : EtlFileOutputTestSupport.jsonSnapshot();
            snapshot.put("capabilityVersion", format.capability());
            ((ObjectNode) snapshot.at("/definition/nodes/2/config")).put("format", format.name());
            ((ObjectNode) snapshot.at("/plan/sink")).put("format", format.name());
            ((ObjectNode) snapshot.at("/plan/budgets")).put("format", format.name());
            String identity = store.storageIdentity();
            ((ObjectNode) snapshot.at("/plan/sink")).put("storageIdentity", identity);
            snapshot.putArray("targetKeys").add(EtlFileOutputContract.targetKey(identity));
            return snapshot;
        }
    }

    private static ObjectNode descriptor(ObjectNode snapshot, String body) {
        return EtlFileOutputTestSupport.descriptor(snapshot)
                .put("sizeBytes", body.getBytes(StandardCharsets.UTF_8).length)
                .put("sha256", EtlJdbcCompiler.hash(body));
    }

    private static void write(Path path, String body) throws Exception {
        try (FileChannel output = FileChannel.open(path,
                java.util.EnumSet.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))) {
            ByteBuffer bytes = ByteBuffer.wrap(body.getBytes(StandardCharsets.UTF_8));
            while (bytes.hasRemaining()) output.write(bytes);
            output.force(true);
        }
    }

    private static boolean nativeHost() {
        return "/".equals(FileSystems.getDefault().getSeparator())
                && FileSystems.getDefault().supportedFileAttributeViews().contains("posix")
                && FileSystems.getDefault().supportedFileAttributeViews().contains("unix");
    }
}

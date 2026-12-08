package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Native physical/typed confirmation and directory capacity; never re-runs ASSERT or proves EOF. */
class EtlRejectArtifactCapacityTest {
    @TempDir Path temporary;

    @Test void jointPeakIncludesEachPhaseAndRejectsInvalidOrOverflowingReservations() {
        assertEquals(201, EtlRejectArtifactStore.jointPeakBytes(1, 100, 1, 1));
        assertEquals(202, EtlRejectArtifactStore.jointPeakBytes(1, 1, 1, 100));
        assertEquals(202, EtlRejectArtifactStore.jointPeakBytes(100, 1, 1, 1));
        assertEquals(203, EtlRejectArtifactStore.jointPeakBytes(1, 1, 100, 1));
        for (long[] values : new long[][]{{0,1,1,1}, {1,-1,1,1}, {1,1,0,1}, {1,1,1,0},
                {Long.MAX_VALUE,1,1,1}, {1,Long.MAX_VALUE,1,1}, {1,1,Long.MAX_VALUE,1}, {1,1,1,Long.MAX_VALUE}}) {
            assertThrows(EtlFlowException.class, () -> EtlRejectArtifactStore.jointPeakBytes(values[0],values[1],values[2],values[3]));
        }
    }

    @Test void combinedReservationHasExactByteAndEntryBoundaries() {
        long peak = EtlRejectArtifactStore.jointPeakBytes(65536, 32768,
                EtlArtifactStore.METADATA_BYTES, EtlRejectArtifactStore.METADATA_BYTES);
        assertDoesNotThrow(() -> EtlArtifactStore.checkCapacity(EtlArtifactStore.MAX_STORE_BYTES-peak,
                EtlArtifactStore.MAX_ENTRIES-5, peak, 5));
        assertThrows(EtlFlowException.class, () -> EtlArtifactStore.checkCapacity(
                EtlArtifactStore.MAX_STORE_BYTES-peak+1, 0, peak, 5));
        assertThrows(EtlFlowException.class, () -> EtlArtifactStore.checkCapacity(
                0, EtlArtifactStore.MAX_ENTRIES-4, peak, 5));
    }

    @Nested class NativeStorage {
        private Path root;
        private ObjectNode snapshot;
        private EtlRejectArtifactContract.Plan plan;
        private EtlRejectArtifactStore artifacts;

        @BeforeEach void setupRoot() throws Exception {
            assumeTrue(nativeHost(), "Requires native POSIX/unix identity; a skip is not a passed file test");
            root = privateRoot(temporary);
            snapshot = frozen(root);
            plan = EtlRejectSnapshotContract.derive(snapshot, EtlFileOutputTestSupport.RUN, 2L,
                    EtlFileOutputTestSupport.hash(snapshot));
            artifacts = new EtlRejectArtifactStore(root.toString());
        }

        @Test void emptyFileConfirmsDurablyInItsOwnRoleDomainAndReopens() throws Exception {
            ObjectNode candidate = descriptor(plan, "");
            EtlRejectArtifactStore.Authority authority = artifacts.authorize(plan, candidate);
            Path data = data(root, candidate);
            write(data, "");
            assertJson(candidate, artifacts.confirm(authority, plan, candidate));
            Path sidecar = sidecar(root, candidate);
            byte[] original = Files.readAllBytes(sidecar);
            assertJson(candidate, artifacts.confirm(authority, plan, candidate));
            assertArrayEquals(original, Files.readAllBytes(sidecar));
            assertJson(candidate, artifacts.inspect(plan, candidate.path("artifactId").asText()));
            assertFalse(Files.exists(root.resolve(candidate.path("artifactId").asText()+".confirmed")));
            try (InputStream input = artifacts.open(plan, candidate)) { assertEquals(-1, input.read()); }
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(sidecar));
            assertDoesNotThrow(() -> artifacts.checkReady(snapshot));
        }

        @Test void physicalHashCannotAuthorizeMalformedTypedEnvelopes() throws Exception {
            // Actual size/hash agree with the file: only content verification can reject it.
            ObjectNode candidate = descriptor(plan, "{}\n");
            EtlRejectArtifactStore.Authority authority = artifacts.authorize(plan, candidate);
            write(data(root, candidate), "{}\n");
            assertThrows(EtlFlowException.class, () -> artifacts.confirm(authority, plan, candidate));
            assertFalse(Files.exists(sidecar(root, candidate)));
        }

        @Test void authorityBindsOneCopiedCandidateAndItsIssuingStore() throws Exception {
            String first = envelope(plan, 0), second = envelope(plan, 1);
            assertEquals(first.length(), second.length());
            ObjectNode candidate = descriptor(plan, first);
            ObjectNode original = candidate.deepCopy();
            EtlRejectArtifactStore.Authority authority = artifacts.authorize(plan, candidate);
            candidate.put("sha256", EtlJdbcCompiler.hash(second));
            // Both bodies are valid typed envelopes; only the D1-bound Authority rejects D2.
            write(data(root, original), second);
            assertThrows(EtlFlowException.class, () -> artifacts.confirm(authority, plan, candidate));
            assertFalse(Files.exists(sidecar(root, original)));
            Files.write(data(root, original), first.getBytes(StandardCharsets.UTF_8), StandardOpenOption.TRUNCATE_EXISTING);
            EtlRejectArtifactStore other = new EtlRejectArtifactStore(root.toString());
            assertThrows(EtlFlowException.class, () -> other.confirm(authority, plan, original));
            assertFalse(Files.exists(sidecar(root, original)));
            assertJson(original, artifacts.confirm(authority, plan, original));
        }

        @Test void differentExistingSidecarIsNeverOverwrittenOrDeleted() throws Exception {
            ObjectNode candidate = descriptor(plan, "");
            EtlRejectArtifactStore.Authority authority = artifacts.authorize(plan, candidate);
            write(data(root, candidate), "");
            Path destination = sidecar(root, candidate);
            write(destination, "{\"schemaVersion\":1,\"planHash\":\"conflict\",\"artifact\":null}");
            byte[] before = Files.readAllBytes(destination);
            assertThrows(EtlFlowException.class, () -> artifacts.confirm(authority, plan, candidate));
            assertArrayEquals(before, Files.readAllBytes(destination));
            assertTrue(Files.exists(data(root, candidate)));
            try (java.util.stream.Stream<Path> paths = Files.list(root)) { assertEquals(2, paths.count()); }
        }

        @Test void sameLengthDataTamperingFailsAtConfirmationAndEveryLaterRead() throws Exception {
            String first = envelope(plan, 0), second = envelope(plan, 1);
            assertEquals(first.length(), second.length());
            ObjectNode candidate = descriptor(plan, first);
            EtlRejectArtifactStore.Authority authority = artifacts.authorize(plan, candidate);
            Path file = data(root, candidate);
            write(file, second);
            assertThrows(EtlFlowException.class, () -> artifacts.confirm(authority, plan, candidate));
            assertFalse(Files.exists(sidecar(root, candidate)));
            Files.write(file, first.getBytes(StandardCharsets.UTF_8), StandardOpenOption.WRITE);
            artifacts.confirm(authority, plan, candidate);
            Files.write(file, second.getBytes(StandardCharsets.UTF_8), StandardOpenOption.WRITE);
            assertThrows(EtlFlowException.class, () -> artifacts.inspect(plan, candidate.path("artifactId").asText()));
            assertThrows(EtlFlowException.class, () -> artifacts.open(plan, candidate));
        }

        @Test void symbolicLinksHardLinksAndWritableDataFailClosed() throws Exception {
            ObjectNode candidate = descriptor(plan, "");
            EtlRejectArtifactStore.Authority authority = artifacts.authorize(plan, candidate);
            Path target = root.resolve(EtlResultSummaryFixture.repeat('f',64)+".ndjson");
            Path file = data(root, candidate);
            write(target, "");
            Files.createSymbolicLink(file, target);
            assertThrows(EtlFlowException.class, () -> artifacts.confirm(authority, plan, candidate));
            Files.delete(file);
            Files.createLink(file, target);
            assertThrows(EtlFlowException.class, () -> artifacts.confirm(authority, plan, candidate));
            Files.delete(file); Files.delete(target);
            write(file, "");
            Files.setPosixFilePermissions(file, java.util.EnumSet.of(java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                    java.nio.file.attribute.PosixFilePermission.OWNER_WRITE, java.nio.file.attribute.PosixFilePermission.GROUP_WRITE));
            assertThrows(EtlFlowException.class, () -> artifacts.confirm(authority, plan, candidate));
            assertFalse(Files.exists(sidecar(root, candidate)));
        }

        @Test void replacedRootCannotReviveCapturedAuthority() throws Exception {
            ObjectNode candidate = descriptor(plan, "");
            EtlRejectArtifactStore.Authority authority = artifacts.authorize(plan, candidate);
            Path moved = root.resolveSibling(root.getFileName()+"-old");
            Files.move(root, moved);
            Files.createDirectory(root, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            write(data(root, candidate), "");
            assertThrows(EtlFlowException.class, () -> artifacts.confirm(authority, plan, candidate));
            assertFalse(Files.exists(sidecar(root, candidate)));
            Files.delete(data(root, candidate)); Files.delete(root); Files.move(moved, root);
            write(data(root, candidate), "");
            assertThrows(EtlFlowException.class, () -> artifacts.confirm(authority, plan, candidate));
        }

        @Test void sidecarShapePlanAndDescriptorCorruptionAreRechecked() throws Exception {
            ObjectNode candidate = descriptor(plan, "");
            EtlRejectArtifactStore.Authority authority = artifacts.authorize(plan, candidate);
            write(data(root, candidate), "");
            artifacts.confirm(authority, plan, candidate);
            Path sidecar = sidecar(root, candidate);
            ObjectNode good = (ObjectNode) EtlFileOutputTestSupport.JSON.readTree(Files.readAllBytes(sidecar));
            for (String mode : Arrays.asList("extra", "plan", "role", "missing")) {
                ObjectNode changed = good.deepCopy();
                if ("extra".equals(mode)) changed.put("extra", true);
                else if ("plan".equals(mode)) changed.put("planHash", EtlResultSummaryFixture.repeat('f',64));
                else if ("role".equals(mode)) ((ObjectNode)changed.get("artifact")).put("role", "PRIMARY");
                else changed.remove("artifact");
                Files.write(sidecar, changed.toString().getBytes(StandardCharsets.UTF_8), StandardOpenOption.TRUNCATE_EXISTING);
                assertThrows(EtlFlowException.class, () -> artifacts.inspect(plan, candidate.path("artifactId").asText()));
                assertThrows(EtlFlowException.class, () -> artifacts.open(plan, candidate));
            }
        }

        @Test void readinessScansActualSparseBytesAndAllFiveRequiredEntries() throws Exception {
            long peak = EtlRejectArtifactStore.jointPeakBytes(snapshot.at("/plan/budgets/maxBytes").longValue(),
                    snapshot.at("/plan/reject/budget/maxBytes").longValue(),
                    EtlArtifactStore.METADATA_BYTES, EtlRejectArtifactStore.METADATA_BYTES);
            Path incumbent = root.resolve(EtlResultSummaryFixture.repeat('f',64)+".ndjson");
            long size = EtlArtifactStore.MAX_STORE_BYTES-peak;
            write(incumbent, "");
            try (FileChannel file = FileChannel.open(incumbent, StandardOpenOption.WRITE)) {
                file.position(size-1); file.write(ByteBuffer.wrap(new byte[]{0}));
                assertDoesNotThrow(() -> artifacts.checkReady(snapshot));
                file.write(ByteBuffer.wrap(new byte[]{0}));
                assertThrows(EtlFlowException.class, () -> artifacts.checkReady(snapshot));
                file.truncate(size);
            }
            for (int i=0; i<EtlArtifactStore.MAX_ENTRIES-6; i++) write(root.resolve(String.format("%064x.ndjson", i)), "");
            assertDoesNotThrow(() -> artifacts.checkReady(snapshot));
            write(root.resolve(String.format("%064x.ndjson", EtlArtifactStore.MAX_ENTRIES)), "");
            assertThrows(EtlFlowException.class, () -> artifacts.checkReady(snapshot));
        }

        @Test void quotaAdmitsOnlyPreciselyNamedRejectSidecarsAndTemps() throws Exception {
            write(root.resolve(EtlResultSummaryFixture.repeat('e',64)+".reject-confirmed"), "");
            write(root.resolve(".reject-confirm-"+UUID.randomUUID()), "");
            assertDoesNotThrow(() -> EtlArtifactStore.capacity(EtlFileRoot.open(root.toString()), 1, 1));
            write(root.resolve(".reject-confirm-not-a-uuid"), "");
            assertThrows(EtlFlowException.class, () -> EtlArtifactStore.capacity(EtlFileRoot.open(root.toString()), 1, 1));
        }
    }

    static boolean nativeHost() {
        return "/".equals(FileSystems.getDefault().getSeparator())
                && FileSystems.getDefault().supportedFileAttributeViews().containsAll(Arrays.asList("posix", "unix"));
    }
    static Path privateRoot(Path parent) throws Exception {
        return Files.createDirectory(parent.resolve("artifacts-"+UUID.randomUUID()),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }
    static ObjectNode frozen(Path root) {
        ObjectNode snapshot = EtlRejectSnapshotContractTest.snapshot();
        return EtlRejectSnapshotContract.compile((ObjectNode)snapshot.get("definition"),
                (ObjectNode)snapshot.at("/plan/source"), EtlFileRoot.open(root.toString()).storageIdentity());
    }
    static String envelope(EtlRejectArtifactContract.Plan plan, long value) {
        ObjectNode identity = plan.identity();
        ObjectNode line = EtlFileOutputTestSupport.JSON.createObjectNode().put("schemaVersion", 1)
                .put("nodeId", identity.path("nodeId").textValue()).put("ruleIndex", 0);
        line.set("fieldIndex", identity.get("fieldIndex"));
        line.putObject("record").put("id", value);
        return line.toString() + "\n";
    }
    static ObjectNode descriptor(EtlRejectArtifactContract.Plan plan, String body) {
        return plan.identity().put("rowCount", body.isEmpty()?0:1).put("sizeBytes", body.getBytes(StandardCharsets.UTF_8).length)
                .put("sha256", EtlJdbcCompiler.hash(body));
    }
    static Path data(Path root, JsonNode descriptor) { return root.resolve(descriptor.path("artifactId").asText()+".ndjson"); }
    static Path sidecar(Path root, JsonNode descriptor) { return root.resolve(descriptor.path("artifactId").asText()+".reject-confirmed"); }
    static void write(Path path, String text) throws Exception {
        try (FileChannel out = FileChannel.open(path, java.util.EnumSet.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))) {
            ByteBuffer bytes = ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8));
            while (bytes.hasRemaining()) out.write(bytes);
            out.force(true);
        }
    }
    static void assertJson(JsonNode expected, JsonNode actual) {
        assertEquals(EtlGraphContract.canonical(expected).toString(), EtlGraphContract.canonical(actual).toString());
    }
}

package com.sqlmanager.etl.runtime;

import com.sqlmanager.etl.connector.file.FileOutputFormat;
import com.sqlmanager.etl.connector.file.TrustedFileOutput;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;

import static com.sqlmanager.etl.runtime.RejectArtifactPlanTest.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Real POSIX files, hard-link publication, whole UTF-8 readback and faults after actual effects. */
class RejectArtifactFileTest {
    @TempDir Path temporary;
    Path root;
    RejectArtifactPlan plan;

    @BeforeEach void root() throws Exception {
        assumeTrue("/".equals(FileSystems.getDefault().getSeparator())
                && FileSystems.getDefault().supportedFileAttributeViews().containsAll(java.util.Set.of("posix", "unix")),
                "Trusted publication requires native POSIX/unix identity");
        root = Files.createDirectory(temporary.resolve("reject"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))).toRealPath();
        plan = create(RUN, 1, SNAPSHOT, PRIMARY, WorkerJson.hash(root.toString()), "guard", 0, 0, fields(), budget());
    }

    @Test void actualFileContainsOrderedWholeEnvelopesAndUsesIndependentPrivateDestination() throws Exception {
        var source = new RejectArtifactStagerTest.Source(-1L, null, 0L, Long.MIN_VALUE);
        try (RejectArtifactWriter writer = RejectArtifactWriter.open(plan, root, () -> { })) {
            assertEquals(RejectArtifactStager.Completion.PASSED,
                    RejectArtifactStagerTest.stage(source, chain(null), new NodeMetrics(), writer, r -> { }, new RejectArtifactStagerTest.Hooks()));
            assertFalse(Files.exists(destination())); writer.publish();
            byte[] raw = Files.readAllBytes(destination());
            String expected = "";
            for (String value : List.of("-1", "null", Long.toString(Long.MIN_VALUE))) {
                expected += "{\"schemaVersion\":1,\"nodeId\":\"guard\",\"ruleIndex\":0,\"fieldIndex\":0,\"record\":{\"v\":" + value
                        + ",\"record\":\"private-row\",\"amount\":9007199254740993.000001}}\n";
            }
            assertArrayEquals(expected.getBytes(StandardCharsets.UTF_8), raw);
            assertEquals(raw.length, writer.observation().descriptor().json().get("sizeBytes").longValue());
            assertEquals(WorkerJson.hash(expected), writer.observation().descriptor().json().get("sha256").textValue());
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(destination()));
        }
        assertEquals(List.of(destination()), entries()); assertFalse(Files.exists(root.resolve(PRIMARY + ".ndjson")));
    }

    @Test void emptyInputPublishesAnActualZeroByteCompleteFile() throws Exception {
        try (RejectArtifactWriter writer = RejectArtifactWriter.open(plan, root, () -> { })) {
            assertEquals(RejectArtifactStager.Completion.PASSED,
                    RejectArtifactStagerTest.stage(new RejectArtifactStagerTest.Source(), chain(0L), new NodeMetrics(), writer,
                            r -> fail("empty input"), new RejectArtifactStagerTest.Hooks()));
            writer.publish(); assertEquals(0, Files.size(destination()));
            assertEquals(WorkerJson.hash(""), writer.observation().descriptor().json().get("sha256").textValue());
        }
        assertEquals(List.of(destination()), entries());
    }

    @Test void partialInputAndSourceCloseFailureLeaveNoPublishedOrTemporaryFile() throws Exception {
        for (String fault : List.of("tail", "close")) {
            var source = new RejectArtifactStagerTest.Source(-1L); source.fault = fault;
            try (RejectArtifactWriter writer = RejectArtifactWriter.open(plan, root, () -> { })) {
                assertThrows(IOException.class, () -> RejectArtifactStagerTest.stage(source, chain(null), new NodeMetrics(), writer,
                        r -> { }, new RejectArtifactStagerTest.Hooks()));
                assertNull(writer.observation().descriptor());
            }
            assertTrue(entries().isEmpty(), fault);
        }
    }

    @Test void existingDestinationMakesPublicationUnknownWithoutDeletingEitherEvidenceName() throws Exception {
        RejectArtifactWriter writer = RejectArtifactWriter.open(plan, root, () -> { });
        writer.accept("guard", 0, 0, row(-1L, "private")); writer.seal();
        Files.writeString(destination(), "unrelated-owner-object");
        assertThrows(IOException.class, writer::publish); assertEquals(RejectArtifactWriter.State.UNKNOWN, writer.observation().state());
        assertThrows(IOException.class, writer::close);
        assertEquals("unrelated-owner-object", Files.readString(destination())); assertEquals(2, entries().size());
        assertThrows(IOException.class, writer::publish); assertEquals(2, entries().size());
    }

    @Test void lostReceiptAfterRealPublicationRemainsUnknownAndPreservesActualPublishedBytes() throws Exception {
        TrustedFileOutput actual = TrustedFileOutput.create(root, plan.storageIdentity(), plan.artifactId(),
                plan.budget().maxBytes(), FileOutputFormat.NDJSON);
        int[] attempts = {0}, discards = {0};
        RejectArtifactWriter writer = new RejectArtifactWriter(plan, new RejectArtifactWriter.Output() {
            public OutputStream stream() { return actual.outputStream(); }
            public TrustedFileOutput.Metadata finish() throws IOException { return actual.finish(); }
            public void publish() throws IOException { attempts[0]++; actual.publish(); throw new IOException("receipt-lost"); }
            public boolean discard() { discards[0]++; return actual.discardUnpublished(); }
            public void close() throws IOException { actual.close(); }
        }, () -> { });
        writer.accept("guard", 0, 0, row(-1L, "雪😀\n")); writer.seal();
        assertThrows(IOException.class, writer::publish); assertTrue(actual.publishAttempted());
        assertEquals(RejectArtifactWriter.State.UNKNOWN, writer.observation().state());
        assertThrows(IOException.class, writer::close); writer.close();
        assertEquals(1, attempts[0]); assertEquals(0, discards[0]); assertEquals(List.of(destination()), entries());
        String text = Files.readString(destination()); assertEquals(1, text.lines().count());
        assertEquals("雪😀\n", WorkerJson.JSON.readTree(text).at("/record/record").textValue());
        assertEquals(WorkerJson.hash(text), writer.observation().descriptor().json().get("sha256").textValue());
    }

    Path destination() { return root.resolve(plan.artifactId() + ".ndjson"); }
    List<Path> entries() throws IOException { try (var paths = Files.list(root)) { return paths.sorted().toList(); } }
}

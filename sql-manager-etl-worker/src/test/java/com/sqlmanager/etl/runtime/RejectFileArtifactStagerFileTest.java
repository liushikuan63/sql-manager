package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.file.TrustedFileOutput;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.Arguments;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static com.sqlmanager.etl.runtime.RejectFileArtifactStagerTest.assertDescriptor;
import static com.sqlmanager.etl.runtime.RejectFileArtifactStagerTest.frame;
import static org.junit.jupiter.api.Assertions.*;

/** Real native FILE identities, raw EOF/hash/close and two private sealed files. No publication. */
class RejectFileArtifactStagerFileTest {
    @TempDir Path temporary;

    static Stream<Arguments> rows() {
        return Stream.of(new Long[0], new Long[]{0L, 2L}, new Long[]{-1L, null},
                new Long[]{-1L, null, 0L, 2L}, new Long[]{Long.MIN_VALUE, Long.MAX_VALUE}).map(value -> Arguments.of((Object) value));
    }

    @ParameterizedTest @MethodSource("rows")
    void realFilesContainTheEntireDisjointSetsAndNeitherHasBeenPublished(Long[] rows) throws Exception {
        Fixture f = new Fixture(rows);
        List<String> expected = new ArrayList<>(); StringBuilder primary = new StringBuilder(), rejected = new StringBuilder();
        for (Long id : rows) {
            String record = "{\"id\":" + id + ",\"amount\":1.2300}";
            if (id != null && id >= 0) primary.append(record).append('\n');
            else rejected.append("{\"schemaVersion\":1,\"nodeId\":\"guard\",\"ruleIndex\":0,\"fieldIndex\":0,\"record\":")
                    .append(record).append("}\n");
        }
        expected.add(primary.toString()); expected.add(rejected.toString());
        try (var prepared = f.stage(new RejectFileArtifactStager())) {
            assertEquals(rows.length, prepared.readRows());
            assertDescriptor(prepared.mainDescriptor(), primary.toString().getBytes(StandardCharsets.UTF_8), prepared.outputRows());
            assertDescriptor(prepared.rejectDescriptor().json(), rejected.toString().getBytes(StandardCharsets.UTF_8), rows.length - prepared.outputRows());
            List<Path> entries = f.entries(); assertEquals(2, entries.size());
            List<String> actual = new ArrayList<>();
            for (Path path : entries) {
                assertTrue(path.getFileName().toString().startsWith(".output-"));
                assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(path));
                actual.add(Files.readString(path, StandardCharsets.UTF_8));
            }
            assertEquals(expected.stream().sorted().toList(), actual.stream().sorted().toList());
            assertFalse(Files.exists(f.output.resolve(prepared.mainDescriptor().get("artifactId").textValue() + ".ndjson")));
            assertFalse(Files.exists(f.output.resolve(prepared.rejectDescriptor().json().get("artifactId").textValue() + ".ndjson")));
            assertEquals(0, f.hooks.terminalCalls);
        }
        assertTrue(f.entries().isEmpty()); assertEquals(f.content, Files.readString(f.asset()));
    }

    @Test void sameSizedValidJsonWithTheWrongDigestFailsAfterRowsAndDiscardsBothFiles() throws Exception {
        Fixture f = new Fixture(new Long[]{-1L, 0L});
        Files.writeString(f.asset(), f.content.replace("-1", "-2"), StandardCharsets.UTF_8);
        var failure = assertThrows(RejectFileArtifactStager.StageFailure.class, () -> f.stage(new RejectFileArtifactStager()));
        f.assertAbsent(failure); assertEquals(2, f.nodes.snapshots().stream().filter(n -> n.nodeId().equals("read")).findFirst().orElseThrow().output());
    }

    @Test void aReplacementAfterRealEofStillFailsTheSourceCloseBeforeAnySealCanBeReturned() throws Exception {
        Fixture f = new Fixture(new Long[]{-1L, 0L}); int[] closes = {0};
        var stager = f.withSource((parsed, root, hooks, started, metrics) -> {
            RecordSource actual = parsed.rawSource(root, hooks, started, metrics);
            return new RecordSource() {
                public void read(RowConsumer consumer) throws Exception {
                    actual.read(consumer);
                    Files.move(f.asset(), f.input.resolve("original.blob"));
                    FileRuntimeTestSupport.writeAsset(f.input, f.content);
                }
                public void close() throws Exception { closes[0]++; actual.close(); }
            };
        });
        f.assertAbsent(assertThrows(RejectFileArtifactStager.StageFailure.class, () -> f.stage(stager)));
        assertEquals(1, closes[0]); assertEquals(f.content, Files.readString(f.input.resolve("original.blob")));
    }

    @Test void cancellationAcceptedAfterRealSourceCloseCleansBothTemporaryFiles() throws Exception {
        Fixture f = new Fixture(new Long[]{-1L, 0L});
        var stager = f.withSource((parsed, root, hooks, started, metrics) -> {
            RecordSource actual = parsed.rawSource(root, hooks, started, metrics);
            return new RecordSource() {
                public void read(RowConsumer consumer) throws Exception { actual.read(consumer); }
                public void close() throws Exception { actual.close(); f.hooks.cancel = true; }
            };
        });
        var failure = assertThrows(RejectFileArtifactStager.StageFailure.class, () -> f.stage(stager));
        f.assertAbsent(failure); assertEquals(FailureCode.CANCELLED, failure.code());
    }

    @Test void mainFinishReceiptFailureAfterRealForceAndHashDiscardsTheAlreadySealedReject() throws Exception {
        Fixture f = new Fixture(new Long[]{-1L, 0L}); int[] primaryFinishes = {0};
        var stager = new RejectFileArtifactStager((root, storage, artifact, max, format) -> {
            var actual = FileArtifactExecutor.createOutput(root, storage, artifact, max, format);
            return new FileArtifactExecutor.ArtifactOutput() {
                public java.io.OutputStream outputStream() { return actual.outputStream(); }
                public TrustedFileOutput.Metadata finish() throws IOException {
                    primaryFinishes[0]++; actual.finish(); throw new IOException("private-finish-receipt");
                }
                public void publish() { fail("Staging must not publish"); }
                public boolean discardUnpublished() { return actual.discardUnpublished(); }
                public boolean publishAttempted() { return actual.publishAttempted(); }
            };
        }, RejectArtifactWriter::open, RejectFileOutputSnapshotPlan::rawSource,
                new FileArtifactExecutor()::beginWrite, System::nanoTime);
        f.assertAbsent(assertThrows(RejectFileArtifactStager.StageFailure.class, () -> f.stage(stager)));
        assertEquals(1, primaryFinishes[0]);
    }

    private final class Fixture {
        final Path input = FileRuntimeTestSupport.posixRoot(temporary);
        final Path output = FileRuntimeTestSupport.posixRoot(temporary);
        final String content;
        final ObjectNode frame;
        final RejectFileOutputSnapshotPlan plan;
        final NodeMetrics nodes;
        final RejectFileArtifactStagerTest.Hooks hooks = new RejectFileArtifactStagerTest.Hooks();

        Fixture(Long[] ids) throws Exception {
            StringBuilder value = new StringBuilder("[");
            for (Long id : ids) { if (value.length() > 1) value.append(','); value.append("{\"id\":").append(id).append(",\"amount\":1.2300}"); }
            content = value.append(']').toString();
            FileRuntimeTestSupport.writeAsset(input, content);
            frame = frame(input.toString(), output.toString(), content, 0L);
            plan = RejectFileOutputSnapshotPlan.parse(frame.get("snapshot")); nodes = NodeMetrics.fromSnapshot(frame.get("snapshot"));
        }
        Path asset() { return input.resolve(FileRuntimeTestSupport.ASSET + ".blob"); }
        List<Path> entries() throws IOException { try (var paths = Files.list(output)) { return paths.sorted().toList(); } }
        RejectFileArtifactStager.Prepared stage(RejectFileArtifactStager stager) throws IOException {
            return stager.stage(plan, frame.get("runId").textValue(), frame.get("generation").longValue(),
                    frame.get("snapshotHash").textValue(), input.toString(), output.toString(), hooks, System.nanoTime(), nodes);
        }
        RejectFileArtifactStager withSource(RejectFileArtifactStager.SourceFactory sources) {
            return new RejectFileArtifactStager(FileArtifactExecutor::createOutput, RejectArtifactWriter::open,
                    sources, new FileArtifactExecutor()::beginWrite, System::nanoTime);
        }
        void assertAbsent(RejectFileArtifactStager.StageFailure failure) throws IOException {
            assertTrue(failure.cleanup().mainAbsent());
            assertEquals(RejectArtifactObservation.Status.NOT_PUBLISHED, failure.cleanup().reject().status());
            assertTrue(entries().isEmpty()); assertEquals(0, hooks.terminalCalls);
        }
    }
}

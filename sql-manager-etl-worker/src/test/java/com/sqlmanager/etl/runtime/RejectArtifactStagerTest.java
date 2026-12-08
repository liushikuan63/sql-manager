package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.TypedRecord;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static com.sqlmanager.etl.runtime.RejectArtifactPlanTest.*;
import static org.junit.jupiter.api.Assertions.*;

class RejectArtifactStagerTest {
    @Test void stageRequiresCompleteEofAndCloseAndNeverCommitsOrPublishesEitherTarget() throws Exception {
        Source source = new Source(-1L, null, 0L, 2L);
        RejectArtifactWriterTest.MemoryOutput file = new RejectArtifactWriterTest.MemoryOutput() {
            @Override public com.sqlmanager.etl.connector.file.TrustedFileOutput.Metadata finish() throws IOException {
                assertEquals(1, source.closes, "The source must be successfully closed before seal");
                return super.finish();
            }
        };
        Hooks hooks = new Hooks(); List<TypedRecord> primary = new ArrayList<>(); NodeMetrics metrics = new NodeMetrics();
        try (RejectArtifactWriter writer = new RejectArtifactWriter(plan(), file, () -> { })) {
            assertEquals(RejectArtifactStager.Completion.PASSED,
                    stage(source, chain(null), metrics, writer, primary::add, hooks));
            assertEquals(1, source.closes); assertEquals(1, file.finishes); assertEquals(0, file.publishes);
            assertEquals(List.of(0L, 2L), primary.stream().map(r -> r.get(0)).toList());
            assertEquals(2, writer.observation().acceptedRows());
            assertEquals(4, metrics.snapshots().getFirst().input());
            assertEquals(4, primary.size() + writer.observation().acceptedRows());
            assertEquals(0, hooks.commitCalls);
            writer.publish();
            assertEquals(RejectArtifactWriter.State.PUBLISHED_LOCAL, writer.observation().state());
        }
    }

    @Test void completeThresholdFailedSetCanSealAndPublishWhilePrimaryMustRemainUncommitted() throws Exception {
        RejectArtifactWriterTest.MemoryOutput file = new RejectArtifactWriterTest.MemoryOutput(); Hooks hooks = new Hooks();
        Source source = new Source(-1L, 0L); List<TypedRecord> pending = new ArrayList<>();
        try (RejectArtifactWriter writer = new RejectArtifactWriter(plan(), file, () -> { })) {
            assertEquals(RejectArtifactStager.Completion.QUALITY_THRESHOLD_EXCEEDED,
                    stage(source, chain(0L), new NodeMetrics(), writer, pending::add, hooks));
            assertEquals(1, source.closes); assertEquals(1, writer.observation().acceptedRows());
            assertEquals(RejectArtifactWriter.State.SEALED, writer.observation().state());
            assertEquals(0, hooks.commitCalls); assertEquals(1, pending.size());
            writer.publish(); assertEquals(RejectArtifactWriter.State.PUBLISHED_LOCAL, writer.observation().state());
        }
    }

    @Test void emptyAndZeroToleranceAcceptNoViolationsAndStateNeverLeaksAcrossRuns() throws Exception {
        TransformChain chain = chain(0L);
        for (Long[] values : List.of(new Long[0], new Long[]{0L})) {
            RejectArtifactWriterTest.MemoryOutput file = new RejectArtifactWriterTest.MemoryOutput();
            try (RejectArtifactWriter writer = new RejectArtifactWriter(plan(), file, () -> { })) {
                assertEquals(RejectArtifactStager.Completion.PASSED,
                        stage(new Source(values), chain, new NodeMetrics(), writer, r -> { }, new Hooks()));
                assertEquals(0, writer.observation().acceptedRows()); assertEquals(0, writer.observation().acceptedBytes());
                assertEquals(WorkerJson.hash(""), writer.observation().descriptor().json().get("sha256").textValue());
            }
        }
    }

    @Test void sourceTailCloseCancellationAndSwallowedCallbackFailureNeverSealPartialSets() throws Exception {
        for (String fault : List.of("tail", "close", "cancel", "sink", "swallow", "late-close")) {
            Source source = new Source(-1L, 0L); source.fault = fault;
            RejectArtifactWriterTest.MemoryOutput file = new RejectArtifactWriterTest.MemoryOutput(); Hooks hooks = new Hooks();
            NodeMetrics metrics = new NodeMetrics();
            try (RejectArtifactWriter writer = new RejectArtifactWriter(plan(), file, () -> { })) {
                assertThrows(Exception.class, () -> stage(source, chain(null), metrics, writer, row -> {
                    if (fault.equals("sink") || fault.equals("swallow")) throw new IOException("QUALITY_THRESHOLD_EXCEEDED");
                    if (fault.equals("cancel")) hooks.cancel = true;
                }, hooks), fault);
                assertEquals(1, source.closes, fault); assertEquals(0, file.finishes, fault);
                assertNull(writer.observation().descriptor(), fault); assertEquals(0, hooks.commitCalls);
                assertThrows(IOException.class, writer::seal, "Failed staging cannot be recovered as a complete set: " + fault);
                assertThrows(IOException.class, writer::publish, fault);
            }
            assertEquals(0, file.publishes, fault); assertEquals(1, file.discards, fault);
        }
    }

    @Test void aSourceExceptionNamedLikeAThresholdCannotDeclareCompleteInput() throws Exception {
        Source source = new Source(-1L); source.fault = "threshold-text";
        RejectArtifactWriterTest.MemoryOutput file = new RejectArtifactWriterTest.MemoryOutput();
        try (RejectArtifactWriter writer = new RejectArtifactWriter(plan(), file, () -> { })) {
            assertThrows(IOException.class, () -> stage(source, chain(0L), new NodeMetrics(), writer, r -> { }, new Hooks()));
            assertEquals(0, file.finishes); assertNull(writer.observation().descriptor());
        }
    }

    @Test void wrongNodeSchemaOrNonRejectTopologyMustFailBeforeEvenAnEmptySourceIsRead() throws Exception {
        for (String mismatch : List.of("node", "schema", "field", "warn", "drop", "multiple")) {
            ArrayNode declarations = fields();
            if (mismatch.equals("schema")) ((ObjectNode) declarations.get(1)).put("maxLength", 12);
            ObjectNode step = WorkerJson.JSON.createObjectNode().put("nodeId", mismatch.equals("node") ? "other" : "guard").put("kind", "ASSERT");
            step.set("inputFields", declarations); step.set("outputFields", declarations);
            ObjectNode config = step.putObject("config");
            config.putObject("predicate").put("op", "GE").put("field", mismatch.equals("field") ? "amount" : "v").put("value", 0);
            config.putObject("quality").put("action", mismatch.equals("warn") ? "WARN" : mismatch.equals("drop") ? "DROP" : "REJECT");
            ArrayNode steps = WorkerJson.JSON.createArrayNode().add(step);
            if (mismatch.equals("multiple")) steps.add(step.deepCopy().put("nodeId", "second"));
            TransformChain wrong = TransformChain.compileQuality(declarations, steps, 8192);
            Source source = new Source(); RejectArtifactWriterTest.MemoryOutput file = new RejectArtifactWriterTest.MemoryOutput();
            try (RejectArtifactWriter writer = new RejectArtifactWriter(plan(), file, () -> { })) {
                assertThrows(IOException.class, () -> stage(source, wrong, new NodeMetrics(), writer, r -> { }, new Hooks()), mismatch);
                assertEquals(0, source.reads, mismatch); assertEquals(1, source.closes, mismatch);
                assertEquals(0, file.finishes, mismatch);
                assertThrows(IOException.class, writer::seal, mismatch);
            }
        }
    }

    @Test void aPreflightCloseFailureCannotHideThePlanMismatch() throws Exception {
        Source source = new Source(); source.fault = "close";
        RejectArtifactWriterTest.MemoryOutput file = new RejectArtifactWriterTest.MemoryOutput();
        try (RejectArtifactWriter writer = new RejectArtifactWriter(plan(), file, () -> { })) {
            var failure = assertThrows(IOException.class, () -> stage(source, chainWithWrongNode(),
                    new NodeMetrics(), writer, r -> { }, new Hooks()));
            assertEquals("QUALITY_REJECT_STAGE_PLAN_INVALID", failure.getMessage());
            assertEquals(1, source.closes); assertEquals(0, source.reads);
            assertEquals(1, failure.getSuppressed().length); assertNull(writer.observation().descriptor());
        }
    }

    private static TransformChain chainWithWrongNode() throws Exception {
        ObjectNode step = WorkerJson.JSON.createObjectNode().put("nodeId", "other").put("kind", "ASSERT");
        step.set("inputFields", fields()); step.set("outputFields", fields());
        ObjectNode config = step.putObject("config");
        config.putObject("predicate").put("op", "GE").put("field", "v").put("value", 0);
        config.putObject("quality").put("action", "REJECT");
        return TransformChain.compileQuality(fields(), WorkerJson.JSON.createArrayNode().add(step), 8192);
    }

    static RejectArtifactStager.Completion stage(RecordSource source, TransformChain chain, NodeMetrics metrics,
                                                RejectArtifactWriter writer, RecordSource.RowConsumer primary, Hooks hooks) throws Exception {
        return RejectArtifactStager.stage(source, chain, metrics, writer, primary, hooks, System.nanoTime(), 5);
    }
    static class Source implements RecordSource {
        final Long[] values; int closes, reads; String fault = ""; RowConsumer callback;
        Source(Long... values) { this.values = values; }
        public void read(RowConsumer consumer) throws Exception {
            reads++; callback = consumer;
            for (Long value : values) {
                try { consumer.accept(row(value, "private-row")); }
                catch (Exception failure) { if (!fault.equals("swallow")) throw failure; }
            }
            if (fault.equals("tail")) throw new IOException("tail-private");
            if (fault.equals("threshold-text")) throw new IOException("QUALITY_THRESHOLD_EXCEEDED");
        }
        public void close() throws Exception {
            closes++;
            if (fault.equals("close")) throw new IOException("close-private");
            if (fault.equals("late-close")) callback.accept(row(-1L, "late"));
        }
    }
    static class Hooks implements ExecutionHooks {
        int commitCalls; boolean cancel;
        public void checkMayWrite() throws Exception { if (cancel) throw new Halt(FailureCode.CANCELLED); }
        public CommitDecision beforeCommit() { commitCalls++; return CommitDecision.ACKNOWLEDGED; }
        public void afterCommit() { commitCalls++; }
        public void afterRollback() { }
        public void outcomeUnknown() { }
    }
}

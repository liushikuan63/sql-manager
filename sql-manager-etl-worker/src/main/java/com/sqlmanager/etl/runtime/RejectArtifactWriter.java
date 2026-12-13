package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.file.FileOutputFormat;
import com.sqlmanager.etl.connector.file.JsonRecordCodec;
import com.sqlmanager.etl.connector.file.TrustedFileOutput;
import com.sqlmanager.etl.core.TypedRecord;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/**
 * Single-run, single-thread internal REJECT destination. Accepting a row is separate from seal,
 * local publication and any future parent confirmation. No operation commits a primary target.
 */
final class RejectArtifactWriter implements TransformChain.Rejections, AutoCloseable {
    enum State { WRITING, SEALED, PUBLISHED_LOCAL, FAILED_UNPUBLISHED, DISCARDED, UNKNOWN }
    @FunctionalInterface interface Checkpoint { void check() throws Exception; }
    interface Output {
        OutputStream stream();
        TrustedFileOutput.Metadata finish() throws IOException;
        void publish() throws IOException;
        boolean discard();
        void close() throws IOException;
    }

    private final RejectArtifactPlan plan;
    private final Output output;
    private final Checkpoint checkpoint;
    private final Thread owner = Thread.currentThread();
    private State state = State.WRITING;
    private long rows, bytes;
    private Descriptor descriptor;
    private boolean closed, operating;

    static RejectArtifactWriter open(RejectArtifactPlan plan, Path operatorRoot, Checkpoint checkpoint) throws Exception {
        if (plan == null || checkpoint == null) throw failure("ARGUMENT");
        try { checkpoint.check(); }
        catch (Exception problem) { throw safe(problem, "CHECKPOINT"); }
        TrustedFileOutput file = TrustedFileOutput.create(operatorRoot, plan.storageIdentity(), plan.artifactId(),
                plan.budget().maxBytes(), FileOutputFormat.NDJSON);
        return new RejectArtifactWriter(plan, new Output() {
            public OutputStream stream() { return file.outputStream(); }
            public TrustedFileOutput.Metadata finish() throws IOException { return file.finish(); }
            public void publish() throws IOException { file.publish(); }
            public boolean discard() { return file.discardUnpublished(); }
            public void close() throws IOException { file.close(); }
        }, checkpoint);
    }

    RejectArtifactWriter(RejectArtifactPlan plan, Output output, Checkpoint checkpoint) throws IOException {
        if (plan == null || output == null || checkpoint == null) throw failure("ARGUMENT");
        this.plan = plan;
        this.output = output;
        this.checkpoint = checkpoint;
    }

    @Override public void accept(String nodeId, int ruleIndex, Integer fieldIndex, TypedRecord row) throws Exception {
        enter(State.WRITING);
        try {
            check();
            plan.checkRow(nodeId, ruleIndex, fieldIndex, row);
            if (rows >= plan.budget().maxRows()) throw failure("ROWS");
            // Reuse the production typed codec: exact decimals, binary/temporal values and Unicode
            // constraints must not drift into a second, subtly different record encoder.
            ByteArrayOutputStream record = new ByteArrayOutputStream(Math.min(256, plan.budget().maxEnvelopeBytes()));
            JsonRecordCodec.Writer encoder = new JsonRecordCodec().beginWriteLines(record, plan.schema(), plan.budget().rowLimits());
            encoder.write(row);
            encoder.finish();
            byte[] encoded = record.toByteArray();
            byte[] prefix = ("{\"schemaVersion\":1,\"nodeId\":\"" + nodeId + "\",\"ruleIndex\":" + ruleIndex
                    + ",\"fieldIndex\":" + fieldIndex + ",\"record\":").getBytes(StandardCharsets.UTF_8);
            long length = (long) prefix.length + encoded.length + 1; // Replace record LF with } + LF.
            if (length > plan.budget().maxEnvelopeBytes() || length > plan.budget().maxBytes() - bytes) throw failure("BYTES");
            byte[] envelope = new byte[(int) length];
            System.arraycopy(prefix, 0, envelope, 0, prefix.length);
            System.arraycopy(encoded, 0, envelope, prefix.length, encoded.length - 1);
            envelope[envelope.length - 2] = '}';
            envelope[envelope.length - 1] = '\n';
            check();
            output.stream().write(envelope);
            require(State.WRITING);
            rows++;
            bytes += length;
        } catch (Exception failure) {
            state = State.FAILED_UNPUBLISHED;
            throw safe(failure, "WRITE");
        } catch (Error failure) {
            state = State.FAILED_UNPUBLISHED;
            throw failure;
        } finally { operating = false; }
    }

    /** Only the source lifecycle owner may call this after successful EOF AND source close. */
    Descriptor seal() throws Exception {
        enter(State.WRITING);
        try {
            check();
            TrustedFileOutput.Metadata metadata = output.finish();
            require(State.WRITING);
            if (metadata == null || metadata.sizeBytes() != bytes || !RejectArtifactPlan.hash(metadata.sha256())) throw failure("SEAL");
            descriptor = Descriptor.create(plan, rows, bytes, metadata.sha256());
            state = State.SEALED;
            return descriptor;
        } catch (Exception failure) {
            state = State.FAILED_UNPUBLISHED;
            throw safe(failure, "SEAL");
        } catch (Error failure) {
            state = State.FAILED_UNPUBLISHED;
            throw failure;
        } finally { operating = false; }
    }

    void publish() throws Exception {
        enter(State.SEALED);
        try {
            try { check(); }
            catch (Exception failure) { state = State.FAILED_UNPUBLISHED; throw safe(failure, "CHECKPOINT"); }
            // Set before invoking arbitrary filesystem code. An exception can occur after publication.
            state = State.UNKNOWN;
            try { output.publish(); state = State.PUBLISHED_LOCAL; }
            catch (Exception failure) { throw failure("PUBLISH_UNKNOWN"); }
        } finally { operating = false; }
    }

    Observation observation() { return new Observation(state, descriptor, rows, bytes); }

    boolean matches(TransformChain chain) throws IOException {
        require(State.WRITING);
        return plan.matches(chain);
    }

    /** A partial input can never be recovered as a complete set after the source owner fails. */
    void invalidateStage() {
        if (Thread.currentThread() == owner && !closed && state == State.WRITING) state = State.FAILED_UNPUBLISHED;
    }

    @Override public void close() throws IOException {
        if (Thread.currentThread() != owner) throw failure("STATE");
        if (closed) return;
        if (operating) { invalidateStage(); throw failure("STATE"); }
        closed = true;
        if (state != State.PUBLISHED_LOCAL && state != State.UNKNOWN) {
            state = State.UNKNOWN;
            try { if (output.discard()) state = State.DISCARDED; }
            catch (RuntimeException | LinkageError ignored) { /* Cleanup did not prove absence. */ }
        }
        try { output.close(); }
        catch (IOException | RuntimeException failure) { throw failure("CLOSE"); }
        if (state == State.UNKNOWN) throw failure("OUTCOME_UNKNOWN");
    }

    private void require(State expected) throws IOException {
        if (Thread.currentThread() != owner || closed || state != expected) throw failure("STATE");
    }

    private void enter(State expected) throws IOException {
        require(expected);
        if (operating) {
            if (state == State.WRITING || state == State.SEALED) state = State.FAILED_UNPUBLISHED;
            throw failure("STATE");
        }
        operating = true;
    }

    private void check() throws Exception {
        if (Thread.currentThread().isInterrupted()) {
            throw new com.sqlmanager.etl.connector.jdbc.ExecutionHooks.Halt(com.sqlmanager.etl.connector.jdbc.FailureCode.CANCELLED);
        }
        checkpoint.check();
        if (closed || state == State.FAILED_UNPUBLISHED) throw failure("STATE");
    }

    private static Exception safe(Exception problem, String stage) {
        if (problem instanceof com.sqlmanager.etl.connector.jdbc.ExecutionHooks.Halt) return problem;
        if (problem instanceof java.sql.SQLTimeoutException) return new java.sql.SQLTimeoutException("TIMEOUT");
        return failure(stage);
    }

    private static IOException failure(String stage) { return new IOException("QUALITY_REJECT_" + stage + "_FAILED"); }

    record Observation(State state, Descriptor descriptor, long acceptedRows, long acceptedBytes) { }

    /** Candidate metadata only. PUBLISHED_LOCAL is still not a parent-confirmed downloadable object. */
    static final class Descriptor {
        private final ObjectNode value;
        private Descriptor(ObjectNode value) { this.value = value.deepCopy(); }
        ObjectNode json() { return value.deepCopy(); }

        static Descriptor create(RejectArtifactPlan plan, long rows, long bytes, String hash) throws IOException {
            ObjectNode value = plan.identity().put("rowCount", rows).put("sizeBytes", bytes).put("sha256", hash);
            return parse(plan, value);
        }

        static Descriptor parse(RejectArtifactPlan plan, JsonNode input) throws IOException {
            try {
                WorkerJson.fields(input, "schemaVersion", "role", "format", "runId", "generation", "snapshotHash",
                        "storageIdentity", "nodeId", "ruleIndex", "fieldIndex", "recordSchemaHash", "artifactId",
                        "mainArtifactId", "rowCount", "sizeBytes", "sha256");
                long rows = WorkerJson.integer(input, "rowCount", 0, plan.budget().maxRows());
                long bytes = WorkerJson.integer(input, "sizeBytes", 0, plan.budget().maxBytes());
                String hash = WorkerJson.text(input, "sha256", 64, false);
                if (!RejectArtifactPlan.hash(hash) || (rows == 0) != (bytes == 0)
                        || rows == 0 && !hash.equals(WorkerJson.hash(""))) throw failure("DESCRIPTOR");
                ObjectNode identity = input.deepCopy();
                identity.remove(ListFields.CONTENT);
                if (!WorkerJson.canonical(identity).toString().equals(WorkerJson.canonical(plan.identity()).toString())) {
                    throw failure("DESCRIPTOR");
                }
                return new Descriptor((ObjectNode) input);
            } catch (IOException | RuntimeException rejected) { throw failure("DESCRIPTOR"); }
        }
        private static final class ListFields {
            static final java.util.List<String> CONTENT = java.util.List.of("rowCount", "sizeBytes", "sha256");
        }
    }
}

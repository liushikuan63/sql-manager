package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.file.TrustedFileOutput;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.ExecutionResult;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.connector.jdbc.RecordJdbcExecutor;
import com.sqlmanager.etl.connector.jdbc.RecordSource;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLTimeoutException;
import java.util.Objects;

/** One JDBC transaction and an independently confirmed set of rejected rows. Neither effect is retried. */
final class RejectJdbcArtifactExecutor {
    private final RejectFileArtifactStager.RejectFactory rejects;
    private final RejectFileArtifactStager.SourceFactory sources;
    private final FileArtifactExecutor.LongClock clock;

    RejectJdbcArtifactExecutor() {
        this(RejectArtifactWriter::open, RejectFileOutputSnapshotPlan::rawSource, System::nanoTime);
    }

    RejectJdbcArtifactExecutor(RejectFileArtifactStager.RejectFactory rejects,
                               RejectFileArtifactStager.SourceFactory sources, FileArtifactExecutor.LongClock clock) {
        this.rejects = Objects.requireNonNull(rejects);
        this.sources = Objects.requireNonNull(sources);
        this.clock = Objects.requireNonNull(clock);
    }

    RejectFileArtifactExecutor.Outcome execute(WorkerStart start, Connection target, PipeExecutionHooks hooks,
                                               long started) throws IOException {
        var plan = start.rejectExecutionPlan;
        var jdbc = plan.jdbc();
        RejectArtifactPlan destination = plan.derive(start.runId, start.generation, start.snapshotHash);
        plan.fileRoot(start.rejectFileRoot);
        plan.outputRoot(start.rejectOutputRoot);
        if (jdbc == null || !WorkerJson.same(destination.artifactId(), start.rejectArtifactPlan.artifactId())) {
            throw WorkerJson.invalid();
        }
        Run run = new Run(start, hooks, started);
        ExecutionResult primary;
        try {
            primary = new RecordJdbcExecutor().execute(run, target, jdbc.records(), hooks,
                    start.metrics.jdbcSink(jdbc.sink().nodeId), run::publish);
        } finally {
            run.cleanup();
        }
        // JDBC observes accepted rows only. The run-level input count includes every rejected record too.
        ExecutionResult result = new ExecutionResult(primary.status(), primary.code(), primary.targetState(),
                run.metrics.readRows, primary.batchedRows(), primary.valueBytes(), primary.elapsedMillis());
        return new RejectFileArtifactExecutor.Outcome(result, run.observation());
    }

    private final class Run implements RecordSource {
        private final WorkerStart start;
        private final PipeExecutionHooks hooks;
        private final long started;
        private final FileOutputSnapshotPlan.Metrics metrics;
        private RejectArtifactWriter writer;
        private RejectArtifactStager.Completion completion;
        private RejectArtifactObservation confirmed;
        private boolean permitPossible, creationUncertain;

        Run(WorkerStart start, PipeExecutionHooks hooks, long started) {
            this.start = start;
            this.hooks = hooks;
            this.started = started;
            this.metrics = new FileOutputSnapshotPlan.Metrics(start.metrics);
        }

        @Override public void read(RowConsumer primary) throws Exception {
            var plan = start.rejectExecutionPlan;
            checkpoint();
            try {
                writer = rejects.open(start.rejectArtifactPlan, Path.of(start.rejectOutputRoot), this::checkpoint);
            } catch (TrustedFileOutput.CreationFailure failure) {
                creationUncertain = failure.cleanupUncertain();
                throw failure;
            }
            RecordSource raw = sources.create(plan, start.rejectFileRoot, hooks, started, metrics);
            completion = RejectArtifactStager.stage(raw, plan.transform(), start.metrics, writer, primary,
                    hooks, started, plan.input().timeoutSeconds());
        }

        // The stager closes the raw input before sealing. The writer must outlive JDBC's source
        // scope so that a failing final batch cannot publish a partial or unusable artifact.
        @Override public void close() { }

        void publish() throws Exception {
            if (completion == null) throw WorkerJson.invalid();
            checkpoint();
            ObjectNode descriptor = writer.observation().descriptor().json();
            permitPossible = true;
            hooks.rejectPublish(descriptor);
            writer.publish();
            confirmed = hooks.rejectPublished(descriptor);
            writer.close();
            if (completion == RejectArtifactStager.Completion.QUALITY_THRESHOLD_EXCEEDED) {
                throw new IllegalArgumentException("QUALITY_THRESHOLD_EXCEEDED");
            }
            checkBudget();
        }

        private void checkBudget() throws Exception {
            if (Thread.currentThread().isInterrupted()) throw new ExecutionHooks.Halt(FailureCode.CANCELLED);
            if (clock.nanoTime() - started >= start.rejectExecutionPlan.input().timeoutSeconds() * 1_000_000_000L) {
                throw new SQLTimeoutException("TIMEOUT");
            }
        }

        private void checkpoint() throws Exception {
            checkBudget();
            hooks.checkMayWrite();
            checkBudget();
        }

        void cleanup() {
            if (writer == null) return;
            try { writer.close(); }
            catch (Exception | LinkageError ignored) { /* Observation, not the close return, proves absence. */ }
        }

        RejectArtifactObservation observation() throws IOException {
            if (confirmed != null) return confirmed;
            if (writer != null) {
                var local = RejectArtifactObservation.fromLocal(start.rejectArtifactPlan, writer.observation());
                if (!permitPossible || local.status() != RejectArtifactObservation.Status.NOT_PUBLISHED) return local;
            }
            // A lost permit ACK is not proof of non-publication, even after successful local discard.
            String status = permitPossible || creationUncertain ? "UNKNOWN" : "NOT_PUBLISHED";
            return RejectArtifactObservation.parse(start.rejectArtifactPlan, WorkerJson.JSON.createObjectNode()
                    .put("schemaVersion", 1).put("status", status).putNull("artifact"));
        }
    }
}

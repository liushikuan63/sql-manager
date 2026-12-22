package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** Authorizes artifact access against the durable run, owner, summary, and frozen snapshot. */
@Service
public class EtlArtifactAccessService {
    private final EtlFlowStore store;
    private final EtlArtifactStore artifacts;

    public EtlArtifactAccessService(EtlFlowStore store, EtlArtifactStore artifacts) {
        this.store = store;
        this.artifacts = artifacts;
    }

    public List<ObjectNode> list(String runId, long actorId, String role) {
        RunArtifactContext context = context(runId, actorId, role);
        boolean rejectPrimary = EtlRejectSnapshotContract.CAPABILITY.equals(context.snapshot.path("capabilityVersion").asText());
        if (!rejectPrimary && !EtlFileOutputContract.supports(context.snapshot.path("capabilityVersion").asText())) {
            return Collections.emptyList();
        }
        String artifactId = EtlFileOutputContract.artifactId(context.runId, context.generation,
                context.snapshotHash, context.snapshot.path("plan").path("sink").path("nodeId").asText());
        ObjectNode artifact = rejectPrimary
                ? artifacts.inspectRejectPrimary(context.snapshot, context.runId, context.generation, context.snapshotHash, artifactId)
                : artifacts.inspect(context.snapshot, context.runId, context.generation, context.snapshotHash, artifactId);
        verifyRowCount(context.summary, artifact);
        return Collections.singletonList(EtlArtifactStore.publicView(artifact));
    }

    public Download open(String runId, String artifactId, long actorId, String role) {
        RunArtifactContext context = context(runId, actorId, role);
        boolean rejectPrimary = EtlRejectSnapshotContract.CAPABILITY.equals(context.snapshot.path("capabilityVersion").asText());
        if (!rejectPrimary && !EtlFileOutputContract.supports(context.snapshot.path("capabilityVersion").asText())) {
            throw unavailable();
        }
        ObjectNode artifact = rejectPrimary
                ? artifacts.inspectRejectPrimary(context.snapshot, context.runId, context.generation, context.snapshotHash, artifactId)
                : artifacts.inspect(context.snapshot, context.runId, context.generation, context.snapshotHash, artifactId);
        verifyRowCount(context.summary, artifact);
        InputStream content = rejectPrimary ? artifacts.openRejectPrimary(context.snapshot, artifact)
                : artifacts.open(context.snapshot, artifact);
        return new Download(artifact, content);
    }

    private RunArtifactContext context(String runId, long actorId, String role) {
        if (actorId < 1 || !("ADMIN".equals(role) || "DBA".equals(role))) throw forbidden();
        if (runId == null || runId.isEmpty()) throw unavailable();
        Map<String, Object> run = store.getRunDetails(runId);
        if (!(run.get("id") instanceof String) || !runId.equals(run.get("id"))
                || !(run.get("flowId") instanceof String) || !(run.get("versionId") instanceof String)) throw unavailable();
        if (!("ADMIN".equals(role) || number(run.get("createBy")) == actorId)) throw forbidden();
        if (!"SUCCEEDED".equals(run.get("status"))) throw unavailable();
        Object summaryValue = run.get("resultSummary");
        if (!(summaryValue instanceof JsonNode)) throw unavailable();
        final ObjectNode summary;
        try { summary = EtlResultSummary.normalize((JsonNode) summaryValue); }
        catch (RuntimeException invalid) { throw unavailable(); }
        if (!"SUCCEEDED".equals(summary.path("status").asText())
                || !"COMMITTED".equals(summary.path("targetState").asText())) throw unavailable();

        Map<String, Object> version = store.getVersion((String) run.get("flowId"), (String) run.get("versionId"));
        Object snapshotValue = version.get("snapshot");
        Object hashValue = run.get("snapshotHash");
        if (!(hashValue instanceof String) || !(version.get("snapshotHash") instanceof String)
                || !hashValue.equals(version.get("snapshotHash")) || !(snapshotValue instanceof JsonNode)) throw unavailable();
        String snapshotHash = (String) hashValue;
        JsonNode snapshot = (JsonNode) snapshotValue;
        if (!snapshotHash.equals(EtlJdbcCompiler.hash(EtlGraphContract.canonical(snapshot).toString()))) throw unavailable();
        long generation = number(run.get("executionGeneration"));
        return new RunArtifactContext(runId, generation, snapshotHash, snapshot, summary);
    }

    private static void verifyRowCount(JsonNode summary, JsonNode artifact) {
        if (summary.path("batchedRows").longValue() != artifact.path("rowCount").longValue()) throw unavailable();
    }

    private static long number(Object value) {
        if (!(value instanceof Number)) throw unavailable();
        try {
            long exact = new java.math.BigDecimal(value.toString()).longValueExact();
            if (exact < 1L) throw unavailable();
            return exact;
        } catch (NumberFormatException | ArithmeticException invalid) {
            throw unavailable();
        }
    }

    private static EtlFlowException forbidden() { return new EtlFlowException("ETL_ARTIFACT_FORBIDDEN", 403); }
    private static EtlFlowException unavailable() { return new EtlFlowException("ETL_ARTIFACT_UNAVAILABLE", 409); }

    public static final class Download {
        private final ObjectNode metadata;
        private final InputStream content;

        public Download(ObjectNode metadata, InputStream content) {
            this.metadata = metadata;
            this.content = content;
        }

        public ObjectNode getMetadata() { return metadata.deepCopy(); }
        public InputStream getContent() { return content; }
    }

    private static final class RunArtifactContext {
        final String runId;
        final long generation;
        final String snapshotHash;
        final JsonNode snapshot;
        final JsonNode summary;

        RunArtifactContext(String runId, long generation, String snapshotHash, JsonNode snapshot, JsonNode summary) {
            this.runId = runId;
            this.generation = generation;
            this.snapshotHash = snapshotHash;
            this.snapshot = snapshot;
            this.summary = summary;
        }
    }
}

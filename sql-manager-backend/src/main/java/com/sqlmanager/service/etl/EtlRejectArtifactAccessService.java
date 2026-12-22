package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;

import java.io.InputStream;

/** Independent durable REJECT facts and byte access; never derives a role from the primary outcome. */
@Service
public class EtlRejectArtifactAccessService {
    private final EtlFlowStore store;
    private final EtlRejectArtifactStore artifacts;

    public EtlRejectArtifactAccessService(EtlFlowStore store, EtlRejectArtifactStore artifacts) {
        this.store = store;
        this.artifacts = artifacts;
    }

    /** Historical confirmation is returned without promising that the physical file is still readable. */
    public ObjectNode read(String runId, long actorId, String role) {
        return store.rejectArtifactReadContext(runId, actorId, role).observation();
    }

    public Download open(String runId, String artifactId, long actorId, String role) {
        EtlFlowStore.RejectArtifactReadContext context = store.rejectArtifactReadContext(runId, actorId, role);
        ObjectNode descriptor = confirmed(context, artifactId);
        return new Download(descriptor, artifacts.open(context.plan(), descriptor));
    }

    /** The metadata describes the entire confirmed artifact; the stream starts after the given physical line. */
    public Download openPage(String runId, String artifactId, long actorId, String role, int afterLine, int limit) {
        // Never cache authorization or the owning SQL observation, even for an empty page.
        EtlFlowStore.RejectArtifactReadContext context = store.rejectArtifactReadContext(runId, actorId, role);
        ObjectNode descriptor = confirmed(context, artifactId);
        if (afterLine < 0 || limit <= 0) throw new EtlFlowException("ETL_INVALID_ARGUMENT", 400);
        return new Download(descriptor, artifacts.openPage(context.plan(), descriptor, afterLine, limit));
    }

    private static ObjectNode confirmed(EtlFlowStore.RejectArtifactReadContext context, String artifactId) {
        ObjectNode observation = context.observation();
        if (context.plan() == null || observation == null || !"CONFIRMED".equals(observation.path("status").asText())) {
            throw unavailable();
        }
        ObjectNode descriptor = EtlRejectArtifactContract.descriptor(observation.get("artifact"), context.plan());
        if (!descriptor.path("artifactId").asText().equals(artifactId)) throw unavailable();
        return descriptor;
    }

    private static EtlFlowException unavailable() {
        return new EtlFlowException("ETL_REJECT_ARTIFACT_UNAVAILABLE", 409);
    }

    public static final class Download {
        private final ObjectNode metadata;
        private final InputStream content;

        public Download(ObjectNode metadata, InputStream content) {
            this.metadata = metadata.deepCopy();
            this.content = content;
        }

        public ObjectNode getMetadata() { return metadata.deepCopy(); }
        public InputStream getContent() { return content; }
    }
}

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
        ObjectNode observation = context.observation();
        if (context.plan() == null || observation == null || !"CONFIRMED".equals(observation.path("status").asText())) {
            throw unavailable();
        }
        ObjectNode descriptor = EtlRejectArtifactContract.descriptor(observation.get("artifact"), context.plan());
        if (!descriptor.path("artifactId").asText().equals(artifactId)) throw unavailable();
        // The store rechecks independent sidecar, typed content, exact bytes/hash/rows and budgets.
        // It returns the verified handle; this read never confirms, repairs, publishes or updates SQL.
        InputStream content = artifacts.open(context.plan(), descriptor);
        return new Download(descriptor, content);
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

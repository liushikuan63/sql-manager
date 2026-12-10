package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;

import java.util.Map;

/**
 * EXP-13C: read-only view of the committed checkpoint (the 13A watermark ledger) plus the cursor a
 * run loaded at START. No table is added and nothing here writes: the ledger stays the single source
 * of truth, and a row whose cursor hash does not match its JSON is reported as corruption.
 */
@Service
public class EtlCheckpointService {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final EtlWatermarkStore watermarks;
    private final EtlFlowStore store;
    private final EtlRunService runs;

    public EtlCheckpointService(EtlWatermarkStore watermarks, EtlFlowStore store, EtlRunService runs) {
        this.watermarks = watermarks;
        this.store = store;
        this.runs = runs;
    }

    /** Latest committed cursor of one source node, or 404 when the node never committed. */
    public ObjectNode flowCheckpoint(String flowId, String versionId, String sourceNodeId) {
        Map<String, Object> row = load(identifier(flowId), identifier(versionId), identifier(sourceNodeId));
        if (row == null) throw error("ETL_CHECKPOINT_ABSENT", 404);
        return view(row);
    }

    /**
     * A run's loaded cursor and, when this run is the one that advanced the ledger, the committed
     * cursor. A run that never committed leaves {@code committed} null instead of borrowing a
     * cursor advanced by a different run.
     */
    public ObjectNode runCheckpoint(String runId) {
        Map<String, Object> run = store.getRun(identifier(runId));
        Map<String, Object> loaded = runs.loadedWatermark(runId);
        ObjectNode out = JSON.createObjectNode();
        out.set("loaded", loaded == null ? JsonNodeFactory.instance.nullNode() : view(loaded));
        Map<String, Object> committed = null;
        String sourceNodeId = sourceNode(run);
        out.put("watermark", sourceNodeId != null);
        if (sourceNodeId != null) {
            Map<String, Object> row = load((String) run.get("flowId"), (String) run.get("versionId"), sourceNodeId);
            if (row != null && runId.equals(row.get("committedRunId"))) committed = row;
        }
        out.set("committed", committed == null ? JsonNodeFactory.instance.nullNode() : view(committed));
        out.put("snapshotHash", (String) run.get("snapshotHash"));
        return out;
    }

    /** The frozen source node only when the published snapshot declares an append-only cursor. */
    private String sourceNode(Map<String, Object> run) {
        JsonNode snapshot = (JsonNode) store.getVersion((String) run.get("flowId"), (String) run.get("versionId"))
                .get("snapshot");
        JsonNode source = snapshot.path("plan").path("source");
        if (!source.has("watermarkMode")) return null;
        String nodeId = source.path("nodeId").asText();
        return nodeId.isEmpty() ? null : nodeId;
    }

    private Map<String, Object> load(String flowId, String versionId, String sourceNodeId) {
        try {
            return watermarks.load(flowId, versionId, sourceNodeId);
        } catch (EtlFlowException failure) {
            // The ledger reports a missing/unreadable row with its own code; the checkpoint view
            // exposes a stable checkpoint code instead of leaking the watermark error namespace.
            throw error("ETL_CHECKPOINT_UNAVAILABLE", 503);
        }
    }

    private static ObjectNode view(Map<String, Object> row) {
        String cursorJson = (String) row.get("cursorJson");
        String cursorHash = (String) row.get("cursorHash");
        if (cursorJson == null || cursorHash == null || !cursorHash.equals(EtlWatermarkStore.hash(cursorJson))) {
            throw error("ETL_CHECKPOINT_CORRUPT", 503);
        }
        Object cursor = row.get("cursor");
        if (!(cursor instanceof JsonNode)) throw error("ETL_CHECKPOINT_CORRUPT", 503);
        ObjectNode view = JSON.createObjectNode();
        view.put("stateVersion", ((Number) row.get("stateVersion")).intValue());
        view.set("cursor", ((JsonNode) cursor).deepCopy());
        view.put("cursorHash", cursorHash);
        view.put("committedGeneration", ((Number) row.get("committedGeneration")).longValue());
        view.put("committedRunId", (String) row.get("committedRunId"));
        view.put("committedAt", (String) row.get("committedAt"));
        return view;
    }

    private static String identifier(String value) {
        if (value == null || value.isEmpty() || value.length() > 128 || !value.matches("[A-Za-z0-9_.:-]+")) {
            throw error("ETL_INVALID_ARGUMENT", 422);
        }
        return value;
    }

    private static EtlFlowException error(String code, int status) { return new EtlFlowException(code, status); }
}

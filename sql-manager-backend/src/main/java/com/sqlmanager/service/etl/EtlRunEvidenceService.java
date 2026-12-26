package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * EXP-16A: baseline/recheck evidence for one run. The target is derived from the frozen snapshot
 * only; a baseline failure is recorded as UNAVAILABLE and never blocks or rewrites the run.
 */
@Service
public class EtlRunEvidenceService {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final EtlFlowStore store;
    private final EtlRunEvidenceStore evidence;
    private final EtlTargetEvidenceAdapter adapter;
    private final Clock clock;

    /**
     * Two constructors exist (the second takes an injectable {@link Clock} for tests), so Spring
     * cannot pick one implicitly. Without this annotation the bean fails with
     * "No default constructor found" and the whole application refuses to start.
     */
    @org.springframework.beans.factory.annotation.Autowired
    public EtlRunEvidenceService(EtlFlowStore store, EtlRunEvidenceStore evidence, EtlTargetEvidenceAdapter adapter) {
        this(store, evidence, adapter, Clock.systemUTC());
    }

    EtlRunEvidenceService(EtlFlowStore store, EtlRunEvidenceStore evidence, EtlTargetEvidenceAdapter adapter, Clock clock) {
        this.store = store;
        this.evidence = evidence;
        this.adapter = adapter;
        this.clock = clock;
    }

    /** Records BASELINE (failure tolerated) or RECHECK (failure surfaced) for one run. */
    public Map<String, Object> observe(long actorId, String idempotencyKey, String runId, String phase) {
        if (!"BASELINE".equals(phase) && !"RECHECK".equals(phase)) {
            throw error("ETL_EVIDENCE_INVALID", 422);
        }
        Map<String, Object> run = store.getRun(runId);
        Map<String, Object> version = store.getVersion((String) run.get("flowId"), (String) run.get("versionId"));
        JsonNode snapshot = (JsonNode) version.get("snapshot");
        String hash = (String) run.get("snapshotHash");
        if (snapshot == null || hash == null || !hash.equals(version.get("snapshotHash"))) {
            throw error("ETL_EVIDENCE_INVALID", 422);
        }
        if ("RECHECK".equals(phase) && !EtlRunEvidenceStore.canRecheck(run.get("status"))) {
            throw error("ETL_EVIDENCE_INSUFFICIENT", 409);
        }
        JsonNode sinks = snapshot.path("plan").path("sinks");
        if (sinks.isArray() && sinks.size() > 1) throw error("ETL_EVIDENCE_INSUFFICIENT", 409);
        JsonNode sink = snapshot.path("plan").path("sink");
        String targetKey = sink.path("tableIdentity").asText();
        int maxRows = snapshot.path("plan").path("budgets").path("maxRows").asInt(10_000);
        long generation = ((Number) run.get("executionGeneration")).longValue();
        if ("RECHECK".equals(phase)) {
            Optional<Map<String, Object>> replay = evidence.replayRecheck(actorId, idempotencyKey, runId,
                    generation, hash, targetKey);
            if (replay.isPresent()) return replay.get();
        }
        try {
            EtlTargetEvidenceAdapter.Observation observation = adapter.observe(sink, maxRows);
            return evidence.observe(actorId, idempotencyKey, runId, generation, hash, targetKey, phase,
                    "COUNT_PK_DIGEST", observation.verdict(), observation.json());
        } catch (EtlFlowException failure) {
            if (!"BASELINE".equals(phase)) throw failure;
            return evidence.observe(actorId, idempotencyKey, runId, generation, hash, targetKey, phase,
                    "COUNT_PK_DIGEST", "UNAVAILABLE",
                    "{\"count\":null,\"pkDigest\":null,\"pkDigestAlgo\":\"SHA-256\",\"sampledAt\":\""
                            + clock.instant() + "\",\"elapsedMillis\":0}");
        }
    }

    public ObjectNode list(String runId) {
        List<Map<String, Object>> rows = evidence.list(runId);
        if (rows.isEmpty()) throw error("ETL_EVIDENCE_NOT_FOUND", 404);
        Map<String, Object> run = store.getRun(runId);
        ObjectNode out = JSON.createObjectNode();
        out.put("runId", runId);
        out.put("generation", ((Number) run.get("executionGeneration")).longValue());
        out.put("snapshotHash", (String) run.get("snapshotHash"));
        out.put("targetKey", rows.get(0).get("targetKey") == null ? "" : String.valueOf(rows.get(0).get("targetKey")));
        ArrayNode list = out.putArray("rows");
        for (Map<String, Object> row : rows) list.add(view(row));
        return out;
    }

    private static ObjectNode view(Map<String, Object> row) {
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        out.put("phase", String.valueOf(row.get("phase")));
        if (row.get("id") != null) out.put("id", String.valueOf(row.get("id")));
        out.put("adapter", String.valueOf(row.get("adapter")));
        out.put("verdictClass", String.valueOf(row.get("verdictClass")));
        out.set("observation", row.get("observation") instanceof JsonNode
                ? ((JsonNode) row.get("observation")).deepCopy() : JsonNodeFactory.instance.nullNode());
        out.put("observationHash", String.valueOf(row.get("observationHash")));
        out.put("createTime", String.valueOf(row.get("createTime")));
        return out;
    }

    private static EtlFlowException error(String code, int status) { return new EtlFlowException(code, status); }
}

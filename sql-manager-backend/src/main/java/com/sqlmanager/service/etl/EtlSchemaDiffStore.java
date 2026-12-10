package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

/**
 * EXP-14A read-only schema diff of a draft against a published baseline.
 *
 * <p>Stateless by design: it reads through the caller's {@link EtlFlowStore}, compiles the locked
 * draft in memory with the caller-supplied factory and compares with the pure {@link EtlSchemaDiff}.
 * It writes nothing, so the endpoint cannot leave a version, a schema snapshot or a diff row behind.
 * Publication persistence lives in {@link EtlFlowStore} so those rows commit in the same transaction
 * as the version instead of a second one.</p>
 */
public final class EtlSchemaDiffStore {
    private EtlSchemaDiffStore() { }

    /**
     * Compares the locked draft revision against a baseline. An explicit {@code baseVersionId} that is
     * missing or belongs to another flow is {@code ETL_SCHEMA_BASELINE_MISSING}; a flow with no
     * published version has a null baseline and therefore a COMPATIBLE verdict with no changes.
     */
    public static Map<String, Object> diff(EtlFlowStore flows, String flowId, long expectedRevision,
                                           String baseVersionId, int limit,
                                           Function<JsonNode, JsonNode> snapshotFactory) {
        if (flows == null || snapshotFactory == null) { throw new EtlFlowException("ETL_INVALID_ARGUMENT", 400); }
        Map<String, Object> draft = flows.getDraftForValidation(flowId, expectedRevision);
        JsonNode definition = draft.get("definition") instanceof JsonNode
                ? (JsonNode) draft.get("definition") : null;
        if (definition == null || !definition.isObject()) {
            throw new EtlFlowException("ETL_SCHEMA_DIFF_UNSUPPORTED", 422);
        }
        JsonNode candidate;
        try {
            candidate = snapshotFactory.apply(definition.deepCopy());
        } catch (EtlFlowException safeFailure) {
            throw safeFailure;
        } catch (EtlGraphContract.ContractException safeFailure) {
            throw new EtlFlowException(safeFailure.getCode(), 422);
        } catch (RuntimeException unsafeFailure) {
            throw new EtlFlowException("ETL_SCHEMA_DIFF_UNSUPPORTED", 422);
        }
        Map<String, EtlSchemaDiff.NodeSchema> candidateSchemas = EtlSchemaDiff.schemas(candidate, true);

        Map<String, Object> source;
        if (baseVersionId != null) {
            try {
                source = flows.getVersion(flowId, baseVersionId);
            } catch (EtlFlowException missing) {
                if ("ETL_NOT_FOUND".equals(missing.getCode())) {
                    throw new EtlFlowException("ETL_SCHEMA_BASELINE_MISSING", 404);
                }
                throw missing;
            }
        } else {
            source = flows.latestVersion(flowId);
        }
        Map<String, Object> baseline = null;
        Map<String, EtlSchemaDiff.NodeSchema> baseSchemas = Collections.emptyMap();
        if (source != null) {
            baseline = new LinkedHashMap<String, Object>();
            baseline.put("versionId", source.get("id"));
            baseline.put("versionNo", source.get("versionNo"));
            baseSchemas = EtlSchemaDiff.schemas((JsonNode) source.get("snapshot"), false);
        }
        // No published baseline means nothing has been replaced yet: COMPATIBLE with no changes, the
        // same first-publication rule the publish transaction applies.
        EtlSchemaDiff.Result result = source == null
                ? EtlSchemaDiff.firstPublication(candidateSchemas)
                : EtlSchemaDiff.compare(baseSchemas, candidateSchemas, limit);
        Map<String, Object> candidateView = new LinkedHashMap<String, Object>();
        candidateView.put("draftRevision", expectedRevision);
        Map<String, Object> response = new LinkedHashMap<String, Object>();
        response.put("policyVersion", EtlSchemaDiff.POLICY_VERSION);
        response.put("verdict", result.verdict);
        response.put("base", baseline);
        response.put("candidate", candidateView);
        response.put("nodes", result.nodes);
        response.put("changes", result.changes);
        response.put("truncated", result.truncated);
        return response;
    }
}

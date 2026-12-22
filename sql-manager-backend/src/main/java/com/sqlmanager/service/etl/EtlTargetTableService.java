package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.config.RuntimeExecutionGate;
import org.springframework.stereotype.Service;

/** The manual operation shares the same admission monitor as scheduling, reruns and legacy writers. */
@Service
public class EtlTargetTableService {
    private final EtlFlowStore store;
    private final EtlJdbcCompiler compiler;
    private final EtlAdmissionGuard admission;
    private final RuntimeExecutionGate gate;

    public EtlTargetTableService(EtlFlowStore store, EtlJdbcCompiler compiler, EtlAdmissionGuard admission,
                                 RuntimeExecutionGate gate) {
        this.store = store;
        this.compiler = compiler;
        this.admission = admission;
        this.gate = gate;
    }

    public ObjectNode preview(long actor, String flow, long revision, String environment, String node) {
        gate.assertReady();
        JsonNode definition = (JsonNode) store.getDraftForValidation(flow, revision).get("definition");
        ObjectNode plan = plan(actor, flow, definition, node);
        return plan.put("planHash", bind(actor, flow, revision, environment, plan));
    }

    private ObjectNode plan(long actor, String flow, JsonNode definition, String node) {
        JsonNode refs = compiler.tableReferences(definition);
        store.authorizeTableConnections(flow, actor, refs);
        ObjectNode plan = compiler.previewTarget(definition, store::resolveSubflow, node);
        if (!refs.equals(compiler.tableReferences(definition))) throw new EtlFlowException("ETL_CONNECTION_CHANGED", 409);
        return plan;
    }

    private static String bind(long actor, String flow, long revision, String environment, ObjectNode plan) {
        return EtlJdbcCompiler.hash(actor + "\n" + flow + "\n" + revision + "\n" + environment + "\n" + plan.get("planHash").asText());
    }

    public ObjectNode create(long actor, String flow, long revision, String environment, String node, String hash, String key) {
        gate.assertReady();
        JsonNode current = (JsonNode) store.getDraftForValidation(flow, revision).get("definition");
        store.authorizeTableConnections(flow, actor, compiler.tableReferences(current));
        return admission.admitRun(() -> store.createTargetTable(actor, flow, revision, key, environment, node, hash, definition -> {
            admission.checkNewRun();
            ObjectNode plan = plan(actor, flow, definition, node);
            if (!"BEFORE_PUBLISH".equals(plan.path("mode").textValue())) throw new EtlFlowException("ETL_TABLE_CREATION_INVALID", 422);
            if (plan.path("exists").asBoolean()) throw new EtlFlowException("ETL_TABLE_ALREADY_EXISTS", 409);
            if (!bind(actor, flow, revision, environment, plan).equals(hash)) throw new EtlFlowException("ETL_TABLE_PLAN_CHANGED", 409);
            ObjectNode result = compiler.createTarget(definition, store::resolveSubflow, node, plan.get("planHash").asText(), target -> {
                store.authorizeTableConnections(flow, actor, compiler.tableReferences(definition));
                admission.checkNewRun();
                if (store.isTargetLocked(target)) throw new EtlFlowException("ETL_TARGET_BUSY", 409);
            });
            return result.put("planHash", hash);
        }));
    }
}

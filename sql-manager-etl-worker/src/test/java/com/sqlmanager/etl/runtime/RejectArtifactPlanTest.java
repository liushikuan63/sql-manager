package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.core.TypedRecord;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class RejectArtifactPlanTest {
    static final String RUN = "d9896328-f0b1-44fb-85a4-995a551d9790";
    static final String SNAPSHOT = "a".repeat(64), PRIMARY = "b".repeat(64), STORAGE = "c".repeat(64);

    @Test void identityIsFrozenRoleSeparatedAndSensitiveToRunGenerationSchemaAndBudgets() throws Exception {
        ArrayNode fields = fields();
        RejectArtifactPlan plan = create(RUN, 1, SNAPSHOT, PRIMARY, STORAGE, "guard", 0, 0, fields, budget());
        assertEquals(plan.artifactId(), plan().artifactId());
        assertNotEquals(PRIMARY, plan.artifactId());
        ObjectNode copy = plan.identity(); copy.put("role", "PRIMARY");
        ((ObjectNode) fields.get(1)).put("maxLength", 12);
        assertEquals("REJECT", plan.identity().get("role").textValue());
        assertNotEquals(plan.artifactId(), create(RUN, 2, SNAPSHOT, PRIMARY, STORAGE, "guard", 0, 0, fields(), budget()).artifactId());
        assertNotEquals(plan.artifactId(), create(RUN, 1, "d".repeat(64), PRIMARY, STORAGE, "guard", 0, 0, fields(), budget()).artifactId());
        assertNotEquals(plan.artifactId(), create(RUN, 1, SNAPSHOT, PRIMARY, STORAGE, "guard", 0, 0, fields, budget()).artifactId());
        assertNotEquals(plan.artifactId(), plan(new RejectArtifactPlan.Budget(0, 65_536, 4096, 8192)).artifactId());
        plan.checkRow("guard", 0, 0, row(-1L, "more than twelve characters"));
    }

    @Test void invalidIdentitiesSchemasAndPrimaryCollisionFailWithoutExposingConfiguredText() throws Exception {
        for (String run : new String[]{null, "private-value", RUN.toUpperCase()}) {
            assertInvalid(() -> create(run, 1, SNAPSHOT, PRIMARY, STORAGE, "guard", 0, 0, fields(), budget()));
        }
        assertInvalid(() -> create(RUN, 0, SNAPSHOT, PRIMARY, STORAGE, "guard", 0, 0, fields(), budget()));
        assertInvalid(() -> create(RUN, 1, "secret", PRIMARY, STORAGE, "guard", 0, 0, fields(), budget()));
        assertInvalid(() -> create(RUN, 1, SNAPSHOT, PRIMARY, STORAGE, "../private", 0, 0, fields(), budget()));
        assertInvalid(() -> create(RUN, 1, SNAPSHOT, PRIMARY, STORAGE, "guard", 1, 0, fields(), budget()));
        assertInvalid(() -> create(RUN, 1, SNAPSHOT, PRIMARY, STORAGE, "guard", 0, -1, fields(), budget()));
        assertInvalid(() -> create(RUN, 1, SNAPSHOT, PRIMARY, STORAGE, "guard", 0, 3, fields(), budget()));
        assertInvalid(() -> create(RUN, 1, SNAPSHOT, plan().artifactId(), STORAGE, "guard", 0, 0, fields(), budget()));
        ArrayNode unknown = fields(); ((ObjectNode) unknown.get(0)).put("secret", "private");
        assertInvalid(() -> create(RUN, 1, SNAPSHOT, PRIMARY, STORAGE, "guard", 0, 0, unknown, budget()));
        assertInvalid(() -> create(RUN, 1, SNAPSHOT, PRIMARY, STORAGE, "guard", 0, 0, WorkerJson.JSON.createArrayNode(), budget()));
        assertNull(create(RUN, Long.MAX_VALUE, SNAPSHOT, PRIMARY, STORAGE, "guard", 0, null, fields(), budget()).fieldIndex());
    }

    @Test void budgetsAreBoundedAndZeroRowsIsAnExplicitValidAllowance() {
        assertEquals(0, new RejectArtifactPlan.Budget(0, 1, 1, 1).maxRows());
        for (long rows : new long[]{-1, 100001, Long.MAX_VALUE}) {
            assertThrows(IllegalArgumentException.class, () -> new RejectArtifactPlan.Budget(rows, 1024, 16, 1024));
        }
        assertThrows(IllegalArgumentException.class, () -> new RejectArtifactPlan.Budget(1, Long.MAX_VALUE, 16, 1024));
        assertThrows(IllegalArgumentException.class, () -> new RejectArtifactPlan.Budget(1, 1024, 1025, 1024));
    }

    @Test void descriptorRejectsUnknownNullStaleAndWrongRoleFieldsAndPreservesExactIntegers() throws Exception {
        RejectArtifactPlan plan = plan();
        ObjectNode good = RejectArtifactWriter.Descriptor.create(plan, 1, 128, "d".repeat(64)).json();
        assertEquals(good, RejectArtifactWriter.Descriptor.parse(plan, good).json());
        for (String field : java.util.List.of("schemaVersion", "role", "format", "runId", "generation", "snapshotHash",
                "storageIdentity", "nodeId", "ruleIndex", "fieldIndex", "recordSchemaHash", "artifactId", "mainArtifactId",
                "rowCount", "sizeBytes", "sha256")) {
            ObjectNode missing = good.deepCopy(); missing.remove(field);
            assertThrows(java.io.IOException.class, () -> RejectArtifactWriter.Descriptor.parse(plan, missing), field);
            ObjectNode nil = good.deepCopy(); nil.putNull(field);
            assertThrows(java.io.IOException.class, () -> RejectArtifactWriter.Descriptor.parse(plan, nil), field);
        }
        for (ObjectNode invalid : java.util.List.of(good.deepCopy().put("role", "PRIMARY"), good.deepCopy().put("generation", 2),
                good.deepCopy().put("schemaVersion", 2), good.deepCopy().put("rowCount", 1.0),
                good.deepCopy().put("rowCount", "1"), good.deepCopy().put("sizeBytes", -1),
                good.deepCopy().put("rowCount", 0), good.deepCopy().put("unexpected", true))) {
            assertThrows(java.io.IOException.class, () -> RejectArtifactWriter.Descriptor.parse(plan, invalid));
        }
        ObjectNode empty = RejectArtifactWriter.Descriptor.create(plan, 0, 0, WorkerJson.hash("")).json();
        assertEquals(0, empty.get("sizeBytes").longValue());
        assertThrows(java.io.IOException.class, () -> RejectArtifactWriter.Descriptor.parse(plan, empty.put("sha256", "d".repeat(64))));
    }

    static RejectArtifactPlan plan() throws Exception { return plan(budget()); }
    static RejectArtifactPlan plan(RejectArtifactPlan.Budget budget) throws Exception {
        return create(RUN, 1, SNAPSHOT, PRIMARY, STORAGE, "guard", 0, 0, fields(), budget);
    }
    static RejectArtifactPlan create(String run, long generation, String snapshot, String primary, String storage,
                                     String node, int rule, Integer field, ArrayNode fields, RejectArtifactPlan.Budget budget) throws Exception {
        return RejectArtifactPlan.create(run, generation, snapshot, primary, storage, node, rule, field, fields, budget);
    }
    static RejectArtifactPlan.Budget budget() { return new RejectArtifactPlan.Budget(10, 65_536, 4096, 8192); }
    static ArrayNode fields() {
        ArrayNode fields = WorkerJson.JSON.createArrayNode();
        fields.addObject().put("name", "v").put("type", "INT64").put("nullable", true);
        fields.addObject().put("name", "record").put("type", "STRING").put("nullable", true).put("maxLength", 4096);
        fields.addObject().put("name", "amount").put("type", "DECIMAL").put("nullable", false).put("precision", 38).put("scale", 6);
        return fields;
    }
    static TypedRecord row(Long v, String text) throws Exception {
        return new TypedRecord(RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(fields())),
                Arrays.asList(v, text, new BigDecimal("9007199254740993.000001")));
    }
    static TransformChain chain(Long maxFailures) throws Exception {
        ObjectNode step = WorkerJson.JSON.createObjectNode().put("nodeId", "guard").put("kind", "ASSERT");
        step.set("inputFields", fields()); step.set("outputFields", fields());
        ObjectNode config = step.putObject("config");
        config.putObject("predicate").put("op", "GE").put("field", "v").put("value", 0);
        ObjectNode quality = config.putObject("quality").put("action", "REJECT");
        if (maxFailures != null) quality.put("maxFailures", maxFailures);
        return TransformChain.compileQuality(fields(), WorkerJson.JSON.createArrayNode().add(step), 8192);
    }
    private static void assertInvalid(Action action) {
        java.io.IOException failure = assertThrows(java.io.IOException.class, action::run);
        assertEquals("QUALITY_REJECT_PLAN_INVALID", failure.getMessage()); assertNull(failure.getCause());
    }
    @FunctionalInterface private interface Action { void run() throws Exception; }
}

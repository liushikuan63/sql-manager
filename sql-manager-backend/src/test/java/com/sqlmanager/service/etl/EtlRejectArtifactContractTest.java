package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class EtlRejectArtifactContractTest {
    static final String RUN = "d9896328-f0b1-44fb-85a4-995a551d9790";
    static final String SNAPSHOT = repeat('a'), PRIMARY = repeat('b'), STORAGE = repeat('c');

    @Test void fieldNamesMatchJava21WhitespaceRatherThanJava8TrimOrUnicodeTables() {
        for (String name : Arrays.asList("\u1680", "\u2000", "\u2001", "\u2002", "\u2003", "\u2004", "\u2005", "\u2006",
                "\u2008", "\u2009", "\u200a", "\u2028", "\u2029", "\u205f", "\u3000", " \u2003 ")) {
            ArrayNode fields = JsonNodeFactory.instance.arrayNode(); fields.addObject().put("name", name).put("type", "INT64").put("nullable", false);
            safe(() -> plan(1, 0, fields, budget()));
        }
        for (String name : Arrays.asList("\u180e", "\u00a0", "\u2007", "\u202f", "v\u2003")) {
            ArrayNode fields = JsonNodeFactory.instance.arrayNode(); fields.addObject().put("name", name).put("type", "INT64").put("nullable", false);
            assertNotNull(plan(1, 0, fields, budget()));
        }
    }

    @Test void identityIsRoleSeparatedFrozenAndIncludesEveryFieldConstraintAndBudget() {
        ArrayNode fields = fields(); ObjectNode budget = budget();
        EtlRejectArtifactContract.Plan plan = plan(1, 0, fields, budget);
        assertNotEquals(PRIMARY, plan.identity().get("artifactId").textValue());
        ((ObjectNode) fields.get(1)).put("maxLength", 13); budget.put("maxRows", 0);
        assertNotEquals(plan.identity(), plan(1, 0, fields, budget).identity());
        assertNotEquals(plan.identity(), plan(2, 0, fields(), budget()).identity());
        assertNotEquals(plan.identity(), plan(1, null, fields(), budget()).identity());
        plan.identity().put("role", "PRIMARY"); assertEquals("REJECT", plan.identity().get("role").textValue());
        assertEquals(13, plan.identity().size());
    }

    @Test void invalidPlanInputsAreBoundedStrictAndSafe() {
        for (String key : Arrays.asList("maxRows", "maxBytes", "maxFieldBytes", "maxEnvelopeBytes")) {
            ObjectNode missing = budget(); missing.remove(key); safe(() -> plan(1, 0, fields(), missing));
            ObjectNode nil = budget().putNull(key); safe(() -> plan(1, 0, fields(), nil));
            ObjectNode decimal = budget().put(key, 1.0); safe(() -> plan(1, 0, fields(), decimal));
        }
        for (ObjectNode bad : Arrays.asList(budget().put("maxRows", -1), budget().put("maxRows", 100001),
                budget().put("maxBytes", 67108865), budget().put("maxFieldBytes", 1048577),
                budget().put("maxEnvelopeBytes", 8388609), budget().put("maxFieldBytes", 8193),
                budget().put("maxEnvelopeBytes", 65537), budget().put("secret", "unsafe-row"))) {
            safe(() -> plan(1, 0, fields(), bad));
        }
        safe(() -> plan(0, 0, fields(), budget())); safe(() -> plan(1, -1, fields(), budget()));
        safe(() -> plan(1, 2, fields(), budget()));
        safe(() -> EtlRejectArtifactContract.plan(RUN.toUpperCase(), 1, SNAPSHOT, PRIMARY, STORAGE, "guard", 0, 0, fields(), budget()));
        safe(() -> EtlRejectArtifactContract.plan(RUN, 1, SNAPSHOT, PRIMARY, STORAGE, "../private", 0, 0, fields(), budget()));
        String collision = plan(1, 0, fields(), budget()).identity().get("artifactId").textValue();
        safe(() -> EtlRejectArtifactContract.plan(RUN, 1, SNAPSHOT, collision, STORAGE, "guard", 0, 0, fields(), budget()));
        ArrayNode extra = fields(); ((ObjectNode) extra.get(0)).put("secret", "unsafe-row");
        safe(() -> plan(1, 0, extra, budget()));
        assertEquals(Long.MAX_VALUE, plan(Long.MAX_VALUE, null, fields(), budget().put("maxRows", 0)).identity().get("generation").longValue());
    }

    @Test void storageBindingPinsTheCompleteOriginalBudgetAndPrimaryIdentityIndependentlyOfNullableObservation() {
        ObjectNode budget = budget(); EtlRejectArtifactContract.Plan plan = plan(1, 0, fields(), budget);
        ObjectNode binding = plan.identity(); binding.set("budget", budget.deepCopy());
        String expected = EtlJdbcCompiler.hash("etl-reject-storage-plan-v1\0" + EtlGraphContract.canonical(binding).toString());
        assertEquals(expected, plan.storageBindingHash());
        budget.put("maxEnvelopeBytes", 4096); assertEquals(expected, plan.storageBindingHash());
        assertNotEquals(expected, plan(1, 0, fields(), budget).storageBindingHash());
        EtlRejectArtifactContract.Plan otherPrimary = EtlRejectArtifactContract.plan(RUN, 1, SNAPSHOT,
                repeat('d'), STORAGE, "guard", 0, 0, fields(), budget());
        assertEquals(plan.identity().get("artifactId"), otherPrimary.identity().get("artifactId"));
        assertNotEquals(expected, otherPrimary.storageBindingHash());
    }

    @Test void independentObservationRequiresCompleteConfirmedMetadataButAllowsUnknownWithoutIt() {
        EtlRejectArtifactContract.Plan plan = plan(1, 0, fields(), budget());
        for (String status : Arrays.asList("CONFIRMED", "UNKNOWN")) {
            ObjectNode input = value(status, descriptor(plan));
            assertEquals(input, EtlRejectArtifactContract.normalize(input, plan));
            ObjectNode copy = EtlRejectArtifactContract.normalize(input, plan); copy.putNull("artifact");
            assertTrue(input.get("artifact").isObject());
        }
        for (String status : Arrays.asList("UNKNOWN", "NOT_PUBLISHED")) {
            assertTrue(EtlRejectArtifactContract.normalize(value(status, null), plan).get("artifact").isNull());
        }
        safe(() -> EtlRejectArtifactContract.normalize(value("CONFIRMED", null), plan));
        safe(() -> EtlRejectArtifactContract.normalize(value("NOT_PUBLISHED", descriptor(plan)), plan));
        safe(() -> EtlRejectArtifactContract.normalize(value("PUBLISHED_LOCAL", descriptor(plan)), plan));
        safe(() -> EtlRejectArtifactContract.normalize(value("UNKNOWN", null).put("schemaVersion", 2), plan));
        safe(() -> EtlRejectArtifactContract.normalize(value("UNKNOWN", null).put("schemaVersion", 1.0), plan));
        safe(() -> EtlRejectArtifactContract.normalize(value("UNKNOWN", null).put("secret", "unsafe-row"), plan));
        for (String key : Arrays.asList("schemaVersion", "status", "artifact")) {
            ObjectNode missing = value("CONFIRMED", descriptor(plan)); missing.remove(key);
            safe(() -> EtlRejectArtifactContract.normalize(missing, plan));
        }
    }

    @Test void descriptorRejectsMissingWrongRoleStaleSchemaAndContentBudgetViolations() {
        EtlRejectArtifactContract.Plan plan = plan(1, 0, fields(), budget()); ObjectNode good = descriptor(plan);
        for (String field : Arrays.asList("schemaVersion", "role", "format", "runId", "generation", "snapshotHash", "storageIdentity",
                "nodeId", "ruleIndex", "fieldIndex", "recordSchemaHash", "artifactId", "mainArtifactId", "rowCount", "sizeBytes", "sha256")) {
            ObjectNode missing = good.deepCopy(); missing.remove(field); safe(() -> EtlRejectArtifactContract.descriptor(missing, plan));
            ObjectNode nil = good.deepCopy().putNull(field); safe(() -> EtlRejectArtifactContract.descriptor(nil, plan));
        }
        for (ObjectNode bad : Arrays.asList(good.deepCopy().put("role", "PRIMARY"), good.deepCopy().put("format", "NDJSON"),
                good.deepCopy().put("generation", 2), good.deepCopy().put("recordSchemaHash", repeat('d')),
                good.deepCopy().put("rowCount", 11), good.deepCopy().put("sizeBytes", 65537),
                good.deepCopy().put("sizeBytes", 1.0), good.deepCopy().put("rowCount", "1"),
                good.deepCopy().put("rowCount", 0), good.deepCopy().put("sha256", repeat('D')), good.deepCopy().put("extra", true))) {
            safe(() -> EtlRejectArtifactContract.descriptor(bad, plan));
        }
        ObjectNode empty = plan.identity().put("rowCount", 0).put("sizeBytes", 0).put("sha256", EtlJdbcCompiler.hash(""));
        assertEquals(empty, EtlRejectArtifactContract.descriptor(empty, plan));
        safe(() -> EtlRejectArtifactContract.descriptor(empty.put("sha256", repeat('d')), plan));
    }

    @Test void strictByteReaderRejectsDuplicateKeysTrailingRootsAndOversizedOrInvalidUtf8() {
        EtlRejectArtifactContract.Plan plan = plan(1, 0, fields(), budget()); String json = value("UNKNOWN", null).toString();
        assertEquals(value("UNKNOWN", null), EtlRejectArtifactContract.read(json.getBytes(StandardCharsets.UTF_8), plan));
        for (byte[] bytes : Arrays.asList((json + "{}").getBytes(StandardCharsets.UTF_8),
                "{\"schemaVersion\":1,\"status\":\"UNKNOWN\",\"status\":\"CONFIRMED\",\"artifact\":null}".getBytes(StandardCharsets.UTF_8),
                new byte[4097], new byte[]{(byte) 0xc3, (byte) 0x28})) {
            safe(() -> EtlRejectArtifactContract.read(bytes, plan));
        }
        safe(() -> EtlRejectArtifactContract.read(null, plan));
        safe(() -> EtlRejectArtifactContract.normalize(value("UNKNOWN", null), null));
    }

    static EtlRejectArtifactContract.Plan plan(long generation, Integer field, ArrayNode fields, ObjectNode budget) {
        return EtlRejectArtifactContract.plan(RUN, generation, SNAPSHOT, PRIMARY, STORAGE, "guard", 0, field, fields, budget);
    }
    static ArrayNode fields() {
        ArrayNode result = JsonNodeFactory.instance.arrayNode();
        result.addObject().put("name", "v").put("type", "INT64").put("nullable", true);
        result.addObject().put("name", "record").put("type", "STRING").put("nullable", true).put("maxLength", 4096);
        return result;
    }
    static ObjectNode budget() { return JsonNodeFactory.instance.objectNode().put("maxRows", 10).put("maxBytes", 65536).put("maxFieldBytes", 4096).put("maxEnvelopeBytes", 8192); }
    static ObjectNode descriptor(EtlRejectArtifactContract.Plan plan) { return plan.identity().put("rowCount", 1).put("sizeBytes", 128).put("sha256", repeat('d')); }
    static ObjectNode value(String status, ObjectNode artifact) {
        ObjectNode value = JsonNodeFactory.instance.objectNode().put("schemaVersion", 1).put("status", status);
        if (artifact == null) value.putNull("artifact"); else value.set("artifact", artifact.deepCopy()); return value;
    }
    private static String repeat(char value) { char[] chars = new char[64]; Arrays.fill(chars, value); return new String(chars); }
    private static void safe(org.junit.jupiter.api.function.Executable action) {
        EtlGraphContract.ContractException failure = assertThrows(EtlGraphContract.ContractException.class, action);
        assertEquals("ETL_REJECT_ARTIFACT_INVALID", failure.getMessage()); assertNull(failure.getCause());
    }
}

package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.*;

/** Real Java 21 snapshot bytes consumed on Java 8; neither runtime admission nor publication. */
class EtlRejectSnapshotInteropIT {
    private static final String RUN = "12345678-1234-4234-9234-123456789abc";
    private static final long[] GENERATIONS = {1L, 9007199254740993L, Long.MAX_VALUE};

    @Test void actualJava21SnapshotsDeriveIdenticalJava8IdentityFromFrozenInputsAlone() throws Exception {
        for (int index = 0; index < GENERATIONS.length; index++) {
            ObjectNode bundle = read(index);
            JsonNode snapshot = bundle.get("snapshot"), execution = bundle.get("execution");
            String hash = execution.get("snapshotHash").textValue();
            EtlRejectArtifactContract.Plan plan = derive(bundle);
            assertEquals(canonical(bundle.get("identity")), canonical(plan.identity()));
            ObjectNode identity = plan.identity();
            assertEquals(RUN, identity.get("runId").textValue());
            assertEquals(GENERATIONS[index], identity.get("generation").longValue());
            assertEquals("guard", identity.get("nodeId").textValue());
            assertEquals(index != 0, identity.get("fieldIndex").isNull());
            if (index == 0) assertEquals(0, identity.get("fieldIndex").intValue());
            assertEquals(EtlFileOutputContract.artifactId(RUN, GENERATIONS[index], hash,
                    snapshot.at("/plan/sink/nodeId").textValue()), identity.get("mainArtifactId").textValue());
            assertNotEquals(identity.get("mainArtifactId"), identity.get("artifactId"));
            assertEquals(10, snapshot.at("/plan/source/fields").size());
            assertEquals("\u180e", snapshot.at("/plan/source/fields/9/name").textValue());
            assertEquals(index == 2 ? 0 : 10, snapshot.at("/plan/reject/budget/maxRows").longValue());
            assertEquals(65536, snapshot.at("/plan/reject/budget/maxBytes").longValue());
            assertEquals(4096, snapshot.at("/plan/reject/budget/maxFieldBytes").longValue());
            assertEquals(8192, snapshot.at("/plan/reject/budget/maxEnvelopeBytes").longValue());
            // Rebuild the storage binding from validated snapshot fields, never a producer context.
            assertEquals(EtlRejectArtifactContract.plan(RUN, GENERATIONS[index], hash,
                    identity.get("mainArtifactId").textValue(), snapshot.at("/plan/sink/storageIdentity").textValue(),
                    "guard", 0, index == 0 ? 0 : null, (ArrayNode) snapshot.at("/plan/source/fields"),
                    snapshot.at("/plan/reject/budget")).storageBindingHash(), plan.storageBindingHash());
        }
    }

    @Test void extraContextAndSelfConsistentForgedDescriptorCannotReplaceSnapshotDerivedPlan() throws Exception {
        for (int index = 0; index < GENERATIONS.length; index++) {
            ObjectNode bundle = read(index);
            ObjectNode withContext = bundle.deepCopy();
            withContext.putObject("context").put("nodeId", "attacker").put("mainArtifactId", repeat('e'));
            assertThrows(EtlGraphContract.ContractException.class, () -> validateBundle(withContext, indexOf(bundle)));
            ObjectNode snapshotContext = ((ObjectNode) bundle.get("snapshot")).deepCopy();
            snapshotContext.set("context", withContext.get("context"));
            assertThrows(EtlGraphContract.ContractException.class, () -> EtlRejectSnapshotContract.derive(snapshotContext,
                    RUN, bundle.at("/execution/generation").longValue(), hash(snapshotContext)));

            EtlRejectArtifactContract.Plan trusted = derive(bundle);
            ArrayNode fields = ((ArrayNode) bundle.at("/snapshot/plan/source/fields")).deepCopy();
            ((ObjectNode) fields.get(0)).put("nullable", true);
            ObjectNode budget = ((ObjectNode) bundle.at("/snapshot/plan/reject/budget")).deepCopy();
            budget.put("maxRows", 1);
            EtlRejectArtifactContract.Plan forged = EtlRejectArtifactContract.plan(RUN, GENERATIONS[index],
                    bundle.at("/execution/snapshotHash").textValue(), repeat('e'), repeat('f'), "attacker", 0, null, fields, budget);
            ObjectNode descriptor = forged.identity().put("rowCount", 0).put("sizeBytes", 0).put("sha256", EtlJdbcCompiler.hash(""));
            ObjectNode observation = EtlFileOutputTestSupport.JSON.createObjectNode().put("schemaVersion", 1).put("status", "UNKNOWN");
            observation.set("artifact", descriptor);
            assertEquals(canonical(observation), canonical(EtlRejectArtifactContract.normalize(observation, forged)));
            assertThrows(EtlGraphContract.ContractException.class, () -> EtlRejectArtifactContract.normalize(observation, trusted));
        }
    }

    @Test void oldHashAndRehashedInternalDriftFailButLegalNewBudgetCreatesNewIdentity() throws Exception {
        for (int index = 0; index < GENERATIONS.length; index++) {
            ObjectNode bundle = read(index);
            EtlRejectArtifactContract.Plan original = derive(bundle);
            ObjectNode changed = ((ObjectNode) bundle.get("snapshot")).deepCopy();
            ((ObjectNode) changed.at("/plan/reject/budget")).put("maxRows", 1);
            String originalHash = bundle.at("/execution/snapshotHash").textValue();
            long generation = GENERATIONS[index];
            assertThrows(EtlGraphContract.ContractException.class,
                    () -> EtlRejectSnapshotContract.derive(changed, RUN, generation, originalHash));
            EtlRejectArtifactContract.Plan updated = EtlRejectSnapshotContract.derive(changed, RUN, generation, hash(changed));
            assertNotEquals(original.identity().get("artifactId"), updated.identity().get("artifactId"));
            assertNotEquals(original.storageBindingHash(), updated.storageBindingHash());
            ((ObjectNode) changed.at("/plan/reject")).put("nodeId", "attacker");
            assertThrows(EtlGraphContract.ContractException.class,
                    () -> EtlRejectSnapshotContract.derive(changed, RUN, generation, hash(changed)));
        }
    }

    private static ObjectNode read(int index) throws Exception {
        String directory = System.getenv("ETL_REJECT_SNAPSHOT_WIRE_DIR");
        assertNotNull(directory, "Run the Java 21 snapshot producer before this explicit IT");
        Path file = Paths.get(directory).resolve("reject-snapshot-" + index + ".json");
        ObjectNode bundle = EtlGraphContract.readObject(new ByteArrayInputStream(Files.readAllBytes(file)));
        validateBundle(bundle, index);
        return bundle;
    }

    private static void validateBundle(ObjectNode bundle, int index) {
        EtlGraphContract.fields(bundle, "fixtureVersion", "snapshot", "execution", "identity");
        if (bundle.size() != 4 || EtlGraphContract.integer(bundle, "fixtureVersion", 1, 1) != 1)
            throw EtlGraphContract.invalid("ETL_REJECT_SNAPSHOT_INVALID");
        JsonNode execution = bundle.get("execution");
        EtlGraphContract.fields(execution, "runId", "generation", "snapshotHash");
        assertEquals(3, execution.size());
        assertEquals(RUN, execution.get("runId").textValue());
        assertEquals(GENERATIONS[index], EtlGraphContract.integer(execution, "generation", 1, Long.MAX_VALUE));
        assertEquals(hash(bundle.get("snapshot")), execution.get("snapshotHash").textValue());
        assertTrue(bundle.get("identity").isObject());
    }

    private static int indexOf(ObjectNode bundle) {
        long generation = bundle.at("/execution/generation").longValue();
        for (int index = 0; index < GENERATIONS.length; index++) if (GENERATIONS[index] == generation) return index;
        throw new AssertionError("Unexpected producer generation");
    }

    private static EtlRejectArtifactContract.Plan derive(ObjectNode bundle) {
        return EtlRejectSnapshotContract.derive(bundle.get("snapshot"), bundle.at("/execution/runId").textValue(),
                bundle.at("/execution/generation").longValue(), bundle.at("/execution/snapshotHash").textValue());
    }

    private static String hash(JsonNode input) { return EtlJdbcCompiler.hash(canonical(input)); }
    private static String canonical(JsonNode input) { return EtlGraphContract.canonical(input).toString(); }
    private static String repeat(char value) { return new String(new char[64]).replace('\0', value); }
}

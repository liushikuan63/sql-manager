package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.security.DataSourcePasswordCipher;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.config.TestExecutionGate;
import com.sqlmanager.mapper.DataSourceMapper;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Frozen contract/owner provenance gate, deliberately without a running REJECT executor. */
class EtlRejectSnapshotContractTest extends EtlResultSummaryFixture {
    @Test void dedicatedDefinitionValidationPreservesRejectAndLeavesLegacyChainClosed() {
        ObjectNode graph = definition();
        ObjectNode validated = EtlGraphContract.validate(graph);
        assertEquals("REJECT", validated.at("/nodes/1/config/quality/action").asText());
        assertEquals(0, validated.at("/nodes/1/config/quality/maxFailures").longValue());
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlChainContract.validate(graph));
    }

    @Test void publicationFreezesSeparateBudgetWithoutRewritingTheFailureThreshold() {
        ObjectNode snapshot = snapshot();
        assertEquals(EtlRejectSnapshotContract.CAPABILITY, snapshot.get("capabilityVersion").textValue());
        assertEquals(0, snapshot.at("/definition/nodes/1/config/quality/maxFailures").longValue());
        assertEquals(10000, snapshot.at("/plan/reject/budget/maxRows").longValue());
        assertEquals(0, snapshot.at("/plan/reject/fieldIndex").intValue());
        assertEquals(7, snapshot.get("plan").size());
        assertEquals(11, snapshot.at("/plan/reject").size());
        assertFalse(EtlFileOutputContract.supports(EtlRejectSnapshotContract.CAPABILITY));
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlFileOutputContract.validateSnapshot(snapshot));
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlChainPlanner.validateSnapshot(snapshot));
    }

    @Test void productionCompilerInspectsFileAndFreezesNewCapabilityWithoutOpeningJdbc() {
        ObjectNode expected = snapshot();
        EtlFileStore files = mock(EtlFileStore.class); EtlArtifactStore artifacts = mock(EtlArtifactStore.class);
        DataSourceMapper sources = mock(DataSourceMapper.class); JdbcConnectionFactory connections = mock(JdbcConnectionFactory.class);
        Map<String, Object> asset = new LinkedHashMap<>();
        asset.put("assetId", expected.at("/plan/source/assetId").textValue());
        asset.put("sizeBytes", expected.at("/plan/source/sizeBytes").longValue());
        asset.put("sha256", expected.at("/plan/source/sha256").textValue());
        asset.put("storageIdentity", expected.at("/plan/source/storageIdentity").textValue());
        when(files.inspect(expected.at("/plan/source/assetId").textValue())).thenReturn(asset);
        when(artifacts.storageIdentity()).thenReturn(repeat('d', 64));
        EtlJdbcCompiler compiler = new EtlJdbcCompiler(sources, connections, TestExecutionGate.ready(), files,
                new EtlHttpPolicy(""), artifacts);
        assertEquals(EtlGraphContract.canonical(expected).toString(),
                EtlGraphContract.canonical(compiler.compile(definition())).toString());
        verify(files).inspect(expected.at("/plan/source/assetId").textValue());
        verify(artifacts).storageIdentity(); verifyNoInteractions(sources, connections);
        clearInvocations(files, artifacts);
        ObjectNode invalid = definition(); node(invalid, "/nodes/2/config").put("format", "CSV");
        assertThrows(EtlGraphContract.ContractException.class, () -> compiler.compile(invalid));
        verifyNoInteractions(files, artifacts, sources, connections);
    }

    @Test void dedicatedDefinitionRejectsOtherSourcesSinksTopologiesAndMalformedQuality() {
        for (Consumer<ObjectNode> mutation : Arrays.<Consumer<ObjectNode>>asList(
                g -> node(g, "/nodes/0").put("kind", "HTTP_SOURCE"),
                g -> node(g, "/nodes/2").put("kind", "JDBC_SINK"),
                g -> node(g, "/nodes/2/config").put("format", "CSV"),
                g -> node(g, "/nodes/2/config").put("format", "JSON_ARRAY"),
                g -> ((ArrayNode) g.get("nodes")).add(g.at("/nodes/1").deepCopy()),
                g -> node(g, "/edges/1").put("source", "file"),
                g -> node(g, "/edges/0").put("targetPort", "other"),
                g -> node(g, "/nodes/1/config/quality").put("maxFailures", -1),
                g -> node(g, "/nodes/1/config/quality").put("maxFailures", 1.0),
                g -> node(g, "/nodes/1/config/quality").putNull("maxFailures"),
                g -> node(g, "/nodes/1/config/quality").put("maxFailureRatioBps", 10001),
                g -> node(g, "/nodes/1/config/quality").put("extra", true))) {
            ObjectNode graph = definition(); mutation.accept(graph);
            assertThrows(EtlGraphContract.ContractException.class, () -> EtlRejectSnapshotContract.validateDefinition(graph));
        }
    }

    @Test void snapshotRejectsMissingNullAndExtraKeysAtEveryFrozenBoundary() {
        ObjectNode good = snapshot();
        for (String pointer : Arrays.asList("", "/plan", "/plan/reject", "/plan/reject/budget")) {
            ObjectNode target = node(good, pointer);
            java.util.Iterator<String> names = target.fieldNames();
            while (names.hasNext()) {
                String field = names.next();
                ObjectNode missing = good.deepCopy(); node(missing, pointer).remove(field); reject(missing);
                ObjectNode nil = good.deepCopy(); node(nil, pointer).putNull(field); reject(nil);
            }
            ObjectNode extra = good.deepCopy(); node(extra, pointer).put("extra", true); reject(extra);
        }
    }

    @Test void recomputedOuterHashCannotHideInternalDefinitionPlanOrRejectDrift() {
        for (Consumer<ObjectNode> mutation : Arrays.<Consumer<ObjectNode>>asList(
                s -> node(s, "/plan/steps/0/config/predicate").put("op", "IS_NULL"),
                s -> node(s, "/plan/steps/0/config/quality").put("maxFailures", 1),
                s -> node(s, "/plan/source").put("assetId", UUID.randomUUID().toString()),
                s -> node(s, "/plan/steps/0/inputFields/0").put("nullable", true),
                s -> node(s, "/plan/outputFields/0").put("nullable", true),
                s -> node(s, "/plan/reject/recordFields/0").put("nullable", true),
                s -> node(s, "/plan/reject").put("recordSchemaHash", repeat('f', 64)),
                s -> node(s, "/plan/reject").put("storageIdentity", repeat('e', 64)),
                s -> node(s, "/plan/reject").put("nodeId", "other"),
                s -> node(s, "/plan/reject").put("ruleIndex", 1),
                s -> node(s, "/plan/reject").putNull("fieldIndex"),
                s -> node(s, "/plan/reject").put("fieldIndex", -1),
                s -> node(s, "/plan/reject").put("fieldIndex", 1),
                s -> node(s, "/plan/reject").put("budgetPolicy", "future-policy"),
                s -> ((ArrayNode) s.get("targetKeys")).set(0, json.getNodeFactory().textNode(repeat('e', 64))),
                s -> ((ArrayNode) s.get("connections")).addObject().put("id", 1))) {
            ObjectNode changed = snapshot(); mutation.accept(changed); reject(changed);
        }
        ObjectNode jointlyForged = snapshot();
        node(jointlyForged, "/plan/reject/recordFields/0").put("nullable", true);
        node(jointlyForged, "/plan/reject").put("recordSchemaHash",
                EtlJdbcCompiler.hash(EtlGraphContract.canonical(jointlyForged.at("/plan/reject/recordFields")).toString()));
        reject(jointlyForged);
        ObjectNode changedDeclaration = definition();
        node(changedDeclaration, "/nodes/0/config/fields/0").put("nullable", true);
        ObjectNode jointlyRebuilt = snapshot(changedDeclaration);
        jointlyRebuilt.set("definition", definition());
        reject(jointlyRebuilt);
    }

    @Test void frozenNonDefaultBudgetsIncludingZeroReplayAndNewBudgetsRequireNewSnapshotIdentity() {
        ObjectNode snapshot = snapshot();
        ObjectNode budget = node(snapshot, "/plan/reject/budget");
        budget.put("maxRows", 0).put("maxBytes", 65536).put("maxFieldBytes", 512).put("maxEnvelopeBytes", 4096);
        String hash = EtlFileOutputTestSupport.hash(snapshot);
        EtlRejectArtifactContract.Plan original = EtlRejectSnapshotContract.derive(snapshot, EtlFileOutputTestSupport.RUN, 1L, hash);
        assertEquals(EtlRejectArtifactContract.plan(EtlFileOutputTestSupport.RUN, 1L, hash,
                original.identity().get("mainArtifactId").textValue(), repeat('d', 64), "map", 0, 0,
                (ArrayNode) snapshot.at("/plan/source/fields"), budget).storageBindingHash(), original.storageBindingHash());
        ObjectNode equivalent = snapshot.deepCopy();
        node(equivalent, "/plan/reject/budget").put("maxRows", 0L).put("maxFieldBytes", 512L);
        assertEquals(original.identity(), EtlRejectSnapshotContract.derive(equivalent, EtlFileOutputTestSupport.RUN, 1L, hash).identity());
        budget.put("maxRows", 1);
        assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlRejectSnapshotContract.derive(snapshot, EtlFileOutputTestSupport.RUN, 1L, hash));
        EtlRejectArtifactContract.Plan changed = EtlRejectSnapshotContract.derive(snapshot, EtlFileOutputTestSupport.RUN, 1L,
                EtlFileOutputTestSupport.hash(snapshot));
        assertNotEquals(original.identity().get("artifactId"), changed.identity().get("artifactId"));
    }

    @Test void budgetsNeverCoerceFractionsStringsOrOutOfRangeAndHierarchy() {
        for (Consumer<ObjectNode> mutation : Arrays.<Consumer<ObjectNode>>asList(
                b -> b.put("maxRows", -1), b -> b.put("maxRows", 100001), b -> b.put("maxRows", 1.0),
                b -> b.put("maxRows", "0"), b -> b.put("maxBytes", 0), b -> b.put("maxBytes", 67108865),
                b -> b.put("maxFieldBytes", 0), b -> b.put("maxFieldBytes", 1048577),
                b -> b.put("maxEnvelopeBytes", 0), b -> b.put("maxEnvelopeBytes", 8388609),
                b -> b.put("maxFieldBytes", 1048576).put("maxEnvelopeBytes", 512),
                b -> b.put("maxBytes", 512).put("maxEnvelopeBytes", 4096))) {
            ObjectNode changed = snapshot(); mutation.accept(node(changed, "/plan/reject/budget")); reject(changed);
        }
    }

    @Test void directZeroIndexAndCompositeNullAreDistinctAndCompleteSchemaIsBound() {
        for (boolean compound : new boolean[]{false, true}) {
            ObjectNode graph = definition();
            if (compound) node(graph, "/nodes/1/config").putObject("predicate").put("op", "NOT")
                    .putObject("arg").put("op", "IS_NULL").put("field", "id");
            ArrayNode fields = fullFields(); node(graph, "/nodes/0/config").set("fields", fields);
            ObjectNode snapshot = snapshot(graph);
            JsonNode index = snapshot.at("/plan/reject/fieldIndex");
            assertEquals(compound, index.isNull()); if (!compound) assertEquals(0, index.intValue());
            for (int field = 0; field < fields.size(); field++) {
                ObjectNode changed = snapshot.deepCopy();
                ObjectNode declaration = node(changed, "/plan/reject/recordFields/" + field);
                declaration.put("nullable", !declaration.get("nullable").booleanValue()); reject(changed);
            }
            ObjectNode wrong = snapshot.deepCopy();
            if (compound) node(wrong, "/plan/reject").put("fieldIndex", 0);
            else node(wrong, "/plan/reject").putNull("fieldIndex");
            reject(wrong);
        }
    }

    @Test void derivedIdentityChangesWithExecutionAndCannotBeMutatedThroughInputOrGetters() {
        ObjectNode snapshot = snapshot(); String hash = EtlFileOutputTestSupport.hash(snapshot);
        EtlRejectArtifactContract.Plan plan = EtlRejectSnapshotContract.derive(snapshot, EtlFileOutputTestSupport.RUN, 1, hash);
        ObjectNode identity = plan.identity();
        assertEquals(EtlFileOutputContract.artifactId(EtlFileOutputTestSupport.RUN, 1, hash, "sink"), identity.get("mainArtifactId").textValue());
        assertNotEquals(identity.get("mainArtifactId"), identity.get("artifactId"));
        for (long generation : new long[]{2, 9007199254740993L, Long.MAX_VALUE}) {
            assertNotEquals(identity.get("artifactId"), EtlRejectSnapshotContract.derive(snapshot, EtlFileOutputTestSupport.RUN, generation, hash).identity().get("artifactId"));
        }
        assertNotEquals(identity.get("artifactId"), EtlRejectSnapshotContract.derive(snapshot, UUID.randomUUID().toString(), 1, hash).identity().get("artifactId"));
        plan.identity().put("nodeId", "forged"); node(snapshot, "/plan/reject").put("nodeId", "forged");
        assertEquals(identity, plan.identity());
    }

    @Test void owningPersistedVersionDerivesExactNonDefaultPlanAcrossStoreReopen() {
        ObjectNode snapshot = snapshot(); node(snapshot, "/plan/reject/budget").put("maxRows", 0).put("maxFieldBytes", 512);
        String run = publishedRun(snapshot);
        Object before = controls();
        EtlRejectArtifactContract.Plan plan = newStore().rejectPlan(run, 1L, hash(run));
        assertEquals(EtlRejectSnapshotContract.derive(snapshot, run, 1L, hash(run)).identity(), plan.identity());
        assertEquals(EtlRejectSnapshotContract.derive(snapshot, run, 1L, hash(run)).storageBindingHash(), plan.storageBindingHash());
        assertEquals(before, controls()); assertEquals(0, summaryCount());
    }

    @Test void owningPlanRejectsRunFenceVersionIdentityAndOriginalByteCorruption() {
        String run = publishedRun(snapshot()); String hash = hash(run);
        assertCode("ETL_STATE_CONFLICT", 409, () -> store.rejectPlan(run, 2L, hash));
        assertCode("ETL_STATE_CONFLICT", 409, () -> store.rejectPlan(run, 1L, repeat('e', 64)));
        for (String assignment : Arrays.asList("version_no=2", "protocol_version=1")) {
            jdbc.update("UPDATE t_etl_run SET " + assignment + " WHERE id=?", run);
            assertCode("ETL_SNAPSHOT_CORRUPT", 503, () -> store.rejectPlan(run, 1L, hash));
            jdbc.update("UPDATE t_etl_run SET version_no=1,protocol_version=2 WHERE id=?", run);
        }
        String version = (String) store.getRun(run).get("versionId");
        String original = jdbc.queryForObject("SELECT snapshot_json FROM t_etl_flow_version WHERE id=?", String.class, version);
        jdbc.update("UPDATE t_etl_flow_version SET snapshot_json=? WHERE id=?", original + " ", version);
        assertCode("ETL_SNAPSHOT_CORRUPT", 503, () -> store.rejectPlan(run, 1L, hash));
        jdbc.update("UPDATE t_etl_flow_version SET snapshot_json=? WHERE id=?", original, version);
        ObjectNode invalid = snapshot(); node(invalid, "/plan/reject").put("nodeId", "forged");
        String forgedBytes = EtlGraphContract.canonical(invalid).toString(); String forgedHash = EtlJdbcCompiler.hash(forgedBytes);
        jdbc.update("UPDATE t_etl_flow_version SET snapshot_json=?,snapshot_hash=? WHERE id=?", forgedBytes, forgedHash, version);
        jdbc.update("UPDATE t_etl_run SET snapshot_hash=? WHERE id=?", forgedHash, run);
        assertCode("ETL_SNAPSHOT_CORRUPT", 503, () -> store.rejectPlan(run, 1L, forgedHash));
    }

    @Test void owningVersionCannotBeBorrowedFromAnotherFlowEvenWithTheSameSnapshotHash() {
        String run = publishedRun(snapshot());
        Map<String, Object> other = publish(snapshot());
        String version = (String) other.get("id");
        jdbc.update("UPDATE t_etl_run SET version_id=? WHERE id=?", version, run);
        assertCode("ETL_NOT_FOUND", 404, () -> store.rejectPlan(run, 1L, hash(run)));
    }

    @Test void sessionRefusesInternalQueuedRunBeforeAnyProtocolOrArtifactWork() {
        ObjectNode snapshot = snapshot(); String run = publishedRun(snapshot()); Object before = controls();
        EtlArtifactStore artifacts = mock(EtlArtifactStore.class); EtlAdmissionGuard admission = mock(EtlAdmissionGuard.class);
        assertCode("ETL_REJECT_RUNTIME_UNAVAILABLE", 422, () -> new EtlRunSession(store, admission, TestExecutionGate.ready(),
                run, 1L, hash(run), repeat('b', 64), snapshot, artifacts));
        verifyNoInteractions(admission, artifacts); assertEquals(before, controls());
    }

    @Test void sessionResolvesOwningVersionBeforeRefusingAnOtherwiseValidRequestSnapshot() {
        ObjectNode snapshot = snapshot(); String run = publishedRun(snapshot()); String hash = hash(run);
        jdbc.update("UPDATE t_etl_run SET version_no=2 WHERE id=?", run);
        Object before = controls();
        EtlArtifactStore artifacts = mock(EtlArtifactStore.class); EtlAdmissionGuard admission = mock(EtlAdmissionGuard.class);
        assertCode("ETL_SNAPSHOT_CORRUPT", 503, () -> new EtlRunSession(store, admission, TestExecutionGate.ready(),
                run, 1L, hash, repeat('b', 64), snapshot, artifacts));
        verifyNoInteractions(admission, artifacts); assertEquals(before, controls());
    }

    @Test void serviceRefusesNewRunBeforeWorkerInstallationArtifactReadinessAndRunInsertion() {
        ObjectNode snapshot = snapshot(); Map<String, Object> published = publish(snapshot);
        EtlAdmissionGuard admission = mock(EtlAdmissionGuard.class);
        when(admission.admitRun(any())).thenAnswer(call -> ((Supplier<?>) call.getArgument(0)).get());
        EtlFileStore files = mock(EtlFileStore.class); EtlArtifactStore artifacts = mock(EtlArtifactStore.class);
        DataSourceMapper sources = mock(DataSourceMapper.class); DataSourcePasswordCipher cipher = mock(DataSourcePasswordCipher.class);
        EtlRunService service = new EtlRunService(store, files, artifacts, new EtlHttpPolicy(""), admission,
                sources, cipher, TestExecutionGate.ready(), json, "missing-worker-java", "missing-worker-jar");
        try {
            service.recoverUnfinishedRuns(); Object before = controls();
            assertCode("ETL_REJECT_RUNTIME_UNAVAILABLE", 422, () -> service.createRun(7L,
                    (String) published.get("flowId"), (String) published.get("id"), "reject"));
            assertEquals(before, controls()); verifyNoInteractions(files, artifacts, sources, cipher);
        } finally { service.close(); }
    }

    private Map<String, Object> publish(ObjectNode snapshot) {
        String flow = (String) store.create(7L, UUID.randomUUID().toString(), "Frozen reject", "", snapshot.get("definition")).get("id");
        return store.publish(7L, flow, 1L, "publish", graph -> snapshot.deepCopy());
    }
    private String publishedRun(ObjectNode snapshot) {
        Map<String, Object> published = publish(snapshot);
        return (String) store.createRun(7L, (String) published.get("flowId"), (String) published.get("id"), "run", () -> { }).get("id");
    }
    private static void reject(ObjectNode snapshot) {
        EtlGraphContract.ContractException failure = assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlRejectSnapshotContract.derive(snapshot, EtlFileOutputTestSupport.RUN, 1L, EtlFileOutputTestSupport.hash(snapshot)));
        assertEquals("ETL_REJECT_SNAPSHOT_INVALID", failure.getMessage()); assertNull(failure.getCause());
    }
    static ObjectNode node(ObjectNode value, String pointer) { return (ObjectNode) value.at(pointer); }
    static ObjectNode snapshot() { return snapshot(definition()); }
    static ObjectNode snapshot(ObjectNode definition) {
        ObjectNode source = node(EtlFileOutputTestSupport.ndjsonSnapshot(), "/plan/source").deepCopy();
        source.set("fields", definition.at("/nodes/0/config/fields").deepCopy());
        return EtlRejectSnapshotContract.compile(definition, source, repeat('d', 64));
    }
    static ArrayNode fullFields() {
        ArrayNode fields = EtlFileOutputTestSupport.JSON.createArrayNode();
        fields.addObject().put("name", "id").put("type", "INT64").put("nullable", false);
        fields.addObject().put("name", "amount").put("type", "DECIMAL").put("nullable", true).put("precision", 30).put("scale", 8);
        fields.addObject().put("name", "text").put("type", "STRING").put("nullable", true).put("maxLength", 128);
        fields.addObject().put("name", "binary").put("type", "BINARY").put("nullable", false).put("maxLength", 32);
        for (String type : Arrays.asList("TIME", "LOCAL_DATETIME", "INSTANT"))
            fields.addObject().put("name", "f_" + type).put("type", type).put("nullable", true).put("fractionalSecondPrecision", 9);
        fields.addObject().put("name", "flag").put("type", "BOOLEAN").put("nullable", true);
        fields.addObject().put("name", "day").put("type", "DATE").put("nullable", true);
        fields.addObject().put("name", "\u180e").put("type", "INT64").put("nullable", false);
        return fields;
    }

    static ObjectNode definition() {
        ObjectNode graph = ((ObjectNode) EtlFileOutputTestSupport.ndjsonSnapshot().get("definition")).deepCopy();
        ObjectNode guard = (ObjectNode) graph.at("/nodes/1");
        guard.put("kind", "ASSERT");
        ObjectNode config = guard.putObject("config");
        config.putObject("predicate").put("op", "IS_NOT_NULL").put("field", "id");
        config.putObject("quality").put("action", "REJECT").put("maxFailures", 0);
        return graph;
    }
}

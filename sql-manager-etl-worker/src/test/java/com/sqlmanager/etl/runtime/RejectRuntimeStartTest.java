package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;

import static com.sqlmanager.etl.runtime.RuntimeTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/** START parsing is pure bootstrap validation; actual Service/child execution has a separate gate. */
class RejectRuntimeStartTest {
    @Test void selectedPlainAndSealedExposeOnlyDedicatedImmutableExecutionSlots() throws Exception {
        ObjectNode frame = selected(); var keys = WorkerStart.newHandshakeKeyPair();
        WorkerStart plain = WorkerStart.parse(frame, true, true);
        ObjectNode sealed = sealForWorker(frame, WorkerStart.hello(keys.getPublic(), true, true));
        WorkerStart secure = WorkerStart.parseSealed(sealed, keys.getPrivate(), true, true);
        for (WorkerStart parsed : List.of(plain, secure)) {
            assertEquals(RUN, parsed.runId); assertEquals(7L, parsed.generation);
            assertEquals(frame.get("snapshotHash").textValue(), parsed.snapshotHash);
            assertEquals(NONCE, parsed.nonce); assertEquals(1, parsed.diagnosticsVersion);
            assertEquals(1, parsed.rejectArtifactVersion); assertNotNull(parsed.rejectExecutionPlan);
            assertEquals(frame.at("/rejectOutput/artifactId").textValue(), parsed.rejectArtifactPlan.artifactId());
            assertEquals(frame.at("/output/artifactId").textValue(), parsed.rejectArtifactPlan.identity().get("mainArtifactId").textValue());
            assertEquals(frame.at("/file/root").textValue(), parsed.rejectFileRoot);
            assertEquals(frame.at("/output/root").textValue(), parsed.rejectOutputRoot);
            assertEquals(3, parsed.metrics.snapshots().size()); assertTrue(parsed.connections.isEmpty());
            assertThrows(UnsupportedOperationException.class, () -> parsed.connections.clear());
            assertNull(parsed.plan); assertNull(parsed.filePlan); assertNull(parsed.fileRoot);
            assertNull(parsed.httpPlan); assertNull(parsed.httpPolicy); assertNull(parsed.jdbcChainPlan);
            assertNull(parsed.fileDagPlan); assertNull(parsed.fileDagRoots);
            assertNull(parsed.fileOutputPlan); assertNull(parsed.fileOutputRoot); assertNull(parsed.fileOutputArtifactId);
            assertNull(parsed.jdbcFileOutputPlan); assertNull(parsed.jdbcFileOutputRoot); assertNull(parsed.jdbcFileOutputArtifactId);
        }
        ObjectNode identity = plain.rejectArtifactPlan.identity(); String originalHash = plain.snapshotHash;
        ((ObjectNode) frame.at("/snapshot/plan/reject/budget")).put("maxRows", 0);
        frame.removeAll(); plain.rejectArtifactPlan.identity().put("artifactId", "changed");
        assertEquals(identity, plain.rejectArtifactPlan.identity());
        assertEquals(identity, plain.rejectExecutionPlan.derive(RUN, 7L, originalHash).identity());
        assertEquals(10L, plain.rejectArtifactPlan.budget().maxRows());
    }

    @Test void selectedRequiresBothOffersBothVersionsExactShapeAndZeroConnections() throws Exception {
        ObjectNode good = selected(); var keys = WorkerStart.newHandshakeKeyPair();
        assertThrows(IOException.class, () -> WorkerStart.parse(good));
        assertThrows(IOException.class, () -> WorkerStart.parse(good, true));
        assertThrows(IOException.class, () -> WorkerStart.parse(good, false, true));
        ObjectNode sealed = sealForWorker(good, WorkerStart.hello(keys.getPublic(), true, true));
        assertThrows(IOException.class, () -> WorkerStart.parseSealed(sealed, keys.getPrivate(), false, true));
        assertThrows(IOException.class, () -> WorkerStart.parseSealed(sealed, keys.getPrivate(), true, false));
        for (String field : List.of("diagnosticsVersion", "rejectArtifactVersion", "snapshot", "file", "output", "rejectOutput")) {
            ObjectNode missing = good.deepCopy(); missing.remove(field);
            assertThrows(IOException.class, () -> WorkerStart.parse(missing, true, true), field);
        }
        for (String field : List.of("diagnosticsVersion", "rejectArtifactVersion")) for (String bad : List.of("null", "0", "2", "\"1\"", "1.0")) {
            ObjectNode invalid = good.deepCopy(); invalid.set(field, WorkerJson.JSON.readTree(bad));
            assertThrows(IOException.class, () -> WorkerStart.parse(invalid, true, true));
        }
        ObjectNode connected = good.deepCopy(); connected.withArray("connections").addObject().put("id", 1);
        assertThrows(IOException.class, () -> WorkerStart.parse(connected, true, true));
        ObjectNode encryptedConnection = sealForWorker(connected, WorkerStart.hello(keys.getPublic(), true, true));
        assertThrows(IOException.class, () -> WorkerStart.parseSealed(encryptedConnection, keys.getPrivate(), true, true));
        ObjectNode extra = good.deepCopy().put("extra", true);
        assertThrows(IOException.class, () -> WorkerStart.parse(extra, true, true));
        for (String field : List.of("file", "output", "rejectOutput")) {
            ObjectNode invalid = good.deepCopy(); ((ObjectNode) invalid.get(field)).put("extra", true);
            assertThrows(IOException.class, () -> WorkerStart.parse(invalid, true, true));
        }
    }

    @Test void allClearBootstrapBindingsRejectBeforeDecryptAndCannotCrossRootsOrRoles() throws Exception {
        ObjectNode good = selected(); var keys = WorkerStart.newHandshakeKeyPair();
        for (Consumer<ObjectNode> change : List.<Consumer<ObjectNode>>of(
                n -> n.put("runId", "not-a-uuid"), n -> n.put("generation", 0),
                n -> n.put("snapshotHash", "e".repeat(64)), n -> n.put("nonce", "bad"),
                n -> object(n, "/file").put("root", Path.of(n.at("/file/root").textValue(), "other").toString()),
                n -> object(n, "/file").put("storageIdentity", "e".repeat(64)),
                n -> object(n, "/output").put("root", Path.of(n.at("/output/root").textValue(), "other").toString()),
                n -> object(n, "/output").put("artifactId", n.at("/rejectOutput/artifactId").textValue()),
                n -> object(n, "/rejectOutput").put("root", Path.of(n.at("/output/root").textValue(), "other").toString()),
                n -> object(n, "/rejectOutput").put("artifactId", n.at("/output/artifactId").textValue()),
                n -> object(n, "/rejectOutput").put("storageIdentity", "e".repeat(64)),
                n -> object(n, "/rejectOutput").put("root", "\0"),
                n -> object(n, "/file").put("root", n.at("/file/root").textValue() + java.io.File.separator),
                n -> object(n, "/output").put("root", n.at("/output/root").textValue() + java.io.File.separator))) {
            ObjectNode invalid = good.deepCopy(); change.accept(invalid);
            assertThrows(IOException.class, () -> WorkerStart.parse(invalid, true, true));
            ObjectNode encrypted = sealForWorker(good, WorkerStart.hello(keys.getPublic(), true, true)); change.accept(encrypted);
            // A null key cannot decrypt; malformed bootstrap data must fail before it is consulted.
            assertThrows(IOException.class, () -> WorkerStart.parseSealed(encrypted, null, true, true));
        }
    }

    @Test void selectedAadCannotBeDowngradedAndObjectKeyOrderDoesNotChangeTheBinding() throws Exception {
        ObjectNode frame = selected(); var key = WorkerStart.newHandshakeKeyPair();
        ObjectNode hello = WorkerStart.hello(key.getPublic(), true, true);
        ObjectNode sealed = sealForWorker(frame, hello);
        WorkerStart parsed = WorkerStart.parseSealed((ObjectNode) WorkerJson.canonical(sealed), key.getPrivate(), true, true);
        assertEquals(frame.at("/rejectOutput/artifactId").textValue(), parsed.rejectArtifactPlan.artifactId());
        ObjectNode beforeSelection = frame.deepCopy(); beforeSelection.remove("rejectArtifactVersion");
        ObjectNode downgrade = sealForWorker(beforeSelection, hello).put("rejectArtifactVersion", 1);
        assertEquals("WORKER_PROTOCOL_ERROR", assertThrows(IOException.class,
                () -> WorkerStart.parseSealed(downgrade, key.getPrivate(), true, true)).getMessage());
        ObjectNode changed = sealed.deepCopy(); object(changed, "/rejectOutput").put("artifactId", "e".repeat(64));
        assertThrows(IOException.class, () -> WorkerStart.parseSealed(changed, key.getPrivate(), true, true));
        ObjectNode legacy = start();
        WorkerStart old = WorkerStart.parseSealed(sealForWorker(legacy, WorkerStart.hello(key.getPublic())), key.getPrivate());
        assertEquals(2, old.connections.size()); assertEquals(0, old.rejectArtifactVersion);
        assertNull(old.rejectExecutionPlan); assertNull(old.rejectArtifactPlan); assertNull(old.rejectFileRoot); assertNull(old.rejectOutputRoot);
    }

    @Test void exactLongGenerationDerivesBothArtifactIdsWithoutDoubleCoercion() throws Exception {
        for (long generation : List.of(1L, 9007199254740993L, Long.MAX_VALUE)) {
            ObjectNode frame = selected(); frame.put("generation", generation); rebindDestinations(frame);
            WorkerStart parsed = WorkerStart.parse(WorkerJson.parse(WorkerJson.JSON.writeValueAsBytes(frame)), true, true);
            assertEquals(generation, parsed.generation);
            assertEquals(generation, parsed.rejectArtifactPlan.identity().get("generation").longValue());
            assertEquals(frame.at("/output/artifactId").textValue(), parsed.rejectArtifactPlan.identity().get("mainArtifactId").textValue());
        }
    }

    @Test void roleRawBudgetRemainsIndependentFromTheSelectedResultBudget() throws Exception {
        String compact = "{\"artifact\":{\"text\":\"中😀\"}}";
        int start = compact.indexOf("{", 1), end = compact.length() - 2;
        int payload = raw(compact.substring(start, end + 1)).length;
        String exact = compact.substring(0, end) + " ".repeat(4096 - payload) + compact.substring(end);
        RejectRoleFrameBudget.validate(raw(exact));
        assertThrows(IOException.class, () -> RejectRoleFrameBudget.validate(raw(exact.substring(0, exact.length() - 2) + " " + exact.substring(exact.length() - 2))));
        int envelope = raw(compact).length - payload;
        RejectRoleFrameBudget.validate(raw(" ".repeat(1024 - envelope) + compact));
        assertThrows(IOException.class, () -> RejectRoleFrameBudget.validate(raw(" ".repeat(1025 - envelope) + compact)));
        RejectRoleFrameBudget.validate(raw(" ".repeat(1023 - envelope) + compact + "\r"));
        assertThrows(IOException.class, () -> RejectRoleFrameBudget.validate(raw(" ".repeat(1024 - envelope) + compact + "\r")));
        RejectRoleFrameBudget.validate(raw(exact.replace("\"artifact\"", "\"\\u0061rtifact\"")));
        assertThrows(IOException.class, () -> RejectRoleFrameBudget.validate(raw("{\"artifact\":{},\"\\u0061rtifact\":{}}")));
        assertThrows(IOException.class, () -> RejectRoleFrameBudget.validate(raw("{\"nested\":{\"artifact\":{}}}")));
        assertThrows(IOException.class, () -> RejectRoleFrameBudget.validate(raw("{\"artifact\":null}")));
        assertThrows(IOException.class, () -> RejectRoleFrameBudget.validate(raw(compact + " {}")));
        assertThrows(IOException.class, () -> ResultFrameBudget.validate(raw(compact)));
        ResultFrameBudget.validate(raw("{\"diagnostics\":{},\"rejectArtifact\":{}}"));
    }

    static ObjectNode selected() throws IOException {
        ObjectNode frame = RejectProtocolTest.selected(); rebindDestinations(frame); return frame;
    }
    private static void rebindDestinations(ObjectNode frame) throws IOException {
        HttpFileOutputTestSupport.rebind(frame);
        RejectArtifactPlan plan = RejectFileOutputSnapshotPlan.parse(frame.get("snapshot")).derive(
                frame.path("runId").textValue(), frame.path("generation").longValue(), frame.path("snapshotHash").textValue());
        frame.putObject("rejectOutput").put("root", frame.at("/output/root").textValue())
                .put("storageIdentity", plan.storageIdentity()).put("artifactId", plan.artifactId());
    }
    private static ObjectNode object(JsonNode node, String pointer) { return (ObjectNode) node.at(pointer); }
    private static byte[] raw(String value) { return value.getBytes(java.nio.charset.StandardCharsets.UTF_8); }
}

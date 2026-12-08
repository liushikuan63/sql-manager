package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/** Strict frozen prerequisite; successful parsing never authorizes any execution. */
class RejectSnapshotPlanTest {
    @TempDir Path temporary;

    @Test void derivesDestinationFromFrozenSourceAndIndependentPrimaryIdentity() throws Exception {
        ObjectNode frame = frame(false); ObjectNode snapshot = (ObjectNode) frame.get("snapshot");
        RejectArtifactPlan plan = derive(frame);
        assertEquals(0, plan.fieldIndex()); assertEquals("guard", plan.nodeId());
        assertEquals(frame.at("/output/artifactId").textValue(), plan.identity().get("mainArtifactId").textValue());
        assertNotEquals(plan.artifactId(), plan.identity().get("mainArtifactId").textValue());
        assertEquals(10, plan.budget().maxRows()); assertEquals(65536, plan.budget().maxBytes());
        assertFalse(FileOutputSnapshotPlan.supports(RejectFileOutputSnapshotPlan.CAPABILITY));
        assertThrows(IOException.class, () -> FileOutputSnapshotPlan.parse(snapshot));
    }

    @Test void compoundRuleUsesExplicitNullAndCannotMasqueradeAsTheFirstField() throws Exception {
        for (boolean compound : List.of(false, true)) {
            ObjectNode good = frame(compound);
            assertEquals(compound ? null : 0, derive(good).fieldIndex());
            ObjectNode bad = good.deepCopy();
            if (compound) node(bad, "/snapshot/plan/reject").put("fieldIndex", 0);
            else node(bad, "/snapshot/plan/reject").putNull("fieldIndex");
            reject(bad);
        }
    }

    @Test void strictKeysRejectMissingNullAndAdditionalFields() throws Exception {
        ObjectNode good = frame(false);
        for (String pointer : List.of("/snapshot", "/snapshot/plan", "/snapshot/plan/reject", "/snapshot/plan/reject/budget")) {
            var names = node(good, pointer).fieldNames();
            while (names.hasNext()) {
                String key = names.next();
                ObjectNode missing = good.deepCopy(); node(missing, pointer).remove(key); reject(missing);
                ObjectNode nil = good.deepCopy(); node(nil, pointer).putNull(key); reject(nil);
            }
            ObjectNode extra = good.deepCopy(); node(extra, pointer).put("extra", true); reject(extra);
        }
    }

    @Test void rehashedDefinitionStepsSchemaStorageAndTargetDriftRemainInvalid() throws Exception {
        for (Consumer<ObjectNode> change : List.<Consumer<ObjectNode>>of(
                f -> node(f, "/snapshot/definition/edges/1").put("source", "read"),
                f -> node(f, "/snapshot/definition/nodes/0").put("kind", "HTTP_SOURCE"),
                f -> node(f, "/snapshot/definition/nodes/2/config").put("format", "CSV"),
                f -> ((ArrayNode) f.at("/snapshot/definition/nodes")).add(f.at("/snapshot/definition/nodes/1").deepCopy()),
                f -> node(f, "/snapshot/plan/steps/0/config/predicate").put("op", "IS_NULL"),
                f -> node(f, "/snapshot/plan/steps/0/config/quality").put("maxFailures", 1),
                f -> node(f, "/snapshot/plan/steps/0/inputFields/0").put("nullable", true),
                f -> node(f, "/snapshot/plan/outputFields/0").put("nullable", true),
                f -> node(f, "/snapshot/plan/reject/recordFields/0").put("nullable", true),
                f -> node(f, "/snapshot/plan/reject").put("recordSchemaHash", "e".repeat(64)),
                f -> node(f, "/snapshot/plan/reject").put("storageIdentity", "e".repeat(64)),
                f -> node(f, "/snapshot/plan/reject").put("nodeId", "other"),
                f -> node(f, "/snapshot/plan/reject").put("ruleIndex", 1),
                f -> node(f, "/snapshot/plan/reject").put("fieldIndex", -1),
                f -> node(f, "/snapshot/plan/reject").put("fieldIndex", 99),
                f -> node(f, "/snapshot/plan/reject").put("budgetPolicy", "future"),
                f -> ((ArrayNode) f.at("/snapshot/targetKeys")).set(0, WorkerJson.JSON.getNodeFactory().textNode("e".repeat(64))))) {
            ObjectNode frame = frame(false); change.accept(frame); reject(frame);
        }
        ObjectNode forged = frame(false);
        node(forged, "/snapshot/plan/reject/recordFields/0").put("nullable", true);
        node(forged, "/snapshot/plan/reject").put("recordSchemaHash", WorkerJson.snapshotHash(forged.at("/snapshot/plan/reject/recordFields")));
        reject(forged);
    }

    @Test void fourBudgetTypesLimitsAndHierarchyAreStrictEvenAfterJsonByteRoundTrip() throws Exception {
        for (String key : List.of("maxRows", "maxBytes", "maxFieldBytes", "maxEnvelopeBytes")) {
            ObjectNode floating = frame(false); ObjectNode budget = node(floating, "/snapshot/plan/reject/budget");
            budget.put(key, budget.get(key).doubleValue()); reject(floating);
            ObjectNode text = frame(false); node(text, "/snapshot/plan/reject/budget").put(key, "1"); reject(text);
        }
        for (Consumer<ObjectNode> change : List.<Consumer<ObjectNode>>of(
                b -> b.put("maxRows", -1), b -> b.put("maxRows", 100001),
                b -> b.put("maxBytes", 0), b -> b.put("maxBytes", 67108865),
                b -> b.put("maxFieldBytes", 0), b -> b.put("maxFieldBytes", 1048577),
                b -> b.put("maxEnvelopeBytes", 0), b -> b.put("maxEnvelopeBytes", 8388609),
                b -> b.put("maxFieldBytes", 16384).put("maxEnvelopeBytes", 8192),
                b -> b.put("maxBytes", 4096).put("maxEnvelopeBytes", 8192))) {
            ObjectNode frame = frame(false); change.accept(node(frame, "/snapshot/plan/reject/budget")); reject(frame);
        }
    }

    @Test void zeroAndNonDefaultFrozenBudgetsReplayWithoutCurrentDefaults() throws Exception {
        ObjectNode frame = frame(false); node(frame, "/snapshot/plan/reject/budget").put("maxRows", 0).put("maxFieldBytes", 512);
        rebind(frame); RejectArtifactPlan original = derive(frame);
        assertEquals(0, original.budget().maxRows()); assertEquals(512, original.budget().maxFieldBytes());
        ObjectNode equivalent = frame.deepCopy(); node(equivalent, "/snapshot/plan/reject/budget").put("maxRows", 0L);
        assertEquals(original.identity(), derive(equivalent).identity());
        node(frame, "/snapshot/plan/reject/budget").put("maxRows", 1);
        assertThrows(IOException.class, () -> derive(frame));
        rebind(frame); assertNotEquals(original.artifactId(), derive(frame).artifactId());
    }

    @Test void everyFieldConstraintAndOrderContributesToSchemaBinding() throws Exception {
        ObjectNode frame = frame(false); useFields(frame, fullFields()); rebind(frame);
        ObjectNode identity = derive(frame).identity();
        for (int index = 0; index < fullFields().size(); index++) {
            ObjectNode bad = frame.deepCopy(); ObjectNode declaration = node(bad, "/snapshot/plan/reject/recordFields/" + index);
            declaration.put("nullable", !declaration.get("nullable").booleanValue()); reject(bad);
        }
        for (Consumer<ObjectNode> change : List.<Consumer<ObjectNode>>of(
                f -> node(f, "/snapshot/plan/reject/recordFields/1").put("precision", 31),
                f -> node(f, "/snapshot/plan/reject/recordFields/1").put("scale", 7),
                f -> node(f, "/snapshot/plan/reject/recordFields/2").put("maxLength", 127),
                f -> node(f, "/snapshot/plan/reject/recordFields/3").put("maxLength", 31),
                f -> node(f, "/snapshot/plan/reject/recordFields/4").put("fractionalSecondPrecision", 8),
                f -> node(f, "/snapshot/plan/reject/recordFields/5").put("fractionalSecondPrecision", 8),
                f -> node(f, "/snapshot/plan/reject/recordFields/6").put("fractionalSecondPrecision", 8))) {
            ObjectNode bad = frame.deepCopy(); change.accept(bad);
            node(bad, "/snapshot/plan/reject").put("recordSchemaHash", WorkerJson.snapshotHash(bad.at("/snapshot/plan/reject/recordFields")));
            reject(bad);
        }
        ArrayNode reordered = fullFields(); JsonNode first = reordered.remove(0); reordered.add(first);
        ObjectNode changed = frame(false); useFields(changed, reordered);
        // id is now the last field, so its explicit leaf field index changes with the schema.
        node(changed, "/snapshot/plan/reject").put("fieldIndex", reordered.size() - 1); rebind(changed);
        assertNotEquals(identity.get("recordSchemaHash"), derive(changed).identity().get("recordSchemaHash"));
    }

    @Test void callerMutationAndIdentityGettersCannotChangeFrozenPlan() throws Exception {
        ObjectNode frame = frame(false); JsonNode snapshot = frame.get("snapshot"); String hash = frame.get("snapshotHash").textValue();
        RejectFileOutputSnapshotPlan parsed = RejectFileOutputSnapshotPlan.parse(snapshot);
        ObjectNode identity = parsed.derive(RuntimeTestSupport.RUN, 7L, hash).identity();
        node(frame, "/snapshot/plan/reject/budget").put("maxRows", 0);
        node(frame, "/snapshot/plan/reject/recordFields/0").put("nullable", true);
        parsed.derive(RuntimeTestSupport.RUN, 7L, hash).identity().put("role", "PRIMARY");
        assertEquals(identity, parsed.derive(RuntimeTestSupport.RUN, 7L, hash).identity());
        assertThrows(IOException.class, () -> parsed.derive(RuntimeTestSupport.RUN, 7L, WorkerJson.snapshotHash(snapshot)));
        for (long generation : List.of(1L, 9007199254740993L, Long.MAX_VALUE))
            assertNotEquals(identity.get("artifactId"), parsed.derive(RuntimeTestSupport.RUN, generation, hash).identity().get("artifactId"));
        assertNotEquals(identity.get("artifactId"), parsed.derive(UUID.randomUUID().toString(), 7, hash).identity().get("artifactId"));
    }

    @Test void plainAndSealedStartRefuseBeforeDecryptForEmptyAndAllValidSources() throws Exception {
        for (String content : List.of("[]", "[{\"id\":1,\"amount\":1.2300}]")) {
            ObjectNode frame = frame(false, temporary.resolve("input").toString(), temporary.resolve("output").toString(), content);
            unavailable(() -> WorkerStart.parse(frame));
            var key = WorkerStart.newHandshakeKeyPair();
            ObjectNode sealed = RuntimeTestSupport.sealForWorker(frame, WorkerStart.hello(key.getPublic()));
            unavailable(() -> WorkerStart.parseSealed(sealed, key.getPrivate()));
            unavailable(() -> WorkerStart.parseSealed(sealed, null));
            assertFalse(Files.exists(temporary.resolve("input"))); assertFalse(Files.exists(temporary.resolve("output")));
        }
    }

    @Test void productionPipeEmitsOnlyHelloAndNeverMayWriteOrOpensConnections() throws Exception {
        for (String content : List.of("[]", "[{\"id\":1,\"amount\":1.2300}]")) {
            ObjectNode frame = frame(false, temporary.resolve("input").toString(), temporary.resolve("output").toString(), content);
            ByteArrayOutputStream output = new ByteArrayOutputStream(), errors = new ByteArrayOutputStream();
            AtomicInteger opened = new AtomicInteger();
            int exit = EtlWorkerMain.run(new RuntimeTestSupport.ParentPipe(frame, output, request -> {
                fail("Unexpected request: " + request.path("type")); return null;
            }), output, new PrintStream(errors, true, StandardCharsets.UTF_8),
                    credentials -> { opened.incrementAndGet(); throw new AssertionError("connection opened"); });
            assertEquals(1, exit); assertEquals(0, opened.get());
            String[] emitted = output.toString(StandardCharsets.UTF_8).trim().split("\\n");
            assertEquals(1, emitted.length); assertEquals("HELLO", WorkerJson.parse(emitted[0].getBytes(StandardCharsets.UTF_8)).get("type").textValue());
            assertFalse(output.toString(StandardCharsets.UTF_8).contains("MAY_WRITE"));
            assertEquals("WORKER_PROTOCOL_ERROR", errors.toString(StandardCharsets.UTF_8).trim());
            assertFalse(Files.exists(temporary.resolve("input"))); assertFalse(Files.exists(temporary.resolve("output")));
        }
    }

    @Test void strippingRejectMetadataDoesNotAllowDowngradeIntoLegacyExecutor() throws Exception {
        ObjectNode frame = frame(false); node(frame, "/snapshot").put("capabilityVersion", "file-output-v9-quality-v1");
        node(frame, "/snapshot/plan").remove("reject"); rebind(frame);
        assertThrows(IOException.class, () -> FileOutputSnapshotPlan.parse(frame.get("snapshot")));
        assertThrows(IOException.class, () -> WorkerStart.parse(frame));
        var key = WorkerStart.newHandshakeKeyPair();
        ObjectNode sealed = RuntimeTestSupport.sealForWorker(frame, WorkerStart.hello(key.getPublic()));
        assertThrows(IOException.class, () -> WorkerStart.parseSealed(sealed, key.getPrivate()));
    }

    @Test void exportsActualSnapshotAndDerivedIdentityBytesForJava8Consumer() throws Exception {
        String directory = System.getenv("ETL_REJECT_SNAPSHOT_WIRE_DIR");
        for (int index = 0; index < 3; index++) {
            ObjectNode frame = frame(index != 0); useFields(frame, fullFields());
            long generation = index == 2 ? Long.MAX_VALUE : index == 1 ? 9007199254740993L : 1L;
            frame.put("generation", generation); if (index == 2) node(frame, "/snapshot/plan/reject/budget").put("maxRows", 0);
            rebind(frame); ObjectNode identity = derive(frame).identity();
            ObjectNode bundle = WorkerJson.JSON.createObjectNode().put("fixtureVersion", 1);
            bundle.set("snapshot", frame.get("snapshot").deepCopy()); bundle.set("identity", identity);
            bundle.putObject("execution").put("runId", RuntimeTestSupport.RUN).put("generation", generation)
                    .put("snapshotHash", frame.get("snapshotHash").textValue());
            assertEquals(generation, identity.get("generation").longValue());
            if (directory != null) {
                Path root = Path.of(directory); Files.createDirectories(root);
                Files.write(root.resolve("reject-snapshot-" + index + ".json"), WorkerJson.JSON.writeValueAsBytes(bundle), StandardOpenOption.CREATE_NEW);
            }
        }
    }

    private static ObjectNode frame(boolean compound) {
        return frame(compound, Path.of(System.getProperty("java.io.tmpdir"), "reject-input").toAbsolutePath().toString(),
                Path.of(System.getProperty("java.io.tmpdir"), "reject-output").toAbsolutePath().toString(), "[]");
    }
    private static ObjectNode frame(boolean compound, String input, String output, String content) {
        ObjectNode frame = FileOutputTestSupport.output(FileOutputTestSupport.startFrame(input, output, content), "NDJSON");
        ObjectNode snapshot = node(frame, "/snapshot"), plan = node(frame, "/snapshot/plan");
        snapshot.put("capabilityVersion", RejectFileOutputSnapshotPlan.CAPABILITY);
        ArrayNode fields = (ArrayNode) plan.at("/source/fields");
        ObjectNode definition = node(snapshot, "/definition"); ArrayNode nodes = definition.putArray("nodes");
        ObjectNode source = nodes.addObject().put("id", "read").put("kind", "FILE_SOURCE");
        source.putObject("config").put("assetId", plan.at("/source/assetId").textValue()).put("format", "JSON_ARRAY").set("fields", fields.deepCopy());
        ObjectNode guard = nodes.addObject().put("id", "guard").put("kind", "ASSERT");
        ObjectNode config = guard.putObject("config"); ObjectNode predicate = config.putObject("predicate");
        if (compound) predicate.put("op", "NOT").putObject("arg").put("op", "IS_NULL").put("field", "id");
        else predicate.put("op", "IS_NOT_NULL").put("field", "id");
        config.putObject("quality").put("action", "REJECT").put("maxFailures", 0);
        nodes.addObject().put("id", "write").put("kind", "FILE_SINK").set("config", plan.get("budgets").deepCopy());
        ArrayNode edges = definition.putArray("edges");
        edges.addObject().put("id", "e1").put("source", "read").put("sourcePort", "out").put("target", "guard").put("targetPort", "in");
        edges.addObject().put("id", "e2").put("source", "guard").put("sourcePort", "out").put("target", "write").put("targetPort", "in");
        ObjectNode step = plan.putArray("steps").addObject().put("nodeId", "guard").put("kind", "ASSERT");
        step.set("config", config.deepCopy());
        ObjectNode reject = plan.putObject("reject").put("schemaVersion", 1).put("role", "REJECT").put("format", "NDJSON_ENVELOPE_V1")
                .put("nodeId", "guard").put("ruleIndex", 0).put("storageIdentity", plan.at("/sink/storageIdentity").textValue())
                .put("budgetPolicy", "server-reject-budget-v1");
        if (compound) reject.putNull("fieldIndex"); else reject.put("fieldIndex", 0);
        reject.putObject("budget").put("maxRows", 10).put("maxBytes", 65536).put("maxFieldBytes", 4096).put("maxEnvelopeBytes", 8192);
        useFields(frame, fields.deepCopy()); rebind(frame); return frame;
    }
    private static void useFields(ObjectNode frame, ArrayNode fields) {
        node(frame, "/snapshot/definition/nodes/0/config").set("fields", fields.deepCopy());
        node(frame, "/snapshot/plan/source").set("fields", fields.deepCopy());
        ObjectNode plan = node(frame, "/snapshot/plan"); plan.set("outputFields", fields.deepCopy());
        ObjectNode step = node(frame, "/snapshot/plan/steps/0"); step.set("inputFields", fields.deepCopy()); step.set("outputFields", fields.deepCopy());
        ArrayNode mappings = plan.putArray("mappings");
        for (JsonNode field : fields) mappings.addObject().put("source", field.get("name").textValue()).put("target", field.get("name").textValue());
        node(frame, "/snapshot/plan/reject").set("recordFields", fields.deepCopy());
        node(frame, "/snapshot/plan/reject").put("recordSchemaHash", WorkerJson.snapshotHash(fields));
    }
    private static ArrayNode fullFields() {
        ArrayNode fields = FileRuntimeTestSupport.defaultFields();
        fields.addObject().put("name", "text").put("type", "STRING").put("nullable", true).put("maxLength", 128);
        fields.addObject().put("name", "binary").put("type", "BINARY").put("nullable", false).put("maxLength", 32);
        for (String type : List.of("TIME", "LOCAL_DATETIME", "INSTANT")) fields.addObject().put("name", "f_" + type)
                .put("type", type).put("nullable", true).put("fractionalSecondPrecision", 9);
        fields.addObject().put("name", "flag").put("type", "BOOLEAN").put("nullable", true);
        fields.addObject().put("name", "day").put("type", "DATE").put("nullable", true);
        fields.addObject().put("name", "\u180e").put("type", "INT64").put("nullable", false);
        return fields;
    }
    private static RejectArtifactPlan derive(ObjectNode frame) throws IOException {
        return RejectFileOutputSnapshotPlan.parse(frame.get("snapshot")).derive(frame.get("runId").textValue(),
                frame.get("generation").longValue(), frame.get("snapshotHash").textValue());
    }
    private static void reject(ObjectNode frame) throws IOException {
        rebind(frame);
        ObjectNode decoded = WorkerJson.parse(WorkerJson.JSON.writeValueAsBytes(frame));
        IOException error = assertThrows(IOException.class, () -> derive(decoded));
        assertEquals("QUALITY_REJECT_SNAPSHOT_INVALID", error.getMessage()); assertNull(error.getCause());
    }
    private static void unavailable(org.junit.jupiter.api.function.Executable action) {
        IOException error = assertThrows(IOException.class, action);
        assertEquals("QUALITY_REJECT_RUNTIME_UNAVAILABLE", error.getMessage()); assertNull(error.getCause());
    }
    private static ObjectNode node(ObjectNode value, String pointer) { return (ObjectNode) value.at(pointer); }
    private static void rebind(ObjectNode frame) { HttpFileOutputTestSupport.rebind(frame); }
}

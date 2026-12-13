package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class RejectArtifactObservationTest {
    @Test void unicodeFieldNameAcceptanceUsesTheActualJava21WhitespaceBoundary() throws Exception {
        for (String name : List.of("\u1680", "\u2000", "\u2001", "\u2002", "\u2003", "\u2004", "\u2005", "\u2006",
                "\u2008", "\u2009", "\u200a", "\u2028", "\u2029", "\u205f", "\u3000", " \u2003 ")) {
            ArrayNode fields = WorkerJson.JSON.createArrayNode(); fields.addObject().put("name", name).put("type", "INT64").put("nullable", false);
            assertThrows(IOException.class, () -> plan(1, 0, 10, fields));
        }
        for (String name : List.of("\u180e", "\u00a0", "\u2007", "\u202f", "v\u2003")) {
            ArrayNode fields = WorkerJson.JSON.createArrayNode(); fields.addObject().put("name", name).put("type", "INT64").put("nullable", false);
            assertNotNull(plan(1, 0, 10, fields));
        }
    }

    @Test void strictVersionedThreeStatesPreserveNullUnknownAndExactDescriptor() throws Exception {
        RejectArtifactPlan plan = RejectArtifactPlanTest.plan();
        ObjectNode descriptor = candidate(plan);
        for (String status : List.of("CONFIRMED", "UNKNOWN")) {
            ObjectNode input = value(status, descriptor);
            RejectArtifactObservation parsed = RejectArtifactObservation.parse(plan, input);
            assertEquals(input, parsed.json());
            assertEquals(status, parsed.status().name());
            input.put("status", "NOT_PUBLISHED");
            assertEquals(status, parsed.json().get("status").textValue());
            parsed.json().putNull("artifact");
            assertEquals(descriptor, parsed.json().get("artifact"));
        }
        for (String status : List.of("UNKNOWN", "NOT_PUBLISHED")) {
            assertTrue(RejectArtifactObservation.parse(plan, value(status, null)).json().get("artifact").isNull());
        }
    }

    @Test void localStateNeverCreatesServerConfirmationAndOnlyProvedCleanupClaimsAbsence() throws Exception {
        RejectArtifactPlan plan = RejectArtifactPlanTest.plan();
        RejectArtifactWriter.Descriptor descriptor = RejectArtifactWriter.Descriptor.parse(plan, candidate(plan));
        for (RejectArtifactWriter.State state : RejectArtifactWriter.State.values()) {
            for (RejectArtifactWriter.Descriptor metadata : new RejectArtifactWriter.Descriptor[]{null, descriptor}) {
                RejectArtifactObservation parsed = RejectArtifactObservation.fromLocal(plan,
                        new RejectArtifactWriter.Observation(state, metadata, 1, 128));
                assertNotEquals(RejectArtifactObservation.Status.CONFIRMED, parsed.status());
                if (state == RejectArtifactWriter.State.DISCARDED) {
                    assertEquals(RejectArtifactObservation.Status.NOT_PUBLISHED, parsed.status());
                    assertTrue(parsed.json().get("artifact").isNull());
                } else {
                    assertEquals(RejectArtifactObservation.Status.UNKNOWN, parsed.status());
                    assertEquals(metadata == null, parsed.json().get("artifact").isNull());
                }
            }
        }
        safe(() -> RejectArtifactObservation.fromLocal(plan, null));
    }

    @Test void malformedAndFutureObservationsNeverCoerceOrRetainUnsafeCauses() throws Exception {
        RejectArtifactPlan plan = RejectArtifactPlanTest.plan(); ObjectNode good = value("CONFIRMED", candidate(plan));
        for (String field : List.of("schemaVersion", "status", "artifact")) {
            ObjectNode absent = good.deepCopy(); absent.remove(field);
            safe(() -> RejectArtifactObservation.parse(plan, absent));
            ObjectNode nil = good.deepCopy(); nil.putNull(field);
            safe(() -> RejectArtifactObservation.parse(plan, nil));
        }
        for (ObjectNode invalid : List.of(good.deepCopy().put("schemaVersion", 2), good.deepCopy().put("schemaVersion", 1.0),
                good.deepCopy().put("status", "PUBLISHED_LOCAL"), good.deepCopy().put("status", "confirmed"),
                good.deepCopy().put("secret", "unsafe-row"), value("NOT_PUBLISHED", candidate(plan)))) {
            safe(() -> RejectArtifactObservation.parse(plan, invalid));
        }
        ObjectNode stale = good.deepCopy(); ((ObjectNode) stale.get("artifact")).put("generation", 2);
        safe(() -> RejectArtifactObservation.parse(plan, stale));
        safe(() -> RejectArtifactObservation.parse(null, good));
    }

    @Test void byteBoundaryRejectsDuplicateTrailingAndInvalidUtf8AndKeepsLongGeneration() throws Exception {
        RejectArtifactPlan plan = RejectArtifactPlanTest.plan(); String json = value("UNKNOWN", null).toString();
        assertEquals(value("UNKNOWN", null), RejectArtifactObservation.read(plan, json.getBytes(StandardCharsets.UTF_8)).json());
        for (byte[] bytes : List.of((json + "{}").getBytes(StandardCharsets.UTF_8),
                "{\"schemaVersion\":1,\"status\":\"UNKNOWN\",\"status\":\"CONFIRMED\",\"artifact\":null}".getBytes(StandardCharsets.UTF_8),
                (json + " ".repeat(4096)).getBytes(StandardCharsets.UTF_8), new byte[]{(byte) 0xc3, (byte) 0x28})) {
            safe(() -> RejectArtifactObservation.read(plan, bytes));
        }
        safe(() -> RejectArtifactObservation.read(plan, null));
        RejectArtifactPlan exact = plan(Long.MAX_VALUE, null, 0, fields());
        ObjectNode empty = RejectArtifactWriter.Descriptor.create(exact, 0, 0, WorkerJson.hash("")).json();
        assertEquals(Long.MAX_VALUE, RejectArtifactObservation.parse(exact, value("CONFIRMED", empty))
                .json().at("/artifact/generation").longValue());
    }

    @Test void exportsActualJava21ModelBytesForIndependentJava8Consumer() throws Exception {
        String directory = System.getProperty("etl.reject.wire.dir");
        for (int index = 0; index < 3; index++) {
            long generation = index == 2 ? Long.MAX_VALUE : index == 1 ? 9007199254740993L : 1;
            long rows = index == 2 ? 0 : 10;
            Integer field = index == 0 ? 0 : null;
            ArrayNode fields = fields(); RejectArtifactPlan plan = plan(generation, field, rows, fields);
            ObjectNode context = WorkerJson.JSON.createObjectNode().put("runId", RejectArtifactPlanTest.RUN)
                    .put("generation", generation).put("snapshotHash", RejectArtifactPlanTest.SNAPSHOT)
                    .put("mainArtifactId", RejectArtifactPlanTest.PRIMARY).put("storageIdentity", RejectArtifactPlanTest.STORAGE)
                    .put("nodeId", "guard").put("ruleIndex", 0);
            if (field == null) context.putNull("fieldIndex"); else context.put("fieldIndex", field);
            context.set("recordFields", fields);
            context.putObject("budget").put("maxRows", rows).put("maxBytes", 65536).put("maxFieldBytes", 4096).put("maxEnvelopeBytes", 8192);
            ObjectNode descriptor = index == 2 ? RejectArtifactWriter.Descriptor.create(plan, 0, 0, WorkerJson.hash("")).json() : candidate(plan);
            ObjectNode bundle = WorkerJson.JSON.createObjectNode(); bundle.set("context", context); bundle.set("identity", plan.identity());
            for (String status : List.of("CONFIRMED", "UNKNOWN", "NOT_PUBLISHED")) {
                bundle.set(status, RejectArtifactObservation.parse(plan, value(status, status.equals("NOT_PUBLISHED") ? null : descriptor)).json());
            }
            bundle.set("UNKNOWN_WITHOUT_DESCRIPTOR", RejectArtifactObservation.parse(plan, value("UNKNOWN", null)).json());
            assertNotEquals(RejectArtifactPlanTest.PRIMARY, bundle.at("/identity/artifactId").textValue());
            if (directory != null) {
                Path dir = Path.of(directory); Files.createDirectories(dir);
                Files.write(dir.resolve("reject-model-" + index + ".json"), WorkerJson.JSON.writeValueAsBytes(bundle));
            }
        }
    }

    private static RejectArtifactPlan plan(long generation, Integer field, long rows, ArrayNode fields) throws Exception {
        return RejectArtifactPlanTest.create(RejectArtifactPlanTest.RUN, generation, RejectArtifactPlanTest.SNAPSHOT,
                RejectArtifactPlanTest.PRIMARY, RejectArtifactPlanTest.STORAGE, "guard", 0, field, fields,
                new RejectArtifactPlan.Budget(rows, 65536, 4096, 8192));
    }
    private static ArrayNode fields() {
        ArrayNode fields = RejectArtifactPlanTest.fields();
        for (String type : List.of("TIME", "LOCAL_DATETIME", "INSTANT")) {
            fields.addObject().put("name", "f_" + type).put("type", type).put("nullable", true).put("fractionalSecondPrecision", 9);
        }
        fields.addObject().put("name", "bin").put("type", "BINARY").put("nullable", false).put("maxLength", 32);
        fields.addObject().put("name", "flag").put("type", "BOOLEAN").put("nullable", true);
        fields.addObject().put("name", "day").put("type", "DATE").put("nullable", true);
        // U+180E ceased being Unicode whitespace before Java 21; Java 8 classification differs.
        fields.addObject().put("name", "\u180e").put("type", "INT64").put("nullable", false);
        return fields;
    }
    static ObjectNode value(String status, ObjectNode descriptor) {
        ObjectNode node = WorkerJson.JSON.createObjectNode().put("schemaVersion", 1).put("status", status);
        if (descriptor == null) node.putNull("artifact"); else node.set("artifact", descriptor.deepCopy());
        return node;
    }
    private static ObjectNode candidate(RejectArtifactPlan plan) throws Exception {
        return RejectArtifactWriter.Descriptor.create(plan, 1, 128, "d".repeat(64)).json();
    }
    private static void safe(org.junit.jupiter.api.function.Executable action) {
        IOException failure = assertThrows(IOException.class, action);
        assertEquals("QUALITY_REJECT_OBSERVATION_INVALID", failure.getMessage()); assertNull(failure.getCause());
    }
}

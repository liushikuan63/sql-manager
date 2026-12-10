package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.file.FileOutputFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.security.KeyPair;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import static com.sqlmanager.etl.runtime.JdbcFileOutputTestSupport.*;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.*;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.sealForWorker;
import static org.junit.jupiter.api.Assertions.*;

class JdbcFileOutputSnapshotPlanTest {
    @ParameterizedTest
    @ValueSource(strings = {"CSV", "JSON_ARRAY", "NDJSON"})
    void parsesOnlyTheBoundJdbcConnectionAndFileOutputTarget(String format) throws Exception {
        ObjectNode frame = startFrame(format);
        WorkerStart start = WorkerStart.parse(frame);

        assertNotNull(start.jdbcFileOutputPlan);
        assertNull(start.fileOutputPlan);
        assertNull(start.jdbcChainPlan);
        assertNull(start.plan);
        assertEquals(FileOutputFormat.valueOf(format), start.jdbcFileOutputPlan.outputFormat);
        assertEquals("write", start.jdbcFileOutputPlan.nodeId);
        assertEquals(List.of("id", "amount"), start.jdbcFileOutputPlan.sourceFields.stream()
                .map(field -> field.field().name()).toList());
        assertEquals(List.of("row_id", "total"), start.jdbcFileOutputPlan.outputFields.stream()
                .map(field -> field.field().name()).toList());
        assertEquals(Set.of(1L), start.connections.keySet());
        assertEquals(Set.of(1L), start.jdbcFileOutputPlan.connectionHashes.keySet());
        assertEquals(start.jdbcFileOutputPlan.source.connectionId, 1L);
        assertEquals(start.jdbcFileOutputPlan.source.configurationHash,
                start.connections.get(1L).id == 1 ? start.jdbcFileOutputPlan.connectionHashes.get(1L) : null);
        assertEquals(start.jdbcFileOutputPlan.outputStorageIdentity,
                frame.at("/output/storageIdentity").asText());
        assertEquals(start.jdbcFileOutputRoot, frame.at("/output/root").asText());
        assertEquals(start.jdbcFileOutputArtifactId, frame.at("/output/artifactId").asText());
        assertEquals(1, frame.at("/snapshot/connections").size());
        assertEquals(1, frame.at("/snapshot/targetKeys").size());
        assertEquals(WorkerJson.hash("file-output-root-v1\n" + start.jdbcFileOutputPlan.outputStorageIdentity),
                frame.at("/snapshot/targetKeys/0").asText());
    }

    @ParameterizedTest
    @ValueSource(strings = {"CSV", "JSON_ARRAY", "NDJSON"})
    void toleratesDataSourceRefSourceBindingOnTheSharedJdbcSourceContract(String format) throws Exception {
        ObjectNode base = startFrame(format);
        String source = bindingConfig(base, "read");

        WorkerStart parsed = WorkerStart.parse(rebind(refBindings(base, source)));
        assertNotNull(parsed.jdbcFileOutputPlan);
        assertEquals(1L, parsed.jdbcFileOutputPlan.source.connectionId);
        assertNotNull(WorkerStart.parse(startFrame(format)).jdbcFileOutputPlan); // Legacy ID-only frame stays unchanged.

        for (Consumer<ObjectNode> change : refBindingRejections(source)) {
            ObjectNode frame = rebind(refBindings(startFrame(format), source));
            change.accept(frame);
            assertThrows(IOException.class, () -> WorkerStart.parse(rebind(frame)));
        }
        ObjectNode unknown = rebind(refBindings(startFrame(format), source));
        unknownBindingKey(source).accept(unknown);
        assertThrows(IOException.class, () -> WorkerStart.parse(rebind(unknown)));
    }

    @Test void capabilityAndFormatMustRemainPaired() {
        for (String format : List.of("CSV", "JSON_ARRAY", "NDJSON")) {
            ObjectNode frame = startFrame(format);
            String wrongCapability = "CSV".equals(format) ? "jdbc-file-output-v2" : "jdbc-file-output-v1";
            object(frame, "/snapshot").put("capabilityVersion", wrongCapability);
            rebind(frame);
            assertThrows(IOException.class, () -> JdbcFileOutputSnapshotPlan.parse(frame.get("snapshot")));
            assertThrows(IOException.class, () -> WorkerStart.parse(frame));
        }
    }

    @Test void connectionReferencesAndTargetLocksCannotBeExpandedOrRebound() {
        List<Consumer<ObjectNode>> changes = List.of(
                frame -> ((ArrayNode) frame.at("/snapshot/connections")).removeAll(),
                frame -> ((ObjectNode) frame.at("/snapshot/connections/0")).put("credentialRef", "datasource:2"),
                frame -> ((ArrayNode) frame.at("/snapshot/connections")).addObject()
                        .put("id", 2).put("configurationHash", "d4".repeat(32)).put("credentialRef", "datasource:2"),
                frame -> ((ArrayNode) frame.at("/snapshot/targetKeys")).set(0,
                        com.fasterxml.jackson.databind.node.TextNode.valueOf("e5".repeat(32))),
                frame -> ((ArrayNode) frame.at("/snapshot/targetKeys")).add("f6".repeat(32)));

        for (String format : List.of("CSV", "JSON_ARRAY", "NDJSON")) {
            for (Consumer<ObjectNode> change : changes) {
                ObjectNode frame = startFrame(format);
                change.accept(frame);
                rebind(frame);
                assertThrows(IOException.class, () -> JdbcFileOutputSnapshotPlan.parse(frame.get("snapshot")));
                assertThrows(IOException.class, () -> WorkerStart.parse(frame));
            }
        }
    }

    @Test void outputBootstrapMustMatchStorageRootArtifactRunGenerationAndSnapshot() {
        List<Consumer<ObjectNode>> changes = List.of(
                frame -> object(frame, "/output").put("artifactId", "a7".repeat(32)),
                frame -> object(frame, "/output").put("storageIdentity", "b8".repeat(32)),
                frame -> object(frame, "/output").put("root", "relative/output"),
                frame -> frame.put("generation", frame.path("generation").asLong() + 1),
                frame -> frame.put("runId", "20000000-0000-0000-0000-000000000002"));

        for (String format : List.of("CSV", "JSON_ARRAY", "NDJSON")) {
            for (Consumer<ObjectNode> change : changes) {
                ObjectNode frame = startFrame(format);
                change.accept(frame);
                assertThrows(IOException.class, () -> WorkerStart.parse(frame));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"CSV", "JSON_ARRAY", "NDJSON"})
    void sealedStartCarriesTheSameSourceIdentityAndOutputBinding(String format) throws Exception {
        ObjectNode frame = startFrame(format);
        KeyPair keys = WorkerStart.newHandshakeKeyPair();
        ObjectNode sealed = sealForWorker(frame, WorkerStart.hello(keys.getPublic()));

        assertFalse(sealed.has("connections"));
        assertFalse(sealed.toString().contains("private-source-password"));
        WorkerStart parsed = WorkerStart.parseSealed(sealed, keys.getPrivate());
        assertNotNull(parsed.jdbcFileOutputPlan);
        assertEquals(frame.path("snapshotHash").asText(), parsed.snapshotHash);
        assertEquals(frame.at("/output/artifactId").asText(), parsed.jdbcFileOutputArtifactId);
        assertEquals(frame.at("/output/root").asText(), parsed.jdbcFileOutputRoot);
        assertEquals(Set.of(1L), parsed.connections.keySet());

        sealed.put("generation", sealed.path("generation").asLong() + 1);
        assertThrows(IOException.class, () -> WorkerStart.parseSealed(sealed, keys.getPrivate()));
    }
}

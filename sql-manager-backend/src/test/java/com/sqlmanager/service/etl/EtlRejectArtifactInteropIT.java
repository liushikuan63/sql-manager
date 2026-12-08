package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/** Explicit two-JDK standalone model gate; not a negotiated runtime protocol or publication test. */
class EtlRejectArtifactInteropIT {
    @Test void realJava21ProducerModelBytesHaveIdenticalJava8IdentityAndObservationSemantics() throws Exception {
        String directory = System.getProperty("etl.reject.wire.dir");
        assertNotNull(directory, "Run the Java 21 producer before this explicit IT");
        for (int index = 0; index < 3; index++) {
            Path path = Paths.get(directory).resolve("reject-model-" + index + ".json");
            JsonNode bundle = EtlGraphContract.readObject(new ByteArrayInputStream(Files.readAllBytes(path)));
            JsonNode context = bundle.get("context");
            EtlRejectArtifactContract.Plan plan = EtlRejectArtifactContract.plan(context.get("runId").textValue(),
                    context.get("generation").longValue(), context.get("snapshotHash").textValue(), context.get("mainArtifactId").textValue(),
                    context.get("storageIdentity").textValue(), context.get("nodeId").textValue(), context.get("ruleIndex").intValue(),
                    context.get("fieldIndex").isNull() ? null : context.get("fieldIndex").intValue(),
                    (ArrayNode) context.get("recordFields"), context.get("budget"));
            assertEquals(EtlGraphContract.canonical(bundle.get("identity")).toString(), EtlGraphContract.canonical(plan.identity()).toString());
            for (String status : Arrays.asList("CONFIRMED", "UNKNOWN", "NOT_PUBLISHED", "UNKNOWN_WITHOUT_DESCRIPTOR")) {
                JsonNode actual = bundle.get(status);
                ObjectNode normalized = EtlRejectArtifactContract.read(actual.toString().getBytes(StandardCharsets.UTF_8), plan);
                assertEquals(EtlGraphContract.canonical(actual).toString(), EtlGraphContract.canonical(normalized).toString());
            }
            if (index == 1) assertEquals(9007199254740993L, bundle.at("/CONFIRMED/artifact/generation").longValue());
            if (index == 2) {
                assertEquals(Long.MAX_VALUE, bundle.at("/CONFIRMED/artifact/generation").longValue());
                assertEquals(0, bundle.at("/CONFIRMED/artifact/rowCount").longValue());
            }
            ObjectNode stale = ((ObjectNode) bundle.get("CONFIRMED")).deepCopy();
            ((ObjectNode) stale.get("artifact")).put("role", "PRIMARY");
            assertThrows(EtlGraphContract.ContractException.class, () -> EtlRejectArtifactContract.normalize(stale, plan));
        }
    }
}

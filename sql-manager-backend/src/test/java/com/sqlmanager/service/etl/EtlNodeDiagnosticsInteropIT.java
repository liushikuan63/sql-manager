package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.*;

/** Explicit two-JDK wire gate. Producer fixtures must come from NodeDiagnosticsProtocolTest, not expected JSON. */
class EtlNodeDiagnosticsInteropIT {
    @Test void java8ConsumerReadsRealJava21ProducerFramesAndPreservesLegacySummaryProjection() throws Exception {
        String directory = System.getProperty("etl.diagnostics.wire.dir");
        assertNotNull(directory, "Run the Java 21 producer before this explicit IT");
        Path dir = Paths.get(directory); ObjectMapper json = new ObjectMapper();
        byte[] oldHello = Files.readAllBytes(dir.resolve("hello-legacy.json")), newHello = Files.readAllBytes(dir.resolve("hello-v1.json"));
        assertEquals(0, EtlWorkerProtocol.readHandshake(new ByteArrayInputStream(oldHello), true).diagnosticsVersion);
        assertEquals(1, EtlWorkerProtocol.readHandshake(new ByteArrayInputStream(newHello), true).diagnosticsVersion);
        assertThrows(IOException.class, () -> EtlWorkerProtocol.readHello(new ByteArrayInputStream(newHello)));
        ObjectNode snapshot = (ObjectNode) json.readTree(Files.readAllBytes(dir.resolve("snapshot.json")));
        byte[] oldBytes = Files.readAllBytes(dir.resolve("result-legacy.json")), newBytes = Files.readAllBytes(dir.resolve("result-v1.json"));
        ObjectNode producerFrame = (ObjectNode) json.readTree(newBytes);
        String run = producerFrame.get("runId").textValue(), hash = producerFrame.get("snapshotHash").textValue(), nonce = producerFrame.get("nonce").textValue();
        long generation = producerFrame.get("generation").longValue();
        assertEquals(hash, EtlJdbcCompiler.hash(EtlGraphContract.canonical(snapshot).toString()));
        EtlWorkerProtocol old = new EtlWorkerProtocol(run, generation, hash, nonce);
        assertEquals(14, old.read(new ByteArrayInputStream(oldBytes)).size());
        assertThrows(IOException.class, () -> new EtlWorkerProtocol(run, generation, hash, nonce).read(new ByteArrayInputStream(newBytes)));
        EtlWorkerProtocol selected = new EtlWorkerProtocol(run, generation, hash, nonce); selected.enableDiagnostics(snapshot);
        assertThrows(IOException.class, () -> selected.read(new ByteArrayInputStream(oldBytes)));
        ObjectNode parsed = selected.read(new ByteArrayInputStream(newBytes));
        assertEquals(15, parsed.size()); assertEquals(snapshot.at("/definition/nodes").size(), parsed.at("/diagnostics/nodes").size());
        assertEquals(7, EtlResultSummary.fromFrame(parsed).size());
        for (com.fasterxml.jackson.databind.JsonNode node : parsed.at("/diagnostics/nodes")) {
            assertEquals(4, node.get("input").longValue()); assertEquals(4, node.get("output").longValue());
        }
    }
}

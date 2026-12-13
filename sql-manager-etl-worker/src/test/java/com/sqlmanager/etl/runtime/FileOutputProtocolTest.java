package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;

import static org.junit.jupiter.api.Assertions.*;
import static com.sqlmanager.etl.runtime.FileOutputTestSupport.descriptor;
import static com.sqlmanager.etl.runtime.FileOutputTestSupport.startFrame;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.ack;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.frames;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.lines;

class FileOutputProtocolTest {
    @Test void artifactDescriptorAppearsOnlyOnDedicatedAfterCommitRequest() throws Exception {
        ObjectNode frame = startFrame();
        WorkerStart start = WorkerStart.parse(frame);
        ObjectNode response = ack(frame, 1, "ACKNOWLEDGED");
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        PipeExecutionHooks hooks = new PipeExecutionHooks(start, lines(response), output);
        hooks.fileOutputCommitted(descriptor(frame));
        ObjectNode request = frames(output).get(0);
        assertEquals("AFTER_COMMIT", request.path("type").asText());
        assertEquals(descriptor(frame), request.path("artifact"));
        assertFalse(request.has("status"));
    }

    @Test void jsonDescriptorIsBoundToFrozenFormatBeforeSending() throws Exception {
        ObjectNode frame = FileOutputTestSupport.jsonStartFrame();
        WorkerStart start = WorkerStart.parse(frame);
        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        PipeExecutionHooks hooks = new PipeExecutionHooks(start, lines(ack(frame, 1, "ACKNOWLEDGED")), wire);
        ObjectNode good = descriptor(frame);
        assertEquals("JSON_ARRAY", good.path("format").asText());
        for (ObjectNode bad : java.util.List.of(good.deepCopy().put("format", "CSV"),
                good.deepCopy().put("format", "NDJSON"), good.deepCopy().put("sizeBytes", 1),
                good.deepCopy().put("filename", "artifact.json"),
                good.deepCopy().put("artifactId", descriptor(startFrame()).path("artifactId").asText()))) {
            assertThrows(IOException.class, () -> hooks.fileOutputCommitted(bad));
            assertEquals(0, wire.size());
        }
        hooks.fileOutputCommitted(good);
        assertEquals(good, frames(wire).getFirst().get("artifact"));

        ObjectNode csvFrame = startFrame();
        PipeExecutionHooks csv = new PipeExecutionHooks(WorkerStart.parse(csvFrame), lines(), new ByteArrayOutputStream());
        assertThrows(IOException.class, () -> csv.fileOutputCommitted(descriptor(csvFrame).put("format", "JSON_ARRAY")));
    }

    @Test void descriptorCannotBeSentForLegacyCapability() throws Exception {
        ObjectNode frame = com.sqlmanager.etl.runtime.RuntimeTestSupport.start();
        WorkerStart start = WorkerStart.parse(frame);
        PipeExecutionHooks hooks = new PipeExecutionHooks(start, lines(), new ByteArrayOutputStream());
        assertThrows(IOException.class, () -> hooks.fileOutputCommitted(descriptor(startFrame())));
    }

    @Test void ndjsonEmptyDescriptorMustHaveExactlyZeroRowsBeforeSending() throws Exception {
        ObjectNode frame = FileOutputTestSupport.output(startFrame(), "NDJSON");
        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        PipeExecutionHooks hooks = new PipeExecutionHooks(WorkerStart.parse(frame),
                lines(ack(frame, 1, "ACKNOWLEDGED")), wire);
        ObjectNode empty = descriptor(frame).put("sizeBytes", 0).put("rowCount", 0)
                .put("sha256", WorkerJson.hash(""));
        for (ObjectNode invalid : java.util.List.of(empty.deepCopy().put("rowCount", 1),
                empty.deepCopy().put("sizeBytes", 1), empty.deepCopy().put("format", "CSV"))) {
            assertThrows(IOException.class, () -> hooks.fileOutputCommitted(invalid));
            assertEquals(0, wire.size());
        }
        hooks.fileOutputCommitted(empty);
        assertEquals(empty, frames(wire).getFirst().get("artifact"));
    }
}

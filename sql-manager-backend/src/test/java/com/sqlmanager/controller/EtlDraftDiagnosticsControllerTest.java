package com.sqlmanager.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.service.etl.EtlPreviewCompiler;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EtlDraftDiagnosticsControllerTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void validateDraftAcceptsUpsertAndWatermarkChain() throws Exception {
        RuntimeExecutionGate gate = readyGate();
        EtlDraftDiagnosticsController controller = new EtlDraftDiagnosticsController(new EtlPreviewCompiler(null, gate), gate);

        String body = "{\"definition\":{\"protocolVersion\":2,\"nodes\":["
                + "{\"id\":\"source\",\"kind\":\"JDBC_SOURCE\",\"config\":{\"dataSourceId\":1,\"schema\":\"public\",\"table\":\"orders\",\"watermarkMode\":\"APPEND_ONLY\",\"watermarkColumns\":[\"updated_at\",\"id\"]}},"
                + "{\"id\":\"step_1\",\"kind\":\"MAP\",\"config\":{\"mappings\":[{\"source\":\"id\",\"target\":\"id\"}]}},"
                + "{\"id\":\"sink\",\"kind\":\"JDBC_SINK\",\"config\":{\"dataSourceId\":2,\"schema\":\"public\",\"table\":\"orders_bak\",\"writeMode\":\"UPSERT\"}}"
                + "],\"edges\":["
                + "{\"id\":\"edge_1\",\"source\":\"source\",\"sourcePort\":\"out\",\"target\":\"step_1\",\"targetPort\":\"in\"},"
                + "{\"id\":\"edge_2\",\"source\":\"step_1\",\"sourcePort\":\"out\",\"target\":\"sink\",\"targetPort\":\"in\"}"
                + "]}}";
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/etl/drafts/validate");
        request.setContentType("application/json");
        request.setContent(body.getBytes(StandardCharsets.UTF_8));

        Result<ObjectNode> result = controller.validateDraft(request);
        assertEquals(0, result.getCode());
        ObjectNode data = result.getData();
        assertTrue(data.get("valid").asBoolean());
        assertEquals(2, data.get("protocolVersion").asInt());
        assertEquals("CHAIN", data.get("mode").asText());
        assertEquals(3, data.get("nodeCount").asInt());
        assertEquals(2, data.get("edgeCount").asInt());
    }

    @Test
    void validateDraftReportsStructuredErrorCodeOnInvalidWriteMode() throws Exception {
        RuntimeExecutionGate gate = readyGate();
        EtlDraftDiagnosticsController controller = new EtlDraftDiagnosticsController(new EtlPreviewCompiler(null, gate), gate);

        String body = "{\"definition\":{\"protocolVersion\":1,\"nodes\":["
                + "{\"id\":\"source\",\"kind\":\"JDBC_SOURCE\",\"config\":{\"dataSourceId\":1,\"schema\":\"public\",\"table\":\"orders\"}},"
                + "{\"id\":\"mapping\",\"kind\":\"MAP\",\"config\":{\"mappings\":[{\"source\":\"id\",\"target\":\"id\"}]}},"
                + "{\"id\":\"sink\",\"kind\":\"JDBC_SINK\",\"config\":{\"dataSourceId\":2,\"schema\":\"public\",\"table\":\"orders_bak\",\"writeMode\":\"TRUNCATE_ALL\"}}"
                + "],\"edges\":["
                + "{\"id\":\"source_to_mapping\",\"source\":\"source\",\"sourcePort\":\"out\",\"target\":\"mapping\",\"targetPort\":\"in\"},"
                + "{\"id\":\"mapping_to_sink\",\"source\":\"mapping\",\"sourcePort\":\"out\",\"target\":\"sink\",\"targetPort\":\"in\"}"
                + "]}}";
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/etl/drafts/validate");
        request.setContentType("application/json");
        request.setContent(body.getBytes(StandardCharsets.UTF_8));

        Result<ObjectNode> result = controller.validateDraft(request);
        assertEquals(0, result.getCode());
        assertFalse(result.getData().get("valid").asBoolean());
        assertEquals("ETL_WRITE_MODE_UNAVAILABLE", result.getData().get("errorCode").asText());
    }

    @Test
    void validateDraftRespectsRuntimeGate() throws Exception {
        RuntimeExecutionGate gate = new RuntimeExecutionGate(60_000L);
        EtlDraftDiagnosticsController controller = new EtlDraftDiagnosticsController(new EtlPreviewCompiler(null, gate), gate);

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/etl/drafts/validate");
        request.setContentType("application/json");
        request.setContent(MAPPER.writeValueAsBytes(MAPPER.createObjectNode().putObject("definition")));

        assertThrows(RuntimeException.class, () -> controller.validateDraft(request));
    }

    private static RuntimeExecutionGate readyGate() {
        RuntimeExecutionGate gate = mock(RuntimeExecutionGate.class);
        when(gate.isReady()).thenReturn(true);
        return gate;
    }
}

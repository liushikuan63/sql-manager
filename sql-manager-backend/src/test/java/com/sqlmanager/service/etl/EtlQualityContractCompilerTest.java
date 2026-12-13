package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class EtlQualityContractCompilerTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test void definitionAndPlanKeepZeroThresholdsAndSelectAnExplicitNewCapability() {
        for (String source : Arrays.asList("FILE_SOURCE", "HTTP_SOURCE", "JDBC_SOURCE")) {
            for (String action : Arrays.asList("WARN", "DROP")) {
                ObjectNode definition = graph(source, action);
                ObjectNode validated = EtlChainContract.validate(definition);
                ObjectNode frozen = JSON.createObjectNode().put("dialect", "POSTGRESQL16");
                frozen.putArray("columns").addObject().put("name", "id").put("type", "INT64").put("nullable", true).put("unsigned", false);
                ObjectNode plan = EtlChainPlanner.compile(validated, frozen);
                assertEquals(definition.at("/nodes/1/config/quality"), plan.at("/steps/0/config/quality"));
                assertEquals(0, plan.at("/steps/0/config/quality/maxFailures").intValue());
                String legacy = "FILE_SOURCE".equals(source) ? "file-chain-v4"
                        : "HTTP_SOURCE".equals(source) ? "http-chain-v3" : "jdbc-chain-v3";
                assertEquals(legacy + "-quality-v1", EtlChainPlanner.capability(validated));
                for (EtlArtifactFormat format : EtlArtifactFormat.values()) {
                    String selected = format.capability(source, validated);
                    assertTrue(selected.endsWith("-quality-v1"));
                    assertEquals(format, EtlArtifactFormat.fromCapability(selected));
                    assertTrue(EtlArtifactFormat.supports(selected, source));
                }
            }
        }
    }

    @Test void absentQualityRetainsHistoricalCapabilityWhileNullOrMalformedQualityIsRejected() {
        ObjectNode definition = graph("FILE_SOURCE", "WARN");
        ((ObjectNode) definition.at("/nodes/1/config")).remove("quality");
        assertEquals("file-chain-v4", EtlChainPlanner.capability(EtlChainContract.validate(definition)));
        ((ObjectNode) definition.at("/nodes/1/config")).putNull("quality");
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlChainContract.validate(definition));
        for (ObjectNode policy : Arrays.asList(JSON.createObjectNode(), quality("REJECT"), quality("IGNORE"),
                quality("WARN").put("maxFailures", -1), quality("DROP").put("maxFailureRatioBps", 10001),
                quality("WARN").put("maxFailures", "0"), quality("DROP").put("maxFailureRatioBps", 0.5),
                quality("WARN").putNull("maxFailures"), quality("WARN").put("secret", "private"))) {
            ObjectNode invalid = graph("FILE_SOURCE", "WARN");
            ((ObjectNode) invalid.at("/nodes/1/config")).set("quality", policy);
            assertThrows(EtlGraphContract.ContractException.class, () -> EtlChainContract.validate(invalid));
        }
    }

    @Test void httpRetryAndQualityComposeInOneFixedOrderAndRemainBoundToTheirSource() {
        ObjectNode definition = graph("HTTP_SOURCE", "DROP");
        ((ObjectNode) definition.at("/nodes/0/config")).putObject("retry")
                .put("policyId", "http-status-retry-v1").put("maxRetries", 0);
        ObjectNode graph = EtlChainContract.validate(definition);
        String capability = EtlChainPlanner.capability(graph);
        assertEquals("http-chain-v3-retry-v1-quality-v1", capability);
        assertTrue(EtlJdbcCompiler.httpChainCapability(capability));
        assertTrue(EtlHttpRetryContract.requiresRetry(capability));
        assertEquals("http-chain-v3", EtlHttpRetryContract.baseCapability(capability));
        assertEquals("http-file-output-v5-retry-v1-quality-v1", EtlArtifactFormat.CSV.capability("HTTP_SOURCE", graph));
        ObjectNode source = ((ObjectNode) graph.at("/nodes/0/config")).deepCopy();
        assertDoesNotThrow(() -> EtlHttpRetryContract.bind(capability, graph.at("/nodes/0/config"), source));
        source.remove("retry");
        assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlHttpRetryContract.bind(capability, graph.at("/nodes/0/config"), source));
        assertFalse(EtlJdbcCompiler.httpChainCapability("http-chain-v3-quality-v1-retry-v1"));
        assertFalse(EtlJdbcCompiler.jdbcChainCapability("jdbc-chain-v3-quality-v2"));
    }

    private static ObjectNode quality(String action) {
        return JSON.createObjectNode().put("action", action).put("maxFailures", 0).put("maxFailureRatioBps", 0);
    }

    private static ObjectNode graph(String sourceKind, String action) {
        ObjectNode graph = JSON.createObjectNode().put("protocolVersion", 2);
        ArrayNode nodes = graph.putArray("nodes");
        ObjectNode source = nodes.addObject().put("id", "src").put("kind", sourceKind).putObject("config");
        if ("JDBC_SOURCE".equals(sourceKind)) source.put("dataSourceId", 1).put("schema", "public").put("table", "src");
        else {
            if ("FILE_SOURCE".equals(sourceKind)) source.put("assetId", "80000000-0000-8000-8000-000000000001");
            else source.put("url", "https://export.example/rows").put("maxBytes", 8192).put("maxPages", 1);
            source.put("format", "CSV").putArray("fields").addObject().put("name", "id").put("type", "INT64").put("nullable", true);
        }
        ObjectNode config = nodes.addObject().put("id", "guard").put("kind", "ASSERT").putObject("config");
        config.putObject("predicate").put("op", "IS_NOT_NULL").put("field", "id"); config.set("quality", quality(action));
        nodes.addObject().put("id", "sink").put("kind", "JDBC_SINK").putObject("config")
                .put("dataSourceId", 2).put("schema", "public").put("table", "dst");
        ArrayNode edges = graph.putArray("edges");
        edges.addObject().put("id", "e1").put("source", "src").put("sourcePort", "out").put("target", "guard").put("targetPort", "in");
        edges.addObject().put("id", "e2").put("source", "guard").put("sourcePort", "out").put("target", "sink").put("targetPort", "in");
        return graph;
    }
}

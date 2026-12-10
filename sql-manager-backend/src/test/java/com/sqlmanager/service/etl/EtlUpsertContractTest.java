package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** EXP-13B B6/B7: the v6 write-mode capability, key shape and delete-flag admission. */
class EtlUpsertContractTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void upsertAndDeleteMarkedSelectOnlyTheV6Capability() {
        assertEquals("jdbc-chain-v6-upsert-v1", EtlChainPlanner.capability(graph("UPSERT", null)));
        assertEquals("jdbc-chain-v6-upsert-v1", EtlChainPlanner.capability(graph("DELETE_MARKED", "deleted")));
        assertEquals("jdbc-chain-v1", EtlChainPlanner.capability(graph("INSERT", null)));
        assertEquals("jdbc-chain-v1", EtlChainPlanner.capability(graph(null, null)));
    }

    @Test
    void writeModesCannotCombineWithOperatorsOutsideTheV6OperatorSet() {
        ObjectNode upsert = graph("UPSERT", null);
        upsert.withArray("nodes").addObject().put("id", "text").put("kind", "TEXT")
                .putObject("config").putArray("fields");
        assertContractCode("ETL_WRITE_MODE_UNAVAILABLE", () -> EtlChainPlanner.capability(upsert));

        ObjectNode sort = graph("DELETE_MARKED", "deleted");
        sort.withArray("nodes").addObject().put("id", "sort").put("kind", "SORT")
                .putObject("config").putArray("keys");
        assertContractCode("ETL_WRITE_MODE_UNAVAILABLE", () -> EtlChainPlanner.capability(sort));
    }

    @Test
    void deleteMarkedRequiresABooleanSourceFlagAndIdentityPrimaryKeyMapping() {
        ObjectNode source = sourceTable("BOOLEAN");
        ObjectNode sink = sinkTable();
        ArrayNode mappings = identity();
        ObjectNode sinkConfig = json.createObjectNode().put("writeMode", "DELETE_MARKED");
        ObjectNode sourceConfig = json.createObjectNode().put("deleteFlagColumn", "deleted");
        assertEquals("deleted", EtlJdbcCompiler.applyWriteMode(source, sink, mappings, sinkConfig, sourceConfig));

        assertCompileCode("ETL_UPSERT_KEY_UNSUPPORTED", () -> EtlJdbcCompiler.applyWriteMode(
                source, sink, mappings, sinkConfig, json.createObjectNode()));
        ObjectNode wrongType = sourceTable("STRING");
        assertCompileCode("ETL_UPSERT_KEY_UNSUPPORTED", () -> EtlJdbcCompiler.applyWriteMode(
                wrongType, sink, mappings, sinkConfig, sourceConfig));
        ObjectNode unknownFlag = json.createObjectNode().put("deleteFlagColumn", "missing");
        assertCompileCode("ETL_UPSERT_KEY_UNSUPPORTED", () -> EtlJdbcCompiler.applyWriteMode(
                source, sink, mappings, sinkConfig, unknownFlag));
        ArrayNode renamed = json.createArrayNode();
        renamed.addObject().put("source", "id").put("target", "new_id");
        assertCompileCode("ETL_UPSERT_KEY_UNSUPPORTED", () -> EtlJdbcCompiler.applyWriteMode(
                source, sink, renamed, sinkConfig, sourceConfig));
        assertCompileCode("ETL_UPSERT_KEY_UNSUPPORTED", () -> EtlJdbcCompiler.applyWriteMode(
                source, sink, json.createArrayNode(), sinkConfig, sourceConfig));
    }

    @Test
    void insertAndUpsertRejectTheDeleteFlag() {
        ObjectNode source = sourceTable("BOOLEAN");
        ObjectNode sink = sinkTable();
        ArrayNode mappings = identity();
        ObjectNode sourceConfig = json.createObjectNode().put("deleteFlagColumn", "deleted");
        assertNull(EtlJdbcCompiler.applyWriteMode(source, sink, mappings, json.createObjectNode(), json.createObjectNode()));
        assertCompileCode("ETL_WRITE_MODE_UNAVAILABLE", () -> EtlJdbcCompiler.applyWriteMode(
                source, sink, mappings, json.createObjectNode(), sourceConfig));
        assertCompileCode("ETL_WRITE_MODE_UNAVAILABLE", () -> EtlJdbcCompiler.applyWriteMode(
                source, sink, mappings, json.createObjectNode().put("writeMode", "UPSERT"), sourceConfig));
        assertNull(EtlJdbcCompiler.applyWriteMode(source, sink, mappings,
                json.createObjectNode().put("writeMode", "UPSERT"), json.createObjectNode()));
    }

    @Test
    void aFrozenSnapshotCannotSmuggleAWriteModeUnderAnOlderCapability() {
        ObjectNode source = json.createObjectNode();
        source.putObject("config").put("dataSourceId", 1);
        ObjectNode sink = json.createObjectNode();
        sink.putObject("config").put("writeMode", "UPSERT");
        assertContractCode("ETL_WRITE_MODE_UNAVAILABLE", () -> EtlChainPlanner.assertWriteModeCapability(
                source, sink, "jdbc-chain-v5-watermark-v1"));
        EtlChainPlanner.assertWriteModeCapability(source, sink, "jdbc-chain-v6-upsert-v1");
        EtlChainPlanner.assertWriteModeCapability(source, sink, "jdbc-chain-v6-upsert-v1-quality-v1");
        ObjectNode flagged = json.createObjectNode();
        flagged.putObject("config").put("deleteFlagColumn", "deleted");
        ObjectNode insertOnly = json.createObjectNode();
        insertOnly.putObject("config").put("writeMode", "INSERT");
        assertContractCode("ETL_WRITE_MODE_UNAVAILABLE", () -> EtlChainPlanner.assertWriteModeCapability(
                flagged, insertOnly, "jdbc-chain-v4"));
        EtlChainPlanner.assertWriteModeCapability(source, insertOnly, "jdbc-chain-v4");
    }

    @Test
    void chainSinkAcceptsOnlyTheThreeDeclaredWriteModes() {
        for (String mode : new String[]{"INSERT", "UPSERT", "DELETE_MARKED"}) {
            EtlChainContract.config("JDBC_SINK", sinkConfig(mode));
        }
        assertContractCode("ETL_WRITE_MODE_UNAVAILABLE",
                () -> EtlChainContract.config("JDBC_SINK", sinkConfig("MERGE")));
    }

    @Test
    void theLegacyGraphContractStillRejectsEveryNonInsertWriteMode() {
        assertContractCode("ETL_WRITE_MODE_UNAVAILABLE",
                () -> EtlGraphContract.config("JDBC_SINK", sinkConfig("UPSERT")));
        EtlGraphContract.config("JDBC_SINK", sinkConfig("INSERT"));
    }

    @Test
    void jdbcSourceAdmitsAnIdentifierDeleteFlagColumn() {
        ObjectNode config = json.createObjectNode().put("dataSourceId", 1).put("schema", "public")
                .put("table", "orders").put("deleteFlagColumn", "deleted");
        EtlGraphContract.config("JDBC_SOURCE", config);
        ObjectNode control = json.createObjectNode().put("dataSourceId", 1).put("schema", "public")
                .put("table", "orders").put("deleteFlagColumn", "bad\u0000name");
        assertContractCode("ETL_INVALID_IDENTIFIER", () -> EtlGraphContract.config("JDBC_SOURCE", control));
    }

    private ObjectNode graph(String writeMode, String deleteFlag) {
        ObjectNode graph = json.createObjectNode().put("protocolVersion", 2);
        ArrayNode nodes = graph.putArray("nodes");
        ObjectNode source = nodes.addObject().put("id", "read").put("kind", "JDBC_SOURCE");
        source.putObject("config").put("dataSourceId", 1).put("schema", "public").put("table", "orders");
        if (deleteFlag != null) source.with("config").put("deleteFlagColumn", deleteFlag);
        nodes.addObject().put("id", "map").put("kind", "MAP").putObject("config").putArray("mappings");
        ObjectNode sink = nodes.addObject().put("id", "write").put("kind", "JDBC_SINK");
        sink.putObject("config").put("dataSourceId", 2).put("schema", "public").put("table", "orders_copy");
        if (writeMode != null) sink.with("config").put("writeMode", writeMode);
        ArrayNode edges = graph.putArray("edges");
        edges.addObject().put("id", "a").put("source", "read").put("target", "map");
        edges.addObject().put("id", "b").put("source", "map").put("target", "write");
        return graph;
    }

    private ObjectNode sourceTable(String flagType) {
        ObjectNode table = json.createObjectNode();
        table.withArray("primaryKeys").add("id");
        table.withArray("columns").addObject().put("name", "id").put("type", "INT64");
        table.withArray("columns").addObject().put("name", "deleted").put("type", flagType);
        return table;
    }

    private ObjectNode sinkTable() {
        ObjectNode table = json.createObjectNode();
        table.withArray("primaryKeys").add("id");
        table.withArray("columns").addObject().put("name", "id").put("type", "INT64");
        return table;
    }

    private ArrayNode identity() {
        ArrayNode mappings = json.createArrayNode();
        mappings.addObject().put("source", "id").put("target", "id");
        return mappings;
    }

    private ObjectNode sinkConfig(String mode) {
        return json.createObjectNode().put("dataSourceId", 2).put("schema", "public")
                .put("table", "orders_copy").put("writeMode", mode);
    }

    private static void assertContractCode(String code, org.junit.jupiter.api.function.Executable action) {
        EtlGraphContract.ContractException failure = assertThrows(EtlGraphContract.ContractException.class, action);
        assertEquals(code, failure.getCode());
    }

    private static void assertCompileCode(String code, org.junit.jupiter.api.function.Executable action) {
        EtlJdbcCompiler.CompilationException failure = assertThrows(EtlJdbcCompiler.CompilationException.class, action);
        assertEquals(code, failure.getCode());
    }
}

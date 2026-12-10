package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** EXP-13A A8: the declared cursor must be an append-only subset of the source primary key. */
class EtlWatermarkContractTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void primaryKeySubsetIsAcceptedAndCopiedVerbatim() throws Exception {
        ObjectNode source = source("id", "ts");
        ObjectNode config = config("APPEND_ONLY", "id");
        EtlJdbcCompiler.applyWatermark(source, config);
        assertEquals("APPEND_ONLY", source.path("watermarkMode").asText());
        assertEquals("id", source.path("watermarkColumns").get(0).asText());
        assertEquals(1, source.path("watermarkColumns").size());
    }

    @Test
    void nonPrimaryAndDuplicateColumnsAreRejected() throws Exception {
        assertCode("ETL_WATERMARK_KEY_UNSUPPORTED", () -> EtlJdbcCompiler.applyWatermark(
                source("id"), config("APPEND_ONLY", "v")));
        ObjectNode duplicate = config("APPEND_ONLY", "id");
        duplicate.withArray("watermarkColumns").add("id");
        assertCode("ETL_WATERMARK_KEY_UNSUPPORTED",
                () -> EtlJdbcCompiler.applyWatermark(source("id"), duplicate));
    }

    @Test
    void modeMustBeAppendOnly() throws Exception {
        assertCode("ETL_WATERMARK_KEY_UNSUPPORTED",
                () -> EtlJdbcCompiler.applyWatermark(source("id"), config("UPSERT", "id")));
    }

    @Test
    void absentWatermarkLeavesTheSourceUntouched() throws Exception {
        ObjectNode source = source("id");
        EtlJdbcCompiler.applyWatermark(source, json.createObjectNode());
        assertFalse(source.has("watermarkMode"));
        assertFalse(source.has("watermarkColumns"));
    }

    private ObjectNode source(String... keys) {
        ObjectNode source = json.createObjectNode();
        for (String key : keys) { source.withArray("primaryKeys").add(key); }
        return source;
    }

    private ObjectNode config(String mode, String... columns) {
        ObjectNode config = json.createObjectNode().put("watermarkMode", mode);
        for (String column : columns) { config.withArray("watermarkColumns").add(column); }
        return config;
    }

    private static void assertCode(String code, org.junit.jupiter.api.function.Executable action) {
        EtlJdbcCompiler.CompilationException failure = assertThrows(EtlJdbcCompiler.CompilationException.class, action);
        assertEquals(code, failure.getCode());
    }
}

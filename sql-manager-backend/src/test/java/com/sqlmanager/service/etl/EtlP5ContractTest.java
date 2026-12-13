package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class EtlP5ContractTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void validatesMaskExpressionJsonExtractAndUnnest() throws Exception {
        assertDoesNotThrow(() -> EtlP5TransformContract.validateConfig("MASK",
                MAPPER.readTree("{\"rules\":[{\"field\":\"phone\",\"strategy\":\"PHONE\"}]}")));
        assertThrows(RuntimeException.class, () -> EtlP5TransformContract.validateConfig("MASK",
                MAPPER.readTree("{\"rules\":[{\"field\":\"phone\",\"strategy\":\"UNKNOWN\"}]}")));

        assertDoesNotThrow(() -> EtlP5TransformContract.validateConfig("EXPRESSION",
                MAPPER.readTree("{\"rules\":[{\"targetField\":\"total\",\"expression\":\"price * qty\",\"type\":\"DECIMAL\"}]}")));
        assertThrows(RuntimeException.class, () -> EtlP5TransformContract.validateConfig("EXPRESSION",
                MAPPER.readTree("{\"rules\":[{\"targetField\":\"x\",\"expression\":\"a; b\",\"type\":\"STRING\"}]}")));

        assertDoesNotThrow(() -> EtlP5TransformContract.validateConfig("JSON_EXTRACT",
                MAPPER.readTree("{\"sourceField\":\"payload\",\"extractions\":[{\"path\":\"$.id\",\"targetField\":\"uid\",\"onError\":\"NULL\"}]}")));

        assertDoesNotThrow(() -> EtlP5TransformContract.validateConfig("UNNEST",
                MAPPER.readTree("{\"sourceField\":\"tags\",\"targetField\":\"tag\",\"maxExpandPerRow\":500}")));
        assertThrows(RuntimeException.class, () -> EtlP5TransformContract.validateConfig("UNNEST",
                MAPPER.readTree("{\"sourceField\":\"tags\",\"targetField\":\"tag\",\"maxExpandPerRow\":99999}")));
    }

    @Test
    void validatesHttpSourceV2AndJdbcDialects() throws Exception {
        assertDoesNotThrow(() -> EtlP5TransformContract.validateHttpSourceV2(
                MAPPER.readTree("{\"authType\":\"BEARER\",\"method\":\"POST\",\"paginationMode\":\"PAGE_NUMBER\",\"maxPages\":50}")));
        assertThrows(RuntimeException.class, () -> EtlP5TransformContract.validateHttpSourceV2(
                MAPPER.readTree("{\"authType\":\"BEARER\",\"method\":\"DELETE\"}")));

        assertTrue(EtlP5TransformContract.isSupportedJdbcDialect("ORACLE"));
        assertTrue(EtlP5TransformContract.isSupportedJdbcDialect("SQLSERVER"));
        assertTrue(EtlP5TransformContract.isSupportedJdbcDialect("CLICKHOUSE"));
        assertTrue(EtlP5TransformContract.isSupportedJdbcDialect("DORIS"));
        assertTrue(EtlP5TransformContract.isSupportedJdbcDialect("STARROCKS"));
        assertTrue(EtlP5TransformContract.isSupportedJdbcDialect("DAMENG"));
        assertTrue(EtlP5TransformContract.isSupportedJdbcDialect("KINGBASE"));
    }
}

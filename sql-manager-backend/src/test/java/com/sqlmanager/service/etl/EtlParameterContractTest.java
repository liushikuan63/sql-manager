package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Strict schema, precedence, exact-value resolution and fingerprint identity for EXP-08A. */
class EtlParameterContractTest extends EtlParameterFixture {
    /** Publishable legacy-shaped definition; store validation does not re-derive a plan. */
    private static final String LEGACY = "{\"protocolVersion\":1,\"nodes\":["
            + "{\"id\":\"source\",\"kind\":\"JDBC_SOURCE\",\"config\":{}},"
            + "{\"id\":\"sink\",\"kind\":\"JDBC_SINK\",\"config\":{}}],\"edges\":[]}";

    private static String withSchema(String parameters) {
        return "{\"protocolVersion\":1,\"nodes\":["
                + "{\"id\":\"source\",\"kind\":\"JDBC_SOURCE\",\"config\":{}},"
                + "{\"id\":\"sink\",\"kind\":\"JDBC_SINK\",\"config\":{}}],\"edges\":[],\"parameters\":" + parameters + "}";
    }

    private ObjectNode resolve(String parameters, String overrides) {
        return EtlParameterContract.resolve(read(withSchema(parameters)), overrides == null ? null : read(overrides));
    }

    private static String int64(String name, String extra) {
        return "{\"name\":\"" + name + "\",\"type\":\"INT64\"" + (extra == null ? "" : "," + extra) + "}";
    }

    // -------------------------------------------------------------- exact values

    @Test
    void zeroFalseEmptyStringAndNullAllSurviveResolutionUnchanged() {
        String schema = "["
                + "{\"name\":\"zero\",\"type\":\"INT64\",\"required\":true},"
                + "{\"name\":\"flag\",\"type\":\"BOOLEAN\",\"required\":true},"
                + "{\"name\":\"blank\",\"type\":\"STRING\",\"required\":true},"
                + "{\"name\":\"missing\",\"type\":\"STRING\",\"required\":true,\"nullable\":true}]";
        ObjectNode resolved = resolve(schema, "{\"zero\":\"0\",\"flag\":false,\"blank\":\"\",\"missing\":null}");
        assertEquals("0", resolved.get("zero").textValue());
        assertTrue(resolved.get("zero").isTextual());
        assertFalse(resolved.get("flag").booleanValue());
        assertTrue(resolved.get("flag").isBoolean());
        assertEquals("", resolved.get("blank").textValue());
        assertTrue(resolved.get("missing").isNull());
    }

    @Test
    void int64BoundariesRoundTripAsExactTextAndOverflowIsRejected() {
        String schema = "[" + int64("value", "\"required\":true") + "]";
        assertEquals("9223372036854775807", resolve(schema, "{\"value\":\"9223372036854775807\"}").get("value").textValue());
        assertEquals("-9223372036854775808", resolve(schema, "{\"value\":\"-9223372036854775808\"}").get("value").textValue());
        assertContractCode("ETL_PARAMETER_RANGE", () -> resolve(schema, "{\"value\":\"9223372036854775808\"}"));
        assertContractCode("ETL_PARAMETER_RANGE", () -> resolve(schema, "{\"value\":\"-9223372036854775809\"}"));
        // A JSON number would round-trip through a double, so it is a type error rather than a range error.
        assertContractCode("ETL_PARAMETER_TYPE", () -> resolve(schema, "{\"value\":9007199254740993}"));
    }

    @Test
    void decimalKeepsSubmittedTextAndEnforcesPrecisionAndScale() {
        String schema = "[{\"name\":\"ratio\",\"type\":\"DECIMAL\",\"required\":true,\"precision\":9,\"scale\":4}]";
        assertEquals("0.1", resolve(schema, "{\"ratio\":\"0.1\"}").get("ratio").textValue());
        assertEquals("0.2", resolve(schema, "{\"ratio\":\"0.2\"}").get("ratio").textValue());
        assertEquals("12345.6789", resolve(schema, "{\"ratio\":\"12345.6789\"}").get("ratio").textValue());
        // Trailing zeros are preserved verbatim: no BigDecimal normalisation leaks into the identity.
        assertEquals("1.5000", resolve(schema, "{\"ratio\":\"1.5000\"}").get("ratio").textValue());
        assertContractCode("ETL_PARAMETER_RANGE", () -> resolve(schema, "{\"ratio\":\"123456.7890\"}"));
        assertContractCode("ETL_PARAMETER_RANGE", () -> resolve(schema, "{\"ratio\":\"1.23456\"}"));
        assertContractCode("ETL_PARAMETER_TYPE", () -> resolve(schema, "{\"ratio\":0.1}"));
    }

    @Test
    void longDecimalBeyondDoublePrecisionStaysExact() {
        String schema = "[{\"name\":\"big\",\"type\":\"DECIMAL\",\"required\":true,\"precision\":38,\"scale\":4}]";
        String value = "12345678901234567890123456789012.1234";
        assertEquals(value, resolve(schema, "{\"big\":\"" + value + "\"}").get("big").textValue());
    }

    // --------------------------------------------------------------- precedence

    @Test
    void explicitOverrideBeatsDefaultAndDefaultAppliesWhenAbsent() {
        String schema = "["
                + int64("batch", "\"required\":false,\"default\":\"500\",\"min\":\"1\",\"max\":\"5000\"") + ","
                + "{\"name\":\"note\",\"type\":\"STRING\",\"required\":false}]";
        assertEquals("500", resolve(schema, null).get("batch").textValue());
        assertEquals("900", resolve(schema, "{\"batch\":\"900\"}").get("batch").textValue());
        // A non-required parameter with neither default nor override is absent, not null.
        assertFalse(resolve(schema, null).has("note"));
        assertFalse(resolve(schema, "{\"batch\":\"900\"}").has("note"));
    }

    @Test
    void requiredWithoutDefaultMustBeSupplied() {
        String schema = "[{\"name\":\"cutoff\",\"type\":\"STRING\",\"required\":true}]";
        assertContractCode("ETL_PARAMETER_REQUIRED", () -> resolve(schema, null));
        assertEquals("2026-01-01", resolve(schema, "{\"cutoff\":\"2026-01-01\"}").get("cutoff").textValue());
    }

    // ------------------------------------------------------------------- rejects

    @Test
    void unknownSuppliedNameIsRejected() {
        assertContractCode("ETL_PARAMETER_UNKNOWN",
                () -> resolve("[{\"name\":\"a\",\"type\":\"STRING\"}]", "{\"b\":\"x\"}"));
        // A supplied value against a definition with no schema at all is also rejected.
        assertContractCode("ETL_PARAMETER_UNKNOWN",
                () -> EtlParameterContract.resolve(read(LEGACY), read("{\"a\":\"x\"}")));
    }

    @Test
    void duplicateDeclaredNameIsRejected() {
        assertContractCode("ETL_PARAMETER_DUPLICATE",
                () -> resolve("[{\"name\":\"a\",\"type\":\"STRING\"},{\"name\":\"a\",\"type\":\"INT64\"}]", null));
    }

    @Test
    void outOfRangeValuesAreRejected() {
        String schema = "[" + int64("batch", "\"required\":true,\"min\":\"1\",\"max\":\"10\"") + "]";
        assertContractCode("ETL_PARAMETER_RANGE", () -> resolve(schema, "{\"batch\":\"0\"}"));
        assertContractCode("ETL_PARAMETER_RANGE", () -> resolve(schema, "{\"batch\":\"11\"}"));
        assertEquals("10", resolve(schema, "{\"batch\":\"10\"}").get("batch").textValue());
        String text = "[{\"name\":\"s\",\"type\":\"STRING\",\"required\":true,\"maxLength\":3}]";
        assertContractCode("ETL_PARAMETER_RANGE", () -> resolve(text, "{\"s\":\"abcd\"}"));
        assertEquals("abc", resolve(text, "{\"s\":\"abc\"}").get("s").textValue());
    }

    @Test
    void typeMismatchesAreRejected() {
        assertContractCode("ETL_PARAMETER_TYPE",
                () -> resolve("[{\"name\":\"b\",\"type\":\"BOOLEAN\",\"required\":true}]", "{\"b\":\"true\"}"));
        assertContractCode("ETL_PARAMETER_TYPE",
                () -> resolve("[" + int64("n", "\"required\":true") + "]", "{\"n\":\"1.0\"}"));
        assertContractCode("ETL_PARAMETER_TYPE",
                () -> resolve("[" + int64("n", "\"required\":true") + "]", "{\"n\":\" 1\"}"));
        // null requires an explicit nullable declaration.
        assertContractCode("ETL_PARAMETER_TYPE",
                () -> resolve("[{\"name\":\"s\",\"type\":\"STRING\",\"required\":true}]", "{\"s\":null}"));
    }

    @Test
    void schemaDefectsAreRejected() {
        assertContractCode("ETL_PARAMETER_SCHEMA", () -> resolve("[{\"name\":\"a\",\"type\":\"DATE\"}]", null));
        assertContractCode("ETL_PARAMETER_SCHEMA", () -> resolve("[" + int64("a", "\"maxLength\":5") + "]", null));
        assertContractCode("ETL_PARAMETER_SCHEMA", () -> resolve("[{\"name\":\"1bad\",\"type\":\"STRING\"}]", null));
        assertContractCode("ETL_PARAMETER_SCHEMA", () -> resolve("[{\"name\":\"a\",\"type\":\"STRING\",\"extra\":1}]", null));
        assertContractCode("ETL_PARAMETER_SCHEMA", () -> resolve("{}", null));
        assertContractCode("ETL_PARAMETER_SCHEMA",
                () -> resolve("[" + int64("a", "\"min\":\"9\",\"max\":\"1\"") + "]", null));
        assertContractCode("ETL_PARAMETER_SCHEMA",
                () -> resolve("[{\"name\":\"a\",\"type\":\"DECIMAL\",\"precision\":2,\"scale\":5}]", null));
        // A declaration-time range defect is a schema defect, never a caller value violation.
        assertContractCode("ETL_PARAMETER_SCHEMA",
                () -> resolve("[{\"name\":\"a\",\"type\":\"INT64\",\"min\":\"99999999999999999999\"}]", null));
        assertContractCode("ETL_PARAMETER_SCHEMA",
                () -> resolve("[{\"name\":\"a\",\"type\":\"STRING\",\"maxLength\":0}]", null));
    }

    @Test
    void sensitiveParameterNamesAreRejected() {
        for (String name : new String[]{"password", "apiKey", "api_key", "jdbcUrl", "clientSecret", "token"}) {
            assertContractCode("ETL_PARAMETER_SENSITIVE",
                    () -> resolve("[{\"name\":\"" + name + "\",\"type\":\"STRING\"}]", null));
        }
    }

    @Test
    void definitionWithNoSchemaResolvesToNullAndKeepsLegacyBehaviour() {
        assertNull(EtlParameterContract.resolve(read(LEGACY), null));
        assertNull(EtlParameterContract.resolve(read(LEGACY), read("{}")));
        assertFalse(read(LEGACY).has("parameters"));
    }

    @Test
    void emptySchemaArrayResolvesToAnEmptyObjectNotNull() {
        ObjectNode resolved = resolve("[]", null);
        assertNotNull(resolved);
        assertEquals(0, resolved.size());
        assertEquals(JsonNodeFactory.instance.objectNode(), resolved);
    }

    @Test
    void everyStrictDefinitionValidatorAcceptsTheOptionalParametersKey() {
        // Each validator checks allowed keys before topology/config, so the parameter key must never
        // surface as ETL_UNKNOWN_FIELD even though these minimal configs fail later for other reasons.
        String definition = withSchema("[{\"name\":\"batch\",\"type\":\"INT64\"}]");
        assertNotEquals("ETL_UNKNOWN_FIELD", validateCode(definition));
        assertNotEquals("ETL_UNKNOWN_FIELD", dagCode(definition));
        assertNotEquals("ETL_UNKNOWN_FIELD", chainCode(definition));
        // Any other extra key is still rejected.
        assertEquals("ETL_UNKNOWN_FIELD",
                validateCode(withSchema("[]").replace("\"parameters\":[]", "\"surprise\":[]")));
        // A parameter schema defect keeps its precise code instead of collapsing into topology noise.
        assertEquals("ETL_PARAMETER_DUPLICATE",
                validateCode(withSchema("[{\"name\":\"a\",\"type\":\"STRING\"},{\"name\":\"a\",\"type\":\"INT64\"}]")));
    }

    private static String validateCode(String definition) {
        try {
            EtlGraphContract.validate(parse(definition));
            return "ACCEPTED";
        } catch (EtlGraphContract.ContractException rejected) {
            return rejected.getCode();
        }
    }

    private static String dagCode(String definition) {
        try {
            EtlDagContract.validate(parse(definition));
            return "ACCEPTED";
        } catch (EtlGraphContract.ContractException rejected) {
            return rejected.getCode();
        }
    }

    private static String chainCode(String definition) {
        try {
            EtlChainContract.validate(parse(definition));
            return "ACCEPTED";
        } catch (EtlGraphContract.ContractException rejected) {
            return rejected.getCode();
        }
    }

    private static JsonNode parse(String text) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().readTree(text);
        } catch (Exception invalid) {
            throw new IllegalArgumentException(invalid);
        }
    }

    // ---------------------------------------------------------------------- hash

    @Test
    void fingerprintIsStableAcrossFieldOrderAndDistinguishesValues() {
        String schema = "[" + int64("a", null) + ",{\"name\":\"b\",\"type\":\"STRING\"}]";
        String first = EtlParameterContract.hash(resolve(schema, "{\"a\":\"1\",\"b\":\"x\"}"));
        String reordered = EtlParameterContract.hash(resolve(schema, "{\"b\":\"x\",\"a\":\"1\"}"));
        String different = EtlParameterContract.hash(resolve(schema, "{\"a\":\"2\",\"b\":\"x\"}"));
        assertNotNull(first);
        assertEquals(64, first.length());
        assertEquals(first, reordered);
        assertNotEquals(first, different);
        assertNull(EtlParameterContract.hash(null));
    }

    @Test
    void fingerprintSeparatesTextFromBooleanAndNull() {
        String schema = "[{\"name\":\"a\",\"type\":\"STRING\",\"nullable\":true},"
                + "{\"name\":\"b\",\"type\":\"BOOLEAN\",\"nullable\":true}]";
        assertNotEquals(EtlParameterContract.hash(resolve(schema, "{\"a\":null,\"b\":null}")),
                EtlParameterContract.hash(resolve(schema, "{\"a\":\"\",\"b\":false}")));
    }

    // --------------------------------------------------------------- persistence

    @Test
    void resolvedParametersAreFrozenOnTheRunAndReadBackExactly() {
        String version = publish(withSchema("["
                + int64("batch", "\"required\":true") + ","
                + "{\"name\":\"ratio\",\"type\":\"DECIMAL\",\"required\":true,\"precision\":9,\"scale\":4},"
                + "{\"name\":\"flag\",\"type\":\"BOOLEAN\",\"required\":true},"
                + "{\"name\":\"blank\",\"type\":\"STRING\",\"required\":true}]"));
        Map<String, Object> run = startRun(version, "run-1",
                (ObjectNode) read("{\"batch\":\"9223372036854775807\",\"ratio\":\"1.5000\",\"flag\":false,\"blank\":\"\"}"));
        String runId = (String) run.get("id");
        Map<String, Object> identity = parameters(runId);
        JsonNode values = (JsonNode) identity.get("parameters");
        assertEquals("9223372036854775807", values.get("batch").textValue());
        assertEquals("1.5000", values.get("ratio").textValue());
        assertFalse(values.get("flag").booleanValue());
        assertEquals("", values.get("blank").textValue());
        assertTrue(identity.get("parametersHash") instanceof String);
        assertEquals(64, ((String) identity.get("parametersHash")).length());
        // The immutable snapshot definition must never gain a resolved-value field.
        JsonNode snapshot = (JsonNode) store.getVersion(flowOf(version), version).get("snapshot");
        assertFalse(snapshot.path("definition").has("resolvedParameters"));
        assertEquals(4, snapshot.path("definition").path("parameters").size());
    }

    @Test
    void legacyRunWithoutSchemaKeepsNullParameterIdentity() {
        String version = publish(LEGACY);
        Map<String, Object> run = startRun(version, "legacy-run", null);
        Map<String, Object> identity = parameters((String) run.get("id"));
        assertTrue(((JsonNode) identity.get("parameters")).isNull());
        assertNull(identity.get("parametersHash"));
    }

    @Test
    void sameKeyWithIdenticalParametersReplaysTheOriginalRun() {
        String version = publish(withSchema("[" + int64("batch", "\"required\":true") + "]"));
        Map<String, Object> first = startRun(version, "same-key", (ObjectNode) read("{\"batch\":\"7\"}"));
        Map<String, Object> replay = startRun(version, "same-key", (ObjectNode) read("{\"batch\":\"7\"}"));
        assertEquals(first.get("id"), replay.get("id"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run", Integer.class));
    }

    @Test
    void sameKeyWithDifferentParametersConflicts() {
        String version = publish(withSchema("[" + int64("batch", "\"required\":true") + "]"));
        startRun(version, "conflict-key", (ObjectNode) read("{\"batch\":\"7\"}"));
        assertCode("ETL_IDEMPOTENCY_CONFLICT", 409,
                () -> startRun(version, "conflict-key", (ObjectNode) read("{\"batch\":\"8\"}")));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run", Integer.class));
    }

    @Test
    void conflictingReplayLeavesEveryControlRowUnchanged() {
        String version = publish(withSchema("[" + int64("batch", "\"required\":true") + "]"));
        startRun(version, "frozen-key", (ObjectNode) read("{\"batch\":\"7\"}"));
        Map<String, Object> before = controls();
        assertCode("ETL_IDEMPOTENCY_CONFLICT", 409,
                () -> startRun(version, "frozen-key", (ObjectNode) read("{\"batch\":\"8\"}")));
        assertEquals(before, controls());
    }

    @Test
    void invalidParameterIsRejectedBeforeAnyRunRowIsWritten() {
        String version = publish(withSchema("[" + int64("batch", "\"required\":true,\"max\":\"10\"") + "]"));
        int requestsBefore = jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_request", Integer.class);
        assertContractCode("ETL_PARAMETER_RANGE", () -> startRun(version, "bad-run", (ObjectNode) read("{\"batch\":\"11\"}")));
        assertContractCode("ETL_PARAMETER_REQUIRED", () -> startRun(version, "bad-run-2", null));
        assertContractCode("ETL_PARAMETER_UNKNOWN", () -> startRun(version, "bad-run-3", (ObjectNode) read("{\"other\":\"1\"}")));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run", Integer.class));
        // Rejection happens before the idempotency row is reserved: only create/publish rows remain.
        assertEquals(requestsBefore, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_request", Integer.class));
    }

    @Test
    void parametersReachTheRunDetailReadBackAndAgreeWithTheInternalRead() {
        String version = publish(withSchema("[" + int64("batch", "\"required\":true") + "]"));
        String runId = (String) startRun(version, "detail-key", (ObjectNode) read("{\"batch\":\"42\"}")).get("id");
        Map<String, Object> details = newStore().getRunDetails(runId);
        JsonNode values = (JsonNode) details.get("parameters");
        assertEquals("42", values.get("batch").textValue());
        assertTrue(details.containsKey("parametersHash"));
        JsonNode internal = (JsonNode) newStore().getRun(runId).get("parameters");
        assertEquals(values, internal);
    }

    @Test
    void runListingsCarryTheSameParameterIdentity() {
        String version = publish(withSchema("[" + int64("batch", "\"required\":true") + "]"));
        String runId = (String) startRun(version, "list-key", (ObjectNode) read("{\"batch\":\"42\"}")).get("id");
        Map<String, Object> page = newStore().listRuns(1, 20, "", "", "");
        @SuppressWarnings("unchecked")
        java.util.List<Map<String, Object>> records = (java.util.List<Map<String, Object>>) page.get("records");
        Map<String, Object> row = records.stream().filter(item -> runId.equals(item.get("id")))
                .findFirst().orElseThrow(AssertionError::new);
        assertEquals("42", ((JsonNode) row.get("parameters")).get("batch").textValue());
    }
}

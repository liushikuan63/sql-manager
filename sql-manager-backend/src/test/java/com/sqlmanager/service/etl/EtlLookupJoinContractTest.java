package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class EtlLookupJoinContractTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    // ---------- LOOKUP config ----------

    @Test void lookupConfigAcceptsEveryDeclaredKeyAndOptionalKeyEcho() {
        ObjectNode config = lookupConfig();
        config.putArray("key").add("id");
        config.put("maxRows", 100000).put("maxBufferBytes", 1024);
        assertDoesNotThrow(() -> EtlLookupJoinContract.validateConfig("LOOKUP", config));
        config.put("onMissing", "FAIL");
        assertDoesNotThrow(() -> EtlLookupJoinContract.validateConfig("LOOKUP", config));
    }

    @Test void lookupConfigRejectsShapeBoundsEnumsAndKeyEchoMismatch() {
        List<ObjectNode> invalid = new ArrayList<>();
        invalid.add(with(lookupConfig(), c -> c.put("extra", true)));
        invalid.add(with(lookupConfig(), c -> ((ArrayNode) c.get("match")).removeAll()));
        ObjectNode tooMany = lookupConfig();
        ArrayNode match = (ArrayNode) tooMany.get("match");
        for (int i = 1; i < 5; i++) match.addObject().put("main", "id" + i).put("lookup", "uid" + i);
        invalid.add(tooMany);
        invalid.add(with(lookupConfig(), c -> ((ObjectNode) c.at("/match/0")).remove("lookup")));
        invalid.add(with(lookupConfig(), c -> c.withArray("match").addObject().put("main", "id").put("lookup", "uid2")));
        invalid.add(with(lookupConfig(), c -> c.withArray("match").addObject().put("main", "id2").put("lookup", "uid")));
        invalid.add(with(lookupConfig(), c -> c.putArray("key")));
        invalid.add(with(lookupConfig(), c -> c.putArray("key").add("other")));
        invalid.add(with(lookupConfig(), c -> c.put("key", "id")));
        invalid.add(with(lookupConfig(), c -> ((ArrayNode) c.get("project")).removeAll()));
        ObjectNode tooManyProjections = lookupConfig();
        ArrayNode project = (ArrayNode) tooManyProjections.get("project");
        for (int i = 2; i < 17; i++) project.addObject().put("lookup", "f" + i).put("as", "a" + i);
        invalid.add(tooManyProjections);
        invalid.add(with(lookupConfig(), c -> c.withArray("project").addObject().put("lookup", "name").put("as", "other")));
        invalid.add(with(lookupConfig(), c -> c.withArray("project").addObject().put("lookup", "other").put("as", "user_name")));
        invalid.add(with(lookupConfig(), c -> c.put("onMissing", "SKIP")));
        invalid.add(with(lookupConfig(), c -> c.remove("onMissing")));
        invalid.add(with(lookupConfig(), c -> c.put("maxRows", 0)));
        invalid.add(with(lookupConfig(), c -> c.put("maxRows", 100001)));
        invalid.add(with(lookupConfig(), c -> c.put("maxBufferBytes", 1023)));
        invalid.add(with(lookupConfig(), c -> c.put("maxBufferBytes", 67108865)));
        for (ObjectNode config : invalid) {
            assertEquals("ETL_LOOKUP_INVALID", assertThrows(EtlGraphContract.ContractException.class,
                    () -> EtlLookupJoinContract.validateConfig("LOOKUP", config)).getCode());
        }
    }

    @Test void lookupOutputPreservesMainOrderAndAppliesProjectionNullability() {
        ArrayNode output = EtlLookupJoinContract.outputFields("LOOKUP", lookupConfig(), mainFields(), lookupFields());
        assertEquals(Arrays.asList("id", "name", "user_name", "user_level"), names(output));
        assertEquals("INT64", output.get(0).get("type").textValue());
        assertFalse(output.get(1).get("nullable").booleanValue());
        assertEquals("STRING", output.get(2).get("type").textValue());
        assertEquals(100, output.get(2).get("maxLength").intValue());
        assertTrue(output.get(2).get("nullable").booleanValue());
        // onMissing=NULL forces nullability even when the lookup source column is NOT NULL.
        assertTrue(output.get(3).get("nullable").booleanValue());

        ObjectNode fail = lookupConfig().put("onMissing", "FAIL");
        ArrayNode failed = EtlLookupJoinContract.outputFields("LOOKUP", fail, mainFields(), lookupFields());
        assertFalse(failed.get(3).get("nullable").booleanValue());
    }

    @Test void lookupSchemaRejectsMissingFieldsKeyTypesAndAliasCollisions() {
        ObjectNode config = lookupConfig();
        assertCode("ETL_JOIN_SCHEMA_CONFLICT", () ->
                EtlLookupJoinContract.outputFields("LOOKUP", config, without(mainFields(), "id"), lookupFields()));
        assertCode("ETL_JOIN_SCHEMA_CONFLICT", () ->
                EtlLookupJoinContract.outputFields("LOOKUP", config, mainFields(), without(lookupFields(), "uid")));
        assertCode("ETL_LOOKUP_INVALID", () ->
                EtlLookupJoinContract.outputFields("LOOKUP", config, mainFields(), without(lookupFields(), "name")));
        assertCode("ETL_JOIN_SCHEMA_CONFLICT", () ->
                EtlLookupJoinContract.outputFields("LOOKUP", config,
                        fields(field("id", "STRING", false)), fields(field("uid", "INT64", false))));
        ObjectNode decimalMismatch = lookupConfig();
        decimalMismatch.withArray("match").removeAll();
        decimalMismatch.withArray("match").addObject().put("main", "id").put("lookup", "uid");
        assertCode("ETL_JOIN_SCHEMA_CONFLICT", () ->
                EtlLookupJoinContract.outputFields("LOOKUP", decimalMismatch,
                        fields(decimal("id", 10, 2)), fields(decimal("uid", 12, 2))));
        assertCode("ETL_JOIN_SCHEMA_CONFLICT", () ->
                EtlLookupJoinContract.outputFields("LOOKUP", decimalMismatch,
                        fields(decimal("id", 10, 2)), fields(decimal("uid", 10, 3))));
        assertCode("ETL_JOIN_SCHEMA_CONFLICT", () ->
                EtlLookupJoinContract.outputFields("LOOKUP", decimalMismatch,
                        fields(binary("id")), fields(binary("uid"))));
        ObjectNode collision = lookupConfig();
        collision.withArray("project").removeAll();
        collision.withArray("project").addObject().put("lookup", "name").put("as", "name");
        assertCode("ETL_JOIN_SCHEMA_CONFLICT", () ->
                EtlLookupJoinContract.outputFields("LOOKUP", collision, mainFields(), lookupFields()));
    }

    // ---------- JOIN config ----------

    @Test void joinConfigAcceptsDefaultsAndEveryOptionalKey() {
        ObjectNode config = joinConfig("INNER");
        assertDoesNotThrow(() -> EtlLookupJoinContract.validateConfig("JOIN", config));
        config.putArray("project").addObject().put("right", "name").put("as", "user_name");
        config.put("maxOutputRows", 100000).put("maxBufferBytes", 1024).put("maxFanoutPerKey", 1000);
        assertDoesNotThrow(() -> EtlLookupJoinContract.validateConfig("JOIN", config));
        config.put("type", "LEFT");
        assertDoesNotThrow(() -> EtlLookupJoinContract.validateConfig("JOIN", config));
    }

    @Test void joinConfigRejectsShapeBoundsEnumsAndDuplicates() {
        List<ObjectNode> invalid = new ArrayList<>();
        invalid.add(with(joinConfig("INNER"), c -> c.put("extra", true)));
        invalid.add(with(joinConfig("INNER"), c -> c.remove("type")));
        invalid.add(with(joinConfig("INNER"), c -> c.put("type", "FULL")));
        invalid.add(with(joinConfig("INNER"), c -> ((ArrayNode) c.get("keys")).removeAll()));
        ObjectNode tooManyKeys = joinConfig("INNER");
        ArrayNode keys = (ArrayNode) tooManyKeys.get("keys");
        for (int i = 1; i < 5; i++) keys.addObject().put("left", "id" + i).put("right", "uid" + i);
        invalid.add(tooManyKeys);
        invalid.add(with(joinConfig("INNER"), c -> c.withArray("keys").addObject().put("left", "id").put("right", "uid2")));
        invalid.add(with(joinConfig("INNER"), c -> c.withArray("keys").addObject().put("left", "id2").put("right", "uid")));
        invalid.add(with(joinConfig("INNER"), c -> c.putArray("project")));
        ObjectNode tooManyProjections = joinConfig("INNER");
        ArrayNode project = tooManyProjections.putArray("project");
        for (int i = 0; i < 17; i++) project.addObject().put("right", "f" + i).put("as", "a" + i);
        invalid.add(tooManyProjections);
        invalid.add(with(joinConfig("INNER"), c -> {
            ArrayNode p = c.putArray("project");
            p.addObject().put("right", "name").put("as", "a");
            p.addObject().put("right", "name").put("as", "b");
        }));
        invalid.add(with(joinConfig("INNER"), c -> {
            ArrayNode p = c.putArray("project");
            p.addObject().put("right", "name").put("as", "a");
            p.addObject().put("right", "level").put("as", "a");
        }));
        invalid.add(with(joinConfig("INNER"), c -> c.put("maxOutputRows", 0)));
        invalid.add(with(joinConfig("INNER"), c -> c.put("maxOutputRows", 100001)));
        invalid.add(with(joinConfig("INNER"), c -> c.put("maxBufferBytes", 1023)));
        invalid.add(with(joinConfig("INNER"), c -> c.put("maxBufferBytes", 67108865)));
        invalid.add(with(joinConfig("INNER"), c -> c.put("maxFanoutPerKey", 0)));
        invalid.add(with(joinConfig("INNER"), c -> c.put("maxFanoutPerKey", 1001)));
        for (ObjectNode config : invalid) {
            assertEquals("ETL_JOIN_INVALID", assertThrows(EtlGraphContract.ContractException.class,
                    () -> EtlLookupJoinContract.validateConfig("JOIN", config)).getCode());
        }
    }

    @Test void joinOutputDefaultsToAllRightFieldsAndForcesLeftJoinNullability() {
        ArrayNode inner = EtlLookupJoinContract.outputFields("JOIN", joinConfig("INNER"), leftFields(), rightFields());
        assertEquals(Arrays.asList("id", "dept", "uid", "name"), names(inner));
        assertFalse(inner.get(3).get("nullable").booleanValue());
        ArrayNode left = EtlLookupJoinContract.outputFields("JOIN", joinConfig("LEFT"), leftFields(), rightFields());
        assertTrue(left.get(3).get("nullable").booleanValue());
    }

    @Test void joinOutputProjectionRenamesAndRejectsDuplicateNames() {
        ObjectNode config = joinConfig("LEFT");
        config.putArray("project").addObject().put("right", "name").put("as", "user_name");
        ArrayNode output = EtlLookupJoinContract.outputFields("JOIN", config, leftFields(), rightFields());
        assertEquals(Arrays.asList("id", "dept", "user_name"), names(output));
        assertTrue(output.get(2).get("nullable").booleanValue());

        ObjectNode duplicate = joinConfig("INNER");
        duplicate.putArray("project").addObject().put("right", "name").put("as", "dept");
        assertCode("ETL_JOIN_SCHEMA_CONFLICT", () ->
                EtlLookupJoinContract.outputFields("JOIN", duplicate, leftFields(), rightFields()));
        // Default projection of a same-named right field also conflicts until renamed.
        ObjectNode shared = joinConfig("INNER");
        ArrayNode rightShared = rightFields();
        rightShared.addObject().put("name", "dept").put("type", "STRING").put("nullable", true).put("maxLength", 20);
        assertCode("ETL_JOIN_SCHEMA_CONFLICT", () ->
                EtlLookupJoinContract.outputFields("JOIN", shared, leftFields(), rightShared));
    }

    @Test void joinSchemaRejectsMissingKeyFieldsAndIncompatibleKeyTypes() {
        ObjectNode config = joinConfig("INNER");
        assertCode("ETL_JOIN_SCHEMA_CONFLICT", () ->
                EtlLookupJoinContract.outputFields("JOIN", config, without(leftFields(), "id"), rightFields()));
        assertCode("ETL_JOIN_SCHEMA_CONFLICT", () ->
                EtlLookupJoinContract.outputFields("JOIN", config, leftFields(), without(rightFields(), "uid")));
        assertCode("ETL_JOIN_SCHEMA_CONFLICT", () ->
                EtlLookupJoinContract.outputFields("JOIN", config,
                        fields(field("id", "STRING", false)), rightFields()));
        assertCode("ETL_JOIN_SCHEMA_CONFLICT", () ->
                EtlLookupJoinContract.outputFields("JOIN", config,
                        fields(decimal("id", 10, 2)), fields(decimal("uid", 10, 3))));
        assertCode("ETL_JOIN_SCHEMA_CONFLICT", () ->
                EtlLookupJoinContract.outputFields("JOIN", config,
                        fields(binary("id")), fields(binary("uid"))));
        ObjectNode missingProjection = joinConfig("INNER");
        missingProjection.putArray("project").addObject().put("right", "missing").put("as", "x");
        assertCode("ETL_JOIN_INVALID", () ->
                EtlLookupJoinContract.outputFields("JOIN", missingProjection, leftFields(), rightFields()));
    }

    @Test void linearChainConfigStillRejectsBothNewKinds() {
        assertEquals("ETL_OPERATOR_UNAVAILABLE", assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlChainContract.config("LOOKUP", lookupConfig())).getCode());
        assertEquals("ETL_OPERATOR_UNAVAILABLE", assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlChainContract.config("JOIN", joinConfig("INNER"))).getCode());
    }

    // ---------- fixtures ----------

    private static ObjectNode lookupConfig() {
        ObjectNode config = JSON.createObjectNode();
        config.putArray("match").addObject().put("main", "id").put("lookup", "uid");
        ArrayNode project = config.putArray("project");
        project.addObject().put("lookup", "name").put("as", "user_name");
        project.addObject().put("lookup", "level").put("as", "user_level");
        config.put("onMissing", "NULL");
        return config;
    }

    private static ObjectNode joinConfig(String type) {
        ObjectNode config = JSON.createObjectNode().put("type", type);
        config.putArray("keys").addObject().put("left", "id").put("right", "uid");
        return config;
    }

    private static ArrayNode mainFields() {
        ArrayNode fields = JSON.createArrayNode();
        fields.addObject().put("name", "id").put("type", "INT64").put("nullable", false);
        fields.addObject().put("name", "name").put("type", "STRING").put("nullable", false).put("maxLength", 50);
        return fields;
    }

    private static ArrayNode lookupFields() {
        ArrayNode fields = JSON.createArrayNode();
        fields.addObject().put("name", "uid").put("type", "INT64").put("nullable", false);
        fields.addObject().put("name", "name").put("type", "STRING").put("nullable", true).put("maxLength", 100);
        fields.addObject().put("name", "level").put("type", "INT64").put("nullable", false);
        return fields;
    }

    private static ArrayNode leftFields() {
        ArrayNode fields = JSON.createArrayNode();
        fields.addObject().put("name", "id").put("type", "INT64").put("nullable", false);
        fields.addObject().put("name", "dept").put("type", "STRING").put("nullable", true).put("maxLength", 20);
        return fields;
    }

    private static ArrayNode rightFields() {
        ArrayNode fields = JSON.createArrayNode();
        fields.addObject().put("name", "uid").put("type", "INT64").put("nullable", false);
        fields.addObject().put("name", "name").put("type", "STRING").put("nullable", false).put("maxLength", 100);
        return fields;
    }

    private static ObjectNode field(String name, String type, boolean nullable) {
        return JSON.createObjectNode().put("name", name).put("type", type).put("nullable", nullable);
    }

    private static ObjectNode decimal(String name, int precision, int scale) {
        return JSON.createObjectNode().put("name", name).put("type", "DECIMAL").put("nullable", false)
                .put("precision", precision).put("scale", scale);
    }

    private static ObjectNode binary(String name) {
        return JSON.createObjectNode().put("name", name).put("type", "BINARY").put("nullable", false).put("maxLength", 16);
    }

    private static ArrayNode fields(ObjectNode... fields) {
        ArrayNode result = JSON.createArrayNode();
        for (ObjectNode field : fields) result.add(field);
        return result;
    }

    private static ArrayNode without(ArrayNode fields, String name) {
        ArrayNode result = JSON.createArrayNode();
        for (JsonNode field : fields) if (!name.equals(field.get("name").textValue())) result.add(field.deepCopy());
        return result;
    }

    private static List<String> names(ArrayNode fields) {
        List<String> names = new ArrayList<>();
        for (JsonNode field : fields) names.add(field.get("name").textValue());
        return names;
    }

    private static ObjectNode with(ObjectNode config, java.util.function.Consumer<ObjectNode> change) {
        ObjectNode copy = config.deepCopy();
        change.accept(copy);
        return copy;
    }

    private static void assertCode(String code, java.util.function.Supplier<ArrayNode> action) {
        assertEquals(code, assertThrows(EtlGraphContract.ContractException.class, action::get).getCode());
    }
}

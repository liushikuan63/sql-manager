package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.DecimalNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class EtlChainContractTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final JsonNodeFactory VALUES = JsonNodeFactory.instance;

    @Test
    void repeatedMapsRetainIdsAndReturnAnIsolatedCopyWithoutMutatingInput() {
        ObjectNode draft = chain("MAP", "MAP");
        ((ObjectNode) config(draft, "t0").withArray("mappings").get(0)).put("target", "renamed");
        ((ObjectNode) config(draft, "t1").withArray("mappings").get(0))
                .put("source", "renamed").put("target", "final_name");
        String before = draft.toString();
        ObjectNode validated = EtlChainContract.validate(draft);
        assertEquals(before, draft.toString());
        assertEquals(4, validated.withArray("nodes").size());
        assertEquals("renamed", config(validated, "t0").at("/mappings/0/target").asText());
        assertEquals("final_name", config(validated, "t1").at("/mappings/0/target").asText());
        assertNotSame(draft, validated);
        assertNotSame(config(draft, "source"), config(validated, "source"));
        ((ObjectNode) config(validated, "t0").withArray("mappings").get(0)).put("target", "changed");
        ((ObjectNode) config(validated, "source").withArray("fields").get(0)).put("nullable", true);
        ((ObjectNode) validated.withArray("edges").get(0)).put("target", "changed");
        config(validated, "sink").put("table", "changed");
        assertEquals(before, draft.toString());
        ((ObjectNode) config(draft, "t1").withArray("mappings").get(0)).put("target", "draft_only");
        assertEquals("final_name", config(validated, "t1").at("/mappings/0/target").asText());
    }

    @Test
    void unorderedNodesAndEdgesAreValidatedByReferencesNotArrayPosition() {
        ObjectNode draft = chain("MAP", "FILTER", "MAP", "TYPE_CAST", "NULL_POLICY");
        draft.set("nodes", reversed(draft.withArray("nodes")));
        draft.set("edges", reversed(draft.withArray("edges")));
        ObjectNode validated = EtlChainContract.validate(draft);
        assertEquals("sink", validated.at("/nodes/0/id").asText());
        assertEquals("source", validated.at("/nodes/6/id").asText());
        assertEquals(draft.get("edges"), validated.get("edges"));
        assertEquals(config(draft, "t0"), config(validated, "t0"));
        assertEquals(config(draft, "t2"), config(validated, "t2"));
    }

    @Test
    void allFourTransformKindsMayRepeatInTheSameChain() {
        ObjectNode draft = chain("MAP", "FILTER", "TYPE_CAST", "NULL_POLICY",
                "MAP", "FILTER", "TYPE_CAST", "NULL_POLICY");
        assertEquals(10, EtlChainContract.validate(draft).withArray("nodes").size());
    }

    @Test
    void protocolVersionMustBeAnIntegerExactlyTwo() {
        for (int version : new int[]{1, 3, Integer.MAX_VALUE}) {
            ObjectNode draft = chain("MAP");
            draft.put("protocolVersion", version);
            reject("ETL_PROTOCOL_UNSUPPORTED", draft);
        }
        for (JsonNode version : new JsonNode[]{VALUES.numberNode(0), VALUES.numberNode(-1),
                VALUES.numberNode(2.0), VALUES.textNode("2"), VALUES.booleanNode(true),
                VALUES.nullNode(), VALUES.numberNode(BigInteger.ONE.shiftLeft(80))}) {
            ObjectNode draft = chain("MAP");
            draft.set("protocolVersion", version);
            reject("ETL_INVALID_INTEGER", draft);
        }
        ObjectNode missing = chain("MAP");
        missing.remove("protocolVersion");
        reject("ETL_INVALID_INTEGER", missing);
    }

    @Test
    void rootRequiresOnlyTheThreeDeclaredKeysAndArrayShapes() {
        reject("ETL_OBJECT_REQUIRED", null);
        reject("ETL_OBJECT_REQUIRED", VALUES.nullNode());
        reject("ETL_OBJECT_REQUIRED", JSON.createArrayNode());
        reject("ETL_OBJECT_REQUIRED", VALUES.textNode("private"));
        ObjectNode extra = chain("MAP");
        extra.put("status", "SUCCEEDED");
        reject("ETL_UNKNOWN_FIELD", extra);
        for (String name : new String[]{"nodes", "edges"}) {
            ObjectNode missing = chain("MAP");
            missing.remove(name);
            reject("ETL_INVALID_ARRAY", missing);
            for (JsonNode value : new JsonNode[]{VALUES.nullNode(), JSON.createObjectNode(), VALUES.textNode("x")}) {
                ObjectNode draft = chain("MAP");
                draft.set(name, value);
                reject("ETL_INVALID_ARRAY", draft);
            }
        }
    }

    @Test
    void nodeAndConfigObjectsRejectUnknownOrMissingProperties() {
        ObjectNode extra = chain("MAP");
        node(extra, "t0").put("label", "private");
        reject("ETL_UNKNOWN_FIELD", extra);
        for (String name : new String[]{"id", "kind", "config"}) {
            ObjectNode draft = chain("MAP");
            node(draft, "t0").remove(name);
            reject("config".equals(name) ? "ETL_OBJECT_REQUIRED" : "ETL_INVALID_TEXT", draft);
        }
        for (String kind : new String[]{"MAP", "FILTER", "TYPE_CAST", "NULL_POLICY"}) {
            ObjectNode draft = chain(kind);
            config(draft, "t0").put("sql", "private");
            reject("ETL_UNKNOWN_FIELD", draft);
            node(draft, "t0").putNull("config");
            reject("ETL_OBJECT_REQUIRED", draft);
        }
        ObjectNode scalarNode = chain("MAP");
        scalarNode.withArray("nodes").set(1, VALUES.booleanNode(false));
        reject("ETL_OBJECT_REQUIRED", scalarNode);
    }

    @Test
    void onlyTheThreeSourcesJdbcSinkAndTheFourTransformsAreAvailable() {
        for (String kind : new String[]{"JOIN", "map", "SCRIPT", "SQL"}) {
            ObjectNode draft = chain("MAP");
            node(draft, "t0").put("kind", kind);
            reject("ETL_OPERATOR_UNAVAILABLE", draft);
        }
    }

    @Test
    void jdbcAndHttpSourcesUseTheirStrictExistingContracts() {
        ObjectNode jdbc = chain("MAP", "FILTER");
        ObjectNode jdbcNode = node(jdbc, "source");
        jdbcNode.put("kind", "JDBC_SOURCE").putObject("config")
                .put("dataSourceId", 1).put("schema", "public").put("table", "orders").put("whereCondition", "id >= 2");
        assertDoesNotThrow(() -> EtlChainContract.validate(jdbc));
        config(jdbc, "source").put("whereCondition", "1=1; DELETE FROM orders");
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlChainContract.validate(jdbc));
        config(jdbc, "source").put("whereCondition", "").put("sql", "SELECT private");
        reject("ETL_UNKNOWN_FIELD", jdbc);

        ObjectNode http = chain("MAP", "FILTER");
        ObjectNode original = config(http, "source").deepCopy();
        original.remove("assetId");
        original.put("url", "https://export.example/orders").put("maxBytes", 4096);
        node(http, "source").put("kind", "HTTP_SOURCE").set("config", original);
        assertDoesNotThrow(() -> EtlChainContract.validate(http));
        config(http, "source").put("headers", "private");
        reject("ETL_UNKNOWN_FIELD", http);
    }

    @Test
    void exactlyOneSourceAndJdbcSinkAreRequired() {
        for (String endpoint : new String[]{"source", "sink"}) {
            ObjectNode duplicate = chain("MAP", "MAP");
            ObjectNode original = node(duplicate, endpoint);
            node(duplicate, "t0").put("kind", original.path("kind").asText())
                    .set("config", original.get("config").deepCopy());
            reject("ETL_P2_LINEAR_GRAPH_REQUIRED", duplicate);
            ObjectNode missing = chain("MAP");
            node(missing, endpoint).put("kind", "MAP").set("config", mapConfig());
            reject("ETL_P2_LINEAR_GRAPH_REQUIRED", missing);
        }
    }

    @Test
    void transformCountIsOneThroughSixteenAndEdgesAreExactlyNodeCountMinusOne() {
        reject("ETL_INVALID_ARRAY", chain());
        String[] kinds = new String[16];
        Arrays.fill(kinds, "MAP");
        ObjectNode maximum = EtlChainContract.validate(chain(kinds));
        assertEquals(18, maximum.withArray("nodes").size());
        assertEquals(17, maximum.withArray("edges").size());
        kinds = new String[17];
        Arrays.fill(kinds, "MAP");
        reject("ETL_INVALID_ARRAY", chain(kinds));
        ObjectNode missingEdge = chain("MAP", "MAP");
        missingEdge.withArray("edges").remove(0);
        reject("ETL_INVALID_ARRAY", missingEdge);
        ObjectNode extraEdge = chain("MAP");
        edge(extraEdge.withArray("edges"), "extra", "source", "sink");
        reject("ETL_INVALID_ARRAY", extraEdge);
    }

    @Test
    void nodeEdgeAndReferenceIdsUseTheExistingPatternAndLength() {
        for (String id : new String[]{"_", "Node-9_name", "n" + repeat('a', 127)}) {
            ObjectNode draft = chain("MAP");
            rename(draft, "t0", id);
            ((ObjectNode) draft.withArray("edges").get(0)).put("id", id);
            EtlChainContract.validate(draft);
        }
        for (String id : new String[]{"0bad", "a:b", "a/b", "a b", "中文", "a\u0000"}) {
            ObjectNode badNode = chain("MAP");
            node(badNode, "t0").put("id", id);
            reject("ETL_INVALID_ID", badNode);
            ObjectNode badEdge = chain("MAP");
            ((ObjectNode) badEdge.withArray("edges").get(0)).put("id", id);
            reject("ETL_INVALID_ID", badEdge);
            ObjectNode badReference = chain("MAP");
            ((ObjectNode) badReference.withArray("edges").get(0)).put("target", id);
            reject("ETL_INVALID_ID", badReference);
        }
        for (String id : new String[]{"", " ", repeat('a', 129)}) {
            ObjectNode draft = chain("MAP");
            node(draft, "t0").put("id", id);
            reject("ETL_INVALID_TEXT", draft);
        }
    }

    @Test
    void duplicateNodeIdsAreNotOverwritten() {
        ObjectNode draft = chain("MAP", "MAP");
        node(draft, "t1").put("id", "t0");
        reject("ETL_DUPLICATE_NODE", draft);
    }

    @Test
    void edgesRequireKnownEndpointsAndOnlyTheDeclaredKeys() {
        for (String endpoint : new String[]{"source", "target"}) {
            ObjectNode unknown = chain("MAP");
            ((ObjectNode) unknown.withArray("edges").get(0)).put(endpoint, "missing");
            reject("ETL_UNKNOWN_NODE", unknown);
        }
        for (String key : new String[]{"id", "source", "target", "sourcePort", "targetPort"}) {
            ObjectNode missing = chain("MAP");
            ((ObjectNode) missing.withArray("edges").get(0)).remove(key);
            reject("ETL_INVALID_TEXT", missing);
        }
        ObjectNode extra = chain("MAP");
        ((ObjectNode) extra.withArray("edges").get(0)).put("condition", "private");
        reject("ETL_UNKNOWN_FIELD", extra);
        ObjectNode scalar = chain("MAP");
        scalar.withArray("edges").set(0, VALUES.textNode("private"));
        reject("ETL_OBJECT_REQUIRED", scalar);
    }

    @Test
    void edgeIdsAndConnectionsAreIndependentlyUnique() {
        ObjectNode ids = chain("MAP");
        ((ObjectNode) ids.withArray("edges").get(1)).put("id", "e0");
        reject("ETL_DUPLICATE_EDGE", ids);
        ObjectNode connections = chain("MAP");
        ObjectNode repeated = connections.withArray("edges").get(0).deepCopy();
        repeated.put("id", "different_id");
        connections.withArray("edges").set(1, repeated);
        reject("ETL_DUPLICATE_EDGE", connections);
    }

    @Test
    void onlyOutToInPortsAndCorrectEndpointDirectionsAreAllowed() {
        for (String[] pair : new String[][]{{"sourcePort", "OUT"}, {"sourcePort", "in"},
                {"targetPort", "out"}, {"targetPort", "IN"},
                {"source", "sink"}, {"target", "source"}}) {
            ObjectNode draft = chain("MAP");
            ((ObjectNode) draft.withArray("edges").get("target".equals(pair[0]) ? 1 : 0))
                    .put(pair[0], pair[1]);
            reject("ETL_INVALID_PORT", draft);
        }
    }

    @Test
    void selfLoopsAndDisconnectedTransformCyclesAreRejected() {
        ObjectNode self = chain("MAP");
        ((ObjectNode) self.withArray("edges").get(0)).put("source", "t0").put("target", "t0");
        reject("ETL_CYCLE", self);
        ObjectNode cycle = chain("MAP", "MAP");
        ArrayNode edges = cycle.putArray("edges");
        edge(edges, "a", "source", "sink");
        edge(edges, "b", "t0", "t1");
        edge(edges, "c", "t1", "t0");
        reject("ETL_CYCLE", cycle);
    }

    @Test
    void branchesMergesAndIsolatedTransformsAreRejected() {
        ObjectNode branch = chain("MAP", "MAP");
        ((ObjectNode) branch.withArray("edges").get(1)).put("source", "source");
        reject("ETL_INVALID_CARDINALITY", branch);
        ObjectNode merge = chain("MAP", "MAP");
        ((ObjectNode) merge.withArray("edges").get(1)).put("source", "t1").put("target", "t0");
        reject("ETL_INVALID_CARDINALITY", merge);
        ObjectNode isolated = chain("MAP", "MAP", "MAP");
        ArrayNode edges = isolated.putArray("edges");
        edge(edges, "a", "source", "t0");
        edge(edges, "b", "t0", "sink");
        edge(edges, "c", "source", "t1");
        edge(edges, "d", "t1", "sink");
        reject("ETL_INVALID_CARDINALITY", isolated);
    }

    @Test
    void fileSourcesReuseAllFormatsAndTheCompleteNineTypeSchema() {
        for (String format : new String[]{"CSV", "JSON_ARRAY", "NDJSON"}) {
            ObjectNode draft = chain("MAP");
            config(draft, "source").put("format", format).set("fields", nineTypes());
            ObjectNode result = EtlChainContract.validate(draft);
            assertEquals(9, config(result, "source").withArray("fields").size());
            assertEquals(config(draft, "source"), config(result, "source"));
        }
    }

    @Test
    void fileSourceConfigRejectsUnknownKeysMissingFieldsInvalidIdsAndFormats() {
        for (String key : new String[]{"path", "root", "url", "password", "dataSourceId", "whereCondition"}) {
            ObjectNode draft = chain("MAP");
            config(draft, "source").put(key, "private");
            reject("ETL_UNKNOWN_FIELD", draft);
        }
        for (String key : new String[]{"assetId", "format", "fields"}) {
            ObjectNode draft = chain("MAP");
            config(draft, "source").remove(key);
            reject("fields".equals(key) ? "ETL_INVALID_ARRAY" : "ETL_INVALID_TEXT", draft);
        }
        for (String id : new String[]{"../private", "00000000-0000-4000-8000-000000000001",
                "00000000-0000-8000-C000-000000000001"}) {
            ObjectNode draft = chain("MAP");
            config(draft, "source").put("assetId", id);
            reject("ETL_FILE_ID_INVALID", draft);
        }
        ObjectNode format = chain("MAP");
        config(format, "source").put("format", "json");
        reject("ETL_FILE_FORMAT_UNAVAILABLE", format);
    }

    @Test
    void fileAndTypeCastSchemasShareCountAndDuplicateNameLimits() {
        for (String id : new String[]{"source", "t0"}) {
            ObjectNode draft = chain("TYPE_CAST");
            ArrayNode fields = config(draft, id).putArray("fields");
            reject("ETL_INVALID_ARRAY", draft);
            for (int i = 0; i < 256; i++) fields.add(intField("column" + i));
            EtlChainContract.validate(draft);
            fields.add(intField("overflow"));
            reject("ETL_INVALID_ARRAY", draft);
            fields.removeAll();
            fields.add(intField("duplicate")).add(intField("duplicate"));
            reject("ETL_FILE_DUPLICATE_FIELD", draft);
        }
    }

    @Test
    void jdbcSinkDefaultsExactlyMatchProtocolOneAndAreIdempotent() {
        ObjectNode draft = chain("MAP");
        String before = draft.toString();
        ObjectNode validated = EtlChainContract.validate(draft);
        ObjectNode sink = config(validated, "sink");
        assertEquals(200, sink.path("batchSize").asInt());
        assertEquals(10000, sink.path("maxRows").asInt());
        assertEquals(300, sink.path("timeoutSeconds").asInt());
        assertEquals(65536, sink.path("maxValueBytes").asInt());
        assertEquals("INSERT", sink.path("writeMode").asText());
        ObjectNode protocolOne = draft.deepCopy();
        protocolOne.put("protocolVersion", 1);
        assertEquals(sink, config(EtlGraphContract.validate(protocolOne), "sink"));
        assertEquals(validated, EtlChainContract.validate(validated));
        assertEquals(before, draft.toString());
    }

    @Test
    void jdbcSinkAcceptsExactlyTheExistingInclusiveBoundsAndPreservesExplicitValues() {
        for (long[] limits : new long[][]{{1, 1, 1, 1, 1024},
                {Long.MAX_VALUE, 500, 100000, 600, 1048576}}) {
            ObjectNode draft = chain("MAP");
            ObjectNode sink = config(draft, "sink");
            sink.put("dataSourceId", limits[0]).put("batchSize", limits[1]).put("maxRows", limits[2])
                    .put("timeoutSeconds", limits[3]).put("maxValueBytes", limits[4]).put("writeMode", "INSERT");
            ObjectNode protocolOne = draft.deepCopy();
            protocolOne.put("protocolVersion", 1);
            assertEquals(sink, config(EtlChainContract.validate(draft), "sink"));
            assertEquals(config(EtlGraphContract.validate(protocolOne), "sink"),
                    config(EtlChainContract.validate(draft), "sink"));
        }
    }

    @Test
    void jdbcSinkRejectsOutOfRangeNullAndLossyNumbersLikeProtocolOne() {
        String[] names = {"dataSourceId", "batchSize", "maxRows", "timeoutSeconds", "maxValueBytes"};
        long[] minima = {1, 1, 1, 1, 1024};
        long[] maxima = {Long.MAX_VALUE, 500, 100000, 600, 1048576};
        for (int i = 0; i < names.length; i++) {
            List<JsonNode> invalid = new ArrayList<>(Arrays.asList(VALUES.numberNode(minima[i] - 1),
                    VALUES.numberNode(1.5), VALUES.textNode("1"), VALUES.nullNode(), VALUES.booleanNode(true),
                    VALUES.numberNode(BigInteger.ONE.shiftLeft(80))));
            if (maxima[i] != Long.MAX_VALUE) invalid.add(VALUES.numberNode(maxima[i] + 1));
            for (JsonNode value : invalid) {
                ObjectNode draft = chain("MAP");
                config(draft, "sink").set(names[i], value);
                rejectSinkLikeProtocolOne("ETL_INVALID_INTEGER", draft);
            }
        }
    }

    @Test
    void jdbcSinkRequiresExistingKeysAndAdmitsOnlyDeclaredWriteModes() {
        for (String key : new String[]{"dataSourceId", "schema", "table"}) {
            ObjectNode draft = chain("MAP");
            config(draft, "sink").remove(key);
            rejectSinkLikeProtocolOne("dataSourceId".equals(key) ? "ETL_ENVIRONMENT_BINDING_MISSING" : "ETL_INVALID_TEXT", draft);
        }
        for (String key : new String[]{"url", "password", "whereCondition", "upsertKeys"}) {
            ObjectNode draft = chain("MAP");
            config(draft, "sink").put(key, "private");
            rejectSinkLikeProtocolOne("ETL_UNKNOWN_FIELD", draft);
        }
        // EXP-13B: the protocol-two chain admits the two new modes; protocol one still rejects them.
        for (String mode : new String[]{"UPSERT", "DELETE_MARKED"}) {
            ObjectNode draft = chain("MAP");
            config(draft, "sink").put("writeMode", mode);
            EtlChainContract.validate(draft);
            ObjectNode protocolOne = draft.deepCopy();
            protocolOne.put("protocolVersion", 1);
            assertEquals("ETL_WRITE_MODE_UNAVAILABLE", assertThrows(EtlGraphContract.ContractException.class,
                    () -> EtlGraphContract.validate(protocolOne)).getCode());
        }
        for (String mode : new String[]{"insert", "DELETE", "MERGE"}) {
            ObjectNode draft = chain("MAP");
            config(draft, "sink").put("writeMode", mode);
            rejectSinkLikeProtocolOne("ETL_WRITE_MODE_UNAVAILABLE", draft);
        }
        ObjectNode nullMode = chain("MAP");
        config(nullMode, "sink").putNull("writeMode");
        rejectSinkLikeProtocolOne("ETL_INVALID_TEXT", nullMode);
    }

    @Test
    void columnAndSinkIdentifiersRetainQuotedUnicodeNamesButNotControlOrSurrogateCharacters() {
        ObjectNode quoted = chain("MAP");
        config(quoted, "sink").put("schema", "").put("table", "订单 \"line-items\"");
        ObjectNode mapping = (ObjectNode) config(quoted, "t0").withArray("mappings").get(0);
        mapping.put("source", "原列").put("target", "列 \"one\"");
        EtlChainContract.validate(quoted);
        for (String value : new String[]{"x\u0000", "x\n", "x\ud800"}) {
            ObjectNode draft = chain("MAP");
            config(draft, "sink").put("table", value);
            rejectSinkLikeProtocolOne("ETL_INVALID_IDENTIFIER", draft);
        }
        for (String value : new String[]{"", " ", repeat('a', 129)}) {
            ObjectNode draft = chain("MAP");
            config(draft, "sink").put("table", value);
            rejectSinkLikeProtocolOne("ETL_INVALID_TEXT", draft);
        }
    }

    @Test
    void mapMappingsHaveInclusiveCountBoundsAndUniqueTargetsButMayReuseSources() {
        ObjectNode draft = chain("MAP");
        ArrayNode mappings = config(draft, "t0").putArray("mappings");
        reject("ETL_INVALID_ARRAY", draft);
        for (int i = 0; i < 256; i++) mappings.addObject().put("source", "id").put("target", "column" + i);
        EtlChainContract.validate(draft);
        mappings.addObject().put("source", "id").put("target", "overflow");
        reject("ETL_INVALID_ARRAY", draft);
        mappings.remove(256);
        ((ObjectNode) mappings.get(1)).put("target", "column0");
        reject("ETL_DUPLICATE_MAPPING", draft);
    }

    @Test
    void mapItemsRequireOnlySourceAndTargetIdentifiers() {
        for (String key : new String[]{"source", "target"}) {
            ObjectNode missing = chain("MAP");
            ((ObjectNode) config(missing, "t0").withArray("mappings").get(0)).remove(key);
            reject("ETL_INVALID_TEXT", missing);
            for (String value : new String[]{"", " ", repeat('a', 129), "x\u0000", "x\ud800"}) {
                ObjectNode draft = chain("MAP");
                ((ObjectNode) config(draft, "t0").withArray("mappings").get(0)).put(key, value);
                reject(value.indexOf('\u0000') >= 0 || value.indexOf('\ud800') >= 0
                        ? "ETL_INVALID_IDENTIFIER" : "ETL_INVALID_TEXT", draft);
            }
        }
        ObjectNode extra = chain("MAP");
        ((ObjectNode) config(extra, "t0").withArray("mappings").get(0)).put("expression", "private");
        reject("ETL_UNKNOWN_FIELD", extra);
        ObjectNode scalar = chain("MAP");
        config(scalar, "t0").withArray("mappings").set(0, VALUES.textNode("private"));
        reject("ETL_OBJECT_REQUIRED", scalar);
    }

    @Test
    void typeCastAcceptsAllNineCompleteDeclarationsWithoutInferringColumnExistenceOrNullability() {
        ObjectNode draft = chain("TYPE_CAST");
        config(draft, "t0").set("fields", nineTypes());
        ObjectNode before = draft.deepCopy();
        ObjectNode validated = EtlChainContract.validate(draft);
        assertEquals(9, config(validated, "t0").withArray("fields").size());
        assertEquals(config(before, "t0"), config(validated, "t0"));
        assertEquals(before, draft);
    }

    @Test
    void fileAndTypeCastDeclarationsRejectMissingUnknownAndTypeInappropriateKeys() {
        for (String id : new String[]{"source", "t0"}) {
            for (String key : new String[]{"name", "type", "nullable"}) {
                ObjectNode draft = chain("TYPE_CAST");
                firstField(draft, id).remove(key);
                reject("nullable".equals(key) ? "ETL_FILE_SCHEMA_INVALID" : "ETL_INVALID_TEXT", draft);
            }
            for (String key : new String[]{"precision", "scale", "maxLength", "fractionalSecondPrecision", "defaultValue"}) {
                ObjectNode draft = chain("TYPE_CAST");
                firstField(draft, id).put(key, 1);
                reject("ETL_UNKNOWN_FIELD", draft);
            }
            ObjectNode draft = chain("TYPE_CAST");
            firstField(draft, id).put("nullable", "false");
            reject("ETL_FILE_SCHEMA_INVALID", draft);
            firstField(draft, id).put("nullable", false).put("type", "INTEGER");
            reject("ETL_FILE_TYPE_UNAVAILABLE", draft);
        }
    }

    @Test
    void fileAndTypeCastDeclarationsEnforceAllTypeSpecificBoundsAndRequiredAttributes() {
        for (String id : new String[]{"source", "t0"}) {
            for (String type : new String[]{"DECIMAL", "STRING", "BINARY", "TIME", "LOCAL_DATETIME", "INSTANT"}) {
                ObjectNode draft = chain("TYPE_CAST");
                ObjectNode field = firstField(draft, id);
                field.put("type", type);
                reject("ETL_INVALID_INTEGER", draft);
                if ("DECIMAL".equals(type)) {
                    field.put("precision", 1).put("scale", 0);
                    EtlChainContract.validate(draft);
                    field.put("precision", 1000).put("scale", 1000);
                    EtlChainContract.validate(draft);
                    for (int precision : new int[]{0, 1001}) {
                        field.put("precision", precision);
                        reject("ETL_INVALID_INTEGER", draft);
                    }
                    field.put("precision", 2);
                    for (int scale : new int[]{-1, 3}) {
                        field.put("scale", scale);
                        reject("ETL_INVALID_INTEGER", draft);
                    }
                } else {
                    String attribute = "STRING".equals(type) || "BINARY".equals(type)
                            ? "maxLength" : "fractionalSecondPrecision";
                    int minimum = "maxLength".equals(attribute) ? 1 : 0;
                    int maximum = "maxLength".equals(attribute) ? 1048576 : 9;
                    field.put(attribute, minimum);
                    EtlChainContract.validate(draft);
                    field.put(attribute, maximum);
                    EtlChainContract.validate(draft);
                    field.put(attribute, minimum - 1);
                    reject("ETL_INVALID_INTEGER", draft);
                    field.put(attribute, maximum + 1);
                    reject("ETL_INVALID_INTEGER", draft);
                    field.put(attribute, "1");
                    reject("ETL_INVALID_INTEGER", draft);
                }
            }
        }
    }

    @Test
    void nullPoliciesAcceptFailAndUnparsedScalarDefaultsWithoutSchemaInference() {
        ObjectNode draft = chain("NULL_POLICY");
        ArrayNode fields = config(draft, "t0").withArray("fields");
        JsonNode[] values = {VALUES.textNode("not-a-typed-date"), VALUES.booleanNode(false),
                VALUES.numberNode(-1), DecimalNode.valueOf(new BigDecimal("1.2300"))};
        for (int i = 0; i < values.length; i++) {
            fields.addObject().put("name", "unknown_column" + i).put("action", "DEFAULT").set("value", values[i]);
        }
        assertEquals(fields, config(EtlChainContract.validate(draft), "t0").get("fields"));
    }

    @Test
    void failPoliciesForbidValueEvenWhenItIsExplicitlyNull() {
        for (JsonNode value : new JsonNode[]{VALUES.nullNode(), VALUES.textNode(""), VALUES.numberNode(0),
                VALUES.booleanNode(false), JSON.createArrayNode(), JSON.createObjectNode()}) {
            ObjectNode draft = chain("NULL_POLICY");
            firstField(draft, "t0").set("value", value);
            reject("ETL_NULL_VALUE_FORBIDDEN", draft);
        }
    }

    @Test
    void defaultPoliciesRequireAnExplicitNonNullScalarValue() {
        ObjectNode missing = chain("NULL_POLICY");
        firstField(missing, "t0").put("action", "DEFAULT");
        reject("ETL_INVALID_LITERAL", missing);
        for (JsonNode value : new JsonNode[]{VALUES.nullNode(), JSON.createArrayNode(), JSON.createObjectNode()}) {
            reject("ETL_INVALID_LITERAL", withLiteral("NULL_POLICY", value));
        }
    }

    @Test
    void nullPoliciesEnforceActionsUniqueNamesExactKeysAndCountBounds() {
        for (String action : new String[]{"DROP", "default", "fail", "IGNORE"}) {
            ObjectNode draft = chain("NULL_POLICY");
            firstField(draft, "t0").put("action", action);
            reject("ETL_NULL_ACTION_UNAVAILABLE", draft);
        }
        for (String key : new String[]{"name", "action"}) {
            ObjectNode draft = chain("NULL_POLICY");
            firstField(draft, "t0").remove(key);
            reject("ETL_INVALID_TEXT", draft);
        }
        ObjectNode extra = chain("NULL_POLICY");
        firstField(extra, "t0").put("expression", "private");
        reject("ETL_UNKNOWN_FIELD", extra);
        ObjectNode duplicate = chain("NULL_POLICY");
        config(duplicate, "t0").withArray("fields").add(firstField(duplicate, "t0").deepCopy());
        reject("ETL_DUPLICATE_NULL_POLICY", duplicate);
        ObjectNode draft = chain("NULL_POLICY");
        ArrayNode fields = config(draft, "t0").putArray("fields");
        reject("ETL_INVALID_ARRAY", draft);
        for (int i = 0; i < 256; i++) fields.addObject().put("name", "column" + i).put("action", "FAIL");
        EtlChainContract.validate(draft);
        fields.addObject().put("name", "overflow").put("action", "FAIL");
        reject("ETL_INVALID_ARRAY", draft);
    }

    @Test
    void filtersSupportExactlyTheDeclaredBooleanNullAndComparisonForms() {
        for (String op : new String[]{"IS_NULL", "IS_NOT_NULL"}) {
            EtlChainContract.validate(withPredicate(nullCheck(op)));
        }
        for (String op : new String[]{"EQ", "NE", "LT", "LE", "GT", "GE"}) {
            ObjectNode comparison = nullCheck(op);
            comparison.put("value", "unparsed");
            EtlChainContract.validate(withPredicate(comparison));
        }
        for (String op : new String[]{"AND", "OR"}) {
            ObjectNode group = JSON.createObjectNode().put("op", op);
            group.putArray("args").add(nullCheck("IS_NULL")).add(nullCheck("IS_NOT_NULL"));
            EtlChainContract.validate(withPredicate(group));
        }
        ObjectNode not = JSON.createObjectNode().put("op", "NOT");
        not.set("arg", nullCheck("IS_NULL"));
        EtlChainContract.validate(withPredicate(not));
    }

    @Test
    void filtersRejectUnknownOperatorsAndKeysIncludingNestedAndWrongFormKeys() {
        for (String op : new String[]{"SQL", "SCRIPT", "REGEX", "FUNCTION", "LIKE", "and"}) {
            reject("ETL_FILTER_OPERATOR_UNAVAILABLE", withPredicate(nullCheck(op)));
        }
        String[][] extras = {{"IS_NULL", "value"}, {"IS_NOT_NULL", "arg"}, {"EQ", "args"},
                {"AND", "field"}, {"OR", "arg"}, {"NOT", "args"}};
        for (String[] extra : extras) {
            ObjectNode predicate = JSON.createObjectNode().put("op", extra[0]);
            predicate.put(extra[1], "private");
            reject("ETL_UNKNOWN_FIELD", withPredicate(predicate));
        }
        ObjectNode nested = JSON.createObjectNode().put("op", "NOT");
        nested.set("arg", nullCheck("IS_NULL").put("sql", "private"));
        reject("ETL_UNKNOWN_FIELD", withPredicate(nested));
        ObjectNode noOp = JSON.createObjectNode().put("field", "id");
        reject("ETL_INVALID_TEXT", withPredicate(noOp));
    }

    @Test
    void filterGroupsRequireTwoThroughSixteenArgsAndNotRequiresOneObjectArg() {
        for (String op : new String[]{"AND", "OR"}) {
            for (int count : new int[]{0, 1, 2, 16, 17}) {
                ObjectNode group = JSON.createObjectNode().put("op", op);
                ArrayNode args = group.putArray("args");
                for (int i = 0; i < count; i++) args.add(nullCheck("IS_NULL"));
                if (count >= 2 && count <= 16) EtlChainContract.validate(withPredicate(group));
                else reject("ETL_INVALID_ARRAY", withPredicate(group));
            }
            reject("ETL_INVALID_ARRAY", withPredicate(JSON.createObjectNode().put("op", op)));
            ObjectNode wrong = JSON.createObjectNode().put("op", op);
            wrong.putObject("args");
            reject("ETL_INVALID_ARRAY", withPredicate(wrong));
        }
        reject("ETL_OBJECT_REQUIRED", withPredicate(JSON.createObjectNode().put("op", "NOT")));
        ObjectNode nullArg = JSON.createObjectNode().put("op", "NOT").putNull("arg");
        reject("ETL_OBJECT_REQUIRED", withPredicate(nullArg));
        ObjectNode arrayArg = JSON.createObjectNode().put("op", "NOT");
        arrayArg.putArray("arg").add(nullCheck("IS_NULL"));
        reject("ETL_OBJECT_REQUIRED", withPredicate(arrayArg));
        ObjectNode draft = chain("FILTER");
        config(draft, "t0").remove("predicate");
        reject("ETL_OBJECT_REQUIRED", draft);
    }

    @Test
    void filterFieldsAndNullPolicyNamesUseTheExistingIdentifierValidation() {
        for (String value : new String[]{"", " ", repeat('a', 129), "x\u0000", "x\ud800"}) {
            String code = value.indexOf('\u0000') >= 0 || value.indexOf('\ud800') >= 0
                    ? "ETL_INVALID_IDENTIFIER" : "ETL_INVALID_TEXT";
            reject(code, withPredicate(nullCheck("IS_NULL").put("field", value)));
            ObjectNode policy = chain("NULL_POLICY");
            firstField(policy, "t0").put("name", value);
            reject(code, policy);
        }
        ObjectNode missingField = nullCheck("IS_NULL");
        missingField.remove("field");
        reject("ETL_INVALID_TEXT", withPredicate(missingField));
        ObjectNode missingValue = nullCheck("EQ");
        reject("ETL_INVALID_LITERAL", withPredicate(missingValue));
    }

    @Test
    void filterDepthBudgetIncludesTheRootAndLeaf() {
        EtlChainContract.validate(withPredicate(nestedNot(7)));
        reject("ETL_FILTER_DEPTH", withPredicate(nestedNot(8)));
        ObjectNode siblings = JSON.createObjectNode().put("op", "AND");
        siblings.putArray("args").add(nestedNot(6)).add(nestedNot(6));
        EtlChainContract.validate(withPredicate(siblings));
        ((ArrayNode) siblings.get("args")).set(1, nestedNot(7));
        reject("ETL_FILTER_DEPTH", withPredicate(siblings));
    }

    @Test
    void filterNodeBudgetIsSharedAcrossAllSiblingBranches() {
        EtlChainContract.validate(withPredicate(widePredicate(127)));
        EtlChainContract.validate(withPredicate(widePredicate(128)));
        reject("ETL_FILTER_NODES", withPredicate(widePredicate(129)));
    }

    @Test
    void filterBudgetIsPerPredicateAndResetsBetweenValidations() {
        ObjectNode draft = chain("FILTER", "FILTER");
        config(draft, "t0").set("predicate", widePredicate(128));
        config(draft, "t1").set("predicate", widePredicate(128));
        EtlChainContract.validate(draft);
        reject("ETL_FILTER_NODES", withPredicate(widePredicate(129)));
        EtlChainContract.validate(draft);
    }

    @Test
    void filterAndDefaultLiteralStringsHaveAnInclusive4096CharacterLimit() {
        for (String kind : new String[]{"FILTER", "NULL_POLICY"}) {
            EtlChainContract.validate(withLiteral(kind, VALUES.textNode("")));
            EtlChainContract.validate(withLiteral(kind, VALUES.textNode(repeat('a', 4096))));
            reject("ETL_STRING_TOO_LONG", withLiteral(kind, VALUES.textNode(repeat('a', 4097))));
        }
    }

    @Test
    void filterAndDefaultLiteralsRejectNullContainersBinaryPojoAndMissingNodes() {
        JsonNode[] values = {VALUES.nullNode(), JSON.createObjectNode(), JSON.createArrayNode(),
                VALUES.binaryNode(new byte[]{1, 2}), VALUES.pojoNode("private"), MissingNode.getInstance()};
        for (String kind : new String[]{"FILTER", "NULL_POLICY"}) {
            for (JsonNode value : values) reject("ETL_INVALID_LITERAL", withLiteral(kind, value));
            EtlChainContract.validate(withLiteral(kind, VALUES.booleanNode(false)));
            EtlChainContract.validate(withLiteral(kind, VALUES.booleanNode(true)));
            EtlChainContract.validate(withLiteral(kind, VALUES.numberNode(0)));
        }
    }

    @Test
    void filterAndDefaultLiteralsRejectNonFiniteFloatsButPreserveExactLargeNumbers() {
        JsonNode[] nonFinite = {VALUES.numberNode(Double.NaN), VALUES.numberNode(Double.POSITIVE_INFINITY),
                VALUES.numberNode(Double.NEGATIVE_INFINITY), VALUES.numberNode(Float.NaN),
                VALUES.numberNode(Float.POSITIVE_INFINITY), VALUES.numberNode(Float.NEGATIVE_INFINITY)};
        JsonNode[] finite = {VALUES.numberNode(1.5), VALUES.numberNode(-2.5f),
                VALUES.numberNode(new BigInteger("92233720368547758081234567890")),
                DecimalNode.valueOf(new BigDecimal("12345678901234567890.123456789012345678900")),
                DecimalNode.valueOf(new BigDecimal("1E+10000"))};
        for (String kind : new String[]{"FILTER", "NULL_POLICY"}) {
            for (JsonNode value : nonFinite) reject("ETL_INVALID_LITERAL", withLiteral(kind, value));
            for (JsonNode value : finite) {
                ObjectNode validated = EtlChainContract.validate(withLiteral(kind, value));
                String pointer = "FILTER".equals(kind) ? "/predicate/value" : "/fields/0/value";
                assertEquals(value, config(validated, "t0").at(pointer));
            }
        }
    }

    @Test
    void canonicalResultSortsObjectKeysButPreservesNodeAndEdgeArrayOrder() {
        ObjectNode draft = chain("FILTER", "MAP");
        ObjectNode validated = EtlChainContract.validate(draft);
        List<String> keys = new ArrayList<>();
        validated.fieldNames().forEachRemaining(keys::add);
        assertEquals(Arrays.asList("edges", "nodes", "protocolVersion"), keys);
        keys.clear();
        node(validated, "t0").fieldNames().forEachRemaining(keys::add);
        assertEquals(Arrays.asList("config", "id", "kind"), keys);
        assertEquals("source", validated.at("/nodes/0/id").asText());
        assertEquals("t0", validated.at("/nodes/1/id").asText());
        assertEquals("t1", validated.at("/nodes/2/id").asText());
        assertEquals("sink", validated.at("/nodes/3/id").asText());
        assertEquals(draft.get("edges"), validated.get("edges"));
        assertEquals(validated.toString(), EtlChainContract.validate(validated).toString());
    }

    @Test
    void rejectionMessagesExposeOnlyFixedCodesNotKeysConstantsOrUrls() {
        ObjectNode unknownKey = chain("MAP");
        config(unknownKey, "source").put("private_field_name", "https://synthetic.invalid/private");
        reject("ETL_UNKNOWN_FIELD", unknownKey);
        ObjectNode privateConstant = nullCheck("EQ");
        privateConstant.putObject("value").put("private_field_name", "https://synthetic.invalid/private");
        reject("ETL_INVALID_LITERAL", withPredicate(privateConstant));
        ObjectNode privateId = chain("MAP");
        node(privateId, "t0").put("id", "https://synthetic.invalid/private");
        reject("ETL_INVALID_ID", privateId);
    }

    @Test
    void protocolOneRemainsASeparateThreeNodeContract() {
        ObjectNode versionTwo = chain("MAP");
        assertEquals(2, EtlChainContract.PROTOCOL_VERSION);
        assertEquals(1, EtlGraphContract.PROTOCOL_VERSION);
        assertEquals(EtlChainContract.validate(versionTwo), EtlGraphContract.validate(versionTwo));
        ObjectNode versionOne = chain("MAP");
        versionOne.put("protocolVersion", 1);
        EtlGraphContract.validate(versionOne);
        reject("ETL_PROTOCOL_UNSUPPORTED", versionOne);
        ObjectNode longVersionOne = chain("MAP", "MAP");
        longVersionOne.put("protocolVersion", 1);
        assertEquals("ETL_INVALID_ARRAY", assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlGraphContract.validate(longVersionOne)).getCode());
    }

    private static ObjectNode chain(String... transforms) {
        ObjectNode graph = JSON.createObjectNode().put("protocolVersion", 2);
        ArrayNode nodes = graph.putArray("nodes");
        nodes.addObject().put("id", "source").put("kind", "FILE_SOURCE").putObject("config")
                .put("assetId", "00000000-0000-8000-8000-000000000001").put("format", "CSV")
                .putArray("fields").add(intField("id"));
        ArrayNode edges = graph.putArray("edges");
        String previous = "source";
        for (int i = 0; i < transforms.length; i++) {
            String id = "t" + i;
            ObjectNode config = nodes.addObject().put("id", id).put("kind", transforms[i]).putObject("config");
            switch (transforms[i]) {
                case "MAP":
                    config.setAll(mapConfig());
                    break;
                case "FILTER":
                    config.set("predicate", nullCheck("IS_NULL"));
                    break;
                case "TYPE_CAST":
                    config.putArray("fields").add(intField("id"));
                    break;
                case "NULL_POLICY":
                    config.putArray("fields").addObject().put("name", "id").put("action", "FAIL");
                    break;
                default:
                    throw new AssertionError("Unsupported test transform");
            }
            edge(edges, "e" + i, previous, id);
            previous = id;
        }
        nodes.addObject().put("id", "sink").put("kind", "JDBC_SINK").putObject("config")
                .put("dataSourceId", 2).put("schema", "public").put("table", "orders_copy");
        edge(edges, "e" + transforms.length, previous, "sink");
        return graph;
    }

    private static ObjectNode mapConfig() {
        ObjectNode config = JSON.createObjectNode();
        config.putArray("mappings").addObject().put("source", "id").put("target", "id");
        return config;
    }

    private static ObjectNode intField(String name) {
        return JSON.createObjectNode().put("name", name).put("type", "INT64").put("nullable", false);
    }

    private static ArrayNode nineTypes() {
        ArrayNode fields = JSON.createArrayNode();
        for (String type : new String[]{"BOOLEAN", "INT64", "DATE"}) {
            fields.addObject().put("name", type).put("type", type).put("nullable", true);
        }
        fields.addObject().put("name", "amount").put("type", "DECIMAL").put("nullable", false)
                .put("precision", 1000).put("scale", 1000);
        fields.addObject().put("name", "title").put("type", "STRING").put("nullable", true).put("maxLength", 1048576);
        fields.addObject().put("name", "payload").put("type", "BINARY").put("nullable", true).put("maxLength", 1);
        for (String type : new String[]{"TIME", "LOCAL_DATETIME", "INSTANT"}) {
            fields.addObject().put("name", type).put("type", type).put("nullable", false).put("fractionalSecondPrecision", 9);
        }
        return fields;
    }

    private static ObjectNode node(ObjectNode graph, String id) {
        for (JsonNode node : graph.withArray("nodes")) {
            if (id.equals(node.path("id").asText())) return (ObjectNode) node;
        }
        throw new AssertionError("Missing test node");
    }

    private static ObjectNode config(ObjectNode graph, String id) {
        return (ObjectNode) node(graph, id).get("config");
    }

    private static ObjectNode firstField(ObjectNode graph, String id) {
        return (ObjectNode) config(graph, id).withArray("fields").get(0);
    }

    private static void edge(ArrayNode edges, String id, String source, String target) {
        edges.addObject().put("id", id).put("source", source).put("sourcePort", "out")
                .put("target", target).put("targetPort", "in");
    }

    private static void rename(ObjectNode graph, String oldId, String newId) {
        node(graph, oldId).put("id", newId);
        for (JsonNode edge : graph.withArray("edges")) {
            if (oldId.equals(edge.path("source").asText())) ((ObjectNode) edge).put("source", newId);
            if (oldId.equals(edge.path("target").asText())) ((ObjectNode) edge).put("target", newId);
        }
    }

    private static ArrayNode reversed(ArrayNode input) {
        ArrayNode output = JSON.createArrayNode();
        for (int i = input.size() - 1; i >= 0; i--) output.add(input.get(i));
        return output;
    }

    private static ObjectNode nullCheck(String op) {
        return JSON.createObjectNode().put("op", op).put("field", "id");
    }

    private static ObjectNode withPredicate(JsonNode predicate) {
        ObjectNode graph = chain("FILTER");
        config(graph, "t0").set("predicate", predicate);
        return graph;
    }

    private static ObjectNode withLiteral(String kind, JsonNode value) {
        ObjectNode graph = chain(kind);
        if ("FILTER".equals(kind)) {
            ObjectNode predicate = nullCheck("EQ");
            predicate.set("value", value);
            config(graph, "t0").set("predicate", predicate);
        } else {
            firstField(graph, "t0").put("action", "DEFAULT").set("value", value);
        }
        return graph;
    }

    private static ObjectNode nestedNot(int wrappers) {
        ObjectNode result = nullCheck("IS_NULL");
        for (int i = 0; i < wrappers; i++) {
            ObjectNode parent = JSON.createObjectNode().put("op", "NOT");
            parent.set("arg", result);
            result = parent;
        }
        return result;
    }

    private static ObjectNode widePredicate(int totalNodes) {
        ObjectNode root = JSON.createObjectNode().put("op", "AND");
        ArrayNode groups = root.putArray("args");
        // 1 root + 8 group nodes + (8 * 14) leaves = 121 AST nodes, all at depth <= 3.
        int extraLeaves = totalNodes - 121;
        for (int i = 0; i < 8; i++) {
            ObjectNode group = groups.addObject().put("op", "OR");
            ArrayNode args = group.putArray("args");
            int extra = Math.min(2, extraLeaves);
            extraLeaves -= extra;
            for (int j = 0; j < 14 + extra; j++) args.add(nullCheck("IS_NULL"));
        }
        assertEquals(0, extraLeaves);
        return root;
    }

    private static void rejectSinkLikeProtocolOne(String code, ObjectNode graph) {
        reject(code, graph);
        ObjectNode protocolOne = graph.deepCopy();
        protocolOne.put("protocolVersion", 1);
        assertEquals(code, assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlGraphContract.validate(protocolOne)).getCode());
    }

    private static void reject(String code, JsonNode definition) {
        EtlGraphContract.ContractException failure = assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlChainContract.validate(definition));
        assertEquals(code, failure.getCode());
        assertEquals(code, failure.getMessage());
        assertTrue(failure.getMessage().matches("ETL_[A-Z0-9_]+"));
        assertNull(failure.getCause());
    }

    private static String repeat(char value, int count) {
        char[] chars = new char[count];
        Arrays.fill(chars, value);
        return new String(chars);
    }
}

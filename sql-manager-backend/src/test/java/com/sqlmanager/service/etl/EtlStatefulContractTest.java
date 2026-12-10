package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** EXP-09 config contracts for the three stateful operator kinds. No worker is launched. */
class EtlStatefulContractTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final JsonNodeFactory VALUES = JsonNodeFactory.instance;
    private static final String ASSET = "80000000-0000-8000-8000-000000000001";

    @Test
    void validSortDedupAndGroupByConfigurationsAreAcceptedAndEchoedUnchanged() {
        for (String kind : Arrays.asList("SORT", "DEDUP", "GROUP_BY")) {
            ObjectNode draft = chain("JDBC_SINK", kind);
            ObjectNode before = draft.deepCopy();
            ObjectNode validated = EtlChainContract.validate(draft);
            assertEquals(before, draft);
            assertEquals(config(before, "t0"), config(validated, "t0"));
        }
        // Explicit budgets at both inclusive bounds stay untouched.
        ObjectNode bounded = chain("JDBC_SINK", "SORT");
        ObjectNode sort = config(bounded, "t0");
        sort.put("maxRows", 100000).put("maxBufferBytes", 67108864);
        assertEquals(sort, config(EtlChainContract.validate(bounded), "t0"));
        sort.put("maxRows", 1).put("maxBufferBytes", 1024);
        assertEquals(sort, config(EtlChainContract.validate(bounded), "t0"));

        ObjectNode grouped = chain("JDBC_SINK", "GROUP_BY");
        config(grouped, "t0").put("maxGroups", 100000).put("maxStateBytes", 67108864);
        assertEquals(config(grouped, "t0"), config(EtlChainContract.validate(grouped), "t0"));
        config(grouped, "t0").put("maxGroups", 1).put("maxStateBytes", 1024);
        assertEquals(config(grouped, "t0"), config(EtlChainContract.validate(grouped), "t0"));
    }

    @Test
    void sortKeysRequireFieldDirectionAndNullsAndRejectUnknownKeys() {
        for (String key : Arrays.asList("field", "direction", "nulls")) {
            ObjectNode draft = chain("JDBC_SINK", "SORT");
            ((ObjectNode) config(draft, "t0").withArray("keys").get(0)).remove(key);
            reject("ETL_INVALID_TEXT", draft);
        }
        ObjectNode extra = chain("JDBC_SINK", "SORT");
        ((ObjectNode) config(extra, "t0").withArray("keys").get(0)).put("collation", "private");
        reject("ETL_UNKNOWN_FIELD", extra);
        ObjectNode configExtra = chain("JDBC_SINK", "SORT");
        config(configExtra, "t0").put("sql", "private");
        reject("ETL_UNKNOWN_FIELD", configExtra);
        for (String direction : Arrays.asList("asc", "UP", "ASCENDING")) {
            ObjectNode draft = chain("JDBC_SINK", "SORT");
            ((ObjectNode) config(draft, "t0").withArray("keys").get(0)).put("direction", direction);
            reject("ETL_OPERATOR_UNAVAILABLE", draft);
        }
        for (String nulls : Arrays.asList("first", "MIDDLE", "NULLS_FIRST")) {
            ObjectNode draft = chain("JDBC_SINK", "SORT");
            ((ObjectNode) config(draft, "t0").withArray("keys").get(0)).put("nulls", nulls);
            reject("ETL_OPERATOR_UNAVAILABLE", draft);
        }
    }

    @Test
    void sortAndDedupKeysAreOneThroughEightAndUnique() {
        for (String kind : Arrays.asList("SORT", "DEDUP")) {
            ObjectNode empty = chain("JDBC_SINK", kind);
            config(empty, "t0").putArray("keys");
            reject("ETL_INVALID_ARRAY", empty);

            ObjectNode eight = chain("JDBC_SINK", kind);
            ArrayNode keys = config(eight, "t0").putArray("keys");
            for (int i = 0; i < 8; i++) keys.add(key(kind, "k" + i));
            assertEquals(8, config(EtlChainContract.validate(eight), "t0").withArray("keys").size());

            ObjectNode nine = eight.deepCopy();
            config(nine, "t0").withArray("keys").add(key(kind, "k8"));
            reject("ETL_INVALID_ARRAY", nine);

            ObjectNode duplicate = chain("JDBC_SINK", kind);
            ArrayNode repeated = config(duplicate, "t0").putArray("keys");
            repeated.add(key(kind, "id")).add(key(kind, "id"));
            reject("ETL_CHAIN_SCHEMA_INVALID", duplicate);

            ObjectNode scalar = chain("JDBC_SINK", kind);
            config(scalar, "t0").putArray("keys").add("SORT".equals(kind) ? VALUES.textNode("id") : VALUES.numberNode(1));
            reject("SORT".equals(kind) ? "ETL_OBJECT_REQUIRED" : "ETL_INVALID_TEXT", scalar);
        }
    }

    @Test
    void dedupKeepsOnlyFirstAndRejectsEveryOtherKeepValue() {
        ObjectNode valid = chain("JDBC_SINK", "DEDUP");
        assertEquals("FIRST", config(valid, "t0").path("keep").asText());
        EtlChainContract.validate(valid);
        for (String keep : Arrays.asList("LAST", "last", "ALL", "NONE")) {
            ObjectNode draft = chain("JDBC_SINK", "DEDUP");
            config(draft, "t0").put("keep", keep);
            reject("ETL_OPERATOR_UNAVAILABLE", draft);
        }
        ObjectNode missing = chain("JDBC_SINK", "DEDUP");
        config(missing, "t0").remove("keep");
        reject("ETL_INVALID_TEXT", missing);
        ObjectNode extra = chain("JDBC_SINK", "DEDUP");
        config(extra, "t0").put("keepLast", true);
        reject("ETL_UNKNOWN_FIELD", extra);
    }

    @Test
    void groupByAcceptsAnEmptyGlobalAggregationAndUpToEightUniqueFields() {
        ObjectNode global = chain("JDBC_SINK", "GROUP_BY");
        config(global, "t0").putArray("groupBy");
        EtlChainContract.validate(global);

        ObjectNode eight = chain("JDBC_SINK", "GROUP_BY");
        ArrayNode groups = config(eight, "t0").putArray("groupBy");
        for (int i = 0; i < 8; i++) groups.add("g" + i);
        EtlChainContract.validate(eight);
        config(eight, "t0").withArray("groupBy").add("g8");
        reject("ETL_INVALID_ARRAY", eight);

        ObjectNode duplicate = chain("JDBC_SINK", "GROUP_BY");
        config(duplicate, "t0").putArray("groupBy").add("id").add("id");
        reject("ETL_CHAIN_SCHEMA_INVALID", duplicate);

        ObjectNode unknown = chain("JDBC_SINK", "GROUP_BY");
        config(unknown, "t0").put("groupBySql", "private");
        reject("ETL_UNKNOWN_FIELD", unknown);
    }

    @Test
    void aggregatesAreOneThroughSixteenWithUniqueNamesDistinctFromGroupFields() {
        ObjectNode empty = chain("JDBC_SINK", "GROUP_BY");
        config(empty, "t0").putArray("aggregates");
        reject("ETL_INVALID_ARRAY", empty);

        ObjectNode many = chain("JDBC_SINK", "GROUP_BY");
        ArrayNode aggregates = config(many, "t0").putArray("aggregates");
        for (int i = 0; i < 16; i++) aggregates.addObject().put("name", "c" + i).put("function", "COUNT");
        assertEquals(16, config(EtlChainContract.validate(many), "t0").withArray("aggregates").size());
        aggregates.addObject().put("name", "overflow").put("function", "COUNT");
        reject("ETL_INVALID_ARRAY", many);

        ObjectNode duplicate = chain("JDBC_SINK", "GROUP_BY");
        config(duplicate, "t0").withArray("aggregates").addObject().put("name", "cnt").put("function", "COUNT");
        reject("ETL_CHAIN_SCHEMA_INVALID", duplicate);

        ObjectNode collidesWithGroup = chain("JDBC_SINK", "GROUP_BY");
        config(collidesWithGroup, "t0").withArray("aggregates").addObject().put("name", "name").put("function", "COUNT");
        reject("ETL_CHAIN_SCHEMA_INVALID", collidesWithGroup);

        for (String key : Arrays.asList("name", "function")) {
            ObjectNode missing = chain("JDBC_SINK", "GROUP_BY");
            ((ObjectNode) config(missing, "t0").withArray("aggregates").get(0)).remove(key);
            reject("ETL_INVALID_TEXT", missing);
        }
        ObjectNode extra = chain("JDBC_SINK", "GROUP_BY");
        ((ObjectNode) config(extra, "t0").withArray("aggregates").get(0)).put("distinct", true);
        reject("ETL_UNKNOWN_FIELD", extra);
    }

    @Test
    void countMayOmitTheFieldWhileSumMinMaxMustNameOne() {
        EtlChainContract.validate(chain("JDBC_SINK", "GROUP_BY"));
        for (String function : Arrays.asList("SUM", "MIN", "MAX")) {
            ObjectNode missing = chain("JDBC_SINK", "GROUP_BY");
            ((ObjectNode) config(missing, "t0").withArray("aggregates").get(0)).put("function", function);
            reject("ETL_INVALID_TEXT", missing);
        }
        ObjectNode countWithField = chain("JDBC_SINK", "GROUP_BY");
        ((ObjectNode) config(countWithField, "t0").withArray("aggregates").get(0)).put("field", "amount");
        EtlChainContract.validate(countWithField);
        ObjectNode unknownFunction = chain("JDBC_SINK", "GROUP_BY");
        ((ObjectNode) config(unknownFunction, "t0").withArray("aggregates").get(0)).put("function", "AVG");
        reject("ETL_OPERATOR_UNAVAILABLE", unknownFunction);
        ObjectNode countExtra = chain("JDBC_SINK", "GROUP_BY");
        ((ObjectNode) config(countExtra, "t0").withArray("aggregates").get(0)).put("expression", "private");
        reject("ETL_UNKNOWN_FIELD", countExtra);
    }

    @Test
    void statefulBudgetsEnforceTheirInclusiveRanges() {
        String[][] fields = {{"SORT", "maxRows", "1", "100000"}, {"SORT", "maxBufferBytes", "1024", "67108864"},
                {"DEDUP", "maxRows", "1", "100000"}, {"DEDUP", "maxBufferBytes", "1024", "67108864"},
                {"GROUP_BY", "maxGroups", "1", "100000"}, {"GROUP_BY", "maxStateBytes", "1024", "67108864"}};
        for (String[] field : fields) {
            long minimum = Long.parseLong(field[2]);
            long maximum = Long.parseLong(field[3]);
            List<JsonNode> invalid = Arrays.asList(VALUES.numberNode(minimum - 1), VALUES.numberNode(maximum + 1),
                    VALUES.textNode("1"), VALUES.numberNode(1.5), VALUES.nullNode(),
                    VALUES.numberNode(BigInteger.ONE.shiftLeft(80)));
            for (JsonNode value : invalid) {
                ObjectNode draft = chain("JDBC_SINK", field[0]);
                config(draft, "t0").set(field[1], value);
                reject("ETL_INVALID_INTEGER", draft);
            }
        }
    }

    @Test
    void fileSinkGraphsRejectEveryStatefulNode() {
        for (String kind : Arrays.asList("SORT", "DEDUP", "GROUP_BY")) {
            ObjectNode draft = chain("FILE_SINK", kind);
            reject("ETL_OPERATOR_UNAVAILABLE", draft);
        }
        // The same graph with a JDBC sink stays legal, so the rejection is sink-specific.
        EtlChainContract.validate(chain("JDBC_SINK", "SORT"));
    }

    @Test
    void unknownOperatorKindsRemainUnavailable() {
        for (String kind : Arrays.asList("SORT_BY", "sort", "DISTINCT", "GROUP", "WINDOW")) {
            ObjectNode draft = chain("JDBC_SINK", "MAP");
            node(draft, "t0").put("kind", kind);
            reject("ETL_OPERATOR_UNAVAILABLE", draft);
        }
    }

    private static JsonNode key(String kind, String name) {
        return "SORT".equals(kind)
                ? JSON.createObjectNode().put("field", name).put("direction", "ASC").put("nulls", "LAST")
                : VALUES.textNode(name);
    }

    private static ObjectNode chain(String sinkKind, String... transforms) {
        ObjectNode graph = JSON.createObjectNode().put("protocolVersion", 2);
        ArrayNode nodes = graph.putArray("nodes");
        nodes.addObject().put("id", "source").put("kind", "FILE_SOURCE").putObject("config")
                .put("assetId", ASSET).put("format", "CSV").set("fields", fields());
        ArrayNode edges = graph.putArray("edges");
        String previous = "source";
        for (int i = 0; i < transforms.length; i++) {
            String id = "t" + i;
            nodes.addObject().put("id", id).put("kind", transforms[i]).set("config", transformConfig(transforms[i]));
            edge(edges, "e" + i, previous, id);
            previous = id;
        }
        ObjectNode sink = nodes.addObject().put("id", "sink").put("kind", sinkKind).putObject("config");
        if ("JDBC_SINK".equals(sinkKind)) {
            sink.put("dataSourceId", 2).put("schema", "public").put("table", "orders_copy");
        } else {
            sink.put("format", "CSV");
        }
        edge(edges, "e" + transforms.length, previous, "sink");
        return graph;
    }

    private static ObjectNode transformConfig(String kind) {
        ObjectNode config = JSON.createObjectNode();
        switch (kind) {
            case "SORT":
                config.putArray("keys").addObject().put("field", "id").put("direction", "ASC").put("nulls", "LAST");
                return config;
            case "DEDUP":
                config.putArray("keys").add("id");
                config.put("keep", "FIRST");
                return config;
            case "GROUP_BY":
                config.putArray("groupBy").add("name");
                config.putArray("aggregates")
                        .addObject().put("name", "cnt").put("function", "COUNT");
                return config;
            case "MAP":
                config.putArray("mappings").addObject().put("source", "id").put("target", "id");
                return config;
            default:
                throw new AssertionError("Unsupported test transform");
        }
    }

    private static ArrayNode fields() {
        ArrayNode fields = JSON.createArrayNode();
        fields.addObject().put("name", "id").put("type", "INT64").put("nullable", false);
        fields.addObject().put("name", "amount").put("type", "DECIMAL").put("nullable", true)
                .put("precision", 20).put("scale", 4);
        fields.addObject().put("name", "name").put("type", "STRING").put("nullable", true).put("maxLength", 64);
        fields.addObject().put("name", "payload").put("type", "BINARY").put("nullable", true).put("maxLength", 8);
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

    private static void edge(ArrayNode edges, String id, String source, String target) {
        edges.addObject().put("id", id).put("source", source).put("sourcePort", "out")
                .put("target", target).put("targetPort", "in");
    }

    private static void reject(String code, JsonNode definition) {
        EtlGraphContract.ContractException failure = assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlChainContract.validate(definition));
        assertEquals(code, failure.getCode());
        assertEquals(code, failure.getMessage());
        assertNull(failure.getCause());
    }
}

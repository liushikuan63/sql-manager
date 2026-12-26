package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * EXP-14B B1: the static derivation is asserted as an exact edge set. Each case states the whole
 * dependency graph of one frozen plan, so a new or missing edge fails the comparison instead of
 * being hidden inside a count. A plan whose producer cannot be resolved must yield UNAVAILABLE with
 * zero edges: never an empty graph that reads as "this field has no lineage".
 */
class EtlLineageTest {

    @Test
    void mapStepMarksBoundaryPassThroughAndRenameAndIdentityMap() {
        ArrayNode sourceFields = fields(field("id", "INT64"), decimal("amount", 10, 2));
        ObjectNode config = object();
        config.set("mappings", array(mapping("id", "id"), mapping("amount", "total")));
        ArrayNode stepOutput = fields(field("id", "INT64"), decimal("total", 10, 2));

        ObjectNode plan = object();
        plan.set("source", table("source", sourceFields));
        plan.set("steps", array(step("map", "MAP", sourceFields, stepOutput, config)));
        plan.set("sink", table("sink", fields(field("id", "INT64"), decimal("total", 10, 2))));
        plan.set("mappings", array(mapping("id", "id"), mapping("total", "total")));

        EtlLineage.Result result = EtlLineage.derive(snapshot(plan, chain("source", "map", "sink")));

        assertEdges(result,
                "source.id->map.id:MAP",
                "source.amount->map.total:MAP",
                "map.id->sink.id:PASSTHROUGH",
                "map.total->sink.total:PASSTHROUGH");
    }

    @Test
    void castNullPolicyAndFilterSeparateCastDerivedAndPassThrough() {
        ArrayNode sourceFields = fields(field("id", "INT64"), decimal("amount", 10, 2), string("note", 200));
        ArrayNode castFields = fields(field("id", "INT64"), decimal("amount", 20, 4), string("note", 200));
        ObjectNode castConfig = object();
        castConfig.set("fields", array(decimal("amount", 20, 4)));
        ObjectNode nullConfig = object();
        ObjectNode nullField = object().put("name", "note").put("action", "DEFAULT").put("value", "unknown");
        nullConfig.set("fields", array(nullField));

        ObjectNode plan = object();
        plan.set("source", table("source", sourceFields));
        plan.set("steps", array(
                step("cast", "TYPE_CAST", sourceFields, castFields, castConfig),
                step("nulls", "NULL_POLICY", castFields, castFields, nullConfig),
                step("filter", "FILTER", castFields, castFields, object())));
        plan.set("sink", table("sink", fields(field("id", "INT64"), decimal("amount", 20, 4), string("note", 200))));
        plan.set("mappings", array(mapping("id", "id"), mapping("amount", "amount"), mapping("note", "note")));

        EtlLineage.Result result = EtlLineage.derive(snapshot(plan, chain("source", "cast", "nulls", "filter", "sink")));

        assertEdges(result,
                "source.id->cast.id:PASSTHROUGH",
                "source.amount->cast.amount:CAST",
                "source.note->cast.note:PASSTHROUGH",
                "cast.id->nulls.id:PASSTHROUGH",
                "cast.amount->nulls.amount:PASSTHROUGH",
                "cast.note->nulls.note:DERIVED",
                "nulls.id->filter.id:PASSTHROUGH",
                "nulls.amount->filter.amount:PASSTHROUGH",
                "nulls.note->filter.note:PASSTHROUGH",
                "filter.id->sink.id:PASSTHROUGH",
                "filter.amount->sink.amount:PASSTHROUGH",
                "filter.note->sink.note:PASSTHROUGH");
    }

    @Test
    void groupByKeysAndAggregatesAreDerivedFromTheirInputFields() {
        ArrayNode sourceFields = fields(string("region", 64), decimal("amount", 12, 2));
        ObjectNode config = object();
        config.set("groupBy", array().add("region"));
        config.set("aggregates", array(
                object().put("name", "total").put("field", "amount"),
                object().put("name", "rows")));
        ArrayNode groupOutput = fields(string("region", 64), decimal("total", 12, 2), field("rows", "INT64"));

        ObjectNode plan = object();
        plan.set("source", table("source", sourceFields));
        plan.set("steps", array(step("group", "GROUP_BY", sourceFields, groupOutput, config)));
        plan.set("sink", table("sink", fields(string("region", 64), decimal("total", 12, 2), field("rows", "INT64"))));
        plan.set("mappings", array(mapping("region", "region"), mapping("total", "total"), mapping("rows", "rows")));

        EtlLineage.Result result = EtlLineage.derive(snapshot(plan, chain("source", "group", "sink")));

        assertEdges(result,
                "source.region->group.region:DERIVED",
                "source.amount->group.total:DERIVED",
                "source.*->group.rows:DERIVED",
                "group.region->sink.region:PASSTHROUGH",
                "group.total->sink.total:PASSTHROUGH",
                "group.rows->sink.rows:PASSTHROUGH");
    }

    @Test
    void unionAllFollowsEveryInputWithMatchingFields() {
        ArrayNode left = fields(field("id", "INT64"), decimal("amount", 10, 2));
        ArrayNode right = fields(field("id", "INT64"), decimal("amount", 10, 2));

        ObjectNode plan = object();
        plan.set("sources", array(table("a", left), table("b", right)));
        plan.set("steps", array(step("union", "UNION_ALL", left, left, object())));
        plan.set("sink", table("sink", fields(field("id", "INT64"), decimal("amount", 10, 2))));
        plan.set("mappings", array(mapping("id", "id"), mapping("amount", "amount")));

        ObjectNode definition = object().put("protocolVersion", 1);
        ArrayNode nodes = definition.putArray("nodes");
        for (String id : new String[]{"a", "b", "union", "sink"}) {
            nodes.addObject().put("id", id).put("kind", "STEP");
        }
        ArrayNode edges = definition.putArray("edges");
        edges.addObject().put("id", "e0").put("source", "a").put("target", "union").put("targetPort", "in0");
        edges.addObject().put("id", "e1").put("source", "b").put("target", "union").put("targetPort", "in1");
        edges.addObject().put("id", "e2").put("source", "union").put("target", "sink").put("targetPort", "in");

        EtlLineage.Result result = EtlLineage.derive(snapshot(plan, definition));

        assertEdges(result,
                "a.id->union.id:PASSTHROUGH",
                "a.amount->union.amount:PASSTHROUGH",
                "b.id->union.id:PASSTHROUGH",
                "b.amount->union.amount:PASSTHROUGH",
                "union.id->sink.id:PASSTHROUGH",
                "union.amount->sink.amount:PASSTHROUGH");
    }

    @Test
    void unionAllTracksMappedBranchesAcrossExpandedGraphAndDeduplicatesRepeatedProducer() {
        ArrayNode ids = fields(field("id", "INT64").put("nullable", false));
        ArrayNode raw = fields(field("raw_id", "INT64").put("nullable", false));
        ObjectNode jdbc = table("jdbc", fields(field("id", "INT64").put("nullable", false).put("unsigned", false)));
        jdbc.put("kind", "JDBC_SOURCE");
        ObjectNode config = object();
        config.set("mappings", array(mapping("raw_id", "id")));
        ObjectNode plan = object();
        plan.set("sources", array(jdbc, fileSource("file", raw)));
        plan.set("steps", array(step("map", "MAP", raw, ids, config), step("union", "UNION_ALL", ids, ids, object())));
        ObjectNode sink = table("sink", fields(field("result", "INT64")));
        sink.set("mappings", array(mapping("id", "result")));
        plan.set("sinks", array(sink));

        ObjectNode snapshot = snapshot(plan, chain("subflow", "sink"));
        String[] nodes = {"jdbc", "file", "map", "union", "sink"};
        String[] input = {"file", "map", "in"};
        String[] output = {"union", "sink", "in"};
        String[] first = {"jdbc", "union", "in0"};
        String[] second = {"map", "union", "in1"};
        String[] repeat = {"map", "union", "in2"};
        snapshot.set("expandedDefinition", ports(nodes, input, repeat, first, second, output));
        EtlLineage.Result result = EtlLineage.derive(snapshot);
        assertEdges(result,
                "file.raw_id->map.id:MAP",
                "map.id->union.id:PASSTHROUGH",
                "jdbc.id->union.id:PASSTHROUGH",
                "union.id->sink.result:MAP");
        assertEquals(4, result.edges.size());
        assertEquals(4, EtlLineageStore.closure(result.edges, "result", "up").size());
        assertEquals(3, EtlLineageStore.closure(result.edges, "raw_id", "down").size());
        snapshot.set("expandedDefinition", ports(nodes, input, first, second, repeat, output));
        assertEquals(result.edges, EtlLineage.derive(snapshot).edges);
    }

    @Test
    void legacyFileUnionAcceptsAllEightInputsAndRejectsANinthPort() {
        ArrayNode ids = fields(field("id", "INT64").put("nullable", false));
        ObjectNode plan = object();
        ArrayNode sources = plan.putArray("sources");
        plan.set("steps", array(step("union", "UNION_ALL", ids, ids, object())));
        plan.set("sink", table("sink", ids));
        plan.set("mappings", array(mapping("id", "id")));
        ObjectNode graph = ports(new String[]{"union", "sink"}, new String[]{"union", "sink", "in"});
        ArrayNode edges = (ArrayNode) graph.get("edges");
        for (int index = 7; index >= 0; index--) {
            String id = "file" + index;
            sources.add(fileSource(id, ids));
            ((ArrayNode) graph.get("nodes")).addObject().put("id", id).put("kind", "FILE_SOURCE");
            edges.addObject().put("source", id).put("target", "union").put("targetPort", "in" + index);
        }
        EtlLineage.Result result = EtlLineage.derive(snapshot(plan, graph));
        assertEquals(9, result.edges.size());
        for (int index = 0; index < 8; index++) {
            assertEquals(new EtlLineage.Edge("file" + index, "id", "union", "id", EtlLineage.PASSTHROUGH),
                    result.edges.get(index));
        }
        edges.addObject().put("source", "file0").put("target", "union").put("targetPort", "in8");
        assertTrue(EtlLineage.derive(snapshot(plan, graph)).isUnavailable());
    }

    @Test
    void unionAllRejectsMissingOrIncompatibleParentsWithoutPartialLineage() {
        ArrayNode ids = fields(field("id", "INT64"));
        ObjectNode plan = object();
        plan.set("sources", array(fileSource("a", ids), fileSource("b", fields(field("id", "BOOLEAN")))));
        plan.set("steps", array(step("union", "UNION_ALL", ids, ids, object())));
        plan.set("sink", table("sink", ids));
        plan.set("mappings", array(mapping("id", "id")));
        String[] nodes = {"a", "b", "union", "sink"};
        String[] first = {"a", "union", "in0"};
        String[] output = {"union", "sink", "in"};
        for (ObjectNode graph : Arrays.asList(
                ports(nodes, first, output),
                ports(nodes, first, new String[]{"a", "union", "in2"}, output),
                ports(nodes, first, new String[]{"missing", "union", "in1"}, output),
                ports(nodes, first, new String[]{"b", "union", "in1"}, output))) {
            EtlLineage.Result result = EtlLineage.derive(snapshot(plan, graph));
            assertEquals(EtlLineage.REASON_PLAN_UNRESOLVABLE, result.reason, graph::toString);
            assertTrue(result.edges.isEmpty());
        }
    }

    @Test
    void lookupProjectsItsAliasFromTheLookupNodeAndPassesTheMainInput() {
        ArrayNode main = fields(field("id", "INT64"), field("customer_id", "INT64"));
        ArrayNode lookup = fields(field("id", "INT64"), string("name", 120));
        ObjectNode config = object();
        config.set("match", array(object().put("main", "customer_id").put("lookup", "id")));
        config.set("project", array(object().put("lookup", "name").put("as", "customer_name")));
        ArrayNode output = fields(field("id", "INT64"), field("customer_id", "INT64"), string("customer_name", 120));

        ObjectNode plan = object();
        plan.set("sources", array(table("orders", main), table("customers", lookup)));
        ObjectNode step = step("lookup", "LOOKUP", main, output, config);
        step.set("lookupFields", lookup);
        plan.set("steps", array(step));
        plan.set("sink", table("sink", fields(field("id", "INT64"), field("customer_id", "INT64"), string("customer_name", 120))));
        plan.set("mappings", array(mapping("id", "id"), mapping("customer_id", "customer_id"),
                mapping("customer_name", "customer_name")));

        EtlLineage.Result result = EtlLineage.derive(snapshot(plan,
                ports(new String[]{"orders", "customers", "lookup", "sink"},
                        new String[]{"orders", "lookup", "main"},
                        new String[]{"customers", "lookup", "lookup"},
                        new String[]{"lookup", "sink", "in"})));

        assertEdges(result,
                "orders.id->lookup.id:PASSTHROUGH",
                "orders.customer_id->lookup.customer_id:PASSTHROUGH",
                "customers.name->lookup.customer_name:DERIVED",
                "lookup.id->sink.id:PASSTHROUGH",
                "lookup.customer_id->sink.customer_id:PASSTHROUGH",
                "lookup.customer_name->sink.customer_name:PASSTHROUGH");
    }

    @Test
    void joinProjectsTheRightAliasAndPassesTheLeftInput() {
        ArrayNode left = fields(field("id", "INT64"), field("customer_id", "INT64"));
        ArrayNode right = fields(field("cust_id", "INT64"), string("name", 120));
        ObjectNode config = object().put("type", "INNER");
        config.set("keys", array(object().put("left", "customer_id").put("right", "cust_id")));
        config.set("project", array(object().put("right", "name").put("as", "customer")));
        ArrayNode output = fields(field("id", "INT64"), field("customer_id", "INT64"), string("customer", 120));

        ObjectNode plan = object();
        plan.set("sources", array(table("orders", left), table("customers", right)));
        ObjectNode step = step("join", "JOIN", left, output, config);
        step.set("rightFields", right);
        plan.set("steps", array(step));
        plan.set("sink", table("sink", fields(field("id", "INT64"), field("customer_id", "INT64"), string("customer", 120))));
        plan.set("mappings", array(mapping("id", "id"), mapping("customer_id", "customer_id"),
                mapping("customer", "customer")));

        EtlLineage.Result result = EtlLineage.derive(snapshot(plan,
                ports(new String[]{"orders", "customers", "join", "sink"},
                        new String[]{"orders", "join", "left"},
                        new String[]{"customers", "join", "right"},
                        new String[]{"join", "sink", "in"})));

        assertEdges(result,
                "orders.id->join.id:PASSTHROUGH",
                "orders.customer_id->join.customer_id:PASSTHROUGH",
                "customers.name->join.customer:DERIVED",
                "join.id->sink.id:PASSTHROUGH",
                "join.customer_id->sink.customer_id:PASSTHROUGH",
                "join.customer->sink.customer:PASSTHROUGH");
    }

    @Test
    void fileSinkIsIdentityWhenTheNameIsKeptAndMapWhenItChanges() {
        ArrayNode source = fields(field("id", "INT64"), decimal("amount", 10, 2));

        ObjectNode plan = object();
        plan.set("source", fileSource("file", source));
        plan.set("steps", array());
        plan.set("sink", object().put("nodeId", "sink").put("format", "CSV"));
        plan.set("mappings", array(mapping("id", "id"), mapping("amount", "total")));

        EtlLineage.Result result = EtlLineage.derive(snapshot(plan, chain("file", "sink")));

        assertEdges(result,
                "file.id->sink.id:PASSTHROUGH",
                "file.amount->sink.total:MAP");
    }

    @Test
    void identityChainWithoutStepsIsOnePassThroughEdgePerColumn() {
        ArrayNode source = fields(field("id", "INT64"), decimal("amount", 10, 2));

        ObjectNode plan = object();
        plan.set("source", table("source", source));
        plan.set("steps", array());
        plan.set("sink", table("sink", fields(field("id", "INT64"), decimal("amount", 10, 2))));
        plan.set("mappings", array(mapping("id", "id"), mapping("amount", "amount")));

        EtlLineage.Result result = EtlLineage.derive(snapshot(plan, chain("source", "sink")));

        assertEdges(result,
                "source.id->sink.id:PASSTHROUGH",
                "source.amount->sink.amount:PASSTHROUGH");
    }

    @Test
    void unresolvableMappingYieldsUnavailableInsteadOfPartialOrEmptyGraph() {
        ArrayNode source = fields(field("id", "INT64"));
        ObjectNode config = object();
        // The target is not declared by the step output: the producer of "total" is unknown.
        config.set("mappings", array(mapping("id", "id"), mapping("id", "total")));

        ObjectNode plan = object();
        plan.set("source", table("source", source));
        plan.set("steps", array(step("map", "MAP", source, fields(field("id", "INT64")), config)));
        plan.set("sink", table("sink", fields(field("id", "INT64"))));
        plan.set("mappings", array(mapping("id", "id")));

        EtlLineage.Result result = EtlLineage.derive(snapshot(plan, chain("source", "map", "sink")));

        assertTrue(result.isUnavailable());
        assertEquals(EtlLineage.UNAVAILABLE, result.state);
        assertEquals(EtlLineage.REASON_PLAN_UNRESOLVABLE, result.reason);
        assertTrue(result.edges.isEmpty());
    }

    @Test
    void tamperedStepInputYieldsUnavailableWithZeroEdges() {
        ArrayNode source = fields(field("id", "INT64"), decimal("amount", 10, 2));
        ObjectNode config = object();
        config.set("mappings", array(mapping("id", "id"), mapping("amount", "amount")));
        // The step claims to read only "id" although its mapping consumes "amount".
        ArrayNode truncatedInput = fields(field("id", "INT64"));
        ArrayNode output = fields(field("id", "INT64"), decimal("amount", 10, 2));

        ObjectNode plan = object();
        plan.set("source", table("source", source));
        plan.set("steps", array(step("map", "MAP", truncatedInput, output, config)));
        plan.set("sink", table("sink", fields(field("id", "INT64"), decimal("amount", 10, 2))));
        plan.set("mappings", array(mapping("id", "id"), mapping("amount", "amount")));

        EtlLineage.Result result = EtlLineage.derive(snapshot(plan, chain("source", "map", "sink")));

        assertTrue(result.isUnavailable());
        assertEquals(EtlLineage.REASON_PLAN_UNRESOLVABLE, result.reason);
        assertTrue(result.edges.isEmpty());
    }

    @Test
    void missingOrEmptyPlanIsUnavailable() {
        assertTrue(EtlLineage.derive(null).isUnavailable());
        assertTrue(EtlLineage.derive(object()).isUnavailable());
        ObjectNode planOnly = object();
        planOnly.set("plan", object());
        assertTrue(EtlLineage.derive(planOnly).isUnavailable());
        assertFalse(EtlLineage.derive(snapshot(identityPlan(), chain("source", "sink"))).isUnavailable());
    }

    // ------------------------------------------------------------------ assertions

    private static void assertEdges(EtlLineage.Result result, String... expected) {
        assertEquals(EtlLineage.STATIC_DERIVED, result.state);
        assertEquals(null, result.reason);
        assertEquals(new TreeSet<String>(Arrays.asList(expected)), render(result));
    }

    private static TreeSet<String> render(EtlLineage.Result result) {
        TreeSet<String> edges = new TreeSet<String>();
        for (EtlLineage.Edge edge : result.edges) {
            edges.add(edge.fromNode + "." + edge.fromField + "->" + edge.toNode + "." + edge.toField + ":" + edge.kind);
        }
        return edges;
    }

    // ------------------------------------------------------------------ fixtures

    private static ObjectNode identityPlan() {
        ArrayNode source = fields(field("id", "INT64"));
        ObjectNode plan = object();
        plan.set("source", table("source", source));
        plan.set("steps", array());
        plan.set("sink", table("sink", fields(field("id", "INT64"))));
        plan.set("mappings", array(mapping("id", "id")));
        return plan;
    }

    private static ObjectNode snapshot(JsonNode plan, JsonNode definition) {
        ObjectNode snapshot = object().put("protocolVersion", 1);
        snapshot.set("definition", definition.deepCopy());
        snapshot.set("plan", plan);
        snapshot.putArray("connections");
        snapshot.putArray("targetKeys").add("key");
        return snapshot;
    }

    private static ObjectNode chain(String... ids) {
        ObjectNode definition = object().put("protocolVersion", 1);
        ArrayNode nodes = definition.putArray("nodes");
        for (int index = 0; index < ids.length; index++) {
            nodes.addObject().put("id", ids[index])
                    .put("kind", index == 0 ? "JDBC_SOURCE" : index == ids.length - 1 ? "JDBC_SINK" : "STEP");
        }
        ArrayNode edges = definition.putArray("edges");
        for (int index = 0; index < ids.length - 1; index++) {
            edges.addObject().put("id", "e" + index).put("source", ids[index])
                    .put("target", ids[index + 1]).put("targetPort", "in");
        }
        return definition;
    }

    /** A graph with explicit target ports: {source, target, port} triples. */
    private static ObjectNode ports(String[] ids, String[]... links) {
        ObjectNode definition = object().put("protocolVersion", 1);
        ArrayNode nodes = definition.putArray("nodes");
        for (String id : ids) { nodes.addObject().put("id", id).put("kind", "STEP"); }
        ArrayNode edges = definition.putArray("edges");
        for (int index = 0; index < links.length; index++) {
            edges.addObject().put("id", "e" + index).put("source", links[index][0])
                    .put("target", links[index][1]).put("targetPort", links[index][2]);
        }
        return definition;
    }

    private static ObjectNode table(String nodeId, ArrayNode columns) {
        ObjectNode table = object().put("nodeId", nodeId).put("dialect", "POSTGRESQL");
        table.set("columns", columns.deepCopy());
        return table;
    }

    private static ObjectNode fileSource(String nodeId, ArrayNode sourceFields) {
        ObjectNode table = object().put("nodeId", nodeId).put("dialect", "POSTGRESQL").put("format", "CSV");
        table.set("fields", sourceFields.deepCopy());
        return table;
    }

    private static ObjectNode step(String nodeId, String kind, ArrayNode input, ArrayNode output, ObjectNode config) {
        ObjectNode step = object().put("nodeId", nodeId).put("kind", kind);
        step.set("config", config.deepCopy());
        step.set("inputFields", input.deepCopy());
        step.set("outputFields", output.deepCopy());
        return step;
    }

    private static ObjectNode field(String name, String type) {
        return object().put("name", name).put("type", type);
    }

    private static ObjectNode decimal(String name, int precision, int scale) {
        return object().put("name", name).put("type", "DECIMAL").put("precision", precision).put("scale", scale);
    }

    private static ObjectNode string(String name, int maxLength) {
        return object().put("name", name).put("type", "STRING").put("maxLength", maxLength);
    }

    private static ObjectNode mapping(String source, String target) {
        return object().put("source", source).put("target", target);
    }

    private static ObjectNode object() {
        return JsonNodeFactory.instance.objectNode();
    }

    private static ArrayNode array() {
        return JsonNodeFactory.instance.arrayNode();
    }

    private static ArrayNode array(JsonNode... items) {
        ArrayNode array = JsonNodeFactory.instance.arrayNode();
        for (JsonNode item : items) { array.add(item); }
        return array;
    }

    private static ArrayNode fields(JsonNode... items) {
        return array(items);
    }
}

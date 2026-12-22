package com.sqlmanager.service.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.service.etl.EtlGraphContract;
import com.sqlmanager.service.workbench.SqlWorkbenchGuard;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class AiDraftServiceTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SQL = "SELECT id FROM orders ORDER BY id LIMIT 10";
    private final AiDraftService drafts = new AiDraftService();

    private static ObjectNode query(String sql) {
        return JSON.createObjectNode().put("answer", "订单查询草案").put("sql", sql);
    }

    private static void table(ArrayNode list, String table, String... fields) {
        ArrayNode mappings = list.addObject().put("table", table).putArray("mappings");
        for (int i = 0; i < fields.length; i += 2) {
            mappings.addObject().put("source", fields[i]).put("target", fields[i + 1]);
        }
    }

    private static ObjectNode plan() {
        ObjectNode plan = JSON.createObjectNode().put("answer", "按客户号左连接，未匹配订单分到待核表");
        ArrayNode inputs = plan.putArray("sources");
        table(inputs, "orders", "id", "order_id", "customer_id", "customer_id");
        table(inputs, "customers", "id", "matched_id");
        plan.putObject("merge").put("type", "LEFT").put("left", "customer_id").put("right", "matched_id");
        plan.putObject("route").put("op", "IS_NULL").put("field", "matched_id");
        ArrayNode targets = plan.putArray("targets");
        table(targets, "review", "order_id", "id");
        table(targets, "summary", "order_id", "id", "matched_id", "customer_id");
        return plan;
    }

    private ObjectNode proposal(String task, ObjectNode input) {
        ObjectNode response = drafts.parse(task, input.toString());
        assertEquals(2, response.size());
        assertFalse(response.path("answer").asText().trim().isEmpty());
        ObjectNode proposal = (ObjectNode) response.get("proposal");
        assertEquals(4, proposal.size());
        assertEquals(task, proposal.path("type").asText());
        for (String field : Arrays.asList("missing", "changes")) {
            assertTrue(proposal.path(field).isArray() && proposal.get(field).size() > 0);
            proposal.get(field).forEach(line -> assertTrue(line.isTextual() && !line.textValue().isEmpty()));
        }
        return proposal;
    }

    private void rejected(String task, String text) {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> drafts.parse(task, text));
        assertEquals("AI_INVALID_OUTPUT", ex.getMessage());
        assertNull(ex.getCause(), "the original model output must not escape in an exception");
    }

    @Test void instructionsProvideJsonExamplesWhichActuallyPassTheContract() {
        for (String task : Arrays.asList("SQL", "WORKFLOW")) {
            String instruction = drafts.instruction(task);
            assertTrue(instruction.contains("JSON"));
            String example = instruction.substring(instruction.indexOf('{'), instruction.lastIndexOf('}') + 1);
            assertEquals(task, drafts.parse(task, example).at("/proposal/type").asText());
        }
        for (String task : Arrays.asList(null, "", "HELP", "SQL ", "EXECUTE", "WORKFLOW\n")) {
            assertEquals("AI_UNSUPPORTED", assertThrows(IllegalArgumentException.class,
                    () -> drafts.instruction(task)).getMessage());
            assertEquals("AI_UNSUPPORTED", assertThrows(IllegalArgumentException.class,
                    () -> drafts.parse(task, query(SQL).toString())).getMessage());
        }
    }

    @Test void rejectsNonJsonDuplicateKeysIncompleteTextTrailingObjectsAndWrongTask() {
        String json = query(SQL).toString();
        for (String text : Arrays.asList(null, "", "null", "[{}]", "{}", SQL, json.substring(0, json.length() - 1),
                json + json, json + " false", "```json\n" + json + "\n```", "{\"sql\":\"bad\"," + json.substring(1),
                json.replace("\"answer\"", "\"answer\":null,\"answer\""), new String(new char[40000]).replace('\0', ' ') + json,
                query(SQL).put("sql", true).toString(), query(SQL).putNull("answer").toString(),
                query(SQL).put("execute", true).toString(), query(SQL).put("allowWrite", true).toString(), plan().toString())) {
            rejected("SQL", text);
        }
        rejected("WORKFLOW", json);
        rejected("WORKFLOW", plan().toString().replace("\"op\":", "\"op\":\"EQ\",\"op\":"));
        ObjectNode expanded = plan();
        expanded.putObject("definition").put("protocolVersion", 2);
        rejected("WORKFLOW", expanded.toString());
    }

    @Test void rejectsMarkupLinksSensitiveTextAndControlCharactersEvenInExplanations() {
        for (String label : Arrays.asList(" ", "<script>no</script>", "https://example.invalid", "javascript:demo()",
                "apiKey=synthetic", "Authorization: Bearer synthetic", "secret: synthetic", "已保存并执行", "DROP TABLE x",
                "example\u202eplain", "\u0000test", "```", new String(new char[2100]).replace('\0', 'x'))) {
            rejected("SQL", query(SQL).put("answer", label).toString());
            rejected("WORKFLOW", plan().put("answer", label).toString());
        }
    }

    @Test void roundArityIsValidatedAtEveryExpressionDepthForTheSelectedDialect() {
        for (String sql : Arrays.asList("SELECT ROUND(amount) AS total FROM orders",
                "SELECT ABS(ROUND(amount)) FROM orders", "SELECT id FROM orders WHERE ROUND(amount) > 10",
                "SELECT amount FROM orders ORDER BY ROUND(amount)")) {
            String text = query(sql).toString();
            assertEquals("SQL", drafts.parse("SQL", text, "POSTGRESQL").at("/proposal/type").asText());
            assertEquals("AI_INVALID_OUTPUT", assertThrows(IllegalArgumentException.class,
                    () -> drafts.parse("SQL", text, "SQLSERVER")).getMessage());
        }
        String valid = query("SELECT ROUND(amount, 2) AS total FROM orders").toString();
        assertEquals("SQL", drafts.parse("SQL", valid, "SQLSERVER").at("/proposal/type").asText());
    }

    @Test void singleSelectPassesThroughWorkbenchWithoutExecutionOrExportOptions() {
        for (String sql : Arrays.asList(SQL, "SELECT 1", "SELECT o.id AS order_id, c.id AS customer_id "
                + "FROM orders o LEFT JOIN customers c ON o.customer_id = c.id WHERE o.status = 'OPEN'",
                "select region, count(*) as total, sum(amount) as gross from orders group by region order by gross desc",
                "SELECT \"id\" FROM \"orders\" WHERE \"id\" > 1", "SELECT `id` FROM `orders`")) {
            ObjectNode result = proposal("SQL", query(sql));
            assertEquals(sql, result.get("sql").asText());
            assertTrue(SqlWorkbenchGuard.validate(result.get("sql").asText(), false, null, null, false).readOnly);
            assertFalse(result.has("definition"));
        }
    }

    @Test void rejectsSqlOutsideTheSingleSelectSubsetIncludingSideEffectsInExpressions() {
        for (String sql : Arrays.asList("", "SELECT", "SELECT id FROM", "SELECT id FROM t; SELECT 2", "SHOW TABLES",
                "EXPLAIN SELECT 1", "SELECT id INTO temp_t FROM t", "SELECT id FROM t FOR UPDATE", "SELECT id FROM t FOR SHARE",
                "SELECT id FROM t LOCK IN SHARE MODE", "SELECT id FROM t INTO OUTFILE 'export'", "SELECT 1 -- test",
                "SELECT 1 /* sql */", "SELECT 1 # note", "SELECT @x := id FROM t", "SELECT nextval('s')", "SELECT s.nextval FROM t",
                "SELECT NEXT VALUE FOR order_seq", "SELECT unknown_function(1)", "SELECT user_schema.count(id) FROM t",
                "SELECT id FROM t ORDER BY side_effect(id)", "SELECT id FROM t WHERE id IN (SELECT side_effect(id) FROM t)",
                "SELECT id FROM reader('local')", "SELECT * FROM 'input.csv'", "SELECT id FROM pg_catalog.pg_user",
                "SELECT secret FROM users", "SELECT 'https://example.invalid'", "SELECT 'x' AS \"<script>\"",
                "SELECT (1", "SELECT id FROM t\u0000", "SELECT id FROM t LIMIT 1000000", "SELECT id FROM t LIMIT fn()",
                "WITH orders AS (SELECT id FROM t) SELECT id FROM orders", "UPDATE orders SET state = 1 WHERE id = 1")) {
            rejected("SQL", query(sql).toString());
        }
    }

    @Test void joinMapsBeforeMergingThenBranchesOnProjectedKeyAndMapsEachSinkIndependently() {
        ObjectNode input = plan();
        ((ObjectNode) input.at("/sources/0")).put("schema", "sales");
        ObjectNode result = proposal("WORKFLOW", input);
        JsonNode graph = result.get("definition");
        assertEquals(graph, EtlGraphContract.validate(graph));
        assertEquals(2, graph.path("protocolVersion").intValue());
        assertEquals(10, graph.get("nodes").size());
        assertEquals(9, graph.get("edges").size());
        Set<String> refs = new HashSet<>();
        for (JsonNode node : graph.get("nodes")) {
            assertTrue(Arrays.asList("JDBC_SOURCE", "JDBC_SINK", "MAP", "JOIN", "ROUTE").contains(node.path("kind").asText()));
            JsonNode config = node.path("config");
            if (node.path("kind").asText().startsWith("JDBC_")) {
                String ref = config.path("dataSourceRef").asText();
                assertTrue(ref.startsWith("AI_UNBOUND_") && refs.add(ref));
                assertTrue(result.get("missing").toString().contains(ref));
                assertFalse(config.has("dataSourceId") || config.has("querySql") || config.has("tableCreation"));
            }
        }
        assertEquals(4, refs.size());
        assertEquals("sales", graph.at("/nodes/0/config/schema").asText());
        assertEquals(input.at("/sources/0/mappings"), graph.at("/nodes/1/config/mappings"));
        assertEquals(input.at("/sources/1/mappings"), graph.at("/nodes/3/config/mappings"));
        assertEquals("JOIN", graph.at("/nodes/4/kind").asText());
        assertEquals("LEFT", graph.at("/nodes/4/config/type").asText());
        assertEquals("customer_id", graph.at("/nodes/4/config/keys/0/left").asText());
        assertEquals("matched_id", graph.at("/nodes/4/config/keys/0/right").asText());
        assertEquals(input.get("route"), graph.at("/nodes/5/config/cases/0/predicate"));
        assertEquals("default", graph.at("/nodes/5/config/defaultPort").asText());
        assertEquals(input.at("/targets/0/mappings"), graph.at("/nodes/6/config/mappings"));
        assertEquals("review", graph.at("/nodes/7/config/table").asText());
        assertEquals(input.at("/targets/1/mappings"), graph.at("/nodes/8/config/mappings"));
        assertEquals("summary", graph.at("/nodes/9/config/table").asText());
        wired(graph, 1, "out", 4, "left");
        wired(graph, 3, "out", 4, "right");
        wired(graph, 4, "out", 5, "in");
        wired(graph, 5, "case_0", 6, "in");
        wired(graph, 5, "default", 8, "in");
        for (String detail : Arrays.asList("orders", "matched_id", "IS_NULL", "LEFT", "review", "summary", "order_id")) {
            assertTrue(result.get("changes").toString().contains(detail));
        }
    }

    private void wired(JsonNode graph, int from, String out, int to, String in) {
        for (JsonNode edge : graph.get("edges")) {
            if (graph.get("nodes").get(from).get("id").equals(edge.get("source"))
                    && graph.get("nodes").get(to).get("id").equals(edge.get("target"))
                    && out.equals(edge.path("sourcePort").asText()) && in.equals(edge.path("targetPort").asText())) return;
        }
        fail("Missing edge " + from + ":" + out + " -> " + to + ":" + in);
    }

    private static ObjectNode union() {
        ObjectNode input = plan().put("answer", "Combine orders");
        input.remove("route");
        input.putObject("merge").put("type", "UNION_ALL");
        table(input.withArray("sources").removeAll(), "orders", "id", "order_id", "cust", "customer_id");
        table(input.withArray("sources"), "archive", "oid", "order_id", "cid", "customer_id");
        table(input.withArray("targets").removeAll(), "combined", "order_id", "id", "customer_id", "customer_id");
        return input;
    }

    @Test void unionAlignsByMappedNameAndOrderAndCanUseOneUnbranchedTarget() {
        ObjectNode result = proposal("WORKFLOW", union());
        JsonNode graph = result.get("definition");
        assertEquals(graph, EtlGraphContract.validate(graph));
        assertEquals(7, graph.get("nodes").size());
        assertEquals("UNION_ALL", graph.at("/nodes/4/kind").asText());
        assertEquals("combined", graph.at("/nodes/6/config/table").asText());
        wired(graph, 1, "out", 4, "in0");
        wired(graph, 3, "out", 4, "in1");
        wired(graph, 4, "out", 5, "in");
        assertTrue(result.get("changes").toString().contains("UNION_ALL"));
    }

    @Test void innerSupportsNumericAndTextConditionsWithoutRawExpressions() {
        for (JsonNode value : Arrays.asList(JSON.getNodeFactory().numberNode(20), JSON.getNodeFactory().textNode("NEW"))) {
            ObjectNode input = plan();
            ((ObjectNode) input.get("merge")).put("type", "INNER");
            input.putObject("route").put("op", "EQ").put("field", "order_id").set("value", value);
            JsonNode graph = proposal("WORKFLOW", input).get("definition");
            assertEquals("INNER", graph.at("/nodes/4/config/type").asText());
            assertEquals(input.get("route"), graph.at("/nodes/5/config/cases/0/predicate"));
        }
    }

    @Test void rejectsExpandedCapabilitiesAnywhereInsteadOfRemovingProperties() {
        for (String path : Arrays.asList("", "/sources/1", "/sources/1/mappings/0", "/merge", "/route", "/targets/0",
                "/targets/0/mappings/0")) {
            for (String key : Arrays.asList("execute", "publish", "save", "script", "dataSourceId", "dataSourceRef", "secret",
                    "tableCreation", "definition", "sourceMode", "querySql", "whereCondition", "writeMode", "kind", "url", "file")) {
                ObjectNode bad = plan();
                ((ObjectNode) bad.at(path)).put(key, "unexpected");
                rejected("WORKFLOW", bad.toString());
            }
        }
    }

    @Test void rejectsDanglingFieldsConflictsAndMalformedOrPartiallyWiredBranches() {
        for (String[] invalid : new String[][] {
                {"/merge", "type", "FULL"}, {"/merge", "left", "id"}, {"/merge", "right", "customer_id"},
                {"/sources/0/mappings/0", "target", "CUSTOMER_ID"}, {"/sources/0/mappings/0", "target", "matched_id"},
                {"/sources/1", "table", "select 1"}, {"/sources/1", "schema", "pg_catalog"},
                {"/sources/1/mappings/0", "source", "secret"}, {"/route", "field", "id"}, {"/route", "op", "SQL"},
                {"/route", "value", "unexpected"}, {"/targets/1/mappings/0", "source", "unknown"},
                {"/targets/0/mappings/0", "target", "${column}"}, {"/targets/0", "table", "SUMMARY"}}) {
            ObjectNode bad = plan();
            ((ObjectNode) bad.at(invalid[0])).put(invalid[1], invalid[2]);
            rejected("WORKFLOW", bad.toString());
        }
        ObjectNode bad = plan();
        bad.remove("route");
        rejected("WORKFLOW", bad.toString());
        bad = plan();
        bad.withArray("targets").remove(1);
        rejected("WORKFLOW", bad.toString());
        bad = plan();
        bad.withArray("sources").add(bad.at("/sources/0").deepCopy());
        rejected("WORKFLOW", bad.toString());
        bad = plan();
        ((ArrayNode) bad.at("/sources/0/mappings")).removeAll();
        rejected("WORKFLOW", bad.toString());
        bad = union();
        ((ObjectNode) bad.at("/sources/1/mappings/0")).put("target", "customer_id");
        ((ObjectNode) bad.at("/sources/1/mappings/1")).put("target", "order_id");
        rejected("WORKFLOW", bad.toString());
        bad = plan();
        bad.putObject("route").put("op", "EQ").put("field", "order_id").put("value", "SELECT 1");
        rejected("WORKFLOW", bad.toString());
    }
}

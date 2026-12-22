package com.sqlmanager.service.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.service.etl.EtlGraphContract;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.StringJoiner;
import java.util.UUID;

import static com.sqlmanager.service.ai.AiDraftService.invalid;
import static com.sqlmanager.service.ai.AiDraftService.name;
import static com.sqlmanager.service.etl.EtlGraphContract.fields;
import static com.sqlmanager.service.etl.EtlGraphContract.text;

/** Per-response builder. Only the server chooses kinds, bindings, input/output ports and topology. */
final class AiDraftWorkflow {
    private final ObjectNode graph = JsonNodeFactory.instance.objectNode().put("protocolVersion", 2);
    private final ArrayNode nodes = graph.putArray("nodes");
    private final ArrayNode edges = graph.putArray("edges");
    private final ArrayNode changes;
    private final ArrayNode missing;
    private final boolean zh;
    // A fixed name might already refer to a real deployment binding. Never reuse one across drafts.
    private final String placeholder = "AI_UNBOUND_" + UUID.randomUUID().toString().replace("-", "") + "_";

    AiDraftWorkflow(ArrayNode changes, ArrayNode missing, boolean zh) {
        this.changes = changes;
        this.missing = missing;
        this.zh = zh;
    }

    ObjectNode compile(ObjectNode input) {
        fields(input, "answer", "sources", "merge", "route", "targets");
        JsonNode sources = array(input, "sources", 2, 2);
        boolean routed = input.has("route");
        int sinks = routed ? 2 : 1;
        JsonNode targets = array(input, "targets", sinks, sinks);
        List<String> left = source(sources.get(0), 1);
        List<String> right = source(sources.get(1), 2);
        List<String> output = merge(input.get("merge"), left, right);
        if (routed) route(input.get("route"), output);
        String previous = null;
        for (int i = 0; i < sinks; i++) {
            String port = !routed ? "out" : (i == 0 ? "case_0" : "default");
            String map = "outputMap" + (i + 1);
            String sink = "target" + (i + 1);
            JsonNode target = targets.get(i);
            mappings(map, target, output);
            String table = endpoint(sink, target, false);
            if (table.equalsIgnoreCase(previous)) throw invalid();
            previous = table;
            edge(routed ? "route" : "merge", port, map, "in");
            edge(map, "out", sink, "in");
            describe(port + " → " + table, target);
        }
        missing.add(zh ? "请核对源列、类型、空值和现有目标表；不建表、不执行。各目标独立提交。"
                : "Check columns, types, nullability and existing targets. No DDL or execution. Targets commit independently.");
        return EtlGraphContract.validate(graph);
    }

    private List<String> source(JsonNode source, int index) {
        String id = "source" + index;
        String table = endpoint(id, source, true);
        List<String> columns = mappings("inputMap" + index, source, null);
        edge(id, "out", "inputMap" + index, "in");
        describe((zh ? "来源 " : "Source ") + index + ": " + table, source);
        return columns;
    }

    private String endpoint(String id, JsonNode spec, boolean source) {
        fields(spec, "schema", "table", "mappings");
        String table = identifier(spec, "table");
        String schema = spec.has("schema") ? text(spec, "schema", 64, true) : "";
        if (!schema.isEmpty()) name(schema);
        String qualified = schema.isEmpty() ? table : schema + "." + table;
        String ref = placeholder + id;
        node(id, source ? "JDBC_SOURCE" : "JDBC_SINK").put("schema", schema).put("table", table).put("dataSourceRef", ref);
        missing.add((zh ? "请重新绑定 " : "Rebind ") + qualified + " (" + ref + ")");
        return qualified;
    }

    private List<String> mappings(String id, JsonNode spec, List<String> upstream) {
        JsonNode rows = array(spec, "mappings", 1, 16);
        ArrayNode mappings = node(id, "MAP").putArray("mappings");
        List<String> names = new ArrayList<>();
        for (JsonNode row : rows) {
            fields(row, "source", "target");
            String from = identifier(row, "source");
            String to = identifier(row, "target");
            if (upstream != null && !upstream.contains(from)) throw invalid();
            addDistinct(names, to);
            mappings.addObject().put("source", from).put("target", to);
        }
        return names;
    }

    private static void addDistinct(List<String> names, String field) {
        for (String other : names) if (other.equalsIgnoreCase(field)) throw invalid();
        names.add(field);
    }

    private void describe(String title, JsonNode spec) {
        StringJoiner mappings = new StringJoiner(", ");
        for (JsonNode row : spec.get("mappings")) {
            mappings.add(row.get("source").textValue() + " → " + row.get("target").textValue());
        }
        changes.add(title + " · MAP: " + mappings);
    }

    private List<String> merge(JsonNode spec, List<String> left, List<String> right) {
        String type = text(spec, "type", 16, false);
        if ("UNION_ALL".equals(type)) {
            fields(spec, "type");
            if (!left.equals(right)) throw invalid();
            node("merge", type);
            edge("inputMap1", "out", "merge", "in0");
            edge("inputMap2", "out", "merge", "in1");
            changes.add(zh ? "UNION_ALL：按映射列顺序追加，保留重复行。" : "UNION_ALL: append by mapped position, retaining duplicates.");
            missing.add(zh ? "核对两侧同位置的字段类型。" : "Verify compatible types at each position.");
            return left;
        }
        fields(spec, "type", "left", "right");
        if (!"LEFT".equals(type) && !"INNER".equals(type)) throw invalid();
        String a = identifier(spec, "left");
        String b = identifier(spec, "right");
        if (!left.contains(a) || !right.contains(b)) throw invalid();
        List<String> output = new ArrayList<>(left);
        for (String field : right) addDistinct(output, field);
        node("merge", "JOIN").put("type", type).putArray("keys").addObject().put("left", a).put("right", b);
        edge("inputMap1", "out", "merge", "left");
        edge("inputMap2", "out", "merge", "right");
        String unmatched = "LEFT".equals(type) ? (zh ? "未匹配的右列为空。" : "Unmatched right fields become NULL.")
                : (zh ? "仅保留匹配记录。" : "Keep matching rows only.");
        changes.add(type + " JOIN: " + a + " = " + b + ". " + unmatched);
        missing.add(zh ? "核对连接键类型及右键唯一性，一对多会增加结果行。"
                : "Verify key types and right-key uniqueness. Multiple matches expand rows.");
        return output;
    }

    private void route(JsonNode spec, List<String> output) {
        String field = identifier(spec, "field");
        if (!output.contains(field)) throw invalid();
        String op = text(spec, "op", 16, false);
        ObjectNode config = node("route", "ROUTE").put("matchMode", "FIRST_MATCH").put("defaultPort", "default");
        ObjectNode test = config.putArray("cases").addObject().put("port", "case_0").putObject("predicate")
                .put("op", op).put("field", field);
        String condition = field + " " + op;
        if ("IS_NULL".equals(op) || "IS_NOT_NULL".equals(op)) {
            fields(spec, "op", "field");
        } else {
            fields(spec, "op", "field", "value");
            if (!Arrays.asList("EQ", "NE", "LT", "LE", "GT", "GE").contains(op)) throw invalid();
            JsonNode value = spec.path("value");
            if (value.isTextual()) {
                String literal = value.textValue();
                if (!literal.matches("[a-zA-Z0-9_\\p{IsHan}-]{1,64}") || AiDraftService.sensitive(literal)) throw invalid();
            } else if (!value.isBoolean() && !(value.isIntegralNumber() && value.canConvertToInt())) {
                throw invalid();
            }
            test.set("value", value);
            condition += " " + value;
        }
        edge("merge", "out", "route", "in");
        changes.add("ROUTE: " + condition + " → case_0" + (zh ? "，其余 → default" : ", otherwise → default"));
    }

    private ObjectNode node(String id, String kind) {
        return nodes.addObject().put("id", id).put("kind", kind).putObject("config");
    }

    private void edge(String from, String out, String to, String in) {
        edges.addObject().put("id", "edge" + (edges.size() + 1)).put("source", from).put("sourcePort", out)
                .put("target", to).put("targetPort", in);
    }

    private static String identifier(JsonNode spec, String key) {
        return name(text(spec, key, 64, false));
    }

    private static JsonNode array(JsonNode spec, String key, int min, int max) {
        JsonNode array = spec.path(key);
        if (!array.isArray() || array.size() < min || array.size() > max) throw invalid();
        return array;
    }
}

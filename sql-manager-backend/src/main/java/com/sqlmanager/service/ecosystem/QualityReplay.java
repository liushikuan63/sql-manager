package com.sqlmanager.service.ecosystem;

import com.fasterxml.jackson.databind.JsonNode;
import com.sqlmanager.service.etl.EtlFlowException;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAccessor;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

/** The published quality contract permits one ASSERT and identity mappings only. */
final class QualityReplay {
    private final JsonNode fields, predicate;
    private final Map<String, JsonNode> byName = new HashMap<>();
    private final int maxFieldBytes;

    QualityReplay(JsonNode snapshot) {
        JsonNode plan = snapshot.path("plan"), sink = plan.path("sink"), step = plan.at("/steps/0");
        fields = plan.at("/source/fields");
        predicate = step.at("/config/predicate");
        maxFieldBytes = Math.min(plan.at("/reject/budget/maxFieldBytes").asInt(), plan.at("/budgets/maxValueBytes").asInt());
        if (snapshot.path("protocolVersion").intValue() != 2 || !fields.isArray() || fields.size() == 0
                || maxFieldBytes < 1 || maxFieldBytes > 1048576 || !fields.equals(plan.at("/reject/recordFields"))
                || !"ASSERT".equals(step.path("kind").asText()) || plan.path("steps").size() != 1
                || !"REJECT".equals(step.at("/config/quality/action").asText()) || !predicate.isObject()
                || !"INSERT".equals(plan.at("/budgets/writeMode").asText())
                || snapshot.path("connections").size() != 1 || snapshot.path("targetKeys").size() != 2
                || !sink.path("tableIdentity").asText().matches("[0-9a-f]{64}")
                || !sink.path("tableIdentity").equals(snapshot.at("/targetKeys/0"))
                || !sink.path("serverIdentity").asText().matches("[0-9a-f]{64}")
                || !plan.path("mappings").isArray() || plan.path("mappings").size() != fields.size()) throw unsupported();
        for (int i = 0; i < fields.size(); i++) {
            JsonNode field = fields.get(i), mapping = plan.get("mappings").get(i);
            String name = field.path("name").asText();
            if (name.isEmpty() || byName.put(name, field) != null || !name.equals(mapping.path("source").asText())
                    || !name.equals(mapping.path("target").asText())) throw unsupported();
        }
    }

    JsonNode fields() { return fields.deepCopy(); }

    void validateAndConvert(Map<String, Object> row) {
        if (!byName.keySet().equals(row.keySet())) throw invalid();
        try {
            row.replaceAll((name, value) -> scalar(byName.get(name), value));
            // SQL UNKNOWN is not a successful assertion, including under NOT.
            if (!Boolean.TRUE.equals(test(predicate, row))) throw invalid();
        } catch (RuntimeException badValue) { throw invalid(); }
    }

    private Object scalar(JsonNode field, Object value) {
        if (value == null) {
            if (!field.path("nullable").booleanValue()) throw invalid();
            return null;
        }
        if (!(value instanceof String || value instanceof Number || value instanceof Boolean)) throw invalid();
        String text = value.toString();
        if (text.length() > maxFieldBytes || text.getBytes(StandardCharsets.UTF_8).length > maxFieldBytes
                || !StandardCharsets.UTF_8.newEncoder().canEncode(text)) throw invalid();
        String type = field.path("type").asText();
        switch (type) {
            case "INT64":
                if (!text.matches("0|-?[1-9][0-9]{0,18}")) throw invalid();
                return Long.valueOf(text);
            case "DECIMAL":
                if (text.length() > 4096 || value instanceof Double || value instanceof Float) throw invalid();
                BigDecimal decimal = new BigDecimal(text);
                long integerDigits = decimal.signum() == 0 ? 0 : Math.max(0L, (long) decimal.precision() - decimal.scale());
                int scale = field.path("scale").intValue();
                if (decimal.scale() > scale || integerDigits > field.path("precision").intValue() - scale) throw invalid();
                return decimal.signum() == 0 ? BigDecimal.ZERO : decimal;
            case "BOOLEAN":
                if (!(value instanceof Boolean)) throw invalid();
                return value;
            default:
                if (!(value instanceof String)) throw invalid();
        }
        if ("STRING".equals(type)) {
            if (text.codePointCount(0, text.length()) > field.path("maxLength").asInt()) throw invalid();
            return text;
        }
        if ("BINARY".equals(type)) {
            byte[] bytes = Base64.getDecoder().decode(text);
            if (bytes.length > field.path("maxLength").asInt() || !Base64.getEncoder().encodeToString(bytes).equals(text)) throw invalid();
            return bytes;
        }
        if (text.length() > 64) throw invalid();
        int quantum = 1;
        int digits = field.path("fractionalSecondPrecision").intValue();
        if (digits < 0 || digits > 9) throw invalid();
        for (int i = digits; i < 9; i++) quantum *= 10;
        switch (type) {
            case "DATE": return LocalDate.parse(text);
            case "TIME":
                LocalTime time = LocalTime.parse(text);
                if (time.getNano() % quantum != 0) throw invalid();
                return time;
            case "LOCAL_DATETIME":
                LocalDateTime local = LocalDateTime.parse(text);
                if (local.getNano() % quantum != 0) throw invalid();
                return local;
            case "INSTANT":
                TemporalAccessor parsed = DateTimeFormatter.ISO_INSTANT.parse(text);
                Instant instant = Instant.from(parsed);
                int separator = text.indexOf('T');
                if (separator < 0 || text.startsWith("24:", separator + 1)
                        || Boolean.TRUE.equals(parsed.query(DateTimeFormatter.parsedLeapSecond()))
                        || instant.getNano() % quantum != 0) throw invalid();
                return instant;
            default: throw invalid();
        }
    }

    private Boolean test(JsonNode node, Map<String, Object> row) {
        String op = node.path("op").asText();
        if ("AND".equals(op) || "OR".equals(op)) {
            boolean and = "AND".equals(op), unknown = false;
            if (node.path("args").size() < 2) throw invalid();
            for (JsonNode arg : node.get("args")) {
                Boolean result = test(arg, row);
                if (result == null) unknown = true;
                else if (result != and) return result;
            }
            return unknown ? null : Boolean.valueOf(and);
        }
        if ("NOT".equals(op)) {
            Boolean inner = test(node.get("arg"), row);
            return inner == null ? null : Boolean.valueOf(!inner);
        }
        String name = node.path("field").asText();
        if (!row.containsKey(name)) throw invalid();
        Object actual = row.get(name);
        if ("IS_NULL".equals(op)) return actual == null;
        if ("IS_NOT_NULL".equals(op)) return actual != null;
        if (actual == null) return null;
        JsonNode literal = node.get("value");
        Object value = literal.isNumber() ? literal.decimalValue() : literal.isBoolean() ? literal.booleanValue() : literal.textValue();
        int cmp = compare(actual, scalar(byName.get(name), value));
        switch (op) {
            case "EQ": return cmp == 0;
            case "NE": return cmp != 0;
            case "GT": return cmp > 0;
            case "GE": return cmp >= 0;
            case "LT": return cmp < 0;
            case "LE": return cmp <= 0;
            default: throw invalid();
        }
    }

    @SuppressWarnings("unchecked")
    private static int compare(Object actual, Object expected) {
        if (actual instanceof byte[]) return Arrays.equals((byte[]) actual, (byte[]) expected) ? 0 : 1;
        if (!(actual instanceof String)) return ((Comparable<Object>) actual).compareTo(expected);
        // Worker compares Unicode code points, not UTF-16 code units.
        String a = (String) actual, b = (String) expected;
        int i = 0;
        while (i < a.length() && i < b.length()) {
            int left = a.codePointAt(i), right = b.codePointAt(i);
            if (left != right) return Integer.compare(left, right);
            i += Character.charCount(left);
        }
        return Integer.compare(a.length(), b.length());
    }

    private static EtlFlowException unsupported() { return new EtlFlowException("ETL_REPLAY_UNSUPPORTED", 422); }
    private static EtlFlowException invalid() { return new EtlFlowException("ETL_INVALID_ARGUMENT", 400); }
}

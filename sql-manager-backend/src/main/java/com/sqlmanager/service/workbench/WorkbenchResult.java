package com.sqlmanager.service.workbench;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;

import java.io.IOException;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** One positional JDBC projection for the grid, CSV and JSON. Labels are not identifiers. */
final class WorkbenchResult {
    // The application's global NON_NULL policy must not omit a selected NULL from the wire format.
    @JsonSerialize(using = ResultRowSerializer.class)
    private static final class ResultRow extends LinkedHashMap<String, String> {
        private static final long serialVersionUID = 1L;
    }

    public static final class ResultRowSerializer extends JsonSerializer<Map<String, String>> {
        @Override
        public void serialize(Map<String, String> row, JsonGenerator output, SerializerProvider serializers)
                throws IOException {
            output.writeStartObject();
            for (Map.Entry<String, String> column : row.entrySet()) {
                if (column.getValue() == null) output.writeNullField(column.getKey());
                else output.writeStringField(column.getKey(), column.getValue());
            }
            output.writeEndObject();
        }
    }

    private final List<Map<String, Object>> columns = new ArrayList<>();
    private final List<Map<String, String>> rows = new ArrayList<>();
    private final List<String> keys = new ArrayList<>();
    private final int maxRows;
    private boolean truncated;
    private Long affectedRows;

    WorkbenchResult(int maxRows) {
        this.maxRows = maxRows;
    }

    void updated(int count) {
        affectedRows = Math.max(0L, count);
    }

    long rowCount() {
        return affectedRows == null ? rows.size() : affectedRows;
    }

    void read(ResultSet rs) throws SQLException {
        ResultSetMetaData meta = rs.getMetaData();
        int count = meta.getColumnCount();
        // Reserve ALL original names first: id,id,id_2 must not rename the real id_2.
        Set<String> reserved = new HashSet<>();
        for (int i = 1; i <= count; i++) {
            Map<String, Object> col = new LinkedHashMap<>();
            String label = meta.getColumnLabel(i);
            if (label == null) label = "";
            reserved.add(label);
            col.put("ordinal", i);
            col.put("name", meta.getColumnName(i));
            col.put("label", label);
            col.put("typeName", meta.getColumnTypeName(i));
            columns.add(col);
        }
        Map<String, Integer> nextSuffix = new HashMap<>();
        for (Map<String, Object> col : columns) {
            String label = (String) col.get("label");
            String key = label;
            int suffix = nextSuffix.getOrDefault(label, 1);
            if (suffix > 1) {
                do {
                    key = label + "_" + suffix++;
                } while (!reserved.add(key));
            } else {
                suffix++;
            }
            nextSuffix.put(label, suffix);
            keys.add(key);
            col.put("key", key);
        }
        while (rs.next()) {
            if (rows.size() == maxRows) {
                truncated = true;
                break;
            }
            Map<String, String> row = new ResultRow();
            for (int i = 0; i < count; i++) {
                Object value = rs.getObject(i + 1);
                row.put(keys.get(i), value == null ? null : String.valueOf(value));
            }
            rows.add(row);
        }
    }

    Map<String, Object> response(String format, ObjectMapper json) throws Exception {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("columns", columns);
        out.put("maxRows", maxRows);
        out.put("truncated", truncated);
        if (format == null) {
            out.put("rowCount", rowCount());
            out.put("rows", rows);
            if (affectedRows != null) out.put("affectedRows", affectedRows);
        } else {
            boolean asJson = "JSON".equals(format);
            out.put("rowCount", rows.size());
            out.put("format", format);
            out.put("fileName", asJson ? "workbench-export.json" : "workbench-export.csv");
            out.put("contentType", asJson ? "application/json;charset=UTF-8" : "text/csv;charset=UTF-8");
            out.put("content", asJson ? json.writerWithDefaultPrettyPrinter().writeValueAsString(rows) : csv());
        }
        return out;
    }

    private String csv() {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < columns.size(); i++) {
            if (i > 0) out.append(',');
            appendField(out, (String) columns.get(i).get("label"));
        }
        out.append('\n');
        for (Map<String, String> row : rows) {
            for (int i = 0; i < keys.size(); i++) {
                if (i > 0) out.append(',');
                appendField(out, row.get(keys.get(i)));
            }
            out.append('\n');
        }
        return out.toString();
    }

    private static void appendField(StringBuilder out, String value) {
        // Match the in-memory snapshot: bare empty fields are NULL, quoted ones are empty text.
        if (value == null) return;
        if (value.isEmpty() || value.contains(",") || value.contains("\"") || value.contains("\n") || value.contains("\r")) {
            out.append('"').append(value.replace("\"", "\"\"")).append('"');
        } else {
            out.append(value);
        }
    }
}

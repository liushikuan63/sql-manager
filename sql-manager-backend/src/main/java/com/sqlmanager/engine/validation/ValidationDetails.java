package com.sqlmanager.engine.validation;

import java.util.LinkedHashMap;
import java.util.Map;

/** Bounded, structured presentation details; these are not executable repair instructions. */
final class ValidationDetails {
    static final int LIMIT = 100;
    private ValidationDetails() { }

    static void add(ValidationExecutor.ValidationContext context, String kind, Object key,
                    String column, Object source, Object target) {
        if (context.getDetails().size() >= LIMIT) { context.setDetailsTruncated(true); return; }
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("diffType", kind); row.put("pkValue", display(key)); row.put("column", column);
        row.put("srcValue", display(source)); row.put("destValue", display(target));
        context.getDetails().add(row);
    }

    static String display(Object value) {
        if (value == null) return null;
        String text;
        if (value instanceof byte[]) {
            byte[] bytes = (byte[]) value;
            StringBuilder hex = new StringBuilder("0x");
            for (int i = 0; i < Math.min(bytes.length, 100); i++) hex.append(String.format("%02x", bytes[i] & 255));
            text = hex.toString() + (bytes.length > 100 ? "…" : "");
        } else text = String.valueOf(value);
        return text.length() > 256 ? text.substring(0, 256) + "…" : text;
    }
}

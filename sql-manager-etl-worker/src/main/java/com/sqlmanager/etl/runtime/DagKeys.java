package com.sqlmanager.etl.runtime;

import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.core.TypedRecord;
import com.sqlmanager.etl.core.ValueType;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Equality and hash-key rules shared by LOOKUP and JOIN (contract section 5). */
final class DagKeys {
    private DagKeys() { }

    /** Normalized key component: DECIMAL ignores scale (1.0 == 1.00); everything else is natural. */
    static Object component(RecordSnapshotSupport.FieldSpec spec, Object value) {
        return spec.field().type() == ValueType.DECIMAL
                ? ((BigDecimal) value).stripTrailingZeros().toPlainString() : value;
    }

    /** Tuple key; returns null when any component is null so NULL keys never match. */
    static List<Object> key(List<RecordSnapshotSupport.FieldSpec> fields, List<Integer> indexes, TypedRecord row) {
        List<Object> parts = new ArrayList<>(indexes.size());
        for (int i = 0; i < indexes.size(); i++) {
            Object value = row.get(indexes.get(i));
            if (value == null) return null;
            parts.add(component(fields.get(indexes.get(i)), value));
        }
        return List.copyOf(parts);
    }

    static boolean compatible(RecordSnapshotSupport.FieldSpec left, RecordSnapshotSupport.FieldSpec right) {
        if (left.field().type() != right.field().type() || left.field().type() == ValueType.BINARY) return false;
        return left.field().type() != ValueType.DECIMAL
                || Objects.equals(left.field().precision(), right.field().precision())
                && Objects.equals(left.field().scale(), right.field().scale());
    }

    static int index(RecordSchema schema, String name) throws IOException {
        try {
            return schema.indexOf(name);
        } catch (IllegalArgumentException missing) {
            throw WorkerJson.invalid();
        }
    }

    /** Same lexical identity as {@link WorkerJson#identifier}, for a bare JSON array element. */
    static String identifier(JsonNode value) throws IOException {
        if (value == null || !value.isTextual()) throw WorkerJson.invalid();
        String text = value.textValue();
        if (text.isBlank() || text.length() > 128) throw WorkerJson.invalid();
        for (int i = 0; i < text.length(); i++) {
            if (Character.isISOControl(text.charAt(i)) || Character.isSurrogate(text.charAt(i))) throw WorkerJson.invalid();
        }
        return text;
    }
}

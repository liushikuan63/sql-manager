package com.sqlmanager.etl.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Immutable ordered fields and an exact-name index. An empty schema is permitted. */
public final class RecordSchema {
    private final List<FieldDefinition> fields;
    private final Map<String, Integer> indexes;

    public RecordSchema(List<FieldDefinition> fields) {
        if (fields == null) {
            throw new IllegalArgumentException("Schema fields are required");
        }
        List<FieldDefinition> snapshot = new ArrayList<>(fields);
        Map<String, Integer> byName = new HashMap<>();
        for (int i = 0; i < snapshot.size(); i++) {
            FieldDefinition field = snapshot.get(i);
            if (field == null) {
                throw new IllegalArgumentException("Schema must not contain null fields");
            }
            if (byName.putIfAbsent(field.name(), i) != null) {
                throw new IllegalArgumentException("Duplicate field name: " + field.name());
            }
        }
        this.fields = List.copyOf(snapshot);
        this.indexes = Map.copyOf(byName);
    }

    public List<FieldDefinition> fields() {
        return fields;
    }

    public int size() {
        return fields.size();
    }

    public FieldDefinition field(int index) {
        return fields.get(index);
    }

    public FieldDefinition field(String name) {
        return fields.get(indexOf(name));
    }

    public int indexOf(String name) {
        Integer index = name == null ? null : indexes.get(name);
        if (index == null) {
            throw new IllegalArgumentException("Unknown field name: " + name);
        }
        return index;
    }

    @Override
    public boolean equals(Object other) {
        return this == other || other instanceof RecordSchema schema && fields.equals(schema.fields);
    }

    @Override
    public int hashCode() {
        return fields.hashCode();
    }
}

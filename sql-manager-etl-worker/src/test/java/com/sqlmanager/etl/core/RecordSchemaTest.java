package com.sqlmanager.etl.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class RecordSchemaTest {
    @Test
    void declaresOnlyTheNineStrictValueTypes() {
        assertArrayEquals(new ValueType[]{ValueType.BOOLEAN, ValueType.INT64, ValueType.DECIMAL,
                ValueType.STRING, ValueType.BINARY, ValueType.DATE, ValueType.TIME,
                ValueType.LOCAL_DATETIME, ValueType.INSTANT}, ValueType.values());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\t", "\n"})
    void rejectsMissingOrBlankFieldNames(String name) {
        assertThrows(IllegalArgumentException.class,
                () -> new FieldDefinition(name, ValueType.STRING, true));
    }

    @Test
    void rejectsMissingType() {
        assertThrows(IllegalArgumentException.class, () -> new FieldDefinition("a", null, true));
    }

    @Test
    void decimalRequiresExplicitPrecisionAndScale() {
        assertThrows(IllegalArgumentException.class,
                () -> new FieldDefinition("amount", ValueType.DECIMAL, true));
        assertThrows(IllegalArgumentException.class,
                () -> new FieldDefinition("amount", ValueType.DECIMAL, true, null, 2));
        assertThrows(IllegalArgumentException.class,
                () -> new FieldDefinition("amount", ValueType.DECIMAL, true, 65, null));
    }

    @ParameterizedTest
    @EnumSource(value = ValueType.class, mode = EnumSource.Mode.EXCLUDE, names = "DECIMAL")
    void rejectsDecimalConstraintsOnOtherTypes(ValueType type) {
        assertThrows(IllegalArgumentException.class,
                () -> new FieldDefinition("a", type, true, 65, 30));
    }

    @ParameterizedTest
    @CsvSource({"0,0", "-1,0", "1001,0", "10,-1", "10,11"})
    void rejectsInvalidDecimalMetadata(int precision, int scale) {
        assertThrows(IllegalArgumentException.class,
                () -> FieldDefinition.decimal("a", true, precision, scale));
    }

    @Test
    void supportsLargeExplicitDecimalMetadata() {
        assertEquals(1000, FieldDefinition.MAX_DECIMAL_PRECISION);
        FieldDefinition field = FieldDefinition.decimal("金额", true, 1000, 500);
        assertEquals("金额", field.name());
        assertEquals(ValueType.DECIMAL, field.type());
        assertTrue(field.nullable());
        assertEquals(1000, field.precision());
        assertEquals(500, field.scale());
    }

    @Test
    void schemaDefensivelySnapshotsFieldsAndIndexesByExactName() {
        FieldDefinition id = new FieldDefinition("id", ValueType.INT64, false);
        FieldDefinition label = new FieldDefinition("中文名称", ValueType.STRING, true);
        List<FieldDefinition> input = new ArrayList<>(List.of(id, label));
        RecordSchema schema = new RecordSchema(input);
        input.clear();
        assertEquals(2, schema.size());
        assertEquals(List.of(id, label), schema.fields());
        assertSame(id, schema.field(0));
        assertSame(label, schema.field("中文名称"));
        assertEquals(1, schema.indexOf("中文名称"));
        assertThrows(UnsupportedOperationException.class, () -> schema.fields().clear());
        assertThrows(UnsupportedOperationException.class, () -> schema.fields().set(0, label));
        assertThrows(IllegalArgumentException.class, () -> schema.field("missing"));
        assertThrows(IllegalArgumentException.class, () -> schema.indexOf(null));
        assertEquals(schema, new RecordSchema(List.of(id, label)));
        assertEquals(schema.hashCode(), new RecordSchema(List.of(id, label)).hashCode());
    }

    @Test
    void rejectsDuplicateNamesNullListsAndNullFields() {
        FieldDefinition a = new FieldDefinition("a", ValueType.STRING, true);
        assertThrows(IllegalArgumentException.class, () -> new RecordSchema(null));
        assertThrows(IllegalArgumentException.class, () -> new RecordSchema(Arrays.asList(a, null)));
        assertThrows(IllegalArgumentException.class, () -> new RecordSchema(List.of(a,
                new FieldDefinition("a", ValueType.INT64, false))));
    }

    @Test
    void emptySchemaHasAValidEmptyRow() {
        RecordSchema schema = new RecordSchema(List.of());
        assertEquals(0, schema.size());
        assertTrue(new TypedRecord(schema, List.of()).values().isEmpty());
    }
}

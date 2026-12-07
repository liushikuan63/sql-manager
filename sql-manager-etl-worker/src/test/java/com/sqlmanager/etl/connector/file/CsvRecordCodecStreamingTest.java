package com.sqlmanager.etl.connector.file;

import com.sqlmanager.etl.core.FieldDefinition;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.core.TypedRecord;
import com.sqlmanager.etl.core.ValueType;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CsvRecordCodecStreamingTest {
    @Test void incrementalWriterMatchesIterableWriterAndEnforcesLifecycle() throws Exception {
        CsvRecordCodec codec = new CsvRecordCodec();
        RecordSchema schema = new RecordSchema(List.of(new FieldDefinition("id", ValueType.INT64, false),
                new FieldDefinition("text", ValueType.STRING, true)));
        List<TypedRecord> records = List.of(
                new TypedRecord(schema, List.of(1L, "comma,quote\"")),
                new TypedRecord(schema, java.util.Arrays.asList(2L, null)));
        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        assertEquals(records.size(), codec.write(expected, schema, RecordFileLimits.defaults(), records));
        ByteArrayOutputStream incremental = new ByteArrayOutputStream();
        CsvRecordCodec.Writer writer = codec.beginWrite(incremental, schema, RecordFileLimits.defaults());
        writer.write(records.get(0));
        assertEquals(1, writer.rowsWritten());
        writer.write(records.get(1));
        assertEquals(2, writer.finish());
        assertEquals(expected.toString(StandardCharsets.UTF_8), incremental.toString(StandardCharsets.UTF_8));
        assertThrows(IllegalArgumentException.class, () -> writer.write(records.get(0)));
        assertEquals(2, writer.finish());
    }

    @Test void incrementalWriterRejectsBudgetExceededBeforeEmittingThatRow() throws Exception {
        CsvRecordCodec codec = new CsvRecordCodec();
        RecordSchema schema = new RecordSchema(List.of(new FieldDefinition("text", ValueType.STRING, true)));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        CsvRecordCodec.Writer writer = codec.beginWrite(bytes, schema, new RecordFileLimits(6, 1, 4, 6));
        assertThrows(IllegalArgumentException.class,
                () -> writer.write(new TypedRecord(schema, List.of("🙂"))));
        assertEquals("text\r\n", bytes.toString(StandardCharsets.UTF_8));
        assertEquals(0, writer.rowsWritten());
    }
}

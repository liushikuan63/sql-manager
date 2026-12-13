package com.sqlmanager.etl.connector.file;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class RecordFileLimitsTest {
    @Test
    void defaultsAreImmutableValueBudgetsWithinHardCaps() {
        RecordFileLimits limits = RecordFileLimits.defaults();
        assertEquals(new RecordFileLimits(64L * 1024 * 1024, 100_000, 1024 * 1024, 8 * 1024 * 1024), limits);
        assertEquals(limits.hashCode(), RecordFileLimits.defaults().hashCode());
        assertEquals(RecordFileLimits.MAX_BYTES, limits.maxBytes());
        assertEquals(RecordFileLimits.MAX_ROWS, limits.maxRows());
        assertEquals(RecordFileLimits.MAX_FIELD_BYTES, limits.maxFieldBytes());
        assertEquals(RecordFileLimits.MAX_RECORD_BYTES, limits.maxRecordBytes());
    }

    @Test
    void minimumAndOrderedEqualBoundariesAreValid() {
        assertEquals(1, new RecordFileLimits(1, 1, 1, 1).maxBytes());
        assertEquals(8, new RecordFileLimits(8, 2, 8, 8).maxRecordBytes());
    }

    @ParameterizedTest
    @MethodSource("invalidBudgets")
    void rejectsInvalidBudgetsWithoutValuesOrCauses(long bytes, long rows, int field, int record) {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> new RecordFileLimits(bytes, rows, field, record));
        assertEquals("LIMIT_CONFIG", error.getMessage());
        assertNull(error.getCause());
    }

    static Stream<Arguments> invalidBudgets() {
        return Stream.of(
                Arguments.of(0L, 1L, 1, 1), Arguments.of(-1L, 1L, 1, 1),
                Arguments.of(RecordFileLimits.MAX_BYTES + 1, 1L, 1, 1),
                Arguments.of(Long.MAX_VALUE, 1L, 1, 1),
                Arguments.of(10L, 0L, 1, 1), Arguments.of(10L, -1L, 1, 1),
                Arguments.of(10L, RecordFileLimits.MAX_ROWS + 1, 1, 1),
                Arguments.of(10L, Long.MAX_VALUE, 1, 1),
                Arguments.of(10L, 1L, 0, 1), Arguments.of(10L, 1L, -1, 1),
                Arguments.of(RecordFileLimits.MAX_BYTES, 1L, RecordFileLimits.MAX_FIELD_BYTES + 1,
                        RecordFileLimits.MAX_RECORD_BYTES),
                Arguments.of(10L, 1L, 1, 0), Arguments.of(10L, 1L, 1, -1),
                Arguments.of(RecordFileLimits.MAX_BYTES, 1L, 1, RecordFileLimits.MAX_RECORD_BYTES + 1),
                Arguments.of(10L, 1L, 3, 2), Arguments.of(2L, 1L, 1, 3));
    }
}

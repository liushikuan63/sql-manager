package com.sqlmanager.etl.connector.jdbc;

import com.sqlmanager.etl.core.FieldDefinition;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.core.TypedRecord;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.Reader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.*;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.TimeZone;

final class JdbcValues {
    private JdbcValues() { }
    private static Calendar utc() { return Calendar.getInstance(TimeZone.getTimeZone("UTC")); }

    static TypedRecord read(ResultSet row, List<JdbcColumn> columns, JdbcDialect dialect,
                            JdbcBatchExecutor.Run run) throws Exception {
        List<Object> values = new ArrayList<>(columns.size());
        long rowBytes = 0;
        for (int index = 0; index < columns.size(); index++) {
            run.checkpoint();
            JdbcColumn column = columns.get(index);
            int i = index + 1;
            Object value = switch (column.field().type()) {
                case STRING -> text(row.getCharacterStream(i), run);
                case BINARY -> binary(row.getBinaryStream(i), run);
                case INT64 -> {
                    BigDecimal number = row.getBigDecimal(i);
                    yield number == null ? null : number.longValueExact();
                }
                case DECIMAL -> row.getBigDecimal(i);
                case BOOLEAN -> { boolean b = row.getBoolean(i); yield row.wasNull() ? null : b; }
                case DATE -> row.getObject(i, LocalDate.class);
                case TIME -> row.getObject(i, LocalTime.class);
                case LOCAL_DATETIME -> row.getObject(i, LocalDateTime.class);
                case INSTANT -> {
                    if (dialect == JdbcDialect.MYSQL8) {
                        Timestamp timestamp = row.getTimestamp(i, utc());
                        yield timestamp == null ? null : timestamp.toInstant();
                    }
                    OffsetDateTime timestamp = row.getObject(i, OffsetDateTime.class);
                    yield timestamp == null ? null : timestamp.toInstant();
                }
            };
            rowBytes += validate(column, value, dialect, run);
            if (rowBytes > run.budgets.maxBatchBytes()) throw new JdbcProblem(FailureCode.BATCH_LIMIT_EXCEEDED);
            values.add(value);
        }
        return new TypedRecord(new RecordSchema(columns.stream().map(JdbcColumn::field).toList()), values);
    }

    static long validate(JdbcColumn column, Object value, JdbcDialect dialect, JdbcBatchExecutor.Run run) throws JdbcProblem {
        try {
            // This is intentionally the same strict core validator used for source and mapped records.
            new TypedRecord(new RecordSchema(List.of(column.field())), java.util.Collections.singletonList(value));
            if (value == null) return 0;
            int nanos = switch (value) {
                case LocalTime time -> time.getNano();
                case LocalDateTime time -> time.getNano();
                case Instant time -> time.getNano();
                default -> 0;
            };
            if (value instanceof LocalTime || value instanceof LocalDateTime || value instanceof Instant) {
                int digits = column.fractionalSecondPrecision(dialect);
                if (digits < 0) throw new JdbcProblem(FailureCode.INVALID_VALUE);
                int factor = 1;
                for (int i = digits; i < 9; i++) factor *= 10;
                if (nanos % factor != 0) throw new JdbcProblem(FailureCode.INVALID_VALUE);
            }
            if (value instanceof Long number) {
                boolean valid = switch (column.jdbcType()) {
                    case java.sql.Types.TINYINT -> number >= Byte.MIN_VALUE && number <= Byte.MAX_VALUE;
                    case java.sql.Types.SMALLINT -> number >= Short.MIN_VALUE && number <= Short.MAX_VALUE;
                    case java.sql.Types.INTEGER -> number >= Integer.MIN_VALUE && number <= Integer.MAX_VALUE;
                    default -> true;
                };
                if (!valid) throw new JdbcProblem(FailureCode.INVALID_VALUE);
            }
            if (value instanceof String text && column.precision() > 0
                    && text.codePointCount(0, text.length()) > column.precision()) throw new JdbcProblem(FailureCode.INVALID_VALUE);
            if (value instanceof byte[] bytes && column.precision() > 0 && bytes.length > column.precision()) throw new JdbcProblem(FailureCode.INVALID_VALUE);
            if (dialect == JdbcDialect.MYSQL8) {
                LocalDate date = value instanceof LocalDate d ? d : value instanceof LocalDateTime d ? d.toLocalDate() : null;
                if (date != null && (date.getYear() < 1000 || date.getYear() > 9999)) throw new JdbcProblem(FailureCode.INVALID_VALUE);
            }
            long size = bytes(value);
            if (size > run.budgets.maxValueBytes()) throw new JdbcProblem(FailureCode.VALUE_LIMIT_EXCEEDED);
            return size;
        } catch (IllegalArgumentException e) {
            throw new JdbcProblem(FailureCode.INVALID_VALUE);
        }
    }

    static long bytes(Object value) {
        if (value == null) return 0;
        return switch (value) {
            case String text -> text.getBytes(StandardCharsets.UTF_8).length;
            case byte[] bytes -> bytes.length;
            case BigDecimal number -> number.toPlainString().getBytes(StandardCharsets.UTF_8).length;
            case Boolean ignored -> 1;
            case Long ignored -> 8;
            case LocalDate ignored -> 4;
            case LocalTime ignored -> 8;
            case LocalDateTime ignored -> 12;
            case Instant ignored -> 12;
            default -> throw new IllegalArgumentException("INVALID_VALUE");
        };
    }

    static void bind(PreparedStatement statement, int index, FieldDefinition field, Object value,
                     JdbcDialect dialect, int nullSqlType) throws java.sql.SQLException {
        if (value == null) { statement.setNull(index, nullSqlType); return; }
        switch (field.type()) {
            case BOOLEAN -> statement.setBoolean(index, (Boolean) value);
            case INT64 -> statement.setLong(index, (Long) value);
            case DECIMAL -> statement.setBigDecimal(index, (BigDecimal) value);
            case STRING -> statement.setString(index, (String) value);
            case BINARY -> statement.setBytes(index, (byte[]) value);
            case DATE -> statement.setObject(index, value, java.sql.Types.DATE);
            case TIME -> statement.setObject(index, value, java.sql.Types.TIME);
            case LOCAL_DATETIME -> statement.setObject(index, value, java.sql.Types.TIMESTAMP);
            case INSTANT -> {
                if (dialect == JdbcDialect.MYSQL8) statement.setTimestamp(index, Timestamp.from((Instant) value), utc());
                else statement.setObject(index, ((Instant) value).atOffset(ZoneOffset.UTC), java.sql.Types.TIMESTAMP_WITH_TIMEZONE);
            }
        }
    }

    private static String text(Reader reader, JdbcBatchExecutor.Run run) throws Exception {
        if (reader == null) return null;
        try (reader) {
            StringBuilder text = new StringBuilder();
            char[] buffer = new char[Math.min(2048, run.budgets.maxValueBytes() + 1)];
            long bytes = 0;
            char high = 0;
            int n;
            while ((n = reader.read(buffer)) != -1) {
                run.checkpoint();
                if (n == 0) continue;
                for (int i = 0; i < n; i++) {
                    char c = buffer[i];
                    if (high != 0) {
                        if (!Character.isLowSurrogate(c)) throw new JdbcProblem(FailureCode.INVALID_VALUE);
                        bytes += 4; high = 0;
                    } else if (Character.isHighSurrogate(c)) high = c;
                    else if (Character.isLowSurrogate(c)) throw new JdbcProblem(FailureCode.INVALID_VALUE);
                    else bytes += c <= 0x7f ? 1 : c <= 0x7ff ? 2 : 3;
                    if (bytes > run.budgets.maxValueBytes()) throw new JdbcProblem(FailureCode.VALUE_LIMIT_EXCEEDED);
                    text.append(c);
                }
            }
            if (high != 0) throw new JdbcProblem(FailureCode.INVALID_VALUE);
            return text.toString();
        }
    }

    private static byte[] binary(InputStream input, JdbcBatchExecutor.Run run) throws Exception {
        if (input == null) return null;
        try (input; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[Math.min(4096, run.budgets.maxValueBytes() + 1)];
            int n;
            while ((n = input.read(buffer, 0, Math.min(buffer.length, run.budgets.maxValueBytes() - output.size() + 1))) != -1) {
                run.checkpoint();
                if (n == 0) continue;
                if ((long) output.size() + n > run.budgets.maxValueBytes()) throw new JdbcProblem(FailureCode.VALUE_LIMIT_EXCEEDED);
                output.write(buffer, 0, n);
            }
            return output.toByteArray();
        }
    }
}

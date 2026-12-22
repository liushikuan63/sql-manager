package com.sqlmanager.engine.validation;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SamplingTemporalComparisonTest {

    @Test
    void matchingCivilTimestampsFromDifferentDriversAreEqualAtNanosecondPrecision() throws Exception {
        LocalDateTime local = LocalDateTime.parse("2026-11-07T12:30:00.123456789");
        assertEquals(1, validate(local, Timestamp.valueOf(local)).getResult());
        assertEquals(1, validate(Timestamp.valueOf(local), local).getResult());
        assertEquals(2, validate(local, Timestamp.valueOf(local.plusNanos(1))).getResult());
    }

    @Test
    void offsetTimestampsCompareInstantsAndDoNotHideAnEightHourDrift() throws Exception {
        OffsetDateTime utc = OffsetDateTime.parse("2026-11-07T12:30:00.123456Z");
        assertEquals(1, validate(utc, utc.withOffsetSameInstant(java.time.ZoneOffset.ofHours(8))).getResult());
        assertEquals(2, validate(utc, utc.plusHours(8)).getResult());
    }

    private ValidationExecutor.ValidationResult validate(Object sourceValue, Object targetValue) throws Exception {
        Connection source = mock(Connection.class);
        Connection target = mock(Connection.class);
        Statement sourceCount = count(source);
        Statement targetCount = count(target);
        Statement sample = mock(Statement.class);
        when(source.createStatement()).thenReturn(sourceCount, sample);
        when(target.createStatement()).thenReturn(targetCount);
        ResultSet sourceRows = mock(ResultSet.class);
        ResultSet targetRows = mock(ResultSet.class);
        ResultSetMetaData sourceMetadata = metadata();
        ResultSetMetaData targetMetadata = metadata();
        when(targetMetadata.getColumnCount()).thenReturn(3);
        when(targetRows.getInt(3)).thenReturn(0);
        when(sample.executeQuery(anyString())).thenReturn(sourceRows);
        when(sourceRows.getMetaData()).thenReturn(sourceMetadata);
        when(targetRows.getMetaData()).thenReturn(targetMetadata);
        when(sourceRows.next()).thenReturn(true, false);
        when(targetRows.next()).thenReturn(true, false);
        when(sourceRows.getObject(1)).thenReturn(1L);
        when(targetRows.getObject(1)).thenReturn(1L);
        when(sourceRows.getObject(2)).thenReturn(sourceValue);
        when(targetRows.getObject(2)).thenReturn(targetValue);
        PreparedStatement lookup = mock(PreparedStatement.class);
        when(target.prepareStatement(anyString())).thenReturn(lookup);
        when(lookup.executeQuery()).thenReturn(targetRows);
        return new SamplingValidator().validate(ValidationExecutor.ValidationContext.builder()
                .taskId(1L).sourceConnection(source).targetConnection(target)
                .srcDbType("MYSQL").destDbType("POSTGRESQL")
                .srcTable("rows").destTable("rows")
                .primaryKeyColumns(Collections.singletonList("id")).sampleSize(10).build());
    }

    private Statement count(Connection connection) throws Exception {
        Statement statement = mock(Statement.class);
        ResultSet rows = mock(ResultSet.class);
        when(statement.executeQuery(anyString())).thenReturn(rows);
        when(rows.next()).thenReturn(true);
        when(rows.getLong(1)).thenReturn(1L);
        return statement;
    }

    private ResultSetMetaData metadata() throws Exception {
        ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(metadata.getColumnCount()).thenReturn(2);
        when(metadata.getColumnName(1)).thenReturn("id");
        when(metadata.getColumnName(2)).thenReturn("created_at");
        when(metadata.getColumnTypeName(2)).thenReturn("DATETIME");
        return metadata;
    }
}

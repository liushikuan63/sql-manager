package com.sqlmanager.engine.migration;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BatchReaderShardBoundaryTest {

    @Test
    void minMaxQuotesTheCaseSensitivePhysicalPrimaryKey() throws Exception {
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        ResultSet resultSet = mock(ResultSet.class);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery(anyString())).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getBigDecimal(1)).thenReturn(BigDecimal.ONE);
        when(resultSet.getBigDecimal(2)).thenReturn(BigDecimal.TEN);
        MigrationContext context = MigrationContext.builder()
                .srcDbType("POSTGRESQL")
                .srcSchema("Ops")
                .srcTable("Ledger")
                .build();

        long[] range = new BatchReader().readPkMinMax(connection, context, "Order");

        assertArrayEquals(new long[]{1L, 10L}, range);
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(statement).executeQuery(sql.capture());
        assertEquals("SELECT MIN(\"Order\"), MAX(\"Order\") FROM \"Ops\".\"Ledger\"",
                sql.getValue());
    }

    @Test
    void minMaxAcceptsTheExactSignedLongEndpoints() throws Exception {
        assertArrayEquals(new long[]{Long.MIN_VALUE, Long.MAX_VALUE}, readRange(
                BigDecimal.valueOf(Long.MIN_VALUE), BigDecimal.valueOf(Long.MAX_VALUE)));
    }

    @Test
    void minMaxRejectsFractionalAndOverflowingValues() throws Exception {
        assertNull(readRange(new BigDecimal("1.5"), BigDecimal.TEN));
        assertNull(readRange(BigDecimal.ZERO, new BigDecimal("9223372036854775808")));
        assertNull(readRange(new BigDecimal("-9223372036854775809"), BigDecimal.ZERO));
    }

    private long[] readRange(BigDecimal min, BigDecimal max) throws Exception {
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        ResultSet resultSet = mock(ResultSet.class);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery(anyString())).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getBigDecimal(1)).thenReturn(min);
        when(resultSet.getBigDecimal(2)).thenReturn(max);
        MigrationContext context = MigrationContext.builder()
                .srcDbType("MYSQL")
                .srcTable("events")
                .build();
        return new BatchReader().readPkMinMax(connection, context, "id");
    }
}

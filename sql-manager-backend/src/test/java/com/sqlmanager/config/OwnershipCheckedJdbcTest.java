package com.sqlmanager.config;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

public class OwnershipCheckedJdbcTest {
    public interface VendorApi { }

    @Test
    void alreadyCreatedStatementsAndRowsStopAfterOwnershipLossButCleanupWorks() throws Exception {
        RuntimeExecutionGate gate = TestExecutionGate.ready();
        Connection raw = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet rows = mock(ResultSet.class);
        when(raw.prepareStatement("SELECT 1")).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(rows);
        when(rows.next()).thenReturn(true);
        Connection guarded = OwnershipCheckedJdbc.wrap(raw, gate::assertOwnershipHeld);
        PreparedStatement guardedStatement = guarded.prepareStatement("SELECT 1");
        ResultSet guardedRows = guardedStatement.executeQuery();
        assertTrue(guardedRows.next());
        gate.failClosed("TEST_LOST_LOCK");
        assertThrows(IllegalStateException.class, guardedRows::next);
        assertThrows(IllegalStateException.class, guardedStatement::executeBatch);
        assertThrows(IllegalStateException.class, guarded::commit);
        assertThrows(IllegalStateException.class, () -> guarded.setAutoCommit(true));
        guardedRows.close(); guardedStatement.cancel(); guardedStatement.close(); guarded.rollback(); guarded.close();
        verify(rows, times(1)).next(); verify(raw, never()).commit(); verify(raw).rollback(); verify(raw).close();
    }

    @Test
    void standardUnwrapAndStatementConnectionCannotExposeUngatedCommit() throws Exception {
        RuntimeExecutionGate gate = TestExecutionGate.ready();
        Connection raw = mock(Connection.class);
        Statement statement = mock(Statement.class);
        when(raw.createStatement()).thenReturn(statement);
        when(statement.getConnection()).thenReturn(raw);
        Connection guarded = OwnershipCheckedJdbc.wrap(raw, gate::assertOwnershipHeld);
        assertSame(guarded, guarded.unwrap(Connection.class));
        Connection nested = guarded.createStatement().getConnection();
        gate.failClosed("TEST_LOST_LOCK");
        assertThrows(IllegalStateException.class, nested::commit);
        verify(raw, never()).commit();
    }

    @Test
    void vendorCopyInterfaceRemainsUsableWithinTheGuardedBatchBoundary() throws Exception {
        RuntimeExecutionGate gate = TestExecutionGate.ready();
        Connection raw = mock(Connection.class, withSettings().extraInterfaces(VendorApi.class));
        VendorApi api = (VendorApi) raw;
        when(raw.unwrap(VendorApi.class)).thenReturn(api);
        Connection guarded = OwnershipCheckedJdbc.wrap(raw, gate::assertOwnershipHeld);
        assertSame(api, guarded.unwrap(VendorApi.class));
        gate.failClosed("TEST_LOST_LOCK");
        assertThrows(IllegalStateException.class, () -> guarded.unwrap(VendorApi.class));
        verify(raw, times(1)).unwrap(VendorApi.class);
    }
}

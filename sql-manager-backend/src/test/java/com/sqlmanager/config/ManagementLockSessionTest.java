package com.sqlmanager.config;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ManagementLockSessionTest {
    @Test
    void mysqlDedicatedUrlDisablesAllReconnectAliasesWithoutChangingBusinessUrl() {
        String business = "jdbc:mysql://localhost:3306/control?autoReconnect=true&AUTORECONNECT=true"
                + "&%61utoReconnectForPools=true&reconnectAtTxEnd=true&connectTimeout=0&socketTimeout=0&useSSL=false";
        String lock = ManagementLockSession.boundedUrl(ManagementDatabasePlatform.MYSQL, business, 2000);
        assertTrue(lock.contains("autoReconnect=false&autoReconnectForPools=false&reconnectAtTxEnd=false"), lock);
        assertFalse(lock.contains("Reconnect=true"), lock);
        assertFalse(lock.contains("AUTORECONNECT="), lock);
        assertFalse(lock.contains("%61utoReconnectForPools="), lock);
        assertTrue(lock.endsWith("connectTimeout=2000&socketTimeout=2000"), lock);
        assertTrue(lock.contains("useSSL=false"), lock);
        assertTrue(business.contains("autoReconnect=true"));
    }

    @Test
    void mysqlFailoverMultiHostAndTransformUrlsCannotSwapPhysicalSession() {
        for (String url : Arrays.asList(
                "jdbc:mysql:loadbalance://localhost/control", "jdbc:mysql:replication://localhost/control",
                "jdbc:mysql+srv://localhost/control", "jdbc:mysql://host1,host2/control",
                "jdbc:mysql://address=(host=localhost)/control", "jdbc:mysql://host%2chost/control",
                "jdbc:mysql://localhost/control?useConfigs=maxPerformance",
                "jdbc:mysql://localhost/control?propertiesTransform=example.Transform",
                "jdbc:mysql://localhost/control?%70ropertiesTransform=example.Transform")) {
            assertThrows(IllegalArgumentException.class,
                    () -> ManagementLockSession.boundedUrl(ManagementDatabasePlatform.MYSQL, url, 2000));
        }
    }

    @Test
    void postgresHasBoundedSecondsAndKeepsCurrentSchemaOption() {
        String lock = ManagementLockSession.boundedUrl(ManagementDatabasePlatform.POSTGRESQL,
                "jdbc:postgresql://localhost/control?currentSchema=custom&connectTimeout=0&socketTimeout=0", 2000);
        assertEquals("jdbc:postgresql://localhost/control?currentSchema=custom&connectTimeout=2&socketTimeout=2", lock);
    }

    @Test
    void postgresHeartbeatChecksOriginalPidAndExactAdvisoryLockWithoutReacquiring() throws Exception {
        Connection connection = mock(Connection.class);
        PreparedStatement acquire = mock(PreparedStatement.class);
        PreparedStatement proof = mock(PreparedStatement.class);
        ResultSet acquisition = mock(ResultSet.class);
        ResultSet ownership = mock(ResultSet.class);
        when(connection.prepareStatement(contains("pg_try_advisory_lock"))).thenReturn(acquire);
        when(connection.prepareStatement(contains("pg_catalog.pg_locks"))).thenReturn(proof);
        when(acquire.executeQuery()).thenReturn(acquisition);
        when(proof.executeQuery()).thenReturn(ownership);
        when(acquisition.next()).thenReturn(true);
        when(acquisition.getLong(1)).thenReturn(73L);
        when(acquisition.getBoolean(2)).thenReturn(true);
        when(ownership.next()).thenReturn(true);
        when(ownership.getBoolean(1)).thenReturn(true);
        try (ManagementLockSession session = new ManagementLockSession(connection, ManagementDatabasePlatform.POSTGRESQL, 2000, false)) {
            assertTrue(session.acquire());
            assertTrue(session.proveHeld());
            assertTrue(session.proveHeld());
            assertThrows(java.sql.SQLException.class, session::acquire);
        }
        verify(acquire, times(1)).executeQuery();
        verify(proof, times(2)).executeQuery();
        verify(proof, times(2)).setLong(1, 73L);
        verify(proof, times(2)).setLong(2, 73L);
        verify(proof, times(2)).setQueryTimeout(2);
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection, times(3)).prepareStatement(sql.capture());
        assertTrue(sql.getAllValues().get(1).contains("objsubid=2"));
        assertTrue(sql.getAllValues().get(1).contains("current_database()"));
    }

    @Test
    void mysqlNameIsCatalogScopedNormalizedAndWithinServerLimit() throws Exception {
        assertEquals(63, ManagementLockSession.mysqlLockName("control").length());
        assertEquals(ManagementLockSession.mysqlLockName("control"), ManagementLockSession.mysqlLockName("control"));
        assertNotEquals(ManagementLockSession.mysqlLockName("control"), ManagementLockSession.mysqlLockName("other"));
    }

    @Test
    void mysqlNullHolderProofIsNotOwnershipAndNeverCallsGetLockAgain() throws Exception {
        Connection connection = mock(Connection.class);
        PreparedStatement identity = mock(PreparedStatement.class);
        PreparedStatement acquire = mock(PreparedStatement.class);
        PreparedStatement proof = mock(PreparedStatement.class);
        ResultSet identityRows = mock(ResultSet.class);
        ResultSet acquireRows = mock(ResultSet.class);
        ResultSet proofRows = mock(ResultSet.class);
        when(connection.prepareStatement(contains("@@lower_case_table_names"))).thenReturn(identity);
        when(connection.prepareStatement(contains("GET_LOCK"))).thenReturn(acquire);
        when(connection.prepareStatement(contains("IS_USED_LOCK"))).thenReturn(proof);
        when(identity.executeQuery()).thenReturn(identityRows);
        when(acquire.executeQuery()).thenReturn(acquireRows);
        when(proof.executeQuery()).thenReturn(proofRows);
        when(identityRows.next()).thenReturn(true);
        when(identityRows.getLong(1)).thenReturn(99L);
        when(identityRows.getString(2)).thenReturn("CoNtRoL");
        when(identityRows.getInt(3)).thenReturn(1);
        when(acquireRows.next()).thenReturn(true);
        when(acquireRows.getInt(1)).thenReturn(1);
        when(proofRows.next()).thenReturn(true);
        when(proofRows.getLong(1)).thenReturn(99L);
        when(proofRows.wasNull()).thenReturn(true);
        try (ManagementLockSession session = new ManagementLockSession(connection, ManagementDatabasePlatform.MYSQL, 2000, false)) {
            assertTrue(session.acquire());
            assertFalse(session.proveHeld());
        }
        verify(acquire).setString(1, ManagementLockSession.mysqlLockName("control"));
        verify(acquire, times(1)).executeQuery();
    }

    @Test
    void h2CannotSilentlyDowngradeProductionProtection() {
        assertThrows(java.sql.SQLException.class, () -> ManagementLockSession.open(
                ManagementDatabasePlatform.H2, "GUARDED", "jdbc:h2:mem:not-opened", "sa", "", 2000));
    }
}

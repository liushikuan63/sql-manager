package com.sqlmanager.engine.migration;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class IdentityColumnSupportTest {

    @Test
    void mysqlWriteScopeAppendsZeroModeAndRestoresTheExactOriginalMode() throws Exception {
        Connection connection = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        PreparedStatement query = mock(PreparedStatement.class);
        PreparedStatement enable = mock(PreparedStatement.class);
        PreparedStatement restore = mock(PreparedStatement.class);
        ResultSet result = mock(ResultSet.class);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductName()).thenReturn("MySQL");
        when(connection.prepareStatement("SELECT @@SESSION.sql_mode")).thenReturn(query);
        when(connection.prepareStatement("SET SESSION sql_mode = ?"))
                .thenReturn(enable, restore);
        when(query.executeQuery()).thenReturn(result);
        when(result.next()).thenReturn(true);
        when(result.getString(1)).thenReturn("STRICT_TRANS_TABLES,ANSI_QUOTES");
        MigrationContext context = MigrationContext.builder().destDbType("MYSQL").build();

        try (IdentityColumnSupport.MySqlModeScope ignored =
                     IdentityColumnSupport.preserveMySqlExplicitZero(connection, context)) {
            verify(enable).setString(1,
                    "STRICT_TRANS_TABLES,ANSI_QUOTES,NO_AUTO_VALUE_ON_ZERO");
            verify(enable).executeUpdate();
            verify(restore, never()).executeUpdate();
        }

        verify(restore).setString(1, "STRICT_TRANS_TABLES,ANSI_QUOTES");
        verify(restore).executeUpdate();
    }

    @Test
    void mysqlWriteScopeDoesNotRewriteAnExistingZeroMode() throws Exception {
        Connection connection = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        PreparedStatement query = mock(PreparedStatement.class);
        ResultSet result = mock(ResultSet.class);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductName()).thenReturn("MariaDB");
        when(connection.prepareStatement("SELECT @@SESSION.sql_mode")).thenReturn(query);
        when(query.executeQuery()).thenReturn(result);
        when(result.next()).thenReturn(true);
        when(result.getString(1)).thenReturn(
                "STRICT_TRANS_TABLES,no_auto_value_on_zero,ANSI_QUOTES");
        MigrationContext context = MigrationContext.builder().destDbType("MARIADB").build();

        try (IdentityColumnSupport.MySqlModeScope ignored =
                     IdentityColumnSupport.preserveMySqlExplicitZero(connection, context)) {
            // Existing caller-owned mode remains untouched throughout the batch.
        }

        verify(connection, never()).prepareStatement("SET SESSION sql_mode = ?");
        verify(query, times(1)).executeQuery();
    }

    @Test
    void mysqlCompatibilityModeOnH2DoesNotIssueVendorSessionSql() throws Exception {
        Connection connection = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductName()).thenReturn("H2");
        MigrationContext context = MigrationContext.builder().destDbType("MYSQL").build();

        try (IdentityColumnSupport.MySqlModeScope ignored =
                     IdentityColumnSupport.preserveMySqlExplicitZero(connection, context)) {
            // H2 MODE=MySQL is used by compatibility tests but has no MySQL sql_mode.
        }

        verify(connection, never()).prepareStatement("SELECT @@SESSION.sql_mode");
        verify(connection, never()).prepareStatement("SET SESSION sql_mode = ?");
    }

    @Test
    void detectsActualSqlServerIdentityEvenWhenSourceColumnIsNotAutoIncrement() throws Exception {
        Connection connection = mock(Connection.class);
        PreparedStatement identityQuery = mock(PreparedStatement.class);
        ResultSet identityResult = mock(ResultSet.class);
        Statement statement = mock(Statement.class);
        when(connection.prepareStatement(contains("sys.columns"))).thenReturn(identityQuery);
        when(identityQuery.executeQuery()).thenReturn(identityResult);
        when(identityResult.next()).thenReturn(true);
        when(identityResult.getLong(1)).thenReturn(1L);
        when(connection.createStatement()).thenReturn(statement);
        MigrationContext context = context("SQLSERVER", "dbo", "orders", "id", false, null);

        IdentityColumnSupport.Session session = IdentityColumnSupport.open(connection, context);
        session.finish(connection, context, true);

        verify(identityQuery).setString(1, "dbo");
        verify(identityQuery).setString(2, "orders");
        verify(identityQuery).setString(3, "id");
        verify(statement).execute("SET IDENTITY_INSERT [dbo].[orders] ON");
        verify(statement).execute("SET IDENTITY_INSERT [dbo].[orders] OFF");
        assertTrue(session.requiresSingleTargetConnection());
    }

    @Test
    void leavesPlainSqlServerColumnsAlone() throws Exception {
        Connection connection = mock(Connection.class);
        PreparedStatement identityQuery = mock(PreparedStatement.class);
        ResultSet identityResult = mock(ResultSet.class);
        when(connection.prepareStatement(contains("sys.columns"))).thenReturn(identityQuery);
        when(identityQuery.executeQuery()).thenReturn(identityResult);
        when(identityResult.next()).thenReturn(true);
        when(identityResult.getLong(1)).thenReturn(0L);
        MigrationContext context = context("SQLSERVER", "dbo", "orders", "id", true, null);

        IdentityColumnSupport.Session session = IdentityColumnSupport.open(connection, context);
        session.finish(connection, context, true);

        verify(connection, never()).createStatement();
        assertFalse(session.requiresSingleTargetConnection());
    }

    @Test
    void sqlServerIdentityOffFailureIsOutcomeUnknownAndPreservesCause() throws Exception {
        Connection connection = mock(Connection.class);
        PreparedStatement identityQuery = mock(PreparedStatement.class);
        ResultSet identityResult = mock(ResultSet.class);
        Statement statement = mock(Statement.class);
        SQLException offFailure = new SQLException("connection reset", "08S01", 10054);
        when(connection.prepareStatement(contains("sys.columns"))).thenReturn(identityQuery);
        when(identityQuery.executeQuery()).thenReturn(identityResult);
        when(identityResult.next()).thenReturn(true);
        when(identityResult.getLong(1)).thenReturn(1L);
        when(connection.createStatement()).thenReturn(statement);
        doThrow(offFailure).when(statement).execute("SET IDENTITY_INSERT [dbo].[orders] OFF");
        MigrationContext context = context("SQLSERVER", "dbo", "orders", "id", false, null);

        IdentityColumnSupport.Session session = IdentityColumnSupport.open(connection, context);
        CommitOutcomeUnknownException thrown = assertThrows(CommitOutcomeUnknownException.class,
                () -> session.finish(connection, context, true));

        assertSame(offFailure, thrown.getCause());
        verify(statement).execute("SET IDENTITY_INSERT [dbo].[orders] ON");
        verify(statement).execute("SET IDENTITY_INSERT [dbo].[orders] OFF");
    }

    @Test
    void postgresSequenceAheadIsNeverMovedBackward() throws Exception {
        Connection currentConnection = mock(Connection.class);
        Connection sequenceConnection = mock(Connection.class);
        mockSingleSequenceDiscovery(currentConnection, "public.orders_id_seq",
                42L, "public", "orders_id_seq", 1L, 1L, Long.MAX_VALUE, 1L, 1L, false);
        Statement ddl = mockSingleSequenceFinish(sequenceConnection,
                42L, "public", "orders_id_seq", 1L, 1L, Long.MAX_VALUE, 1L, 1L, false,
                "SELECT MAX(\"id\") FROM \"public\".\"orders\"", 100L, 1001L);
        MigrationContext context = context(
                "POSTGRESQL", "public", "orders", "id", false, sequenceConnection);

        IdentityColumnSupport.Session session = IdentityColumnSupport.open(currentConnection, context);
        session.finish(currentConnection, context, true);

        org.mockito.InOrder order = inOrder(ddl, sequenceConnection);
        order.verify(sequenceConnection).setAutoCommit(false);
        order.verify(ddl).execute("LOCK TABLE \"public\".\"orders\" IN ACCESS EXCLUSIVE MODE");
        order.verify(ddl).execute("ALTER SEQUENCE \"public\".\"orders_id_seq\" CACHE 1");
        order.verify(ddl).execute("ALTER SEQUENCE \"public\".\"orders_id_seq\" RESTART WITH 1001");
        order.verify(sequenceConnection).commit();
        verify(ddl, never()).execute("ALTER SEQUENCE \"public\".\"orders_id_seq\" RESTART WITH 101");
        verify(sequenceConnection).close();
        verify(currentConnection, never()).commit();
        assertFalse(session.requiresSingleTargetConnection());
    }

    @Test
    void descendingSequenceUsesTableMinimumAndCustomIncrement() throws Exception {
        Connection currentConnection = mock(Connection.class);
        Connection sequenceConnection = mock(Connection.class);
        mockSingleSequenceDiscovery(currentConnection, "public.orders_id_seq",
                43L, "public", "orders_id_seq", -5L, -100L, 1L, 0L, 1L, false);
        Statement ddl = mockSingleSequenceFinish(sequenceConnection,
                43L, "public", "orders_id_seq", -5L, -100L, 1L, 0L, 1L, false,
                "SELECT MIN(\"id\") FROM \"public\".\"orders\"", -20L, 0L);
        MigrationContext context = context(
                "POSTGRESQL", "public", "orders", "id", false, sequenceConnection);

        IdentityColumnSupport.Session session = IdentityColumnSupport.open(currentConnection, context);
        session.finish(currentConnection, context, true);

        verify(ddl).execute("ALTER SEQUENCE \"public\".\"orders_id_seq\" RESTART WITH -25");
        assertEquals(100L, IdentityColumnSupport.choosePgRestartValue(
                100L, null, 5L, 100L, 1000L));
    }

    @Test
    void cachedSequenceIsRejectedBeforeAnyDataWriteCanBegin() throws Exception {
        Connection currentConnection = mock(Connection.class);
        mockSingleSequenceDiscovery(currentConnection, "public.orders_id_seq",
                44L, "public", "orders_id_seq", 1L, 1L, Long.MAX_VALUE, 1L, 20L, false);
        MigrationContext context = context(
                "POSTGRESQL", "public", "orders", "id", false, null);

        SQLException failure = assertThrows(SQLException.class,
                () -> IdentityColumnSupport.open(currentConnection, context));

        assertTrue(failure.getMessage().contains("CACHE=20"), failure.getMessage());
    }

    @Test
    void cyclingSequenceIsRejectedBeforeAnyDataWriteCanBegin() throws Exception {
        Connection currentConnection = mock(Connection.class);
        mockSingleSequenceDiscovery(currentConnection, "public.orders_id_seq",
                45L, "public", "orders_id_seq", 1L, 1L, 100L, 1L, 1L, true);
        MigrationContext context = context(
                "HIGHGO", "public", "orders", "id", false, null);

        SQLException failure = assertThrows(SQLException.class,
                () -> IdentityColumnSupport.open(currentConnection, context));

        assertTrue(failure.getMessage().contains("循环序列"), failure.getMessage());
    }

    @Test
    void sequenceAlterPermissionIsRejectedBeforeAnyDataWriteCanBegin() throws Exception {
        Connection currentConnection = mock(Connection.class);
        mockTwoSequenceDiscovery(currentConnection);
        Connection probeConnection = mock(Connection.class);
        Statement probeDdl = mock(Statement.class);
        when(probeConnection.createStatement()).thenReturn(probeDdl);
        SQLException permissionDenied = new SQLException(
                "must be owner of sequence orders_b_seq", "42501");
        doThrow(permissionDenied).when(probeDdl).execute(
                "ALTER SEQUENCE \"public\".\"orders_b_seq\" CACHE 1");
        MigrationContext context = context(
                "POSTGRESQL", "public", "orders", Arrays.asList("id_a", "id_b"), null);
        context.setDestConnSupplier(() -> probeConnection);

        SQLException failure = assertThrows(SQLException.class,
                () -> IdentityColumnSupport.open(currentConnection, context));

        assertSame(permissionDenied, failure.getCause());
        assertTrue(failure.getMessage().contains("迁移尚未写入数据"), failure.getMessage());
        org.mockito.InOrder order = inOrder(probeDdl, probeConnection);
        order.verify(probeConnection).setAutoCommit(false);
        order.verify(probeDdl).execute(
                "LOCK TABLE \"public\".\"orders\" IN ACCESS EXCLUSIVE MODE");
        order.verify(probeDdl).execute(
                "ALTER SEQUENCE \"public\".\"orders_a_seq\" CACHE 1");
        order.verify(probeDdl).execute(
                "ALTER SEQUENCE \"public\".\"orders_b_seq\" CACHE 1");
        order.verify(probeConnection).rollback();
        order.verify(probeConnection).close();
        verify(probeConnection, never()).commit();
        verify(probeConnection, never()).prepareStatement(contains("nextval"));
    }

    @Test
    void quotedUppercaseColumnIsResolvedAndUsedLiterally() throws Exception {
        Connection currentConnection = mock(Connection.class);
        PreparedStatement columns = physicalColumnsStatement("ID");
        PreparedStatement discovery = discoveryStatement("public.orders_id_seq");
        PreparedStatement metadata = metadataStatement(
                47L, "public", "orders_id_seq",
                1L, 1L, Long.MAX_VALUE, 1L, 1L, false);
        when(currentConnection.prepareStatement(contains("FROM pg_catalog.pg_attribute a")))
                .thenReturn(columns);
        when(currentConnection.prepareStatement(eq("SELECT pg_get_serial_sequence(?, ?)")))
                .thenReturn(discovery);
        when(currentConnection.prepareStatement(contains("FROM pg_catalog.pg_sequence s")))
                .thenReturn(metadata);

        Connection probeConnection = successfulPgPreflightConnection();
        Connection finishConnection = mock(Connection.class);
        Statement finishDdl = mockSingleSequenceFinish(finishConnection,
                47L, "public", "orders_id_seq", 1L, 1L, Long.MAX_VALUE, 1L, 1L, false,
                "SELECT MAX(\"ID\") FROM \"public\".\"orders\"", 10L, 11L);
        AtomicInteger connectionIndex = new AtomicInteger();
        MigrationContext context = context(
                "POSTGRESQL", "public", "orders", "ID", false, null);
        context.setDestConnSupplier(() -> connectionIndex.getAndIncrement() == 0
                ? probeConnection : finishConnection);

        IdentityColumnSupport.Session session = IdentityColumnSupport.open(
                currentConnection, context);
        session.finish(currentConnection, context, true);

        verify(discovery).setString(2, "ID");
        verify(discovery, never()).setString(2, "id");
        verify(probeConnection).rollback();
        verify(probeConnection).close();
        verify(probeConnection, never()).commit();
        verify(probeConnection, never()).prepareStatement(contains("nextval"));
        verify(finishDdl).execute(
                "ALTER SEQUENCE \"public\".\"orders_id_seq\" RESTART WITH 11");
    }

    @Test
    void uppercaseMappingFallsBackToGeneratedLowercasePhysicalColumn() throws Exception {
        Connection currentConnection = mock(Connection.class);
        PreparedStatement columns = physicalColumnsStatement("id");
        PreparedStatement discovery = discoveryStatement("public.orders_id_seq");
        PreparedStatement metadata = metadataStatement(
                48L, "public", "orders_id_seq",
                1L, 1L, Long.MAX_VALUE, 1L, 1L, false);
        when(currentConnection.prepareStatement(contains("FROM pg_catalog.pg_attribute a")))
                .thenReturn(columns);
        when(currentConnection.prepareStatement(eq("SELECT pg_get_serial_sequence(?, ?)")))
                .thenReturn(discovery);
        when(currentConnection.prepareStatement(contains("FROM pg_catalog.pg_sequence s")))
                .thenReturn(metadata);
        Connection probeConnection = successfulPgPreflightConnection();
        MigrationContext context = context(
                "POSTGRESQL", "public", "orders", "ID", false, null);
        context.setDestConnSupplier(() -> probeConnection);

        IdentityColumnSupport.open(currentConnection, context);

        verify(discovery).setString(2, "id");
        verify(discovery, never()).setString(2, "ID");
        verify(probeConnection).rollback();
    }

    @Test
    void laterSequenceRestartFailureRollsBackAllTransactionalRestarts() throws Exception {
        Connection currentConnection = mock(Connection.class);
        Connection sequenceConnection = mock(Connection.class);
        mockTwoSequenceDiscovery(currentConnection);
        mockTwoSequenceFinishReads(sequenceConnection);
        Statement ddl = mock(Statement.class);
        when(sequenceConnection.createStatement()).thenReturn(ddl);
        SQLException restartFailure = new SQLException("second restart failed", "42501");
        doThrow(restartFailure).when(ddl).execute(
                "ALTER SEQUENCE \"public\".\"orders_b_seq\" RESTART WITH 21");
        MigrationContext context = context(
                "POSTGRESQL", "public", "orders", Arrays.asList("id_a", "id_b"), sequenceConnection);

        IdentityColumnSupport.Session session = IdentityColumnSupport.open(currentConnection, context);
        CommitOutcomeUnknownException thrown = assertThrows(CommitOutcomeUnknownException.class,
                () -> session.finish(currentConnection, context, true));

        assertSame(restartFailure, thrown.getCause());
        org.mockito.InOrder order = inOrder(ddl, sequenceConnection);
        order.verify(ddl).execute("ALTER SEQUENCE \"public\".\"orders_a_seq\" CACHE 1");
        order.verify(ddl).execute("ALTER SEQUENCE \"public\".\"orders_b_seq\" CACHE 1");
        order.verify(ddl).execute("ALTER SEQUENCE \"public\".\"orders_a_seq\" RESTART WITH 11");
        order.verify(ddl).execute("ALTER SEQUENCE \"public\".\"orders_b_seq\" RESTART WITH 21");
        order.verify(sequenceConnection).rollback();
        verify(sequenceConnection, never()).commit();
        verify(sequenceConnection).close();
    }

    @Test
    void sequenceCommitFailureIsOutcomeUnknownAndNeverRollsBack() throws Exception {
        Connection currentConnection = mock(Connection.class);
        Connection sequenceConnection = mock(Connection.class);
        mockSingleSequenceDiscovery(currentConnection, "public.orders_id_seq",
                46L, "public", "orders_id_seq", 1L, 1L, Long.MAX_VALUE, 1L, 1L, false);
        mockSingleSequenceFinish(sequenceConnection,
                46L, "public", "orders_id_seq", 1L, 1L, Long.MAX_VALUE, 1L, 1L, false,
                "SELECT MAX(\"id\") FROM \"public\".\"orders\"", 10L, 11L);
        SQLException commitFailure = new SQLException("connection reset", "08006");
        doThrow(commitFailure).when(sequenceConnection).commit();
        MigrationContext context = context(
                "POSTGRESQL", "public", "orders", "id", false, sequenceConnection);

        IdentityColumnSupport.Session session = IdentityColumnSupport.open(currentConnection, context);
        CommitOutcomeUnknownException thrown = assertThrows(CommitOutcomeUnknownException.class,
                () -> session.finish(currentConnection, context, true));

        assertSame(commitFailure, thrown.getCause());
        verify(sequenceConnection, never()).rollback();
        verify(sequenceConnection).close();
    }

    @Test
    void failedMigrationRollbackFailureIsOutcomeUnknown() throws Exception {
        Connection currentConnection = mock(Connection.class);
        SQLException rollbackFailure = new SQLException("rollback failed", "08006");
        doThrow(rollbackFailure).when(currentConnection).rollback();
        MigrationContext context = context("MYSQL", null, "orders", "id", false, null);

        IdentityColumnSupport.Session session = IdentityColumnSupport.open(currentConnection, context);
        CommitOutcomeUnknownException thrown = assertThrows(CommitOutcomeUnknownException.class,
                () -> session.finish(currentConnection, context, false));

        assertSame(rollbackFailure, thrown.getCause());
    }

    private void mockSingleSequenceDiscovery(
            Connection connection, String regclass, long oid, String schema,
            String sequence, long increment, long minimum, long maximum,
            long start, long cache, boolean cycle) throws Exception {
        PreparedStatement columns = physicalColumnsStatement("id");
        PreparedStatement discovery = discoveryStatement(regclass);
        PreparedStatement metadata = metadataStatement(
                oid, schema, sequence, increment, minimum, maximum,
                start, cache, cycle);
        when(connection.prepareStatement(contains("FROM pg_catalog.pg_attribute a")))
                .thenReturn(columns);
        when(connection.prepareStatement(eq("SELECT pg_get_serial_sequence(?, ?)")))
                .thenReturn(discovery);
        when(connection.prepareStatement(contains("FROM pg_catalog.pg_sequence s")))
                .thenReturn(metadata);
    }

    private Statement mockSingleSequenceFinish(
            Connection connection, long oid, String schema, String sequence,
            long increment, long minimum, long maximum, long start, long cache,
            boolean cycle, String extremumSql, Long extremum, long nextValue)
            throws Exception {
        PreparedStatement metadata = metadataStatement(
                oid, schema, sequence, increment, minimum, maximum,
                start, cache, cycle);
        PreparedStatement extremumStatement = decimalStatement(extremum);
        PreparedStatement nextStatement = longStatement(nextValue);
        when(connection.prepareStatement(contains("FROM pg_catalog.pg_sequence s")))
                .thenReturn(metadata);
        when(connection.prepareStatement(eq(extremumSql)))
                .thenReturn(extremumStatement);
        when(connection.prepareStatement(contains("SELECT nextval")))
                .thenReturn(nextStatement);
        Statement ddl = mock(Statement.class);
        when(connection.createStatement()).thenReturn(ddl);
        return ddl;
    }

    private void mockTwoSequenceDiscovery(Connection connection) throws Exception {
        PreparedStatement columns = physicalColumnsStatement("id_a", "id_b");
        PreparedStatement discoveryA = discoveryStatement("public.orders_a_seq");
        PreparedStatement discoveryB = discoveryStatement("public.orders_b_seq");
        PreparedStatement metadataA = metadataStatement(
                51L, "public", "orders_a_seq",
                1L, 1L, Long.MAX_VALUE, 1L, 1L, false);
        PreparedStatement metadataB = metadataStatement(
                52L, "public", "orders_b_seq",
                1L, 1L, Long.MAX_VALUE, 1L, 1L, false);
        when(connection.prepareStatement(contains("FROM pg_catalog.pg_attribute a")))
                .thenReturn(columns);
        when(connection.prepareStatement(eq("SELECT pg_get_serial_sequence(?, ?)")))
                .thenReturn(discoveryA, discoveryB);
        when(connection.prepareStatement(contains("FROM pg_catalog.pg_sequence s")))
                .thenReturn(metadataA, metadataB);
    }

    private void mockTwoSequenceFinishReads(Connection connection) throws Exception {
        PreparedStatement metadataA = metadataStatement(
                51L, "public", "orders_a_seq",
                1L, 1L, Long.MAX_VALUE, 1L, 1L, false);
        PreparedStatement metadataB = metadataStatement(
                52L, "public", "orders_b_seq",
                1L, 1L, Long.MAX_VALUE, 1L, 1L, false);
        PreparedStatement extremumA = decimalStatement(10L);
        PreparedStatement extremumB = decimalStatement(20L);
        PreparedStatement nextA = longStatement(11L);
        PreparedStatement nextB = longStatement(21L);
        when(connection.prepareStatement(contains("FROM pg_catalog.pg_sequence s")))
                .thenReturn(metadataA, metadataB);
        when(connection.prepareStatement(
                eq("SELECT MAX(\"id_a\") FROM \"public\".\"orders\"")))
                .thenReturn(extremumA);
        when(connection.prepareStatement(
                eq("SELECT MAX(\"id_b\") FROM \"public\".\"orders\"")))
                .thenReturn(extremumB);
        when(connection.prepareStatement(contains("SELECT nextval")))
                .thenReturn(nextA, nextB);
    }

    private PreparedStatement discoveryStatement(String sequenceName) throws Exception {
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet resultSet = mock(ResultSet.class);
        when(statement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString(1)).thenReturn(sequenceName);
        return statement;
    }

    private PreparedStatement physicalColumnsStatement(String... columnNames) throws Exception {
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet resultSet = mock(ResultSet.class);
        AtomicInteger index = new AtomicInteger(-1);
        when(statement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenAnswer(ignored ->
                index.incrementAndGet() < columnNames.length);
        when(resultSet.getString(1)).thenAnswer(ignored -> columnNames[index.get()]);
        return statement;
    }

    private Connection successfulPgPreflightConnection() throws Exception {
        Connection connection = mock(Connection.class);
        Statement ddl = mock(Statement.class);
        when(connection.createStatement()).thenReturn(ddl);
        return connection;
    }

    private PreparedStatement metadataStatement(
            long oid, String schema, String sequence, long increment,
            long minimum, long maximum, long start, long cache, boolean cycle)
            throws Exception {
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet resultSet = mock(ResultSet.class);
        when(statement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getLong(1)).thenReturn(oid);
        when(resultSet.getString(2)).thenReturn(schema);
        when(resultSet.getString(3)).thenReturn(sequence);
        when(resultSet.getLong(4)).thenReturn(increment);
        when(resultSet.getLong(5)).thenReturn(minimum);
        when(resultSet.getLong(6)).thenReturn(maximum);
        when(resultSet.getLong(7)).thenReturn(start);
        when(resultSet.getLong(8)).thenReturn(cache);
        when(resultSet.getBoolean(9)).thenReturn(cycle);
        return statement;
    }

    private PreparedStatement decimalStatement(Long value) throws Exception {
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet resultSet = mock(ResultSet.class);
        when(statement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getBigDecimal(1)).thenReturn(
                value == null ? null : BigDecimal.valueOf(value));
        return statement;
    }

    // ==================== 达梦（DM8）身份列 ====================

    @Test
    void damengEnablesIdentityInsertWhenJdbcMetadataReportsAnAutoIncrementColumn() throws Exception {
        Connection connection = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        ResultSet columns = damengColumnsResult("ORDERS", "ID", "YES");
        Statement statement = mock(Statement.class);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getColumns(eq(null), eq("APP"), eq("ORDERS"), eq(null))).thenReturn(columns);
        when(connection.createStatement()).thenReturn(statement);
        MigrationContext context = context("DAMENG", "APP", "ORDERS", "id", true, null);

        IdentityColumnSupport.Session session = IdentityColumnSupport.open(connection, context);
        session.finish(connection, context, true);

        verify(statement).execute("SET IDENTITY_INSERT \"APP\".\"ORDERS\" ON");
        verify(statement).execute("SET IDENTITY_INSERT \"APP\".\"ORDERS\" OFF");
        assertTrue(session.requiresSingleTargetConnection());
    }

    @Test
    void damengSkipsIdentityInsertWhenTheCatalogReportsNoIdentityColumn() throws Exception {
        Connection connection = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        // 目录明确回答“该表没有自增列”：即使规划元数据仍带 autoIncrement，也不发送 SET IDENTITY_INSERT
        ResultSet columns = damengColumnsResult("ORDERS", "ID", "NO");
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getColumns(eq(null), eq("APP"), eq("ORDERS"), eq(null))).thenReturn(columns);
        MigrationContext context = context("DAMENG", "APP", "ORDERS", "id", true, null);

        IdentityColumnSupport.Session session = IdentityColumnSupport.open(connection, context);
        session.finish(connection, context, true);

        verify(connection, never()).createStatement();
        assertFalse(session.requiresSingleTargetConnection());
    }

    @Test
    void damengFallsBackToPlannedMetadataWhenCatalogIntrospectionFails() throws Exception {
        Connection connection = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        Statement statement = mock(Statement.class);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getColumns(eq(null), eq("APP"), eq("ORDERS"), eq(null)))
                .thenThrow(new SQLException("driver does not support getColumns"));
        when(connection.createStatement()).thenReturn(statement);
        MigrationContext context = context("DAMENG", "APP", "ORDERS", "id", true, null);

        IdentityColumnSupport.Session session = IdentityColumnSupport.open(connection, context);
        session.finish(connection, context, true);

        verify(statement).execute("SET IDENTITY_INSERT \"APP\".\"ORDERS\" ON");
        verify(statement).execute("SET IDENTITY_INSERT \"APP\".\"ORDERS\" OFF");
    }

    @Test
    void damengLeavesPlainTablesAloneWithoutPlannedIdentity() throws Exception {
        Connection connection = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getColumns(eq(null), eq("APP"), eq("ORDERS"), eq(null))).thenReturn(null);
        MigrationContext context = context("DAMENG", "APP", "ORDERS", "id", false, null);

        IdentityColumnSupport.Session session = IdentityColumnSupport.open(connection, context);
        session.finish(connection, context, true);

        verify(connection, never()).createStatement();
        assertFalse(session.requiresSingleTargetConnection());
    }

    @Test
    void damengIdentityOffFailureIsOutcomeUnknownAndPreservesCause() throws Exception {
        Connection connection = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        Statement statement = mock(Statement.class);
        SQLException offFailure = new SQLException("connection reset", "08S01", 10054);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getColumns(eq(null), eq("APP"), eq("ORDERS"), eq(null))).thenReturn(null);
        when(connection.createStatement()).thenReturn(statement);
        doThrow(offFailure).when(statement).execute("SET IDENTITY_INSERT \"APP\".\"ORDERS\" OFF");
        MigrationContext context = context("DAMENG", "APP", "ORDERS", "id", true, null);

        IdentityColumnSupport.Session session = IdentityColumnSupport.open(connection, context);
        CommitOutcomeUnknownException thrown = assertThrows(CommitOutcomeUnknownException.class,
                () -> session.finish(connection, context, true));

        assertSame(offFailure, thrown.getCause());
        assertTrue(thrown.getMessage().contains("身份列"));
        verify(statement).execute("SET IDENTITY_INSERT \"APP\".\"ORDERS\" ON");
        verify(statement).execute("SET IDENTITY_INSERT \"APP\".\"ORDERS\" OFF");
    }

    @Test
    void reconnectPathReIssuesTheSameIdentityInsertStatement() throws Exception {
        Connection connection = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        Statement statement = mock(Statement.class);
        when(connection.getMetaData()).thenReturn(metadata);
        // 目录无结果且规划元数据带自增列：回退判断为“是”，重开连接后重发同一条 ON 语句
        when(metadata.getColumns(eq(null), eq("APP"), eq("ORDERS"), eq(null))).thenReturn(null);
        when(connection.createStatement()).thenReturn(statement);
        MigrationContext context = context("DAMENG", "APP", "ORDERS", "id", true, null);

        String enabledTable = IdentityColumnSupport.enableIdentityInsertIfNeeded(connection, context);

        assertEquals("\"APP\".\"ORDERS\"", enabledTable);
        verify(statement).execute("SET IDENTITY_INSERT \"APP\".\"ORDERS\" ON");
    }

    @Test
    void reconnectPathReturnsNullWhenNothingSuggestsAnIdentityColumn() throws Exception {
        Connection connection = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getColumns(eq(null), eq("APP"), eq("ORDERS"), eq(null))).thenReturn(null);
        MigrationContext context = context("DAMENG", "APP", "ORDERS", "id", false, null);

        String enabledTable = IdentityColumnSupport.enableIdentityInsertIfNeeded(connection, context);

        assertEquals(null, enabledTable);
        verify(connection, never()).createStatement();
    }

    private ResultSet damengColumnsResult(String tableName, String columnName,
                                           String isAutoIncrement) throws Exception {
        ResultSet columns = mock(ResultSet.class);
        AtomicInteger index = new AtomicInteger(-1);
        when(columns.next()).thenAnswer(ignored -> index.incrementAndGet() < 1);
        when(columns.getString("TABLE_NAME")).thenAnswer(ignored -> tableName);
        when(columns.getString("COLUMN_NAME")).thenAnswer(ignored -> columnName);
        when(columns.getString("IS_AUTOINCREMENT")).thenAnswer(ignored -> isAutoIncrement);
        return columns;
    }

    private PreparedStatement longStatement(long value) throws Exception {
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet resultSet = mock(ResultSet.class);
        when(statement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getLong(1)).thenReturn(value);
        return statement;
    }

    private MigrationContext context(String dbType, String schema, String table, String column,
                                     boolean sourceAutoIncrement, Connection sequenceConnection)
            throws Exception {
        return context(dbType, schema, table, Collections.singletonList(column),
                sourceAutoIncrement, sequenceConnection);
    }

    private MigrationContext context(String dbType, String schema, String table,
                                     List<String> columns, Connection sequenceConnection)
            throws Exception {
        return context(dbType, schema, table, columns, false, sequenceConnection);
    }

    private MigrationContext context(String dbType, String schema, String table,
                                     List<String> columns, boolean sourceAutoIncrement,
                                     Connection sequenceConnection) throws Exception {
        List<ColumnMeta> targetColumns = new ArrayList<>();
        List<MigrationContext.ColumnMapping> mappings = new ArrayList<>();
        for (String column : columns) {
            targetColumns.add(ColumnMeta.builder()
                    .columnName(column)
                    .originalTypeName("BIGINT")
                    .jdbcType(Types.BIGINT)
                    .autoIncrement(sourceAutoIncrement)
                    .build());
            mappings.add(MigrationContext.ColumnMapping.builder()
                    .srcColumnName(column)
                    .destColumnName(column)
                    .srcJdbcType(Types.BIGINT)
                    .destJdbcType(Types.BIGINT)
                    .build());
        }
        MigrationContext.MigrationContextBuilder builder = MigrationContext.builder()
                .destDbType(dbType)
                .destSchema(schema)
                .destTable(table)
                .columnMappings(mappings)
                .targetTableMeta(TableMeta.builder()
                        .schemaName(schema)
                        .tableName(table)
                        .columns(targetColumns)
                        .build());
        if (sequenceConnection != null) {
            Connection preflightConnection = successfulPgPreflightConnection();
            AtomicInteger connectionIndex = new AtomicInteger();
            builder.destConnSupplier(() -> connectionIndex.getAndIncrement() == 0
                    ? preflightConnection : sequenceConnection);
        }
        return builder.build();
    }
}

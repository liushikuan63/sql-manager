package com.sqlmanager.etl.connector.jdbc;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;

import static com.sqlmanager.etl.connector.jdbc.JdbcTestSupport.*;

/** Test-only cross-package facade; real H2 SQL/transactions with the existing PostgreSQL policy shim. */
public final class JdbcDecimalFixture implements AutoCloseable {
    private final String database = database();
    public final Connection admin = open(database);
    private final Probe source = new Probe(open(database));
    private final Probe sink = new Probe(open(database));
    public final List<String> events = new ArrayList<>();
    public final ExecutionHooks hooks = new Hooks(events);

    public JdbcDecimalFixture(int sourcePrecision, int sourceScale) throws SQLException {
        sql(admin, "CREATE TABLE " + table("decimal_src") + " (\"id\" BIGINT PRIMARY KEY,\"amount\" NUMERIC("
                + sourcePrecision + "," + sourceScale + "))");
        sql(admin, "CREATE TABLE " + table("decimal_dst") + " (\"id\" BIGINT PRIMARY KEY,\"total\" NUMERIC(65,30))");
    }

    public void seed(BigDecimal... values) throws SQLException {
        try (PreparedStatement insert = admin.prepareStatement("INSERT INTO " + table("decimal_src") + " VALUES (?,?)")) {
            for (int i = 0; i < values.length; i++) {
                insert.setLong(1, i + 1L);
                if (values[i] == null) insert.setNull(2, Types.NUMERIC);
                else insert.setBigDecimal(2, values[i]);
                insert.executeUpdate();
            }
        }
    }

    public JdbcTable sourceTable() throws SQLException { return snapshot(admin, "decimal_src"); }
    public JdbcTable targetTable() throws SQLException { return snapshot(admin, "decimal_dst"); }
    public Connection sourceConnection() { return source.connection; }
    public Connection targetConnection() { return sink.connection; }
    public int sourceCommits() { return source.commits; }
    public int sourceRollbacks() { return source.rollbacks; }
    public int targetCommits() { return sink.commits; }
    public int targetRollbacks() { return sink.rollbacks; }
    public int targetBatches() { return sink.batches; }
    public long targetRows() throws SQLException { return count(admin, "decimal_dst"); }

    public List<BigDecimal> values() throws SQLException {
        List<BigDecimal> result = new ArrayList<>();
        try (Statement query = admin.createStatement(); ResultSet rows = query.executeQuery(
                "SELECT \"total\" FROM " + table("decimal_dst") + " ORDER BY \"id\"")) {
            while (rows.next()) result.add(rows.getBigDecimal(1));
        }
        return result;
    }

    @Override public void close() throws SQLException {
        try { source.close(); }
        finally { try { sink.close(); } finally { admin.close(); } }
    }
}

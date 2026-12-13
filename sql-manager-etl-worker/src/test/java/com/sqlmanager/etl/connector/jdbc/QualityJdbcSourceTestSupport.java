package com.sqlmanager.etl.connector.jdbc;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;

/** Real H2 rows/cursor/transactions with the existing advertised PostgreSQL/read-only shim. */
public final class QualityJdbcSourceTestSupport implements AutoCloseable {
    private final Connection admin;
    private final JdbcTestSupport.Probe source;

    public QualityJdbcSourceTestSupport(long... ids) throws Exception {
        admin = JdbcTestSupport.open(JdbcTestSupport.database());
        JdbcTestSupport.sql(admin, "CREATE TABLE \"PUBLIC\".\"input_rows\""
                + " (\"id\" BIGINT PRIMARY KEY,\"amount\" NUMERIC(30,8) NOT NULL)");
        try (PreparedStatement insert = admin.prepareStatement("INSERT INTO \"PUBLIC\".\"input_rows\" VALUES (?,1.25000000)")) {
            for (long id : ids) {
                insert.setLong(1, id);
                insert.executeUpdate();
            }
        }
        source = new JdbcTestSupport.Probe(java.sql.DriverManager.getConnection(admin.getMetaData().getURL()), new ArrayList<>());
    }

    public Connection connection() { return source.connection; }
    public String catalog() throws Exception { return admin.getCatalog(); }

    @Override public void close() throws Exception {
        try { source.close(); }
        finally { admin.close(); }
    }
}

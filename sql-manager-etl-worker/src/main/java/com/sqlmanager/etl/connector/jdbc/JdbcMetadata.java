package com.sqlmanager.etl.connector.jdbc;

import java.sql.*;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.Arrays;
import java.util.stream.Collectors;

final class JdbcMetadata {
    private JdbcMetadata() { }

    static void connection(Connection c, JdbcTable table) throws SQLException, JdbcProblem {
        if (c.isClosed() || !c.getAutoCommit() || c.isReadOnly()) throw new JdbcProblem(FailureCode.INVALID_CONNECTION);
        DatabaseMetaData m = c.getMetaData();
        boolean mysql = table.dialect() == JdbcDialect.MYSQL8;
        if (!(mysql ? "MySQL" : "PostgreSQL").equals(m.getDatabaseProductName())
                || m.getDatabaseMajorVersion() != (mysql ? 8 : 16)) {
            throw new JdbcProblem(FailureCode.UNSUPPORTED_DATABASE);
        }
        if (!m.supportsTransactions() || !m.supportsTransactionIsolationLevel(Connection.TRANSACTION_REPEATABLE_READ)
                || c.getTransactionIsolation() == Connection.TRANSACTION_NONE) {
            throw new JdbcProblem(FailureCode.TRANSACTION_SETUP_FAILED);
        }
    }

    static void sourceCursor(Connection c, JdbcDialect dialect) throws JdbcProblem {
        if (dialect != JdbcDialect.POSTGRESQL16) return;
        try {
            // The driver is a runtime dependency; use its public API without widening compile scope.
            Class<?> api = Class.forName("org.postgresql.PGConnection");
            Object mode = api.getMethod("getPreferQueryMode").invoke(c.unwrap(api));
            if (!(mode instanceof Enum<?> setting) || !(setting.name().equals("EXTENDED")
                    || setting.name().equals("EXTENDED_CACHE_EVERYTHING"))) throw new JdbcProblem(FailureCode.INVALID_CONNECTION);
        } catch (ReflectiveOperationException | SQLException failure) {
            throw new JdbcProblem(FailureCode.INVALID_CONNECTION);
        }
    }

    static void rejectSameTable(Connection source, Connection target, JdbcBatchPlan plan) throws SQLException, JdbcProblem {
        if (source == target) throw new JdbcProblem(FailureCode.INVALID_CONNECTION);
        JdbcTable a = plan.source(), b = plan.target();
        String first = databaseKey(source.getMetaData().getURL(), a.dialect());
        String second = databaseKey(target.getMetaData().getURL(), b.dialect());
        // Only claim physical equality when JDBC endpoints prove it. The compiler must also reject aliases.
        if (a.dialect() == b.dialect() && first != null && first.equals(second)
                && a.schema().equals(b.schema()) && a.table().equals(b.table())) {
            throw new JdbcProblem(FailureCode.SAME_PHYSICAL_TABLE);
        }
    }

    private static String databaseKey(String url, JdbcDialect dialect) {
        if (url == null || url.isBlank()) return null;
        int query = url.indexOf('?');
        String base = query < 0 ? url : url.substring(0, query);
        if (dialect == JdbcDialect.MYSQL8 && base.startsWith("jdbc:mysql://")) {
            try {
                java.net.URI uri = new java.net.URI(base.substring(5));
                if (uri.getHost() != null) {
                    // A fully qualified MySQL schema chooses the database, not the URL's default catalog.
                    return "mysql://" + uri.getHost().toLowerCase(Locale.ROOT) + ":" + (uri.getPort() < 0 ? 3306 : uri.getPort());
                }
            } catch (java.net.URISyntaxException ignored) { /* Complex URLs are left to the trusted compiler's identity check. */ }
        }
        return base;
    }

    static void mysqlSession(Connection c, JdbcBatchExecutor.Run run) throws Exception {
        try (Statement s = c.createStatement()) {
            s.setQueryTimeout(run.remainingSeconds());
            s.execute("SET SESSION time_zone='+00:00'");
            try (ResultSet r = s.executeQuery("SELECT @@session.time_zone")) {
                if (!r.next() || !"+00:00".equals(r.getString(1)) || r.next()) {
                    throw new JdbcProblem(FailureCode.TRANSACTION_SETUP_FAILED);
                }
            }
        }
    }

    static void mysqlBaseTable(Connection c, JdbcTable table, JdbcBatchExecutor.Run run) throws Exception {
        try (PreparedStatement s = c.prepareStatement("SELECT ENGINE, TABLE_TYPE FROM information_schema.tables WHERE TABLE_SCHEMA=? AND TABLE_NAME=?")) {
            s.setQueryTimeout(run.remainingSeconds());
            s.setString(1, table.schema());
            s.setString(2, table.table());
            try (ResultSet r = s.executeQuery()) {
                if (!r.next() || !"InnoDB".equalsIgnoreCase(r.getString(1))
                        || !"BASE TABLE".equalsIgnoreCase(r.getString(2)) || r.next()) {
                    throw new JdbcProblem(FailureCode.NON_TRANSACTIONAL_TABLE);
                }
            }
        }
    }

    static void mysqlTarget(Connection c, JdbcTable table, List<JdbcColumn> outputs, JdbcBatchExecutor.Run run) throws Exception {
        mysqlBaseTable(c, table, run);
        try (Statement s = c.createStatement()) {
            s.setQueryTimeout(run.remainingSeconds());
            try (ResultSet r = s.executeQuery("SELECT @@session.sql_mode")) {
                if (!r.next()) throw new JdbcProblem(FailureCode.UNSAFE_SQL_MODE);
                String mode = r.getString(1);
                Set<String> modes = mode == null ? Set.of() : Arrays.stream(mode.toUpperCase(Locale.ROOT).split(","))
                        .map(String::trim).collect(Collectors.toSet());
                if ((!modes.contains("STRICT_TRANS_TABLES") && !modes.contains("STRICT_ALL_TABLES"))
                        || (outputs.stream().anyMatch(JdbcColumn::identity) && !modes.contains("NO_AUTO_VALUE_ON_ZERO"))
                        || r.next()) throw new JdbcProblem(FailureCode.UNSAFE_SQL_MODE);
            }
        }
    }

    static void table(Connection c, JdbcTable expected, Set<String> writableColumns, JdbcBatchExecutor.Run run) throws Exception {
        DatabaseMetaData m = c.getMetaData();
        boolean mysql = expected.dialect() == JdbcDialect.MYSQL8;
        String catalog = mysql ? expected.schema() : c.getCatalog();
        String schema = mysql ? null : expected.schema();
        String escape = m.getSearchStringEscape();
        String tablePattern = pattern(expected.table(), escape);
        String schemaPattern = schema == null ? null : pattern(schema, escape);
        run.checkpoint();
        int tables = 0;
        try (ResultSet r = m.getTables(catalog, schemaPattern, tablePattern, new String[]{"TABLE"})) {
            while (r.next()) {
                run.checkpoint();
                if (!expected.table().equals(r.getString("TABLE_NAME"))
                        || !("TABLE".equalsIgnoreCase(r.getString("TABLE_TYPE"))
                        || "BASE TABLE".equalsIgnoreCase(r.getString("TABLE_TYPE")))) continue;
                tables++;
            }
        }
        if (tables != 1) throw new JdbcProblem(FailureCode.SCHEMA_DRIFT);
        int index = 0;
        try (ResultSet r = m.getColumns(catalog, schemaPattern, tablePattern, null)) {
            while (r.next()) {
                run.checkpoint();
                if (!expected.table().equals(r.getString("TABLE_NAME"))) continue;
                if (index >= expected.columns().size()) throw new JdbcProblem(FailureCode.SCHEMA_DRIFT);
                JdbcColumn column = expected.columns().get(index++);
                String auto = r.getString("IS_AUTOINCREMENT");
                if (!column.name().equals(r.getString("COLUMN_NAME"))
                        || column.jdbcType() != r.getInt("DATA_TYPE")
                        || !column.databaseTypeName().equalsIgnoreCase(r.getString("TYPE_NAME"))
                        || column.precision() != r.getInt("COLUMN_SIZE") || column.scale() != r.getInt("DECIMAL_DIGITS")
                        || (column.nullable() ? DatabaseMetaData.columnNullable : DatabaseMetaData.columnNoNulls) != r.getInt("NULLABLE")
                        || !(column.identity() ? "YES" : "NO").equalsIgnoreCase(auto)
                        || (writableColumns.contains(column.name()) && !"NO".equalsIgnoreCase(r.getString("IS_GENERATEDCOLUMN")))
                        || r.getInt("ORDINAL_POSITION") != index) throw new JdbcProblem(FailureCode.SCHEMA_DRIFT);
            }
        }
        if (index != expected.columns().size()) throw new JdbcProblem(FailureCode.SCHEMA_DRIFT);
        record Key(int order, String name) { }
        List<Key> keys = new ArrayList<>();
        try (ResultSet r = m.getPrimaryKeys(catalog, schema, expected.table())) {
            while (r.next()) {
                run.checkpoint();
                if (keys.size() >= expected.columns().size()) throw new JdbcProblem(FailureCode.SCHEMA_DRIFT);
                keys.add(new Key(r.getInt("KEY_SEQ"), r.getString("COLUMN_NAME")));
            }
        }
        keys.sort(Comparator.comparingInt(Key::order));
        for (int i = 0; i < keys.size(); i++) if (keys.get(i).order() != i + 1) throw new JdbcProblem(FailureCode.SCHEMA_DRIFT);
        if (!expected.primaryKey().equals(keys.stream().map(Key::name).toList())) throw new JdbcProblem(FailureCode.SCHEMA_DRIFT);
    }

    static void result(ResultSetMetaData metadata, List<JdbcColumn> columns) throws SQLException, JdbcProblem {
        // Query snapshots come from ResultSetMetaData itself, not DatabaseMetaData.getColumns.
        result(metadata, columns, null);
    }

    static void result(ResultSetMetaData metadata, List<JdbcColumn> columns, JdbcDialect tableDialect)
            throws SQLException, JdbcProblem {
        if (metadata.getColumnCount() != columns.size()) throw new JdbcProblem(FailureCode.SCHEMA_DRIFT);
        for (int index = 0; index < columns.size(); index++) {
            JdbcColumn column = columns.get(index);
            int i = index + 1;
            if (!column.name().equals(metadata.getColumnLabel(i)) || column.jdbcType() != metadata.getColumnType(i)
                    || !resultTypeMatches(metadata, i, column, tableDialect)
                    || column.precision() != metadata.getPrecision(i) || column.scale() != metadata.getScale(i)
                    || (column.nullable() ? ResultSetMetaData.columnNullable : ResultSetMetaData.columnNoNulls) != metadata.isNullable(i)) {
                throw new JdbcProblem(FailureCode.SCHEMA_DRIFT);
            }
        }
    }

    private static boolean resultTypeMatches(ResultSetMetaData metadata, int i, JdbcColumn column,
                                             JdbcDialect tableDialect) throws SQLException {
        String type = metadata.getColumnTypeName(i);
        String frozen = column.databaseTypeName();
        if (frozen.equalsIgnoreCase(type)) return true;
        // pgjdbc 42.7.1 keeps IDENTITY's intN in getColumns but reports a serial alias for
        // the same auto-increment result column. Never normalize the physical table snapshot.
        if (tableDialect != JdbcDialect.POSTGRESQL16 || !column.identity() || column.nullable()
                || column.scale() != 0 || !metadata.isAutoIncrement(i)) return false;
        return switch (column.jdbcType()) {
            case Types.SMALLINT -> column.precision() == 5 && frozen.equals("int2") && "smallserial".equals(type);
            case Types.INTEGER -> column.precision() == 10 && frozen.equals("int4") && "serial".equals(type);
            case Types.BIGINT -> column.precision() == 19 && frozen.equals("int8") && "bigserial".equals(type);
            default -> false;
        };
    }

    private static String pattern(String name, String escape) throws JdbcProblem {
        if (escape == null || escape.isEmpty()) {
            if (name.contains("%") || name.contains("_")) throw new JdbcProblem(FailureCode.SCHEMA_DRIFT);
            return name;
        }
        return name.replace(escape, escape + escape).replace("%", escape + "%").replace("_", escape + "_");
    }
}

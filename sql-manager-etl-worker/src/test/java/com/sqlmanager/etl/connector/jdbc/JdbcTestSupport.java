package com.sqlmanager.etl.connector.jdbc;

import com.sqlmanager.etl.core.FieldDefinition;
import com.sqlmanager.etl.core.ValueType;
import java.lang.reflect.*;
import java.sql.*;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Function;

/** Real H2 storage/transactions; shims ONLY advertised dialect/read-only support and explicit faults. */
final class JdbcTestSupport {
    static final JdbcDialect PG = JdbcDialect.POSTGRESQL16;
    static String q(String name) { return PG.quoteIdentifier(name); }
    static String table(String name) { return "\"PUBLIC\"." + q(name); }
    static Connection open(String database) throws SQLException {
        return DriverManager.getConnection("jdbc:h2:mem:" + database + ";DB_CLOSE_DELAY=-1;MODE=PostgreSQL;LOCK_TIMEOUT=1000");
    }
    static String database() { return "jdbc_" + UUID.randomUUID().toString().replace("-", ""); }
    static void sql(Connection c, String sql) throws SQLException { try (Statement s = c.createStatement()) { s.execute(sql); } }
    static long count(Connection c, String name) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT COUNT(*) FROM " + table(name))) {
            r.next(); return r.getLong(1);
        }
    }

    static JdbcTable snapshot(Connection connection, String table) throws SQLException { return snapshot(connection, table, PG); }
    static JdbcTable snapshot(Connection connection, String table, JdbcDialect dialect) throws SQLException {
        List<JdbcColumn> columns = new ArrayList<>();
        DatabaseMetaData m = connection.getMetaData();
        String pattern = table.replace("\\", "\\\\").replace("_", "\\_").replace("%", "\\%");
        try (ResultSet r = m.getColumns(connection.getCatalog(), "PUBLIC", pattern, null)) {
            while (r.next()) {
                String name = r.getString("COLUMN_NAME");
                int jdbc = r.getInt("DATA_TYPE"), precision = r.getInt("COLUMN_SIZE"), scale = r.getInt("DECIMAL_DIGITS");
                boolean nullable = r.getInt("NULLABLE") == DatabaseMetaData.columnNullable;
                String typeName = r.getString("TYPE_NAME");
                ValueType type = switch (jdbc) {
                    case Types.BOOLEAN, Types.BIT -> ValueType.BOOLEAN;
                    case Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT -> ValueType.INT64;
                    case Types.NUMERIC, Types.DECIMAL -> ValueType.DECIMAL;
                    case Types.VARCHAR, Types.CHAR, Types.LONGVARCHAR, Types.CLOB -> ValueType.STRING;
                    case Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB -> ValueType.BINARY;
                    case Types.DATE -> ValueType.DATE;
                    case Types.TIME -> ValueType.TIME;
                    case Types.TIMESTAMP -> dialect == JdbcDialect.MYSQL8 && typeName.equalsIgnoreCase("TIMESTAMP")
                            ? ValueType.INSTANT : ValueType.LOCAL_DATETIME;
                    case Types.TIMESTAMP_WITH_TIMEZONE -> ValueType.INSTANT;
                    default -> null;
                };
                FieldDefinition field = type == null ? null : type == ValueType.DECIMAL
                        ? FieldDefinition.decimal(name, nullable, precision, scale) : new FieldDefinition(name, type, nullable);
                columns.add(new JdbcColumn(name, nullable, field, jdbc, typeName, precision, scale, "YES".equals(r.getString("IS_AUTOINCREMENT"))));
            }
        }
        TreeMap<Integer, String> keys = new TreeMap<>();
        try (ResultSet r = m.getPrimaryKeys(connection.getCatalog(), "PUBLIC", table)) {
            while (r.next()) keys.put(r.getInt("KEY_SEQ"), r.getString("COLUMN_NAME"));
        }
        return new JdbcTable(dialect, "PUBLIC", table, columns, new ArrayList<>(keys.values()));
    }

    static JdbcBatchPlan plan(Connection c, String source, String target, JdbcBudgets budgets, String predicate,
                              JdbcBatchPlan.Mapping... mappings) throws SQLException {
        JdbcTable from = snapshot(c, source), to = snapshot(c, target);
        List<JdbcBatchPlan.Mapping> map = mappings.length == 0 ? from.recordSchema().fields().stream()
                .map(f -> new JdbcBatchPlan.Mapping(f.name(), f.name())).toList() : List.of(mappings);
        return new JdbcBatchPlan(from, to, map, JdbcPredicate.parse(predicate, from.recordSchema()), budgets);
    }
    static JdbcBudgets limits(int batch, long rows, int value, long bytes) { return new JdbcBudgets(batch, rows, 30, value, bytes, 2); }

    static final class Hooks implements ExecutionHooks {
        final List<String> events;
        int checks;
        int stopCheck = Integer.MAX_VALUE;
        FailureCode stop = FailureCode.CANCELLED;
        boolean cancelled, lost, reject, beforeThrow, afterThrow, rollbackAckThrow, unknownThrow;
        Consumer<Hooks> onCheck = h -> { };
        Hooks(List<String> events) { this.events = events; }
        Hooks() { this(new ArrayList<>()); }
        public void checkMayWrite() throws Exception {
            checks++;
            onCheck.accept(this);
            if (cancelled || checks >= stopCheck) { events.add("denied"); throw new Halt(stop); }
            if (lost) { events.add("lost"); throw new Halt(FailureCode.LEASE_LOST); }
            events.add("check");
        }
        public CommitDecision beforeCommit() throws Exception {
            events.add("before");
            if (beforeThrow) throw new SQLException("private value must never escape");
            return reject ? CommitDecision.REJECTED : CommitDecision.ACKNOWLEDGED;
        }
        public void afterCommit() throws Exception { events.add("after"); if (afterThrow) throw new SQLException("private after"); }
        public void afterRollback() throws Exception { events.add("rolled"); if (rollbackAckThrow) throw new SQLException("private rollback ACK"); }
        public void outcomeUnknown() throws Exception { events.add("unknown"); if (unknownThrow) throw new SQLException("private unknown"); }
    }

    static final class Probe implements InvocationHandler, AutoCloseable {
        final Connection raw;
        final List<String> events;
        final Connection connection;
        JdbcDialect dialect = PG;
        boolean readOnly, commitBeforeThrow, commitAfterThrow, rollbackThrow;
        boolean transactions = true, metadataDrift, resultDrift, warnAfterBatch;
        int advertisedMajor = 16;
        String advertisedProduct = "PostgreSQL";
        String advertisedUrl;
        String engine = "InnoDB", sqlMode = "STRICT_TRANS_TABLES,NO_AUTO_VALUE_ON_ZERO", zone = "+00:00";
        int commits, rollbacks, closes, batches, addBatches, utcReads, utcWrites, statementsClosed, resultsClosed;
        int fetchSize, maxRows, maxFieldSizeCalls, requestedHoldability = -1;
        org.postgresql.jdbc.PreferQueryMode pgQueryMode = org.postgresql.jdbc.PreferQueryMode.EXTENDED;
        boolean setUtc;
        Runnable onBatch = () -> { };
        Runnable onCommit = () -> { };
        Function<ResultSet, ResultSet> rowWrapper = Function.identity();
        final List<String> preparedSql = new ArrayList<>();
        Probe(Connection raw, List<String> events) {
            this.raw = raw; this.events = events;
            connection = proxy(Connection.class, this);
        }
        Probe(Connection raw) { this(raw, new ArrayList<>()); }
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            switch (name) {
                case "getMetaData": return metadata();
                case "unwrap":
                    if (args[0] == org.postgresql.PGConnection.class) {
                        return proxy(org.postgresql.PGConnection.class, (p, m, a) -> {
                            if (m.getName().equals("getPreferQueryMode")) return pgQueryMode;
                            throw new SQLException("unsupported test-only PGConnection operation");
                        });
                    }
                    break;
                case "setReadOnly": readOnly = (Boolean) args[0]; return null; // H2 ignores readOnly; verify requested protocol state.
                case "isReadOnly": return readOnly;
                case "commit":
                    commits++; events.add("commit");
                    if (commitBeforeThrow) throw new SQLException("secret url and row before commit");
                    raw.commit(); onCommit.run();
                    if (commitAfterThrow) throw new SQLException("secret url and row AFTER commit");
                    return null;
                case "rollback":
                    rollbacks++; events.add("rollback");
                    if (rollbackThrow) throw new SQLException("secret rollback");
                    raw.rollback(); return null;
                case "close": closes++; raw.close(); return null;
                case "prepareStatement": {
                    String sql = (String) args[0]; preparedSql.add(sql);
                    if (args.length == 4) requestedHoldability = (Integer) args[3];
                    if (sql.startsWith("SELECT ENGINE,")) {
                        sql = "SELECT '" + engine + "','BASE TABLE' WHERE ? IS NOT NULL AND ? IS NOT NULL";
                        return statement(raw.prepareStatement(sql), true);
                    }
                    if (dialect == JdbcDialect.MYSQL8) { args = args.clone(); args[0] = h2Quoted(sql); }
                    return statement((Statement) call(raw, method, args), sql.startsWith("INSERT"));
                }
                case "createStatement": return statement((Statement) call(raw, method, args), false);
                case "getWarnings": if (warnAfterBatch && batches > 0) return new SQLWarning("silent data loss"); break;
                default: break;
            }
            return call(raw, method, args);
        }
        private DatabaseMetaData metadata() throws SQLException {
            DatabaseMetaData m = raw.getMetaData();
            return proxy(DatabaseMetaData.class, (p, method, args) -> {
                switch (method.getName()) {
                    case "getDatabaseProductName": return advertisedProduct;
                    case "getDatabaseMajorVersion": return advertisedMajor;
                    case "getURL": return advertisedUrl == null ? m.getURL() : advertisedUrl;
                    case "supportsTransactions": return transactions;
                    case "getColumns", "getTables":
                        if (dialect == JdbcDialect.MYSQL8) {
                            args = args.clone(); args[1] = args[0]; args[0] = raw.getCatalog();
                        }
                        if (metadataDrift && method.getName().equals("getColumns")) {
                            ResultSet r = (ResultSet) call(m, method, args);
                            return proxy(ResultSet.class, (rp, rm, ra) -> rm.getName().equals("getString")
                                    && "COLUMN_NAME".equals(ra[0]) ? "drift" : call(r, rm, ra));
                        }
                        break;
                    case "getPrimaryKeys":
                        if (dialect == JdbcDialect.MYSQL8) { args = args.clone(); args[1] = args[0]; args[0] = raw.getCatalog(); }
                        break;
                    default: break;
                }
                return call(m, method, args);
            });
        }
        private Statement statement(Statement s, boolean writing) {
            Class<? extends Statement> type = s instanceof PreparedStatement ? PreparedStatement.class : Statement.class;
            return proxy(type, (p, method, args) -> {
                String name = method.getName();
                if (name.equals("close")) statementsClosed++;
                if (name.equals("setFetchSize")) {
                    fetchSize = (Integer) args[0];
                    // Assert Connector/J's real streaming sentinel without pretending H2 implements it.
                    if (advertisedProduct.equals("MySQL") && fetchSize == Integer.MIN_VALUE) return null;
                }
                if (name.equals("setMaxRows")) maxRows = (Integer) args[0];
                if (name.equals("setMaxFieldSize")) maxFieldSizeCalls++;
                if (name.equals("setTimestamp") && args.length == 3 && "UTC".equals(((Calendar) args[2]).getTimeZone().getID())) utcWrites++;
                if (name.equals("execute") && args != null && args.length > 0 && "SET SESSION time_zone='+00:00'".equals(args[0])) {
                    setUtc = true; return false;
                }
                if (name.equals("executeQuery") && args != null && args.length > 0) {
                    if ("SELECT @@session.time_zone".equals(args[0])) return raw.createStatement().executeQuery("SELECT '" + zone + "'");
                    if ("SELECT @@session.sql_mode".equals(args[0])) return raw.createStatement().executeQuery("SELECT '" + sqlMode + "'");
                }
                if (name.equals("addBatch")) addBatches++;
                Object result = call(s, method, args);
                if (name.equals("executeBatch")) { batches++; events.add("batch"); onBatch.run(); }
                if (result instanceof ResultSet r) {
                    ResultSet wrapped = proxy(ResultSet.class, (rp, rm, ra) -> {
                        if (rm.getName().equals("close")) resultsClosed++;
                        if (rm.getName().equals("getTimestamp") && ra.length == 2
                                && "UTC".equals(((Calendar) ra[1]).getTimeZone().getID())) utcReads++;
                        if (resultDrift && rm.getName().equals("getMetaData")) {
                            ResultSetMetaData md = r.getMetaData();
                            return proxy(ResultSetMetaData.class, (mp, mm, ma) -> mm.getName().equals("getColumnLabel") ? "drift" : call(md, mm, ma));
                        }
                        return call(r, rm, ra);
                    });
                    return writing ? wrapped : rowWrapper.apply(wrapped);
                }
                return result;
            });
        }
        // H2's backticks fold case, unlike MySQL; only translate identifier quoting for policy tests.
        private static String h2Quoted(String sql) {
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < sql.length(); i++) {
                char c = sql.charAt(i);
                if (c != '`') { out.append(c); continue; }
                StringBuilder identifier = new StringBuilder();
                while (++i < sql.length()) {
                    c = sql.charAt(i);
                    if (c == '`') {
                        if (i + 1 < sql.length() && sql.charAt(i + 1) == '`') { identifier.append('`'); i++; }
                        else break;
                    } else identifier.append(c);
                }
                out.append(q(identifier.toString()));
            }
            return out.toString();
        }
        void mysql() { dialect = JdbcDialect.MYSQL8; advertisedProduct = "MySQL"; advertisedMajor = 8; }
        @Override public void close() throws SQLException { raw.close(); }
    }

    @SuppressWarnings("unchecked")
    static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(JdbcTestSupport.class.getClassLoader(), new Class<?>[]{type}, handler);
    }
    static Object call(Object target, Method method, Object[] args) throws Throwable {
        try { return method.invoke(target, args); }
        catch (InvocationTargetException exception) { throw exception.getCause(); }
    }
}

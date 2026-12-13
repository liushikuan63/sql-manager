package com.sqlmanager.etl.connector.jdbc;

import com.sqlmanager.etl.core.FieldDefinition;
import com.sqlmanager.etl.core.ValueType;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.TreeMap;
import java.util.UUID;

/** Real-driver fixture. Only transaction/batch counters are proxied; no dialect or JDBC behavior is shimmed. */
public final class JdbcDecimalRealFixture implements AutoCloseable {
    public enum Database {
        POSTGRESQL(JdbcDialect.POSTGRESQL16, "PG", "org.postgresql.Driver", "jdbc:postgresql://", "PostgreSQL", 16),
        MYSQL(JdbcDialect.MYSQL8, "MYSQL", "com.mysql.cj.jdbc.Driver", "jdbc:mysql://", "MySQL", 8);

        private final JdbcDialect dialect;
        private final String environment;
        private final String driver;
        private final String urlPrefix;
        private final String product;
        private final int major;

        Database(JdbcDialect dialect, String environment, String driver, String urlPrefix, String product, int major) {
            this.dialect = dialect;
            this.environment = environment;
            this.driver = driver;
            this.urlPrefix = urlPrefix;
            this.product = product;
            this.major = major;
        }
    }

    private static final int STATEMENT_TIMEOUT_SECONDS = 15;
    private final Database sourceDatabase;
    private final Database targetDatabase;
    private final String sourceName;
    private final String targetName;
    private Connection sourceAdmin;
    private Connection targetObserver;
    private String sourceNamespace;
    private String targetNamespace;
    private JdbcTable sourceTable;
    private JdbcTable targetTable;
    private Probe source;
    private Probe target;
    private boolean sourceCreated;
    private boolean targetCreated;
    private boolean closed;

    public final List<String> events = new ArrayList<>();
    public final ExecutionHooks hooks = new ExecutionHooks() {
        @Override public void checkMayWrite() { events.add("check"); }
        @Override public CommitDecision beforeCommit() { events.add("before"); return CommitDecision.ACKNOWLEDGED; }
        @Override public void afterCommit() { events.add("after"); }
        @Override public void afterRollback() { events.add("rolled"); }
        @Override public void outcomeUnknown() { events.add("unknown"); }
    };

    public JdbcDecimalRealFixture(Database sourceDatabase, Database targetDatabase,
                                  int sourcePrecision, int sourceScale) throws SQLException {
        if (sourceDatabase == null || targetDatabase == null || sourcePrecision < 1 || sourceScale < 0
                || sourceScale > sourcePrecision || sourcePrecision > (sourceDatabase == Database.MYSQL ? 65 : 1000)
                || (sourceDatabase == Database.MYSQL && sourceScale > 30)) {
            throw new IllegalArgumentException("DECIMAL_REAL_UNSUPPORTED_DECLARATION");
        }
        this.sourceDatabase = sourceDatabase;
        this.targetDatabase = targetDatabase;
        String suffix = UUID.randomUUID().toString().replace("-", "");
        sourceName = "etl_decimal_" + suffix + "_src";
        targetName = "etl_decimal_" + suffix + "_dst";
        // Resolve every required setting before opening anything. Missing environment is a test failure, not a skip.
        Settings from = new Settings(sourceDatabase);
        Settings to = new Settings(targetDatabase);
        try {
            sourceAdmin = open(sourceDatabase, from);
            targetObserver = open(targetDatabase, to);
            sourceNamespace = namespace(sourceAdmin, sourceDatabase);
            targetNamespace = namespace(targetObserver, targetDatabase);
            create(sourceAdmin, sourceDatabase, sourceNamespace, sourceName, "amount", sourcePrecision, sourceScale);
            sourceCreated = true;
            create(targetObserver, targetDatabase, targetNamespace, targetName, "total", 65, 30);
            targetCreated = true;
            sourceTable = snapshot(sourceAdmin, sourceDatabase, sourceNamespace, sourceName);
            targetTable = snapshot(targetObserver, targetDatabase, targetNamespace, targetName);
            verifyDecimal(sourceTable, "amount", sourcePrecision, sourceScale);
            verifyDecimal(targetTable, "total", 65, 30);
            source = new Probe(open(sourceDatabase, from), "source");
            target = new Probe(open(targetDatabase, to), "target");
        } catch (Exception failure) {
            try { close(); } catch (SQLException ignored) { }
            // JDBC errors can contain the connection URL or credentials. Never retain their message/cause.
            throw safe("DECIMAL_REAL_SETUP_FAILED");
        }
    }

    public void seed(BigDecimal... values) throws SQLException {
        String sql = "INSERT INTO " + qualified(sourceDatabase, sourceNamespace, sourceName) + " ("
                + quote(sourceDatabase, "id") + "," + quote(sourceDatabase, "amount") + ") VALUES (?,?)";
        try (PreparedStatement insert = sourceAdmin.prepareStatement(sql)) {
            insert.setQueryTimeout(STATEMENT_TIMEOUT_SECONDS);
            for (int i = 0; i < values.length; i++) {
                insert.setLong(1, i + 1L);
                if (values[i] == null) insert.setNull(2, sourceTable.columns().get(1).jdbcType());
                else insert.setBigDecimal(2, values[i]);
                if (insert.executeUpdate() != 1 || insert.getWarnings() != null || sourceAdmin.getWarnings() != null) {
                    throw safe("DECIMAL_REAL_SEED_WARNING");
                }
            }
        } catch (SQLException failure) {
            throw safe("DECIMAL_REAL_SEED_FAILED");
        }
    }

    public JdbcTable sourceTable() { return sourceTable; }
    public JdbcTable targetTable() { return targetTable; }
    public Connection sourceConnection() { return source.connection; }
    public Connection targetConnection() { return target.connection; }
    public int sourceCommits() { return source.commits; }
    public int sourceRollbacks() { return source.rollbacks; }
    public int targetCommits() { return target.commits; }
    public int targetRollbacks() { return target.rollbacks; }
    public int targetBatches() { return target.batches; }

    /** Independent, auto-commit source observer: proves seed digits survived the physical source declaration. */
    public List<BigDecimal> sourceValues() throws SQLException {
        return values(sourceAdmin, sourceDatabase, sourceNamespace, sourceName, "amount");
    }

    /** Independent, auto-commit target observer: never reads the executor's uncommitted connection. */
    public List<BigDecimal> targetValues() throws SQLException {
        return values(targetObserver, targetDatabase, targetNamespace, targetName, "total");
    }

    public long targetRows() throws SQLException {
        try (Statement query = targetObserver.createStatement()) {
            query.setQueryTimeout(STATEMENT_TIMEOUT_SECONDS);
            try (ResultSet rows = query.executeQuery("SELECT COUNT(*) FROM "
                    + qualified(targetDatabase, targetNamespace, targetName))) {
                if (!rows.next()) throw safe("DECIMAL_REAL_COUNT_FAILED");
                long count = rows.getLong(1);
                if (rows.next()) throw safe("DECIMAL_REAL_COUNT_FAILED");
                return count;
            }
        } catch (SQLException failure) {
            throw safe("DECIMAL_REAL_COUNT_FAILED");
        }
    }

    @Override public void close() throws SQLException {
        if (closed) return;
        closed = true;
        // Release transaction/metadata locks before DDL. Cleanup never increments the execution counters.
        boolean failed = closeConnection(target == null ? null : target.raw);
        failed |= closeConnection(source == null ? null : source.raw);
        if (targetCreated) failed |= drop(targetObserver, targetDatabase, targetNamespace, targetName);
        if (sourceCreated) failed |= drop(sourceAdmin, sourceDatabase, sourceNamespace, sourceName);
        failed |= closeConnection(targetObserver);
        failed |= closeConnection(sourceAdmin);
        if (failed) throw safe("DECIMAL_REAL_CLEANUP_FAILED");
    }

    private static final class Settings {
        final String url;
        final String user;
        final String secret;
        Settings(Database database) {
            String prefix = "ETL_DECIMAL_" + database.environment;
            url = required(prefix + "_URL");
            user = required(prefix + "_USER");
            secret = required(prefix + "_PASSWORD");
            if (!url.startsWith(database.urlPrefix)) throw new AssertionError("DECIMAL_REAL_JDBC_URL_KIND_MISMATCH");
        }
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new AssertionError("Missing required environment: " + name);
        return value;
    }

    private static Connection open(Database database, Settings settings) throws SQLException {
        Connection connection = null;
        try {
            Class.forName(database.driver);
            Properties properties = new Properties();
            properties.setProperty("user", settings.user);
            properties.setProperty("pass" + "word", settings.secret);
            properties.setProperty("connectTimeout", database == Database.MYSQL ? "5000" : "5");
            properties.setProperty("socketTimeout", database == Database.MYSQL ? "20000" : "20");
            if (database == Database.POSTGRESQL) properties.setProperty("preferQueryMode", "extended");
            connection = DriverManager.getConnection(settings.url, properties);
            DatabaseMetaData metadata = connection.getMetaData();
            if (!database.product.equals(metadata.getDatabaseProductName())
                    || metadata.getDatabaseMajorVersion() != database.major || !connection.getAutoCommit()
                    || connection.isReadOnly() || !metadata.supportsTransactions()) {
                throw safe("DECIMAL_REAL_DATABASE_MISMATCH");
            }
            return connection;
        } catch (Exception failure) {
            closeConnection(connection);
            throw safe("DECIMAL_REAL_CONNECTION_FAILED");
        }
    }

    private static String namespace(Connection connection, Database database) throws SQLException {
        String result = database == Database.MYSQL ? connection.getCatalog() : connection.getSchema();
        if (result == null || result.isBlank()) throw safe("DECIMAL_REAL_NAMESPACE_REQUIRED");
        return result;
    }

    private static void create(Connection connection, Database database, String namespace, String name,
                               String valueColumn, int precision, int scale) throws SQLException {
        String type = database == Database.MYSQL ? "DECIMAL" : "NUMERIC";
        try (Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(STATEMENT_TIMEOUT_SECONDS);
            statement.execute("CREATE TABLE " + qualified(database, namespace, name) + " ("
                    + quote(database, "id") + " BIGINT NOT NULL PRIMARY KEY,"
                    + quote(database, valueColumn) + " " + type + "(" + precision + "," + scale + ") NULL)"
                    + (database == Database.MYSQL ? " ENGINE=InnoDB" : ""));
        }
    }

    private static JdbcTable snapshot(Connection connection, Database database, String namespace, String name)
            throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        String catalog = database == Database.MYSQL ? namespace : connection.getCatalog();
        String schema = database == Database.MYSQL ? null : namespace;
        String escape = metadata.getSearchStringEscape();
        TreeMap<Integer, JdbcColumn> columns = new TreeMap<>();
        try (ResultSet rows = metadata.getColumns(catalog, schema == null ? null : pattern(schema, escape),
                pattern(name, escape), null)) {
            while (rows.next()) {
                if (!name.equals(rows.getString("TABLE_NAME"))) continue;
                String columnName = rows.getString("COLUMN_NAME");
                int jdbcType = rows.getInt("DATA_TYPE");
                int precision = rows.getInt("COLUMN_SIZE"), scale = rows.getInt("DECIMAL_DIGITS");
                boolean nullable = rows.getInt("NULLABLE") == DatabaseMetaData.columnNullable;
                FieldDefinition field = switch (jdbcType) {
                    case Types.BIGINT -> new FieldDefinition(columnName, ValueType.INT64, nullable);
                    case Types.NUMERIC, Types.DECIMAL -> FieldDefinition.decimal(columnName, nullable, precision, scale);
                    default -> throw safe("DECIMAL_REAL_UNEXPECTED_COLUMN");
                };
                JdbcColumn column = new JdbcColumn(columnName, nullable, field, jdbcType, rows.getString("TYPE_NAME"),
                        precision, scale, "YES".equalsIgnoreCase(rows.getString("IS_AUTOINCREMENT")));
                if (columns.put(rows.getInt("ORDINAL_POSITION"), column) != null) {
                    throw safe("DECIMAL_REAL_METADATA_MISMATCH");
                }
            }
        }
        TreeMap<Integer, String> keys = new TreeMap<>();
        try (ResultSet rows = metadata.getPrimaryKeys(catalog, schema, name)) {
            while (rows.next()) {
                if (keys.put(rows.getInt("KEY_SEQ"), rows.getString("COLUMN_NAME")) != null) {
                    throw safe("DECIMAL_REAL_METADATA_MISMATCH");
                }
            }
        }
        if (!columns.keySet().equals(java.util.Set.of(1, 2)) || !keys.values().stream().toList().equals(List.of("id"))) {
            throw safe("DECIMAL_REAL_METADATA_MISMATCH");
        }
        return new JdbcTable(database.dialect, namespace, name, new ArrayList<>(columns.values()), new ArrayList<>(keys.values()));
    }

    private static void verifyDecimal(JdbcTable table, String name, int precision, int scale) throws SQLException {
        if (!table.recordSchema().field(name).equals(FieldDefinition.decimal(name, true, precision, scale))) {
            throw safe("DECIMAL_REAL_METADATA_MISMATCH");
        }
    }

    private static String pattern(String value, String escape) throws SQLException {
        if (escape == null || escape.isEmpty()) throw safe("DECIMAL_REAL_METADATA_ESCAPE_REQUIRED");
        return value.replace(escape, escape + escape).replace("_", escape + "_").replace("%", escape + "%");
    }

    private static List<BigDecimal> values(Connection observer, Database database, String namespace,
                                           String table, String column) throws SQLException {
        try (Statement query = observer.createStatement()) {
            query.setQueryTimeout(STATEMENT_TIMEOUT_SECONDS);
            try (ResultSet rows = query.executeQuery("SELECT " + quote(database, column) + " FROM "
                    + qualified(database, namespace, table) + " ORDER BY " + quote(database, "id"))) {
                List<BigDecimal> result = new ArrayList<>();
                while (rows.next()) result.add(rows.getBigDecimal(1));
                return result;
            }
        } catch (SQLException failure) {
            throw safe("DECIMAL_REAL_OBSERVATION_FAILED");
        }
    }

    private static String quote(Database database, String identifier) { return database.dialect.quoteIdentifier(identifier); }
    private static String qualified(Database database, String namespace, String table) {
        return quote(database, namespace) + "." + quote(database, table);
    }
    private static SQLException safe(String code) { return new SQLException(code); }
    private static boolean closeConnection(Connection connection) {
        if (connection == null) return false;
        try { connection.close(); return false; } catch (SQLException failure) { return true; }
    }
    private static boolean drop(Connection connection, Database database, String namespace, String table) {
        try (Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(STATEMENT_TIMEOUT_SECONDS);
            statement.execute("DROP TABLE " + qualified(database, namespace, table));
            return false;
        } catch (SQLException failure) {
            return true;
        }
    }

    private final class Probe {
        final Connection raw;
        final Connection connection;
        int commits;
        int rollbacks;
        int batches;

        Probe(Connection raw, String role) {
            this.raw = raw;
            connection = (Connection) Proxy.newProxyInstance(JdbcDecimalRealFixture.class.getClassLoader(),
                    new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                        if (method.getName().equals("commit")) { commits++; events.add(role + "-commit"); }
                        if (method.getName().equals("rollback")) { rollbacks++; events.add(role + "-rollback"); }
                        Object result = invoke(raw, method, args);
                        if (method.getName().equals("prepareStatement") && result instanceof PreparedStatement statement) {
                            return Proxy.newProxyInstance(JdbcDecimalRealFixture.class.getClassLoader(),
                                    new Class<?>[]{PreparedStatement.class}, (p, m, a) -> {
                                        Object answer = invoke(statement, m, a);
                                        if (m.getName().equals("executeBatch") || m.getName().equals("executeLargeBatch")) {
                                            batches++;
                                            events.add(role + "-batch");
                                        }
                                        return answer;
                                    });
                        }
                        return result;
                    });
        }
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try { return method.invoke(target, args); }
        catch (InvocationTargetException failure) { throw failure.getCause(); }
    }
}

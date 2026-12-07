package com.sqlmanager.engine.migration;

import com.sqlmanager.common.util.SqlDialectUtil;
import com.sqlmanager.engine.metadata.model.ColumnMeta;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Preserves generated-column semantics while source identity values are copied
 * explicitly into a generated target table.
 */
final class IdentityColumnSupport {

    private static final String MYSQL_ZERO_MODE = "NO_AUTO_VALUE_ON_ZERO";
    private static final String MYSQL_SQL_MODE_QUERY = "SELECT @@SESSION.sql_mode";
    private static final String MYSQL_SQL_MODE_UPDATE = "SET SESSION sql_mode = ?";

    private static final String PG_SEQUENCE_DISCOVERY_QUERY =
            "SELECT pg_get_serial_sequence(?, ?)";
    private static final String PG_TABLE_COLUMNS_QUERY =
            "SELECT a.attname FROM pg_catalog.pg_attribute a "
                    + "WHERE a.attrelid = CAST(? AS regclass) "
                    + "AND a.attnum > 0 AND NOT a.attisdropped ORDER BY a.attnum";
    private static final String PG_SEQUENCE_METADATA_QUERY =
            "SELECT c.oid::bigint, n.nspname, c.relname, "
                    + "s.seqincrement, s.seqmin, s.seqmax, s.seqstart, s.seqcache, s.seqcycle "
                    + "FROM pg_catalog.pg_sequence s "
                    + "JOIN pg_catalog.pg_class c ON c.oid = s.seqrelid "
                    + "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
                    + "WHERE s.seqrelid = CAST(? AS regclass)";
    private static final String PG_SEQUENCE_NEXT_VALUE_QUERY =
            "SELECT nextval(CAST(? AS regclass))";

    private static final String SQL_SERVER_IDENTITY_QUERY =
            "SELECT COUNT(*) FROM sys.columns c "
                    + "INNER JOIN sys.tables t ON t.object_id = c.object_id "
                    + "INNER JOIN sys.schemas s ON s.schema_id = t.schema_id "
                    + "WHERE s.name = COALESCE(NULLIF(?, ''), SCHEMA_NAME()) "
                    + "AND t.name = ? AND c.name = ? AND c.is_identity = 1";

    private IdentityColumnSupport() {
    }

    static Session open(Connection connection, MigrationContext context) throws SQLException {
        String identityInsertTable = enableIdentityInsertIfNeeded(connection, context);
        List<PgSequencePlan> pgSequences = discoverPgSequences(connection, context);
        verifyPgSequenceMaintenanceBeforeWrite(connection, context, pgSequences);
        return new Session(identityInsertTable, pgSequences);
    }

    /**
     * Enables explicit identity values for SQL Server and Dameng targets.
     *
     * <p>Both engines reject an explicit value for a generated column unless the
     * session switched the table into identity-insert mode. Returning the quoted
     * table name (instead of a boolean) keeps the exact statement pair used at
     * finish time, so a reconnect path can re-issue the same ON statement.</p>
     *
     * @return the quoted table with identity insert enabled, or {@code null}
     */
    static String enableIdentityInsertIfNeeded(Connection connection,
                                               MigrationContext context) throws SQLException {
        if (insertedColumnNames(context).isEmpty()) {
            return null;
        }
        String database = database(context);
        final boolean hasIdentity;
        if ("SQLSERVER".equals(database)) {
            hasIdentity = hasSqlServerIdentityColumn(connection, context);
        } else if ("DAMENG".equals(database)) {
            hasIdentity = hasDamengIdentityColumn(connection, context);
        } else {
            return null;
        }
        if (!hasIdentity) {
            return null;
        }
        String table = quotedTable(context);
        executeStatement(connection, "SET IDENTITY_INSERT " + table + " ON");
        return table;
    }

    /**
     * MySQL normally treats an explicit zero written to an AUTO_INCREMENT column
     * as a request to generate a new value. Preserve cross-database identity keys
     * by adding NO_AUTO_VALUE_ON_ZERO only while one write batch is being loaded.
     *
     * <p>The exact original session mode is restored before the caller commits.
     * Keeping this scope inside {@link BatchWriter#writeBatch} makes the rule apply
     * equally to the primary connection, private shard connections, and replacement
     * connections opened after a transport failure. It also prevents a pooled JDBC
     * connection from carrying the temporary mode into its next borrower.</p>
     */
    static MySqlModeScope preserveMySqlExplicitZero(Connection connection,
                                                     MigrationContext context)
            throws SQLException {
        if (!isMySqlFamily(context) || !isActualMySqlFamilyConnection(connection)) {
            return MySqlModeScope.noop();
        }

        String originalMode = readMySqlSqlMode(connection);
        if (containsSqlMode(originalMode, MYSQL_ZERO_MODE)) {
            return MySqlModeScope.noop();
        }

        String augmentedMode = originalMode.isEmpty()
                ? MYSQL_ZERO_MODE
                : originalMode + "," + MYSQL_ZERO_MODE;
        writeMySqlSqlMode(connection, augmentedMode);
        return new MySqlModeScope(connection, originalMode, true);
    }

    private static boolean isMySqlFamily(MigrationContext context) {
        String db = database(context);
        return "MYSQL".equals(db) || "MARIADB".equals(db);
    }

    private static boolean isActualMySqlFamilyConnection(Connection connection)
            throws SQLException {
        if (connection == null) {
            throw new SQLException("无法配置 MySQL 会话模式: 目标连接为空");
        }
        DatabaseMetaData metadata = connection.getMetaData();
        String product = metadata == null ? null : metadata.getDatabaseProductName();
        if (product == null) {
            return false;
        }
        String normalized = product.toUpperCase(Locale.ROOT);
        return normalized.contains("MYSQL") || normalized.contains("MARIADB");
    }

    private static String readMySqlSqlMode(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(MYSQL_SQL_MODE_QUERY);
             ResultSet resultSet = statement.executeQuery()) {
            if (!resultSet.next()) {
                throw new SQLException("读取 MySQL 会话 sql_mode 未返回结果");
            }
            String mode = resultSet.getString(1);
            return mode == null ? "" : mode;
        }
    }

    private static void writeMySqlSqlMode(Connection connection, String mode)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(MYSQL_SQL_MODE_UPDATE)) {
            statement.setString(1, mode);
            statement.executeUpdate();
        }
    }

    private static boolean containsSqlMode(String modes, String expected) {
        if (modes == null || modes.trim().isEmpty()) {
            return false;
        }
        for (String mode : modes.split(",")) {
            if (expected.equalsIgnoreCase(mode.trim())) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasSqlServerIdentityColumn(Connection connection,
                                                       MigrationContext context) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(SQL_SERVER_IDENTITY_QUERY)) {
            statement.setString(1, blankToEmpty(context.getDestSchema()));
            statement.setString(2, context.getDestTable());
            for (String columnName : insertedColumnNames(context)) {
                statement.setString(3, columnName);
                try (ResultSet resultSet = statement.executeQuery()) {
                    if (resultSet.next() && resultSet.getLong(1) > 0L) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * Detects an identity (generated) column on a Dameng target through standard
     * JDBC column metadata ({@code IS_AUTOINCREMENT}), because the Dameng driver
     * is optional and no vendor dictionary is bundled.
     *
     * <p>Identifier folding differs between quoted and unquoted objects, so the
     * catalog is probed with the declared name plus its upper/lower-case variants
     * and the first table match wins. When the catalog cannot answer, the planned
     * target metadata decides; enabling the session flag on a table without an
     * identity column fails visibly at {@code SET IDENTITY_INSERT}, which is
     * preferable to silently dropping identity values.</p>
     */
    private static boolean hasDamengIdentityColumn(Connection connection,
                                                    MigrationContext context) throws SQLException {
        try {
            Boolean metadataAnswer = readDamengAutoIncrement(connection, context);
            if (metadataAnswer != null) {
                return metadataAnswer;
            }
        } catch (SQLException ignored) {
            // Fall back to the planned metadata below instead of aborting a
            // migration only because optional catalog introspection failed.
        }
        return plannedIdentityColumn(context);
    }

    private static Boolean readDamengAutoIncrement(Connection connection,
                                                    MigrationContext context) throws SQLException {
        if (connection == null || context == null || blankToEmpty(context.getDestTable()).isEmpty()) {
            return null;
        }
        DatabaseMetaData metadata = connection.getMetaData();
        if (metadata == null) {
            return null;
        }
        Set<String> insertedUpper = new LinkedHashSet<>();
        for (String columnName : insertedColumnNames(context)) {
            insertedUpper.add(columnName.toUpperCase(Locale.ROOT));
        }
        for (String schemaCandidate : identifierCandidates(context.getDestSchema())) {
            for (String tableCandidate : identifierCandidates(context.getDestTable())) {
                ResultSet columns = metadata.getColumns(null, schemaCandidate, tableCandidate, null);
                if (columns == null) {
                    continue;
                }
                boolean tableMatched = false;
                boolean autoIncrement = false;
                try {
                    while (columns.next()) {
                        String tableName = columns.getString("TABLE_NAME");
                        if (tableName == null || !tableName.equalsIgnoreCase(tableCandidate)) {
                            continue;
                        }
                        tableMatched = true;
                        String columnName = columns.getString("COLUMN_NAME");
                        if (columnName == null
                                || !insertedUpper.contains(columnName.toUpperCase(Locale.ROOT))) {
                            continue;
                        }
                        if ("YES".equalsIgnoreCase(columns.getString("IS_AUTOINCREMENT"))) {
                            autoIncrement = true;
                        }
                    }
                } finally {
                    columns.close();
                }
                if (tableMatched) {
                    return autoIncrement;
                }
            }
        }
        return null;
    }

    /** Catalog probe order: declared name first, then the folded variants Dameng stores. */
    private static List<String> identifierCandidates(String identifier) {
        String value = blankToEmpty(identifier);
        if (value.isEmpty()) {
            return Collections.singletonList(null);
        }
        Set<String> candidates = new LinkedHashSet<>();
        candidates.add(value);
        candidates.add(value.toUpperCase(Locale.ROOT));
        candidates.add(value.toLowerCase(Locale.ROOT));
        return new ArrayList<>(candidates);
    }

    /**
     * Fallback answer built from the target table model this migration generated
     * or planned. It cannot observe columns that were added outside the tool.
     */
    private static boolean plannedIdentityColumn(MigrationContext context) {
        if (context == null || context.getTargetTableMeta() == null
                || context.getTargetTableMeta().getColumns() == null) {
            return false;
        }
        Set<String> inserted = new LinkedHashSet<>(insertedColumnNames(context));
        for (ColumnMeta column : context.getTargetTableMeta().getColumns()) {
            if (column == null || !column.isAutoIncrement()
                    || column.getColumnName() == null || column.getColumnName().trim().isEmpty()) {
                continue;
            }
            if (inserted.contains(column.getColumnName())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Discover and validate every owned sequence before the first data batch is
     * written. Cached or cycling sequences cannot provide a provably monotonic
     * frontier, so they are deliberately rejected instead of guessed at later.
     */
    private static List<PgSequencePlan> discoverPgSequences(
            Connection connection, MigrationContext context) throws SQLException {
        if (!("POSTGRESQL".equals(database(context)) || "HIGHGO".equals(database(context)))) {
            return Collections.emptyList();
        }
        List<String> insertedColumns = insertedColumnNames(context);
        if (insertedColumns.isEmpty()) {
            return Collections.emptyList();
        }
        if (connection == null) {
            throw new SQLException("无法发现 PostgreSQL/HighGo 目标序列: 目标连接为空");
        }

        String relationName = quotedTable(context);
        List<String> physicalColumns = readPgPhysicalColumnNames(connection, relationName);
        Map<Long, PgSequencePlan> sequencesByOid = new LinkedHashMap<>();
        for (String columnName : insertedColumns) {
            String physicalColumnName = resolvePgPhysicalColumnName(
                    columnName, physicalColumns, relationName);
            String sequenceRegclass = findPgSequence(
                    connection, relationName, physicalColumnName);
            if (sequenceRegclass == null || sequenceRegclass.trim().isEmpty()) {
                continue;
            }
            PgSequencePlan plan = readPgSequenceMetadata(
                    connection, physicalColumnName, sequenceRegclass);
            validatePgSequence(plan);
            PgSequencePlan duplicate = sequencesByOid.putIfAbsent(plan.oid, plan);
            if (duplicate != null && !duplicate.columnName.equals(plan.columnName)) {
                throw new SQLException("多个目标列共享同一序列，无法安全自动同步: "
                        + plan.qualifiedSqlName());
            }
        }
        List<PgSequencePlan> plans = new ArrayList<>(sequencesByOid.values());
        plans.sort(Comparator.comparing(PgSequencePlan::qualifiedSqlName));
        return Collections.unmodifiableList(plans);
    }

    private static List<String> readPgPhysicalColumnNames(
            Connection connection, String relationName) throws SQLException {
        List<String> columnNames = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(
                PG_TABLE_COLUMNS_QUERY)) {
            statement.setString(1, relationName);
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    String columnName = resultSet.getString(1);
                    if (columnName != null && !columnName.isEmpty()) {
                        columnNames.add(columnName);
                    }
                }
            }
        }
        return columnNames;
    }

    private static String resolvePgPhysicalColumnName(
            String requestedName, List<String> physicalColumns,
            String relationName) throws SQLException {
        for (String physicalColumn : physicalColumns) {
            if (physicalColumn.equals(requestedName)) {
                return physicalColumn;
            }
        }
        String foldedName = SqlDialectUtil.foldPgCase(requestedName);
        if (!foldedName.equals(requestedName)) {
            for (String physicalColumn : physicalColumns) {
                if (physicalColumn.equals(foldedName)) {
                    return physicalColumn;
                }
            }
        }
        throw new SQLException("目标表列不存在，无法发现关联序列: table="
                + relationName + ", column=" + requestedName);
    }

    private static String findPgSequence(Connection connection, String relationName,
                                         String columnName) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                PG_SEQUENCE_DISCOVERY_QUERY)) {
            statement.setString(1, relationName);
            statement.setString(2, columnName);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() ? resultSet.getString(1) : null;
            }
        }
    }

    private static PgSequencePlan readPgSequenceMetadata(
            Connection connection, String columnName, String sequenceRegclass)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                PG_SEQUENCE_METADATA_QUERY)) {
            statement.setString(1, sequenceRegclass);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    throw new SQLException("无法读取目标序列元数据: " + sequenceRegclass);
                }
                return new PgSequencePlan(
                        columnName,
                        sequenceRegclass,
                        resultSet.getLong(1),
                        resultSet.getString(2),
                        resultSet.getString(3),
                        resultSet.getLong(4),
                        resultSet.getLong(5),
                        resultSet.getLong(6),
                        resultSet.getLong(7),
                        resultSet.getLong(8),
                        resultSet.getBoolean(9));
            }
        }
    }

    private static void validatePgSequence(PgSequencePlan plan) throws SQLException {
        if (plan.schemaName == null || plan.schemaName.isEmpty()
                || plan.sequenceName == null || plan.sequenceName.isEmpty()) {
            throw new SQLException("目标序列名称无效: " + plan.sequenceRegclass);
        }
        if (plan.increment == 0L) {
            throw new SQLException("目标序列步长不能为 0: " + plan.qualifiedSqlName());
        }
        if (plan.minimum > plan.maximum || plan.start < plan.minimum || plan.start > plan.maximum) {
            throw new SQLException("目标序列边界无效: " + plan.qualifiedSqlName());
        }
        if (plan.cacheSize != 1L) {
            throw new SQLException("目标序列 CACHE=" + plan.cacheSize
                    + "，存在会话预取号段，无法安全自动同步；请先设置 CACHE 1: "
                    + plan.qualifiedSqlName());
        }
        if (plan.cycle) {
            throw new SQLException("循环序列无法安全自动同步，请先关闭 CYCLE: "
                    + plan.qualifiedSqlName());
        }
    }

    /**
     * Execute the exact table/sequence lock operations needed at finish on a
     * fresh connection, then always roll the transaction back. This proves the
     * migration role can perform maintenance before any data batch is written,
     * without consuming sequence values or leaving a catalog change behind.
     */
    private static void verifyPgSequenceMaintenanceBeforeWrite(
            Connection currentConnection, MigrationContext context,
            List<PgSequencePlan> plans) throws SQLException {
        if (plans == null || plans.isEmpty()) {
            return;
        }
        Supplier<Connection> supplier = context.getDestConnSupplier();
        if (supplier == null) {
            throw new SQLException("无法在独立事务中预检目标序列维护权限: 缺少目标连接工厂");
        }

        final Connection probeConnection;
        try {
            probeConnection = supplier.get();
        } catch (RuntimeException e) {
            throw new SQLException("打开目标序列权限预检连接失败: " + e.getMessage(), e);
        }
        if (probeConnection == null) {
            throw new SQLException("打开目标序列权限预检连接失败: 连接工厂返回 null");
        }
        if (probeConnection == currentConnection) {
            throw new SQLException("目标连接工厂返回当前迁移连接，无法隔离序列权限预检事务");
        }

        SQLException failure = null;
        boolean transactionStarted = false;
        try {
            probeConnection.setAutoCommit(false);
            transactionStarted = true;
            executeStatement(probeConnection, "LOCK TABLE " + quotedTable(context)
                    + " IN ACCESS EXCLUSIVE MODE");
            for (PgSequencePlan plan : plans) {
                executeStatement(probeConnection, "ALTER SEQUENCE "
                        + plan.qualifiedSqlName() + " CACHE 1");
            }
        } catch (SQLException e) {
            failure = e;
        } finally {
            if (transactionStarted) {
                try {
                    probeConnection.rollback();
                } catch (SQLException rollbackFailure) {
                    if (failure == null) {
                        failure = rollbackFailure;
                    } else {
                        failure.addSuppressed(rollbackFailure);
                    }
                }
            }
            try {
                probeConnection.close();
            } catch (SQLException closeFailure) {
                if (failure == null) {
                    failure = closeFailure;
                } else {
                    failure.addSuppressed(closeFailure);
                }
            }
        }
        if (failure != null) {
            throw new SQLException(
                    "目标序列维护权限预检失败，迁移尚未写入数据: "
                            + failure.getMessage(), failure);
        }
    }

    private static void assertSequenceDefinitionUnchanged(
            PgSequencePlan expected, PgSequencePlan actual) throws SQLException {
        if (expected.oid != actual.oid
                || expected.increment != actual.increment
                || expected.minimum != actual.minimum
                || expected.maximum != actual.maximum
                || expected.start != actual.start
                || expected.cacheSize != actual.cacheSize
                || expected.cycle != actual.cycle
                || !expected.schemaName.equals(actual.schemaName)
                || !expected.sequenceName.equals(actual.sequenceName)) {
            throw new SQLException("迁移期间目标序列定义发生变化，拒绝自动同步: "
                    + expected.qualifiedSqlName());
        }
    }

    private static Long readPgTableExtremum(
            Connection connection, MigrationContext context, PgSequencePlan plan)
            throws SQLException {
        String aggregate = plan.increment > 0L ? "MAX" : "MIN";
        String quotedColumn = quotePgIdentifierExact(plan.columnName);
        String sql = "SELECT " + aggregate + "(" + quotedColumn + ") FROM "
                + quotedTable(context);
        try (PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet resultSet = statement.executeQuery()) {
            if (!resultSet.next()) {
                throw new SQLException("读取目标表序列边界未返回结果: " + plan.columnName);
            }
            BigDecimal value = resultSet.getBigDecimal(1);
            if (value == null) {
                return null;
            }
            try {
                return value.longValueExact();
            } catch (ArithmeticException e) {
                throw new SQLException("目标列边界不是有效 BIGINT，无法同步序列: "
                        + plan.columnName + "=" + value, e);
            }
        }
    }

    private static long readPgNextValue(Connection connection, PgSequencePlan plan)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                PG_SEQUENCE_NEXT_VALUE_QUERY)) {
            statement.setString(1, plan.sequenceRegclass);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    throw new SQLException("读取目标序列当前前沿未返回结果: "
                            + plan.qualifiedSqlName());
                }
                return resultSet.getLong(1);
            }
        }
    }

    static long choosePgRestartValue(long currentNext, Long tableExtremum,
                                     long increment, long minimum, long maximum)
            throws SQLException {
        if (increment == 0L || minimum > maximum
                || currentNext < minimum || currentNext > maximum) {
            throw new SQLException("目标序列当前前沿或边界无效");
        }
        long restart = currentNext;
        if (tableExtremum != null) {
            final long tableNext;
            try {
                tableNext = Math.addExact(tableExtremum, increment);
            } catch (ArithmeticException e) {
                throw new SQLException("目标列边界加序列步长后溢出 BIGINT: "
                        + tableExtremum + " + " + increment, e);
            }
            restart = increment > 0L
                    ? Math.max(currentNext, tableNext)
                    : Math.min(currentNext, tableNext);
        }
        if (restart < minimum || restart > maximum) {
            throw new SQLException("目标序列没有可用的下一个值: restart=" + restart
                    + ", range=[" + minimum + "," + maximum + "]");
        }
        return restart;
    }

    private static void synchronizePgSequences(
            Connection connection, MigrationContext context,
            List<PgSequencePlan> expectedPlans) throws SQLException {
        if (expectedPlans == null || expectedPlans.isEmpty()) {
            return;
        }

        // The table lock drains in-flight inserts before extrema are read. Sequence
        // locks are acquired for every plan before any nextval or RESTART executes,
        // preventing a later lock failure from leaving a subset restarted.
        executeStatement(connection, "LOCK TABLE " + quotedTable(context)
                + " IN ACCESS EXCLUSIVE MODE");
        for (PgSequencePlan plan : expectedPlans) {
            executeStatement(connection, "ALTER SEQUENCE "
                    + plan.qualifiedSqlName() + " CACHE 1");
        }
        for (PgSequencePlan expected : expectedPlans) {
            PgSequencePlan actual = readPgSequenceMetadata(
                    connection, expected.columnName, expected.sequenceRegclass);
            validatePgSequence(actual);
            assertSequenceDefinitionUnchanged(expected, actual);
        }

        Map<PgSequencePlan, Long> tableExtrema = new LinkedHashMap<>();
        for (PgSequencePlan plan : expectedPlans) {
            tableExtrema.put(plan, readPgTableExtremum(connection, context, plan));
        }
        Map<PgSequencePlan, Long> restartValues = new LinkedHashMap<>();
        for (PgSequencePlan plan : expectedPlans) {
            long currentNext = readPgNextValue(connection, plan);
            restartValues.put(plan, choosePgRestartValue(
                    currentNext, tableExtrema.get(plan), plan.increment,
                    plan.minimum, plan.maximum));
        }
        for (Map.Entry<PgSequencePlan, Long> restart : restartValues.entrySet()) {
            executeStatement(connection, "ALTER SEQUENCE "
                    + restart.getKey().qualifiedSqlName()
                    + " RESTART WITH " + restart.getValue());
        }
    }

    private static List<String> insertedColumnNames(MigrationContext context) {
        if (context == null) {
            return Collections.emptyList();
        }
        Set<String> names = new LinkedHashSet<>();
        if (context.getColumnMappings() != null) {
            for (MigrationContext.ColumnMapping mapping : context.getColumnMappings()) {
                if (mapping != null && mapping.getDestColumnName() != null
                        && !mapping.getDestColumnName().trim().isEmpty()) {
                    names.add(mapping.getDestColumnName());
                }
            }
        }
        if (names.isEmpty() && context.getTargetTableMeta() != null
                && context.getTargetTableMeta().getColumns() != null) {
            for (ColumnMeta column : context.getTargetTableMeta().getColumns()) {
                if (column != null && column.getColumnName() != null
                        && !column.getColumnName().trim().isEmpty()) {
                    names.add(column.getColumnName());
                }
            }
        }
        return new ArrayList<>(names);
    }

    private static String quotedTable(MigrationContext context) {
        return SqlDialectUtil.quoteTableName(
                context.getDestSchema(), context.getDestTable(), context.getDestDbType());
    }

    private static String database(MigrationContext context) {
        return context == null || context.getDestDbType() == null
                ? "" : context.getDestDbType().trim().toUpperCase(Locale.ROOT);
    }

    private static String blankToEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    private static void executeStatement(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static void synchronizePgSequencesOnCleanConnection(
                                                                 Connection currentConnection,
                                                                 MigrationContext context,
                                                                 List<PgSequencePlan> pgSequencePlans)
            throws CommitOutcomeUnknownException {
        if (pgSequencePlans == null || pgSequencePlans.isEmpty()) {
            return;
        }

        Connection sequenceConnection = null;
        boolean closeSequenceConnection = false;
        CommitOutcomeUnknownException failure = null;
        try {
            Supplier<Connection> supplier = context.getDestConnSupplier();
            if (supplier != null) {
                try {
                    sequenceConnection = supplier.get();
                } catch (RuntimeException e) {
                    throw new SQLException("打开序列同步连接失败: " + e.getMessage(), e);
                }
                if (sequenceConnection == null) {
                    throw new SQLException("打开序列同步连接失败: 连接工厂返回 null");
                }
                closeSequenceConnection = sequenceConnection != currentConnection;
            } else {
                sequenceConnection = currentConnection;
                if (sequenceConnection == null) {
                    throw new SQLException("无法同步目标序列: 目标连接为空");
                }
            }
            if (sequenceConnection == currentConnection) {
                // A supplier should return a fresh connection, but a defensive
                // identity check prevents an accidental same-connection supplier
                // from committing pending migration work.
                sequenceConnection.rollback();
            }

            sequenceConnection.setAutoCommit(false);
            synchronizePgSequences(sequenceConnection, context, pgSequencePlans);
            try {
                sequenceConnection.commit();
            } catch (SQLException e) {
                throw new CommitOutcomeUnknownException(
                        "目标序列同步提交结果未知，禁止自动重试: taskId=" + context.getTaskId(), e);
            }
        } catch (CommitOutcomeUnknownException e) {
            failure = e;
        } catch (SQLException e) {
            if (sequenceConnection != null) {
                try {
                    sequenceConnection.rollback();
                } catch (SQLException rollbackFailure) {
                    e.addSuppressed(rollbackFailure);
                }
            }
            failure = new CommitOutcomeUnknownException(
                    "目标序列收尾失败，已提交数据禁止自动重试: taskId="
                            + context.getTaskId(), e);
        } finally {
            if (closeSequenceConnection && sequenceConnection != null) {
                try {
                    sequenceConnection.close();
                } catch (SQLException closeFailure) {
                    if (failure == null) {
                        failure = new CommitOutcomeUnknownException(
                                "目标序列连接收尾失败，已提交数据禁止自动重试: taskId="
                                        + context.getTaskId(), closeFailure);
                    } else {
                        failure.addSuppressed(closeFailure);
                    }
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    private static CommitOutcomeUnknownException appendFailure(
            CommitOutcomeUnknownException failure, CommitOutcomeUnknownException next) {
        if (failure == null) {
            return next;
        }
        failure.addSuppressed(next);
        return failure;
    }

    static final class Session {
        private final String identityInsertTable;
        private final List<PgSequencePlan> pgSequencePlans;

        private Session(String identityInsertTable,
                        List<PgSequencePlan> pgSequencePlans) {
            this.identityInsertTable = identityInsertTable;
            this.pgSequencePlans = pgSequencePlans == null
                    ? Collections.emptyList() : pgSequencePlans;
        }

        boolean requiresSingleTargetConnection() {
            return identityInsertTable != null;
        }

        void finish(Connection connection, MigrationContext context,
                    boolean migrationSuccessful) throws CommitOutcomeUnknownException {
            CommitOutcomeUnknownException failure = null;
            if (!migrationSuccessful || context.isCancelled()) {
                try {
                    if (connection != null) {
                        connection.rollback();
                    }
                } catch (SQLException e) {
                    failure = appendFailure(failure, new CommitOutcomeUnknownException(
                            "目标连接回滚收尾失败，已提交数据禁止自动重试: taskId="
                                    + context.getTaskId(), e));
                }
            }
            if (identityInsertTable != null) {
                try {
                    executeStatement(connection, "SET IDENTITY_INSERT " + identityInsertTable + " OFF");
                } catch (SQLException e) {
                    failure = appendFailure(failure, new CommitOutcomeUnknownException(
                            "目标身份列会话收尾失败，已提交数据禁止自动重试: taskId="
                                    + context.getTaskId(), e));
                }
            }
            try {
                // Every write batch commits independently. A cancelled or failed
                // migration can therefore leave explicit sequence values behind too.
                // Use a separate connection so an aborted or partially written batch
                // can never be committed by the sequence maintenance transaction.
                synchronizePgSequencesOnCleanConnection(
                        connection, context, pgSequencePlans);
            } catch (CommitOutcomeUnknownException e) {
                failure = appendFailure(failure, e);
            }
            if (failure != null) {
                throw failure;
            }
        }
    }

    private static final class PgSequencePlan {
        private final String columnName;
        private final String sequenceRegclass;
        private final long oid;
        private final String schemaName;
        private final String sequenceName;
        private final long increment;
        private final long minimum;
        private final long maximum;
        private final long start;
        private final long cacheSize;
        private final boolean cycle;

        private PgSequencePlan(String columnName, String sequenceRegclass,
                               long oid, String schemaName, String sequenceName,
                               long increment, long minimum, long maximum,
                               long start, long cacheSize, boolean cycle) {
            this.columnName = columnName;
            this.sequenceRegclass = sequenceRegclass;
            this.oid = oid;
            this.schemaName = schemaName;
            this.sequenceName = sequenceName;
            this.increment = increment;
            this.minimum = minimum;
            this.maximum = maximum;
            this.start = start;
            this.cacheSize = cacheSize;
            this.cycle = cycle;
        }

        private String qualifiedSqlName() {
            return quotePgIdentifierExact(schemaName) + "."
                    + quotePgIdentifierExact(sequenceName);
        }
    }

    private static String quotePgIdentifierExact(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    static final class MySqlModeScope implements AutoCloseable {
        private static final MySqlModeScope NOOP =
                new MySqlModeScope(null, null, false);

        private final Connection connection;
        private final String originalMode;
        private final boolean restoreRequired;
        private boolean closed;

        private MySqlModeScope(Connection connection, String originalMode,
                               boolean restoreRequired) {
            this.connection = connection;
            this.originalMode = originalMode;
            this.restoreRequired = restoreRequired;
        }

        private static MySqlModeScope noop() {
            return NOOP;
        }

        @Override
        public void close() throws SQLException {
            if (!restoreRequired || closed) {
                return;
            }
            closed = true;
            writeMySqlSqlMode(connection, originalMode);
        }
    }
}

package com.sqlmanager.engine.migration;

import com.sqlmanager.common.util.SqlDialectUtil;
import com.sqlmanager.common.util.JdbcTemporalValues;
import lombok.extern.slf4j.Slf4j;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * JDBC 批量写入器
 *
 * 性能优化策略（参考腾讯云 DTS + DataX Writer）：
 *
 * 1. JDBC Batch Insert：
 *    - 使用 PreparedStatement.addBatch() + executeBatch()
 *    - 一次网络往返写入多条记录，大幅减少网络开销
 *    - MySQL 需要开启 rewriteBatchedStatements=true 才能真正批量
 *
 * 2. 索引协作策略：
 *    - 本类不删除或重建索引；索引由控制器按 BEFORE_DATA / AFTER_DATA / NONE 独立编排
 *    - 唯一索引失败会阻断完成，普通非唯一索引按控制器策略记录告警
 *
 * 3. 事务控制：
 *    - 每 batch 一次 commit（而非每行 commit）
 *    - 避免事务日志过度膨胀
 *    - 如果某批失败，整批回滚，不会部分写入
 *
 * 4. 写入模式：
 *    - 默认使用参数化 INSERT INTO
 *    - ignore_dup 仅生成目标方言支持且经过主键语义校验的冲突忽略语句
 *    - MySQL 写批临时启用 NO_AUTO_VALUE_ON_ZERO 并在提交前恢复，保留显式自增键 0
 */
@Slf4j
public class BatchWriter {

    private static final int POSTGRESQL_MAX_BIT_LENGTH = 83_886_080;
    private static final Pattern PG_BIT_TYPE = Pattern.compile(
            "^(BIT|VARBIT|BIT VARYING)(?:\\s*\\(\\s*([0-9]+)\\s*\\))?$",
            Pattern.CASE_INSENSITIVE);
    private static final Set<String> PG_NATIVE_TEXT_CAST_TYPES = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    "JSON", "JSONB", "UUID", "XML",
                    "INET", "CIDR", "MACADDR", "MACADDR8",
                    "TSVECTOR", "TSQUERY", "PG_LSN", "INTERVAL", "MONEY",
                    "POINT", "LINE", "LSEG", "BOX", "PATH", "POLYGON", "CIRCLE",
                    "INT4RANGE", "INT8RANGE", "NUMRANGE", "TSRANGE", "TSTZRANGE", "DATERANGE",
                    "INT4MULTIRANGE", "INT8MULTIRANGE", "NUMMULTIRANGE",
                    "TSMULTIRANGE", "TSTZMULTIRANGE", "DATEMULTIRANGE")));

    /** 批量写入语句超时（秒，默认 600）：防止目标库异常时写入无限阻塞；由 MigrationExecutor 注入配置 */
    private int queryTimeoutSeconds = 600;

    public void setQueryTimeoutSeconds(int queryTimeoutSeconds) {
        this.queryTimeoutSeconds = Math.max(queryTimeoutSeconds, 1);
    }

    /** v3.19 是否启用目标库 COPY 协议装载（仅 PG/HIGHGO + 非 LOB 表时生效），由 MigrationExecutor 注入 */
    private boolean copyLoadEnabled = false;

    public void setCopyLoadEnabled(boolean copyLoadEnabled) {
        this.copyLoadEnabled = copyLoadEnabled;
    }

    /**
     * 为语句设置查询超时（阿里手册：数据库操作必须设置超时）；
     * 部分驱动不支持 setQueryTimeout，静默忽略不阻断主流程
     */
    private void applyQueryTimeout(java.sql.Statement stmt) {
        try {
            stmt.setQueryTimeout(queryTimeoutSeconds);
        } catch (Exception ignore) {
            log.debug("当前驱动不支持 setQueryTimeout，跳过: {}", ignore.getMessage());
        }
    }

    /**
     * 批量写入一批数据
     *
     * @param conn    目标数据库连接
     * @param context 迁移上下文
     * @param rows    数据行列表（每行为 Object[]，已按 columnMappings 顺序排列）
     * @throws SQLException 目标库写入失败（批量异常时附加首批失败行索引，便于定位脏数据）
     */
    public void writeBatch(Connection conn, MigrationContext context, List<Object[]> rows) throws SQLException {
        if (rows == null || rows.isEmpty()) {
            return;
        }

        // This scope is deliberately per write connection and per batch. The
        // temporary MySQL mode is therefore applied to primary, shard, and
        // reconnected sessions alike, then restored before MigrationExecutor
        // decides whether the target transaction may be committed.
        try (IdentityColumnSupport.MySqlModeScope ignored =
                     IdentityColumnSupport.preserveMySqlExplicitZero(conn, context)) {
            writeBatchWithIdentitySemantics(conn, context, rows);
        }
    }

    private void writeBatchWithIdentitySemantics(Connection conn, MigrationContext context,
                                                 List<Object[]> rows) throws SQLException {

        PrimaryKeyBinding primaryKeyBinding = null;
        if (context.isIgnoreDup()) {
            // "ignore duplicate" is intentionally limited to already-existing target
            // primary keys. A unique business key collision must remain visible to
            // the operator instead of silently dropping a new source row.
            primaryKeyBinding = resolvePrimaryKeyBinding(context);
            if (!isPgFamily(context.getDestDbType())) {
                writeRowsIgnoringDuplicates(conn, context, rows, primaryKeyBinding);
                return;
            }
        }

        // v3.19 目标库 COPY 协议装载：开启且为 PG/HIGHGO 且非 LOB 表时提速（COPY 约 5-20× 于 addBatch）。
        // 默认关闭；仅支持无 LOB 列的表（COPY 文本格式对 byte[]/CLOB/BLOB 序列化不友好，规避数据损坏）。
        // v3.25 忽略重复主键时跳过 COPY：COPY 不支持 ON CONFLICT，忽略重复行必须走 addBatch
        if (copyLoadEnabled && isPgFamily(context.getDestDbType()) && !context.isLobTable()
                && !context.isIgnoreDup()) {
            try {
                copyWrite(conn, context, rows);
                return;
            } catch (SQLException ce) {
                // 驱动不支持 COPY（如部分高瀚/达梦内核）或写入失败：回退 addBatch 保证兼容性
                log.warn("COPY 装载不受支持或失败，回退 addBatch: {}", ce.getMessage());
            }
        }

        String insertSQL = buildInsertSQL(context, primaryKeyBinding);
        int columnCount = context.getColumnMappings().size();

        try (PreparedStatement ps = conn.prepareStatement(insertSQL)) {
            applyQueryTimeout(ps);
            for (Object[] row : rows) {
                // v3.18：DataConverter 已在读取阶段将 LOB 物料化为 byte[]/String，
                // 此处统一 setObject 写入，避免流式写（getBinaryStream）耦合源库慢速 LOB 读取导致写批阻塞
                bindRow(ps, row, context);
                ps.addBatch();
            }

            // 执行批量插入：不逐行 commit（事务由 executor 控制，每批一个事务）
            ps.executeBatch();
        } catch (java.sql.BatchUpdateException bue) {
            // 批量更新异常：updateCounts 中第一个 EXECUTE_FAILED 的位置即失败行，
            // 附加行号与 SQLState 便于定位主键冲突/类型错误等脏数据
            int failedRow = -1;
            int[] counts = bue.getUpdateCounts();
            if (counts != null) {
                for (int i = 0; i < counts.length; i++) {
                    if (counts[i] == java.sql.Statement.EXECUTE_FAILED) {
                        failedRow = i;
                        break;
                    }
                }
            }
            log.error("批量写入失败: taskId={}, 表={}, 本批{}行, 首个失败行(0-based)={}, SQLState={}",
                    context.getTaskId(), context.getDestTable(), rows.size(), failedRow, bue.getSQLState());
            throw bue;
        }
    }

    /**
     * 删除目标表的非主键索引（大表写入前优化，当前为占位实现）
     *
     * @param conn     目标数据库连接
     * @param context  迁移上下文
     * @param dbType   目标数据库类型
     * @throws SQLException 索引删除失败
     */
    public void dropNonPrimaryIndexes(Connection conn, MigrationContext context) throws SQLException {
        // 第一期简化实现：暂不自动删除索引
        // 后续版本根据 large_table_threshold 配置决定是否执行此优化
        log.info("目标表 {} 索引预删除（待实现）", context.getDestTable());
    }

    /**
     * 重建目标表索引（大表写入后恢复，当前为占位实现）
     *
     * @param conn    目标数据库连接
     * @param context 迁移上下文
     * @throws SQLException 索引重建失败
     */
    public void rebuildIndexes(Connection conn, MigrationContext context) throws SQLException {
        log.info("目标表 {} 索引重建（待实现）", context.getDestTable());
    }

    private void writeRowsIgnoringDuplicates(Connection conn, MigrationContext context, List<Object[]> rows,
                                             PrimaryKeyBinding primaryKeyBinding)
            throws SQLException {
        String insertSql = buildInsertSQL(context, primaryKeyBinding);
        int columnCount = context.getColumnMappings().size();
        int skipped = 0;
        try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
            applyQueryTimeout(ps);
            for (Object[] row : rows) {
                Savepoint savepoint = null;
                try {
                    if (!conn.getAutoCommit()) {
                        savepoint = conn.setSavepoint();
                    }
                    bindRow(ps, row, context);
                    ps.executeUpdate();
                } catch (SQLException e) {
                    if (!isUniqueConstraintViolation(e)) {
                        throw e;
                    }
                    if (savepoint != null) {
                        conn.rollback(savepoint);
                    }
                    if (!targetPrimaryKeyExists(conn, context, primaryKeyBinding, row)) {
                        // The unique collision is not an existing target primary key.
                        // Re-throw it so callers can correct the non-PK constraint/data.
                        throw e;
                    }
                    skipped++;
                } finally {
                    if (savepoint != null) {
                        try {
                            conn.releaseSavepoint(savepoint);
                        } catch (SQLException ignored) {
                            log.debug("释放重复键跳过保存点失败（忽略）: {}", ignored.getMessage());
                        }
                    }
                }
            }
        }
        if (skipped > 0) {
            log.info("已跳过 {} 条重复键记录: taskId={}, 表={}",
                    skipped, context.getTaskId(), context.getDestTable());
        }
    }

    private void bindRow(PreparedStatement ps, Object[] row, MigrationContext context) throws SQLException {
        for (int i = 0; i < context.getColumnMappings().size(); i++) {
            JdbcTemporalValues.bind(ps, i + 1, row[i], context.getDestDbType(),
                    context.getColumnMappings().get(i).getDestTypeName());
        }
    }

    private boolean isUniqueConstraintViolation(SQLException exception) {
        for (SQLException current = exception; current != null; current = current.getNextException()) {
            String state = current.getSQLState();
            int code = current.getErrorCode();
            // PostgreSQL/H2 = 23505；MySQL/SQL Server/Oracle 常见状态为 23000，
            // 再用供应商错误码收窄，避免把其它完整性约束误判成可忽略的重复键。
            if ("23505".equals(state)
                    || ("23000".equals(state) && (code == 1062 || code == 1 || code == 2601 || code == 2627))) {
                return true;
            }
        }
        return false;
    }

    private boolean targetPrimaryKeyExists(Connection conn, MigrationContext context,
                                           PrimaryKeyBinding primaryKeyBinding, Object[] row) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(primaryKeyBinding.existsSql)) {
            applyQueryTimeout(ps);
            for (int i = 0; i < primaryKeyBinding.rowIndexes.size(); i++) {
                int rowIndex = primaryKeyBinding.rowIndexes.get(i);
                JdbcTemporalValues.bind(ps, i + 1, row[rowIndex], context.getDestDbType(),
                        context.getColumnMappings().get(rowIndex).getDestTypeName());
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /**
     * Resolves every target primary-key column to the corresponding batch value.
     * Ignore-duplicate mode is unsafe without this exact relation, so it is
     * rejected instead of falling back to an unqualified unique-key policy.
     */
    private PrimaryKeyBinding resolvePrimaryKeyBinding(MigrationContext context) throws SQLException {
        List<String> primaryKeyColumns = targetPrimaryKeyColumns(context);
        if (primaryKeyColumns.isEmpty()) {
            throw new SQLException("忽略重复主键需要目标表完整主键元数据: " + context.getDestTable());
        }
        if (context.getColumnMappings() == null || context.getColumnMappings().isEmpty()) {
            throw new SQLException("忽略重复主键需要目标列映射: " + context.getDestTable());
        }

        List<Integer> rowIndexes = new ArrayList<>();
        List<String> quotedColumns = new ArrayList<>();
        for (String column : primaryKeyColumns) {
            int rowIndex = resolveMappingIndex(column, context.getColumnMappings());
            rowIndexes.add(rowIndex);
            quotedColumns.add(quoteIdentifier(column, context.getDestDbType()));
        }

        StringBuilder existsSql = new StringBuilder("SELECT 1 FROM ")
                .append(quoteTable(context.getDestSchema(), context.getDestTable(), context.getDestDbType()))
                .append(" WHERE ");
        for (int i = 0; i < quotedColumns.size(); i++) {
            if (i > 0) {
                existsSql.append(" AND ");
            }
            existsSql.append(quotedColumns.get(i)).append(" = ?");
        }
        return new PrimaryKeyBinding(quotedColumns, rowIndexes, existsSql.toString());
    }

    /**
     * PostgreSQL/HighGo quoted identifiers are case-sensitive, so an exact
     * physical name must win over compatibility matching. Case-insensitive
     * fallback is accepted only when it identifies one mapping unambiguously.
     */
    private int resolveMappingIndex(String primaryKeyColumn,
                                    List<MigrationContext.ColumnMapping> mappings) throws SQLException {
        Integer exactIndex = null;
        List<Integer> caseInsensitiveIndexes = new ArrayList<>();
        for (int i = 0; i < mappings.size(); i++) {
            MigrationContext.ColumnMapping mapping = mappings.get(i);
            String mappedColumn = mapping == null ? null : mapping.getDestColumnName();
            if (mappedColumn == null || primaryKeyColumn == null) {
                continue;
            }
            if (primaryKeyColumn.equals(mappedColumn)) {
                if (exactIndex != null) {
                    throw ambiguousPrimaryKeyMapping(primaryKeyColumn);
                }
                exactIndex = i;
            }
            if (primaryKeyColumn.equalsIgnoreCase(mappedColumn)) {
                caseInsensitiveIndexes.add(i);
            }
        }
        if (exactIndex != null) {
            return exactIndex;
        }
        if (caseInsensitiveIndexes.size() == 1) {
            return caseInsensitiveIndexes.get(0);
        }
        if (caseInsensitiveIndexes.size() > 1) {
            throw ambiguousPrimaryKeyMapping(primaryKeyColumn);
        }
        throw new SQLException("忽略重复主键要求迁移完整主键列: " + primaryKeyColumn);
    }

    private SQLException ambiguousPrimaryKeyMapping(String primaryKeyColumn) {
        return new SQLException("忽略重复主键的列映射存在大小写歧义: " + primaryKeyColumn);
    }

    private List<String> targetPrimaryKeyColumns(MigrationContext context) {
        if (context.getTargetTableMeta() != null
                && context.getTargetTableMeta().getPrimaryKey() != null
                && context.getTargetTableMeta().getPrimaryKey().getColumnNames() != null
                && !context.getTargetTableMeta().getPrimaryKey().getColumnNames().isEmpty()) {
            return context.getTargetTableMeta().getPrimaryKey().getColumnNames();
        }
        if (context.getPrimaryKeyColumns() != null && !context.getPrimaryKeyColumns().isEmpty()) {
            return context.getPrimaryKeyColumns();
        }
        if (context.getSourceTableMeta() != null
                && context.getSourceTableMeta().getPrimaryKey() != null
                && context.getSourceTableMeta().getPrimaryKey().getColumnNames() != null) {
            return context.getSourceTableMeta().getPrimaryKey().getColumnNames();
        }
        return java.util.Collections.emptyList();
    }

    /**
     * 构建 INSERT SQL（列名按 columnMappings 顺序，占位符数量与映射列数一致）
     *
     * @param context 迁移上下文（目标表名、schema、列映射、目标方言）
     * @return INSERT INTO ... VALUES (?, ...) 语句
     */
    /** v3.19：是否为 PG/HIGHGO 目标（支持 COPY 协议） */
    private boolean isPgFamily(String dbType) {
        return "POSTGRESQL".equalsIgnoreCase(dbType) || "HIGHGO".equalsIgnoreCase(dbType);
    }

    /**
     * v3.19 目标库 COPY 协议装载（PG/HIGHGO，非 LOB 表，文本格式）。
     * 使用 pgjdbc CopyManager.copyIn("COPY table (cols) FROM STDIN")，将整批行序列化为 COPY 文本后流式写入；
     * 列以 TAB 分隔、行以 \n 结束、null 为 \\N，并对 \t \n \\ 做转义；写入即一个事务，commit 由上层控制。
     */
    private void copyWrite(Connection conn, MigrationContext context, List<Object[]> rows) throws SQLException {
        String table = quoteTable(context.getDestSchema(), context.getDestTable(), context.getDestDbType());
        StringBuilder colList = new StringBuilder();
        for (MigrationContext.ColumnMapping m : context.getColumnMappings()) {
            if (colList.length() > 0) colList.append(", ");
            colList.append(quoteIdentifier(m.getDestColumnName(), context.getDestDbType()));
        }
        String copySql = "COPY " + table + " (" + colList + ") FROM STDIN";

        StringBuilder sb = new StringBuilder();
        for (Object[] row : rows) {
            for (int i = 0; i < row.length; i++) {
                if (i > 0) sb.append('\t');
                sb.append(copyField(row[i]));
            }
            sb.append('\n');
        }

        // 反射调用 COPY（postgresql 为 runtime 依赖，编译期不可直接引用；运行时通过 unwrap 取 PGConnection）
        try (java.io.StringReader r = new java.io.StringReader(sb.toString())) {
            java.lang.reflect.Method copyIn = findCopyInMethod(conn);
            if (copyIn == null) {
                throw new java.sql.SQLException("目标驱动不支持 COPY（未找到 PGConnection/CopyManager）");
            }
            copyIn.invoke(copyManager(conn), copySql, r);
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof java.sql.SQLException) throw (java.sql.SQLException) cause;
            throw new java.sql.SQLException("COPY 装载失败: " + cause.getMessage(), cause);
        } catch (Exception e) {
            throw new java.sql.SQLException("COPY 装载反射异常: " + e.getMessage(), e);
        }
    }

    /**
     * 反射获取 CopyManager 实例：兼容 pgjdbc(org.postgresql.PGConnection) 与 HighGo/瀚高(com.highgo.jdbc.PGConnection)
     * 两者驱动都将 PG 连接重打包到不同包名，需逐个尝试 unwrap(PGConnection).getCopyAPI()。
     */
    private static final String[] PG_CONN_CLASSES = {
            "org.postgresql.PGConnection",
            "com.highgo.jdbc.PGConnection"
    };

    private Object copyManager(Connection conn) throws Exception {
        Exception last = null;
        for (String clsName : PG_CONN_CLASSES) {
            try {
                Class<?> pgConnClass = Class.forName(clsName);
                Object pg = conn.unwrap(pgConnClass);
                return pgConnClass.getMethod("getCopyAPI").invoke(pg);
            } catch (Exception e) {
                last = e;
            }
        }
        throw new java.sql.SQLException("目标驱动不支持 COPY（未找到 PGConnection/CopyManager）: "
                + (last == null ? "" : last.getMessage()));
    }

    /** 反射获取 CopyManager.copyIn(String, Reader) 方法 */
    private java.lang.reflect.Method findCopyInMethod(Connection conn) throws Exception {
        Object cm = copyManager(conn);
        return cm.getClass().getMethod("copyIn", String.class, java.io.Reader.class);
    }

    /** v3.19 序列化单个字段为 COPY 文本：null=oarchar(\\N)，byte[]=\\x 十六进制，其余转义后 toString */
    private String copyField(Object v) {
        if (v == null) {
            return "\\N";
        }
        if (v instanceof byte[]) {
            StringBuilder hex = new StringBuilder("\\\\x");
            for (byte b : (byte[]) v) hex.append(String.format("%02x", b));
            return hex.toString();
        }
        return escapeCopy(v.toString());
    }

    /** v3.19 转义 COPY 文本：\\ -> \\\\，\t -> \\t，\n -> \\n，\r -> \\r */
    private String escapeCopy(String s) {
        return s.replace("\\\\", "\\\\\\\\")
                .replace("\t", "\\\\t")
                .replace("\n", "\\\\n")
                .replace("\r", "\\\\r");
    }

    private String buildInsertSQL(MigrationContext context, PrimaryKeyBinding primaryKeyBinding) {
        StringBuilder sql = new StringBuilder("INSERT INTO ");

        // 目标表名
        sql.append(quoteTable(context.getDestSchema(), context.getDestTable(), context.getDestDbType()));
        sql.append(" (");

        // 列名列表
        List<String> columns = new java.util.ArrayList<>();
        for (MigrationContext.ColumnMapping mapping : context.getColumnMappings()) {
            columns.add(quoteIdentifier(mapping.getDestColumnName(), context.getDestDbType()));
        }
        sql.append(String.join(", ", columns));

        // VALUES 占位符
        sql.append(") VALUES (");
        for (int i = 0; i < context.getColumnMappings().size(); i++) {
            if (i > 0) sql.append(", ");
            sql.append(parameterExpression(context, context.getColumnMappings().get(i)));
        }
        sql.append(")");

        // PostgreSQL/HighGo require an explicit target. Without it, ON CONFLICT
        // would hide collisions from unrelated UNIQUE constraints as well.
        if (context.isIgnoreDup() && isPgFamily(context.getDestDbType())) {
            if (primaryKeyBinding == null || primaryKeyBinding.quotedColumns.isEmpty()) {
                throw new IllegalStateException("忽略重复主键缺少目标主键绑定");
            }
            sql.append(" ON CONFLICT (")
                    .append(String.join(", ", primaryKeyBinding.quotedColumns))
                    .append(") DO NOTHING");
        }

        log.debug("生成写入SQL: {}", sql);
        return sql.toString();
    }

    /**
     * pgJDBC and HighGo commonly bind Java strings as VARCHAR. PostgreSQL-native
     * targets such as JSONB or UUID do not accept that assignment implicitly, so
     * provide target type context in SQL without depending on a driver-specific
     * PGobject class. Only canonical built-in names are returned by the whitelist.
     */
    private String parameterExpression(MigrationContext context,
                                       MigrationContext.ColumnMapping mapping) {
        if (!isPgFamily(context.getDestDbType()) || mapping == null) {
            return "?";
        }
        String castType = pgNativeCastType(mapping.getDestTypeName());
        return castType == null ? "?" : "CAST(? AS " + castType + ")";
    }

    private String pgNativeCastType(String declaredType) {
        if (declaredType == null) {
            return null;
        }
        String normalized = declaredType.trim().replaceAll("\\s+", " ")
                .toUpperCase(Locale.ROOT);
        boolean array = normalized.endsWith("[]");
        String baseType = array
                ? normalized.substring(0, normalized.length() - 2).trim()
                : normalized;

        String canonical = null;
        if (PG_NATIVE_TEXT_CAST_TYPES.contains(baseType)) {
            canonical = baseType;
        } else {
            Matcher bitType = PG_BIT_TYPE.matcher(baseType);
            if (bitType.matches()) {
                String base = "BIT VARYING".equalsIgnoreCase(bitType.group(1))
                        ? "VARBIT" : bitType.group(1).toUpperCase(Locale.ROOT);
                String length = bitType.group(2);
                if (length == null) {
                    canonical = base;
                } else {
                    try {
                        int parsedLength = Integer.parseInt(length);
                        if (parsedLength >= 1 && parsedLength <= POSTGRESQL_MAX_BIT_LENGTH) {
                            canonical = base + "(" + parsedLength + ")";
                        }
                    } catch (NumberFormatException ignored) {
                        return null;
                    }
                }
            }
        }
        return canonical == null ? null : canonical + (array ? "[]" : "");
    }

    private String quoteTable(String schema, String table, String dbType) {
        return SqlDialectUtil.quoteTableName(schema, table, dbType);
    }

    private String quoteIdentifier(String name, String dbType) {
        return SqlDialectUtil.quoteIdentifier(name, dbType);
    }

    private static final class PrimaryKeyBinding {
        private final List<String> quotedColumns;
        private final List<Integer> rowIndexes;
        private final String existsSql;

        private PrimaryKeyBinding(List<String> quotedColumns, List<Integer> rowIndexes, String existsSql) {
            this.quotedColumns = quotedColumns;
            this.rowIndexes = rowIndexes;
            this.existsSql = existsSql;
        }
    }
}

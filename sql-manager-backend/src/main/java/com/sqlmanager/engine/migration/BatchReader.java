package com.sqlmanager.engine.migration;

import com.sqlmanager.common.util.SqlDialectUtil;
import com.sqlmanager.common.util.JdbcTemporalValues;
import com.sqlmanager.engine.metadata.JdbcMetadataIdentifiers;
import com.sqlmanager.engine.validation.ValidationQueryScope;
import com.sqlmanager.engine.validation.ValidationScopeException;
import lombok.extern.slf4j.Slf4j;

import java.sql.*;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;

/**
 * JDBC 分批读取器
 *
 * 核心设计（参考 DataX RdbmsReader + 腾讯云 DTS 全量抽取策略）：
 *
 * 基于主键游标的分批查询：
 * - 首次查询：SELECT cols FROM srcTable [WHERE condition] ORDER BY pk LIMIT batchSize
 * - 后续查询：SELECT cols FROM srcTable WHERE pk > lastPk [AND condition] ORDER BY pk LIMIT batchSize
 *
 * 性能优化策略：
 * 1. 使用 PreparedStatement 复用执行计划
 * 2. 通过 setFetchSize(batchSize) 减少网络往返次数
 * 3. 主键游标利用索引定位，避免 OFFSET 的全表扫描开销
 * 4. 仅 SELECT 需要的列（而非 SELECT *），减少网络传输量
 *
 * Oracle/达梦方言注意：ROWNUM 在 ORDER BY 之前生效，若直接在同一层
 * WHERE 中混用 ROWNUM 与 ORDER BY，会先截取任意子集再排序，导致主键游标
 * 跳行（丢数据），必须用子查询先排序再截行。
 *
 * 稳定游标边界：
 * - Oracle/达梦使用 ROWID 物理游标，允许无主键表迁移；
 * - 其他源库必须存在稳定的单列或复合主键。无序 OFFSET 分页无法证明不重不漏，
 *   因此数据迁移失败关闭，结构迁移仍可由上层单独执行。
 */
@Slf4j
public class BatchReader {

    /**
     * 时间游标 v2：用 epochSecond + nanos 保存 JDBC Timestamp 的完整精度。
     *
     * <p>旧格式 {@code TS|epochMillis|rowid} 已经丢失源值的微秒/纳秒部分，不能证明
     * 恢复谓词不会重读同一毫秒内的记录，因此只识别为历史格式并失败关闭；新生成和
     * 可恢复的断点一律使用本格式。</p>
     */
    private static final String TIME_CURSOR_V2_PREFIX = "TS2|";
    private static final String LEGACY_TIME_CURSOR_PREFIX = "TS|";

    /**
     * 游标分批读取语句超时（秒，默认 3600）：由 MigrationExecutor 注入配置。
     *
     * ORA-01013 根因说明（v3.14 排查结论）：本值经 Statement.setQueryTimeout 落到 Oracle
     * JDBC 驱动；对「无索引主键游标」或 Oracle/达梦 ROWID 物理游标的超大表，
     * 单批 SELECT 可能耗时数十分钟。若该值过小（原 600s），
     * 未完成查询会被驱动主动 perform cancel() 打断 server-side SQL，Oracle 即报
     * 「ORA-01013: 用户请求取消当前的操作」（日志异常栈顶部即 OraclePreparedStatement
     * .executeQuery -> readBatch(L85)）。该值应作为「兜底防挂死」保护而非「正常完成阈值」，
     * 需覆盖单批最坏查询耗时，故调大至 3600s，从根本上避免驱动误 cancel 而非事后重试。
     */
    private int queryTimeoutSeconds = 3600;

    /** 行数统计语句超时（秒，默认 300）：COUNT(*) 在大表上可能耗时数分钟，给足宽限但封顶 */
    private int countTimeoutSeconds = 300;

    /** v3.31：源库读批并行提示（0=关；>0 时读批 SQL 加 PARALLEL(N) 提示，全表扫描大表提速） */
    private int parallelHint = 0;

    public void setParallelHint(int parallelHint) {
        this.parallelHint = Math.max(parallelHint, 0);
    }

    /** v3.31：生成并行提示片段（插到内层 SELECT 关键字后） */
    private String hint() {
        return parallelHint > 0 ? "/*+ PARALLEL(" + parallelHint + ") */ " : "";
    }

    public void setQueryTimeoutSeconds(int queryTimeoutSeconds) {
        this.queryTimeoutSeconds = Math.max(queryTimeoutSeconds, 1);
    }

    public void setCountTimeoutSeconds(int countTimeoutSeconds) {
        this.countTimeoutSeconds = Math.max(countTimeoutSeconds, 1);
    }

    /**
     * 为语句设置查询超时（阿里手册：数据库查询必须设置超时）；
     * 部分驱动不支持 setQueryTimeout，静默忽略不阻断主流程
     */
    private void applyQueryTimeout(Statement stmt, int seconds) {
        try {
            stmt.setQueryTimeout(seconds);
        } catch (Exception ignore) {
            log.debug("当前驱动不支持 setQueryTimeout，跳过: {}", ignore.getMessage());
        }
    }

    /**
     * 读取一批数据
     *
     * @param conn           源数据库连接
     * @param context        迁移上下文
     * @param lastPkValue    上一批最后一条记录的主键或 ROWID 位点（null 表示从头开始）
     * @return 读取到的数据行列表（每行为 Object[]，按 columnMappings 顺序排列）
     * @throws SQLException 源库查询失败或游标超时
     */
    public BatchResult readBatch(Connection conn, MigrationContext context, Object lastPkValue) throws SQLException {
        requireStableDataCursor(context, lastPkValue);
        boolean hasPk = context.getPrimaryKeyColumns() != null && !context.getPrimaryKeyColumns().isEmpty();
        // v3.31：时间列游标（大表提速核心）——任务配置了实际时间边界且时间列有索引时，
        // 以时间列作游标（ORDER BY timeCol, ROWID），走索引范围扫描只读窗口内行，避免 ROWID 游标
        // 在数亿行大表上的全表物理扫描（此前每批 500~900s）。断点格式 "TS|<ts>|<rowid>"。
        // 兼容：旧断点（非 TS| 前缀）视为 ROWID 游标断点，继续走 ROWID 路径不丢数据。
        boolean timeCursor = isTimeCursorEligible(context, lastPkValue);
        if (!timeCursor && isOracleFamilySource(context) && hasTimeCursorPrefix(lastPkValue)) {
            // 时间排序断点不能安全降级成 ROWID 排序继续，否则可能跳过尚未读取的行。
            // 正常执行器会在进入读批前安全重置；直接调用读取器时则失败关闭。
            throw new SQLException("当前任务不能从时间游标断点安全切换为 ROWID，"
                    + "请清除任务断点后从当前数据范围起点重试");
        }
        // v3.18：源库 Oracle/达梦表（含主键/无主键）统一采用 ROWID 物理游标（O(1) 免排序）。
        boolean rowidCursor = !timeCursor && isOracleFamilySource(context);
        String sql = buildReadSQL(context, lastPkValue, timeCursor);
        List<Object[]> rows = new ArrayList<>();
        Object newLastPk = null;

        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            // v3.31：时间游标绑 (lastTs, lastTs, lastRowid)；ROWID 游标绑 rowid；主键游标绑主键
            if (timeCursor && lastPkValue != null) {
                Object[] tc = parseTimeCursor(lastPkValue);
                // v3.31.3：isTimeCursorEligible 已保证格式合法，此处仅作防御——损坏断点
                // 应被 execute() 断点兼容逻辑清除重迁，而非在此抛出无上下文的 NPE
                if (tc == null) {
                    throw new java.sql.SQLException("时间游标断点格式异常（无法解析）: " + lastPkValue
                            + "，请重置任务断点后重试");
                }
                ps.setTimestamp(1, (Timestamp) tc[0]);
                ps.setTimestamp(2, (Timestamp) tc[0]);
                ps.setString(3, (String) tc[1]);
            } else if (rowidCursor && lastPkValue != null) {
                ps.setString(1, lastPkValue.toString());
            } else if (hasPk && lastPkValue != null) {
                bindCursorParams(ps, lastPkValue, context);
            }
            applyQueryTimeout(ps, queryTimeoutSeconds);
            ps.setFetchSize(context.effectiveReadBatchSize());

            try (ResultSet rs = ps.executeQuery()) {
                int columnCount = context.getColumnMappings().size();
                // v3.18 ROWID 游标：结果集较 columnMappings 多一列 row_id__（位于 columnCount+1）
                // v3.31 时间游标：多两列 time_val__（columnCount+1）与 row_id__（columnCount+2）
                int ridCol = timeCursor ? columnCount + 2 : columnCount + 1;
                int timeCol = columnCount + 1;

                while (rs.next()) {
                    Object[] row = new Object[columnCount];
                    for (int i = 0; i < columnCount; i++) {
                        row[i] = readColumnValue(rs, i + 1,
                                context.getColumnMappings().get(i), context.getSrcDbType());
                    }
                    rows.add(row);

                    if (timeCursor) {
                        // 时间游标位点 = (末行时间值, 末行 rowid)。TS2 保留 Timestamp 的纳秒精度，
                        // rowid 作为同一时间戳多行的 tie-breaker，二者缺一不可。
                        java.sql.Timestamp lastTs = rs.getTimestamp(timeCol);
                        String lastRid = rs.getString(ridCol);
                        if (lastTs == null || lastRid == null || lastRid.isEmpty()) {
                            throw new SQLException("时间游标结果缺少时间值或 ROWID，无法安全保存断点");
                        }
                        newLastPk = formatTimeCursor(lastTs, lastRid);
                    } else if (rowidCursor) {
                        newLastPk = rs.getString(ridCol);
                    } else if (hasPk) {
                        List<String> pkCols = context.getPrimaryKeyColumns();
                        if (pkCols.size() == 1) {
                            newLastPk = primaryKeyValueFromRow(row, context, 0);
                        } else {
                            Object[] pkVals = new Object[pkCols.size()];
                            for (int p = 0; p < pkCols.size(); p++) {
                                pkVals[p] = primaryKeyValueFromRow(row, context, p);
                            }
                            newLastPk = pkVals;
                        }
                    }
                }
            }
        }

        return new BatchResult(rows, newLastPk, rows.size() >= context.effectiveReadBatchSize());
    }

    /**
     * v3.31：时间列游标是否可用——任务配置了实际时间边界 + 源为 Oracle/达梦 +
     * 断点为时间游标格式（或首批无断点）。时间列是否有索引由上下文已探测结果决定（避免每批探测）。
     * 完整校验断点格式（TS2|&lt;epochSecond&gt;|&lt;nanos&gt;|&lt;rowid&gt;）；旧
     * TS|&lt;epochMillis&gt;|&lt;rowid&gt; 已丢失亚毫秒精度，不能安全续传。仅校验前缀会放过损坏断点，
     * 导致后续 parseTimeCursor 返回 null 强转 NPE；损坏断点交由 execute() 断点兼容逻辑清除。
     * 另：并行提示(PARALLEL)会破坏索引扫描的 (timeCol, ROWID) 顺序保证（时间游标依赖该顺序），
     * 启用并行时强制回退 ROWID 游标，避免并行执行结果乱序导致游标跳行丢数据。
     */
    private boolean isTimeCursorEligible(MigrationContext context, Object lastPkValue) {
        if (!isOracleFamilySource(context)) return false;
        if (parallelHint > 0) return false;
        if (context.getTimeField() == null || context.getTimeField().isEmpty()) return false;
        // 仅配置 timeField 不改变数据范围，必须走 ROWID 整表游标以包含时间列为 NULL 的行。
        if (!hasTimeBoundary(context)) return false;
        if (!context.isTimeCursorIndexed() || context.getTimeCursorIndexName() == null) return false;
        if (lastPkValue == null) return true;
        // 断点格式兼容：TS| 前缀→时间游标；其他（rowid/主键）→ 继续原游标路径
        return isValidTimeCursorFormat(lastPkValue.toString());
    }

    /**
     * 校验时间游标断点是否为完整、可安全恢复的 TS2 格式。
     * 静态方法，供 MigrationExecutor 断点兼容逻辑复用（识别损坏断点并清除重迁）。
     */
    static boolean isValidTimeCursorFormat(String s) {
        return parseTimeCursor(s) != null;
    }

    /**
     * 解析时间游标断点。仅 TS2 能完整恢复秒和纳秒；旧 TS 格式返回 null，
     * 由执行器转入人工核对，不能用已截断的毫秒值构造恢复谓词。
     */
    static Object[] parseTimeCursor(Object v) {
        if (v == null) return null;
        String s = v.toString();
        try {
            if (s.startsWith(TIME_CURSOR_V2_PREFIX)) {
                // limit=4 允许极少数非标准 ROWID 中出现分隔符，同时固定前三个结构字段。
                String[] parts = s.split("\\|", 4);
                if (parts.length != 4 || parts[3].isEmpty()) return null;
                long epochSecond = Long.parseLong(parts[1]);
                int nanos = Integer.parseInt(parts[2]);
                if (nanos < 0 || nanos > 999_999_999) return null;
                return new Object[]{java.sql.Timestamp.from(java.time.Instant.ofEpochSecond(epochSecond, nanos)), parts[3]};
            }
        } catch (NumberFormatException | java.time.DateTimeException e) {
            return null;
        }
        return null;
    }

    /** 按 TS2 输出时间游标，作为新断点的唯一写入格式。 */
    static String formatTimeCursor(java.sql.Timestamp timestamp, String rowid) {
        if (timestamp == null || rowid == null || rowid.isEmpty()) {
            throw new IllegalArgumentException("时间游标必须包含 Timestamp 和 ROWID");
        }
        java.time.Instant instant = timestamp.toInstant();
        return TIME_CURSOR_V2_PREFIX + instant.getEpochSecond() + "|" + timestamp.getNanos() + "|" + rowid;
    }

    /**
     * 查询源表总行数（用于任务执行前/完整性校验时获取进度分母）
     *
     * @param conn    源数据库连接
     * @param context 迁移上下文（含表名、WHERE 过滤条件）
     * @return 源表行数（COUNT 查询失败时向上抛出，不返回伪值）
     * @throws SQLException 源库统计查询失败或超时
     */
    public long countTotalRows(Connection conn, MigrationContext context) throws SQLException {
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM ");
        sql.append(quoteSourceTable(context.getSrcSchema(), context.getSrcTable(), context.getSrcDbType()));

        String predicate = sourcePredicate(context);
        if (!predicate.isEmpty()) {
            sql.append(" WHERE ").append(predicate);
        }
        try (Statement stmt = conn.createStatement()) {
            applyQueryTimeout(stmt, countTimeoutSeconds);
            try (ResultSet rs = stmt.executeQuery(sql.toString())) {
                if (rs.next()) {
                    return rs.getLong(1);
                }
            }
        }
        return 0;
    }

    /**
     * 构建分批读取 SQL（主键游标模式）
     *
     * 算法要点（参考 DataX RdbmsReader 分块策略）：
     * 1. 首次（lastPkValue=null）不带游标条件，后续批次附加 WHERE 游标条件；
     * 2. 单主键：pk > ?；复合主键：元组比较或 OR 级联展开（见下方分支注释）；
     * 3. ORDER BY 全部主键列，保证分页稳定、游标语义一致；
     * 4. Oracle/达梦必须子查询先 ORDER BY 再 ROWNUM 截行（ROWNUM 先于 ORDER BY 生效）。
     *
     * @param context     迁移上下文
     * @param lastPkValue 上一批位点（null 表示首批）
     * @return 可直接执行的分批查询 SQL
     */
    private String buildReadSQL(MigrationContext context, Object lastPkValue) throws SQLException {
        return buildReadSQL(context, lastPkValue, false);
    }

    /**
     * v3.31：构建分批读取 SQL（主键游标/ROWID 游标/时间列游标）
     * @param timeCursor true=时间列游标（走时间索引范围扫描，仅迁移时间窗口内行）
     */
    private String buildReadSQL(MigrationContext context, Object lastPkValue, boolean timeCursor) throws SQLException {
        if (timeCursor) {
            return buildTimeCursorReadSQL(context, lastPkValue);
        }
        boolean hasPk = context.getPrimaryKeyColumns() != null && !context.getPrimaryKeyColumns().isEmpty();
        String srcDbType = context.getSrcDbType() != null ? context.getSrcDbType().toUpperCase() : "";
        boolean isOracleFamily = "ORACLE".equals(srcDbType) || "DAMENG".equals(srcDbType);

        // v3.18 修复 Oracle 低基数复合主键游标 ORDER BY 反复全表排序慢/卡：
        // 源库 Oracle/达梦统一改用 ROWID 物理游标（每批 O(1) 免排序、ROWID 唯一每行只读一次），
        // 无论有无主键均适用。旧版无主键 OFFSET 数字断点由入口失败关闭，禁止混用排序语义。
        if (isOracleFamily) {
            return buildRowidReadSQL(context, lastPkValue);
        }

        // 防御性保护：正常入口已调用 requireStableDataCursor；反射或未来调用也不能绕过该契约。
        if (!hasPk) {
            throw new IllegalStateException("源库无主键表没有已验证的稳定游标，禁止生成数据读取 SQL");
        }

        // 选择需要的列（按 columnMappings 顺序）
        List<String> columns = new ArrayList<>();
        for (MigrationContext.ColumnMapping mapping : context.getColumnMappings()) {
            columns.add(quoteIdentifier(mapping.getSrcColumnName(), context.getSrcDbType()));
        }
        String columnList = String.join(", ", columns);
        List<String> pkCols = context.getPrimaryKeyColumns();

        // WHERE 条件
        List<String> conditions = new ArrayList<>();

        // 主键游标条件：复合主键不能仅用第一列比较（会跳过同值行丢数据）。
        // Oracle/达梦不支持行构造器元组比较 (a,b) > (?,?)（ORA-01796），
        // 需展开为 OR 级联式：(pk1>?) OR (pk1=? AND pk2>?) OR ...
        // 参数绑定顺序与 pkCols 列序一致（每列参数按序重复出现）；
        // MySQL/PostgreSQL 等支持元组比较的库仍用简洁形式
        if (lastPkValue != null) {
            if (pkCols.size() == 1) {
                conditions.add(quoteIdentifier(pkCols.get(0), context.getSrcDbType()) + " > ?");
            } else if (requiresExpandedCompositeCursor(srcDbType)) {
                List<String> terms = new ArrayList<>();
                for (int i = 0; i < pkCols.size(); i++) {
                    List<String> parts = new ArrayList<>();
                    for (int j = 0; j < i; j++) {
                        parts.add(quoteIdentifier(pkCols.get(j), context.getSrcDbType()) + " = ?");
                    }
                    parts.add(quoteIdentifier(pkCols.get(i), context.getSrcDbType()) + " > ?");
                    terms.add("(" + String.join(" AND ", parts) + ")");
                }
                conditions.add("(" + String.join(" OR ", terms) + ")");
            } else {
                List<String> colParts = new ArrayList<>();
                List<String> paramParts = new ArrayList<>();
                for (String pk : pkCols) {
                    colParts.add(quoteIdentifier(pk, context.getSrcDbType()));
                    paramParts.add("?");
                }
                conditions.add("(" + String.join(", ", colParts) + ") > ("
                        + String.join(", ", paramParts) + ")");
            }
        }

        String predicate = sourcePredicate(context);
        if (!predicate.isEmpty()) {
            conditions.add(predicate);
        }

        StringBuilder inner = new StringBuilder("SELECT ");
        inner.append(hint()); // v3.31：并行提示
        inner.append(columnList);
        inner.append(" FROM ").append(quoteSourceTable(context.getSrcSchema(), context.getSrcTable(), context.getSrcDbType()));
        if (!conditions.isEmpty()) {
            inner.append(" WHERE ").append(String.join(" AND ", conditions));
        }
        // ORDER BY 全部主键列（保证分页的稳定性与游标语义一致）
        inner.append(" ORDER BY ");
        List<String> orderParts = new ArrayList<>();
        for (String pk : pkCols) {
            orderParts.add(quoteIdentifier(pk, context.getSrcDbType()));
        }
        inner.append(String.join(", ", orderParts));

        if (isOracleFamily && context.effectiveReadBatchSize() > 0) {
            // Oracle/达梦：ROWNUM 在 ORDER BY 之前生效，必须先用子查询排序，
            // 再在外层用 ROWNUM 截行，否则截取的是任意子集，主键游标会跳行丢数据
            return "SELECT " + columnList + " FROM (" + inner + ") WHERE ROWNUM <= " + context.effectiveReadBatchSize();
        }

        // MySQL / PostgreSQL 等：标准 LIMIT 子句
        return inner + SqlDialectUtil.buildLimitClause(context.getSrcDbType(), context.effectiveReadBatchSize());
    }

    /**
     * 无主键表的 ROWID 游标读取（仅源库 Oracle/达梦，v3.18）：以 ROWID 作物理游标，每批 O(1)。
     * 替代 OFFSET 深分页 O(n²)——OFFSET 每批从表头重扫到 offset；对无主键且含 BLOB/CLOB 的宽表
     * 会出现「数据量不大却耗时持续增长」的伪卡死。ROWID 为 Oracle 伪列（物理行标识），无主键表仍可稳定分页：
     * WHERE rowid > ? ORDER BY rowid，默认内层先排序再 ROWNUM 截行（与主键游标截行逻辑一致）。
     * 注意：ROWID 排序按物理分布，非业务序，但作为迁移游标仅需稳定、不重不漏。
     *
     * @param context     迁移上下文
     * @param lastRowid   上一批末行 ROWID（null 表示首批）
     * @return 分批查询 SQL（结果集最后一列为 row_id__，为 rowid 游标位点）
     */
    private String buildRowidReadSQL(MigrationContext context, Object lastRowid) throws SQLException {
        List<String> columns = new ArrayList<>();
        for (MigrationContext.ColumnMapping mapping : context.getColumnMappings()) {
            columns.add(quoteIdentifier(mapping.getSrcColumnName(), context.getSrcDbType()));
        }
        String columnList = String.join(", ", columns);
        int limit = Math.max(context.effectiveReadBatchSize(), 1);

        StringBuilder inner = new StringBuilder("SELECT ");
        inner.append(hint()); // v3.31：并行提示
        inner.append(columnList).append(", ROWID row_id__ FROM ");
        inner.append(quoteSourceTable(context.getSrcSchema(), context.getSrcTable(), context.getSrcDbType()));
        String predicate = sourcePredicate(context);
        if (lastRowid != null) {
            inner.append(" WHERE ROWID > ?");
        }
        if (!predicate.isEmpty()) {
            inner.append((lastRowid != null ? " AND " : " WHERE ")).append(predicate);
        }
        inner.append(" ORDER BY ROWID");

        return "SELECT " + columnList + ", ROWID row_id__ FROM (" + inner + ") WHERE ROWNUM <= " + limit;
    }

    /**
     * v3.31：时间列游标读取（大表提速核心，仅 Oracle/达梦）。任务配置了实际时间边界且
     * 时间列有索引时，以 (timeCol, ROWID) 作复合游标：ORDER BY timeCol, ROWID 走索引范围扫描，
     * 只读时间窗口内的行——避免 ROWID 游标在数亿行大表上"ROWID>? + 时间条件"被迫全表物理扫描。
     * 断点位点 = "TS|<epochMillis>|<rowid>"（见 readBatch），恢复时绑定 (lastTs, lastTs, lastRowid)。
     * 结果集额外返回两列：time_val__（末行时间值）与 row_id__（末行 ROWID，作同时间戳 tie-breaker）。
     *
     * @param context    迁移上下文（须含非空 timeField）
     * @param lastCursor 上一批位点（null=首批；"TS|ts|rowid" 格式）
     */
    private String buildTimeCursorReadSQL(MigrationContext context, Object lastCursor) throws SQLException {
        String timeCol = quoteIdentifier(context.getTimeField(), context.getSrcDbType());
        List<String> columns = new ArrayList<>();
        for (MigrationContext.ColumnMapping mapping : context.getColumnMappings()) {
            columns.add(quoteIdentifier(mapping.getSrcColumnName(), context.getSrcDbType()));
        }
        String columnList = String.join(", ", columns);
        int limit = Math.max(context.effectiveReadBatchSize(), 1);

        String predicate = sourcePredicate(context);

        // v3.31：索引提示——优先使用已探测到的时间列索引缩小扫描范围。
        // 索引本身不构成结果顺序契约（LOCAL 分区索引尤其不具备全局顺序），
        // 下方仍必须显式 ORDER BY 后再由外层 ROWNUM 截取。
        String idxName = context.getTimeCursorIndexName();
        String indexHint = (idxName != null && !idxName.isEmpty())
                ? "/*+ INDEX(t " + idxName + ") */ " : "";

        StringBuilder inner = new StringBuilder("SELECT ");
        inner.append(hint()).append(indexHint);
        inner.append(columnList).append(", ").append(timeCol).append(" time_val__, ROWID row_id__ FROM ");
        inner.append(quoteSourceTable(context.getSrcSchema(), context.getSrcTable(), context.getSrcDbType())).append(" t");

        List<String> conds = new ArrayList<>();
        if (!predicate.isEmpty()) conds.add(predicate);
        // 时间游标只在至少存在一个时间边界时启用；比较谓词已排除 NULL。保留显式条件，
        // 使断点依赖的非空约束在生成 SQL 中清晰可见。
        conds.add(timeCol + " IS NOT NULL");
        if (lastCursor != null) {
            // v3.31.1：游标条件改为 access 谓词（timeCol >= ? 作为索引范围扫描起点）：
            // 原 OR 写法 (timeCol > ? OR (timeCol = ? AND ROWID > ?)) 是 filter 谓词，
            // 深分页时优化器从时间窗口起点重新扫描全部已读行再过滤（数千万行每批重扫，
            // 越到后面越慢，实测窗口尾部单批 ORA-01013 超时）。
            // 改为：timeCol >= ?（access，索引直接跳到游标时间戳）+ NOT(timeCol = ? AND ROWID <= ?)
            // （filter，仅排除同时间戳已读行）。显式全序不能省略，否则分区拼接、并行扫描或
            // 执行计划变化可能先返回较晚时间，并让下一批永久跳过尚未返回的较早记录。
            conds.add(timeCol + " >= ? AND NOT (" + timeCol + " = ? AND ROWID <= ?)");
        }
        if (!conds.isEmpty()) inner.append(" WHERE ").append(String.join(" AND ", conds));
        inner.append(" ORDER BY ").append(timeCol).append(", ROWID");

        return "SELECT " + columnList + ", time_val__, row_id__ FROM (" + inner + ") WHERE ROWNUM <= " + limit;
    }

    /**
     * 绑定主键游标参数：单主键 1 个参数；复合主键按列顺序绑定多个参数。
     * Oracle/达梦分支下复合主键游标条件展开为 OR 级联式，
     * 参数占位符为 N*(N+1)/2 个，需按 (pk1) (pk1,pk2) ... 顺序重复展开绑定
     *
     * @param ps          已生成游标 SQL 的 PreparedStatement
     * @param lastPkValue 位点值（Object[] 或序列化字符串）
     * @param context     迁移上下文
     * @throws SQLException 参数绑定失败
     */
    private void bindCursorParams(PreparedStatement ps, Object lastPkValue, MigrationContext context) throws SQLException {
        int pkColCount = context.getPrimaryKeyColumns() != null ? context.getPrimaryKeyColumns().size() : 0;
        Object[] values;
        if (lastPkValue instanceof Object[]) {
            values = (Object[]) lastPkValue;
        } else if (lastPkValue instanceof String) {
            // 断点恢复场景：复合主键序列化为 '|' 分隔字符串（v3.32 起值内 \ | 已转义，
            // 见 CheckpointManager.splitPkValues；旧断点不含转义时行为与 split("\\|") 一致）。
            // 必须按各主键列的 JDBC 类型还原，不能一概按“纯数字→Long”处理：
            // 日期型主键列还原为字符串会导致 Oracle 将 VARCHAR 与 DATE 比较触发
            // ORA-01861（文字与格式字符串不匹配），数字列还原为字符串则触发隐式转换失效索引
            // 单列字符串主键本身可以包含 | 或 \，不能被当作复合键位点拆分。
            String[] parts = pkColCount <= 1
                    ? new String[] {(String) lastPkValue}
                    : com.sqlmanager.engine.migration.CheckpointManager.splitPkValues((String) lastPkValue);
            values = new Object[parts.length];
            for (int i = 0; i < parts.length; i++) {
                PkColumnType columnType = lookupPkColumnType(context, i);
                values[i] = restoreTypedValue(parts[i], columnType.jdbcType,
                        columnType.originalTypeName, context.getSrcDbType());
            }
        } else {
            values = new Object[] { lastPkValue };
        }

        // Oracle/达梦/SQL Server 复合主键：与 buildReadSQL 的 OR 级联展开保持同序。
        // SQL Server 不支持 (a,b) > (?,?) 行值比较，必须走同一展开与绑定规则。
        String srcDbType = context.getSrcDbType() != null ? context.getSrcDbType().toUpperCase() : "";
        if (requiresExpandedCompositeCursor(srcDbType) && values.length > 1 && values.length == pkColCount) {
            int idx = 1;
            for (int i = 0; i < values.length; i++) {
                for (int j = 0; j <= i; j++) {
                    ps.setObject(idx++, values[j]);
                }
            }
            return;
        }

        for (int i = 0; i < values.length; i++) {
            JdbcTemporalValues.bind(ps, i + 1, values[i], context.getSrcDbType(),
                    lookupPkColumnType(context, i).originalTypeName);
        }
    }

    private static boolean requiresExpandedCompositeCursor(String dbType) {
        return "ORACLE".equalsIgnoreCase(dbType)
                || "DAMENG".equalsIgnoreCase(dbType)
                || "SQLSERVER".equalsIgnoreCase(dbType);
    }

    /**
     * 按源表元数据查询第 i 个主键列的 JDBC 类型码和原始类型名（用于断点字符串的类型感知还原）。
     * 原始类型名用于区分 PostgreSQL/瀚高驱动统一报告为 Types.OTHER 的 UUID 等原生类型。
     * 找不到列定义时返回 Types.OTHER，由 restoreTypedValue 回退到字符串/数字启发式。
     *
     * @param context 迁移上下文（含源表元数据与主键列名列表）
     * @param index   主键列下标
     * @return 主键列类型信息
     */
    private PkColumnType lookupPkColumnType(MigrationContext context, int index) {
        try {
            List<String> pkCols = context.getPrimaryKeyColumns();
            if (pkCols == null || index >= pkCols.size() || context.getSourceTableMeta() == null
                    || context.getSourceTableMeta().getColumns() == null) {
                return PkColumnType.UNKNOWN;
            }
            String target = pkCols.get(index);
            boolean exact = isPostgreSqlFamily(context.getSrcDbType());
            for (com.sqlmanager.engine.metadata.model.ColumnMeta col : context.getSourceTableMeta().getColumns()) {
                String name = col.getColumnName();
                if (name != null && (exact ? name.equals(target) : name.equalsIgnoreCase(target))) {
                    return new PkColumnType(
                            col.getJdbcType() != null ? col.getJdbcType() : java.sql.Types.OTHER,
                            col.getOriginalTypeName());
                }
            }
        } catch (Exception e) {
            log.debug("主键列类型查找失败，回退启发式还原: {}", e.getMessage());
        }
        return PkColumnType.UNKNOWN;
    }

    private static final class PkColumnType {
        private static final PkColumnType UNKNOWN = new PkColumnType(java.sql.Types.OTHER, null);

        private final int jdbcType;
        private final String originalTypeName;

        private PkColumnType(int jdbcType, String originalTypeName) {
            this.jdbcType = jdbcType;
            this.originalTypeName = originalTypeName;
        }
    }

    /**
     * 类型感知的断点标量还原：
     * - 日期/时间类列：解析回 java.sql.Timestamp（兼容 Timestamp.toString 的 .0 毫秒格式）；
     * - 整数类列：还原为 Long；定点/浮点类列：还原为 BigDecimal；
     * - PostgreSQL/瀚高原生 UUID、带显式偏移量的时间类型：还原为 JDBC 可绑定的 Java 类型；
     * - 布尔类列：还原为 Boolean；其他：保持字符串（由驱动/数据库决定，比错误转换安全）。
     * 已明确识别的原生类型解析失败时必须失败关闭，不能退化为 VARCHAR 绑定；字符主键的空字符串
     * 是合法值，必须原样保留；其他非字符主键的空断点无法证明类型和值，同样失败关闭。
     *
     * @param value            序列化片段
     * @param jdbcType         该主键列的 JDBC 类型码
     * @param originalTypeName 源库原始类型名
     * @param sourceDbType     源数据库类型
     * @return 还原后的 Java 对象
     */
    private Object restoreTypedValue(String value, int jdbcType, String originalTypeName,
                                     String sourceDbType) throws SQLException {
        if (value == null) {
            throw new SQLException("主键断点片段为 null，无法构造稳定游标");
        }
        if (value.isEmpty()) {
            if (isCharacterJdbcType(jdbcType)) {
                return "";
            }
            throw new SQLException("非字符主键断点为空，无法安全还原 JDBC 类型 " + jdbcType
                    + "；请人工核对并重建目标表或恢复有效断点");
        }

        String nativeType = normalizeNativeType(originalTypeName);
        if (JdbcTemporalValues.isMySqlDateTime(sourceDbType, originalTypeName)) {
            return restoreMySqlDateTime(value);
        }
        if (JdbcTemporalValues.isMySqlTimestamp(sourceDbType, originalTypeName)) {
            // Older checkpoints encoded only session calendar fields. Their
            // original time zone cannot be recovered after correcting JDBC URLs.
            return restoreOffsetDateTime(value, originalTypeName);
        }
        if (isPostgreSqlFamily(sourceDbType) && "UUID".equals(nativeType)) {
            try {
                String candidate = value.trim();
                java.util.UUID restored = java.util.UUID.fromString(candidate);
                if (!restored.toString().equalsIgnoreCase(candidate)) {
                    throw new IllegalArgumentException("UUID 不是规范的 8-4-4-4-12 格式");
                }
                return restored;
            } catch (IllegalArgumentException e) {
                throw new SQLException("PostgreSQL/瀚高 UUID 主键断点格式无效，拒绝按 VARCHAR 恢复", e);
            }
        }
        if (isPostgreSqlFamily(sourceDbType) && jdbcType == java.sql.Types.OTHER) {
            if (isOffsetTimestampType(nativeType)) {
                return restoreOffsetDateTime(value, originalTypeName);
            }
            if (isOffsetTimeType(nativeType)) {
                return restoreOffsetTime(value, originalTypeName);
            }
        }

        switch (jdbcType) {
            case java.sql.Types.DATE:
            case java.sql.Types.TIME:
            case java.sql.Types.TIMESTAMP:
            case java.sql.Types.TIMESTAMP_WITH_TIMEZONE:
                return restoreTimestamp(value);
            case java.sql.Types.TINYINT:
            case java.sql.Types.SMALLINT:
            case java.sql.Types.INTEGER:
            case java.sql.Types.BIGINT:
                try {
                    return Long.parseLong(value);
                } catch (NumberFormatException e) {
                    return value;
                }
            case java.sql.Types.NUMERIC:
            case java.sql.Types.DECIMAL:
            case java.sql.Types.FLOAT:
            case java.sql.Types.DOUBLE:
            case java.sql.Types.REAL:
                try {
                    return new java.math.BigDecimal(value);
                } catch (NumberFormatException e) {
                    return value;
                }
            case java.sql.Types.BOOLEAN:
            case java.sql.Types.BIT:
                return Boolean.parseBoolean(value);
            case java.sql.Types.BINARY:
            case java.sql.Types.VARBINARY:
            case java.sql.Types.LONGVARBINARY:
                return restoreBinaryCheckpoint(value);
            case java.sql.Types.VARCHAR:
            case java.sql.Types.CHAR:
            case java.sql.Types.LONGVARCHAR:
            case java.sql.Types.NVARCHAR:
            case java.sql.Types.NCHAR:
            case java.sql.Types.LONGNVARCHAR:
                // v3.13：字符类主键列保持原字符串。此前字符类列落入 default 分支的
                // “纯数字→Long”启发式，数字串主键被误转 Long 后绑定 VARCHAR2 列，
                // Oracle 隐式 TO_NUMBER(列) 遇到非数字行时报 ORA-01722（无效数字）
                return value;
            default:
                // 未知类型：沿用启发式（纯数字→Long，其余字符串），与历史行为兼容
                return restoreScalar(value);
        }
    }

    /**
     * DATETIME 是本地日历值。直接还原 LocalDateTime，避免经 Timestamp 和 JVM 默认时区
     * 归一化。兼容 LocalDateTime.toString() 省略零秒和旧 Timestamp 的空格分隔格式。
     */
    private static LocalDateTime restoreMySqlDateTime(String value) throws SQLException {
        // MySQL 年份 1000..9999，最多六位小数。不能把残缺时间、偏移或尾缀当纯日期。
        if (!value.matches("[1-9]\\d{3}-\\d{2}-\\d{2}(?:T\\d{2}:\\d{2}|[T ]\\d{2}:\\d{2}:\\d{2}(?:\\.\\d{1,6})?)")) {
            throw new SQLException("MySQL DATETIME 主键断点格式或精度无效，拒绝恢复");
        }
        try {
            return LocalDateTime.parse(value.replace(' ', 'T'));
        } catch (DateTimeParseException e) {
            throw new SQLException("MySQL DATETIME 主键断点日期或时间无效，拒绝恢复", e);
        }
    }

    /**
     * 将日期型主键列的断点片段解析回 java.sql.Timestamp。
     * 兼容格式：Timestamp.toString 输出（yyyy-MM-dd HH:mm:ss[.f...]）、
     * 无毫秒格式、纯日期格式；全部失败时回退原字符串。
     *
     * @param value 日期字符串
     * @return java.sql.Timestamp 或原字符串（解析失败）
     */
    private Object restoreTimestamp(String value) {
        String v = value.trim();
        try {
            return java.sql.Timestamp.valueOf(v); // 标准格式 yyyy-MM-dd HH:mm:ss[.fffffffff]
        } catch (IllegalArgumentException ignore) {
            // 继续尝试变体格式
        }
        String[] patterns = {"yyyy-MM-dd HH:mm:ss.S", "yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd"};
        for (String pattern : patterns) {
            try {
                java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat(pattern);
                return new java.sql.Timestamp(fmt.parse(v).getTime());
            } catch (Exception ignore) {
                // 尝试下一个格式
            }
        }
        return value;
    }

    /**
     * 还原序列化后的标量主键值：纯数字还原为 Long，其余保持字符串
     *
     * 取舍说明：断点持久化时数值列被 toString，若不还原为 Long，
     * Oracle 侧 NUMBER 列与 VARCHAR 绑定可能触发隐式转换导致索引失效甚至 ORA-01722；
     * 无法解析为数字的值（字符串主键）保持原样，保证字符串主键列类型匹配。
     */
    private Object restoreScalar(String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return value;
        }
    }

    /** 源端预检、预统计与实际读取必须引用同一物理表。PG/瀚高目标建表的大小写折叠不适用于源端。 */
    public static String quoteSourceTable(String schema, String table, String dbType) {
        if (isPostgreSqlFamily(dbType)) {
            return JdbcMetadataIdentifiers.quoteActualTable(schema, table, "POSTGRESQL");
        }
        return SqlDialectUtil.quoteTableName(schema, table, dbType);
    }

    private String quoteIdentifier(String name, String dbType) {
        if (isPostgreSqlFamily(dbType)) {
            return JdbcMetadataIdentifiers.quoteActual(name, "POSTGRESQL");
        }
        return SqlDialectUtil.quoteIdentifier(name, dbType);
    }

    /** v3.18：是否为 Oracle/达梦（支持 ROWID 游标的源库方言） */
    private static boolean isOracleFamilySource(MigrationContext context) {
        if (context == null) return false;
        String d = context.getSrcDbType() != null ? context.getSrcDbType().toUpperCase() : "";
        return "ORACLE".equals(d) || "DAMENG".equals(d);
    }

    /** 是否为旧版无主键 OFFSET 数字位点；该位点不能转换为 ROWID 后安全续传。 */
    private static boolean isLegacyNumericOffset(Object v) {
        return v instanceof Number || (v != null && v.toString().matches("\\d+"));
    }

    /**
     * 数据迁移必须在读取和写入前证明存在稳定游标。Oracle/达梦以 ROWID 作为已验证的
     * 物理游标；其他方言只能使用元数据确认的单列或复合主键。普通列排序及 OFFSET
     * 在并发写入、删除或执行计划变化时都可能静默重复/漏行，因此不作为降级方案。
     */
    public static void requireStableDataCursor(MigrationContext context, Object checkpoint) throws SQLException {
        if (context == null) {
            throw new SQLException("缺少迁移上下文，无法验证数据读取游标");
        }
        boolean hasPk = context.getPrimaryKeyColumns() != null
                && !context.getPrimaryKeyColumns().isEmpty();
        if (hasPk) {
            return;
        }
        if (!isOracleFamilySource(context)) {
            String sourceType = context.getSrcDbType();
            if (sourceType == null || sourceType.trim().isEmpty()) {
                sourceType = "UNKNOWN";
            }
            throw new SQLException(sourceType + " 源库无主键表没有已验证的稳定物理游标，"
                    + "已拒绝数据迁移；请先建立稳定主键（仍可单独执行结构迁移）");
        }
        if (isLegacyNumericOffset(checkpoint)) {
            throw new SQLException("Oracle/达梦无主键任务检测到旧 OFFSET 数字断点（"
                    + checkpoint + "），该位点无法安全转换为 ROWID；"
                    + "请核对或重建目标表并清除任务断点后，从 ROWID 游标重新开始");
        }
    }

    private static boolean isPostgreSqlFamily(String dbType) {
        return "POSTGRESQL".equalsIgnoreCase(dbType) || "HIGHGO".equalsIgnoreCase(dbType);
    }

    /**
     * Reads PostgreSQL-family zone-aware values through JDBC 4.2 types. A plain
     * getObject() can expose timestamptz as Timestamp and make the converter
     * format it as a zone-less string. The fallback for timestamptz deliberately
     * uses UTC because PostgreSQL stores an instant rather than the input offset.
     */
    Object readColumnValue(ResultSet resultSet, int columnIndex,
                           MigrationContext.ColumnMapping mapping, String sourceDbType)
            throws SQLException {
        if (mapping != null && JdbcTemporalValues.isMySqlTimestamp(sourceDbType, mapping.getSrcTypeName())) {
            return JdbcTemporalValues.read(resultSet, columnIndex, sourceDbType, mapping.getSrcTypeName());
        }
        if (!isPostgreSqlFamily(sourceDbType) || mapping == null) {
            return resultSet.getObject(columnIndex);
        }
        String nativeType = normalizeNativeType(mapping.getSrcTypeName());
        if (isOffsetTimestampType(nativeType)) {
            try {
                java.time.OffsetDateTime value = resultSet.getObject(
                        columnIndex, java.time.OffsetDateTime.class);
                if (value != null) {
                    return value;
                }
            } catch (SQLException | UnsupportedOperationException | AbstractMethodError ignored) {
                // Older/compatible drivers may not implement the typed JDBC 4.2 path.
            }
            Object raw = resultSet.getObject(columnIndex);
            if (raw == null || raw instanceof java.time.OffsetDateTime) {
                return raw;
            }
            if (raw instanceof java.time.ZonedDateTime) {
                return ((java.time.ZonedDateTime) raw).toOffsetDateTime();
            }
            if (raw instanceof java.sql.Timestamp) {
                return ((java.sql.Timestamp) raw).toInstant().atOffset(java.time.ZoneOffset.UTC);
            }
            if (raw instanceof CharSequence) {
                return restoreOffsetDateTime(raw.toString(), mapping.getSrcTypeName());
            }
            throw new SQLException("PostgreSQL/瀚高 " + mapping.getSrcTypeName()
                    + " 列未返回可保留时间点和偏移量的 JDBC 值，拒绝降级转换: "
                    + raw.getClass().getName());
        }
        if (isOffsetTimeType(nativeType)) {
            try {
                java.time.OffsetTime value = resultSet.getObject(
                        columnIndex, java.time.OffsetTime.class);
                if (value != null) {
                    return value;
                }
            } catch (SQLException | UnsupportedOperationException | AbstractMethodError ignored) {
                // Fall through to the textual form, which still contains the offset.
            }
            Object raw = resultSet.getObject(columnIndex);
            if (raw == null || raw instanceof java.time.OffsetTime) {
                return raw;
            }
            String text = raw instanceof CharSequence ? raw.toString() : resultSet.getString(columnIndex);
            if (text != null) {
                return restoreOffsetTime(text, mapping.getSrcTypeName());
            }
            throw new SQLException("PostgreSQL/瀚高 " + mapping.getSrcTypeName()
                    + " 列未返回可保留偏移量的 JDBC 值，拒绝降级转换");
        }
        return resultSet.getObject(columnIndex);
    }

    /**
     * Reuses the already type-aware row value for a primary-key checkpoint.
     * Reading the same column again by label can return a different Java type
     * (notably PostgreSQL timestamptz as Timestamp instead of OffsetDateTime).
     */
    Object primaryKeyValueFromRow(Object[] row, MigrationContext context, int primaryKeyIndex)
            throws SQLException {
        if (row == null || context == null || context.getPrimaryKeyColumns() == null
                || primaryKeyIndex < 0 || primaryKeyIndex >= context.getPrimaryKeyColumns().size()
                || context.getColumnMappings() == null) {
            throw new SQLException("缺少主键游标所需的已读取列值");
        }
        String primaryKey = context.getPrimaryKeyColumns().get(primaryKeyIndex);
        boolean exact = isPostgreSqlFamily(context.getSrcDbType());
        int foldedIndex = -1;
        for (int i = 0; i < context.getColumnMappings().size(); i++) {
            MigrationContext.ColumnMapping mapping = context.getColumnMappings().get(i);
            String sourceColumn = mapping != null ? mapping.getSrcColumnName() : null;
            if (sourceColumn == null) {
                continue;
            }
            if (sourceColumn.equals(primaryKey)) {
                return requireRowValue(row, i, primaryKey);
            }
            if (!exact && sourceColumn.equalsIgnoreCase(primaryKey)) {
                if (foldedIndex >= 0) {
                    throw new SQLException("主键列 " + primaryKey
                            + " 只能按大小写不敏感方式匹配多个已读取列，无法保存稳定断点");
                }
                foldedIndex = i;
            }
        }
        if (foldedIndex >= 0) {
            return requireRowValue(row, foldedIndex, primaryKey);
        }
        throw new SQLException("主键列 " + primaryKey + " 不在迁移读取列中，无法保存稳定断点");
    }

    private Object requireRowValue(Object[] row, int index, String primaryKey) throws SQLException {
        if (index < 0 || index >= row.length) {
            throw new SQLException("主键列 " + primaryKey + " 的读取位置超出结果行范围");
        }
        Object value = row[index];
        if (value == null) {
            throw new SQLException("主键列 " + primaryKey + " 返回 null，无法保存稳定断点");
        }
        return value;
    }

    private static String normalizeNativeType(String originalTypeName) {
        if (originalTypeName == null) {
            return "";
        }
        return originalTypeName.trim().toUpperCase(java.util.Locale.ROOT)
                .replaceAll("\\s+", " ")
                .replaceFirst("^(TIMESTAMP|TIME)\\s*\\(\\s*\\d+\\s*\\)", "$1");
    }

    private static boolean isOffsetTimestampType(String nativeType) {
        return "TIMESTAMPTZ".equals(nativeType)
                || "TIMESTAMP WITH TIME ZONE".equals(nativeType);
    }

    private static boolean isOffsetTimeType(String nativeType) {
        return "TIMETZ".equals(nativeType)
                || "TIME WITH TIME ZONE".equals(nativeType);
    }

    private static java.time.OffsetDateTime restoreOffsetDateTime(String value, String originalTypeName)
            throws SQLException {
        try {
            String normalized = normalizeOffsetSuffix(value)
                    .replaceFirst("^(\\d{4}-\\d{2}-\\d{2})\\s+", "$1T");
            return java.time.OffsetDateTime.parse(normalized,
                    java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        } catch (java.time.format.DateTimeParseException e) {
            throw new SQLException("原生 " + originalTypeName
                    + " 主键断点缺少有效 UTC 偏移量，拒绝按 VARCHAR 恢复", e);
        }
    }

    private static java.time.OffsetTime restoreOffsetTime(String value, String originalTypeName)
            throws SQLException {
        try {
            return java.time.OffsetTime.parse(normalizeOffsetSuffix(value),
                    java.time.format.DateTimeFormatter.ISO_OFFSET_TIME);
        } catch (java.time.format.DateTimeParseException e) {
            throw new SQLException("原生 " + originalTypeName
                    + " 主键断点缺少有效 UTC 偏移量，拒绝按 VARCHAR 恢复", e);
        }
    }

    private static String normalizeOffsetSuffix(String value) {
        String normalized = value.trim()
                .replaceFirst("\\s+([+-]\\d{2}(?::?\\d{2})?)$", "$1");
        if (normalized.matches(".*[+-]\\d{2}$")) {
            return normalized + ":00";
        }
        return normalized.replaceFirst("([+-]\\d{2})(\\d{2})$", "$1:$2");
    }

    private static boolean isCharacterJdbcType(int jdbcType) {
        return jdbcType == java.sql.Types.VARCHAR
                || jdbcType == java.sql.Types.CHAR
                || jdbcType == java.sql.Types.LONGVARCHAR
                || jdbcType == java.sql.Types.NVARCHAR
                || jdbcType == java.sql.Types.NCHAR
                || jdbcType == java.sql.Types.LONGNVARCHAR;
    }

    private static byte[] restoreBinaryCheckpoint(String value) throws SQLException {
        if (!value.startsWith(CheckpointManager.BINARY_CHECKPOINT_PREFIX)) {
            String kind = value.startsWith("[B@")
                    ? "旧版 Java 对象标识" : "未识别格式";
            throw new SQLException("二进制主键断点为" + kind
                    + "，无法可逆还原；请人工核对并重建目标表或恢复 B64 格式断点");
        }
        String encoded = value.substring(CheckpointManager.BINARY_CHECKPOINT_PREFIX.length());
        try {
            return java.util.Base64.getUrlDecoder().decode(encoded);
        } catch (IllegalArgumentException e) {
            throw new SQLException("二进制主键断点 Base64 无效，拒绝构造恢复游标", e);
        }
    }

    /**
     * v3.19 单大表表内分片并行读：求数字单列主键 min/max 以均分红片区间。
     * 仅当主键为数字（可安全均分）且窗口/自定义条件可叠加时返回 [min,max]；否则返回 null（不启用分片）。
     */
    public long[] readPkMinMax(Connection conn, MigrationContext context, String pkCol) throws SQLException {
        String table = quoteSourceTable(context.getSrcSchema(), context.getSrcTable(), context.getSrcDbType());
        String quotedPk = quoteIdentifier(pkCol, context.getSrcDbType());
        StringBuilder sql = new StringBuilder("SELECT MIN(").append(quotedPk)
                .append("), MAX(").append(quotedPk).append(") FROM ").append(table);
        String predicate = sourcePredicate(context);
        if (!predicate.isEmpty()) sql.append(" WHERE ").append(predicate);
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql.toString())) {
            if (rs.next()) {
                java.math.BigDecimal min = rs.getBigDecimal(1);
                java.math.BigDecimal max = rs.getBigDecimal(2);
                if (min == null || max == null) return null;
                try {
                    return new long[]{min.longValueExact(), max.longValueExact()};
                } catch (ArithmeticException e) {
                    log.warn("主键范围无法精确表示为 64 位整数，禁用表内分片: table={}, pk={}, min={}, max={}",
                            table, pkCol, min, max);
                    return null;
                }
            }
        }
        return null;
    }

    /**
     * v3.19 分片范围游标读：在单个数字主键区间 [lo,hi] 内分批读取（复用主键游标语义）。
     * 首批 lastPk=null 用 `pk >= lo AND pk <= hi`；后续用 `pk > lastPk AND pk <= hi`。
     * 兼容 Oracle/达梦（ROWNUM 外层截行）与其方言。
     */
    public BatchResult readBatchShard(Connection conn, MigrationContext context, Object lastPk, long lo, long hi)
            throws SQLException {
        List<String> columns = new ArrayList<>();
        for (MigrationContext.ColumnMapping m : context.getColumnMappings()) {
            columns.add(quoteIdentifier(m.getSrcColumnName(), context.getSrcDbType()));
        }
        String columnList = String.join(", ", columns);
        List<String> pkCols = context.getPrimaryKeyColumns();
        String pk = quoteIdentifier(pkCols.get(0), context.getSrcDbType());

        List<String> conditions = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        if (lastPk != null) {
            conditions.add(pk + " > ?");
            params.add(lastPk);
        } else {
            conditions.add(pk + " >= ?");
            params.add(lo);
        }
        conditions.add(pk + " <= ?");
        params.add(hi);
        String predicate = sourcePredicate(context);
        if (!predicate.isEmpty()) conditions.add(predicate);

        StringBuilder inner = new StringBuilder("SELECT ").append(columnList)
                .append(" FROM ").append(quoteSourceTable(context.getSrcSchema(), context.getSrcTable(), context.getSrcDbType()));
        if (!conditions.isEmpty()) inner.append(" WHERE ").append(String.join(" AND ", conditions));
        inner.append(" ORDER BY ").append(pk);

        String srcDbType = context.getSrcDbType() != null ? context.getSrcDbType().toUpperCase() : "";
        boolean isOracleFamily = "ORACLE".equals(srcDbType) || "DAMENG".equals(srcDbType);
        String sql;
        if (isOracleFamily && context.effectiveReadBatchSize() > 0) {
            sql = "SELECT " + columnList + " FROM (" + inner + ") WHERE ROWNUM <= " + context.effectiveReadBatchSize();
        } else {
            sql = inner + SqlDialectUtil.buildLimitClause(context.getSrcDbType(), context.effectiveReadBatchSize());
        }

        List<Object[]> rows = new ArrayList<>();
        Object newLastPk = lastPk;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.size(); i++) ps.setObject(i + 1, params.get(i));
            ps.setFetchSize(context.effectiveReadBatchSize());
            try (ResultSet rs = ps.executeQuery()) {
                int columnCount = context.getColumnMappings().size();
                while (rs.next()) {
                    Object[] row = new Object[columnCount];
                    for (int i = 0; i < columnCount; i++) {
                        row[i] = readColumnValue(rs, i + 1,
                                context.getColumnMappings().get(i), context.getSrcDbType());
                    }
                    rows.add(row);
                    newLastPk = primaryKeyValueFromRow(row, context, 0);
                }
            }
        }
        boolean hasMore = rows.size() >= context.effectiveReadBatchSize();
        // v3.19：BatchResult 生成构造为 (rows, lastPk, hasMore)
        return new BatchResult(rows, rows.isEmpty() ? lastPk : newLastPk, hasMore);
    }

    static String sourcePredicate(MigrationContext context) throws SQLException {
        try {
            return ValidationQueryScope.sourcePredicate(context.getWhereCondition(), context.getTimeField(),
                    context.getTimeStart(), context.getTimeEnd(), context.getSrcDbType());
        } catch (ValidationScopeException unsupported) {
            throw new SQLException("源端过滤范围不受支持，已拒绝数据迁移", unsupported);
        }
    }

    static boolean hasTimeBoundary(MigrationContext context) {
        return hasText(context.getTimeStart()) || hasText(context.getTimeEnd());
    }

    private static boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    private static boolean hasTimeCursorPrefix(Object checkpoint) {
        if (!(checkpoint instanceof String)) {
            return false;
        }
        String value = (String) checkpoint;
        return value.startsWith(LEGACY_TIME_CURSOR_PREFIX) || value.startsWith(TIME_CURSOR_V2_PREFIX);
    }

    /**
     * 批次读取结果
     */
    @lombok.Data
    @lombok.AllArgsConstructor
    public static class BatchResult {
        /** 数据行列表 */
        private List<Object[]> rows;
        /** 本批最后一条记录的主键值（用于下次查询的游标） */
        private Object lastPkValue;
        /** 是否可能还有更多数据（本批行数 == batchSize） */
        private boolean hasMore;
    }
}

package com.sqlmanager.engine.migration;

import com.sqlmanager.common.util.SqlDialectUtil;
import lombok.extern.slf4j.Slf4j;

import java.sql.*;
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
 * 无主键降级策略：
 * 当表没有主键时，退化为 OFFSET 偏移分页（Oracle/达梦用 ROWNUM 包裹），
 * 游标位点复用 lastPkValue 字段存放已读偏移量，保证不重复、不遗漏。
 */
@Slf4j
public class BatchReader {

    /**
     * 时间游标 v2：用 epochSecond + nanos 保存 JDBC Timestamp 的完整精度。
     *
     * <p>旧格式 {@code TS|epochMillis|rowid} 仍可读取，但它本身只记录到毫秒，
     * 因而恢复后只能保证旧断点已经持久化的精度；新生成的断点一律使用本格式，避免
     * 微秒/纳秒相同毫秒值的记录在恢复时被跳过。</p>
     */
    private static final String TIME_CURSOR_V2_PREFIX = "TS2|";
    private static final String LEGACY_TIME_CURSOR_PREFIX = "TS|";

    /**
     * 游标分批读取语句超时（秒，默认 3600）：由 MigrationExecutor 注入配置。
     *
     * ORA-01013 根因说明（v3.14 排查结论）：本值经 Statement.setQueryTimeout 落到 Oracle
     * JDBC 驱动；对「无索引主键游标」(ORDER BY 全表排序) 或「无主键 OFFSET 分页」(每批
     * 全表扫描+排序) 的超大表，单批 SELECT 可能耗时数十分钟。若该值过小（原 600s），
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
     * @param lastPkValue    上一批最后一条记录的主键值（null 表示从头开始；无主键时为已读偏移量）
     * @return 读取到的数据行列表（每行为 Object[]，按 columnMappings 顺序排列）
     * @throws SQLException 源库查询失败或游标超时
     */
    public BatchResult readBatch(Connection conn, MigrationContext context, Object lastPkValue) throws SQLException {
        boolean hasPk = context.getPrimaryKeyColumns() != null && !context.getPrimaryKeyColumns().isEmpty();
        // SQL Server 的 OFFSET/FETCH 必须有确定的 ORDER BY；无主键时无法构造可续传的稳定顺序。
        // 拒绝该组合，不能以常量排序伪装成可恢复迁移，否则并发写入/执行计划变化会重复或漏行。
        if (!hasPk && isSqlServerSource(context)) {
            throw new SQLException("SQL Server 无主键表不支持可断点续传的数据迁移，请先建立稳定主键");
        }
        // v3.31：时间列游标（大表提速核心）——任务配置了时间窗口(timeField)且时间列有索引时，
        // 以时间列作游标（ORDER BY timeCol, ROWID），走索引范围扫描只读窗口内行，避免 ROWID 游标
        // 在数亿行大表上的全表物理扫描（此前每批 500~900s）。断点格式 "TS|<ts>|<rowid>"。
        // 兼容：旧断点（非 TS| 前缀）视为 ROWID 游标断点，继续走 ROWID 路径不丢数据。
        boolean timeCursor = isTimeCursorEligible(context, lastPkValue);
        // v3.18：源库 Oracle/达梦表（含主键/无主键）统一采用 ROWID 物理游标（O(1) 免排序）。
        boolean rowidCursor = !timeCursor && isOracleFamilySource(context)
                && (hasPk || !isLegacyNumericOffset(lastPkValue));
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
                if (isLegacyTimeCursor(lastPkValue.toString())) {
                    log.warn("使用旧毫秒级时间游标断点恢复: taskId={}, checkpoint={}; 本批完成后将升级为 TS2 格式",
                            context.getTaskId(), lastPkValue);
                }
                ps.setTimestamp(1, (Timestamp) tc[0]);
                ps.setTimestamp(2, (Timestamp) tc[0]);
                ps.setString(3, (String) tc[1]);
            } else if (rowidCursor && lastPkValue != null) {
                // v3.31.1：兼容「时间游标断点(TS|ts|rowid) 但时间游标不可用(索引探测失败/关闭)」场景——
                // 解包出其中的 rowid 作为 ROWID 游标位点，否则把整串 "TS|..." 绑给 ROWID> 会报
                // ORA-01410(无效的 ROWID)。见 parseTimeCursor。
                ps.setString(1, unwrapTimeCursorRowid(lastPkValue));
            } else if (hasPk && lastPkValue != null) {
                bindCursorParams(ps, lastPkValue, context);
            }
            applyQueryTimeout(ps, queryTimeoutSeconds);
            ps.setFetchSize(context.effectiveReadBatchSize());

            try (ResultSet rs = ps.executeQuery()) {
                int columnCount = context.getColumnMappings().size();
                long offset = parseOffset(lastPkValue);
                // v3.18 ROWID 游标：结果集较 columnMappings 多一列 row_id__（位于 columnCount+1）
                // v3.31 时间游标：多两列 time_val__（columnCount+1）与 row_id__（columnCount+2）
                int ridCol = timeCursor ? columnCount + 2 : columnCount + 1;
                int timeCol = columnCount + 1;

                while (rs.next()) {
                    Object[] row = new Object[columnCount];
                    for (int i = 0; i < columnCount; i++) {
                        row[i] = rs.getObject(i + 1);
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
                            newLastPk = rs.getObject(pkCols.get(0));
                        } else {
                            Object[] pkVals = new Object[pkCols.size()];
                            for (int p = 0; p < pkCols.size(); p++) {
                                pkVals[p] = rs.getObject(pkCols.get(p));
                            }
                            newLastPk = pkVals;
                        }
                    } else {
                        newLastPk = offset + rows.size();
                    }
                }
            }
        }

        return new BatchResult(rows, newLastPk, rows.size() >= context.effectiveReadBatchSize());
    }

    /**
     * v3.31：时间列游标是否可用——任务配置了时间窗口(timeField 非空) + 源为 Oracle/达梦 +
     * 断点为时间游标格式（或首批无断点）。时间列是否有索引由上下文已探测结果决定（避免每批探测）。
     * 完整校验断点格式（TS2|&lt;epochSecond&gt;|&lt;nanos&gt;|&lt;rowid&gt;，或旧
     * TS|&lt;epochMillis&gt;|&lt;rowid&gt;），仅校验前缀会放过损坏断点，
     * 导致后续 parseTimeCursor 返回 null 强转 NPE；损坏断点交由 execute() 断点兼容逻辑清除。
     * 另：并行提示(PARALLEL)会破坏索引扫描的 (timeCol, ROWID) 顺序保证（时间游标依赖该顺序），
     * 启用并行时强制回退 ROWID 游标，避免并行执行结果乱序导致游标跳行丢数据。
     */
    private boolean isTimeCursorEligible(MigrationContext context, Object lastPkValue) {
        if (!isOracleFamilySource(context)) return false;
        if (parallelHint > 0) return false;
        if (context.getTimeField() == null || context.getTimeField().isEmpty()) return false;
        if (!context.isTimeCursorIndexed() || context.getTimeCursorIndexName() == null) return false;
        if (lastPkValue == null) return true;
        // 断点格式兼容：TS| 前缀→时间游标；其他（rowid/主键）→ 继续原游标路径
        return isValidTimeCursorFormat(lastPkValue.toString());
    }

    /**
     * v3.31.3：校验时间游标断点是否为完整合法格式 "TS|<epochMillis>|<rowid>"。
     * 静态方法，供 MigrationExecutor 断点兼容逻辑复用（识别损坏断点并清除重迁）。
     */
    static boolean isValidTimeCursorFormat(String s) {
        return parseTimeCursor(s) != null;
    }

    /**
     * 解析时间游标断点。TS2 完整恢复秒和纳秒；旧 TS 格式显式按毫秒兼容，
     * 不会把一个已包含纳秒的 TS2 断点悄然截断为毫秒。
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
            if (s.startsWith(LEGACY_TIME_CURSOR_PREFIX)) {
                // 旧格式仅存 epochMillis，无法凭空恢复已丢失的微秒/纳秒；保留其原有语义以便升级。
                String[] parts = s.split("\\|", 3);
                if (parts.length != 3 || parts[2].isEmpty()) return null;
                long millis = Long.parseLong(parts[1]);
                return new Object[]{new java.sql.Timestamp(millis), parts[2]};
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

    private static boolean isLegacyTimeCursor(String value) {
        return value != null && value.startsWith(LEGACY_TIME_CURSOR_PREFIX);
    }

    /**
     * 从 TS2 或旧 TS 时间游标断点中解包 rowid 段；非时间游标格式原样返回。
     * 用于时间游标不可用（索引探测失败/功能关闭）时，ROWID 游标能复用同一位点续传，
     * 避免把 "TS|..." 整串绑给 ROWID>? 触发 ORA-01410（无效的 ROWID）。
     */
    private String unwrapTimeCursorRowid(Object v) {
        Object[] tc = parseTimeCursor(v);
        return tc != null ? (String) tc[1] : v.toString();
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
        sql.append(quoteTable(context.getSrcSchema(), context.getSrcTable(), context.getSrcDbType()));

        String timeCond = buildTimeCondition(context);
        boolean hasWhere = context.getWhereCondition() != null && !context.getWhereCondition().isEmpty();
        if (hasWhere) {
            sql.append(" WHERE ").append(context.getWhereCondition());
        }
        if (!timeCond.isEmpty()) {
            sql.append(hasWhere ? " AND " : " WHERE ").append(timeCond);
        }
        // v3.31.3：时间游标启用时，读集排除 NULL 时间行（见 buildTimeCursorReadSQL），
        // COUNT 口径必须一致，否则仅配置时间字段（无边界）时统计含 NULL 行而迁移不含，
        // 完成前完整性校验（migrated < total）会误报「迁移数据不完整」。
        if (context.isTimeCursorIndexed()
                && context.getTimeField() != null && !context.getTimeField().isEmpty()) {
            String tcol = quoteIdentifier(context.getTimeField(), context.getSrcDbType());
            sql.append(hasWhere || !timeCond.isEmpty() ? " AND " : " WHERE ")
               .append(tcol).append(" IS NOT NULL");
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
    private String buildReadSQL(MigrationContext context, Object lastPkValue) {
        return buildReadSQL(context, lastPkValue, false);
    }

    /**
     * v3.31：构建分批读取 SQL（主键游标/ROWID 游标/时间列游标）
     * @param timeCursor true=时间列游标（走时间索引范围扫描，仅迁移时间窗口内行）
     */
    private String buildReadSQL(MigrationContext context, Object lastPkValue, boolean timeCursor) {
        if (timeCursor) {
            return buildTimeCursorReadSQL(context, lastPkValue);
        }
        boolean hasPk = context.getPrimaryKeyColumns() != null && !context.getPrimaryKeyColumns().isEmpty();
        String srcDbType = context.getSrcDbType() != null ? context.getSrcDbType().toUpperCase() : "";
        boolean isOracleFamily = "ORACLE".equals(srcDbType) || "DAMENG".equals(srcDbType);

        // v3.18 修复 Oracle 复合主键游标 ORDER BY 全表排序慢/卡（如 task486 GREEN_UNSATURATED_PHA）：
        // 源库 Oracle/达梦统一改用 ROWID 物理游标（每批 O(1) 免排序、ROWID 唯一每行只读一次），
        // 无论有无主键均适用；仅无主键旧 OFFSET 数字位点（纯数字）兼容继续走 OFFSET。
        if (isOracleFamily && (hasPk || !isLegacyNumericOffset(lastPkValue))) {
            return buildRowidReadSQL(context, lastPkValue);
        }

        // 非 Oracle 无主键：OFFSET 偏移分页（游标位点复用 lastPkValue 存放已读行数）
        if (!hasPk) {
            return buildOffsetReadSQL(context, lastPkValue, isOracleFamily);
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

        // 用户自定义过滤条件
        if (context.getWhereCondition() != null && !context.getWhereCondition().isEmpty()) {
            conditions.add("(" + context.getWhereCondition() + ")");
        }
        // v3.19 按时间范围迁移：追加到主键游标的 WHERE（与游标/自定义条件 AND 叠加）
        String timeCond = buildTimeCondition(context);
        if (!timeCond.isEmpty()) {
            conditions.add(timeCond);
        }

        StringBuilder inner = new StringBuilder("SELECT ");
        inner.append(hint()); // v3.31：并行提示
        inner.append(columnList);
        inner.append(" FROM ").append(quoteTable(context.getSrcSchema(), context.getSrcTable(), context.getSrcDbType()));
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
     * 无主键表的降级读取：OFFSET 偏移分页，避免每批重复从头读取
     * （游标位点复用 lastPkValue 字段存放已读行数）
     *
     * 取舍说明：OFFSET 方案在超大偏移时性能线性劣化（DataX 对无主键表同样如此），
     * 但能保证不重复、不遗漏，是正确性优先的保守选择；
     * 对无主键大表建议用户在源库建好主键/索引后再迁移。
     *
     * @param context      迁移上下文
     * @param lastPkValue  已读偏移量（null/非数字视为 0）
     * @param isOracleFamily 是否为 Oracle/达梦方言（需 ROWNUM 双层包裹实现偏移）
     * @return 偏移分页 SQL
     */
    private String buildOffsetReadSQL(MigrationContext context, Object lastPkValue, boolean isOracleFamily) {
        long offset = parseOffset(lastPkValue);
        int limit = Math.max(context.effectiveReadBatchSize(), 1);

        List<String> columns = new ArrayList<>();
        for (MigrationContext.ColumnMapping mapping : context.getColumnMappings()) {
            columns.add(quoteIdentifier(mapping.getSrcColumnName(), context.getSrcDbType()));
        }
        String columnList = String.join(", ", columns);

        StringBuilder inner = new StringBuilder("SELECT ");
        inner.append(hint()); // v3.31：并行提示
        inner.append(columnList);
        inner.append(" FROM ").append(quoteTable(context.getSrcSchema(), context.getSrcTable(), context.getSrcDbType()));
        String timeCond = buildTimeCondition(context);
        if (context.getWhereCondition() != null && !context.getWhereCondition().isEmpty()) {
            inner.append(" WHERE ").append(context.getWhereCondition());
        }
        if (!timeCond.isEmpty()) {
            inner.append((context.getWhereCondition() != null && !context.getWhereCondition().isEmpty()
                    ? " AND " : " WHERE ")).append(timeCond);
        }

        if (isOracleFamily) {
            // Oracle/达梦无 OFFSET 语法（12c 以下），用 ROWNUM 双层包裹实现偏移分页
            return "SELECT " + columnList + " FROM (SELECT oracle_pg_.*, ROWNUM rn__ FROM ("
                    + inner + ") oracle_pg_ WHERE ROWNUM <= " + (offset + limit) + ") WHERE rn__ > " + offset;
        }
        if (isSqlServerSource(context)) {
            // 防御性保护：正常入口 readBatch 已明确拒绝 SQL Server 无主键续传。
            throw new IllegalStateException("SQL Server 无主键表不支持稳定 OFFSET 续传");
        }
        // MySQL / PostgreSQL / HighGo 等标准偏移分页
        return inner + " LIMIT " + limit + " OFFSET " + offset;
    }

    /**
     * 无主键表的 ROWID 游标读取（仅源库 Oracle/达梦，v3.18）：以 ROWID 作物理游标，每批 O(1)。
     * 替代 OFFSET 深分页 O(n²)——OFFSET 每批从表头重扫到 offset；对无主键且含 BLOB/CLOB 的窄表
     * 会出现「几万行却耗时数十分钟」的伪卡死（如 HICON.INTS_PARAMETER_HIST：4994 行、含 BLOB/CLOB，
     * OFFSET 单批 78s+，逐批递增）。ROWID 为 Oracle 伪列（物理行标识），无主键表仍可稳定分页：
     * WHERE rowid > ? ORDER BY rowid，默认内层先排序再 ROWNUM 截行（与主键游标截行逻辑一致）。
     * 注意：ROWID 排序按物理分布，非业务序，但作为迁移游标仅需稳定、不重不漏。
     *
     * @param context     迁移上下文
     * @param lastRowid   上一批末行 ROWID（null 表示首批）
     * @return 分批查询 SQL（结果集最后一列为 row_id__，为 rowid 游标位点）
     */
    private String buildRowidReadSQL(MigrationContext context, Object lastRowid) {
        List<String> columns = new ArrayList<>();
        for (MigrationContext.ColumnMapping mapping : context.getColumnMappings()) {
            columns.add(quoteIdentifier(mapping.getSrcColumnName(), context.getSrcDbType()));
        }
        String columnList = String.join(", ", columns);
        int limit = Math.max(context.effectiveReadBatchSize(), 1);

        StringBuilder inner = new StringBuilder("SELECT ");
        inner.append(hint()); // v3.31：并行提示
        inner.append(columnList).append(", ROWID row_id__ FROM ");
        inner.append(quoteTable(context.getSrcSchema(), context.getSrcTable(), context.getSrcDbType()));
        String timeCond = buildTimeCondition(context);
        if (lastRowid != null) {
            inner.append(" WHERE ROWID > ?");
        }
        if (!timeCond.isEmpty()) {
            inner.append((lastRowid != null ? " AND " : " WHERE ")).append(timeCond);
        }
        inner.append(" ORDER BY ROWID");

        return "SELECT " + columnList + ", ROWID row_id__ FROM (" + inner + ") WHERE ROWNUM <= " + limit;
    }

    /**
     * v3.31：时间列游标读取（大表提速核心，仅 Oracle/达梦）。任务配置了时间窗口(timeField 非空)且
     * 时间列有索引时，以 (timeCol, ROWID) 作复合游标：ORDER BY timeCol, ROWID 走索引范围扫描，
     * 只读时间窗口内的行——避免 ROWID 游标在数亿行大表上"ROWID>? + 时间条件"被迫全表物理扫描。
     * 断点位点 = "TS|<epochMillis>|<rowid>"（见 readBatch），恢复时绑定 (lastTs, lastTs, lastRowid)。
     * 结果集额外返回两列：time_val__（末行时间值）与 row_id__（末行 ROWID，作同时间戳 tie-breaker）。
     *
     * @param context    迁移上下文（须含非空 timeField）
     * @param lastCursor 上一批位点（null=首批；"TS|ts|rowid" 格式）
     */
    private String buildTimeCursorReadSQL(MigrationContext context, Object lastCursor) {
        String timeCol = quoteIdentifier(context.getTimeField(), context.getSrcDbType());
        List<String> columns = new ArrayList<>();
        for (MigrationContext.ColumnMapping mapping : context.getColumnMappings()) {
            columns.add(quoteIdentifier(mapping.getSrcColumnName(), context.getSrcDbType()));
        }
        String columnList = String.join(", ", columns);
        int limit = Math.max(context.effectiveReadBatchSize(), 1);

        // 时间窗口条件（与 buildTimeCondition 同口径：timeField >= timeStart AND timeField <= timeEnd）
        String windowCond = buildTimeCondition(context);

        // v3.31：索引提示——强制走已探测到的时间列索引（LOCAL/全局均可），
        // 避免 Oracle 对分区表仍选全表扫描（12M+ 行、耗时数百秒）
        String idxName = context.getTimeCursorIndexName();
        String indexHint = (idxName != null && !idxName.isEmpty())
                ? "/*+ INDEX(t " + idxName + ") */ " : "";

        StringBuilder inner = new StringBuilder("SELECT ");
        inner.append(hint()).append(indexHint);
        inner.append(columnList).append(", ").append(timeCol).append(" time_val__, ROWID row_id__ FROM ");
        inner.append(quoteTable(context.getSrcSchema(), context.getSrcTable(), context.getSrcDbType())).append(" t");

        List<String> conds = new ArrayList<>();
        if (!windowCond.isEmpty()) conds.add(windowCond);
        if (context.getWhereCondition() != null && !context.getWhereCondition().isEmpty()) {
            conds.add("(" + context.getWhereCondition() + ")");
        }
        // v3.31.3：时间游标读集必须排除 NULL 时间行——断点位点依赖 (timeCol, ROWID) 有序性，
        // 末行时间为 NULL 时无法构造 "TS|ts|rowid" 断点（历史实现会静默退化为纯 ROWID 断点，
        // 下一批回退 ROWID 全表扫描，且与 countTotalRows 口径不一致触发完成校验误报）。
        // 时间窗口(>=start AND <=end)天然排除 NULL；此处保证仅配置字段无边界时口径一致。
        conds.add(timeCol + " IS NOT NULL");
        if (lastCursor != null) {
            // v3.31.1：游标条件改为 access 谓词（timeCol >= ? 作为索引范围扫描起点）：
            // 原 OR 写法 (timeCol > ? OR (timeCol = ? AND ROWID > ?)) 是 filter 谓词，
            // 深分页时优化器从时间窗口起点重新扫描全部已读行再过滤（数千万行每批重扫，
            // 越到后面越慢，实测窗口尾部单批 ORA-01013 超时）。
            // 改为：timeCol >= ?（access，索引直接跳到游标时间戳）+ NOT(timeCol = ? AND ROWID <= ?)
            // （filter，仅排除同时间戳已读行），扫描范围 = 游标 → 窗口尾，稳定 O(batch)。
            // 去掉 ORDER BY：LOCAL/全局时间索引扫描天然按 (timeCol, ROWID) 有序，无需排序；
            // 保留 ORDER BY 会让优化器做全量 SORT ORDER BY（TempSpc GB 级，单批数十秒）。
            conds.add(timeCol + " >= ? AND NOT (" + timeCol + " = ? AND ROWID <= ?)");
        }
        if (!conds.isEmpty()) inner.append(" WHERE ").append(String.join(" AND ", conds));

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
                values[i] = restoreTypedValue(parts[i], lookupPkJdbcType(context, i));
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
            ps.setObject(i + 1, values[i]);
        }
    }

    private static boolean requiresExpandedCompositeCursor(String dbType) {
        return "ORACLE".equalsIgnoreCase(dbType)
                || "DAMENG".equalsIgnoreCase(dbType)
                || "SQLSERVER".equalsIgnoreCase(dbType);
    }

    private static boolean isSqlServerSource(MigrationContext context) {
        return context != null && "SQLSERVER".equalsIgnoreCase(context.getSrcDbType());
    }

    /**
     * 按源表元数据查询第 i 个主键列的 JDBC 类型码（用于断点字符串的类型感知还原）。
     * 找不到列定义时返回 Types.OTHER，由 restoreTypedValue 回退到字符串/数字启发式。
     *
     * @param context 迁移上下文（含源表元数据与主键列名列表）
     * @param index   主键列下标
     * @return JDBC 类型码（java.sql.Types）
     */
    private int lookupPkJdbcType(MigrationContext context, int index) {
        try {
            List<String> pkCols = context.getPrimaryKeyColumns();
            if (pkCols == null || index >= pkCols.size() || context.getSourceTableMeta() == null
                    || context.getSourceTableMeta().getColumns() == null) {
                return java.sql.Types.OTHER;
            }
            String target = pkCols.get(index);
            for (com.sqlmanager.engine.metadata.model.ColumnMeta col : context.getSourceTableMeta().getColumns()) {
                if (col.getColumnName() != null && col.getColumnName().equalsIgnoreCase(target)
                        && col.getJdbcType() != null) {
                    return col.getJdbcType();
                }
            }
        } catch (Exception e) {
            log.debug("主键列类型查找失败，回退启发式还原: {}", e.getMessage());
        }
        return java.sql.Types.OTHER;
    }

    /**
     * 类型感知的断点标量还原：
     * - 日期/时间类列：解析回 java.sql.Timestamp（兼容 Timestamp.toString 的 .0 毫秒格式）；
     * - 整数类列：还原为 Long；定点/浮点类列：还原为 BigDecimal；
     * - 布尔类列：还原为 Boolean；其他：保持字符串（由驱动/数据库决定，比错误转换安全）。
     * 解析失败一律回退原字符串，保证不因还原逻辑二次破坏位点。
     *
     * @param value    序列化片段（空串表示原值为 null）
     * @param jdbcType 该主键列的 JDBC 类型码
     * @return 还原后的 Java 对象
     */
    private Object restoreTypedValue(String value, int jdbcType) {
        if (value == null || value.isEmpty()) {
            return null; // 序列化时空值以空串存储，还原为 null 保持语义一致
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

    /**
     * 解析无主键降级游标（已读偏移量）；兼容断点恢复场景下的字符串形式
     *
     * @param lastPkValue 位点值（Number/数字字符串/其他）
     * @return 已读偏移量，无法解析时返回 0（从头读取，安全优先）
     */
    private long parseOffset(Object lastPkValue) {
        if (lastPkValue instanceof Number) {
            return ((Number) lastPkValue).longValue();
        }
        if (lastPkValue instanceof String) {
            try {
                return Long.parseLong((String) lastPkValue);
            } catch (NumberFormatException ignored) {
                // 非数字位点无法恢复偏移，安全起见从头读取
                return 0L;
            }
        }
        return 0L;
    }

    private String quoteTable(String schema, String table, String dbType) {
        return SqlDialectUtil.quoteTableName(schema, table, dbType);
    }

    private String quoteIdentifier(String name, String dbType) {
        return SqlDialectUtil.quoteIdentifier(name, dbType);
    }

    /** v3.18：是否为 Oracle/达梦（支持 ROWID 游标的源库方言） */
    private boolean isOracleFamilySource(MigrationContext context) {
        String d = context.getSrcDbType() != null ? context.getSrcDbType().toUpperCase() : "";
        return "ORACLE".equals(d) || "DAMENG".equals(d);
    }

    /** v3.18：是否旧版无主键 OFFSET 数字位点（纯数字字符串），是则继续走 OFFSET 而非 ROWID，兼容断点 */
    private boolean isLegacyNumericOffset(Object v) {
        return v instanceof Number || (v != null && v.toString().matches("\\d+"));
    }

    /**
     * v3.19 单大表表内分片并行读：求数字单列主键 min/max 以均分红片区间。
     * 仅当主键为数字（可安全均分）且窗口/自定义条件可叠加时返回 [min,max]；否则返回 null（不启用分片）。
     */
    public long[] readPkMinMax(Connection conn, MigrationContext context, String pkCol) throws SQLException {
        String table = quoteTable(context.getSrcSchema(), context.getSrcTable(), context.getSrcDbType());
        StringBuilder sql = new StringBuilder("SELECT MIN(").append(pkCol).append("), MAX(").append(pkCol).append(") FROM ").append(table);
        String where = context.getWhereCondition();
        String timeCond = buildTimeCondition(context);
        boolean hasWhere = where != null && !where.isEmpty();
        if (hasWhere) sql.append(" WHERE ").append(where);
        if (!timeCond.isEmpty()) sql.append(hasWhere ? " AND " : " WHERE ").append(timeCond);
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql.toString())) {
            if (rs.next()) {
                long min = rs.getLong(1); boolean minNull = rs.wasNull();
                long max = rs.getLong(2); boolean maxNull = rs.wasNull();
                if (minNull || maxNull) return null;
                return new long[]{min, max};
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
        if (context.getWhereCondition() != null && !context.getWhereCondition().isEmpty()) {
            conditions.add("(" + context.getWhereCondition() + ")");
        }
        String timeCond = buildTimeCondition(context);
        if (!timeCond.isEmpty()) conditions.add(timeCond);

        StringBuilder inner = new StringBuilder("SELECT ").append(columnList)
                .append(" FROM ").append(quoteTable(context.getSrcSchema(), context.getSrcTable(), context.getSrcDbType()));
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
                    for (int i = 0; i < columnCount; i++) row[i] = rs.getObject(i + 1);
                    rows.add(row);
                    newLastPk = rs.getObject(pkCols.get(0));
                }
            }
        }
        boolean hasMore = rows.size() >= context.effectiveReadBatchSize();
        // v3.19：BatchResult 生成构造为 (rows, lastPk, hasMore)
        return new BatchResult(rows, rows.isEmpty() ? lastPk : newLastPk, hasMore);
    }

    /**
     * v3.19 构建时间范围过滤条件（结构化、安全）：时间列名须为合法标识符（仅字母/数字/下划线/$，防注入），
     * timeStart/timeEnd 转义单引号后作为字面值内联（与现有 whereCondition 的内联策略一致）。
     * 返回 "(timeField >= 'start' AND timeField <= 'end')"；无时间窗口或列名非法时返回空串。
     * 兼容 DATE/TIMESTAMP/排序字符串等类型列；与主键游标/ROWID 游标/OFFSET 的 WHERE 以 AND 叠加，不改变游标语义。
     */
    private String buildTimeCondition(MigrationContext context) {
        // v3.23：委托统一方言工具（与行数预统计共用同一时间条件构建，避免口径漂移）
        return SqlDialectUtil.buildTimeRangeCondition(
                context.getTimeField(), context.getTimeStart(), context.getTimeEnd(), context.getSrcDbType());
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

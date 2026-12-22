package com.sqlmanager.engine.validation;

import com.sqlmanager.common.dialect.DatabaseDialectFamily;
import com.sqlmanager.common.dialect.DatabaseProductRegistry;
import com.sqlmanager.common.util.JdbcTemporalValues;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 抽样字段校验器
 *
 * 核心思路（参考金仓三层校验 + 腾讯云 DTS 数据校验）：
 * 1. 从已限定源范围按主键顺序读取前 N 条记录（不是随机抽样或全表字段哈希）
 * 2. 每批最多 200 个参数，在目标库按主键匹配并返回批内序号
 * 3. 逐字段对比值是否一致（NULL 安全比较）
 *
 * 抽样策略：
 * - 稳定抽样：按主键顺序读取前 N 行（跨库可复现，避免依赖 RAND/RANDOM 方言）
 * - 边界抽样：可在后续按主键范围扩展
 *
 * 注意：
 * - Java 侧执行 NULL 安全比较，不改变数据库中的原值
 * - 数值类型比较时考虑精度差异（如 DECIMAL vs FLOAT）
 * - 不承诺任意驱动私有时间/LOB 类型之间的等价比较；服务入口限制未支持类型
 */
@Slf4j
@Component
public class SamplingValidator implements ValidationExecutor {

    private static final int MAX_BATCH_KEYS = 200;

    @Override
    public int getCheckType() {
        return 3;
    }

    @Override
    public ValidationResult validate(ValidationContext context) {
        long start = System.currentTimeMillis();
        int sampleSize = context.getSampleSize() > 0 ? context.getSampleSize() : 100;
        long diffCount = 0;
        List<String> diffDetails = new ArrayList<>();
        context.getDetails().clear();
        context.setDetailsTruncated(false);
        long sampledRows = 0;

        try {
            if (context.getPrimaryKeyColumns() == null || context.getPrimaryKeyColumns().size() != 1) {
                return failedResult(context, start, "validation.unsupportedPrimaryKey");
            }
            String pkCol = context.getPrimaryKeyColumns().get(0);
            String srcTable = physicalTable(context.getSrcSchema(), context.getSrcTable(), context.getSrcDbType());
            String destTable = physicalTable(context.getDestSchema(), context.getDestTable(), context.getDestDbType());
            String destPk = physicalName(targetKey(context), context.getDestDbType());
            int batchSize = Math.min(MAX_BATCH_KEYS, PrimaryKeyHashValidator.inParameterLimit(context.getDestDbType()));

            // 获取源端总行数
            long srcCount = getCount(context.getSourceConnection(), srcTable, context.getSourcePredicate());
            long destCount = getCount(context.getTargetConnection(), destTable, null);

            // 使用 JDBC setMaxRows 限制结果集。与 LIMIT/OFFSET 相比，这对 Oracle、达梦、
            // SQL Server、MySQL 和 PostgreSQL 都由各自 JDBC 驱动适配，且排序结果可复现。
            String sampleSql = String.format(
                    "SELECT * FROM %s%s ORDER BY %s",
                    srcTable, ValidationQueryScope.where(context.getSourcePredicate()), physicalName(pkCol, context.getSrcDbType()));

            try (Statement srcStmt = context.getSourceConnection().createStatement()) {
                srcStmt.setMaxRows(sampleSize);
                try (ResultSet srcRs = srcStmt.executeQuery(sampleSql)) {
                    ResultSetMetaData metadata = srcRs.getMetaData();
                    String[] columns = new String[metadata.getColumnCount()];
                    String[] types = new String[columns.length];
                    int keyIndex = 0;
                    for (int i = 0; i < columns.length; i++) {
                        columns[i] = metadata.getColumnName(i + 1);
                        if (pkCol.equals(columns[i])) keyIndex = i + 1;
                        types[i] = metadata.getColumnTypeName(i + 1);
                    }
                    if (keyIndex == 0) keyIndex = srcRs.findColumn(pkCol);
                    List<SampleRow> batch = new ArrayList<>(batchSize);
                    while (sampledRows < sampleSize && srcRs.next()) {
                        // 主键绑定仍使用原始 JDBC 对象；时间列比较另走统一的时区处理。
                        SampleRow row = new SampleRow(srcRs.getObject(keyIndex), columns.length);
                        for (int i = 0; i < columns.length; i++) {
                            row.values[i] = JdbcTemporalValues.read(srcRs, i + 1, context.getSrcDbType(), types[i]);
                        }
                        batch.add(row);
                        sampledRows++;
                        if (batch.size() == batchSize) {
                            diffCount += compareBatch(context, destTable, destPk, columns, batch, diffDetails);
                            batch.clear();
                        }
                    }
                    if (!batch.isEmpty()) {
                        diffCount += compareBatch(context, destTable, destPk, columns, batch, diffDetails);
                    }
                }
            }

            long duration = System.currentTimeMillis() - start;
            if (srcCount != destCount) {
                ValidationDetails.add(context, "ROW_COUNT_MISMATCH", null, null, srcCount, destCount);
                if (diffCount == 0) diffCount = Math.abs(srcCount - destCount);
            }
            int result = (diffCount == 0 && srcCount == destCount) ? 1 : 2;

            log.info("抽样校验完成: taskId={}, 抽样{}条, 差异{}处, 耗时{}ms",
                    context.getTaskId(), sampledRows, diffCount, duration);

            return ValidationResult.builder()
                    .checkType(3)
                    .srcCount(srcCount)
                    .destCount(destCount)
                    .diffCount(diffCount)
                    .diffDetail(diffDetails.isEmpty() ? null : String.join("\n", diffDetails))
                    .result(result)
                    .durationMs(duration)
                    .details(new ArrayList<>(context.getDetails()))
                    .detailsTruncated(context.isDetailsTruncated())
                    .sampledRows(sampledRows)
                    .build();

        } catch (Exception e) {
            log.error("抽样校验失败: taskId={}", context.getTaskId(), e);
            return failedResult(context, start, "validation.executionFailed");
        }
    }

    // 已检索的物理对象不能套用迁移建表时的大小写折叠或去引号规则。
    private static String physicalTable(String schema, String table, String dbType) {
        String name = physicalName(table, dbType);
        return schema == null || schema.isEmpty() ? name : physicalName(schema, dbType) + "." + name;
    }

    private static String physicalName(String name, String dbType) {
        switch (DatabaseProductRegistry.familyOf(dbType)) {
            case MYSQL: return "`" + name.replace("`", "``") + "`";
            case SQLSERVER: return "[" + name.replace("]", "]]") + "]";
            default: return "\"" + name.replace("\"", "\"\"") + "\"";
        }
    }

    private static String targetKey(ValidationContext context) {
        return context.getDestPrimaryKeyColumn() == null
                ? context.getPrimaryKeyColumns().get(0) : context.getDestPrimaryKeyColumn();
    }

    private static final class SampleRow {
        final Object key;
        final Object[] values;

        SampleRow(Object key, int columnCount) {
            this.key = key;
            this.values = new Object[columnCount];
        }
    }

    private long compareBatch(ValidationContext context, String table, String pk, String[] columns,
                              List<SampleRow> batch, List<String> diffDetails) throws SQLException {
        Object[][] matches = new Object[batch.size()][];
        try (PreparedStatement statement = context.getTargetConnection().prepareStatement(
                lookupSql(table, pk, context.getDestDbType(), batch))) {
            for (int i = 0; i < batch.size(); i++) statement.setObject(i + 1, batch.get(i).key);
            try (ResultSet rows = statement.executeQuery()) {
                ResultSetMetaData metadata = rows.getMetaData();
                int ordinalColumn = metadata.getColumnCount();
                int[] indexes = null;
                String[] types = new String[columns.length];
                while (rows.next()) {
                    int ordinal = rows.getInt(ordinalColumn);
                    if (rows.wasNull() || ordinal < 0 || ordinal >= batch.size()) {
                        throw new SQLException("Invalid sampling row ordinal");
                    }
                    // 旧点查只比较第一条命中。目标列的顺序可能与源端不同。
                    if (matches[ordinal] != null) continue;
                    if (indexes == null) {
                        String[] targets = new String[ordinalColumn - 1];
                        for (int i = 0; i < targets.length; i++) targets[i] = metadata.getColumnName(i + 1);
                        indexes = targetColumnIndexes(context, columns, targets);
                        for (int i = 0; i < columns.length; i++) types[i] = metadata.getColumnTypeName(indexes[i] + 1);
                    }
                    Object[] values = new Object[columns.length];
                    for (int i = 0; i < columns.length; i++) {
                        values[i] = JdbcTemporalValues.read(rows, indexes[i] + 1, context.getDestDbType(), types[i]);
                    }
                    matches[ordinal] = values;
                }
            }
        }

        // 查询返回顺序不受保证；差异截断仍按源主键、源列顺序进行。
        long differences = 0;
        for (int i = 0; i < batch.size(); i++) {
            if (Thread.currentThread().isInterrupted()) throw new SQLTimeoutException("validation.cancelled");
            SampleRow source = batch.get(i);
            if (matches[i] == null) {
                differences++;
                ValidationDetails.add(context, "MISSING_TARGET_ROW", source.key, null, source.key, null);
                if (diffDetails.size() < ValidationDetails.LIMIT) {
                    diffDetails.add(String.format("PK=%s, 目标端缺失记录", source.key));
                }
                continue;
            }
            for (int j = 0; j < columns.length; j++) {
                Object src = source.values[j];
                Object dest = matches[i][j];
                if (!equalsNullSafe(src, dest)) {
                    differences++;
                    ValidationDetails.add(context, "FIELD_MISMATCH", source.key, columns[j], src, dest);
                    if (diffDetails.size() < ValidationDetails.LIMIT) {
                        diffDetails.add(String.format("PK=%s, 列=%s, 源值=%s, 目标值=%s", source.key, columns[j], src, dest));
                    }
                }
            }
        }
        return differences;
    }

    /**
     * 每批一次往返，由目标数据库按原 pk = ? 判等并带回批内序号。不能把 IN 结果
     * 直接放入 Java 主键 Map：驱动返回类型可能不同，目标排序规则也可能让多个源键
     * 命中同一行。仅序号是本地生成的整数，主键一律参数绑定；序号置于末列不遮蔽业务列。
     */
    private String lookupSql(String table, String pk, String dbType, List<SampleRow> batch) {
        DatabaseDialectFamily family = DatabaseProductRegistry.familyOf(dbType);
        int size = batch.size();
        StringBuilder sql = new StringBuilder();
        if (size > 1 && family != DatabaseDialectFamily.ANSI && batch.stream().allMatch(row -> isIntegerKey(row.key))) {
            sql.append("SELECT t.*, k.sample_pos FROM ").append(table).append(" t JOIN (");
            if (family == DatabaseDialectFamily.POSTGRESQL || family == DatabaseDialectFamily.SQLSERVER) {
                sql.append("VALUES ");
                for (int i = 0; i < size; i++) {
                    if (i > 0) sql.append(", ");
                    sql.append('(').append(i).append(", ?)");
                }
                sql.append(") k(sample_pos, sample_key)");
            } else {
                // Oracle 及旧版 MySQL 不支持 FROM (VALUES ...)。显式整数类型避免驱动猜成字符串。
                for (int i = 0; i < size; i++) {
                    if (i > 0) sql.append(" UNION ALL ");
                    sql.append("SELECT ").append(i).append(" sample_pos, CAST(? AS DECIMAL(38,0)) sample_key");
                    if (family == DatabaseDialectFamily.ORACLE) sql.append(" FROM DUAL");
                }
                sql.append(") k");
            }
            return sql.append(" ON t.").append(pk).append(" = k.sample_key").toString();
        }
        // 文本、二进制、时间等不放入强制同型的派生键表，保留逐参数判等，仍仅一次 JDBC 执行。
        for (int i = 0; i < size; i++) {
            if (i > 0) sql.append(" UNION ALL ");
            sql.append("SELECT t.*, ").append(i).append(" FROM ").append(table).append(" t WHERE t.").append(pk).append(" = ?");
        }
        return sql.toString();
    }

    private boolean isIntegerKey(Object key) {
        if (key instanceof Integer || key instanceof Long || key instanceof Short || key instanceof Byte) return true;
        // Oracle NUMBER 主键经常以 BigDecimal 返回；不舍入、不溢出，更不能截断小数。
        return key instanceof BigDecimal && ((BigDecimal) key).scale() == 0 && ((BigDecimal) key).precision() <= 38;
    }

    /**
     * NULL 安全的值比较
     */
    private boolean equalsNullSafe(Object src, Object dest) {
        if (src == null && dest == null) return true;
        if (src == null || dest == null) return false;

        if (src instanceof byte[] && dest instanceof byte[]) {
            return Arrays.equals((byte[]) src, (byte[]) dest);
        }

        // 默认严格比较字符串。VARCHAR 的前导或尾随空格可能是业务数据的一部分；
        // 未掌握源/目标两端均为 CHAR 的元数据时，不能擅自 trim 后掩盖差异。
        if (src instanceof String && dest instanceof String) {
            return src.equals(dest);
        }

        // 数值比较：转为 BigDecimal 避免精度问题
        if (src instanceof Number && dest instanceof Number) {
            return new BigDecimal(src.toString()).compareTo(new BigDecimal(dest.toString())) == 0;
        }

        Object sourceTemporal = normalizeTemporal(src);
        Object targetTemporal = normalizeTemporal(dest);
        if (sourceTemporal instanceof java.time.OffsetDateTime
                && targetTemporal instanceof java.time.OffsetDateTime) {
            return ((java.time.OffsetDateTime) sourceTemporal).toInstant()
                    .equals(((java.time.OffsetDateTime) targetTemporal).toInstant());
        }
        return utcCalendar(sourceTemporal).equals(utcCalendar(targetTemporal));
    }

    /**
     * 元数据预检与 JDBC 取值共用的零基列映射。优先用目标主键原名和精确列名；
     * 跨库名称只有大小写差异时仅允许唯一匹配，不能依赖可能忽略大小写的 JDBC 标签查找。
     */
    public static int[] targetColumnIndexes(ValidationContext context, String[] columns, String[] targets) {
        Map<String, Integer> exact = new HashMap<>();
        Map<String, Integer> insensitive = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (int i = 0; i < targets.length; i++) {
            exact.merge(targets[i], i, (left, right) -> -1);
            insensitive.merge(targets[i], i, (left, right) -> -1);
        }
        int[] indexes = new int[columns.length];
        boolean[] used = new boolean[targets.length];
        String sourceKey = context.getPrimaryKeyColumns().get(0);
        for (int i = 0; i < columns.length; i++) {
            String name = sourceKey.equals(columns[i]) ? targetKey(context) : columns[i];
            Integer index = exact.get(name);
            if (index == null) index = insensitive.get(name);
            if (index == null || index < 0 || used[index]) {
                throw new ValidationScopeException("validation.unsupportedColumns");
            }
            indexes[i] = index;
            used[index] = true;
        }
        return indexes;
    }

    private Object normalizeTemporal(Object value) {
        if (value instanceof java.sql.Timestamp) return ((java.sql.Timestamp) value).toLocalDateTime();
        if (value instanceof java.sql.Date) return ((java.sql.Date) value).toLocalDate();
        if (value instanceof java.sql.Time) return ((java.sql.Time) value).toLocalTime();
        return value;
    }

    private Object utcCalendar(Object value) {
        if (value instanceof java.time.OffsetDateTime) {
            return ((java.time.OffsetDateTime) value).withOffsetSameInstant(java.time.ZoneOffset.UTC)
                    .toLocalDateTime();
        }
        return value;
    }

    private long getCount(java.sql.Connection conn, String table, String predicate) throws Exception {
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM " + table + ValidationQueryScope.where(predicate))) {
            if (!rs.next()) throw new java.sql.SQLException("COUNT returned no row");
            long count = rs.getLong(1);
            if (rs.wasNull() || count < 0) throw new java.sql.SQLException("COUNT returned an invalid value");
            return count;
        }
    }

    private ValidationResult failedResult(ValidationContext context, long start, String detail) {
        return ValidationResult.builder()
                .checkType(getCheckType())
                .result(3)
                .errorKey(detail)
                .durationMs(System.currentTimeMillis() - start)
                .build();
    }
}

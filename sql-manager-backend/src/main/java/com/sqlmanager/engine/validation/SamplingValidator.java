package com.sqlmanager.engine.validation;

import com.sqlmanager.common.util.SqlDialectUtil;
import com.sqlmanager.common.util.JdbcTemporalValues;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 抽样字段校验器
 *
 * 核心思路（参考金仓三层校验 + 腾讯云 DTS 数据校验）：
 * 1. 从已限定源范围按主键顺序读取前 N 条记录（不是随机抽样或全表字段哈希）
 * 2. 根据主键在目标表中查找对应记录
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
            String srcTable = SqlDialectUtil.quoteTableName(context.getSrcSchema(), context.getSrcTable(), context.getSrcDbType());
            String destTable = SqlDialectUtil.quoteTableName(context.getDestSchema(), context.getDestTable(), context.getDestDbType());

            // 获取源端总行数
            long srcCount = getCount(context.getSourceConnection(), srcTable, context.getSourcePredicate());
            long destCount = getCount(context.getTargetConnection(), destTable, null);

            // 使用 JDBC setMaxRows 限制结果集。与 LIMIT/OFFSET 相比，这对 Oracle、达梦、
            // SQL Server、MySQL 和 PostgreSQL 都由各自 JDBC 驱动适配，且排序结果可复现。
            String sampleSql = String.format(
                    "SELECT * FROM %s%s ORDER BY %s",
                    srcTable, ValidationQueryScope.where(context.getSourcePredicate()), SqlDialectUtil.quoteIdentifier(pkCol, context.getSrcDbType()));

            try (Statement srcStmt = context.getSourceConnection().createStatement()) {
                srcStmt.setMaxRows(sampleSize);
                try (ResultSet srcRs = srcStmt.executeQuery(sampleSql)) {

                    ResultSetMetaData metaData = srcRs.getMetaData();
                    int columnCount = metaData.getColumnCount();

                    while (srcRs.next()) {
                        sampledRows++;
                        // 获取主键值
                        Object pkValue = srcRs.getObject(pkCol);

                        // 主键值必须作为参数绑定：既兼容含单引号/二进制主键，也不能将源数据解释为 SQL。
                        String destSql = String.format(
                                "SELECT * FROM %s WHERE %s = ?",
                                destTable, SqlDialectUtil.quoteIdentifier(pkCol, context.getDestDbType()));

                        boolean found = false;
                        try (PreparedStatement destStmt = context.getTargetConnection().prepareStatement(destSql)) {
                            destStmt.setObject(1, pkValue);
                            try (ResultSet destRs = destStmt.executeQuery()) {

                                if (destRs.next()) {
                                    found = true;
                                    // 逐字段比对
                                    for (int i = 1; i <= columnCount; i++) {
                                        String colName = metaData.getColumnName(i);
                                        Object srcVal = JdbcTemporalValues.read(srcRs, i,
                                                context.getSrcDbType(), metaData.getColumnTypeName(i));
                                        Object destVal = readTargetValue(destRs, colName, context.getDestDbType());

                                        if (!equalsNullSafe(srcVal, destVal)) {
                                            diffCount++;
                                            ValidationDetails.add(context, "FIELD_MISMATCH", pkValue, colName, srcVal, destVal);
                                            if (diffDetails.size() < ValidationDetails.LIMIT) diffDetails.add(String.format(
                                                    "PK=%s, 列=%s, 源值=%s, 目标值=%s",
                                                    pkValue, colName, srcVal, destVal));
                                        }
                                    }
                                }
                            }
                        }

                        if (!found) {
                            diffCount++;
                            ValidationDetails.add(context, "MISSING_TARGET_ROW", pkValue, null, pkValue, null);
                            if (diffDetails.size() < ValidationDetails.LIMIT) diffDetails.add(String.format("PK=%s, 目标端缺失记录", pkValue));
                        }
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
                    context.getTaskId(), sampleSize, diffCount, duration);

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
            return new java.math.BigDecimal(src.toString())
                    .compareTo(new java.math.BigDecimal(dest.toString())) == 0;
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

    private Object readTargetValue(ResultSet rows, String column, String dbType) throws java.sql.SQLException {
        if ("MYSQL".equalsIgnoreCase(dbType)) {
            ResultSetMetaData metadata = rows.getMetaData();
            if (metadata != null) {
                int index = rows.findColumn(column);
                return JdbcTemporalValues.read(rows, index, dbType, metadata.getColumnTypeName(index));
            }
        }
        return rows.getObject(column);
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

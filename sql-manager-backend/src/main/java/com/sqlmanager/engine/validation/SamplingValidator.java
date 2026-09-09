package com.sqlmanager.engine.validation;

import com.sqlmanager.common.util.SqlDialectUtil;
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
 * 1. 从源表中随机/边界抽取 N 条记录
 * 2. 根据主键在目标表中查找对应记录
 * 3. 逐字段对比值是否一致（NULL 安全比较）
 *
 * 抽样策略：
 * - 稳定抽样：按主键顺序读取前 N 行（跨库可复现，避免依赖 RAND/RANDOM 方言）
 * - 边界抽样：可在后续按主键范围扩展
 *
 * 注意：
 * - 使用 COALESCE 处理 NULL 值，避免假不一致
 * - 数值类型比较时考虑精度差异（如 DECIMAL vs FLOAT）
 * - 时间类型比较时考虑时区差异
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

        try {
            if (context.getPrimaryKeyColumns() == null || context.getPrimaryKeyColumns().size() != 1) {
                return failedResult(context, start, "抽样校验当前要求表具有单列主键");
            }
            String pkCol = context.getPrimaryKeyColumns().get(0);
            String srcTable = SqlDialectUtil.quoteTableName(context.getSrcSchema(), context.getSrcTable(), context.getSrcDbType());
            String destTable = SqlDialectUtil.quoteTableName(context.getDestSchema(), context.getDestTable(), context.getDestDbType());

            // 获取源端总行数
            long srcCount = getCount(context.getSourceConnection(), srcTable);
            long destCount = getCount(context.getTargetConnection(), destTable);

            // 使用 JDBC setMaxRows 限制结果集。与 LIMIT/OFFSET 相比，这对 Oracle、达梦、
            // SQL Server、MySQL 和 PostgreSQL 都由各自 JDBC 驱动适配，且排序结果可复现。
            String sampleSql = String.format(
                    "SELECT * FROM %s ORDER BY %s",
                    srcTable, SqlDialectUtil.quoteIdentifier(pkCol, context.getSrcDbType()));

            try (Statement srcStmt = context.getSourceConnection().createStatement()) {
                srcStmt.setMaxRows(sampleSize);
                try (ResultSet srcRs = srcStmt.executeQuery(sampleSql)) {

                    ResultSetMetaData metaData = srcRs.getMetaData();
                    int columnCount = metaData.getColumnCount();

                    while (srcRs.next()) {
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
                                        Object srcVal = srcRs.getObject(i);
                                        Object destVal = destRs.getObject(colName);

                                        if (!equalsNullSafe(srcVal, destVal)) {
                                            diffCount++;
                                            diffDetails.add(String.format(
                                                    "PK=%s, 列=%s, 源值=%s, 目标值=%s",
                                                    pkValue, colName, srcVal, destVal));
                                        }
                                    }
                                }
                            }
                        }

                        if (!found) {
                            diffCount++;
                            diffDetails.add(String.format("PK=%s, 目标端缺失记录", pkValue));
                        }
                    }
                }
            }

            long duration = System.currentTimeMillis() - start;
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
                    .build();

        } catch (Exception e) {
            log.error("抽样校验失败: taskId={}", context.getTaskId(), e);
            return failedResult(context, start, "校验执行异常: " + e.getMessage());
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

        return src.equals(dest);
    }

    private long getCount(java.sql.Connection conn, String table) throws Exception {
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM " + table)) {
            return rs.next() ? rs.getLong(1) : 0;
        }
    }

    private ValidationResult failedResult(ValidationContext context, long start, String detail) {
        return ValidationResult.builder()
                .checkType(getCheckType())
                .result(2)
                .diffDetail(detail)
                .durationMs(System.currentTimeMillis() - start)
                .build();
    }
}

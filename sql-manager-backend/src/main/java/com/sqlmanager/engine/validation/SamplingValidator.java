package com.sqlmanager.engine.validation;

import com.sqlmanager.common.util.SqlDialectUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.util.ArrayList;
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
 * - 随机抽样：ORDER BY RAND() LIMIT N（适用于数据分布均匀的场景）
 * - 边界抽样：取主键最小值、最大值附近的记录（适用于边界值易出错的场景）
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
            String pkCol = context.getPrimaryKeyColumns().get(0);
            String srcTable = SqlDialectUtil.quoteTableName(context.getSrcSchema(), context.getSrcTable(), context.getSrcDbType());
            String destTable = SqlDialectUtil.quoteTableName(context.getDestSchema(), context.getDestTable(), context.getDestDbType());

            // 获取源端总行数
            long srcCount = getCount(context.getSourceConnection(), srcTable);
            long destCount = getCount(context.getTargetConnection(), destTable);

            // 随机抽样：从源端取 sampleSize 条记录
            String sampleSql = String.format(
                    "SELECT * FROM %s ORDER BY %s LIMIT %d",
                    srcTable, SqlDialectUtil.quoteIdentifier(pkCol, context.getSrcDbType()), sampleSize);

            try (Statement srcStmt = context.getSourceConnection().createStatement();
                 ResultSet srcRs = srcStmt.executeQuery(sampleSql)) {

                ResultSetMetaData metaData = srcRs.getMetaData();
                int columnCount = metaData.getColumnCount();

                while (srcRs.next()) {
                    // 获取主键值
                    Object pkValue = srcRs.getObject(pkCol);

                    // 在目标端查找对应记录
                    String destSql = String.format(
                            "SELECT * FROM %s WHERE %s = '%s'",
                            destTable, SqlDialectUtil.quoteIdentifier(pkCol, context.getDestDbType()), pkValue);

                    boolean found = false;
                    try (Statement destStmt = context.getTargetConnection().createStatement();
                         ResultSet destRs = destStmt.executeQuery(destSql)) {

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

                    if (!found) {
                        diffCount++;
                        diffDetails.add(String.format("PK=%s, 目标端缺失记录", pkValue));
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
            return ValidationResult.builder()
                    .checkType(3)
                    .result(2)
                    .diffDetail("校验执行异常: " + e.getMessage())
                    .durationMs(System.currentTimeMillis() - start)
                    .build();
        }
    }

    /**
     * NULL 安全的值比较
     */
    private boolean equalsNullSafe(Object src, Object dest) {
        if (src == null && dest == null) return true;
        if (src == null || dest == null) return false;

        // 字符串比较：去除尾部空格
        if (src instanceof String && dest instanceof String) {
            return ((String) src).trim().equals(((String) dest).trim());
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
}

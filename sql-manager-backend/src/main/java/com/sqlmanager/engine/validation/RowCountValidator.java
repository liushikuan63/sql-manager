package com.sqlmanager.engine.validation;

import com.sqlmanager.common.util.SqlDialectUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 行数比对校验器
 * 
 * 最基础的数据校验方式：对比源/目标表的 COUNT(*) 是否一致。
 * 
 * 优点：速度快，开销极小
 * 缺点：只能发现行数差异，无法发现内容差异（如类型转换丢失精度）
 * 
 * 适用场景：快速验证迁移是否完整
 */
@Slf4j
@Component
public class RowCountValidator implements ValidationExecutor {

    @Override
    public int getCheckType() {
        return 1;
    }

    @Override
    public ValidationResult validate(ValidationContext context) {
        long start = System.currentTimeMillis();
        long srcCount = 0;
        long destCount = 0;

        try {
            // 查询源端行数
            String srcSql = "SELECT COUNT(*) FROM " + SqlDialectUtil.quoteTableName(context.getSrcSchema(), context.getSrcTable(), context.getSrcDbType());
            try (Statement stmt = context.getSourceConnection().createStatement();
                 ResultSet rs = stmt.executeQuery(srcSql)) {
                if (rs.next()) {
                    srcCount = rs.getLong(1);
                }
            }

            // 查询目标端行数
            String destSql = "SELECT COUNT(*) FROM " + SqlDialectUtil.quoteTableName(context.getDestSchema(), context.getDestTable(), context.getDestDbType());
            try (Statement stmt = context.getTargetConnection().createStatement();
                 ResultSet rs = stmt.executeQuery(destSql)) {
                if (rs.next()) {
                    destCount = rs.getLong(1);
                }
            }

        } catch (Exception e) {
            log.error("行数比对校验失败: taskId={}", context.getTaskId(), e);
        }

        long diffCount = Math.abs(srcCount - destCount);
        int result = (diffCount == 0) ? 1 : 2;
        long duration = System.currentTimeMillis() - start;

        log.info("行数比对完成: taskId={}, src={}, dest={}, diff={}, result={}, 耗时{}ms",
                context.getTaskId(), srcCount, destCount, diffCount, result == 1 ? "一致" : "不一致", duration);

        return ValidationResult.builder()
                .checkType(1)
                .srcCount(srcCount)
                .destCount(destCount)
                .diffCount(diffCount)
                .result(result)
                .durationMs(duration)
                .build();
    }
}

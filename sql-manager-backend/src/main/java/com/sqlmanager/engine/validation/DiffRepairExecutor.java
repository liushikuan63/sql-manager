package com.sqlmanager.engine.validation;

import com.sqlmanager.common.util.SqlDialectUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.sql.*;
import java.util.ArrayList;
import java.util.List;

/**
 * 差异修复执行器
 * 
 * 当数据校验发现不一致时，从源端重新抽取差异数据并写入目标端。
 * 
 * 修复策略：
 * 1. 根据差异明细中的主键值，从源端 SELECT 对应记录
 * 2. 在目标端执行 DELETE + INSERT（幂等写入）
 * 3. 修复后重新校验确认
 * 
 * 参考：腾讯云 DTS 数据校验 + 差异修复功能
 */
@Slf4j
@Component
public class DiffRepairExecutor {

    /**
     * 修复差异数据
     * 
     * @param context     校验上下文
     * @param diffPks     差异记录的主键值列表
     * @return 修复的行数
     */
    public int repair(ValidationExecutor.ValidationContext context, List<Object> diffPks) {
        if (diffPks == null || diffPks.isEmpty()) {
            log.info("无差异数据需要修复: taskId={}", context.getTaskId());
            return 0;
        }

        int repairedCount = 0;
        String pkCol = context.getPrimaryKeyColumns().get(0);
        String srcTable = SqlDialectUtil.quoteTableName(context.getSrcSchema(), context.getSrcTable(), context.getSrcDbType());
        String destTable = SqlDialectUtil.quoteTableName(context.getDestSchema(), context.getDestTable(), context.getDestDbType());

        try {
            for (Object pkValue : diffPks) {
                // Step 1: 从源端读取差异记录
                String srcSql = String.format("SELECT * FROM %s WHERE %s = ?",
                        srcTable, SqlDialectUtil.quoteIdentifier(pkCol, context.getSrcDbType()));

                try (PreparedStatement srcPs = context.getSourceConnection().prepareStatement(srcSql)) {
                    srcPs.setObject(1, pkValue);

                    try (ResultSet srcRs = srcPs.executeQuery()) {
                        if (!srcRs.next()) {
                            log.warn("源端未找到记录: PK={}", pkValue);
                            continue;
                        }

                        ResultSetMetaData metaData = srcRs.getMetaData();
                        int columnCount = metaData.getColumnCount();

                        // Step 2: 在目标端删除旧记录
                        String deleteSql = String.format("DELETE FROM %s WHERE %s = ?",
                                destTable, SqlDialectUtil.quoteIdentifier(pkCol, context.getDestDbType()));
                        try (PreparedStatement destDelete = context.getTargetConnection().prepareStatement(deleteSql)) {
                            destDelete.setObject(1, pkValue);
                            destDelete.executeUpdate();
                        }

                        // Step 3: 在目标端插入新记录
                        List<String> columns = new ArrayList<>();
                        for (int i = 1; i <= columnCount; i++) {
                            columns.add(SqlDialectUtil.quoteIdentifier(metaData.getColumnName(i), context.getDestDbType()));
                        }

                        StringBuilder insertSql = new StringBuilder("INSERT INTO ")
                                .append(destTable).append(" (");
                        insertSql.append(String.join(", ", columns));
                        insertSql.append(") VALUES (");
                        for (int i = 0; i < columnCount; i++) {
                            if (i > 0) insertSql.append(", ");
                            insertSql.append("?");
                        }
                        insertSql.append(")");

                        try (PreparedStatement destInsert = context.getTargetConnection().prepareStatement(insertSql.toString())) {
                            for (int i = 0; i < columnCount; i++) {
                                destInsert.setObject(i + 1, srcRs.getObject(i + 1));
                            }
                            destInsert.executeUpdate();
                        }

                        context.getTargetConnection().commit();
                        repairedCount++;
                    }
                }
            }

            log.info("差异修复完成: taskId={}, 修复{}/{}行",
                    context.getTaskId(), repairedCount, diffPks.size());

        } catch (Exception e) {
            log.error("差异修复失败: taskId={}", context.getTaskId(), e);
            try {
                context.getTargetConnection().rollback();
            } catch (SQLException rollbackEx) {
                log.error("回滚失败", rollbackEx);
            }
        }

        return repairedCount;
    }
}

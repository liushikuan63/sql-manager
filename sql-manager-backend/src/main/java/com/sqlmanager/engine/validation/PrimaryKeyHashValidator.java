package com.sqlmanager.engine.validation;

import com.sqlmanager.common.util.SqlDialectUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.security.MessageDigest;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * 主键哈希校验器
 * 
 * 核心思路（参考 AWS DMS 数据校验 + 金仓三层校验）：
 * 1. 按主键范围将表数据分成若干"分片"（默认每片 1000 行）
 * 2. 对每个分片，将所有主键值拼接后计算 MD5 摘要
 * 3. 对比源/目标端每个分片的 MD5 值
 * 4. 如果某分片 MD5 不一致，说明该分片内存在差异数据
 * 
 * 优点：
 * - 比逐行比对高效得多（只需比较分片级摘要）
 * - 能定位到差异所在的分片范围，便于后续精确修复
 * 
 * SQL 实现（以 MySQL 为例）：
 * SELECT MD5(GROUP_CONCAT(pk ORDER BY pk)) AS checksum
 * FROM table
 * WHERE pk >= shardStart AND pk < shardEnd
 */
@Slf4j
@Component
public class PrimaryKeyHashValidator implements ValidationExecutor {

    @Override
    public int getCheckType() {
        return 2;
    }

    @Override
    public ValidationResult validate(ValidationContext context) {
        long start = System.currentTimeMillis();
        int shardSize = context.getShardSize() > 0 ? context.getShardSize() : 1000;
        long diffCount = 0;
        List<String> diffDetails = new ArrayList<>();

        try {
            String pkCol = context.getPrimaryKeyColumns().get(0);
            String srcTable = SqlDialectUtil.quoteTableName(context.getSrcSchema(), context.getSrcTable(), context.getSrcDbType());
            String destTable = SqlDialectUtil.quoteTableName(context.getDestSchema(), context.getDestTable(), context.getDestDbType());

            // 获取源端主键范围和总数
            long srcCount = getCount(context.getSourceConnection(), srcTable);
            long destCount = getCount(context.getTargetConnection(), destTable);

            // 按分片逐片比对
            // 简化实现：按 OFFSET/LIMIT 分片，计算每片的主键 MD5
            int totalShards = (int) Math.ceil((double) srcCount / shardSize);

            for (int i = 0; i < totalShards; i++) {
                int offset = i * shardSize;

                // 源端分片 MD5
                String srcMd5 = getShardMd5(context.getSourceConnection(), srcTable, pkCol, offset, shardSize, context.getSrcDbType());
                // 目标端分片 MD5
                String destMd5 = getShardMd5(context.getTargetConnection(), destTable, pkCol, offset, shardSize, context.getDestDbType());

                if (!srcMd5.equals(destMd5)) {
                    diffCount += shardSize;
                    diffDetails.add(String.format("分片 %d (offset=%d, size=%d): src_md5=%s, dest_md5=%s",
                            i, offset, shardSize, srcMd5, destMd5));
                }
            }

            long duration = System.currentTimeMillis() - start;
            int result = (diffCount == 0 && srcCount == destCount) ? 1 : 2;

            log.info("主键哈希校验完成: taskId={}, 分片数={}, 差异分片={}, 耗时{}ms",
                    context.getTaskId(), totalShards, diffDetails.size(), duration);

            return ValidationResult.builder()
                    .checkType(2)
                    .srcCount(srcCount)
                    .destCount(destCount)
                    .diffCount(diffCount)
                    .diffDetail(diffDetails.isEmpty() ? null : String.join("\n", diffDetails))
                    .result(result)
                    .durationMs(duration)
                    .build();

        } catch (Exception e) {
            log.error("主键哈希校验失败: taskId={}", context.getTaskId(), e);
            return ValidationResult.builder()
                    .checkType(2)
                    .result(2)
                    .diffDetail("校验执行异常: " + e.getMessage())
                    .durationMs(System.currentTimeMillis() - start)
                    .build();
        }
    }

    private long getCount(java.sql.Connection conn, String table) throws Exception {
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM " + table)) {
            return rs.next() ? rs.getLong(1) : 0;
        }
    }

    /**
     * 计算分片内主键值的 MD5 摘要
     */
    private String getShardMd5(java.sql.Connection conn, String table, String pkCol,
                               int offset, int limit, String dbType) throws Exception {
        String sql = String.format("SELECT %s FROM %s ORDER BY %s LIMIT %d OFFSET %d",
                SqlDialectUtil.quoteIdentifier(pkCol, dbType), table, SqlDialectUtil.quoteIdentifier(pkCol, dbType), limit, offset);

        StringBuilder sb = new StringBuilder();
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                sb.append(rs.getString(1)).append(",");
            }
        }

        return md5(sb.toString());
    }

    private String md5(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] digest = md.digest(input.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) {
                sb.append(String.format("%02x", b & 0xff));
            }
            return sb.toString();
        } catch (Exception e) {
            return "ERROR";
        }
    }
}

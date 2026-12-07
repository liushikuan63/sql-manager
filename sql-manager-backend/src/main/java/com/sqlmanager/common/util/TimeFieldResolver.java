package com.sqlmanager.common.util;

import com.sqlmanager.engine.metadata.MetadataExtractor;
import com.sqlmanager.engine.metadata.model.ColumnMeta;
import lombok.extern.slf4j.Slf4j;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;

/**
 * 时间列探测公共工具（v3.24）
 * 集中承载「源表是否包含某时间列 / 该表可用的时间列候选」逻辑，
 * 供批量建任务、批量修复时间列、向导下拉候选复用，避免口径漂移。
 */
@Slf4j
public class TimeFieldResolver {

    private TimeFieldResolver() {}

    /** 列出指定源表的时间/日期类型列（完整列名） */
    public static List<String> listTimeFields(Connection conn, MetadataExtractor extractor,
                                              String schema, String table) {
        List<String> result = new ArrayList<>();
        for (ColumnMeta col : extractor.extractColumns(conn, schema, table)) {
            if (isTimeLikeColumn(col)) {
                String name = col.getColumnName();
                if (name != null && !name.trim().isEmpty()) {
                    result.add(name);
                }
            }
        }
        return result;
    }

    /**
     * 判断候选时间列在源表是否真实存在。
     * @param preferred 用户指定/期望的时间列（可 null）
     * @return 若 preferred 非空且存在于该表时间列 → 返回 preferred；
     *         否则若该表存在时间列候选 → 返回列表首个（自动挑选）；
     *         否则返回 null（整表迁移，无时间条件）。
     */
    public static String resolveTimeField(Connection conn, MetadataExtractor extractor,
                                          String schema, String table, String preferred) {
        List<String> candidates = listTimeFields(conn, extractor, schema, table);
        boolean hasPreferred = preferred != null && !preferred.trim().isEmpty();
        if (hasPreferred) {
            for (String c : candidates) {
                if (c.equalsIgnoreCase(preferred.trim())) {
                    return c;
                }
            }
            // preferred 指定但源表无此列 → 自动挑选真实时间列首列（若存在）
            if (!candidates.isEmpty()) {
                return candidates.get(0);
            }
            return null;
        }
        // 未指定：有候选则取首列做默认（便于批量场景仍按时间窗口），无则整表
        return candidates.isEmpty() ? null : candidates.get(0);
    }

    /** 判断列是否为时间/日期类：JDBC 标准类型 + 方言扩展 + 源类型名兜底 */
    public static boolean isTimeLikeColumn(ColumnMeta col) {
        Integer t = col.getJdbcType();
        if (t != null && (t == java.sql.Types.DATE || t == java.sql.Types.TIME
                || t == java.sql.Types.TIMESTAMP || t == 2012 || t == 2013 || t == 2014
                || t == -101 || t == -102 || t == -155)) {
            return true;
        }
        String tn = col.getOriginalTypeName() != null ? col.getOriginalTypeName().toUpperCase() : "";
        return tn.contains("DATE") || tn.contains("TIME");
    }
}
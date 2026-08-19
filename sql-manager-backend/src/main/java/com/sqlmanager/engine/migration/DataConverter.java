package com.sqlmanager.engine.migration;

import com.sqlmanager.engine.typemapping.TypeExpression;
import com.sqlmanager.engine.typemapping.TypeExpressionParser;
import lombok.extern.slf4j.Slf4j;

import java.math.BigDecimal;
import java.sql.Types;
import java.text.SimpleDateFormat;
import java.util.Date;

/**
 * 内存数据转换器
 * 
 * 职责：将源端 JDBC ResultSet 读取的 Java 对象，转换为目标端兼容的类型。
 * 
 * 设计决策：
 * 类型转换在内存中逐行完成（而非在数据库端通过 CAST），
 * 因为异构数据库之间的类型差异无法用简单的 SQL CAST 覆盖。
 * 
 * 典型转换场景：
 * - Oracle DATE (java.sql.Timestamp) → MySQL DATETIME (保持时间戳)
 * - Oracle NUMBER (BigDecimal) → MySQL TINYINT (Boolean 语义的 NUMBER(1))
 * - SQL Server UNIQUEIDENTIFIER (String) → MySQL VARCHAR(36)
 * - PostgreSQL JSONB (PGobject) → MySQL JSON (String)
 * 
 * 参考：AWS DMS 数据类型转换策略
 */
@Slf4j
public class DataConverter {

    private static final TypeExpressionParser PARSER = new TypeExpressionParser();

    /**
     * 转换单行单列的数据
     * 
     * @param value        源端读取的 Java 对象
     * @param srcJdbcType  源列 JDBC 类型码
     * @param destTypeName 目标类型名称（映射后的）
     * @param destJdbcType 目标列 JDBC 类型码
     * @return 转换后的 Java 对象
     */
    public Object convert(Object value, int srcJdbcType, String destTypeName, int destJdbcType) {
        if (value == null) {
            return null;
        }

        try {
            // 根据目标类型进行转换
            String destUpper = destTypeName != null ? destTypeName.toUpperCase() : "";

            // ===== 数值类型转换 =====
            if (isNumericType(destUpper)) {
                return convertToNumeric(value, destUpper);
            }

            // ===== 字符串类型转换 =====
            if (isStringType(destUpper)) {
                return convertToString(value);
            }

            // ===== 日期时间类型转换 =====
            if (isDateTimeType(destUpper)) {
                return convertToDateTime(value);
            }

            // ===== 布尔类型转换 =====
            if ("BOOLEAN".equals(destUpper) || "BOOL".equals(destUpper)) {
                return convertToBoolean(value);
            }

            // ===== 二进制类型：直接透传 =====
            if (isBinaryType(destUpper)) {
                return value;
            }

            // 默认：直接返回原值（JDBC 驱动会尝试自动转换）
            return value;

        } catch (Exception e) {
            log.warn("类型转换失败: {} (srcType={}) → {}, 保留原值. 原因: {}",
                    value, srcJdbcType, destTypeName, e.getMessage());
            return value;
        }
    }

    /**
     * 转换整行数据
     */
    public Object[] convertRow(Object[] srcRow, MigrationContext context) {
        Object[] destRow = new Object[srcRow.length];
        for (int i = 0; i < srcRow.length; i++) {
            MigrationContext.ColumnMapping mapping = context.getColumnMappings().get(i);
            destRow[i] = convert(srcRow[i], mapping.getSrcJdbcType(),
                    mapping.getDestTypeName(), mapping.getDestJdbcType());
        }
        return destRow;
    }

    // ===== 类型判断方法 =====

    private boolean isNumericType(String typeName) {
        return typeName.startsWith("INT") || typeName.startsWith("TINYINT")
                || typeName.startsWith("SMALLINT") || typeName.startsWith("BIGINT")
                || typeName.startsWith("DECIMAL") || typeName.startsWith("NUMERIC")
                || typeName.startsWith("NUMBER") || typeName.startsWith("FLOAT")
                || typeName.startsWith("DOUBLE") || typeName.startsWith("REAL")
                || "MONEY".equals(typeName) || typeName.startsWith("SERIAL");
    }

    private boolean isStringType(String typeName) {
        return typeName.startsWith("VARCHAR") || typeName.startsWith("CHAR")
                || typeName.startsWith("TEXT") || typeName.startsWith("CLOB")
                || typeName.startsWith("NVARCHAR") || typeName.startsWith("NCHAR")
                || typeName.startsWith("LONGTEXT") || typeName.startsWith("MEDIUMTEXT")
                || "JSON".equals(typeName) || "JSONB".equals(typeName)
                || "UUID".equals(typeName) || "ENUM".equals(typeName);
    }

    private boolean isDateTimeType(String typeName) {
        return typeName.startsWith("DATE") || typeName.startsWith("TIME")
                || typeName.startsWith("TIMESTAMP") || typeName.startsWith("DATETIME")
                || typeName.startsWith("DATETIME2");
    }

    private boolean isBinaryType(String typeName) {
        return typeName.startsWith("BLOB") || typeName.startsWith("BINARY")
                || typeName.startsWith("VARBINARY") || typeName.startsWith("LONGBLOB")
                || typeName.startsWith("BYTEA") || typeName.startsWith("RAW");
    }

    // ===== 转换方法 =====

    private Object convertToNumeric(Object value, String destType) {
        if (value instanceof Number) {
            Number num = (Number) value;

            // 整数类型
            if (destType.startsWith("TINYINT")) {
                return num.byteValue();
            }
            if (destType.startsWith("SMALLINT")) {
                return num.shortValue();
            }
            if (destType.startsWith("INT") || destType.startsWith("INTEGER")) {
                return num.intValue();
            }
            if (destType.startsWith("BIGINT")) {
                return num.longValue();
            }

            // 浮点/精度类型
            if (destType.startsWith("FLOAT") || destType.startsWith("REAL")) {
                return num.floatValue();
            }
            if (destType.startsWith("DOUBLE")) {
                return num.doubleValue();
            }
            if (destType.startsWith("DECIMAL") || destType.startsWith("NUMERIC")
                    || destType.startsWith("NUMBER") || "MONEY".equals(destType)) {
                if (value instanceof BigDecimal) {
                    return value;
                }
                return new BigDecimal(num.toString());
            }
        }

        // 字符串转数值
        if (value instanceof String) {
            String str = ((String) value).trim();
            if (str.isEmpty()) return null;
            try {
                return new BigDecimal(str);
            } catch (NumberFormatException e) {
                log.warn("字符串转数值失败: '{}'", str);
                return null;
            }
        }

        // 布尔转数值
        if (value instanceof Boolean) {
            return ((Boolean) value) ? 1 : 0;
        }

        return value;
    }

    private Object convertToString(Object value) {
        if (value instanceof String) {
            return value;
        }
        if (value instanceof Date) {
            return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format((Date) value);
        }
        if (value instanceof byte[]) {
            return java.util.Base64.getEncoder().encodeToString((byte[]) value);
        }
        // 其他类型直接 toString
        return value.toString();
    }

    private Object convertToDateTime(Object value) {
        if (value instanceof java.sql.Timestamp) {
            return value;
        }
        if (value instanceof java.sql.Date) {
            return new java.sql.Timestamp(((java.sql.Date) value).getTime());
        }
        if (value instanceof java.util.Date) {
            return new java.sql.Timestamp(((java.util.Date) value).getTime());
        }
        if (value instanceof String) {
            // 尝试解析字符串日期
            try {
                return java.sql.Timestamp.valueOf((String) value);
            } catch (Exception e) {
                log.warn("字符串转时间戳失败: '{}'", value);
                return value;
            }
        }
        return value;
    }

    private Object convertToBoolean(Object value) {
        if (value instanceof Boolean) {
            return value;
        }
        if (value instanceof Number) {
            return ((Number) value).intValue() != 0;
        }
        if (value instanceof String) {
            String str = ((String) value).trim().toUpperCase();
            return "TRUE".equals(str) || "1".equals(str) || "YES".equals(str) || "Y".equals(str);
        }
        return value;
    }
}

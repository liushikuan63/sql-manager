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

    // ===== 转换失败告警限流（企业级日志治理：避免脏数据按行刷爆日志文件） =====
    /** 限流窗口长度：60 秒 */
    private static final long WARN_WINDOW_MS = 60_000L;
    /** 每个窗口内最多输出多少条 WARN，超出部分只计数不输出 */
    private static final int WARN_MAX_PER_WINDOW = 20;
    /** 当前窗口起始时间戳（CAS 竞争失败者沿用旧窗口，限流粒度最多偏差一个窗口，可接受） */
    private static final java.util.concurrent.atomic.AtomicLong warnWindowStart = new java.util.concurrent.atomic.AtomicLong();
    /** 当前窗口已输出的 WARN 条数 */
    private static final java.util.concurrent.atomic.AtomicInteger warnCountInWindow = new java.util.concurrent.atomic.AtomicInteger();
    /** 当前窗口被静默抑制的条数（窗口切换时汇总输出一次） */
    private static final java.util.concurrent.atomic.AtomicInteger warnSuppressed = new java.util.concurrent.atomic.AtomicInteger();

    /**
     * 限流式 WARN 输出：每个 60 秒窗口最多输出 20 条，超出部分静默计数，
     * 窗口切换时汇总输出一次抑制总量。多任务并发下全局共享窗口，
     * 限流目标是保护日志系统而非精确计数（阿里手册：日志要可控，避免刷屏）
     */
    private void warnThrottled(String message) {
        long now = System.currentTimeMillis();
        long window = warnWindowStart.get();
        if (window == 0 || now - window > WARN_WINDOW_MS) {
            if (warnWindowStart.compareAndSet(window, now)) {
                // 窗口切换：先汇总上一窗口的抑制量，再清零计数
                int suppressed = warnSuppressed.getAndSet(0);
                warnCountInWindow.set(0);
                if (suppressed > 0) {
                    log.warn("类型转换失败告警在上一个 60s 窗口被限流抑制 {} 条（详见单条样例）", suppressed);
                }
            }
        }
        if (warnCountInWindow.incrementAndGet() <= WARN_MAX_PER_WINDOW) {
            log.warn(message);
        } else {
            warnSuppressed.incrementAndGet();
        }
    }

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
            // 先将源厂商特有类型（如 oracle.sql.TIMESTAMP）转为标准 Java 类型
            value = convertVendorType(value, srcJdbcType);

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
                return convertBinaryValue(value);
            }

            // 默认：返回转换后的标准 Java 类型值
            return value;

        } catch (Exception e) {
            // 转换失败保留原值（fail-safe，由目标库驱动再次尝试），但限流告警避免刷屏
            warnThrottled("类型转换失败: " + value + " (srcJdbcType=" + srcJdbcType + ") → " + destTypeName
                    + ", 保留原值. 原因: " + e.getMessage());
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

    // ===== 厂商特有类型转换 =====

    /**
     * 将数据库厂商特有类型（如 oracle.sql.TIMESTAMP、oracle.sql.DATE）
     * 转换为标准 Java 类型（java.sql.Timestamp、java.sql.Date 等），
     * 避免目标数据库 JDBC 驱动无法识别源端厂商类型。
     * 
     * 典型场景：
     * - oracle.sql.TIMESTAMP → java.sql.Timestamp（Oracle → PostgreSQL/HighGo）
     * - oracle.sql.DATE → java.sql.Timestamp（Oracle DATE 含时分秒）
     * - oracle.sql.NUMBER → BigDecimal
     * - oracle.sql.ROWID → String
     */
    private Object convertVendorType(Object value, int srcJdbcType) {
        if (value == null) {
            return null;
        }
        String className = value.getClass().getName();

        // Oracle 特有类型处理
        if (className.startsWith("oracle.sql.")) {
            // oracle.sql.TIMESTAMP / oracle.sql.DATE → java.sql.Timestamp
            if (className.equals("oracle.sql.TIMESTAMP") || className.equals("oracle.sql.DATE")) {
                try {
                    // 优先通过反射调用 timestampValue() 方法
                    java.lang.reflect.Method m = value.getClass().getMethod("timestampValue");
                    Object result = m.invoke(value);
                    if (result instanceof java.sql.Timestamp) {
                        return result;
                    }
                } catch (Exception e) {
                    log.debug("反射调用 timestampValue() 失败，尝试字符串解析: {}", e.getMessage());
                }
                // 降级：通过字符串解析
                try {
                    return java.sql.Timestamp.valueOf(value.toString());
                } catch (Exception e2) {
                    warnThrottled("Oracle " + className + " 转 Timestamp 失败: " + value);
                }
            }

            // oracle.sql.NUMBER → BigDecimal
            if (className.equals("oracle.sql.NUMBER")) {
                try {
                    java.lang.reflect.Method m = value.getClass().getMethod("bigDecimalValue");
                    return m.invoke(value);
                } catch (Exception e) {
                    return new BigDecimal(value.toString());
                }
            }

            // oracle.sql.ROWID / oracle.sql.CHAR → String
            if (className.equals("oracle.sql.ROWID") || className.equals("oracle.sql.CHAR")) {
                return value.toString();
            }

            // 大对象列在「读取阶段」物料化为 byte[]/String（v3.18 暂不采用流式写）：
            // 早期流式写保留源库 LOB locator，BatchWriter 在其 getBinaryStream()/getCharacterStream()
            // 时从源库 socket 边读边写，导致「目标写入耦合到源库慢速 LOB 读取」而被阻塞（如 task1233
            // 卡在写入批次）。改为读取阶段整段物料化，写入阶段仅用内存值 setObject，写入不再依赖源库 socket。
            // 内存峰仍由 MigrationExecutor 对 LOB 表「逐读批 flush」（阈值=读批次 300）控制在单读批规模。
            if (className.equals("oracle.sql.BLOB")) {
                try {
                    java.lang.reflect.Method lenM = value.getClass().getMethod("length");
                    long len = (Long) lenM.invoke(value);
                    if (len <= 0) {
                        return new byte[0];
                    }
                    java.lang.reflect.Method m = value.getClass().getMethod("getBytes", long.class, int.class);
                    return m.invoke(value, 1L, (int) len);
                } catch (Exception e) {
                    warnThrottled("oracle.sql.BLOB getBytes 失败，降级二进制流读取: " + e.getMessage());
                    try {
                        java.lang.reflect.Method m = value.getClass().getMethod("getBinaryStream");
                        java.io.InputStream is = (java.io.InputStream) m.invoke(value);
                        byte[] buf = new byte[8192];
                        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                        int n;
                        while ((n = is.read(buf)) > 0) {
                            bos.write(buf, 0, n);
                        }
                        is.close();
                        return bos.toByteArray();
                    } catch (Exception e2) {
                        warnThrottled("oracle.sql.BLOB 二进制流读取失败: " + e2.getMessage());
                    }
                }
            }
            if (className.equals("oracle.sql.CLOB") || className.equals("oracle.sql.NCLOB")) {
                try {
                    java.lang.reflect.Method lenM = value.getClass().getMethod("length");
                    long len = (Long) lenM.invoke(value);
                    if (len <= 0) {
                        return "";
                    }
                    java.lang.reflect.Method m = value.getClass().getMethod("getSubString", long.class, int.class);
                    return m.invoke(value, 1L, (int) len);
                } catch (Exception e) {
                    warnThrottled("oracle.sql.CLOB getSubString 失败，降级 toString: " + e.getMessage());
                }
            }

            // 其他 oracle.sql 类型：尝试 toString()
            log.debug("Oracle 厂商类型 {} 使用 toString() 转换", className);
            return value.toString();
        }

        return value;
    }

    /**
     * 转换二进制类型值，处理厂商特有 LOB 类型
     */
    private Object convertBinaryValue(Object value) {
        if (value == null) return null;
        String className = value.getClass().getName();
        // Oracle BLOB/CLOB 处理
        if (className.startsWith("oracle.sql.")) {
            try {
                return value.toString();
            } catch (Exception e) {
                warnThrottled("Oracle 二进制类型转换失败: " + className);
            }
        }
        return value;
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
                warnThrottled("字符串转数值失败: '" + str + "'，按 null 处理");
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
            // v3.13：剔除嵌入的 NUL 字符（\u0000）。Oracle 允许字符串内嵌 NUL 字节，
            // 而瀚高/PG 的 UTF8 编码拒绝 0x00 字节，含 NUL 的字符串写入会报
            // "无效的 UTF8 编码字节序列"（SQLState=22021）导致整批失败；
            // NUL 无业务语义（多为历史脏数据残留），直接剔除保数据完整写入
            String s = (String) value;
            if (s.indexOf('\u0000') >= 0) {
                return s.replace("\u0000", "");
            }
            return value;
        }
        if (value instanceof Date) {
            return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format((Date) value);
        }
        // v3.10：Oracle 自定义类型（如 SDO_GEOMETRY 空间类型）经 JDBC 读取为 java.sql.Struct，
        // 其 toString 仅为对象引用无业务含义；改为 attributes 数组文本序列化，保证数据不丢
        if (value instanceof java.sql.Struct) {
            try {
                return java.util.Arrays.toString(((java.sql.Struct) value).getAttributes());
            } catch (Exception e) {
                warnThrottled("Struct attributes 读取失败，降级 toString: " + e.getMessage());
            }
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
                warnThrottled("字符串转时间戳失败: '" + value + "'，保留原值");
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

package com.sqlmanager.engine.migration;

import com.sqlmanager.engine.typemapping.TypeExpression;
import com.sqlmanager.engine.typemapping.TypeExpressionParser;
import com.sqlmanager.common.util.JdbcTemporalValues;
import lombok.extern.slf4j.Slf4j;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.Types;
import java.text.SimpleDateFormat;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.util.Date;
import java.util.Locale;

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

            // PostgreSQL/HighGo BIT(n) expects a bit-string value. MySQL returns
            // BIT(n>1) as byte[], which must not be passed through as bytea.
            if (isSizedBitStringType(destUpper)) {
                return convertToBitString(value, destUpper);
            }

            // ===== 数值类型转换 =====
            if (isNumericType(destUpper)) {
                return convertToNumeric(value, destUpper, destJdbcType);
            }

            // ===== 字符串类型转换 =====
            if (isStringType(destUpper)) {
                return convertToString(value);
            }

            // ===== 日期时间类型转换 =====
            if (isDateTimeType(destUpper)) {
                return convertToDateTime(value, destUpper);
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

        } catch (VendorTemporalConversionException | DataConversionException e) {
            throw e;
        } catch (Exception e) {
            throw new DataConversionException("类型转换失败: srcJdbcType=" + srcJdbcType
                    + ", destType=" + destTypeName + ", reason=" + e.getMessage(), e);
        }
    }

    /**
     * 转换整行数据
     */
    public Object[] convertRow(Object[] srcRow, MigrationContext context) {
        Object[] destRow = new Object[srcRow.length];
        for (int i = 0; i < srcRow.length; i++) {
            MigrationContext.ColumnMapping mapping = context.getColumnMappings().get(i);
            Object value = srcRow[i];
            if (value instanceof OffsetDateTime
                    && JdbcTemporalValues.isMySqlTimestamp(context.getDestDbType(), mapping.getDestTypeName())) {
                // MySQL TIMESTAMP remains an instant through the driver bind.
                destRow[i] = value;
                continue;
            }
            if (value instanceof OffsetDateTime
                    && JdbcTemporalValues.isMySqlTimestamp(context.getSrcDbType(), mapping.getSrcTypeName())) {
                // A zone-less destination represents a MySQL instant as UTC
                // calendar fields, independent of both JVM and session defaults.
                value = ((OffsetDateTime) value).withOffsetSameInstant(ZoneOffset.UTC);
            }
            destRow[i] = convert(value, mapping.getSrcJdbcType(),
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

        if (value instanceof OffsetDateTime || value instanceof OffsetTime) {
            return value;
        }
        if (value instanceof ZonedDateTime) {
            return ((ZonedDateTime) value).toOffsetDateTime();
        }
        if ("oracle.sql.TIMESTAMPLTZ".equals(className)) {
            // The stored value is normalized to the database time zone and is
            // materialized in the source session time zone. This converter has
            // neither context, so even a driver method that accepts null must not
            // be allowed to fall back to a JVM/default zone silently.
            throw new VendorTemporalConversionException(
                    "无法在不依赖源数据库和会话时区的情况下转换厂商时区值: " + className);
        }
        if (srcJdbcType == Types.TIMESTAMP_WITH_TIMEZONE
                || "microsoft.sql.DateTimeOffset".equals(className)) {
            return requireVendorOffsetDateTime(value, className);
        }

        // Oracle 特有类型处理
        if (className.startsWith("oracle.sql.")) {
            if (className.equals("oracle.sql.TIMESTAMPTZ")) {
                return requireVendorOffsetDateTime(value, className);
            }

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
            // 时从源库 socket 边读边写，导致「目标写入耦合到源库慢速 LOB 读取」，表现为写入批次
            // 长时间阻塞。改为读取阶段整段物料化，写入阶段仅用内存值 setObject，写入不再依赖源库 socket。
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
                || typeName.startsWith("BINARY_DOUBLE") || typeName.startsWith("BINARY_FLOAT")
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

    private boolean isSizedBitStringType(String typeName) {
        TypeExpression expression = parseBitExpression(typeName);
        String baseType = expression.getBaseType();
        return ("BIT".equals(baseType) && expression.getParam1() != null)
                || "VARBIT".equals(baseType);
    }

    // ===== 转换方法 =====

    private Object convertToNumeric(Object value, String destType, int destJdbcType) {
        if (value instanceof Number) {
            Number num = (Number) value;

            // 整数类型
            if (destType.startsWith("TINYINT")) {
                // SQL Server TINYINT is unsigned (0..255), while MySQL's default
                // TINYINT is signed. A Short preserves both domains and lets the
                // destination enforce its exact declaration without byte wraparound.
                return exactDecimal(num).shortValueExact();
            }
            if (destType.startsWith("SMALLINT")) {
                return exactDecimal(num).shortValueExact();
            }
            if (destType.startsWith("INT") || destType.startsWith("INTEGER")) {
                return exactDecimal(num).intValueExact();
            }
            if (destType.startsWith("BIGINT")) {
                return exactDecimal(num).longValueExact();
            }

            // 浮点/精度类型
            if (destType.startsWith("FLOAT") || destType.startsWith("REAL")
                    || destType.startsWith("DOUBLE") || destType.startsWith("BINARY_FLOAT")
                    || destType.startsWith("BINARY_DOUBLE")) {
                if (usesDoublePrecision(destType, destJdbcType)) {
                    return num.doubleValue();
                }
                return num.floatValue();
            }
            if (destType.startsWith("DECIMAL") || destType.startsWith("NUMERIC")
                    || destType.startsWith("NUMBER") || "MONEY".equals(destType)) {
                return validateFixedPoint(exactDecimal(num), destType);
            }
        }

        // 字符串转数值
        if (value instanceof String) {
            String str = ((String) value).trim();
            if (str.isEmpty()) {
                throw new DataConversionException("空字符串不能安全转换为数值类型 " + destType);
            }
            try {
                return convertToNumeric(new BigDecimal(str), destType, destJdbcType);
            } catch (NumberFormatException e) {
                throw new DataConversionException("字符串不能安全转换为数值类型 " + destType, e);
            }
        }

        // 布尔转数值
        if (value instanceof Boolean) {
            return convertToNumeric(((Boolean) value) ? BigDecimal.ONE : BigDecimal.ZERO,
                    destType, destJdbcType);
        }

        throw new DataConversionException("值类型 " + value.getClass().getName()
                + " 不能安全转换为数值类型 " + destType);
    }

    private String convertToBitString(Object value, String destType) {
        TypeExpression expression = parseBitExpression(destType);
        Integer declaredLength = expression.getParam1();
        boolean fixedLength = "BIT".equals(expression.getBaseType());
        String bits;

        if (value instanceof byte[]) {
            if (!fixedLength || declaredLength == null) {
                throw new DataConversionException("byte[] 不包含原始位数，无法安全转换为 " + destType);
            }
            byte[] bytes = (byte[]) value;
            StringBuilder encoded = new StringBuilder(bytes.length * 8);
            for (byte current : bytes) {
                for (int bit = 7; bit >= 0; bit--) {
                    encoded.append((current >>> bit) & 1);
                }
            }
            bits = fitUnsignedBits(encoded.toString(), declaredLength, destType);
        } else if (value instanceof Number) {
            BigInteger integer;
            try {
                integer = exactDecimal((Number) value).toBigIntegerExact();
            } catch (ArithmeticException e) {
                throw new DataConversionException("非整数值不能安全转换为 " + destType, e);
            }
            if (integer.signum() < 0) {
                throw new DataConversionException("负数不能安全转换为无符号位串 " + destType);
            }
            bits = integer.toString(2);
            if (fixedLength && declaredLength != null) {
                bits = fitUnsignedBits(bits, declaredLength, destType);
            }
        } else if (value instanceof Boolean) {
            bits = (Boolean) value ? "1" : "0";
            if (fixedLength && declaredLength != null) {
                bits = fitUnsignedBits(bits, declaredLength, destType);
            }
        } else if (value instanceof String) {
            bits = ((String) value).trim();
            if (!bits.matches("[01]+")) {
                throw new DataConversionException("字符串不是合法的 0/1 位串，无法转换为 " + destType);
            }
            if (fixedLength && declaredLength != null && bits.length() != declaredLength) {
                throw new DataConversionException("位串长度 " + bits.length()
                        + " 与目标类型 " + destType + " 不一致，拒绝由数据库静默补齐或截断");
            }
        } else {
            throw new DataConversionException("值类型 " + value.getClass().getName()
                    + " 不能安全转换为位串类型 " + destType);
        }

        if (!fixedLength && declaredLength != null && bits.length() > declaredLength) {
            throw new DataConversionException("位串长度超过目标类型 " + destType + "，拒绝截断");
        }
        return bits;
    }

    private TypeExpression parseBitExpression(String typeName) {
        String canonical = typeName == null ? "" : typeName.trim().toUpperCase(Locale.ROOT)
                .replaceFirst("^BIT\\s+VARYING\\s*\\(", "VARBIT(");
        return PARSER.parse(canonical);
    }

    private String fitUnsignedBits(String bits, int declaredLength, String destType) {
        if (declaredLength <= 0) {
            throw new DataConversionException("目标位串长度必须大于 0: " + destType);
        }
        if (bits.length() > declaredLength) {
            String discarded = bits.substring(0, bits.length() - declaredLength);
            if (discarded.indexOf('1') >= 0) {
                throw new DataConversionException("源位值超过目标类型 " + destType + "，拒绝截断");
            }
            bits = bits.substring(bits.length() - declaredLength);
        }
        if (bits.length() < declaredLength) {
            StringBuilder padded = new StringBuilder(declaredLength);
            for (int i = bits.length(); i < declaredLength; i++) {
                padded.append('0');
            }
            padded.append(bits);
            return padded.toString();
        }
        return bits;
    }

    private BigDecimal exactDecimal(Number value) {
        if (value instanceof BigDecimal) {
            return (BigDecimal) value;
        }
        if (value instanceof BigInteger) {
            return new BigDecimal((BigInteger) value);
        }
        if (value instanceof Byte || value instanceof Short
                || value instanceof Integer || value instanceof Long) {
            return BigDecimal.valueOf(value.longValue());
        }
        double doubleValue = value.doubleValue();
        if (Double.isNaN(doubleValue) || Double.isInfinite(doubleValue)) {
            throw new DataConversionException("非有限数值不能安全转换为精确数值");
        }
        try {
            return new BigDecimal(value.toString());
        } catch (NumberFormatException e) {
            throw new DataConversionException("无法取得源数值的精确十进制表示", e);
        }
    }

    private BigDecimal validateFixedPoint(BigDecimal value, String destType) {
        TypeExpression expression = PARSER.parse(destType);
        Integer precision = expression.getParam1();
        if (precision == null || !(destType.startsWith("DECIMAL")
                || destType.startsWith("NUMERIC") || destType.startsWith("NUMBER"))) {
            return value;
        }
        int scale = expression.getParam2() != null ? expression.getParam2() : 0;
        final BigDecimal scaled;
        try {
            scaled = value.setScale(scale, RoundingMode.UNNECESSARY);
        } catch (ArithmeticException e) {
            throw new DataConversionException("数值的小数位超过目标类型 " + destType
                    + "，拒绝舍入或截断", e);
        }
        if (scaled.precision() > precision) {
            throw new DataConversionException("数值精度超过目标类型 " + destType
                    + "，拒绝溢出写入");
        }
        return scaled;
    }

    /**
     * Converts vendor timestamp-with-zone values without linking the application
     * to a particular JDBC driver at compile time. A vendor object that cannot be
     * interpreted without its source connection is rejected instead of being
     * passed to an unrelated destination driver or reduced to an opaque toString().
     */
    private Object requireVendorOffsetDateTime(Object value, String className) {
        OffsetDateTime direct = toOffsetDateTime(invokeNoArg(value, "getOffsetDateTime"));
        if (direct == null) {
            direct = toOffsetDateTime(invokeNoArg(value, "offsetDateTimeValue"));
        }
        if (direct == null) {
            direct = toOffsetDateTime(invokeWithNullConnection(value, "offsetDateTimeValue"));
        }
        if (direct != null) {
            return direct;
        }

        // Older SQL Server drivers expose only the UTC timestamp and offset.
        Object timestamp = invokeNoArg(value, "getTimestamp");
        Object minutes = invokeNoArg(value, "getMinutesOffset");
        if (timestamp instanceof java.sql.Timestamp && minutes instanceof Number) {
            int offsetSeconds;
            try {
                offsetSeconds = Math.multiplyExact(((Number) minutes).intValue(), 60);
                ZoneOffset offset = ZoneOffset.ofTotalSeconds(offsetSeconds);
                return OffsetDateTime.ofInstant(((java.sql.Timestamp) timestamp).toInstant(), offset);
            } catch (ArithmeticException | java.time.DateTimeException ignored) {
                // Continue with the textual representation before failing closed.
            }
        }

        OffsetDateTime parsed = parseOffsetDateTime(value.toString());
        if (parsed != null) {
            return parsed;
        }
        throw new VendorTemporalConversionException(
                "无法在不依赖源连接的情况下保留厂商时区值: " + className);
    }

    private OffsetDateTime toOffsetDateTime(Object value) {
        if (value instanceof OffsetDateTime) {
            return (OffsetDateTime) value;
        }
        if (value instanceof ZonedDateTime) {
            return ((ZonedDateTime) value).toOffsetDateTime();
        }
        return null;
    }

    private Object invokeNoArg(Object value, String methodName) {
        try {
            Method method = value.getClass().getMethod(methodName);
            return method.invoke(value);
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return null;
        }
    }

    private Object invokeWithNullConnection(Object value, String methodName) {
        try {
            Method method = value.getClass().getMethod(methodName, Connection.class);
            return method.invoke(value, new Object[]{null});
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return null;
        }
    }

    private OffsetDateTime parseOffsetDateTime(String text) {
        if (text == null) {
            return null;
        }
        String candidate = text.trim();
        if (!candidate.matches(".*(?:Z|[+-][0-9]{2}:?[0-9]{2})$")) {
            return null;
        }
        candidate = candidate.replaceFirst("^(\\d{4}-\\d{2}-\\d{2})\\s+", "$1T")
                .replaceFirst("\\s+([+-][0-9]{2}:?[0-9]{2})$", "$1")
                .replaceFirst("([+-][0-9]{2})([0-9]{2})$", "$1:$2");
        try {
            return OffsetDateTime.parse(candidate);
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    private boolean usesDoublePrecision(String destType, int destJdbcType) {
        if (destJdbcType == Types.DOUBLE || destType.startsWith("DOUBLE")
                || destType.startsWith("BINARY_DOUBLE")) {
            return true;
        }
        if (!destType.startsWith("FLOAT")) {
            return false;
        }
        TypeExpression expression = PARSER.parse(destType);
        return expression.getParam1() != null && expression.getParam1() >= 25;
    }

    private Object convertToString(Object value) {
        if (value instanceof String) {
            // Never mutate source text. PostgreSQL-family targets reject NUL and
            // will fail the batch; that is safer than silently deleting data.
            return value;
        }
        if (value instanceof OffsetDateTime || value instanceof OffsetTime) {
            return value.toString();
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

    private Object convertToDateTime(Object value, String destType) {
        if (value instanceof OffsetDateTime) {
            if (keepsTimeZone(destType)) {
                return value;
            }
            return java.sql.Timestamp.valueOf(((OffsetDateTime) value).toLocalDateTime());
        }
        if (value instanceof OffsetTime) {
            return keepsTimeZone(destType) ? value : java.sql.Time.valueOf(((OffsetTime) value).toLocalTime());
        }
        if (value instanceof LocalDateTime) {
            return java.sql.Timestamp.valueOf((LocalDateTime) value);
        }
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
                throw new DataConversionException("字符串不能安全转换为时间类型 " + destType, e);
            }
        }
        throw new DataConversionException("值类型 " + value.getClass().getName()
                + " 不能安全转换为时间类型 " + destType);
    }

    private boolean keepsTimeZone(String destType) {
        return destType.contains("WITH TIME ZONE") || destType.startsWith("DATETIMEOFFSET");
    }

    private static final class VendorTemporalConversionException extends IllegalArgumentException {
        private VendorTemporalConversionException(String message) {
            super(message);
        }
    }

    private static final class DataConversionException extends IllegalArgumentException {
        private DataConversionException(String message) {
            super(message);
        }

        private DataConversionException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private Object convertToBoolean(Object value) {
        if (value instanceof Boolean) {
            return value;
        }
        if (value instanceof Number) {
            BigDecimal numeric = exactDecimal((Number) value);
            if (numeric.compareTo(BigDecimal.ZERO) == 0) {
                return false;
            }
            if (numeric.compareTo(BigDecimal.ONE) == 0) {
                return true;
            }
            throw new DataConversionException("仅数值 0 或 1 可安全转换为布尔值");
        }
        if (value instanceof String) {
            String str = ((String) value).trim().toUpperCase(Locale.ROOT);
            if ("TRUE".equals(str) || "1".equals(str) || "YES".equals(str) || "Y".equals(str)) {
                return true;
            }
            if ("FALSE".equals(str) || "0".equals(str) || "NO".equals(str) || "N".equals(str)) {
                return false;
            }
            throw new DataConversionException("字符串不能安全转换为布尔值");
        }
        if (value instanceof byte[] && ((byte[]) value).length == 1) {
            int bit = ((byte[]) value)[0] & 0xff;
            if (bit == 0 || bit == 1) {
                return bit == 1;
            }
        }
        throw new DataConversionException("值类型 " + value.getClass().getName()
                + " 不能安全转换为布尔值");
    }
}

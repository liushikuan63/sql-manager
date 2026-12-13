package com.sqlmanager.engine.validation;

import com.sqlmanager.common.util.SqlDialectUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Blob;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 主键集合校验器。内部摘要仅覆盖主键值，不证明非主键字段内容一致。
 *
 * <p>源端按主键顺序流式读取，并以目标端方言允许的 {@code IN} 参数上限分片查询。摘要一致时
 * 不再做逐项比较；摘要不一致时，才计算实际缺失/多余的主键集合，因此 {@code diffCount}
 * 表示真实差异键数而不是整片行数上界。为定位“源少目标多”的情况，会在发生失配或行数不等时
 * 反向扫描一次目标端。</p>
 *
 * <p>实现不依赖 {@code LIMIT/OFFSET}，可用于 MySQL、PostgreSQL、HighGo、Oracle、达梦和
 * SQL Server。目标端结果在 JVM 内按规范化值排序，避免两端排序规则不同造成误报。</p>
 */
@Slf4j
@Component
public class PrimaryKeyHashValidator implements ValidationExecutor {

    private static final int DEFAULT_SAFE_IN_PARAMETER_LIMIT = 1_000;
    private static final int DETAIL_VALUE_LIMIT = 20;

    @Override
    public int getCheckType() {
        return 2;
    }

    @Override
    public ValidationResult validate(ValidationContext context) {
        long start = System.currentTimeMillis();
        long diffCount = 0;
        List<String> diffDetails = new ArrayList<>();
        context.getDetails().clear();
        context.setDetailsTruncated(false);

        try {
            if (context.getPrimaryKeyColumns() == null || context.getPrimaryKeyColumns().size() != 1) {
                return failedResult(start, "validation.unsupportedPrimaryKey");
            }

            String pkCol = context.getPrimaryKeyColumns().get(0);
            String srcTable = SqlDialectUtil.quoteTableName(
                    context.getSrcSchema(), context.getSrcTable(), context.getSrcDbType());
            String destTable = SqlDialectUtil.quoteTableName(
                    context.getDestSchema(), context.getDestTable(), context.getDestDbType());
            String srcPk = SqlDialectUtil.quoteIdentifier(pkCol, context.getSrcDbType());
            String destPk = SqlDialectUtil.quoteIdentifier(pkCol, context.getDestDbType());

            long srcCount = getCount(context.getSourceConnection(), srcTable, context.getSourcePredicate());
            long destCount = getCount(context.getTargetConnection(), destTable, null);
            int configuredShardSize = context.getShardSize() > 0
                    ? context.getShardSize() : DEFAULT_SAFE_IN_PARAMETER_LIMIT;
            int targetShardSize = Math.max(1, Math.min(configuredShardSize, inParameterLimit(context.getDestDbType())));
            int sourceShardSize = Math.max(1, Math.min(configuredShardSize, inParameterLimit(context.getSrcDbType())));
            int sourceShardCount = 0;
            boolean requireReverseScan = false;

            // JDBC 流式读取不包含分页方言。setFetchSize 只是性能提示，不影响正确性。
            try (Statement srcStmt = context.getSourceConnection().createStatement()) {
                srcStmt.setFetchSize(targetShardSize);
                try (ResultSet srcRs = srcStmt.executeQuery("SELECT " + srcPk + " FROM " + srcTable
                        + ValidationQueryScope.where(context.getSourcePredicate())
                        + " ORDER BY " + srcPk)) {
                    List<Object> shardValues = new ArrayList<>(targetShardSize);
                    while (srcRs.next()) {
                        shardValues.add(srcRs.getObject(1));
                        if (shardValues.size() == targetShardSize) {
                            ShardComparison comparison = compareShard(context.getTargetConnection(), destTable, destPk,
                                    shardValues, sourceShardCount, context);
                            if (!comparison.matches) {
                                requireReverseScan = true;
                                diffCount += comparison.missingValues.size();
                                if (diffDetails.size() < ValidationDetails.LIMIT) diffDetails.add(comparison.describe("目标端缺失主键"));
                            }
                            sourceShardCount++;
                            shardValues.clear();
                        }
                    }
                    if (!shardValues.isEmpty()) {
                        ShardComparison comparison = compareShard(context.getTargetConnection(), destTable, destPk,
                                shardValues, sourceShardCount, context);
                        if (!comparison.matches) {
                            requireReverseScan = true;
                            diffCount += comparison.missingValues.size();
                            if (diffDetails.size() < ValidationDetails.LIMIT) diffDetails.add(comparison.describe("目标端缺失主键"));
                        }
                        sourceShardCount++;
                    }
                }
            }

            // 仅靠“源 -> 目标”的 IN 查询不能看到目标端额外行。发生失配或计数不同才付出反向扫描成本。
            if (requireReverseScan || srcCount != destCount) {
                ReverseComparison reverse = collectUnexpectedTargetValues(
                        context.getTargetConnection(), destTable, destPk,
                        context.getSourceConnection(), srcTable, srcPk, sourceShardSize, diffDetails, context);
                diffCount += reverse.unexpectedCount;
                log.debug("主键哈希反向核对完成: taskId={}, 目标分片数={}, 目标多余键数={}",
                        context.getTaskId(), reverse.shardCount, reverse.unexpectedCount);
            }

            // 在并发写入场景中，COUNT(*) 与两个流式快照可能并非同一时刻。静态数据场景会被上方双向
            // 集合差精确覆盖；若只有计数不等，至少报告其不可抵消的差额而不是把整片标为差异。
            if (diffCount == 0 && srcCount != destCount) {
                diffCount = Math.abs(srcCount - destCount);
                if (diffDetails.size() < ValidationDetails.LIMIT) diffDetails.add(String.format("源端/目标端行数不一致: src=%d, dest=%d", srcCount, destCount));
                ValidationDetails.add(context, "ROW_COUNT_MISMATCH", null, null, srcCount, destCount);
            }

            long duration = System.currentTimeMillis() - start;
            int result = (diffCount == 0 && srcCount == destCount) ? 1 : 2;

            log.info("主键哈希校验完成: taskId={}, 源分片数={}, 差异键数={}, 耗时{}ms",
                    context.getTaskId(), sourceShardCount, diffCount, duration);

            return ValidationResult.builder()
                    .checkType(getCheckType())
                    .srcCount(srcCount)
                    .destCount(destCount)
                    .diffCount(diffCount)
                    .diffDetail(diffDetails.isEmpty() ? null : String.join("\n", diffDetails))
                    .result(result)
                    .durationMs(duration)
                    .details(new ArrayList<>(context.getDetails()))
                    .detailsTruncated(context.isDetailsTruncated())
                    .build();
        } catch (Exception e) {
            log.error("主键哈希校验失败: taskId={}", context.getTaskId(), e);
            return failedResult(start, "validation.executionFailed");
        }
    }

    /**
     * 目标端 IN 参数上限。上限刻意留出余量，避免驱动为其他条件额外绑定参数时踩到方言硬限制。
     */
    static int inParameterLimit(String dbType) {
        String normalized = dbType == null ? "" : dbType.trim().toUpperCase(Locale.ROOT);
        switch (normalized) {
            case "ORACLE":
            case "DAMENG":
                return 1_000;
            case "SQLSERVER":
            case "SQL_SERVER":
                return 2_000;
            case "MYSQL":
            case "POSTGRESQL":
            case "HIGHGO":
                return 10_000;
            default:
                return DEFAULT_SAFE_IN_PARAMETER_LIMIT;
        }
    }

    private ShardComparison compareShard(Connection lookupConnection, String lookupTable, String lookupPk,
                                         List<Object> expectedValues, int shardIndex, ValidationContext context) throws Exception {
        List<Object> actualValues = selectValuesByPrimaryKey(lookupConnection, lookupTable, lookupPk, expectedValues, null);
        String expectedHash = md5(expectedValues);
        String actualHash = md5(actualValues);
        if (expectedHash.equals(actualHash)) {
            return new ShardComparison(shardIndex, expectedValues.size(), expectedHash, actualHash,
                    true, Collections.emptyList());
        }
        List<Object> missing = valuesMissingFrom(expectedValues, actualValues);
        for (Object value : missing) ValidationDetails.add(context, "MISSING_TARGET_ROW", canonicalValue(value), null, value, null);
        return new ShardComparison(shardIndex, expectedValues.size(), expectedHash, actualHash, false, missing);
    }

    private ReverseComparison collectUnexpectedTargetValues(Connection targetConnection, String targetTable,
                                                             String targetPk, Connection sourceConnection,
                                                             String sourceTable, String sourcePk, int shardSize,
                                                             List<String> diffDetails, ValidationContext context) throws Exception {
        long unexpectedCount = 0;
        int shardIndex = 0;
        try (Statement targetStmt = targetConnection.createStatement()) {
            targetStmt.setFetchSize(shardSize);
            try (ResultSet targetRs = targetStmt.executeQuery("SELECT " + targetPk + " FROM " + targetTable
                    + " ORDER BY " + targetPk)) {
                List<Object> targetValues = new ArrayList<>(shardSize);
                while (targetRs.next()) {
                    targetValues.add(targetRs.getObject(1));
                    if (targetValues.size() == shardSize) {
                        unexpectedCount += appendUnexpectedDetail(sourceConnection, sourceTable, sourcePk,
                                targetValues, shardIndex, diffDetails, context);
                        shardIndex++;
                        targetValues.clear();
                    }
                }
                if (!targetValues.isEmpty()) {
                    unexpectedCount += appendUnexpectedDetail(sourceConnection, sourceTable, sourcePk,
                            targetValues, shardIndex, diffDetails, context);
                    shardIndex++;
                }
            }
        }
        return new ReverseComparison(shardIndex, unexpectedCount);
    }

    private long appendUnexpectedDetail(Connection sourceConnection, String sourceTable, String sourcePk,
                                        List<Object> targetValues, int shardIndex, List<String> diffDetails, ValidationContext context) throws Exception {
        List<Object> sourceValues = selectValuesByPrimaryKey(sourceConnection, sourceTable, sourcePk, targetValues, context.getSourcePredicate());
        String targetHash = md5(targetValues);
        String sourceHash = md5(sourceValues);
        if (targetHash.equals(sourceHash)) {
            return 0;
        }
        List<Object> unexpected = valuesMissingFrom(targetValues, sourceValues);
        if (!unexpected.isEmpty()) {
            for (Object value : unexpected) ValidationDetails.add(context, "UNEXPECTED_TARGET_ROW", canonicalValue(value), null, null, value);
            if (diffDetails.size() < ValidationDetails.LIMIT) diffDetails.add(new ShardComparison(shardIndex, targetValues.size(), targetHash, sourceHash,
                    false, unexpected).describe("目标端多余主键"));
        }
        return unexpected.size();
    }

    private List<Object> selectValuesByPrimaryKey(Connection connection, String table, String primaryKey,
                                                   List<Object> values, String predicate) throws Exception {
        if (values.isEmpty()) {
            return Collections.emptyList();
        }
        String placeholders = String.join(", ", Collections.nCopies(values.size(), "?"));
        String sql = "SELECT " + primaryKey + " FROM " + table + " WHERE " + primaryKey
                + " IN (" + placeholders + ")" + ValidationQueryScope.and(predicate);
        List<Object> result = new ArrayList<>(values.size());
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            for (int i = 0; i < values.size(); i++) {
                ps.setObject(i + 1, values.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(rs.getObject(1));
                }
            }
        }
        return result;
    }

    /** 返回 expected 中没有出现在 actual 的真实键值，按多重集合比较以防异常数据重复。 */
    private List<Object> valuesMissingFrom(List<Object> expected, List<Object> actual) throws Exception {
        Map<String, Integer> actualCounts = new HashMap<>();
        for (Object value : actual) {
            String key = canonicalValue(value);
            actualCounts.put(key, actualCounts.getOrDefault(key, 0) + 1);
        }
        List<Object> missing = new ArrayList<>();
        for (Object value : expected) {
            String key = canonicalValue(value);
            int count = actualCounts.getOrDefault(key, 0);
            if (count == 0) {
                missing.add(value);
            } else if (count == 1) {
                actualCounts.remove(key);
            } else {
                actualCounts.put(key, count - 1);
            }
        }
        return missing;
    }

    private long getCount(Connection conn, String table, String predicate) throws Exception {
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM " + table + ValidationQueryScope.where(predicate))) {
            if (!rs.next()) throw new java.sql.SQLException("COUNT returned no row");
            long count = rs.getLong(1);
            if (rs.wasNull() || count < 0) throw new java.sql.SQLException("COUNT returned an invalid value");
            return count;
        }
    }

    private String md5(List<Object> values) throws Exception {
        List<String> canonicalValues = new ArrayList<>(values.size());
        for (Object value : values) {
            canonicalValues.add(canonicalValue(value));
        }
        Collections.sort(canonicalValues);

        MessageDigest digest = MessageDigest.getInstance("MD5");
        for (String value : canonicalValues) {
            // 长度前缀避免 ["1", "23"] 与 ["12", "3"] 之类的拼接歧义。
            byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
            digest.update((utf8.length + ":").getBytes(StandardCharsets.US_ASCII));
            digest.update(utf8);
            digest.update((byte) ';');
        }
        StringBuilder result = new StringBuilder();
        for (byte b : digest.digest()) {
            result.append(String.format("%02x", b & 0xff));
        }
        return result.toString();
    }

    /**
     * 将可能由不同 JDBC 驱动返回的主键值转为稳定且带类型边界的表示。
     * 数值去除无意义尾零；Timestamp 使用 epochSecond+nanos；二进制值使用十六进制而非
     * {@code byte[].toString()} 的对象标识，后者会造成同值二进制主键误报。
     */
    private String canonicalValue(Object value) throws Exception {
        if (value == null) {
            return "null";
        }
        if (value instanceof byte[]) {
            return "binary:" + toHex((byte[]) value);
        }
        if (value instanceof ByteBuffer) {
            ByteBuffer buffer = ((ByteBuffer) value).duplicate();
            byte[] bytes = new byte[buffer.remaining()];
            buffer.get(bytes);
            return "binary:" + toHex(bytes);
        }
        if (value instanceof Blob) {
            return "binary:" + blobToHex((Blob) value);
        }
        if (value instanceof Timestamp) {
            Timestamp timestamp = (Timestamp) value;
            Instant instant = timestamp.toInstant();
            return "timestamp:" + instant.getEpochSecond() + ":" + timestamp.getNanos();
        }
        if (value instanceof java.sql.Date) {
            return "date:" + ((java.sql.Date) value).toLocalDate();
        }
        if (value instanceof java.sql.Time) {
            return "time:" + ((java.sql.Time) value).toLocalTime();
        }
        if (value instanceof OffsetDateTime) {
            Instant instant = ((OffsetDateTime) value).toInstant();
            return "timestamp:" + instant.getEpochSecond() + ":" + instant.getNano();
        }
        if (value instanceof ZonedDateTime) {
            Instant instant = ((ZonedDateTime) value).toInstant();
            return "timestamp:" + instant.getEpochSecond() + ":" + instant.getNano();
        }
        if (value instanceof LocalDateTime) {
            return "local-timestamp:" + value;
        }
        if (value instanceof LocalDate) {
            return "date:" + value;
        }
        if (value instanceof LocalTime || value instanceof OffsetTime) {
            return "time:" + value;
        }
        if (value instanceof java.util.Date) {
            return "instant:" + ((java.util.Date) value).getTime();
        }
        if (value instanceof BigDecimal) {
            return "number:" + normalizeDecimal((BigDecimal) value);
        }
        if (value instanceof BigInteger) {
            return "number:" + value;
        }
        if (value instanceof Number) {
            return "number:" + normalizeNumber((Number) value);
        }
        return "text:" + value;
    }

    private String normalizeNumber(Number value) {
        if (value instanceof Double || value instanceof Float) {
            double decimal = value.doubleValue();
            if (Double.isNaN(decimal) || Double.isInfinite(decimal)) {
                return value.getClass().getSimpleName() + ":" + value;
            }
            return normalizeDecimal(BigDecimal.valueOf(decimal));
        }
        return normalizeDecimal(new BigDecimal(value.toString()));
    }

    private String normalizeDecimal(BigDecimal value) {
        BigDecimal normalized = value.stripTrailingZeros();
        return normalized.signum() == 0 ? "0" : normalized.toPlainString();
    }

    private String blobToHex(Blob blob) throws Exception {
        StringBuilder hex = new StringBuilder();
        try (InputStream stream = blob.getBinaryStream()) {
            byte[] buffer = new byte[4096];
            int read;
            while ((read = stream.read(buffer)) != -1) {
                appendHex(hex, buffer, read);
            }
        } catch (IOException e) {
            throw new IOException("无法读取二进制主键", e);
        }
        return hex.toString();
    }

    private String toHex(byte[] bytes) {
        StringBuilder hex = new StringBuilder(bytes.length * 2);
        appendHex(hex, bytes, bytes.length);
        return hex.toString();
    }

    private void appendHex(StringBuilder hex, byte[] bytes, int length) {
        for (int i = 0; i < length; i++) {
            hex.append(Character.forDigit((bytes[i] >>> 4) & 0x0f, 16));
            hex.append(Character.forDigit(bytes[i] & 0x0f, 16));
        }
    }

    private ValidationResult failedResult(long start, String detail) {
        return ValidationResult.builder()
                .checkType(getCheckType())
                .result(3)
                .errorKey(detail)
                .durationMs(System.currentTimeMillis() - start)
                .build();
    }

    private final class ShardComparison {
        private final int shardIndex;
        private final int expectedSize;
        private final String expectedHash;
        private final String actualHash;
        private final boolean matches;
        private final List<Object> missingValues;

        private ShardComparison(int shardIndex, int expectedSize, String expectedHash, String actualHash,
                                boolean matches, List<Object> missingValues) {
            this.shardIndex = shardIndex;
            this.expectedSize = expectedSize;
            this.expectedHash = expectedHash;
            this.actualHash = actualHash;
            this.matches = matches;
            this.missingValues = missingValues;
        }

        private String describe(String direction) throws Exception {
            StringBuilder detail = new StringBuilder(String.format(
                    "%s: 分片=%d, size=%d, expected_md5=%s, actual_md5=%s, count=%d, keys=",
                    direction, shardIndex, expectedSize, expectedHash, actualHash, missingValues.size()));
            detail.append('[');
            int limit = Math.min(missingValues.size(), DETAIL_VALUE_LIMIT);
            for (int i = 0; i < limit; i++) {
                if (i > 0) detail.append(", ");
                detail.append(canonicalValue(missingValues.get(i)));
            }
            if (missingValues.size() > limit) {
                detail.append(", ...+").append(missingValues.size() - limit);
            }
            return detail.append(']').toString();
        }
    }

    private static final class ReverseComparison {
        private final int shardCount;
        private final long unexpectedCount;

        private ReverseComparison(int shardCount, long unexpectedCount) {
            this.shardCount = shardCount;
            this.unexpectedCount = unexpectedCount;
        }
    }
}

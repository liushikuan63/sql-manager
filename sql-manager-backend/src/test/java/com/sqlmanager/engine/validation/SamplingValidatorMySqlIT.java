package com.sqlmanager.engine.validation;

import com.sqlmanager.engine.validation.ValidationExecutor.ValidationContext;
import com.sqlmanager.engine.validation.ValidationExecutor.ValidationResult;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.*;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Explicit -Dtest=SamplingValidatorMySqlIT -Ddf28.variant=baseline|candidate only.
 * Run unchanged on both revisions with a dedicated, disposable MySQL 8 database (df28_it).
 * The first call uses fresh sessions, not a cold server; later calls reuse the same sessions.
 * Only validate(), including query/control overhead, is timed. No DDL/DML inside the measurement.
 */
class SamplingValidatorMySqlIT {
    private static final int SAMPLE = 1000;
    private static final int BATCH = 200;
    private static final int ROUNDS = 4;
    private static final long KEY_BASE = 1L << 53;

    @Test
    void measureBoundLookupsAndVerifyResultsOnMySql8() throws Exception {
        String variant = System.getProperty("df28.variant");
        assertTrue("baseline".equals(variant) || "candidate".equals(variant), "require -Ddf28.variant=baseline|candidate");
        assertTrue(required("DF28_MYSQL_CONTAINER").matches("df28-[A-Za-z0-9_-]+"), "dedicated container required");
        String portText = required("DF28_MYSQL_PORT");
        assertTrue(portText.matches("[1-9][0-9]{4}") && Integer.parseInt(portText) <= 65535, "high port required");
        assertTrue("df28_it".equals(required("DF28_MYSQL_DATABASE")), "dedicated database required");
        String url = "jdbc:mysql://127.0.0.1:" + portText + "/df28_it?connectTimeout=5000&socketTimeout=60000"
                + "&rewriteBatchedStatements=true&connectionTimeZone=UTC&useServerPrepStmts=false";
        String run = "df28_sample_" + UUID.randomUUID().toString().replace("-", "");
        int recorded = 0;
        try {
            for (boolean text : new boolean[]{false, true}) {
                String src = run + (text ? "_text_src" : "_num_src");
                String dst = run + (text ? "_text_dst" : "_num_dst");
                // MySQL cannot reopen a temporary table in another branch of the same UNION.
                // Use fresh, non-reused names; the disposable container owns their lifecycle.
                try (Connection setup = open(url)) {
                    populate(setup, src, text, false);
                    populate(setup, dst, text, true);
                }
                for (int delayMs : new int[]{0, 2}) {
                    try (Connection source = open(url); Connection target = open(url)) {
                        for (int round = 0; round < ROUNDS; round++) {
                            measure(variant, text, delayMs, round, source, target, src, dst);
                            recorded++;
                        }
                    }
                }
            }
        } catch (SQLException e) {
            // Do not emit URLs, credentials or SQL text in failure evidence.
            fail("MySQL IT failed, SQLState=" + e.getSQLState() + ", errorCode=" + e.getErrorCode() + ", recorded=" + recorded);
        }
        assertEquals(4 * ROUNDS, recorded);
        System.out.printf("DF28_MYSQL_PERF=END variant=%s recorded=%d failures=0%n", variant, recorded);
    }

    private static String required(String name) {
        String value = System.getenv(name);
        assertTrue(value != null && !value.trim().isEmpty(), "missing " + name);
        return value;
    }

    private static Connection open(String url) throws SQLException {
        Connection connection = DriverManager.getConnection(url, required("DF28_MYSQL_USER"), required("DF28_MYSQL_PASSWORD"));
        try {
            DatabaseMetaData metadata = connection.getMetaData();
            assertTrue("MySQL".equals(metadata.getDatabaseProductName()) && metadata.getDatabaseMajorVersion() == 8);
            assertTrue("df28_it".equals(connection.getCatalog()));
            return connection;
        } catch (SQLException | AssertionError e) {
            connection.close();
            throw e;
        }
    }

    private static Object key(boolean text, int n, boolean target) {
        if (!text) return KEY_BASE + n;
        // Two source keys match one target row under its collation; field equality stays strict.
        if (n == 7) return target ? "k0007a" : "k0007A";
        if (n == 8 && !target) return "k0007a";
        if (n == 10) return "k0010'x";
        return String.format(Locale.ROOT, "k%04d", n);
    }

    private static void populate(Connection connection, String table, boolean text, boolean target) throws SQLException {
        String type = text ? "VARCHAR(32) CHARACTER SET utf8mb4 COLLATE " + (target ? "utf8mb4_general_ci" : "utf8mb4_bin") : "BIGINT";
        try (Statement ddl = connection.createStatement()) {
            ddl.execute("CREATE TABLE " + table + " (id " + type + " PRIMARY KEY, note VARCHAR(24), payload VARBINARY(4))");
        }
        try (PreparedStatement insert = connection.prepareStatement("INSERT INTO " + table + " VALUES (?, ?, ?)")) {
            for (int n = 1; n <= SAMPLE + 1; n++) {
                insert.setObject(1, key(text, target && n == 999 ? 1002 : n, target));
                String note = n == 200 || n == 199 ? null : "ok";
                if (target && (n == 200 || n >= 1000)) note = "changed";
                if (target && n == 201) note = null;
                insert.setString(2, note);
                insert.setBytes(3, target && n == 200 ? new byte[]{0} : new byte[]{1, -1});
                insert.addBatch();
            }
            assertEquals(SAMPLE + 1, insert.executeBatch().length);
        }
    }

    private static void measure(String variant, boolean text, int delayMs, int round,
                                Connection source, Connection target, String src, String dst) throws SQLException {
        boolean baseline = variant.equals("baseline");
        ValidationControl control = new ValidationControl(60000, 30);
        Probe probe = new Probe(delayMs, baseline ? 1 : BATCH, text);
        ValidationContext context = ValidationContext.builder().taskId(1L).sampleSize(SAMPLE)
                .sourceConnection(control.wrap(source, Runnable::run)).targetConnection(control.wrap(probe.wrap(target), Runnable::run))
                .srcDbType("MYSQL").destDbType("MYSQL").srcTable(src).destTable(dst)
                .primaryKeyColumns(java.util.Collections.singletonList("id")).build();
        SamplingValidator validator = new SamplingValidator();
        long sourceBefore = selects(source), targetBefore = selects(target);
        long start = System.nanoTime();
        ValidationResult result = validator.validate(context);
        long elapsed = System.nanoTime() - start;
        long sourceSelects = selects(source) - sourceBefore, targetSelects = selects(target) - targetBefore;
        assertEquals(2, sourceSelects); // count + ordered prefix
        assertEquals(1 + probe.executions, targetSelects); // count + actual lookups
        assertEquals(baseline ? SAMPLE : SAMPLE / BATCH, probe.executions);
        assertEquals(SAMPLE, probe.binds);
        assertTrue(probe.waitNs >= TimeUnit.MILLISECONDS.toNanos((long) delayMs * probe.executions));
        assertTrue(elapsed >= probe.waitNs);
        assertResult(text, result);
        System.out.printf(Locale.ROOT, "DF28_MYSQL_PERF=ROUND variant=%s key=%s delayMs=%d round=%d session=%s "
                        + "rows=%d srcSelects=%d dstSelects=%d lookups=%d params=%d elapsedNs=%d injectedNs=%d diffs=%d%n",
                variant, text ? "text" : "integer", delayMs, round, round == 0 ? "cold" : "warm", result.getSampledRows(),
                sourceSelects, targetSelects, probe.executions, probe.binds, elapsed, probe.waitNs, result.getDiffCount());
    }

    private static long selects(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery("SHOW SESSION STATUS LIKE 'Com_select'")) {
            assertTrue(rs.next());
            long count = rs.getLong(2);
            assertFalse(rs.wasNull());
            assertFalse(rs.next());
            return count;
        }
    }

    private static void assertResult(boolean text, ValidationResult result) {
        assertEquals(2, result.getResult());
        assertEquals(SAMPLE + 1, result.getSrcCount());
        assertEquals(SAMPLE + 1, result.getDestCount());
        assertEquals(SAMPLE, result.getSampledRows());
        assertEquals(text ? 6 : 5, result.getDiffCount());
        assertFalse(result.isDetailsTruncated());
        List<Map<String, Object>> details = result.getDetails();
        assertEquals(result.getDiffCount(), details.size());
        int i = 0;
        if (text) check(details.get(i++), text, 7, "id", "k0007A", "k0007a");
        check(details.get(i++), text, 200, "note", null, "changed");
        check(details.get(i++), text, 200, "payload", "0x01ff", "0x00");
        check(details.get(i++), text, 201, "note", "ok", null);
        check(details.get(i++), text, 999, null, key(text, 999, false).toString(), null);
        check(details.get(i), text, 1000, "note", "ok", "changed");
    }

    private static void check(Map<String, Object> detail, boolean text, int n, String column, String src, String dst) {
        assertTrue(Objects.equals(column == null ? "MISSING_TARGET_ROW" : "FIELD_MISMATCH", detail.get("diffType")));
        assertTrue(Objects.equals(key(text, n, false).toString(), detail.get("pkValue")));
        assertTrue(Objects.equals(column, detail.get("column")));
        assertTrue(Objects.equals(src, detail.get("srcValue")));
        assertTrue(Objects.equals(dst, detail.get("destValue")));
    }

    /** Synthetic delay once per target lookup (not count); also count completed JDBC executions and bound arguments. */
    private static final class Probe {
        final int delayMs, batchSize;
        final boolean text;
        int binds, executions;
        long waitNs;

        Probe(int delayMs, int batchSize, boolean text) {
            this.delayMs = delayMs;
            this.batchSize = batchSize;
            this.text = text;
        }

        Connection wrap(Connection target) {
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                    (proxy, method, args) -> {
                        if (!method.getName().equals("prepareStatement")) return invoke(target, method, args);
                        String sql = (String) args[0];
                        assertEquals(batchSize, sql.chars().filter(c -> c == '?').count());
                        if (batchSize > 1) assertTrue(text ? !sql.contains(" JOIN ") && sql.contains(" UNION ALL ") : sql.contains(" JOIN "));
                        PreparedStatement real = (PreparedStatement) invoke(target, method, args);
                        return Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(), new Class<?>[]{PreparedStatement.class},
                                (p, m, a) -> {
                                    if (m.getName().equals("setObject")) assertEquals(1 + binds++ % batchSize, a[0]);
                                    if (!m.getName().equals("executeQuery")) return invoke(real, m, a);
                                    assertEquals((executions + 1) * batchSize, binds);
                                    if (delayMs > 0) delay();
                                    Object result = invoke(real, m, a);
                                    executions++;
                                    return result;
                                });
                    });
        }

        private void delay() throws SQLException {
            long start = System.nanoTime(), requested = TimeUnit.MILLISECONDS.toNanos(delayMs);
            long remaining = requested;
            do {
                if (Thread.currentThread().isInterrupted()) throw new SQLTimeoutException("sampling IT interrupted");
                LockSupport.parkNanos(remaining);
                remaining = requested - (System.nanoTime() - start);
            } while (remaining > 0);
            waitNs += System.nanoTime() - start;
        }

        private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
            try { return method.invoke(target, args); }
            catch (InvocationTargetException failure) { throw failure.getCause(); }
        }
    }
}

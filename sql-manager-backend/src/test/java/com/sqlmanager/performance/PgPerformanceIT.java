package com.sqlmanager.performance;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sqlmanager.engine.validation.SamplingValidator;
import com.sqlmanager.engine.validation.ValidationExecutor.ValidationContext;
import com.sqlmanager.engine.validation.ValidationExecutor.ValidationResult;
import com.sqlmanager.service.workbench.SqlWorkbenchService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.postgresql.PGProperty;

import java.io.BufferedWriter;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Opt-in only. In both trees: -Dtest=PgPerformanceIT -Ddf28.variant=baseline|candidate
 * -Ddf28.revision=<tree-label> "-DargLine=-Xms256m -Xmx512m -XX:ActiveProcessorCount=2".
 * Run fresh forks in ABBA order. First = first use of this workload in this fork; neither PG
 * buffers nor OS caches are flushed. See target/df28-perf/*.jsonl, including failed attempts.
 */
class PgPerformanceIT {
    static final ObjectMapper JSON = new ObjectMapper();
    private static final int ROUNDS = 4;
    private static final int SAMPLE = 1000;
    private static final List<Integer> KEYS = IntStream.rangeClosed(1, SAMPLE).boxed().collect(Collectors.toList());
    private final String schema = "df28_perf_" + UUID.randomUUID().toString().replace("-", "");
    private final String variant = System.getProperty("df28.variant", "");
    private final boolean baseline = "baseline".equals(variant);
    private final List<Executable> attempts = new ArrayList<>();
    private BufferedWriter log;
    private String url;
    private int recorded;
    private int failed;

    @Test
    void postgres16Comparison() throws Exception {
        String revision = System.getProperty("df28.revision", "");
        assertTrue(baseline || "candidate".equals(variant), "set -Ddf28.variant=baseline or candidate");
        assertTrue(revision.matches("[a-zA-Z0-9._-]{1,80}"), "set -Ddf28.revision=<tree-label>");
        url = localUrl(required("DF28_PG_CONTAINER"), required("DF28_PG_DATABASE"), required("DF28_PG_PORT"));
        Path file = Files.createTempFile(Files.createDirectories(Paths.get("target", "df28-perf")),
                variant + "-" + revision + "-", ".jsonl");
        System.out.println("DF28_PERF=" + file.toAbsolutePath());
        try (BufferedWriter out = Files.newBufferedWriter(file, UTF_8); Connection owner = connect(null, null)) {
            log = out;
            assertEquals("PostgreSQL", owner.getMetaData().getDatabaseProductName());
            assertEquals(16, owner.getMetaData().getDatabaseMajorVersion());
            assertEquals("df28_it", owner.getCatalog());
            write(fields("type", "run", "revision", revision, "variant", variant,
                    "samplingClassSha256", fingerprint(SamplingValidator.class),
                    "exportClassSha256", fingerprint(SqlWorkbenchService.class),
                    "serverVersion", owner.getMetaData().getDatabaseProductVersion(),
                    "driver", owner.getMetaData().getDriverVersion(), "jdk", System.getProperty("java.runtime.version"),
                    "os", System.getProperty("os.name"), "processors", Runtime.getRuntime().availableProcessors(),
                    "heapMaxBytes", Runtime.getRuntime().maxMemory(), "concurrency", 1, "rounds", ROUNDS,
                    "schema", schema, "cache", "first use per workload in fork; no PG/OS cache flush"));
            // The owner is a disposable PG16 container. Never remove or reuse an existing namespace.
            try (Statement s = owner.createStatement()) {
                s.execute("CREATE SCHEMA " + schema);
                createSamplingData(s);
                PgWideExport.createData(s, schema);
            }
            for (int i = 0; i < ROUNDS; i++) {
                for (int delay : new int[]{0, 2}) {
                    add("sampling", i, row -> sample(row, delay));
                }
                for (String format : new String[]{"CSV", "JSON"}) {
                    add("wide", i, row -> export(owner, row, format, PgWideExport.Case.WIDE));
                }
            }
            for (String format : new String[]{"CSV", "JSON"}) {
                for (PgWideExport.Case mode : Arrays.asList(PgWideExport.Case.UNDER, PgWideExport.Case.EXACT,
                        PgWideExport.Case.OTHER_SCHEMA, PgWideExport.Case.CANCEL)) {
                    add(mode.name(), -1, row -> export(owner, row, format, mode));
                }
            }
            try {
                assertAll("PG16 workloads", attempts);
                assertEquals(ROUNDS * 4 + 8, recorded);
            } finally {
                write(fields("type", "end", "planned", attempts.size(), "recorded", recorded, "failures", failed));
            }
        }
    }

    private void createSamplingData(Statement s) throws Exception {
        s.execute("CREATE TABLE " + schema + ".src (id integer PRIMARY KEY, label text, payload bytea)");
        s.execute("CREATE TABLE " + schema + ".dst (LIKE " + schema + ".src INCLUDING ALL)");
        assertEquals(1001, s.executeUpdate("INSERT INTO " + schema + ".src SELECT i, "
                + "CASE WHEN i%7<>0 THEN 'v'||i END, decode('00ff','hex') "
                + "FROM generate_series(1,1001) AS g(i) ORDER BY i DESC"));
        assertEquals(1000, s.executeUpdate("INSERT INTO " + schema + ".dst SELECT id, "
                + "CASE id WHEN 7 THEN 'present' WHEN 201 THEN NULL WHEN 999 THEN 'v999 ' "
                + "WHEN 1000 THEN 'last' WHEN 1001 THEN 'outside' ELSE label END, "
                + "CASE WHEN id IN (199,999) THEN decode('0102','hex') ELSE payload END "
                + "FROM " + schema + ".src WHERE id<>200 ORDER BY id DESC"));
    }

    private void sample(Map<String, Object> row, int delay) throws Exception {
        row.put("injectedMsPerTargetLookup", delay);
        try (Connection source = connect(schema, PgPerfWire.Side.SOURCE);
             Connection target = connect(schema, PgPerfWire.Side.TARGET)) {
            PgStatementProbe src = new PgStatementProbe(0, true);
            PgStatementProbe dst = new PgStatementProbe(delay);
            ValidationContext context = ValidationContext.builder().taskId(1L)
                    .sourceConnection(src.wrap(source)).targetConnection(dst.wrap(target))
                    .srcDbType("POSTGRESQL").destDbType("POSTGRESQL").srcSchema(schema).destSchema(schema)
                    .srcTable("src").destTable("dst").primaryKeyColumns(Collections.singletonList("id"))
                    .sampleSize(SAMPLE).build();
            SamplingValidator validator = new SamplingValidator();
            long sourceStart = PgPerfWire.Side.SOURCE.bytes.get();
            long targetStart = PgPerfWire.Side.TARGET.bytes.get();
            long start = System.nanoTime();
            ValidationResult result;
            try {
                result = validator.validate(context);
            } finally {
                row.put("elapsedNs", System.nanoTime() - start);
                row.put("sourceRxBytes", PgPerfWire.Side.SOURCE.bytes.get() - sourceStart);
                row.put("targetRxBytes", PgPerfWire.Side.TARGET.bytes.get() - targetStart);
                row.put("actualDelayNs", dst.delayNs);
                row.put("sourceSql", src.queries);
                row.put("targetSql", dst.queries);
                row.put("targetLookups", dst.batchSizes.size());
                row.put("batchSizes", dst.batchSizes);
                row.put("sourceSampleKeys", src.sourceKeys);
                row.put("sampleKeysBound", dst.keys);
            }
            row.put("sampledRows", result.getSampledRows());
            row.put("sourceCount", result.getSrcCount());
            row.put("targetCount", result.getDestCount());
            row.put("diffCount", result.getDiffCount());
            row.put("details", result.getDetails());
            row.put("result", result.getResult());
            assertEquals(2, result.getResult(), result.getErrorKey());
            assertEquals(1001, result.getSrcCount());
            assertEquals(1000, result.getDestCount());
            assertEquals(Long.valueOf(SAMPLE), result.getSampledRows());
            assertEquals(7, result.getDiffCount());
            assertFalse(result.isDetailsTruncated());
            assertEquals(expectedDifferences(), result.getDetails());
            assertEquals(2, src.queries); // one count, one ordered prefix
            int lookups = baseline ? SAMPLE : 5;
            assertEquals(1 + lookups, dst.queries); // one count in addition to each lookup
            assertEquals(Collections.nCopies(lookups, SAMPLE / lookups), dst.batchSizes);
            assertEquals(KEYS, src.sourceKeys);
            assertEquals(src.sourceKeys, dst.keys);
            assertTrue((long) row.get("sourceRxBytes") > SAMPLE);
            assertTrue((long) row.get("targetRxBytes") > SAMPLE);
            assertEquals(delay > 0, dst.delayNs > 0);
        }
    }

    private static List<Map<String, Object>> expectedDifferences() {
        return Arrays.asList(diff("FIELD_MISMATCH", "7", "label", null, "present"),
                diff("FIELD_MISMATCH", "199", "payload", "0x00ff", "0x0102"),
                diff("MISSING_TARGET_ROW", "200", null, "200", null),
                diff("FIELD_MISMATCH", "201", "label", "v201", null),
                diff("FIELD_MISMATCH", "999", "label", "v999", "v999 "),
                diff("FIELD_MISMATCH", "999", "payload", "0x00ff", "0x0102"),
                diff("FIELD_MISMATCH", "1000", "label", "v1000", "last"),
                diff("ROW_COUNT_MISMATCH", null, null, "1001", "1000"));
    }

    private static Map<String, Object> diff(String type, String key, String column, String src, String dst) {
        return fields("diffType", type, "pkValue", key, "column", column, "srcValue", src, "destValue", dst);
    }

    private void export(Connection owner, Map<String, Object> row, String format, PgWideExport.Case mode) throws Exception {
        row.put("format", format);
        String initial = mode == PgWideExport.Case.OTHER_SCHEMA ? schema + "_other" : schema;
        try (Connection connection = connect(initial, null)) {
            assertEquals(initial, connection.getSchema());
            PgWideExport.measure(owner, connection, schema, format, mode, baseline, row);
        }
    }

    private Connection connect(String currentSchema, PgPerfWire.Side side) throws Exception {
        Properties settings = new Properties();
        PGProperty.USER.set(settings, required("DF28_PG_USER"));
        PGProperty.PASSWORD.set(settings, required("DF28_PG_PASSWORD"));
        settings.setProperty("connectTimeout", "5");
        settings.setProperty("socketTimeout", "30");
        if (currentSchema != null) settings.setProperty("currentSchema", currentSchema);
        if (side != null) {
            settings.setProperty("socketFactory", PgPerfWire.class.getName());
            settings.setProperty("socketFactoryArg", side.name());
        }
        return DriverManager.getConnection(url, settings);
    }

    private static String required(String key) {
        String value = System.getenv(key);
        assertTrue(value != null && !value.trim().isEmpty(), "Missing " + key);
        return value;
    }

    private static String localUrl(String container, String database, String port) {
        assertTrue(container.matches("df28-[a-zA-Z0-9_.-]+"));
        assertEquals("df28_it", database);
        assertTrue(port.matches("[1-9][0-9]{4}") && Integer.parseInt(port) <= 65535);
        return "jdbc:postgresql://127.0.0.1:" + port + "/df28_it";
    }

    private static String fingerprint(Class<?> type) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = type.getResourceAsStream(type.getSimpleName() + ".class")) {
            byte[] buf = new byte[8192];
            int len;
            while ((len = in.read(buf)) >= 0) digest.update(buf, 0, len);
        }
        return hex(digest.digest());
    }

    static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder();
        for (byte b : bytes) out.append(String.format("%02x", b & 255));
        return out.toString();
    }

    private interface Measurement {
        void run(Map<String, Object> row) throws Exception;
    }

    private void add(String name, int round, Measurement measurement) {
        attempts.add(() -> {
            Map<String, Object> row = fields("type", "sample", "scenario", name, "round", round,
                    "phase", round < 0 ? "control" : round == 0 ? "first" : "warm");
            try {
                measurement.run(row);
                row.put("ok", true);
            } catch (Throwable ex) {
                failed++;
                row.put("ok", false);
                row.put("failureType", ex.getClass().getName());
                throw ex;
            } finally {
                write(row);
                recorded++;
            }
        });
    }

    private void write(Map<String, Object> row) throws Exception {
        log.write(JSON.writeValueAsString(row));
        log.newLine();
        log.flush();
    }

    private static Map<String, Object> fields(Object... pairs) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) out.put((String) pairs[i], pairs[i + 1]);
        return out;
    }

    @Test
    void rejectsFileCorruptionAndCountsOnlyExecutedBatchesAndReceivedBytes() throws Exception {
        String payload = String.join("", Collections.nCopies(2048, "x"));
        String csv = "id,marker,payload\n1,ALPHA," + payload + "\n";
        String json = JSON.writeValueAsString(Arrays.asList(fields("id", "1", "marker", "ALPHA", "payload", payload),
                fields("id", "2", "marker", "ALPHA", "payload", payload)));
        assertThrows(AssertionError.class, () -> PgWideExport.verifyFile("CSV", csv, "OMEGA"));
        assertThrows(AssertionError.class, () -> PgWideExport.verifyFile("JSON", json.replace('2', '1'), "ALPHA"));
        assertEquals(1, PgWideExport.verifyFile("CSV", csv, "ALPHA"));
        assertEquals(2, PgWideExport.verifyFile("JSON", json, "ALPHA"));

        AtomicLong count = new AtomicLong();
        try (InputStream in = PgPerfWire.count(new ByteArrayInputStream(new byte[]{0, 5, 6}), count)) {
            assertEquals(0L, count.get());
            assertEquals(0, in.read());
            assertEquals(2, in.read(new byte[6]));
            assertEquals(-1, in.read());
            assertEquals(3L, count.get());
        }
        Connection db = mock(Connection.class);
        PreparedStatement prepared = mock(PreparedStatement.class);
        when(db.prepareStatement("lookup")).thenReturn(prepared);
        PgStatementProbe meter = new PgStatementProbe(0);
        try (PreparedStatement stmt = meter.wrap(db).prepareStatement("lookup")) {
            stmt.setObject(2, 31);
            stmt.setObject(1, 19);
            assertEquals(0, meter.queries);
            stmt.executeQuery();
        }
        verify(prepared).executeQuery();
        assertEquals(1, meter.queries);
        assertEquals(Arrays.asList(19, 31), meter.keys);
        assertEquals(Collections.singletonList(2), meter.batchSizes);

        Statement query = mock(Statement.class);
        ResultSet cursor = mock(ResultSet.class);
        ResultSetMetaData meta = mock(ResultSetMetaData.class);
        when(db.createStatement()).thenReturn(query);
        when(query.executeQuery("prefix")).thenReturn(cursor);
        when(cursor.getMetaData()).thenReturn(meta);
        when(meta.getColumnLabel(1)).thenReturn("id");
        when(cursor.next()).thenReturn(true, true, false);
        when(cursor.getInt(1)).thenReturn(5, 11);
        PgStatementProbe source = new PgStatementProbe(0, true);
        try (Statement stmt = source.wrap(db).createStatement(); ResultSet rs = stmt.executeQuery("prefix")) {
            assertTrue(source.sourceKeys.isEmpty());
            assertTrue(rs.next());
            assertEquals(Collections.singletonList(5), source.sourceKeys);
            assertTrue(rs.next());
            assertFalse(rs.next());
            assertEquals(Arrays.asList(5, 11), source.sourceKeys);
        }
    }

    @Test
    void refusesUnscopedDatabasesBeforeOpeningConnections() {
        assertEquals("jdbc:postgresql://127.0.0.1:10000/df28_it", localUrl("df28-ok", "df28_it", "10000"));
        assertThrows(AssertionError.class, () -> localUrl("other", "df28_it", "10000"));
        assertThrows(AssertionError.class, () -> localUrl("df28-ok", "postgres", "10000"));
        for (String port : Arrays.asList("5432", "10000/other", "65536")) {
            assertThrows(AssertionError.class, () -> localUrl("df28-ok", "df28_it", port));
        }
    }
}

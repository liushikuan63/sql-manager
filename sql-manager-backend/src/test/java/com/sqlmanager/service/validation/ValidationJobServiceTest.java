package com.sqlmanager.service.validation;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.entity.*;
import com.sqlmanager.mapper.*;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ValidationJobServiceTest {

    @Test
    void asynchronousJobPersistsItsScopeAndCompletesTheSameReport() throws Exception {
        try (Fixture f = new Fixture(true)) {
            Gate gate = f.blockFirstCount();
            f.task(1).setWhereCondition("state = 'READY'");
            Result<?> accepted = f.service.submit(1L, async(1));
            assertEquals(0, accepted.getCode());
            ValidationReportView pending = (ValidationReportView) accepted.getData();
            assertEquals(pending.getReportId(), pending.getJobId());
            assertEquals(0, pending.getResult());
            assertTrue(gate.entered.await(2, TimeUnit.SECONDS));
            assertEquals(0, f.reports.selectById(pending.getId()).getResult());
            assertTrue(gate.queryTimeout.get() > 0);
            assertTrue(gate.networkTimeout.get() > 0);
            gate.release.countDown();

            ValidationReportView completed = f.awaitTerminal(pending.getId());
            assertEquals("SUCCEEDED", completed.getStatus()); assertEquals(1, completed.getResult());
            assertEquals(1L, completed.getSrcCount()); assertEquals(1L, completed.getDestCount());
            f.task(1).setWhereCondition("state = 'OTHER'");
            Map<?, ?> source = (Map<?, ?>) f.service.detail(pending.getId()).getScope().get("source");
            assertEquals("state = 'READY'", source.get("whereCondition"));
            assertEquals("FULL_TARGET_TABLE", ((Map<?, ?>) completed.getScope().get("target")).get("mode"));
        }
    }

    @Test
    void cancellationRemainsDurableAndKeepsTaskClaimUntilTheJdbcCallReturns() throws Exception {
        try (Fixture f = new Fixture(true)) {
            Gate gate = f.blockFirstCount();
            ValidationReportView accepted = (ValidationReportView) f.service.submit(1L, async(1)).getData();
            assertTrue(gate.entered.await(2, TimeUnit.SECONDS));

            ValidationReportView cancelling = (ValidationReportView) f.service.cancel(accepted.getId()).getData();

            assertEquals("CANCELLING", cancelling.getStatus()); assertEquals(0, cancelling.getResult());
            assertEquals("CANCELLING", f.service.detail(accepted.getId()).getStatus());
            assertEquals(409, f.service.submit(1L, async(1)).getCode());
            gate.release.countDown();
            ValidationReportView cancelled = f.awaitTerminal(accepted.getId());
            assertEquals("CANCELLED", cancelled.getStatus()); assertEquals(3, cancelled.getResult());
            assertNull(cancelled.getSrcCount()); assertNull(cancelled.getDestCount());
            assertEquals("validation.cancelled", cancelled.getErrorKey());
            assertEquals("CANCELLED", f.service.cancel(accepted.getId()).getData() instanceof ValidationReportView
                    ? ((ValidationReportView) f.service.cancel(accepted.getId()).getData()).getStatus() : "bad response");
        }
    }

    @Test
    void boundedQueueRejectsOverflowAndQueuedCancellationDoesNotOpenJdbc() throws Exception {
        try (Fixture f = new Fixture(true)) {
            Gate gate = f.blockFirstCount();
            ValidationReportView running = (ValidationReportView) f.service.submit(1L, async(1)).getData();
            assertTrue(gate.entered.await(2, TimeUnit.SECONDS));
            ValidationReportView queued = (ValidationReportView) f.service.submit(2L, async(1)).getData();
            assertEquals("QUEUED", queued.getStatus());
            Result<?> overflow = f.service.submit(3L, async(1));
            assertEquals(503, overflow.getCode());
            ValidationReportView rejected = (ValidationReportView) overflow.getData();
            assertEquals("REJECTED", f.service.detail(rejected.getId()).getStatus());
            assertEquals(3, f.reports.selectById(rejected.getId()).getResult());

            ValidationReportView cancelled = (ValidationReportView) f.service.cancel(queued.getId()).getData();
            assertEquals("CANCELLED", cancelled.getStatus());
            verify(f.connections, times(2)).getConnection(any(DataSource.class));
            gate.release.countDown();
            assertEquals("SUCCEEDED", f.awaitTerminal(running.getId()).getStatus());
        }
    }

    @Test
    void startupExplainsEveryDurablePendingJobAsInterrupted() throws Exception {
        try (Fixture f = new Fixture(false)) {
            ValidationEnvelope envelope = new ValidationEnvelope(); envelope.setStatus("RUNNING");
            envelope.getScope().put("consistency", "LIVE_READS_NO_SHARED_SNAPSHOT");
            ValidationReport pending = f.report(0);
            pending.setDiffDetail(new ObjectMapper().writeValueAsString(envelope));
            f.reports.insert(pending);

            f.service.initialize();

            ValidationReportView recovered = f.service.detail(pending.getId());
            assertEquals(3, recovered.getResult()); assertEquals("INTERRUPTED", recovered.getStatus());
            assertEquals("validation.interrupted", recovered.getErrorKey()); assertNull(recovered.getSrcCount());
            verifyNoInteractions(f.connections);
        }
    }

    @Test
    void synchronousWaitTimeoutIsAnErrorWithThePersistentJobId() throws Exception {
        try (Fixture f = new Fixture(false)) {
            ReflectionTestUtils.setField(f.service, "syncWaitTimeoutMs", 30L); f.service.initialize();
            Gate gate = f.blockFirstCount();

            Result<?> waiting = f.service.submit(1L, null);

            assertEquals(408, waiting.getCode()); assertEquals("validation.waitTimeout", waiting.getMessageKey());
            Long id = (Long) ((Map<?, ?>) waiting.getData()).get("reportId");
            assertNotNull(id); assertEquals(0, f.service.detail(id).getResult());
            gate.release.countDown(); assertEquals(1, f.awaitTerminal(id).getResult());
        }
    }

    @Test
    void deadlineNeverTurnsAnEventuallyReturningQueryIntoSuccess() throws Exception {
        try (Fixture f = new Fixture(false)) {
            // Freeze only the job clock until the driver is blocked inside executeQuery.
            AtomicLong nanos = new AtomicLong();
            ReflectionTestUtils.setField(f.service, "nanoTime", (LongSupplier) nanos::get);
            ReflectionTestUtils.setField(f.service, "jobTimeoutMs", 150L);
            f.service.initialize();
            Gate gate = f.blockFirstCount();
            ValidationReportView accepted = (ValidationReportView) f.service.submit(1L, async(1)).getData();
            assertTrue(gate.entered.await(2, TimeUnit.SECONDS));
            assertEquals(150, gate.networkTimeout.get());
            assertEquals("RUNNING", f.service.detail(accepted.getId()).getStatus());
            nanos.set(TimeUnit.MILLISECONDS.toNanos(150));
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (!"CANCELLING".equals(f.service.detail(accepted.getId()).getStatus()) && System.nanoTime() < until) Thread.sleep(10);
            assertEquals("CANCELLING", f.service.detail(accepted.getId()).getStatus());
            gate.release.countDown();
            ValidationReportView failed = f.awaitTerminal(accepted.getId());
            assertEquals(3, failed.getResult()); assertEquals("FAILED", failed.getStatus());
            assertEquals("validation.timeout", failed.getErrorKey());
        }
    }

    @Test
    void keySetDoesNotMatchAnOrdinaryTargetColumnWithTheSourceKeyName() throws Exception {
        try (Fixture f = new Fixture(true)) {
            try (Statement target = f.targetKeepAlive.createStatement()) {
                target.execute("CREATE TABLE checked_keys (id INT, \"ID\" INT PRIMARY KEY)");
                target.execute("INSERT INTO checked_keys VALUES (1, 2)");
            }
            f.task(1).setDestTable("checked_keys");

            Result<?> response = f.service.submit(1L, Collections.singletonMap("checkType", 2));

            assertEquals(0, response.getCode());
            Long reportId = (Long) ((Map<?, ?>) response.getData()).get("reportId");
            ValidationReportView report = f.service.detail(reportId);
            assertEquals("SUCCEEDED", report.getStatus());
            assertEquals(2, report.getResult());
            assertEquals(2L, report.getDiffCount());
            assertEquals("MISSING_TARGET_ROW", report.getDetails().get(0).get("diffType"));
            assertEquals("UNEXPECTED_TARGET_ROW", report.getDetails().get(1).get("diffType"));
        }
    }

    @Test
    void rowCountUsesExactSourceAndTheFoldedPostgresWriteTarget() throws Exception {
        try (Fixture f = new Fixture(true)) {
            try (Statement source = f.sourceKeepAlive.createStatement(); Statement target = f.targetKeepAlive.createStatement()) {
                source.execute("CREATE SCHEMA \"PUBLIC\"");
                source.execute("CREATE TABLE \"PUBLIC\".\"RECORDS\" (id INT, state VARCHAR(20))");
                source.execute("INSERT INTO \"PUBLIC\".\"RECORDS\" VALUES (1,'READY'),(2,'READY'),(3,'OTHER')");
                target.execute("CREATE SCHEMA \"PUBLIC\"");
                target.execute("CREATE TABLE \"PUBLIC\".\"RECORDS\" (id INT)");
            }
            f.task(1).setSrcSchema("PUBLIC");
            f.task(1).setSrcTable("RECORDS");
            f.task(1).setDestSchema("PUBLIC");
            f.task(1).setDestTable("RECORDS");
            f.task(1).setWhereCondition("state = 'READY'");

            Result<?> response = f.service.submit(1L, Collections.singletonMap("checkType", 1));

            assertEquals(0, response.getCode());
            Long reportId = (Long) ((Map<?, ?>) response.getData()).get("reportId");
            ValidationReportView report = f.service.detail(reportId);
            assertEquals(2L, report.getSrcCount());
            assertEquals(1L, report.getDestCount());
            assertEquals(2, report.getResult());
            Map<?, ?> target = (Map<?, ?>) report.getScope().get("target");
            assertEquals("public", target.get("schema"));
            assertEquals("records", target.get("table"));
            assertEquals("PUBLIC", target.get("configuredSchema"));
            assertEquals("RECORDS", target.get("configuredTable"));
            assertEquals("RECORDS", f.task(1).getDestTable());
        }
    }

    @Test
    void keyChecksFoldOnlyTheSchemaForMixedCaseTables() throws Exception {
        for (int type : java.util.Arrays.asList(2, 3)) {
            try (Fixture f = new Fixture(true)) {
                try (Statement target = f.targetKeepAlive.createStatement()) {
                    target.execute("CREATE SCHEMA \"PUBLIC\"");
                    target.execute("CREATE TABLE \"PUBLIC\".\"CheckedKeys\" (id INT PRIMARY KEY)");
                    target.execute("CREATE TABLE public.\"CheckedKeys\" (id INT PRIMARY KEY, state VARCHAR(20))");
                    target.execute("INSERT INTO public.\"CheckedKeys\" VALUES (1, 'READY')");
                }
                f.task(1).setDestSchema("PUBLIC");
                f.task(1).setDestTable("CheckedKeys");
                Result<?> response = f.service.submit(1L, Collections.singletonMap("checkType", type));
                assertEquals(0, response.getCode());
                ValidationReportView report = f.service.detail((Long) ((Map<?, ?>) response.getData()).get("reportId"));
                assertEquals("SUCCEEDED", report.getStatus());
                assertEquals(1L, report.getDestCount());
                Map<?, ?> dest = (Map<?, ?>) report.getScope().get("target");
                assertEquals("public", dest.get("schema"));
                assertEquals("CheckedKeys", dest.get("table"));
                assertEquals("PUBLIC", dest.get("configuredSchema"));
                assertEquals("CheckedKeys", dest.get("configuredTable"));
            }
        }
    }

    @Test
    void rowCountKeepsKingbaseUppercaseWriteTarget() throws Exception {
        try (Fixture f = new Fixture(true)) {
            try (Statement target = f.targetKeepAlive.createStatement()) {
                target.execute("CREATE TABLE \"RECORDS\" (id INT)");
            }
            f.target.setDbType("KINGBASE");
            f.task(1).setDestTable("RECORDS");

            Result<?> response = f.service.submit(1L, Collections.singletonMap("checkType", 1));

            assertEquals(0, response.getCode());
            Long reportId = (Long) ((Map<?, ?>) response.getData()).get("reportId");
            ValidationReportView report = f.service.detail(reportId);
            assertEquals(0L, report.getDestCount());
            assertEquals("RECORDS", ((Map<?, ?>) report.getScope().get("target")).get("table"));
        }
    }

    @Test
    void keySetReadsExactPhysicalTableAndSourceKeyNames() throws Exception {
        try (Fixture f = new Fixture(true)) {
            try (Statement source = f.sourceKeepAlive.createStatement(); Statement target = f.targetKeepAlive.createStatement()) {
                source.execute("CREATE TABLE \"RECORDS\" (id INT, \"ID\" INT PRIMARY KEY)");
                source.execute("INSERT INTO \"RECORDS\" VALUES (10, 2)");
                target.execute("CREATE TABLE checked_keys (id INT PRIMARY KEY)");
                target.execute("INSERT INTO checked_keys VALUES (2)");
            }
            f.task(1).setSrcTable("RECORDS");
            f.task(1).setDestTable("checked_keys");

            Result<?> response = f.service.submit(1L, Collections.singletonMap("checkType", 2));

            assertEquals(0, response.getCode());
            Long reportId = (Long) ((Map<?, ?>) response.getData()).get("reportId");
            assertEquals(1, f.service.detail(reportId).getResult());
        }
    }

    @Test
    void samplingUsesTargetPhysicalKeyEvenWhenItOnlyDiffersInCase() throws Exception {
        try (Fixture f = new Fixture(true)) {
            try (Statement source = f.sourceKeepAlive.createStatement(); Statement target = f.targetKeepAlive.createStatement()) {
                source.execute("CREATE TABLE sampled (id INT PRIMARY KEY, note VARCHAR(8))");
                source.execute("INSERT INTO sampled VALUES (1, 'before'), (2, 'same')");
                target.execute("CREATE TABLE sampled (id INT, \"ID\" INT PRIMARY KEY, note VARCHAR(8))");
                target.execute("INSERT INTO sampled VALUES (10, 1, 'after'), (20, 2, 'same')");
            }
            f.task(1).setSrcTable("sampled");
            f.task(1).setDestTable("sampled");
            Result<?> response = f.service.submit(1L, Collections.singletonMap("checkType", 3));
            assertEquals(0, response.getCode());
            Long id = (Long) ((Map<?, ?>) response.getData()).get("reportId");
            ValidationReportView view = f.service.detail(id);
            assertEquals("SUCCEEDED", view.getStatus());
            assertEquals(2, view.getResult());
            assertEquals(1L, view.getDiffCount());
            assertEquals("1", view.getDetails().get(0).get("pkValue"));
            assertEquals("note", view.getDetails().get(0).get("column"));
        }
    }

    @Test
    void samplingChecksTheTypeOfTheMappedColumnNotACaseVariant() throws Exception {
        try (Fixture f = new Fixture(true)) {
            try (Statement target = f.targetKeepAlive.createStatement()) {
                target.execute("CREATE TABLE sampled (id CLOB, \"ID\" INT PRIMARY KEY, state VARCHAR(20))");
                target.execute("INSERT INTO sampled VALUES ('not the key', 1, 'READY')");
            }
            f.task(1).setDestTable("sampled");
            Result<?> response = f.service.submit(1L, Collections.singletonMap("checkType", 3));
            assertEquals(0, response.getCode());
            Long id = (Long) ((Map<?, ?>) response.getData()).get("reportId");
            assertEquals(1, f.service.detail(id).getResult());
        }
    }

    @Test
    void samplingDoesNotAcceptUnsupportedOrAmbiguousTargetColumns() throws Exception {
        try (Fixture f = new Fixture(true)) {
            try (Statement target = f.targetKeepAlive.createStatement()) {
                target.execute("CREATE TABLE unsupported (id INT PRIMARY KEY, \"STATE\" VARCHAR(20), state CLOB)");
                target.execute("CREATE TABLE ambiguous (id INT PRIMARY KEY, \"STATE\" VARCHAR(20), \"State\" VARCHAR(20))");
            }
            for (long taskId : Arrays.asList(1L, 2L)) {
                f.task(taskId).setDestTable(taskId == 1 ? "unsupported" : "ambiguous");
                Result<?> response = f.service.submit(taskId, Collections.singletonMap("checkType", 3));
                assertEquals(422, response.getCode());
                assertEquals("validation.unsupportedColumns", response.getMessageKey());
            }
        }
    }

    @Test
    void unsupportedRequestCannotOverridePersistedScopeOrSilentlySelectOneOfManyStrategies() throws Exception {
        try (Fixture f = new Fixture(true)) {
            assertEquals(400, f.service.submit(1L, Collections.singletonMap("whereCondition", "1=1")).getCode());
            assertEquals(400, f.service.submit(1L, Collections.singletonMap("checkTypes", Arrays.asList(1, 2))).getCode());
            assertEquals(400, f.service.submit(1L, Collections.singletonMap("checkType", 99)).getCode());
            f.source.setDbType("ORACLE"); f.task(1).setWhereCondition("state = 'READY'");
            Result<?> unsupported = f.service.submit(1L, async(1));
            assertEquals(422, unsupported.getCode()); assertEquals("validation.unsupportedScope", unsupported.getMessageKey());
            assertEquals(0, f.reports.selectCount(null)); verifyNoInteractions(f.connections);
        }
    }

    @Test
    void historicalReportsKeepTheirOwnScopeAndLegacyReportsDoNotBorrowTheCurrentTaskScope() throws Exception {
        try (Fixture f = new Fixture(true)) {
            ValidationReport first = f.report(1); first.setSrcCount(4L); first.setDestCount(4L); first.setDiffCount(0L);
            ValidationReport second = f.report(2); second.setSrcCount(4L); second.setDestCount(3L); second.setDiffCount(1L);
            ValidationReport third = f.report(3);
            f.reports.insert(first); f.reports.insert(second); f.reports.insert(third);
            ValidationReportView legacy = f.service.detail(first.getId());
            assertTrue(legacy.isLegacy()); assertEquals("SUCCEEDED", legacy.getStatus()); assertEquals(4L, legacy.getSrcCount());
            assertEquals(Collections.singletonMap("consistency", "LEGACY_UNKNOWN"), legacy.getScope());
            assertEquals(third.getId(), f.service.latest(1L).getId());
            Map<String, Object> history = f.service.history(1L, 1, 2);
            assertEquals(3L, history.get("total"));
            List<?> records = (List<?>) history.get("records"); assertEquals(2, records.size());
            assertEquals(third.getId(), ((ValidationReportView) records.get(0)).getId());
            assertEquals(second.getId(), ((ValidationReportView) records.get(1)).getId());
        }
    }

    @Test
    void multibyteAndEscapedDifferencesFitThePersistentEnvelopeByteBudget() throws Exception {
        try (Fixture f = new Fixture(true)) {
            try (Statement statement = f.managerKeepAlive.createStatement()) {
                statement.execute("ALTER TABLE t_validation_report ADD CONSTRAINT report_byte_budget CHECK (OCTET_LENGTH(diff_detail) <= 60000)");
            }
            StringBuilder value = new StringBuilder();
            for (int i = 0; i < 100; i++) value.append("中文😀\"\\\n");
            for (Connection connection : Arrays.asList(f.sourceKeepAlive, f.targetKeepAlive)) {
                try (Statement statement = connection.createStatement()) {
                    statement.execute("DELETE FROM records"); statement.execute("ALTER TABLE records ALTER COLUMN state VARCHAR(2000)");
                }
                try (java.sql.PreparedStatement insert = connection.prepareStatement("INSERT INTO records VALUES (?,?)")) {
                    for (int id = 1; id <= 100; id++) {
                        insert.setInt(1, id); insert.setString(2, (connection == f.sourceKeepAlive ? "source:" : "target:") + value);
                        insert.addBatch();
                    }
                    insert.executeBatch();
                }
            }

            Result<?> response = f.service.submit(1L, Collections.singletonMap("checkType", 3));

            assertEquals(0, response.getCode());
            Long id = (Long) ((Map<?, ?>) response.getData()).get("reportId");
            ValidationReport record = f.reports.selectById(id);
            ValidationReportView view = f.service.detail(id);
            assertEquals(2, record.getResult()); assertEquals("SUCCEEDED", view.getStatus());
            assertEquals(100L, view.getDiffCount());
            assertTrue(record.getDiffDetail().getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 60000);
            assertEquals(true, view.getCoverage().get("detailsTruncated"));
            assertTrue(view.getDetails().size() > 0 && view.getDetails().size() < 100);
            assertEquals("records", ((Map<?, ?>) view.getScope().get("source")).get("table"));
        }
    }

    @Test
    void oversizedScopeIsRejectedWithoutTruncatingTheComparedTableIdentity() throws Exception {
        try (Fixture f = new Fixture(true)) {
            char[] hugeName = new char[25000]; Arrays.fill(hugeName, '表');
            f.task(1).setSrcTable(new String(hugeName));

            Result<?> response = f.service.submit(1L, async(1));

            assertEquals(422, response.getCode()); assertEquals("validation.unsupportedScope", response.getMessageKey());
            assertEquals(0, f.reports.selectCount(null)); verifyNoInteractions(f.connections);
        }
    }

    @Test
    void transientTerminalPersistenceFailureRetriesWithoutReleasingTheTaskClaim() throws Exception {
        try (Fixture f = new Fixture(true)) {
            ValidationReportMapper fault = mock(ValidationReportMapper.class, org.mockito.AdditionalAnswers.delegatesTo(f.reports));
            AtomicInteger writes = new AtomicInteger(); AtomicInteger competingRequest = new AtomicInteger();
            doAnswer(invocation -> {
                if (writes.incrementAndGet() == 2) {
                    competingRequest.set(f.service.submit(1L, async(1)).getCode());
                    throw new IllegalStateException("management connection interrupted once");
                }
                return invocation.getMethod().invoke(f.reports, invocation.getArguments());
            }).when(fault).update(isNull(), any());
            ReflectionTestUtils.setField(f.service, "reportMapper", fault);

            Result<?> response = f.service.submit(1L, null);

            assertEquals(0, response.getCode()); assertEquals(409, competingRequest.get()); assertEquals(3, writes.get());
            Long id = (Long) ((Map<?, ?>) response.getData()).get("reportId");
            assertEquals("SUCCEEDED", f.service.detail(id).getStatus()); assertEquals(1, f.reports.selectCount(null));
        }
    }

    @Test
    void uncertainTerminalAcknowledgementIsResolvedByReadingThePersistedReport() throws Exception {
        try (Fixture f = new Fixture(true)) {
            ValidationReportMapper fault = mock(ValidationReportMapper.class, org.mockito.AdditionalAnswers.delegatesTo(f.reports));
            AtomicInteger writes = new AtomicInteger();
            doAnswer(invocation -> {
                Object value = invocation.getMethod().invoke(f.reports, invocation.getArguments());
                if (writes.incrementAndGet() == 2) throw new IllegalStateException("terminal acknowledgement lost after commit");
                return value;
            }).when(fault).update(isNull(), any());
            ReflectionTestUtils.setField(f.service, "reportMapper", fault);

            Result<?> response = f.service.submit(1L, null);

            assertEquals(0, response.getCode()); assertEquals(2, writes.get());
            assertEquals(1, f.reports.selectById((Long) ((Map<?, ?>) response.getData()).get("reportId")).getResult());
        }
    }

    @Test
    void persistentTerminalWriteFailureKeepsTheTaskClaimAndDoesNotPretendItWasAWaitTimeout() throws Exception {
        try (Fixture f = new Fixture(true)) {
            ValidationReportMapper fault = mock(ValidationReportMapper.class, org.mockito.AdditionalAnswers.delegatesTo(f.reports));
            AtomicInteger writes = new AtomicInteger();
            doAnswer(invocation -> {
                if (writes.incrementAndGet() > 1) throw new IllegalStateException("management database remains unavailable");
                return invocation.getMethod().invoke(f.reports, invocation.getArguments());
            }).when(fault).update(isNull(), any());
            ReflectionTestUtils.setField(f.service, "reportMapper", fault);

            Result<?> response = f.service.submit(1L, null);

            assertEquals(500, response.getCode()); assertEquals("validation.executionFailed", response.getMessageKey());
            Long id = (Long) ((Map<?, ?>) response.getData()).get("reportId"); assertNotNull(id);
            assertEquals(0, f.reports.selectById(id).getResult());
            assertEquals(409, f.service.submit(1L, async(1)).getCode());
            assertEquals(4, writes.get(), "One RUNNING write plus only three bounded terminal attempts");
            assertEquals(1, f.reports.selectCount(null));
        }
    }

    @Test
    void rejectedJobKeepsItsClaimWhenPersistenceFailsAndCanBeReconciledByExplicitCancel() throws Exception {
        try (Fixture f = new Fixture(true)) {
            Gate gate = f.blockFirstCount();
            ValidationReportView running = (ValidationReportView) f.service.submit(1L, async(1)).getData();
            assertTrue(gate.entered.await(2, TimeUnit.SECONDS));
            f.service.submit(2L, async(1));
            ValidationReportMapper fault = mock(ValidationReportMapper.class, org.mockito.AdditionalAnswers.delegatesTo(f.reports));
            AtomicBoolean recovered = new AtomicBoolean(); AtomicInteger rejectedWrites = new AtomicInteger();
            doAnswer(invocation -> {
                com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<?> update = invocation.getArgument(1);
                boolean rejecting = update.getParamNameValuePairs().values().stream().anyMatch(value ->
                        value instanceof String && ((String) value).contains("\"status\":\"REJECTED\""));
                if (rejecting && !recovered.get()) {
                    rejectedWrites.incrementAndGet(); throw new IllegalStateException("rejection persistence unavailable");
                }
                return invocation.getMethod().invoke(f.reports, invocation.getArguments());
            }).when(fault).update(isNull(), any());
            ReflectionTestUtils.setField(f.service, "reportMapper", fault);

            Result<?> overflow = f.service.submit(3L, async(1));

            assertEquals(503, overflow.getCode());
            Long reportId = ((ValidationReportView) overflow.getData()).getId();
            assertEquals(0, f.reports.selectById(reportId).getResult());
            assertEquals(3, rejectedWrites.get());
            assertEquals(409, f.service.submit(3L, async(1)).getCode());
            assertEquals(3, f.reports.selectCount(null));
            recovered.set(true);
            assertEquals("CANCELLED", ((ValidationReportView) f.service.cancel(reportId).getData()).getStatus());
            assertEquals(3, f.reports.selectById(reportId).getResult());
            gate.release.countDown(); f.awaitTerminal(running.getId());
        }
    }

    private static Map<String, Object> async(int strategy) {
        Map<String, Object> request = new HashMap<>(); request.put("checkType", strategy); request.put("async", true); return request;
    }

    private static final class Fixture implements AutoCloseable {
        final ValidationJobService service;
        final ValidationReportMapper reports;
        final JdbcConnectionFactory connections = mock(JdbcConnectionFactory.class);
        final DataSource source = new DataSource();
        final DataSource target = new DataSource();
        final Map<Long, MigrationTask> tasks = new HashMap<>();
        final Connection managerKeepAlive;
        final Connection sourceKeepAlive;
        final Connection targetKeepAlive;
        final String sourceUrl = "jdbc:h2:mem:jobs-source-" + UUID.randomUUID() + ";DATABASE_TO_LOWER=TRUE";
        final String targetUrl = "jdbc:h2:mem:jobs-target-" + UUID.randomUUID() + ";DATABASE_TO_LOWER=TRUE";
        Gate gate;

        Fixture(boolean initialize) throws Exception {
            DriverManagerDataSource dataSource = new DriverManagerDataSource("jdbc:h2:mem:validation-jobs-" + UUID.randomUUID(), "sa", "");
            managerKeepAlive = dataSource.getConnection();
            new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).populate(managerKeepAlive);
            MybatisConfiguration configuration = new MybatisConfiguration(); configuration.setMapUnderscoreToCamelCase(true);
            MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor(); interceptor.addInnerInterceptor(new PaginationInnerInterceptor(DbType.H2));
            configuration.addInterceptor(interceptor);
            MybatisSqlSessionFactoryBean factoryBean = new MybatisSqlSessionFactoryBean(); factoryBean.setDataSource(dataSource); factoryBean.setConfiguration(configuration);
            SqlSessionFactory factory = factoryBean.getObject(); factory.getConfiguration().addMapper(ValidationReportMapper.class);
            reports = new SqlSessionTemplate(factory).getMapper(ValidationReportMapper.class);
            sourceKeepAlive = DriverManager.getConnection(sourceUrl); targetKeepAlive = DriverManager.getConnection(targetUrl);
            for (Connection connection : Arrays.asList(sourceKeepAlive, targetKeepAlive)) {
                try (Statement statement = connection.createStatement()) {
                    statement.execute("CREATE TABLE records (id INTEGER PRIMARY KEY, state VARCHAR(20))");
                    statement.execute("INSERT INTO records VALUES (1,'READY')");
                }
            }
            source.setId(21L); source.setDbType("POSTGRESQL"); target.setId(22L); target.setDbType("POSTGRESQL");
            MigrationTaskMapper taskMapper = mock(MigrationTaskMapper.class);
            MigrationProjectMapper projectMapper = mock(MigrationProjectMapper.class);
            DataSourceMapper sources = mock(DataSourceMapper.class);
            for (long id = 1; id <= 3; id++) {
                MigrationTask task = new MigrationTask(); task.setId(id); task.setProjectId(11L); task.setStatus(3);
                task.setSrcSchema("public"); task.setDestSchema("public"); task.setSrcTable("records"); task.setDestTable("records"); tasks.put(id, task);
                when(taskMapper.selectById(id)).thenAnswer(invocation -> tasks.get((Long) invocation.getArgument(0)));
            }
            MigrationProject project = new MigrationProject(); project.setId(11L); project.setSrcSourceId(21L); project.setDestSourceId(22L);
            when(projectMapper.selectById(11L)).thenReturn(project);
            when(sources.selectById(21L)).thenReturn(source); when(sources.selectById(22L)).thenReturn(target);
            when(connections.getConnection(source)).thenAnswer(invocation -> DriverManager.getConnection(sourceUrl));
            when(connections.getConnection(target)).thenAnswer(invocation -> DriverManager.getConnection(targetUrl));
            service = ValidationServiceTestSupport.wire(taskMapper, projectMapper, sources, reports, connections);
            ReflectionTestUtils.setField(service, "workerCount", 1); ReflectionTestUtils.setField(service, "queueCapacity", 1);
            ReflectionTestUtils.setField(service, "jobTimeoutMs", 5000L); ReflectionTestUtils.setField(service, "queryTimeoutSeconds", 1);
            if (initialize) service.initialize();
        }

        MigrationTask task(long id) { return tasks.get(id); }
        Gate blockFirstCount() throws Exception {
            gate = new Gate();
            when(connections.getConnection(source)).thenAnswer(invocation -> gate.wrap(DriverManager.getConnection(sourceUrl)));
            return gate;
        }
        ValidationReportView awaitTerminal(Long id) throws Exception {
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            ValidationReportView view;
            do { view = service.detail(id); if (!Integer.valueOf(0).equals(view.getResult())) return view; Thread.sleep(10); }
            while (System.nanoTime() < until);
            fail("Validation job did not terminate: " + view.getStatus()); return null;
        }
        ValidationReport report(int result) {
            ValidationReport report = new ValidationReport(); report.setTaskId(1L); report.setCheckType(1); report.setResult(result);
            report.setCreateTime(LocalDateTime.of(2026, 10, 31, 10, 0)); return report;
        }
        public void close() throws Exception {
            if (gate != null) gate.release.countDown(); service.shutdown();
            ThreadPoolExecutorWait.await(service);
            sourceKeepAlive.close(); targetKeepAlive.close(); managerKeepAlive.close();
        }
    }

    private static final class ThreadPoolExecutorWait {
        static void await(ValidationJobService service) throws Exception {
            Object workers = ReflectionTestUtils.getField(service, "workers");
            if (workers instanceof java.util.concurrent.ExecutorService)
                ((java.util.concurrent.ExecutorService) workers).awaitTermination(3, TimeUnit.SECONDS);
        }
    }

    /** Emulates a driver that ignores interrupts and cancel while inside executeQuery.
     * The test releases it explicitly and verifies that admission remains locked meanwhile. */
    private static final class Gate {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicBoolean first = new AtomicBoolean(true);
        final AtomicInteger queryTimeout = new AtomicInteger();
        final AtomicInteger networkTimeout = new AtomicInteger();
        Connection wrap(Connection connection) {
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                if ("setNetworkTimeout".equals(method.getName())) networkTimeout.set((Integer) args[1]);
                Object result = invoke(connection, method, args);
                if (!(result instanceof Statement)) return result;
                Statement statement = (Statement) result;
                return Proxy.newProxyInstance(Statement.class.getClassLoader(), new Class<?>[]{Statement.class}, (statementProxy, call, values) -> {
                    if ("setQueryTimeout".equals(call.getName())) queryTimeout.set((Integer) values[0]);
                    if ("cancel".equals(call.getName())) return null;
                    if ("executeQuery".equals(call.getName()) && first.compareAndSet(true, false)) {
                        entered.countDown();
                        boolean waiting = true;
                        while (waiting) { try { release.await(); waiting = false; } catch (InterruptedException ignored) { } }
                    }
                    return invoke(statement, call, values);
                });
            });
        }
        static Object invoke(Object target, Method method, Object[] args) throws Throwable {
            try { return method.invoke(target, args); } catch (InvocationTargetException failure) { throw failure.getCause(); }
        }
    }
}

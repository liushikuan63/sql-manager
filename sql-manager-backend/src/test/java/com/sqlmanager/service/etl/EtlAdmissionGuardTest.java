package com.sqlmanager.service.etl;

import com.sqlmanager.config.TestExecutionGate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EtlAdmissionGuardTest {
    private JdbcTemplate jdbc;
    private EtlFlowStore store;
    private EtlAdmissionGuard admission;

    @BeforeEach void setup() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:admission-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("CREATE TABLE t_migration_task(id BIGINT PRIMARY KEY,status INT,failure_code VARCHAR(100))");
        jdbc.execute("CREATE TABLE t_migration_shard_ckpt(id BIGINT PRIMARY KEY,status INT)");
        jdbc.execute("CREATE TABLE t_validation_repair(id VARCHAR(64) PRIMARY KEY,status VARCHAR(32))");
        store = mock(EtlFlowStore.class);
        admission = new EtlAdmissionGuard(store, jdbc, TestExecutionGate.ready(), new com.sqlmanager.service.validation.ValidationRepairGuard(jdbc, TestExecutionGate.ready()));
    }

    @Test void noConstructorSqlAndNewRunsRequireTheAdmissionMonitor() {
        JdbcTemplate disconnected = mock(JdbcTemplate.class);
        EtlAdmissionGuard guarded = new EtlAdmissionGuard(store, disconnected, TestExecutionGate.ready(), org.mockito.Mockito.mock(com.sqlmanager.service.validation.ValidationRepairGuard.class));
        verifyNoInteractions(disconnected, store);
        assertEquals("ETL_RUN_ADMISSION_FAILED", assertThrows(EtlFlowException.class, guarded::checkNewRun).getCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"commitPending", "commitOutcomeUnknown", "targetRowMismatch", "checkpointReconciliationRequired",
            "task.commitPending", "task.commitOutcomeUnknown", "task.targetRowMismatch", "task.checkpointReconciliationRequired"})
    void oldUnresolvedEvidenceBlocksNewIdsAndWorkers(String code) {
        jdbc.update("INSERT INTO t_migration_task VALUES(1,4,?)", code);
        assertBlocked(() -> admission.admitRun(() -> { admission.checkNewRun(); return null; }));
        assertBlocked(admission::checkWorkerMayWrite);
        assertBlocked(() -> admission.enterLegacy());
    }

    @ParameterizedTest @ValueSource(ints = {2, 7, 8})
    void legacyActiveStatesBlockNewRunAdmission(int status) {
        jdbc.update("INSERT INTO t_migration_task VALUES(1,?,NULL)", status);
        assertBlocked(() -> admission.admitRun(() -> { admission.checkNewRun(); return null; }));
    }

    @Test void queuedLegacyRequestsDoNotRevokeAnAlreadyAdmittedWorker() {
        jdbc.update("INSERT INTO t_migration_task VALUES(1,7,NULL)");
        assertDoesNotThrow(admission::checkWorkerMayWrite);
        when(store.hasTargetLocks()).thenReturn(true);
        assertEquals("ETL_TARGET_RESERVED", assertThrows(EtlFlowException.class, admission::enterLegacy).getCode());
    }

    @Test void shardCommitIntentsBlockEvenWithoutTheTaskRow() {
        jdbc.update("INSERT INTO t_migration_shard_ckpt VALUES(5,3)");
        assertBlocked(() -> admission.admitRun(() -> { admission.checkNewRun(); return null; }));
        assertBlocked(admission::checkWorkerMayWrite);
        assertBlocked(() -> admission.enterLegacy());
    }

    @Test void legacyLeaseSpansNestedWorkAndCanBeClosedOnlyOnce() {
        EtlAdmissionGuard.LegacyLease outer = admission.enterLegacy();
        EtlAdmissionGuard.LegacyLease inner = admission.enterLegacy();
        assertBlocked(() -> admission.admitRun(() -> { admission.checkNewRun(); return null; }));
        inner.close();
        inner.close();
        assertBlocked(admission::checkWorkerMayWrite);
        outer.close();
        outer.close();
        assertDoesNotThrow(() -> admission.admitRun(() -> { admission.checkNewRun(); return null; }));
    }

    @Test void targetReservationAndLegacyAdmissionCannotPassEachOther() throws Exception {
        ExecutorService thread = Executors.newSingleThreadExecutor();
        CountDownLatch requested = new CountDownLatch(1);
        try {
            Future<EtlAdmissionGuard.LegacyLease> legacy = admission.admitRun(() -> {
                admission.checkNewRun();
                Future<EtlAdmissionGuard.LegacyLease> waiting = thread.submit(() -> {
                    requested.countDown();
                    return admission.enterLegacy();
                });
                try { assertTrue(requested.await(2, TimeUnit.SECONDS)); }
                catch (InterruptedException failure) { throw new AssertionError(failure); }
                when(store.hasTargetLocks()).thenReturn(true);
                return waiting;
            });
            ExecutionException denied = assertThrows(ExecutionException.class, () -> legacy.get(2, TimeUnit.SECONDS));
            assertEquals("ETL_TARGET_RESERVED", ((EtlFlowException) denied.getCause()).getCode());
        } finally { thread.shutdownNow(); }
    }

    @Test void missingLegacyEvidenceTableIsNotTreatedAsAnIdleSystem() {
        jdbc.execute("DROP TABLE t_migration_shard_ckpt");
        EtlFlowException denied = assertThrows(EtlFlowException.class,
                () -> admission.admitRun(() -> { admission.checkNewRun(); return null; }));
        assertEquals(503, denied.getStatus());
        assertEquals("ETL_RUN_ADMISSION_FAILED", denied.getCode());
        assertNull(denied.getCause());
    }

    private static void assertBlocked(org.junit.jupiter.api.function.Executable operation) {
        assertEquals("ETL_LEGACY_TARGET_UNRESOLVED", assertThrows(EtlFlowException.class, operation).getCode());
    }
}

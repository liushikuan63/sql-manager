package com.sqlmanager.service.etl;

import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.engine.migration.CheckpointManager;
import com.sqlmanager.service.validation.ValidationRepairGuard;
import com.sqlmanager.service.validation.ValidationRepairException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.function.Supplier;

@Component
public class EtlAdmissionGuard {
    private final Object admission = new Object();
    private final EtlFlowStore store;
    private final JdbcTemplate jdbc;
    private final RuntimeExecutionGate gate;
    private final ValidationRepairGuard repairs;
    private int legacyWriters;

    public EtlAdmissionGuard(EtlFlowStore store, JdbcTemplate jdbc, RuntimeExecutionGate gate, ValidationRepairGuard repairs) {
        this.store = store;
        this.jdbc = jdbc;
        this.gate = gate;
        this.repairs = repairs;
    }

    public <T> T admitRun(Supplier<T> operation) {
        synchronized (admission) {
            gate.assertReady();
            return operation.get();
        }
    }

    public void checkNewRun() {
        if (!Thread.holdsLock(admission)) throw unavailable();
        gate.assertReady();
        assertNoRepair();
        if (legacyWriters != 0 || legacyUnsafe("2,7,8")) {
            throw new EtlFlowException("ETL_LEGACY_TARGET_UNRESOLVED", 409);
        }
    }

    public LegacyLease enterLegacy() {
        synchronized (admission) {
            gate.assertReady();
            assertNoRepair();
            if (store.hasTargetLocks()) throw new EtlFlowException("ETL_TARGET_RESERVED", 409);
            if (legacyUnsafe(null)) throw new EtlFlowException("ETL_LEGACY_TARGET_UNRESOLVED", 409);
            legacyWriters++;
            return new LegacyLease() {
                private boolean closed;
                @Override public void close() {
                    synchronized (admission) {
                        if (!closed) {
                            closed = true;
                            legacyWriters--;
                        }
                    }
                }
            };
        }
    }

    public void checkWorkerMayWrite() {
        synchronized (admission) {
            gate.assertReady();
            assertNoRepair();
            if (legacyWriters != 0 || legacyUnsafe("2,8")) {
                throw new EtlFlowException("ETL_LEGACY_TARGET_UNRESOLVED", 409);
            }
        }
    }

    private void assertNoRepair() {
        try { repairs.assertNoUnresolvedRepairs(); }
        catch (ValidationRepairException protectedRepair) {
            throw new EtlFlowException(protectedRepair.getStatus() == 409 ? "ETL_LEGACY_TARGET_UNRESOLVED" : "ETL_RUN_ADMISSION_FAILED", protectedRepair.getStatus());
        }
    }

    private boolean legacyUnsafe(String activeStates) {
        try {
            String states = activeStates == null ? "" : "status IN (" + activeStates + ") OR ";
            Long tasks = jdbc.queryForObject("SELECT COUNT(*) FROM t_migration_task WHERE " + states
                    + "failure_code IN (?,?,?,?,?,?,?,?)", Long.class,
                    CheckpointManager.UNRESOLVED_FAILURE_CODES.toArray());
            Long intents = jdbc.queryForObject("SELECT COUNT(*) FROM t_migration_shard_ckpt WHERE status=3", Long.class);
            if (tasks == null || intents == null) throw unavailable();
            return tasks != 0L || intents != 0L;
        } catch (EtlFlowException safe) {
            throw safe;
        } catch (RuntimeException unsafe) {
            throw unavailable();
        }
    }

    private static EtlFlowException unavailable() {
        return new EtlFlowException("ETL_RUN_ADMISSION_FAILED", 503);
    }

    public interface LegacyLease extends AutoCloseable {
        @Override void close();
    }
}

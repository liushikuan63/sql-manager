package com.sqlmanager.service;

import com.sqlmanager.entity.DataSource;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Serializes target-table ownership checks by a non-sensitive connection identity.
 *
 * <p>The application supports one backend instance per management database. This
 * guard closes in-process scan/insert and scan/queue races without persisting
 * passwords or usernames in a lock key. Host aliases that identify the same remote
 * cluster remain an operational reconciliation boundary.</p>
 */
public final class DestinationIdentityGuard {

    private static final ConcurrentMap<String, ReentrantLock> LOCKS = new ConcurrentHashMap<>();

    private DestinationIdentityGuard() {
    }

    public static String fingerprint(DataSource dataSource) {
        if (dataSource == null) {
            throw new IllegalArgumentException("目标数据源不能为空");
        }
        String dbType = normalizeDbType(dataSource.getDbType());
        String databaseScope = "MYSQL".equals(dbType) ? "" : normalize(dataSource.getDbName());
        return dbType + '|'
                + normalizeHost(dataSource.getHost()) + '|'
                + (dataSource.getPort() == null ? "" : dataSource.getPort()) + '|'
                + databaseScope;
    }

    public static boolean isSameTarget(DataSource left, DataSource right) {
        return left != null && right != null && fingerprint(left).equals(fingerprint(right));
    }

    public static Lease acquire(DataSource dataSource) {
        String identity = fingerprint(dataSource);
        ReentrantLock lock = LOCKS.computeIfAbsent(identity, ignored -> new ReentrantLock(true));
        lock.lock();
        return new Lease(lock);
    }

    /** A maintenance request reports a conflict immediately while another admission owns the target. */
    public static Lease tryAcquire(DataSource dataSource) {
        ReentrantLock lock = LOCKS.computeIfAbsent(fingerprint(dataSource), ignored -> new ReentrantLock(true));
        return lock.tryLock() ? new Lease(lock) : null;
    }

    private static String normalizeDbType(String dbType) {
        String normalized = normalize(dbType).replace("_", "").replace("-", "")
                .toUpperCase(Locale.ROOT);
        if ("POSTGRES".equals(normalized) || "PG".equals(normalized)
                || "HIGHGO".equals(normalized)) {
            return "POSTGRESQL";
        }
        if ("MSSQL".equals(normalized)) {
            return "SQLSERVER";
        }
        if ("DAMENG".equals(normalized)) {
            return "DM";
        }
        return normalized;
    }

    private static String normalizeHost(String host) {
        String normalized = normalize(host);
        if (normalized.startsWith("[") && normalized.endsWith("]")) {
            normalized = normalized.substring(1, normalized.length() - 1);
        }
        while (normalized.endsWith(".")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        if ("localhost".equals(normalized) || "127.0.0.1".equals(normalized)
                || "::1".equals(normalized) || "0:0:0:0:0:0:0:1".equals(normalized)) {
            return "<loopback>";
        }
        return normalized;
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    public static final class Lease implements AutoCloseable {
        private final ReentrantLock lock;
        private boolean transactionManaged;
        private boolean released;

        private Lease(ReentrantLock lock) {
            this.lock = lock;
        }

        /** Keeps this lease until the current Spring transaction has completed. */
        public void releaseAfterTransaction() {
            if (transactionManaged || released) {
                return;
            }
            if (!TransactionSynchronizationManager.isSynchronizationActive()) {
                return;
            }
            transactionManaged = true;
            try {
                TransactionSynchronizationManager.registerSynchronization(
                        new TransactionSynchronization() {
                            @Override
                            public void afterCompletion(int status) {
                                releaseFromTransaction();
                            }
                        });
            } catch (RuntimeException e) {
                transactionManaged = false;
                throw e;
            }
        }

        private void releaseFromTransaction() {
            transactionManaged = false;
            close();
        }

        @Override
        public void close() {
            if (released || transactionManaged) {
                return;
            }
            released = true;
            lock.unlock();
        }
    }
}
